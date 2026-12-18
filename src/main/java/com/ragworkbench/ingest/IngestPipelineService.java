package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.layout.LayoutSnapshot;
import com.ragworkbench.ingest.layout.LayoutSnapshotStore;
import com.ragworkbench.ingest.layout.ReadingOrderNormalizer;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.queue.*;
import com.ragworkbench.storage.repo.ChunkEdit;
import com.ragworkbench.storage.repo.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.ragworkbench.contract.DocumentStatus.*;
import static com.ragworkbench.ingest.DocumentWorkbenchService.error;

@Service
public class IngestPipelineService implements IngestJobHandler {
    private static final Logger LOG = LoggerFactory.getLogger(IngestPipelineService.class);
    private static final ParseRequest DEFAULTS = new ParseRequest(null, null, null, null, null, null);
    private static final int MAX_PARSE_RETRIES = 3;

    public record Approval(DocumentItem document, String jobId) {}
    public record RechunkResult(DocumentItem document, DocumentQualityReport quality, List<ChunkItem> chunks, String jobId) {}

    private final Repository repo;
    private final ObjectStore objects;
    private final DocStoreConnection store;
    private final IngestQueue queue;
    private final EmbeddingClient embedding;
    private final ParserRouter parser;
    private final OcrFixer ocrFixer;
    private final DistributedLock lock;
    private final ObjectMapper json;
    private final int workerMaxRetries;
    private final LayoutSnapshotStore layoutStore;
    private final DocumentQualityChecker qualityChecker;
    private final PreprocessReviewProperties reviewProperties;
    private OptionalMetadataEnricher enricher = new OptionalMetadataEnricher(com.ragworkbench.config.EnrichmentProperties.defaults());
    private SafeUrlFetcher urlFetcher = new SafeUrlFetcher(com.ragworkbench.config.UrlSubdocProperties.disabled());

    @Autowired(required = false)
    public void setEnricher(OptionalMetadataEnricher enricher) {
        if (enricher != null) this.enricher = enricher;
    }

    @Autowired(required = false)
    public void setUrlFetcher(SafeUrlFetcher urlFetcher) {
        if (urlFetcher != null) this.urlFetcher = urlFetcher;
    }

    @Autowired
    public IngestPipelineService(Repository repo, ObjectStore objects, DocStoreConnection store, IngestQueue queue,
                                 EmbeddingClient embedding, ParserRouter parser, OcrFixer ocrFixer,
                                 DistributedLock lock, ObjectMapper json, RagProperties properties,
                                 LayoutSnapshotStore layoutStore, DocumentQualityChecker qualityChecker,
                                 PreprocessReviewProperties reviewProperties) {
        this(repo, objects, store, queue, embedding, parser, ocrFixer, lock, json, properties.rocketmq().maxRetries(),
                true, layoutStore, qualityChecker, reviewProperties);
    }

    public IngestPipelineService(Repository repo, ObjectStore objects, DocStoreConnection store, IngestQueue queue,
                                 EmbeddingClient embedding, ParserRouter parser, OcrFixer ocrFixer,
                                 DistributedLock lock, ObjectMapper json, int workerMaxRetries, boolean startWorker) {
        this(repo, objects, store, queue, embedding, parser, ocrFixer, lock, json, workerMaxRetries, startWorker,
                new LayoutSnapshotStore(objects, json),
                new DocumentQualityChecker(PreprocessReviewProperties.defaults()),
                PreprocessReviewProperties.defaults());
    }

    public IngestPipelineService(Repository repo, ObjectStore objects, DocStoreConnection store, IngestQueue queue,
                                 EmbeddingClient embedding, ParserRouter parser, OcrFixer ocrFixer,
                                 DistributedLock lock, ObjectMapper json, int workerMaxRetries, boolean startWorker,
                                 LayoutSnapshotStore layoutStore, DocumentQualityChecker qualityChecker,
                                 PreprocessReviewProperties reviewProperties) {
        this.repo = repo;
        this.objects = objects;
        this.store = store;
        this.queue = queue;
        this.embedding = embedding;
        this.parser = parser;
        this.ocrFixer = ocrFixer;
        this.lock = lock;
        this.json = json;
        this.workerMaxRetries = Math.max(0, workerMaxRetries);
        this.layoutStore = layoutStore;
        this.qualityChecker = qualityChecker;
        this.reviewProperties = reviewProperties;
        if (startWorker) queue.start(this);
    }

    public String parse(String docId, ParseRequest options) {
        return lock.runWithLock(docId, () -> submit(requireDoc(docId), new ParseWork(options, null, null), null));
    }

    public String reparse(String chunkId, ParseRequest options, Integer dpi) {
        var initial = requireChunk(chunkId);
        return lock.runWithLock(initial.docId(), () -> {
            var doc = requireDoc(initial.docId());
            var current = requireChunk(chunkId);
            if (!doc.ext().equals("pdf") || IngestRecords.pages(current, repo.chunkPages(doc.id())).isEmpty()) {
                throw new RagException("REPARSE_POSITION_REQUIRED", "仅支持可确定原始页码的 PDF 分块。");
            }
            if (dpi != null && dpi <= 0) throw new RagException("INVALID_DPI", "渲染 DPI 必须为正数。");
            return submit(doc, new ParseWork(options, chunkId, dpi), null);
        });
    }

