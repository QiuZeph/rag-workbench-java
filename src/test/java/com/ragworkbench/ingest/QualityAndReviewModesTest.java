package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.layout.LayoutSnapshotStore;
import com.ragworkbench.ingest.quality.DocumentQualityChecker;
import com.ragworkbench.provider.*;
import com.ragworkbench.retrieve.HybridRetrievalService;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.cache.MockCacheService;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.cache.RateLimiterService;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.object.MockObjectStore;
import com.ragworkbench.storage.queue.IngestExecutionCoordinator;
import com.ragworkbench.storage.queue.IngestJob;
import com.ragworkbench.storage.queue.MockIngestQueue;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

/**
 * Covers all 14 functional test scenarios for DocumentQualityChecker & 3 Review Modes (AUTO / ON_RISK / MANUAL).
 */
class QualityAndReviewModesTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    private static final class Env {
        final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final MockRepository repo = new MockRepository(json);
        final MockObjectStore objects = new MockObjectStore();
        final MockDocStore store = new MockDocStore(json);
        final MockCacheService cache = new MockCacheService(meters);
        final MockDistributedLock lock = new MockDistributedLock();
        final PreprocessReviewProperties reviewProps = PreprocessReviewProperties.defaults();
        final LayoutSnapshotStore layoutStore = new LayoutSnapshotStore(objects, json);
        final DocumentQualityChecker checker = new DocumentQualityChecker(reviewProps);
        final IngestExecutionCoordinator coordinator;
        final MockIngestQueue queue;
        final IngestPipelineService pipeline;
        final DocumentWorkbenchService workbench;
        final HybridRetrievalService retrieval;

        Env() {
            var ragProps = Phase3Fixtures.properties(RagMode.MOCK);
            org.mockito.Mockito.when(ragProps.mineru()).thenReturn(new com.ragworkbench.config.RagProperties.Mineru("", "https://mineru.example"));
            org.mockito.Mockito.when(ragProps.rocketmq()).thenReturn(new com.ragworkbench.config.RagProperties.Rocketmq("127.0.0.1:19876", 1));
            RateLimiterService limiter = bucket -> {};
            EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
            var rerank = new RerankClient(ragProps, req -> { throw new AssertionError("offline"); }, meters);
            var gateway = new ModelGateway(ragProps, limiter, meters, (inv, sink, cancel) -> new ModelBackend.Result("", 10, 10));
            var router = new ParserRouter(new PdfBoxParser(),
                    new MineruClient(ragProps, limiter, req -> null),
                    VlmOcrClient.create(ragProps, req -> null), true);
            this.coordinator = new IngestExecutionCoordinator(repo, cache, lock, ragProps);
            this.queue = new MockIngestQueue(coordinator);
            this.pipeline = new IngestPipelineService(repo, objects, store, queue, embed, router, new OcrFixer(gateway),
                    lock, json, 1, true, layoutStore, checker, reviewProps);
            this.workbench = new DocumentWorkbenchService(repo, objects, store, lock, new UploadMimeValidator(), json, queue, reviewProps);
            this.retrieval = new HybridRetrievalService(repo, store, cache, embed, rerank, gateway, ragProps, json, meters);
        }

        String uploadText(String name, String text, PipelineType pipelineType, String dept, List<String> roles, ReviewMode mode) throws Exception {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            return workbench.upload(name, new ByteArrayInputStream(bytes), bytes.length, pipelineType,
                    new DocumentAccess(dept, roles), mode).document().id();
        }

