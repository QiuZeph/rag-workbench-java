package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.Phase3Fixtures;
import com.ragworkbench.config.AgenticProperties;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.generate.AnswerVerifier;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.generate.agentic.AgenticRagService;
import com.ragworkbench.ingest.layout.LayoutSnapshot;
import com.ragworkbench.ingest.layout.LayoutSnapshotStore;
import com.ragworkbench.ingest.layout.ReadingOrderNormalizer;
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
import com.ragworkbench.storage.queue.MockIngestQueue;
import com.ragworkbench.storage.repo.MockRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class LayoutAndChunkingOptimizationTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JsonNullableModule());

    @Test
    void layoutSnapshotRoundTripsValidatesSchemaAndPreventsStaleOrSignedUrlStorage() throws Exception {
        var objects = new MockObjectStore();
        var store = new LayoutSnapshotStore(objects, json);
        var doc = new DocumentItem("doc-layout-1", "rules.pdf", "pdf", 500, "sha-v1", 1, DocumentStatus.PARSING,
                PipelineType.GENERAL_SECTION, PdfBoxParser.ROUTE, "general_section", 2, 0, 0, null,
                "ops", List.of("ops"), 100L, 100L);
        var b1 = new ParsedBlock("p1-line0", ChunkKind.TEXT, "第一章 总则",
                List.of(new ChunkPosition(1, List.of(50d, 300d, 60d, 80d), List.of(595d, 842d))),
                List.of("总则"), 1, 12d, null, null, false, null);
        var b2 = new ParsedBlock("p1-img1", ChunkKind.IMAGE, "流程图",
                List.of(new ChunkPosition(1, List.of(50d, 300d, 100d, 200d), List.of(595d, 842d))),
                List.of("总则"), 1, null, null, "/api/assets/doc-layout-1/flow.png", false, null);

        var snapshot = store.buildSnapshot(doc, PdfBoxParser.ROUTE, 2, null, false, List.of(b1, b2), List.of("flow.png"));
        assertThat(snapshot.schemaVersion()).isEqualTo(LayoutSnapshot.CURRENT_SCHEMA_VERSION);
        assertThat(snapshot.stage()).isEqualTo(LayoutSnapshot.STAGE_POST_OCR_PRE_CHUNK);
        assertThat(snapshot.coordinateSystem()).isEqualTo(BBoxSpace.PDF_POINTS);
        assertThat(snapshot.assetKeys()).containsExactly("doc-layout-1/assets/flow.png");
        assertThat(snapshot.blocks().get(1).imageAssetKey()).isEqualTo("doc-layout-1/assets/flow.png");

        String key = store.saveAndVerify(snapshot);
        var loaded = store.load(key, doc.id(), doc.sha256());
        assertThat(loaded.blocks()).hasSize(2);
        assertThat(loaded.toParsedBlocks().getFirst().text()).isEqualTo("第一章 总则");

        // Changing source sha256 invalidates old snapshot
        assertThatThrownBy(() -> store.load(key, doc.id(), "sha-v2-changed"))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("LAYOUT_SNAPSHOT_STALE"));

        // Corrupt JSON fails clearly
        objects.putBytes("doc-layout-1/layout/corrupt.json", "{bad-json".getBytes(StandardCharsets.UTF_8), "application/json");
        assertThatThrownBy(() -> store.load("doc-layout-1/layout/corrupt.json", doc.id(), doc.sha256()))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("LAYOUT_SNAPSHOT_CORRUPT"));

        // Unknown schemaVersion fails clearly
        var badSchema = new LayoutSnapshot("99.0", LayoutSnapshot.STAGE_POST_OCR_PRE_CHUNK, doc.id(), 1, doc.sha256(),
                PdfBoxParser.ROUTE, "pdfbox-3.0.4", "abc", 1, BBoxSpace.PDF_POINTS, snapshot.blocks(), List.of(), 100L);
        objects.putBytes("doc-layout-1/layout/v99.json", json.writeValueAsBytes(badSchema), "application/json");
        assertThatThrownBy(() -> store.load("doc-layout-1/layout/v99.json", doc.id(), doc.sha256()))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("UNSUPPORTED_LAYOUT_SCHEMA"));

        // Signed URL in assetKeys rejected
        var signedUrlSnapshot = new LayoutSnapshot("1.0", LayoutSnapshot.STAGE_POST_OCR_PRE_CHUNK, doc.id(), 1, doc.sha256(),
                PdfBoxParser.ROUTE, "pdfbox-3.0.4", "abc", 1, BBoxSpace.PDF_POINTS, snapshot.blocks(),
                List.of("https://minio.local/bucket/a.png?X-Amz-Signature=secret"), 100L);
        assertThatThrownBy(() -> store.saveAndVerify(signedUrlSnapshot))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("LAYOUT_SNAPSHOT_CORRUPT"));
    }

    @Test
    void twoColumnReadingOrderRespectsCrossColumnHeaderAndLeftBeforeRight() {
        var pageSize = List.of(600d, 800d);
        var header = new ParsedBlock("hdr", ChunkKind.TEXT, "跨栏主标题",
                List.of(new ChunkPosition(1, List.of(40d, 560d, 30d, 60d), pageSize)), List.of(), 1, 14d, null, null, false, null);
        var right1 = new ParsedBlock("r1", ChunkKind.TEXT, "右栏第一段",
                List.of(new ChunkPosition(1, List.of(320d, 560d, 100d, 130d), pageSize)), List.of(), 1, 10d, null, null, false, null);
        var left1 = new ParsedBlock("l1", ChunkKind.TEXT, "左栏第一段",
                List.of(new ChunkPosition(1, List.of(40d, 270d, 105d, 135d), pageSize)), List.of(), 1, 10d, null, null, false, null);
        var right2 = new ParsedBlock("r2", ChunkKind.TEXT, "右栏第二段",
                List.of(new ChunkPosition(1, List.of(320d, 560d, 160d, 190d), pageSize)), List.of(), 1, 10d, null, null, false, null);
        var left2 = new ParsedBlock("l2", ChunkKind.TEXT, "左栏第二段",
                List.of(new ChunkPosition(1, List.of(40d, 270d, 165d, 195d), pageSize)), List.of(), 1, 10d, null, null, false, null);

        var ordered = ReadingOrderNormalizer.normalize(PdfBoxParser.ROUTE, List.of(right1, left1, header, right2, left2));
        assertThat(ordered).extracting(ParsedBlock::id).containsExactly("hdr", "l1", "l2", "r1", "r2");

        // Markdown/DOCX without coords preserves original parser order untouched
        var mdBlocks = List.of(ParsedBlock.text("m2", "B", List.of()), ParsedBlock.text("m1", "A", List.of()));
        assertThat(ReadingOrderNormalizer.normalize(ParserRouter.MARKDOWN, mdBlocks))
                .extracting(ParsedBlock::id).containsExactly("m2", "m1");
    }

    @Test
    void oversizedTableSplitsByRowGroupsKeepingHeaderAndSourceBlockLineage() {
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("SKU", "类目", "费率"));
        for (int i = 1; i <= 12; i++) {
            rows.add(List.of("SKU-" + i, "电器", i + "%"));
        }
        var tableBlock = OfficeAndTextParsers.tableBlock("tbl-1", rows, List.of("费率表"));
        var doc = new DocumentItem("doc-tbl", "rates.xlsx", "xlsx", 100, "sha", 1, DocumentStatus.PARSING,
                PipelineType.GENERAL_SECTION, ParserRouter.EXCEL, "general_section", null, 0, 0, null,
                "ops", List.of("ops"), 1L, 1L);

        var chunks = Chunker.chunkBlocks(doc, List.of(tableBlock), null, List.of(), null, 5);
        assertThat(chunks).hasSize(3); // 12 data rows / 5 per chunk = 5 + 5 + 2
        for (var chunk : chunks) {
            assertThat(chunk.content()).startsWith("| SKU | 类目 | 费率 |");
            assertThat(chunk.meta().sourceBlockIds()).containsExactly("tbl-1");
            assertThat(chunk.meta().rowStart()).isNotNull();
            assertThat(chunk.meta().rowEnd()).isNotNull();
        }
        assertThat(chunks.getFirst().content()).contains("SKU-1", "SKU-5").doesNotContain("SKU-6");
        assertThat(chunks.getLast().content()).contains("SKU-11", "SKU-12");
    }

    @Test
    void rechunkSkipsParserProtectsManualEditsAndEndToEndFileToDeepQaCitesSource() throws Exception {
        var meters = new SimpleMeterRegistry();
        var repo = new MockRepository(json);
        var objects = new MockObjectStore();
        var store = new MockDocStore(json);
        var cache = new MockCacheService(meters);
        var lock = new MockDistributedLock();
        var ragProps = Phase3Fixtures.properties(RagMode.MOCK);
        org.mockito.Mockito.when(ragProps.mineru()).thenReturn(new com.ragworkbench.config.RagProperties.Mineru("", "https://mineru.example"));
        org.mockito.Mockito.when(ragProps.rocketmq()).thenReturn(new com.ragworkbench.config.RagProperties.Rocketmq("127.0.0.1:19876", 1));
        var reviewProps = PreprocessReviewProperties.defaults();
        var layoutStore = new LayoutSnapshotStore(objects, json);
        var qualityChecker = new DocumentQualityChecker(reviewProps);
        RateLimiterService limiter = bucket -> {};
        EmbeddingClient embed = texts -> texts.stream().map(t -> EmbeddingClient.mockEmbedding(t, 128)).toList();
        var rerank = new RerankClient(ragProps, req -> { throw new AssertionError("offline"); }, meters);
        var gateway = new ModelGateway(ragProps, limiter, meters, (inv, sink, cancel) -> new ModelBackend.Result("", 10, 10));
        var ocrFixer = new OcrFixer(gateway);

        var parseCalls = new AtomicInteger();
        var countingRouter = new ParserRouter(new PdfBoxParser(), new MineruClient(ragProps, limiter, req -> null),
                VlmOcrClient.create(ragProps, req -> null), true) {
            @Override
            public ParsedDocument parse(DocumentItem doc, byte[] bytes, ParseRequest options, List<Integer> pages, Integer dpi) {
                parseCalls.incrementAndGet();
                return super.parse(doc, bytes, options, pages, dpi);
            }
        };

        var coordinator = new IngestExecutionCoordinator(repo, cache, lock, ragProps);
        var queue = new MockIngestQueue(coordinator);
        var pipeline = new IngestPipelineService(repo, objects, store, queue, embed, countingRouter, ocrFixer,
                lock, json, 1, true, layoutStore, qualityChecker, reviewProps);
        var workbench = new DocumentWorkbenchService(repo, objects, store, lock, new UploadMimeValidator(), json, queue, reviewProps);

        // 1. Upload clean Markdown with MANUAL mode so we can test rechunk replay BEFORE publish
        String md = "# 退换货规则\n\n## 运费承担\n促销商品拆封后因质量问题退货，退货运费由商家全额承担。\n\n## 优惠券规则\n因质量问题全额退货后，未过期的满减优惠券原路退回账户。";
        byte[] mdBytes = md.getBytes(StandardCharsets.UTF_8);
        var uploaded = workbench.upload("after-sales.md", new ByteArrayInputStream(mdBytes), mdBytes.length,
                PipelineType.GENERAL_SECTION, new DocumentAccess("ops", List.of("ops")), ReviewMode.MANUAL);
        String docId = uploaded.document().id();

        pipeline.parse(docId, new ParseRequest(PipelineType.GENERAL_SECTION, null, false, 1000, 220, 0.15));
        awaitDone(queue, docId);
        assertThat(parseCalls.get()).isEqualTo(1);
        var parsedDoc = repo.document(docId).orElseThrow();
        assertThat(parsedDoc.status()).isEqualTo(DocumentStatus.PARSED);
        assertThat(parsedDoc.layoutSnapshotKey()).isNotBlank();
        var originalChunks = repo.chunks(docId);

        // 2. Same-parameter replay produces identical chunk content & zero parser calls
        var replay = pipeline.rechunk(docId, new ParseRequest(PipelineType.GENERAL_SECTION, null, false, 1000, 220, 0.15), false);
        assertThat(parseCalls.get()).isEqualTo(1); // ZERO parser calls!
        assertThat(replay.chunks()).extracting(ChunkItem::content)
                .containsExactlyElementsOf(originalChunks.stream().map(ChunkItem::content).toList());

        // 3. Changing chunk parameters re-chunks with ZERO parser calls and remains unsearchable until approved
        var smaller = pipeline.rechunk(docId, new ParseRequest(PipelineType.GENERAL_SECTION, null, false, 40, 15, 0.1), false);
        assertThat(parseCalls.get()).isEqualTo(1); // STILL ZERO parser calls!
        assertThat(smaller.chunks().size()).isGreaterThanOrEqualTo(originalChunks.size());
        assertThat(store.versionsByDoc(docId)).isEmpty(); // Not visible in search before approval!

        // 4. Manual edit protects against silent rechunk overwrite
        var firstChunk = smaller.chunks().getFirst();
        workbench.patch(firstChunk.id(), new DocumentWorkbenchService.ChunkPatch(
                firstChunk.content() + "（人工复核补充）", null, false, "手工核验"));
        assertThatThrownBy(() -> pipeline.rechunk(docId, new ParseRequest(PipelineType.GENERAL_SECTION, null, false, 1000, 220, 0.15), false))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("MANUAL_EDITS_PROTECTED"));

        // 5. Approve -> Index -> Run Deep Agentic QA and verify end-to-end citation provenance!
        pipeline.approve(docId, true, 1, "tester");
        awaitDone(queue, docId);
        assertThat(repo.document(docId).orElseThrow().status()).isEqualTo(DocumentStatus.INDEXED);

        var retrieval = new HybridRetrievalService(repo, store, cache, embed, rerank, gateway, ragProps, json, meters);
        var verifier = new AnswerVerifier(meters);
        var agentic = new AgenticRagService(AgenticProperties.defaults(), ragProps, repo, retrieval, gateway, verifier);
        var chat = new ChatService(ragProps, repo, retrieval, gateway, lock, verifier, agentic);

        var qa = chat.ask(new AskRequest("促销商品因质量问题退货运费谁承担", false, "ops", "ops",
                List.of(docId), null, 5, true, ChatMode.DEEP), new CancellationToken());
        assertThat(qa.evidenceLevel()).isNotEqualTo(EvidenceLevel.REFUSED);
        assertThat(qa.citations()).isNotEmpty();
        assertThat(qa.citations().getFirst().docId()).isEqualTo(docId);
        assertThat(qa.citations().getFirst().docVersion()).isEqualTo(1);
        assertThat(qa.citations().getFirst().snippet()).contains("运费");
    }

    private static void awaitDone(MockIngestQueue queue, String docId) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            var job = queue.latest(docId);
            if (job != null && (job.state() == JobState.DONE || job.state() == JobState.FAILED)) return;
            Thread.sleep(15);
        }
        fail("Ingest job did not settle for " + docId);
    }
}