    /**
     * Re-chunks a document directly from its persisted canonical Layout JSON snapshot without invoking
     * ParserRouter, OcrFixer, or VLM OCR. Refuses silent overwrite when manual edits or published status exist
     * unless forceOverwrite=true is explicitly requested.
     */
    public RechunkResult rechunk(String docId, ParseRequest options, boolean forceOverwrite) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (isActive(queue.latest(docId)) || doc.status() == PARSING || doc.status() == INDEXING) throw busy();
            if (!forceOverwrite && (doc.status() == INDEXED || doc.status() == ARCHIVED || hasManualEdits(doc))) {
                throw error("MANUAL_EDITS_PROTECTED",
                        "文档已发布或存在人工修订，拒绝静默覆盖。请明确设置 forceOverwrite=true 或上传新版本。",
                        HttpStatus.CONFLICT, false);
            }
            final LayoutSnapshot snapshot;
            try {
                snapshot = layoutStore.load(doc.layoutSnapshotKey(), doc.id(), doc.sha256());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            var settings = options == null ? DEFAULTS : options;
            PipelineType nextType = settings.pipelineType() == null ? doc.pipelineType() : settings.pipelineType();
            var previous = repo.chunks(docId);
            var blocks = snapshot.toParsedBlocks();
            var scopedDoc = IngestRecords.withParse(doc, nextType, snapshot.parser(), nextType.value(), snapshot.pageCount());
            var replacementPages = new HashMap<String, List<Integer>>();
            var rechunked = Chunker.chunkBlocks(scopedDoc, blocks, settings, previous, replacementPages,
                    reviewProperties.tableMaxRowsPerChunk());
            if (rechunked.isEmpty()) {
                throw error("EMPTY_PARSE", "重新切片未生成有效分块。", HttpStatus.UNPROCESSABLE_ENTITY, false);
            }
            rechunked = IngestRecords.refreshSearchability(previous, rechunked);

            var check = qualityChecker.check(scopedDoc, snapshot, blocks, rechunked, false, false);
            var report = check.report();
            var annotated = check.annotatedChunks();
            String reportKey = persistQualityReport(report);

            ReviewMode mode = reviewProperties.effectiveMode(doc.reviewMode(), doc.name(), doc.department());
            boolean hasErrors = report.hasErrors();
            if (hasErrors) {
                var failed = IngestRecords.withCounts(
                        IngestRecords.transition(scopedDoc, PARSE_FAILED), annotated)
                        .withReviewAndArtifacts(mode, report.overallStatus(), report.issues().size(),
                                null, null, null, doc.layoutSnapshotKey(), reportKey);
                repo.saveDocument(failed, annotated, List.of(), replacementPages);
                return new RechunkResult(failed, report, annotated, null);
            }

            // Rechunk candidates never become searchable until approved & indexed; require review if manual/risk/published.
            boolean autoApprove = mode == ReviewMode.AUTO || (mode == ReviewMode.ON_RISK && !report.hasOpenReviewIssues());
            if (doc.status() == INDEXED || doc.status() == ARCHIVED) {
                autoApprove = false; // Re-chunking a previously published doc always produces a reviewable candidate first.
            }
            DocumentStatus nextStatus = autoApprove ? APPROVED : (report.hasOpenReviewIssues() ? REVIEWING : PARSED);
            Long approvedAt = autoApprove ? System.currentTimeMillis() : null;
            var updated = IngestRecords.withCounts(IngestRecords.transition(scopedDoc, nextStatus), annotated)
                    .withReviewAndArtifacts(mode, report.overallStatus(), report.issues().size(),
                            autoApprove ? "auto" : null, autoApprove ? "system:auto-quality-gate" : null, approvedAt,
                            doc.layoutSnapshotKey(), reportKey);
            repo.saveDocument(updated, annotated,
                    List.of(IngestRecords.edit(json, docId, "rechunk", previous.size(), annotated.size(), "从 Layout 快照重新切片")),
                    replacementPages);

            String jobId = autoApprove ? submit(updated, new IndexWork(null, true, updated.version()), null) : null;
            return new RechunkResult(updated, report, annotated, jobId);
        });
    }

    public DocumentQualityReport qualityReport(String docId) {
        var doc = requireDoc(docId);
        return layoutStore.loadQualityReport(doc.qualityReportKey()).orElseGet(() -> {
            var chunks = repo.chunks(docId);
            return qualityChecker.check(doc, null, null, chunks, false, false).report();
        });
    }

    public LayoutSnapshot layoutSnapshot(String docId) throws IOException {
        var doc = requireDoc(docId);
        return layoutStore.load(doc.layoutSnapshotKey(), doc.id(), doc.sha256());
    }

    public DocumentQualityReport recheckQuality(String docId) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (isActive(queue.latest(docId)) || doc.status() == PARSING || doc.status() == INDEXING) throw busy();
            var chunks = repo.chunks(docId);
            LayoutSnapshot snapshot = null;
            if (doc.layoutSnapshotKey() != null) {
                try {
                    snapshot = layoutStore.load(doc.layoutSnapshotKey(), doc.id(), doc.sha256());
                } catch (IOException | RuntimeException ignored) {
                    // Snapshot optional for legacy docs.
                }
            }
            var check = qualityChecker.check(doc, snapshot, snapshot == null ? null : snapshot.toParsedBlocks(), chunks, false, false);
            var report = check.report();
            var annotated = check.annotatedChunks();
            String reportKey = persistQualityReport(report);
            ReviewMode mode = reviewProperties.effectiveMode(doc.reviewMode(), doc.name(), doc.department());
            var updated = IngestRecords.withCounts(doc, annotated)
                    .withReviewAndArtifacts(mode, report.overallStatus(), report.issues().size(),
                            doc.approvalSource(), doc.approvedBy(), doc.approvedAt(),
                            doc.layoutSnapshotKey(), reportKey);
            repo.saveDocument(updated, annotated, List.of(), null);
            return report;
        });
    }

    public DocumentQualityReport acknowledgeIssue(String docId, String issueId, String operator) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (isActive(queue.latest(docId)) || doc.status() == PARSING || doc.status() == INDEXING) throw busy();
            var current = qualityReport(docId);
            boolean matched = false;
            var updatedIssues = new ArrayList<QualityIssue>(current.issues().size());
            String targetChunkId = null;
            for (var item : current.issues()) {
                if (item.id().equals(issueId)) {
                    if (item.severity() == QualitySeverity.ERROR) {
                        throw error("CANNOT_ACKNOWLEDGE_ERROR", "严重错误（ERROR）不可直接确认忽略，请修复或重新解析。",
                                HttpStatus.CONFLICT, false);
                    }
                    matched = true;
                    targetChunkId = item.chunkId();
                    updatedIssues.add(item.withStatus(QualityIssue.STATUS_ACKNOWLEDGED));
                } else {
                    updatedIssues.add(item);
                }
            }
            if (!matched) throw RagException.notFound("质量问题");

            int openReviews = (int) updatedIssues.stream()
                    .filter(i -> i.severity() == QualitySeverity.REVIEW && QualityIssue.STATUS_OPEN.equals(i.status())).count();
            int errors = (int) updatedIssues.stream().filter(i -> i.severity() == QualitySeverity.ERROR).count();
            int reviews = (int) updatedIssues.stream().filter(i -> i.severity() == QualitySeverity.REVIEW).count();
            int warnings = (int) updatedIssues.stream().filter(i -> i.severity() == QualitySeverity.WARNING).count();
            String overall = errors > 0 ? DocumentQualityReport.STATUS_ERROR
                    : openReviews > 0 ? DocumentQualityReport.STATUS_REVIEW_REQUIRED
                    : warnings > 0 ? DocumentQualityReport.STATUS_WARNING
                    : DocumentQualityReport.STATUS_PASSED;
            var nextReport = new DocumentQualityReport(current.docId(), current.docVersion(), current.parser(), current.ext(),
                    overall, errors, reviews, warnings, openReviews, updatedIssues, System.currentTimeMillis(),
                    openReviews == 0 ? "所有待复核问题已人工确认。" : "尚有 " + openReviews + " 项待复核问题。");
            String reportKey = persistQualityReport(nextReport);

            var chunks = repo.chunks(docId);
            var nextChunks = chunks;
            if (targetChunkId != null) {
                String chunkId = targetChunkId;
                boolean stillOpen = updatedIssues.stream().anyMatch(i -> chunkId.equals(i.chunkId())
                        && i.severity() == QualitySeverity.REVIEW && QualityIssue.STATUS_OPEN.equals(i.status()));
                if (!stillOpen) {
                    nextChunks = chunks.stream().map(c -> c.id().equals(chunkId)
                            ? IngestRecords.relocate(c, c.id(), c.ordinal(), c.parentId(), false, c.version())
                            : c).toList();
                }
            }
            String actor = operator == null || operator.isBlank() ? "reviewer" : operator.strip();
            var updated = IngestRecords.withCounts(doc, nextChunks)
                    .withReviewAndArtifacts(doc.reviewMode(), nextReport.overallStatus(), nextReport.issues().size(),
                            doc.approvalSource(), doc.approvedBy(), doc.approvedAt(),
                            doc.layoutSnapshotKey(), reportKey);
            repo.saveDocument(updated, nextChunks,
                    List.of(IngestRecords.edit(json, targetChunkId != null ? targetChunkId : docId,
                            "qualityAck", issueId, QualityIssue.STATUS_ACKNOWLEDGED, "人工确认无误(" + actor + ")")),
                    null);
            return nextReport;
        });
    }

    public Approval approve(String docId, boolean autoIndex) {
        return approve(docId, autoIndex, null, null);
    }

    public Approval approve(String docId, boolean autoIndex, Integer expectedVersion, String operator) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (expectedVersion != null && doc.version() != expectedVersion) {
                throw error("VERSION_MISMATCH",
                        "审批目标版本（v" + expectedVersion + "）与当前文档版本（v" + doc.version() + "）不一致，请刷新后重试。",
                        HttpStatus.CONFLICT, false);
            }
            var latest = queue.latest(docId);
            // Idempotent approval: if already approved & indexing (or already indexed with same version), reuse cleanly.
            if (doc.status() == INDEXING && isActive(latest) && latest.type() == JobType.INDEX) {
                return new Approval(doc, latest.jobId());
            }
            if (doc.status() == INDEXED && !isActive(latest)) {
                return new Approval(doc, null);
            }
            if (isActive(latest)) throw busy();
            if (doc.chunkCount() == 0) throw error("EMPTY_DOCUMENT", "请先解析文档。", HttpStatus.CONFLICT, false);

            // Enforce document-level publish gate: all ERROR and open REVIEW issues must be resolved/acknowledged first.
            var reportOpt = layoutStore.loadQualityReport(doc.qualityReportKey());
            if (reportOpt.isPresent()) {
                var report = reportOpt.get();
                if (report.hasErrors()) {
                    throw error("QUALITY_ERROR_BLOCKED", "文档存在未解决的严重质量错误（ERROR），禁止审批发布。",
                            HttpStatus.CONFLICT, false);
                }
                if (report.hasOpenReviewIssues() && doc.needsReviewCount() > 0) {
                    throw error("UNRESOLVED_QUALITY_ISSUES",
                            "尚有 " + report.openReviewCount() + " 项待人工复核异常未处理，请先修正或确认后再放行发布。",
                            HttpStatus.CONFLICT, false);
                }
            }

            if (doc.status() == APPROVED && !autoIndex) {
                return new Approval(doc, null);
            }
            long now = System.currentTimeMillis();
            String actor = operator == null || operator.isBlank() ? "manual-reviewer" : operator.strip();
            var approved = IngestRecords.transition(doc, APPROVED)
                    .withReviewAndArtifacts(doc.reviewMode(), doc.qualityStatus(), doc.qualityIssueCount(),
                            "manual", actor, now, doc.layoutSnapshotKey(), doc.qualityReportKey());
            repo.saveDocument(approved);
            String jobId = autoIndex
                    ? submit(approved, new IndexWork(null, doc.status() != INDEX_FAILED, approved.version()), null)
                    : null;
            return new Approval(approved, jobId);
        });
    }

    public String index(String docId, List<String> chunkIds) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            // Prevent bypassing approval via /reindex on unapproved documents.
            if (doc.status() == UPLOADED || doc.status() == PARSED || doc.status() == PARSE_FAILED
                    || doc.status() == REVIEWING) {
                throw error("DOCUMENT_NOT_APPROVED", "文档尚未审核通过，禁止通过重算索引绕过审批。", HttpStatus.CONFLICT, false);
            }
            if (chunkIds != null && !chunkIds.isEmpty()) {
                var ids = repo.chunks(docId).stream().map(ChunkItem::id).collect(Collectors.toSet());
                if (chunkIds.stream().anyMatch(id -> !ids.contains(id))) {
                    throw new RagException("INVALID_CHUNK_IDS", "分块不属于该文档。");
                }
            }
            return submit(doc, new IndexWork(doc.status() == INDEX_FAILED ? null : chunkIds, false, doc.version()), null);
        });
    }

    /**
     * Recovery hook for documents durably committed as APPROVED (e.g. auto-approved) whose INDEX message failed
     * to dispatch to RocketMQ or was lost before execution. Safe and idempotent to call repeatedly.
     */
    public int recoverPendingAutoIndexes() {
        int recovered = 0;
        for (var doc : repo.documents()) {
            if (doc.status() != APPROVED || !"auto".equals(doc.approvalSource())) continue;
            Boolean dispatched = lock.runWithLock(doc.id(), () -> {
                var current = repo.document(doc.id()).orElse(null);
                if (current == null || current.status() != APPROVED || !"auto".equals(current.approvalSource())) {
                    return false;
                }
                if (isActive(queue.latest(current.id()))) return false;
                submit(current, new IndexWork(null, true, current.version()), null);
                return true;
            });
            if (Boolean.TRUE.equals(dispatched)) recovered++;
        }
        return recovered;
    }

    private String submit(DocumentItem doc, IngestWork work, String handoffFromJobId) {
        var previous = queue.latest(doc.id());
        if (isActive(previous)) {
            if (handoffFromJobId == null || !handoffFromJobId.equals(previous.jobId())) {
                if (previous.type() == work.type()) return previous.jobId();
                throw busy();
            }
        }
        boolean parse = work.type() == JobType.PARSE;
        int retries = previous != null && previous.type() == work.type() && previous.state() == JobState.FAILED
                ? previous.retryCount() + 1 : 0;
        if (parse && retries > MAX_PARSE_RETRIES * (workerMaxRetries + 1)) {
            throw error("PARSE_RETRIES_EXHAUSTED", "解析重试次数已达上限。", HttpStatus.CONFLICT, false);
        }
        var next = IngestRecords.transition(doc, parse ? PARSING : INDEXING);
        var status = new ParseJobStatus(UUID.randomUUID().toString(), doc.id(), work.type(), JobState.QUEUED,
                parse ? JobStage.UPLOAD_CHECK : JobStage.EMBEDDING, 0, "等待任务执行", retries, null, null);
        repo.saveDocument(next);
        try {
            queue.enqueue(new IngestJob(status, work));
        } catch (RuntimeException e) {
            try {
                repo.saveDocument(doc);
            } catch (RuntimeException rollbackFailure) {
                e.addSuppressed(rollbackFailure);
            }
            throw e;
        }
        return status.jobId();
    }

    @Override
    public void handle(IngestJob job) throws IOException {
        var doc = requireDoc(job.status().docId());
        var previous = repo.chunks(doc.id());
        switch (job.work()) {
            case ParseWork work -> executeParse(job.status(), doc, previous, work);
            case IndexWork work -> executeIndex(job.status(), doc, previous, work);
        }
    }

    private void executeParse(ParseJobStatus status, DocumentItem doc, List<ChunkItem> previous, ParseWork work) throws IOException {
        stage(status, JobStage.UPLOAD_CHECK, 5, "读取原始文件");
        byte[] bytes = objects.getBytes(DocumentWorkbenchService.source(doc.id()));
        var options = work.options() == null ? DEFAULTS : work.options();
        var provenance = new HashMap<>(repo.chunkPages(doc.id()));
        List<Integer> pages = null;
        List<ChunkItem> affected = previous;
        if (work.chunkId() != null) {
            var target = previous.stream().filter(c -> c.id().equals(work.chunkId())).findFirst()
                    .orElseThrow(() -> RagException.notFound("分块"));
            var selected = new TreeSet<>(IngestRecords.pages(target, provenance));
            if (selected.isEmpty()) throw new RagException("REPARSE_POSITION_REQUIRED", "该分块缺少可定位的 PDF 页码。");
            int previousSize;
            do {
                previousSize = selected.size();
                IntStream.rangeClosed(selected.getFirst(), selected.getLast()).forEach(selected::add);
                for (var chunk : previous) {
                    var chunkPages = IngestRecords.pages(chunk, provenance);
                    if (chunkPages.stream().anyMatch(selected::contains)) selected.addAll(chunkPages);
                }
            } while (selected.size() != previousSize);
            pages = List.copyOf(selected);
            affected = previous.stream()
                    .filter(c -> IngestRecords.pages(c, provenance).stream().anyMatch(selected::contains)).toList();
        }
        PipelineType type = options.pipelineType() == null ? doc.pipelineType() : options.pipelineType();
        doc = IngestRecords.withParse(doc, type, doc.parser(), doc.chunker(), doc.pageCount());
        stage(status, JobStage.PARSER_ROUTE, 18, "解析文档");
        var parsed = parser.parse(doc, bytes, options, pages, work.dpi());
        if (parsed.routeReport() != null) {
            LOG.info("PDF routing for doc {}: effective={} parsers={} mineruCalls={} vlmPages={} degraded={} reason={}",
                    doc.id(), parsed.routeReport().effectiveParser(), parsed.routeReport().parsersUsed(),
                    parsed.routeReport().mineruCalls(), parsed.routeReport().vlmPageCalls(),
                    parsed.routeReport().degradedPages().size(), parsed.routeReport().routeReason());
        }
        var savedAssets = new ArrayList<String>();
        for (var asset : parsed.assets().entrySet()) {
            String name = asset.getKey();
            if (name.matches("(?i)[a-z0-9_-][a-z0-9_.-]*\\.[a-z0-9]+")) {
                objects.putBytes(doc.id() + "/assets/" + name, asset.getValue(), ObjectStore.mimeFor(name));
                savedAssets.add(name);
            }
        }
        doc = IngestRecords.withParse(doc, type, parsed.parser(), type.value(), parsed.pageCount());

        // Normalize reading order, merge split cross-page paragraphs, then merge cross-page tables.
        var ordered = ReadingOrderNormalizer.normalize(parsed.parser(), parsed.blocks());
        var paraMerged = com.ragworkbench.ingest.layout.CrossPageBoundaryMerger.mergeParagraphContinuations(ordered);
        stage(status, JobStage.TABLE_MERGE, 45, "合并跨页表格");
        var merged = TableMerger.mergeTables(paraMerged);
        stage(status, JobStage.OCR_FIX, 60, "校验识别文本");
        boolean fix = options.enableOcrFix() == null
                ? type == PipelineType.SCAN_OCR || parsed.parser().equals(ParserRouter.VLM) : options.enableOcrFix();
        var corrected = fix ? ocrFixer.fix(merged, parsed.reocr()) : new OcrFixer.Result(merged, List.of(), false);
        if (corrected.ocrFixSkipped()) LOG.info("OCR corrections rolled back for document {}", doc.id());

        // Persist canonical Layout JSON snapshot before chunking.
        LayoutSnapshot snapshot = null;
        String layoutSnapshotKey = doc.layoutSnapshotKey();
        if (pages == null) {
            snapshot = layoutStore.buildSnapshot(doc, parsed.parser(), parsed.pageCount(), options, fix,
                    corrected.blocks(), savedAssets, parsed.routeReport());
            layoutSnapshotKey = layoutStore.saveAndVerify(snapshot);
        } else {
            var spliced = layoutStore.trySplicePages(doc, pages, corrected.blocks(), savedAssets, parsed.routeReport());
            if (spliced.isPresent()) {
                snapshot = spliced.get();
                layoutSnapshotKey = layoutStore.saveAndVerify(snapshot);
            } else {
                // Do not overwrite whole snapshot with partial pages when safe merge cannot be guaranteed.
                LOG.info("Partial reparse for document {} could not safely merge into base Layout snapshot; invalidating old snapshot ref", doc.id());
                layoutSnapshotKey = null;
            }
        }

        stage(status, JobStage.CHUNKING, 80, "生成分块及质量检测");
        var replacementPages = new HashMap<String, List<Integer>>();
        var blocksForChunk = snapshot != null && pages == null ? snapshot.toParsedBlocks() : corrected.blocks();
        var replacements = Chunker.chunkBlocks(doc, blocksForChunk, options, affected, replacementPages,
                reviewProperties.tableMaxRowsPerChunk());
        if (replacements.isEmpty()) throw error("EMPTY_PARSE", "文件没有可入库的解析内容。", HttpStatus.UNPROCESSABLE_ENTITY, false);
        var chunks = pages == null ? replacements : splice(previous, affected, replacements, provenance, replacementPages);
        chunks = IngestRecords.refreshSearchability(previous, chunks);

        // Run unified DocumentQualityChecker (format- & parser-aware, including PDF mixed-page omission risks).
        var effectiveRouteReport = snapshot != null && snapshot.routeReport() != null
                ? snapshot.routeReport() : parsed.routeReport();
        var check = qualityChecker.check(doc, snapshot, blocksForChunk, chunks, corrected.ocrFixSkipped(),
                pages != null, effectiveRouteReport);
        var report = check.report();
        var annotatedChunks = check.annotatedChunks();
        String qualityReportKey = persistQualityReport(report);

        var edits = new ArrayList<ChunkEdit>();
        for (var change : corrected.changes()) {
            for (var chunk : annotatedChunks) {
                if (Boolean.TRUE.equals(chunk.meta().ocrFixed()) && chunk.content().contains(change.after())) {
                    edits.add(IngestRecords.edit(json, chunk.id(), "ocr", change.before(), change.after(), change.notes()));
                }
            }
        }

        // Apply three-mode review policy (with forced-manual high-risk protection).
        ReviewMode effectiveMode = reviewProperties.effectiveMode(doc.reviewMode(), doc.name(), doc.department());
        if (report.hasErrors()) {
            // Severe errors block auto-ingest in ALL modes (including AUTO)!
            var failed = IngestRecords.withCounts(
                    IngestRecords.transition(doc, PARSE_FAILED), annotatedChunks)
                    .withReviewAndArtifacts(effectiveMode, report.overallStatus(), report.issues().size(),
                            null, null, null, layoutSnapshotKey, qualityReportKey);
            repo.saveDocument(failed, annotatedChunks, edits, pages == null ? replacementPages : provenance);
            throw error("QUALITY_ERROR", report.summary() == null ? "文档质量检测发现严重错误，禁止入库。" : report.summary(),
                    HttpStatus.UNPROCESSABLE_ENTITY, false);
        }

        boolean partial = pages != null;
        boolean autoApprove = !partial && (effectiveMode == ReviewMode.AUTO
                || (effectiveMode == ReviewMode.ON_RISK && !report.hasOpenReviewIssues()));
        DocumentStatus targetStatus;
        String approvalSource = null;
        String approvedBy = null;
        Long approvedAt = null;
        if (autoApprove) {
            targetStatus = APPROVED;
            approvalSource = "auto";
            approvedBy = "system:auto-quality-gate";
            approvedAt = System.currentTimeMillis();
        } else if (partial || report.hasOpenReviewIssues() || annotatedChunks.stream().anyMatch(ChunkItem::needsReview)) {
            targetStatus = REVIEWING;
        } else {
            targetStatus = PARSED;
        }

        var updated = IngestRecords.withCounts(IngestRecords.transition(doc, targetStatus), annotatedChunks)
                .withReviewAndArtifacts(effectiveMode, report.overallStatus(), report.issues().size(),
                        approvalSource, approvedBy, approvedAt, layoutSnapshotKey, qualityReportKey);
        if (!partial && enricher != null) {
            updated = enricher.enrichIfAllowed(updated, annotatedChunks, false);
        }
        repo.saveDocument(updated, annotatedChunks, edits, pages == null ? replacementPages : provenance);
        if (!partial && urlFetcher != null && urlFetcher.properties().enabled()
                && Boolean.TRUE.equals(options.enableUrlSubdocs())
                && "pdf".equalsIgnoreCase(updated.ext())
                && updated.parentDocId() == null) {
            ingestUrlSubdocuments(updated, annotatedChunks);
        }
    }

    private void ingestUrlSubdocuments(DocumentItem parent, List<ChunkItem> parentChunks) {
        var urls = SafeUrlFetcher.extractUrls(
                parentChunks.stream().map(ChunkItem::content).toList(),
                urlFetcher.properties().maxLinksPerDoc());
        if (urls.isEmpty()) return;
        for (String url : urls) {
            try {
                var fetched = urlFetcher.fetch(url);
                String childId = UUID.randomUUID().toString();
                String childName = "subdoc-" + childId.substring(0, 8) + "." + fetched.ext();
                var meta = objects.putBytes(DocumentWorkbenchService.source(childId), fetched.bytes(), fetched.contentType());
                long now = System.currentTimeMillis();
                // Inherit parent ACL (department, accessRoles, reviewMode) strictly; never expand visibility.
                var child = new DocumentItem(childId, childName, fetched.ext(), meta.contentLength(), meta.sha256(), 1,
                        UPLOADED, ParserRouter.defaultPipeline(fetched.ext()), null, null, null, 0, 0, null,
                        parent.department(), parent.accessRoles(), now, now)
                        .withReviewAndArtifacts(parent.reviewMode(), null, null, null, null, null, null, null)
                        .withParent(parent.id(), fetched.finalUrl());
                repo.insertDocument(child);
                var parsingChild = IngestRecords.transition(child, PARSING);
                repo.saveDocument(parsingChild);
                var childStatus = new ParseJobStatus(UUID.randomUUID().toString(), childId, JobType.PARSE,
                        JobState.RUNNING, JobStage.UPLOAD_CHECK, 0, "解析子文档", 0, null, null);
                // Strictly depth 1: child.parentDocId() != null AND enableUrlSubdocs=false.
                try {
                    executeParse(childStatus, parsingChild, List.of(), new ParseWork(DEFAULTS, null, null));
                } catch (IOException | RuntimeException parseErr) {
                    repo.saveDocument(com.ragworkbench.shared.DocumentStateMachine.transition(
                            parsingChild, PARSE_FAILED, System.currentTimeMillis(), parseErr.getMessage()));
                    throw parseErr;
                }
            } catch (IOException | RuntimeException error) {
                LOG.warn("URL_SUBDOC_FETCH_FAILED parentDocId={} url={} error={}",
                        parent.id(), url, error.getMessage());
            }
        }
    }

    public DocumentItem updateEnrichment(String docId, String summary, List<String> keywords, boolean retry) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (isActive(queue.latest(docId)) || doc.status() == PARSING || doc.status() == INDEXING) throw busy();
            DocumentItem next;
            if (summary != null || keywords != null) {
                next = enricher.applyManual(doc, summary, keywords);
            } else if (retry) {
                next = enricher.enrichIfAllowed(doc, repo.chunks(docId), true);
            } else {
                throw new RagException("INVALID_REQUEST", "请提供 summary/keywords 或设置 retry=true。");
            }
            repo.saveDocument(next);
            return next;
        });
    }

    private String persistQualityReport(DocumentQualityReport report) {
        try {
            return layoutStore.saveQualityReport(report);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private boolean hasManualEdits(DocumentItem doc) {
        if (repo instanceof com.ragworkbench.storage.repo.MockRepository mockRepo) {
            return mockRepo.chunkEdits(doc.id()).stream()
                    .anyMatch(e -> Set.of("content", "headingPath", "merge", "split").contains(e.field()));
        }
        return doc.status() == REVIEWING;
    }

    private static List<ChunkItem> splice(List<ChunkItem> previous, List<ChunkItem> affected, List<ChunkItem> replacement,
                                         Map<String, List<Integer>> provenance, Map<String, List<Integer>> replacementPages) {
        var removed = affected.stream().map(ChunkItem::id).collect(Collectors.toSet());
        var old = previous.stream().collect(Collectors.toMap(ChunkItem::id, c -> c));
        int first = affected.getFirst().ordinal();
        var result = new ArrayList<>(previous.stream().filter(c -> c.ordinal() < first).toList());
        var tail = previous.stream().filter(c -> c.ordinal() >= first && !removed.contains(c.id())).toList();
        var ids = new HashMap<String, String>();
        for (var chunk : replacement) {
            String id = chunk.id();
            ids.put(id, old.containsKey(id) && !removed.contains(id) ? UUID.randomUUID().toString() : id);
        }
        removed.removeAll(ids.values());
        int ordinal = result.isEmpty() ? 0 : result.getLast().ordinal();
        int upper = tail.isEmpty() ? Integer.MAX_VALUE : tail.getFirst().ordinal();
        for (int i = 0; i < replacement.size(); i++) {
            var chunk = replacement.get(i);
            String id = ids.get(chunk.id()), parent = ids.get(chunk.parentId());
            int available = upper - (replacement.size() - i);
            ordinal = chunk.ordinal() > ordinal && chunk.ordinal() <= available ? chunk.ordinal() : ordinal + 1;
            var prior = old.get(id);
            boolean changed = prior != null && (!Objects.equals(parent, prior.parentId()) || prior.ordinal() != ordinal || !prior.needsReview());
            int version = changed && prior.version() == chunk.version() ? chunk.version() + 1 : chunk.version();
            result.add(IngestRecords.relocate(chunk, id, ordinal, parent, true, version));
            provenance.put(id, replacementPages.getOrDefault(chunk.id(), List.of()));
        }
        for (var chunk : tail) {
            ordinal = Math.max(ordinal + 1, chunk.ordinal());
            String parent = removed.contains(chunk.parentId()) ? null : chunk.parentId();
            if (ordinal == chunk.ordinal() && Objects.equals(parent, chunk.parentId())) result.add(chunk);
            else result.add(IngestRecords.relocate(chunk, chunk.id(), ordinal, parent, chunk.needsReview(), chunk.version() + 1));
        }
        return List.copyOf(result);
    }

    private void executeIndex(ParseJobStatus status, DocumentItem doc, List<ChunkItem> previous, IndexWork work) {
        // Guard against stale/late index messages when doc version changed or doc was archived/deleted.
        if (work.expectedDocVersion() != null && doc.version() != work.expectedDocVersion()) {
            LOG.info("Skipping stale index job {} for doc {} (expected v{}, actual v{})",
                    status.jobId(), doc.id(), work.expectedDocVersion(), doc.version());
            return;
        }
        var indexed = store.versionsByDoc(doc.id());
        var allIds = previous.stream().map(ChunkItem::id).collect(Collectors.toSet());
        var explicit = work.chunkIds() == null ? Set.<String>of() : new HashSet<>(work.chunkIds());
        boolean resuming = status.retryCount() > 0 || status.stage() == JobStage.ES_WRITE || status.stage() == JobStage.MILVUS_WRITE;
        boolean incremental = !resuming && (work.chunkIds() != null || Boolean.TRUE.equals(work.incremental()));
        var selected = incremental ? previous.stream().filter(c -> explicit.contains(c.id())
                || !Objects.equals(c.version(), indexed.get(c.id()))).toList() : previous;
        stage(status, JobStage.EMBEDDING, 30, "生成分块向量");
        var vectors = selected.isEmpty() ? List.<float[]>of() : embedding.embed(selected.stream().map(ChunkItem::contentForEmbed).toList());
        var parents = previous.stream().map(ChunkItem::parentId).filter(Objects::nonNull).collect(Collectors.toSet());
        var rows = new ArrayList<IndexedChunk>(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            var chunk = selected.get(i);
            rows.add(new IndexedChunk(chunk, vectors.get(i), doc.department(), doc.accessRoles(), !parents.contains(chunk.id())));
        }
        stage(status, JobStage.ES_WRITE, 65, "更新 Elasticsearch");
        store.upsertChunks(rows, () -> stage(status, JobStage.MILVUS_WRITE, 85, "更新 Milvus"));
        var deleted = indexed.keySet().stream().filter(id -> !allIds.contains(id)).toList();
        if (!deleted.isEmpty()) store.deleteChunks(deleted);
        if (incremental && selected.size() < previous.size() && (doc.department() != null || doc.accessRoles() != null)) {
            var written = selected.stream().map(ChunkItem::id).collect(Collectors.toSet());
            var kept = previous.stream().map(ChunkItem::id).filter(id -> !written.contains(id)).toList();
            long synced = store.updateAccess(doc.id(), new DocumentAccess(doc.department(), doc.accessRoles()), kept);
            if (synced < kept.size()) throw error("ACL_INDEX_INCOMPLETE", "索引分块不完整，请重新入库。", HttpStatus.CONFLICT, true);
        }
        // Re-check document still exists & matches version before publishing INDEXED.
        var latestDoc = repo.document(doc.id()).orElse(null);
        if (latestDoc == null || latestDoc.version() != doc.version()) {
            store.deleteByDoc(doc.id());
            return;
        }
        repo.saveDocument(IngestRecords.transition(latestDoc, INDEXED));
    }

    @Override
    public void afterCommit(IngestJob job) {
        if (job.status().type() == JobType.PARSE) {
            String docId = job.status().docId();
            lock.runWithLock(docId, () -> {
                var current = repo.document(docId).orElse(null);
                if (current == null || current.status() != APPROVED || !"auto".equals(current.approvalSource())) {
                    return;
                }
                submit(current, new IndexWork(null, true, current.version()), job.status().jobId());
            });
            return;
        }
        if (job.status().type() != JobType.INDEX) return;
        var indexed = repo.document(job.status().docId()).orElse(null);
        if (indexed == null || indexed.status() != INDEXED && indexed.status() != ARCHIVED) return;
        lock.runWithLock("ingest-archive:" + indexed.name(), () -> {
            var documents = repo.documents();
            var newest = documents.stream().filter(d -> d.name().equals(indexed.name()) && d.status() == INDEXED)
                    .max(Comparator.comparingInt(DocumentItem::version)).orElse(null);
            if (newest == null) return;
            for (var candidate : documents) {
                if (!olderIndexed(newest, candidate)) continue;
                lock.runWithLock(candidate.id(), () -> repo.document(candidate.id()).ifPresent(current -> {
                    if (olderIndexed(newest, current)) repo.saveDocument(IngestRecords.transition(current, ARCHIVED));
                }));
            }
        });
    }

    private static boolean olderIndexed(DocumentItem newest, DocumentItem candidate) {
        return newest.name().equals(candidate.name()) && candidate.status() == INDEXED
                && candidate.version() < newest.version();
    }

    private void stage(ParseJobStatus status, JobStage stage, int progress, String message) {
        queue.update(new ParseJobStatus(status.jobId(), status.docId(), status.type(), JobState.RUNNING, stage,
                progress, message, status.retryCount(), status.startedAt(), null));
    }

    private DocumentItem requireDoc(String docId) {
        return repo.document(docId).orElseThrow(() -> RagException.notFound("文档"));
    }

    private ChunkItem requireChunk(String id) {
        return repo.chunk(id).orElseThrow(() -> RagException.notFound("分块"));
    }

    private static boolean isActive(ParseJobStatus status) {
        return status != null && (status.state() == JobState.QUEUED || status.state() == JobState.RUNNING);
    }

    private static RagException busy() {
        return error("JOB_ALREADY_RUNNING", "文档已有排队或运行中的任务。", HttpStatus.CONFLICT, true);
    }
}
