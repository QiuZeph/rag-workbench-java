package com.ragworkbench.ingest;

import com.ragworkbench.contract.ParseRequest;
import com.ragworkbench.contract.ParserMode;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.provider.LlmCompletionRequest;
import com.ragworkbench.provider.LlmTextClient;
import com.ragworkbench.provider.MineruClient;
import com.ragworkbench.provider.ProviderHttp;
import com.ragworkbench.provider.VlmOcrClient;
import com.ragworkbench.storage.cache.RateLimiterService;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.assertj.core.api.Assertions.*;

class OcrFixerAndProvidersTest {
    @Test void detectsInvalidCalendarDatesIsbnsAndUrls() {
        assertThat(OcrFixer.lowConfidence("2025-02-30")).isTrue();
        assertThat(OcrFixer.lowConfidence("ISBN 978-0-306-40615-8")).isTrue();
        assertThat(OcrFixer.lowConfidence("https://")).isTrue();
        assertThat(OcrFixer.lowConfidence("https://localhost/")).isTrue();
        assertThat(OcrFixer.lowConfidence("2024-02-29 ISBN 978-0-306-40615-7 https://example.com")).isFalse();
    }

    @Test void trackAKeepsBoundingBoxesAlignedAndCorrectsUnlocatedText() {
        var p = new com.ragworkbench.contract.ChunkPosition(1, List.of(0d, 1d, 0d, 1d), List.of(5d, 5d));
        var located = new ParsedBlock("a", com.ragworkbench.contract.ChunkKind.TEXT, "2025-02-30",
                List.of(p), List.of(), 1, 10d, null, null, false, null);
        var unlocated = ParsedBlock.text("b", "2025-02-30", List.of()).onPage(1, false);
        var result = new OcrFixer(request -> request.mockResponse()).fix(List.of(located, unlocated), b -> "2025-02-28");
        assertThat(result.blocks().getFirst().text()).isEqualTo("2025-02-30");
        assertThat(result.blocks().getFirst().meta().lowConfidence()).isTrue();
        assertThat(result.blocks().getLast().text()).isEqualTo("2025-02-28");
    }

    @Test void trackBProtectsFactsAndRollsBackAllCorrectionsOverTheFailureThreshold() {
        String source = "□ Verify VX-204 manual at https://example.com for 25 V.";
        String corrected = source.replace("□ ", "");
        var block = ParsedBlock.text("a", source, List.of());
        var successful = new OcrFixer(request -> response(corrected));
        assertThat(successful.fix(List.of(block), null).changes()).singleElement()
                .satisfies(change -> assertThat(change.after()).isEqualTo(corrected));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var partlyInvalid = new OcrFixer(request -> response(attempts.incrementAndGet() == 1 ? corrected : corrected.replace("25", "50")));
        var result = partlyInvalid.fix(List.of(block, ParsedBlock.text("b", source, List.of())), null);
        assertThat(result.ocrFixSkipped()).isTrue();
        assertThat(result.changes()).isEmpty();
        assertThat(result.blocks()).extracting(ParsedBlock::text).containsOnly(source);
    }

    private static String response(String text) {
        return ProviderHttp.json(Map.of("standard", text, "polished", text, "notes", List.of("清除乱码")));
    }