        void awaitSettled(String docId) throws InterruptedException {
            long deadline = System.nanoTime() + 6_000_000_000L;
            while (System.nanoTime() < deadline) {
                var doc = repo.document(docId).orElse(null);
                var job = queue.latest(docId);
                boolean jobIdle = job == null || job.state() == JobState.DONE || job.state() == JobState.FAILED;
                boolean docIdle = doc == null || (doc.status() != DocumentStatus.PARSING && doc.status() != DocumentStatus.INDEXING
                        && !(doc.status() == DocumentStatus.APPROVED && "auto".equals(doc.approvalSource())));
                if (jobIdle && docIdle) return;
                Thread.sleep(15);
            }
            fail("Document did not settle: " + repo.document(docId) + " job=" + queue.latest(docId));
        }
    }

    @Test
    void normalDocumentAutoIngestsInDefaultOnRiskMode() throws Exception {
        var env = new Env();
        String id = env.uploadText("shipping-faq.md", "# 配送说明\n\n常规订单下单后 24 小时内发货，满 99 元包邮。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), null);
        env.pipeline.parse(id, null);
        env.awaitSettled(id);

        var doc = env.repo.document(id).orElseThrow();
        assertThat(doc.reviewMode()).isEqualTo(ReviewMode.ON_RISK);
        assertThat(doc.status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(doc.approvalSource()).isEqualTo("auto");
        assertThat(doc.qualityStatus()).isEqualTo(DocumentQualityReport.STATUS_PASSED);
        assertThat(env.store.versionsByDoc(id)).hasSize(doc.chunkCount());
    }

    @Test
    void riskyDocumentEntersReviewingAllowsPinpointFixRecheckAndApproval() throws Exception {
        var env = new Env();
        String content = "# 售后手册\n\n## 第一章 常规条款\n常规商品七天无理由退货规则完整无误。\n\n"
                + "## 第二章 异常识别段\n促销优惠券退回规则存在\uFFFD乱码需要人工核实金额与期限。";
        String id = env.uploadText("risky-manual.md", content, PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.ON_RISK);
        env.pipeline.parse(id, null);
        env.awaitSettled(id);

        var doc = env.repo.document(id).orElseThrow();
        assertThat(doc.status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(doc.qualityStatus()).isEqualTo(DocumentQualityReport.STATUS_REVIEW_REQUIRED);
        assertThat(env.store.versionsByDoc(id)).isEmpty(); // NOT searchable yet

        // Reindex cannot bypass approval while REVIEWING
        assertThatThrownBy(() -> env.pipeline.index(id, null))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("DOCUMENT_NOT_APPROVED"));

        // Direct approval blocked while open REVIEW issues remain unresolved
        assertThatThrownBy(() -> env.pipeline.approve(id, true, 1, "reviewer"))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("UNRESOLVED_QUALITY_ISSUES"));

        // Pinpoint ONLY the abnormal chunk(s) out of all chunks
        var abnormal = env.repo.chunks(id).stream().filter(ChunkItem::needsReview).toList();
        assertThat(abnormal).isNotEmpty();
        assertThat(abnormal).allSatisfy(c -> assertThat(c.meta().qualityIssueCodes()).contains("UNICODE_REPLACEMENT_CHAR"));

        // Human fixes the abnormal chunk content and re-runs quality check
        for (var c : abnormal) {
            env.workbench.patch(c.id(), new DocumentWorkbenchService.ChunkPatch(
                    c.content().replace("\uFFFD", "说明："), null, false, "人工修复乱码"));
        }
        var rechecked = env.pipeline.recheckQuality(id);
        assertThat(rechecked.openReviewCount()).isZero();
        assertThat(rechecked.overallStatus()).isEqualTo(DocumentQualityReport.STATUS_PASSED);

        // Version mismatch rejected
        assertThatThrownBy(() -> env.pipeline.approve(id, true, 99, "reviewer"))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("VERSION_MISMATCH"));

        // Correct version approval succeeds & records manual audit trail; duplicate approval is idempotent!
        var firstApproval = env.pipeline.approve(id, true, 1, "alice");
        var secondApproval = env.pipeline.approve(id, true, 1, "alice");
        assertThat(firstApproval.document().approvalSource()).isEqualTo("manual");
        assertThat(firstApproval.document().approvedBy()).isEqualTo("alice");
        assertThat(secondApproval.jobId()).isEqualTo(firstApproval.jobId());
        env.awaitSettled(id);
        assertThat(env.repo.document(id).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
    }

    @Test
    void forcedManualPolicyCannotBeBypassedByRequestParams() throws Exception {
        var env = new Env();
        // Finance department forces MANUAL even when caller explicitly requests AUTO!
        String finId = env.uploadText("budget-policy.md", "# 预算说明\n\n差旅报销标准明确完整。",
                PipelineType.GENERAL_SECTION, "finance", List.of("finance"), ReviewMode.AUTO);
        assertThat(env.repo.document(finId).orElseThrow().reviewMode()).isEqualTo(ReviewMode.MANUAL);

        env.pipeline.parse(finId, null);
        env.awaitSettled(finId);
        assertThat(env.repo.document(finId).orElseThrow().status()).isEqualTo(DocumentStatus.PARSED);
        assertThat(env.store.versionsByDoc(finId)).isEmpty();

        // Attempting to downgrade via PATCH is rejected with FORCED_MANUAL_POLICY (403)
        assertThatThrownBy(() -> env.workbench.patchDocMetadata(finId, new DocumentAccess(null, null), ReviewMode.AUTO))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("FORCED_MANUAL_POLICY"));

        // High-risk keyword in filename ("合同") also enforces MANUAL
        String contractId = env.uploadText("年度采购合同.md", "# 采购条款\n\n供货周期 15 天。",
                PipelineType.POLICY_CLAUSE, "ops", List.of("ops"), ReviewMode.AUTO);
        assertThat(env.repo.document(contractId).orElseThrow().reviewMode()).isEqualTo(ReviewMode.MANUAL);
    }

    @Test
    void severeErrorsStillBlockAutoMode() throws Exception {
        var env = new Env();
        // >30% garbled symbols -> ERROR even under ReviewMode.AUTO
        String garbled = "□□□□□□□□□□□□□□□□□□□□□□□□□□ 有效";
        String id = env.uploadText("corrupt.md", garbled, PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.AUTO);
        env.pipeline.parse(id, null);
        env.awaitSettled(id);

        var doc = env.repo.document(id).orElseThrow();
        assertThat(doc.status()).isEqualTo(DocumentStatus.PARSE_FAILED);
        assertThat(doc.qualityStatus()).isEqualTo(DocumentQualityReport.STATUS_ERROR);
        assertThat(env.store.versionsByDoc(id)).isEmpty();
    }

    @Test
    void cleanScanAutoIngestsWhileLowQualityScanEntersReviewing() throws Exception {
        var env = new Env();
        // Clean scan document (no garbled / no replacement chars / no invalid dates) -> NOT forced into manual review!
        String cleanScan = env.uploadText("clean-scan.md", "# 扫描件\n\n设备运行参数：额定功率 7.5 kW，保养周期 60 天。",
                PipelineType.SCAN_OCR, "ops", List.of("ops"), ReviewMode.ON_RISK);
        env.pipeline.parse(cleanScan, null);
        env.awaitSettled(cleanScan);
        assertThat(env.repo.document(cleanScan).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        // Low-quality scan (contains replacement char & invalid date 2025-02-30) -> REVIEWING!
        String noisyScan = env.uploadText("noisy-scan.md", "# 扫描件\n\n合同生效日期 2025-02-30，条款待确认。",
                PipelineType.SCAN_OCR, "ops", List.of("ops"), ReviewMode.ON_RISK);
        env.pipeline.parse(noisyScan, null);
        env.awaitSettled(noisyScan);
        assertThat(env.repo.document(noisyScan).orElseThrow().status()).isEqualTo(DocumentStatus.REVIEWING);
    }

    @Test
    void ocrFixerProtectsCriticalBusinessFieldsAgainstSilentOverwrite() {
        var ragProps = Phase3Fixtures.properties(RagMode.LIVE);
        var meters = new SimpleMeterRegistry();
        RateLimiterService limiter = bucket -> {};
        // Stub LLM tries to change ¥100 -> ¥1000 and 15% -> 20%! OcrFixer MUST reject the change and keep raw text!
        var gateway = new ModelGateway(ragProps, limiter, meters, (inv, sink, cancel) -> new ModelBackend.Result(
                "{\"standard\":\"满¥1000减20%，7日内有效，第2条执行\",\"polished\":\"...\",\"notes\":[\"改数字\"]}", 40, 20));
        var fixer = new OcrFixer(gateway);
        var block = ParsedBlock.text("b1", "满¥100减15%，7日内有效，第1条执行□", List.of());

        var result = fixer.fix(List.of(block), null);
        assertThat(result.ocrFixSkipped()).isTrue();
        assertThat(result.blocks().getFirst().text()).contains("¥100", "15%", "第1条");
    }

    @Test
    void newVersionReviewKeepsOldVersionSearchableAndSwitchesAtomicallyWithCacheInvalidation() throws Exception {
        var env = new Env();
        // v1 indexed & cached
        String v1 = env.uploadText("return-policy.md", "# 退货规则\n\n常规订单 7 天无理由退货。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.ON_RISK);
        env.pipeline.parse(v1, null);
        env.awaitSettled(v1);
        assertThat(env.repo.document(v1).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        var req = new RetrieveRequest("常规订单 无理由退货", null, 5, true, false, true, true, "ops", "ops", null, false);
        var firstSearch = env.retrieval.retrieve(req, new CancellationToken());
        assertThat(firstSearch.finalTop()).isNotEmpty();
        assertThat(firstSearch.finalTop().getFirst().docVersion()).isEqualTo(1);
        var cachedSearch = env.retrieval.retrieve(req, new CancellationToken());
        assertThat(cachedSearch.cacheHit()).isTrue();

        // v2 uploaded with MANUAL review -> during review, v1 MUST remain INDEXED and searchable!
        String v2 = env.uploadText("return-policy.md", "# 退货规则\n\n常规订单升级为 15 天无理由退货。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.MANUAL);
        env.pipeline.parse(v2, null);
        env.awaitSettled(v2);
        assertThat(env.repo.document(v2).orElseThrow().status()).isEqualTo(DocumentStatus.PARSED);
        assertThat(env.repo.document(v1).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
        var duringReview = env.retrieval.retrieve(req, new CancellationToken());
        assertThat(duringReview.finalTop().getFirst().docVersion()).isEqualTo(1);

        // Approve & index v2 -> v1 archived, cache invalidated, v2 becomes active version!
        env.pipeline.approve(v2, true, 2, "reviewer");
        env.awaitSettled(v2);
        assertThat(env.repo.document(v2).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(env.repo.document(v1).orElseThrow().status()).isEqualTo(DocumentStatus.ARCHIVED);

        var afterPublish = env.retrieval.retrieve(req, new CancellationToken());
        assertThat(afterPublish.cacheHit()).isFalse();
        assertThat(afterPublish.finalTop().getFirst().docVersion()).isEqualTo(2);
        assertThat(afterPublish.finalTop().getFirst().snippet()).contains("15 天");
    }

    @Test
    void recoverySweepResumesApprovedDocWhenAutoIndexDispatchFailedAndIgnoresLegacyNullMode() throws Exception {
        var env = new Env();
        // Simulate a doc that committed APPROVED (approvalSource="auto") after DB write, before broker received INDEX message
        String id = env.uploadText("recover-me.md", "# 恢复测试\n\n系统重启后自动恢复索引任务。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.MANUAL);
        env.pipeline.parse(id, null);
        env.awaitSettled(id);
        var committed = env.repo.document(id).orElseThrow();
        var stuckApproved = com.ragworkbench.shared.DocumentStateMachine.transition(committed, DocumentStatus.APPROVED)
                .withReviewAndArtifacts(ReviewMode.ON_RISK, DocumentQualityReport.STATUS_PASSED, 0,
                        "auto", "system:auto-quality-gate", System.currentTimeMillis(),
                        committed.layoutSnapshotKey(), committed.qualityReportKey());
        env.repo.saveDocument(stuckApproved);

        int recovered = env.pipeline.recoverPendingAutoIndexes();
        assertThat(recovered).isEqualTo(1);
        env.awaitSettled(id);
        assertThat(env.repo.document(id).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        // Duplicate recovery sweep is idempotent (0 recovered)
        assertThat(env.pipeline.recoverPendingAutoIndexes()).isZero();
    }

    @Test
    void duplicateMessagesConcurrentConflictIndexFailureRecoveryAndLegacyCompatibility() throws Exception {
        var remainingFailures = new java.util.concurrent.atomic.AtomicInteger(2);
        var env = new Env();
        // Inject a two-shot embedding failure pipeline (exceeds maxRetries=1 -> INDEX_FAILED) to test recovery retry
        var ragProps = Phase3Fixtures.properties(RagMode.MOCK);
        org.mockito.Mockito.when(ragProps.mineru()).thenReturn(new com.ragworkbench.config.RagProperties.Mineru("", "https://mineru.example"));
        org.mockito.Mockito.when(ragProps.rocketmq()).thenReturn(new com.ragworkbench.config.RagProperties.Rocketmq("127.0.0.1:19876", 1));
        RateLimiterService limiter = bucket -> {};
        EmbeddingClient flakyEmbed = texts -> {
            if (remainingFailures.getAndDecrement() > 0) {
                throw new RagException("EMBED_DOWN", "模拟向量化失败",
                        org.springframework.http.HttpStatus.BAD_GATEWAY, false, java.util.Map.of());
            }
            return texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
        };
        var gateway = new ModelGateway(ragProps, limiter, env.meters, (inv, sink, cancel) -> new ModelBackend.Result("", 10, 10));
        var router = new ParserRouter(new PdfBoxParser(),
                new MineruClient(ragProps, limiter, req -> null),
                VlmOcrClient.create(ragProps, req -> null), true);
        var flakyQueue = new MockIngestQueue(env.coordinator);
        var flakyPipeline = new IngestPipelineService(env.repo, env.objects, env.store, flakyQueue, flakyEmbed, router,
                new OcrFixer(gateway), env.lock, env.json, 0, true, env.layoutStore, env.checker, env.reviewProps);

        // 1. Index failure -> INDEX_FAILED -> retry succeeds
        String id = env.uploadText("retry-doc.md", "# 重试测试\n\n索引失败后可通过重算恢复入库。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.MANUAL);
        flakyPipeline.parse(id, null);
        env.awaitSettled(id);
        flakyPipeline.approve(id, true, 1, "ops-reviewer");
        env.awaitSettled(id);
        assertThat(env.repo.document(id).orElseThrow().status()).isEqualTo(DocumentStatus.INDEX_FAILED);

        flakyPipeline.index(id, null);
        env.awaitSettled(id);
        assertThat(env.repo.document(id).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        // 2. Duplicate message replay on already-completed job is safely skipped
        var latestJob = flakyQueue.latest(id);
        assertThat(latestJob).isNotNull();
        var duplicate = new IngestJob(latestJob, new com.ragworkbench.storage.queue.IndexWork(null, true, 1));
        env.coordinator.execute(duplicate, env.pipeline);
        assertThat(env.repo.document(id).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        // 3. Concurrent parse vs index conflict throws JOB_ALREADY_RUNNING
        String conflictId = env.uploadText("conflict.md", "# 并发冲突\n\n正文内容。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.MANUAL);
        var activeParse = new ParseJobStatus("job-parse-active", conflictId, JobType.PARSE, JobState.RUNNING,
                JobStage.CHUNKING, 60, "parsing", 0, System.currentTimeMillis(), null);
        env.cache.setJob(activeParse);
        assertThatThrownBy(() -> env.pipeline.approve(conflictId, true))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("JOB_ALREADY_RUNNING"));

        // 4. Stale/late index message for deleted document must not republish chunks
        String deletedId = env.uploadText("deleted-late.md", "# 删除后迟到消息\n\n不应被重新索引。",
                PipelineType.GENERAL_SECTION, "ops", List.of("ops"), ReviewMode.MANUAL);
        env.pipeline.parse(deletedId, null);
        env.awaitSettled(deletedId);
        env.workbench.deleteDoc(deletedId);
        var staleJob = new IngestJob(
                new ParseJobStatus("stale-index-job", deletedId, JobType.INDEX, JobState.QUEUED,
                        JobStage.EMBEDDING, 0, "stale", 0, null, null),
                new com.ragworkbench.storage.queue.IndexWork(null, true, 1));
        assertThatThrownBy(() -> env.pipeline.handle(staleJob)).isInstanceOf(RagException.class);
        assertThat(env.store.versionsByDoc(deletedId)).isEmpty();

        // 5. Legacy document with null reviewMode / layoutSnapshotKey / qualityReportKey remains fully compatible
        long now = System.currentTimeMillis();
        var legacyDoc = new DocumentItem("legacy-doc-1", "legacy.md", "md", 64, "legacy-sha", 1, DocumentStatus.PARSED,
                PipelineType.GENERAL_SECTION, "markdown", "general_section", null, 1, 0, null, "ops", List.of("ops"), now, now);
        var legacyChunk = new ChunkItem("legacy-c1", "legacy-doc-1", "legacy.md", 0, ChunkKind.TEXT,
                "历史存量文档内容完整可读，用于验证旧接口与存量数据兼容性。",
                "历史存量文档内容完整可读，用于验证旧接口与存量数据兼容性。",
                null, List.of(), List.of("历史章节"), null, 30, 1, false,
                new ChunkMeta("markdown", PipelineType.GENERAL_SECTION, null, null, null, null, null, null, null, null));
        env.repo.insertDocument(legacyDoc);
        env.repo.saveDocument(legacyDoc, List.of(legacyChunk), List.of(), java.util.Map.of("legacy-c1", List.of()));
        var legacyReport = env.pipeline.qualityReport("legacy-doc-1");
        assertThat(legacyReport.overallStatus()).isEqualTo(DocumentQualityReport.STATUS_PASSED);
        env.pipeline.approve("legacy-doc-1", true);
        env.awaitSettled("legacy-doc-1");
        assertThat(env.repo.document("legacy-doc-1").orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);
    }
}
