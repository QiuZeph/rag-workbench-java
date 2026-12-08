package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.JobStage;
import com.ragworkbench.contract.JobState;
import com.ragworkbench.contract.JobType;
import com.ragworkbench.contract.ParseJobStatus;
import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.queue.IndexWork;
import com.ragworkbench.storage.queue.IngestJob;
import com.ragworkbench.storage.queue.IngestJobHandler;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.queue.IngestWork;
import com.ragworkbench.storage.queue.ParseWork;
import com.ragworkbench.storage.repo.ChunkEdit;
import com.ragworkbench.storage.repo.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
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

    @Autowired
    public IngestPipelineService(Repository repo, ObjectStore objects, DocStoreConnection store, IngestQueue queue,
                                 EmbeddingClient embedding, ParserRouter parser, OcrFixer ocrFixer,
                                 DistributedLock lock, ObjectMapper json, RagProperties properties) {
        this(repo, objects, store, queue, embedding, parser, ocrFixer, lock, json, properties.rocketmq().maxRetries(), true);
    }

    public IngestPipelineService(Repository repo, ObjectStore objects, DocStoreConnection store, IngestQueue queue,
                                 EmbeddingClient embedding, ParserRouter parser, OcrFixer ocrFixer,
                                 DistributedLock lock, ObjectMapper json, int workerMaxRetries, boolean startWorker) {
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
        if (startWorker) queue.start(this);
    }

    public String parse(String docId, ParseRequest options) {
        return lock.runWithLock(docId, () -> submit(requireDoc(docId), new ParseWork(options, null, null)));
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
            return submit(doc, new ParseWork(options, chunkId, dpi));
        });
    }

    public Approval approve(String docId, boolean autoIndex) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (isActive(queue.latest(docId))) throw busy();
            if (doc.chunkCount() == 0) throw error("EMPTY_DOCUMENT", "请先解析文档。", HttpStatus.CONFLICT, false);
            var approved = IngestRecords.transition(doc, APPROVED);
            repo.saveDocument(approved);
            String jobId = autoIndex ? submit(approved, new IndexWork(null, doc.status() != INDEX_FAILED)) : null;
            return new Approval(approved, jobId);
        });
    }

    public String index(String docId, List<String> chunkIds) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDoc(docId);
            if (doc.status() == REVIEWING && store.versionsByDoc(docId).isEmpty()) {
                throw error("DOCUMENT_NOT_APPROVED", "首次索引前需要审核通过。", HttpStatus.CONFLICT, false);
            }
            if (chunkIds != null && !chunkIds.isEmpty()) {
                var ids = repo.chunks(docId).stream().map(ChunkItem::id).collect(Collectors.toSet());
                if (chunkIds.stream().anyMatch(id -> !ids.contains(id))) {
                    throw new RagException("INVALID_CHUNK_IDS", "分块不属于该文档。");
                }
            }
            return submit(doc, new IndexWork(doc.status() == INDEX_FAILED ? null : chunkIds, false));
        });
    }

    private String submit(DocumentItem doc, IngestWork work) {
        var previous = queue.latest(doc.id());
        if (isActive(previous)) {
            if (previous.type() == work.type()) return previous.jobId();
            throw busy();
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
            // Replace one continuous page range without discarding pages shared with other chunks.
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
        for (var asset : parsed.assets().entrySet()) {
            String name = asset.getKey();
            if (name.matches("(?i)[a-z0-9_-][a-z0-9_.-]*\\.[a-z0-9]+")) {
                objects.putBytes(doc.id() + "/assets/" + name, asset.getValue(), ObjectStore.mimeFor(name));
            }
        }
        doc = IngestRecords.withParse(doc, type, parsed.parser(), type.value(), parsed.pageCount());
        stage(status, JobStage.TABLE_MERGE, 45, "合并跨页表格");
        var merged = TableMerger.mergeTables(parsed.blocks());
        stage(status, JobStage.OCR_FIX, 60, "校验识别文本");
        boolean fix = options.enableOcrFix() == null
                ? type == PipelineType.SCAN_OCR || parsed.parser().equals(ParserRouter.VLM) : options.enableOcrFix();
        var corrected = fix ? ocrFixer.fix(merged, parsed.reocr()) : new OcrFixer.Result(merged, List.of(), false);
        if (corrected.ocrFixSkipped()) LOG.info("OCR corrections rolled back for document {}", doc.id());
        stage(status, JobStage.CHUNKING, 80, "生成分块及溯源坐标");
        var replacementPages = new HashMap<String, List<Integer>>();
        var replacements = Chunker.chunkBlocks(doc, corrected.blocks(), options, affected, replacementPages);
        if (replacements.isEmpty()) throw error("EMPTY_PARSE", "文件没有可入库的解析内容。", HttpStatus.UNPROCESSABLE_ENTITY, false);
        var chunks = pages == null ? replacements : splice(previous, affected, replacements, provenance, replacementPages);
        chunks = IngestRecords.refreshSearchability(previous, chunks);
        var edits = new ArrayList<ChunkEdit>();
        for (var change : corrected.changes()) {
            for (var chunk : chunks) {
                if (Boolean.TRUE.equals(chunk.meta().ocrFixed()) && chunk.content().contains(change.after())) {
                    edits.add(IngestRecords.edit(json, chunk.id(), "ocr", change.before(), change.after(), change.notes()));
                }
            }
        }
        DocumentStatus targetStatus = type == PipelineType.SCAN_OCR || chunks.stream().anyMatch(ChunkItem::needsReview) ? REVIEWING : PARSED;
        var updated = IngestRecords.withCounts(IngestRecords.transition(doc, targetStatus), chunks);
        repo.saveDocument(updated, chunks, edits, pages == null ? replacementPages : provenance);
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
            // ES updates by document while Milvus uses the supplied set.
            if (synced < kept.size()) throw error("ACL_INDEX_INCOMPLETE", "索引分块不完整，请重新入库。", HttpStatus.CONFLICT, true);
        }
        repo.saveDocument(IngestRecords.transition(doc, INDEXED));
    }

    @Override
    public void afterCommit(IngestJob job) {
        if (job.status().type() != JobType.INDEX) return;
        var indexed = repo.document(job.status().docId()).orElse(null);
        if (indexed == null || indexed.status() != INDEXED && indexed.status() != ARCHIVED) return;
        // The coordinator releases the job's document lock before this hook takes the name lock.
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