    @Test void mineruUsesBatchUploadAndBackoffAndNormalizesBothCaptionFields() throws Exception {
        var props = Phase2Fixtures.providers(RagMode.LIVE, "test-token");
        var requests = new ArrayList<HttpRequest>();
        var buckets = new ArrayList<RateLimiterService.Bucket>();
        var waits = new ArrayList<Long>();
        byte[] artifact = zip(Map.of(
                "解析/input_content_list.json", """
                        [{"type":"image","page_idx":1,"bbox":[200,100,800,300],"img_path":"images/p.jpg","image_caption":["设备铭牌"]},
                         {"type":"image","page_idx":1,"img_path":"images/p.jpg","img_caption":["备用标题"]},
                         {"type":"table","page_idx":1,"table_body":"<table><tr><th>A</th></tr><tr><td>&amp;</td></tr></table>"},
                         {"type":"equation","page_idx":1,"latex":"x=1"}]
                        """,
                "解析/images/p.jpg", "image", "解析/full.md", "# fallback", "../images/escape.jpg", "excluded"));
        var mineru = new MineruClient(props, buckets::add, request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> response(200, """
                        {"code":0,"data":{"batch_id":"batch/id","file_urls":["https://uploads.example/source"]}}
                        """);
                case 2 -> response(200, "");
                case 3, 4, 5 -> response(200, """
                        {"code":0,"data":{"extract_result":[{"state":"running","extract_progress":{"extracted_pages":1,"total_pages":2}}]}}
                        """);
                case 6 -> response(200, """
                        {"code":0,"data":{"extract_result":[{"state":"done","full_zip_url":"https://downloads.example/archive"}]}}
                        """);
                case 7 -> new ProviderHttp.Response(200, artifact);
                default -> throw new AssertionError(request);
            };
        }, waits::add);
        var router = new ParserRouter(new PdfBoxParser(), mineru, (png, text) -> { throw new AssertionError(); }, false);
        var doc = Phase2Fixtures.document(PipelineType.GENERAL_SECTION);
        var options = new ParseRequest(null, ParserMode.MINERU, null, null, null, null);
        var pdf = PdfBoxBboxRegressionTest.demoPdf();
        var parsed = router.parse(doc, pdf, options, List.of(2), null);
        assertThat(buckets).containsExactly(RateLimiterService.Bucket.INGEST_MINERU);
        assertThat(waits).containsExactly(2000L, 4000L, 8000L);
        var submit = requests.getFirst();
        assertThat(submit.uri().getPath()).endsWith("/file-urls/batch");
        assertThat(submit.headers().firstValue("Authorization")).contains("Bearer test-token");
        assertThat(ProviderHttp.read(body(submit))).isEqualTo(ProviderHttp.read("""
                {"model_version":"pipeline","files":[{"name":"demo.pdf","is_ocr":false,"page_ranges":"2-2"}]}
                """));
        assertThat(requests.get(1).method()).isEqualTo("PUT");
        assertThat(bytes(requests.get(1))).containsExactly(pdf);
        assertThat(requests.get(1).headers().firstValue("Authorization")).isEmpty();
        assertThat(requests.get(2).uri().getRawPath()).endsWith("/extract-results/batch/batch%2Fid");
        assertThat(parsed.assets()).containsOnlyKeys("p.jpg");
        assertThat(parsed.blocks()).extracting(ParsedBlock::text).containsExactly(
                "设备铭牌", "备用标题", "| A |\n| --- |\n| & |", "x=1");
        var image = parsed.blocks().getFirst();
        assertThat(image.imageUrl()).isEqualTo("/api/assets/doc/p.jpg");
        var pos = image.positions().getFirst();
        assertThat(pos.page()).isEqualTo(2);
        assertThat(pos.rect().get(0)).isCloseTo(168.378, Offset.offset(.001));
        assertThat(pos.rect().get(1)).isCloseTo(673.512, Offset.offset(.001));
        assertThat(pos.rect().get(2)).isCloseTo(59.528, Offset.offset(.001));
        assertThat(pos.rect().get(3)).isCloseTo(178.584, Offset.offset(.001));
    }

    @Test void mineruRejectsMoreThanTenThousandEmptyZipEntries() throws Exception {
        var props = Phase2Fixtures.providers(RagMode.LIVE, "test-token");
        var entries = new LinkedHashMap<String, String>();
        for (int i = 0; i < 10_000; i++) {
            entries.put(i % 2 == 0 ? "directory-" + i + "/" : "empty-" + i + ".txt", "");
        }
        var atLimit = zip(entries);
        entries.put("last-empty.txt", "");
        var overLimit = zip(entries);
        var mineru = new MineruClient(props, bucket -> { throw new AssertionError(bucket); }, request ->
                new ProviderHttp.Response(200, request.uri().getPath().equals("/at-limit") ? atLimit : overLimit));

        assertThat(mineru.fetchArtifact("https://downloads.example/at-limit").assets()).isEmpty();
        assertThatThrownBy(() -> mineru.fetchArtifact("https://downloads.example/over-limit"))
                .isInstanceOfSatisfying(RagException.class, e -> {
                    assertThat(e.detail().code()).isEqualTo("MINERU_ARTIFACT_TOO_LARGE");
                    assertThat(e.status().value()).isEqualTo(502);
                    assertThat(e.detail().retryable()).isFalse();
                });
    }

    @Test void automaticMineruFailureFallsBackToVlm() throws Exception {
        var props = Phase2Fixtures.providers(RagMode.LIVE, "test-token");
        var mineru = new MineruClient(props, bucket -> {}, request -> response(502, ""), pause -> {});
        var router = new ParserRouter(new PdfBoxParser(), mineru, (png, text) -> "扫描转录文本", false);
        var parsed = router.parse(Phase2Fixtures.document(PipelineType.SCAN_OCR),
                PdfBoxBboxRegressionTest.demoPdf(), null, List.of(2), 72);
        assertThat(parsed.parser()).isEqualTo(ParserRouter.VLM);
        assertThat(parsed.blocks()).singleElement().satisfies(b -> assertThat(b.page()).isEqualTo(2));
    }

    @Test void qwenOmniRequestsNonThinkingTextAndReadsOnlyContentDeltas() throws Exception {
        var requests = new ArrayList<HttpRequest>();
        var props = Phase2Fixtures.providers(RagMode.LIVE, "");
        var vlm = VlmOcrClient.create(props, request -> {
            requests.add(request);
            return response(200, """
                    data: {"choices":[{"delta":{"reasoning_content":"skip","content":"链接"}}]}

                    data: {"choices":[{"delta":{"content":"信息表"}}]}

                    data: [DONE]
                    """);
        });
        assertThat(vlm.transcribe(new byte[] {1, 2, 3}, "")).isEqualTo("链接信息表");
        var request = requests.getFirst();
        assertThat(request.uri().getPath()).isEqualTo("/v1/chat/completions");
        var json = ProviderHttp.read(body(request));
        assertThat(json).isEqualTo(ProviderHttp.read("""
                {"model":"qwen3.8-omni-flash","temperature":0,"stream":true,"modalities":["text"],
                 "reasoning_effort":"none","max_tokens":2200,"messages":[{"role":"user","content":[
                  {"type":"text","text":"按阅读顺序逐字转录这一页。保留表格（Markdown）、公式、标题、链接、编号。只输出转录原文。"},
                  {"type":"image_url","image_url":{"url":"data:image/png;base64,AQID"}}]}]}
                """));
    }

    @Test void embeddingReordersIndicesAndChargesTheLimiterOncePerBatch() throws Exception {
        var props = Phase2Fixtures.providers(RagMode.LIVE, "");
        var buckets = new ArrayList<RateLimiterService.Bucket>();
        var requests = new ArrayList<HttpRequest>();
        var embedding = EmbeddingClient.create(props, buckets::add, request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> response(503, "");
                case 2 -> response(200, """
                        {"data":[{"index":1,"embedding":[0,1]},{"index":0,"embedding":[1,0]}]}
                        """);
                case 3 -> response(200, """
                        {"data":[{"index":0,"embedding":[0.5,0.5]}]}
                        """);
                default -> throw new AssertionError(request);
            };
        });
        assertThat(embedding.embed(List.of("first", "second", "third"))).containsExactly(
                new float[] {1, 0}, new float[] {0, 1}, new float[] {.5f, .5f});
        assertThat(buckets).containsExactly(RateLimiterService.Bucket.INGEST_EMBEDDING, RateLimiterService.Bucket.INGEST_EMBEDDING);
        assertThat(requests.getFirst().uri().getPath()).isEqualTo("/v1/embeddings");
        assertThat(ProviderHttp.read(body(requests.getFirst()))).isEqualTo(ProviderHttp.read("""
                {"input":["first","second"],"model":"embed","dimensions":2,"encoding_format":"float"}
                """));
        var invalid = EmbeddingClient.create(props, bucket -> {}, request -> response(200, """
                {"data":[{"index":0,"embedding":[1e100,0]}]}
                """));
        assertThatThrownBy(() -> invalid.embed(List.of("bad"))).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("EMBED_INVALID_RESPONSE"));
    }

    @Test void interruptedOmniStreamIsRetriedInsteadOfReturningPartialText() {
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        var vlm = VlmOcrClient.create(Phase2Fixtures.providers(RagMode.LIVE, ""), request ->
                counter.incrementAndGet() == 1 ? response(200, """
                        data: {"choices":[{"delta":{"content":"partial"}}]}
                        data: {"error":{"message":"stream interrupted"}}
                        """) : response(200, """
                        data: {"choices":[{"delta":{"content":"complete"}}]}
                        data: [DONE]
                        """));
        assertThat(vlm.transcribe(new byte[] {1}, "")).isEqualTo("complete");
        assertThat(counter).hasValue(2);
    }

    @Test void bailianFastJsonCompletionDisablesThinking() throws Exception {
        var requests = new ArrayList<HttpRequest>();
        var llm = LlmTextClient.create(Phase2Fixtures.providers(RagMode.LIVE, ""), request -> {
            requests.add(request);
            return response(200, """
                    {"choices":[{"message":{"content":"result"}}]}
                    """);
        });
        var messages = List.of(new LlmCompletionRequest.Message("user", "confirm"));
        assertThat(llm.complete(new LlmCompletionRequest(LlmCompletionRequest.Tier.FAST, messages,
                true, 42, "mock"))).isEqualTo("result");
        assertThat(ProviderHttp.read(body(requests.getFirst()))).isEqualTo(ProviderHttp.read("""
                {"model":"qwen-fast","messages":[{"role":"user","content":"confirm"}],"temperature":0,
                 "max_tokens":42,"response_format":{"type":"json_object"},"enable_thinking":false}
                """));
    }

    private static ProviderHttp.Response response(int code, String content) {
        return new ProviderHttp.Response(code, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String body(HttpRequest request) throws Exception {
        return new String(bytes(request), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(HttpRequest request) throws Exception {
        var result = new CompletableFuture<byte[]>();
        var output = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription sub) { sub.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer bytes) {
                byte[] part = new byte[bytes.remaining()];
                bytes.get(part);
                output.writeBytes(part);
            }
            @Override public void onError(Throwable error) { result.completeExceptionally(error); }
            @Override public void onComplete() { result.complete(output.toByteArray()); }
        });
        return result.get(1, TimeUnit.SECONDS);
    }

    private static byte[] zip(Map<String, String> entries) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
