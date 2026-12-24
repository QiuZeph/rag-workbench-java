package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChatEvent;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.RetrieveDebugResult;
import com.ragworkbench.contract.RetrieveHit;
import com.ragworkbench.contract.RetrievalFilters;
import com.ragworkbench.contract.VerificationStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"rag.mode=mock", "rag.seed-demo=true"})
@AutoConfigureObservability
class RestAndSseApiTest {
    private static final String BOUNDARY = "phase3-offline-api-test";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired DemoFixtureSeeder seeder;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Test
    void demoSeederProvidesDocsChunksPdfRangesPngGlossaryAndReports() throws Exception {
        seeder.seed();
        var health = tree(get("/api/health"), 200);
        assertThat(health.path("status").asText()).isEqualTo("ready");
        assertThat(health.path("indexedChunks").asLong()).isGreaterThanOrEqualTo(4);
        var docs = tree(get("/api/docs?status=indexed&pipelineType=table_kv&q=specifications"), 200).path("items");
        assertThat(docs.size()).isEqualTo(1);
        assertThat(docs.get(0).path("id").asText()).isEqualTo("demo-specification");
        assertThat(tree(get("/api/docs/demo-specification"), 200).path("document").path("pageCount").asInt()).isEqualTo(2);
        assertThat(tree(get("/api/docs/demo-specification/job"), 200).path("job").isNull()).isTrue();
        assertThat(tree(get("/api/chunks?docId=demo-maintenance&level=child&needsReview=false&kind=text"), 200)
                .path("total").asInt()).isEqualTo(2);
        assertThat(tree(get("/api/chunks?docId=demo-maintenance&level=parent"), 200).path("total").asInt()).isEqualTo(1);

        String file = "/api/docs/demo-specification/file";
        var whole = get(file);
        assertThat(whole.statusCode()).isEqualTo(200);
        assertThat(header(whole, "Content-Type")).isEqualTo("application/pdf");
        assertThat(new String(whole.body(), StandardCharsets.US_ASCII)).startsWith("%PDF-1.4");
        assertThat(whole.body()).isEqualTo(DemoFixtureSeeder.demoPdf());
        var partial = range(file, "bytes=0-7");
        assertThat(partial.statusCode()).isEqualTo(206);
        assertThat(header(partial, "Content-Range")).isEqualTo("bytes 0-7/" + whole.body().length);
        assertThat(header(partial, "Accept-Ranges")).isEqualTo("bytes");
        assertThat(header(partial, "X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(text(partial)).isEqualTo("%PDF-1.4");
        assertThat(range(file, "bytes=-6").body()).isEqualTo(Arrays.copyOfRange(whole.body(), whole.body().length - 6, whole.body().length));
        for (String invalid : List.of("bytes=999999-", "bytes=20-10", "bytes=1-2,4-6", "bytes=-0", "octets=0-5")) {
            var failure = range(file, invalid);
            assertThat(failure.statusCode()).isEqualTo(416);
            assertThat(header(failure, "Content-Range")).isEqualTo("bytes */" + whole.body().length);
        }

        var image = range("/api/assets/demo-specification/control-panel.png", "bytes=0-7");
        assertThat(image.statusCode()).isEqualTo(206);
        assertThat(header(image, "Content-Type")).isEqualTo("image/png");
        assertThat(image.body()).containsExactly((byte) 137, (byte) 80, (byte) 78, (byte) 71,
                (byte) 13, (byte) 10, (byte) 26, (byte) 10);
        assertThat(tree(get("/api/glossary?domain=%E8%AE%BE%E5%A4%87%E7%BB%B4%E6%8A%A4"), 200).path("items").size()).isEqualTo(2);
        var term = tree(post("/api/glossary", Map.of("term", "作业标准", "domain", "测试", "definition", "程序",
                "synonyms", List.of("SOP"), "contextTags", List.of())), 201).path("item");
        assertThat(term.path("id").asText()).isNotBlank();
        assertThat(tree(get("/api/eval/reports"), 200).path("reports").get(0).path("id").asText()).isEqualTo("demo-report");
        assertThat(tree(get("/api/eval/reports/demo-report"), 200).path("questions").size()).isEqualTo(24);
        assertThat(tree(post("/api/eval/run", Map.of("datasetId", "mock", "groups", List.of("B2", "B3"))), 202)
                .path("evalJobId").asText()).isNotBlank();
        assertError(get("/api/eval/reports/missing"), 404, "NOT_FOUND");
    }

    @Test
    void uploadsReviewsReparsesIndexesAndUpdatesAclOverHttp() throws Exception {
        byte[] pdf = Arrays.copyOf(DemoFixtureSeeder.demoPdf(), DemoFixtureSeeder.demoPdf().length + 1);
        pdf[pdf.length - 1] = '\n';
        var uploaded = upload("workflow.pdf", pdf, Map.of("pipelineType", "table_kv", "department", "ops", "accessRoles", "ops, admin"));
        String id = uploaded.path("document").path("id").asText();
        String docPath = "/api/docs/" + id;
        assertThat(uploaded.path("document").path("accessRoles").get(1).asText()).isEqualTo("admin");
        var duplicate = upload("workflow-copy.pdf", pdf, Map.of("accessRoles", "[\"reader\"]"));
        assertThat(duplicate.path("document").path("id").asText()).isEqualTo(id);
        assertThat(duplicate.path("deduplicated").asBoolean()).isTrue();
        assertError(post(docPath + "/parse", Map.of("childTarget", 200, "parentTarget", 100)), 400, "INVALID_REQUEST");
        var parsed = tree(post(docPath + "/parse", Map.of("parserMode", "pdfjs")), 202);
        assertThat(parsed.path("status").asText()).isEqualTo("parsing");
        awaitJob(id);
        var chunks = chunks(id);
        var positioned = chunks.stream().filter(chunk -> !chunk.positions().isEmpty()).findFirst().orElseThrow();
        assertError(post("/api/chunks/" + positioned.id() + "/reparse", Map.of("dpi", 71)), 400, "INVALID_REQUEST");
        tree(post("/api/chunks/" + positioned.id() + "/reparse", Map.of("parserMode", "pdfjs", "dpi", 144)), 202);
        awaitJob(id);

        var editable = chunks(id).stream().filter(chunk -> chunk.content().length() > 6).findFirst().orElseThrow();
        var patched = tree(sendJson("PATCH", "/api/chunks/" + editable.id(), Map.of(
                "content", "VX-204 检查维护。风扇运转状态。", "needsReview", false, "reason", "现场修订")), 200);
        assertThat(patched.path("requiresReindex").asBoolean()).isTrue();
        var split = tree(post("/api/chunks/split", Map.of("chunkId", editable.id(), "splitOffset", 6)), 200).path("chunks");
        assertThat(split.size()).isEqualTo(2);
        var ids = List.of(split.get(0).path("id").asText(), split.get(1).path("id").asText());
        var merged = tree(post("/api/chunks/merge", Map.of("docId", id, "chunkIds", ids)), 200);
        assertThat(merged.path("deletedIds").size()).isEqualTo(2);

        var approved = tree(post(docPath + "/approve", Map.of("autoIndex", false)), 202);
        assertThat(approved.path("document").path("status").asText()).isEqualTo("approved");
        assertThat(approved.has("jobId")).isFalse();
        assertThat(tree(post(docPath + "/reindex", Map.of()), 202).path("status").asText()).isEqualTo("indexing");
        awaitJob(id);
        var before = debug(Map.of("docIds", List.of(id), "query", "VX-204 风扇", "accessRole", "ops", "department", "ops"));
        assertThat(before.finalTop()).isNotEmpty();
        assertThat(before.finalTop()).allSatisfy(hit -> assertThat(hit.docVersion()).isEqualTo(1));
        var acl = tree(sendJson("PATCH", docPath, Map.of("accessRoles", List.of("manager"))), 200);
        assertThat(acl.path("syncedChunks").asInt()).isPositive();
        assertThat(debug(Map.of("docIds", List.of(id), "query", "VX-204 风扇", "accessRole", "ops",
                "department", "ops")).finalTop()).isEmpty();
        assertThat(debug(Map.of("docIds", List.of(id), "query", "VX-204 风扇", "accessRole", "manager",
                "department", "ops")).finalTop()).isNotEmpty();
        assertThat(send("DELETE", docPath, BodyPublishers.noBody(), null, Map.of()).statusCode()).isEqualTo(204);
        assertError(get(docPath), 404, "NOT_FOUND");
    }

    @Test
    void oversizedStreamingUploadUsesTheFrozen413Envelope() throws Exception {
        for (int megabytes : List.of(51, 61)) {
            byte[] megabyte = new byte[1024 * 1024];
            Arrays.fill(megabyte, (byte) 'x');
            var data = BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> new SequenceInputStream(
                    Collections.enumeration(Collections.nCopies(megabytes, megabyte).stream()
                            .map(ByteArrayInputStream::new).toList()))), (long) megabytes * megabyte.length);
            assertError(multipart("oversized.txt", data, Map.of()), 413, "FILE_TOO_LARGE");
        }
    }

    @Test
    void malformedRequestsAndMissingSessionReturnJsonBeforeSseStarts() throws Exception {
        assertError(send("POST", "/api/chat", BodyPublishers.ofString("{"), "application/json", Map.of()), 400, "INVALID_REQUEST");
        assertError(post("/api/retrieve/debug", Map.of("query", "x", "topK", "9")), 400, "INVALID_REQUEST");
        assertError(post("/api/retrieve/debug", Map.of("query", "x", "accessRole", "reader/admin")), 400, "INVALID_REQUEST");
        assertError(post("/api/retrieve/debug", Map.of("query", " ")), 400, "INVALID_REQUEST");
        assertError(post("/api/eval/run", Map.of("groups", List.of("B7"))), 400, "INVALID_REQUEST");
        assertError(get("/api/docs?status=INDEXED"), 400, "INVALID_REQUEST");
        assertError(get("/api/chunks?level=bad"), 400, "INVALID_REQUEST");
        assertError(get("/api/unknown-route"), 404, "NOT_FOUND");
        assertError(send("POST", "/api/chat", BodyPublishers.ofString("{\"sessionId\":\"missing\",\"question\":\"你好\"}"),
                "application/json", Map.of("Accept", "text/event-stream")), 404, "NOT_FOUND");
    }

    @Test
    void officeSamplesRespectHeadingAndRoleFilters() throws Exception {
        String policy = uploadAndIndex("policy-service-rules.docx", fixture("policy-service-rules.docx"), "policy_clause");
        assertThat(chunks(policy).stream().map(c -> c.meta().clauseNo()).filter(Objects::nonNull).distinct().count()).isGreaterThanOrEqualTo(12);
        var policies = debug(Map.of("query", "赔付申请 处理时限 补证", "accessRole", "ops",
                "docIds", List.of(policy), "headingPath", List.of("赔付")));
        assertThat(policies.finalTop()).anySatisfy(hit -> {
            assertThat(hit.snippet()).contains("第九条");
            assertThat(hit.parentContent()).contains("第十条");
        });
        assertThat(debug(Map.of("query", "赔付申请 处理时限 补证", "accessRole", "guest", "docIds", List.of(policy))).finalTop()).isEmpty();
        String rates = uploadAndIndex("category-rates-matrix.xlsx", fixture("category-rates-matrix.xlsx"), "table_kv");
        assertThat(chunks(rates)).anyMatch(item -> item.contentForEmbed().contains("类目：设备维护；服务项：远程诊断；费率：3%"));
        assertThat(debug(Map.of("query", "远程诊断 设备维护 费率", "accessRole", "ops", "docIds", List.of(rates),
                "headingPath", List.of("费率矩阵"))).bm25Top()).anyMatch(hit -> hit.snippet().contains("远程诊断"));
    }

    @Test
    void latestVersionReplacesOldByDefaultButExplicitHistoryRemainsSearchable() throws Exception {
        String name = "revision-history.md";
        String first = uploadAndIndex(name, markdown("# Version Rules\n\nTrace VQ-554 maintenance interval is ten days."), "general_section");
        var query = Map.of("query", "VQ-554 maintenance interval", "accessRole", "ops", "department", "ops",
                "headingPath", List.of("Version Rules"));
        assertThat(debug(query).finalTop()).extracting(RetrieveHit::docVersion).containsOnly(1);
        assertThat(debug(query).cacheHit()).isTrue();

        String latest = uploadAndIndex(name, markdown("# Version Rules\n\nTrace VQ-554 maintenance interval is twenty days."), "general_section");
        assertThat(tree(get("/api/docs/" + first), 200).path("document").path("status").asText()).isEqualTo("archived");
        var current = debug(query);
        assertThat(current.cacheHit()).isFalse();
        assertThat(current.finalTop()).isNotEmpty().allSatisfy(hit -> {
            assertThat(hit.docId()).isEqualTo(latest);
            assertThat(hit.docVersion()).isEqualTo(2);
        });
        var explicit = new HashMap<String, Object>(query);
        explicit.put("docIds", List.of(first));
        assertThat(debug(explicit).finalTop()).isNotEmpty().allSatisfy(hit -> {
            assertThat(hit.docId()).isEqualTo(first);
            assertThat(hit.docVersion()).isEqualTo(1);
        });
    }

    @Test
    void chatStreamsOrderedEventsCitesTwoPagesAndInheritsHeadingsAcrossTurns() throws Exception {
        var created = tree(post("/api/sessions", Map.of("title", "维保测试")), 201);
        String session = created.path("sessionId").asText();
        var body = Map.of("sessionId", session, "question", "VX-204B 的功率和检查周期？",
                "docIds", List.of("demo-specification"), "headingPath", List.of("Maintenance intervals"));
        var first = sendJson("POST", "/api/chat", body);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(header(first, "Content-Type")).contains("text/event-stream", "charset=utf-8");
        assertThat(header(first, "Cache-Control")).isEqualTo("no-cache, no-store");
        assertThat(header(first, "X-Accel-Buffering")).isEqualTo("no");
        var events = events(first);
        assertThat(events.get(0)).isInstanceOf(ChatEvent.Meta.class);
        assertThat(events.get(1)).isInstanceOf(ChatEvent.Retrieval.class);
        assertThat(events.subList(2, events.size() - 3)).isNotEmpty().allMatch(ChatEvent.Token.class::isInstance);
        assertThat(events.subList(events.size() - 3, events.size())).extracting(ChatEvent::type)
                .containsExactly("citations", "verification", "done");
        assertThat(tokens(events)).contains("VX-204B，7.5 kW，60 days[1]");
        var citations = (ChatEvent.Citations) events.get(events.size() - 3);
        assertThat(citations.items()).singleElement().satisfies(citation -> {
            assertThat(citation.docVersion()).isEqualTo(1);
            assertThat(citation.verification()).isEqualTo(VerificationStatus.VERIFIED);
            assertThat(citation.positions()).extracting(position -> position.page()).containsExactly(1, 2);
        });
        var followUp = events(sendJson("POST", "/api/chat", Map.of("sessionId", session, "question", "那它呢")));
        assertThat(((ChatEvent.Meta) followUp.getFirst()).appliedFilters())
                .isEqualTo(new RetrievalFilters(null, null, List.of("Maintenance intervals")));
        assertThat(tree(get("/api/sessions/" + session), 200).path("turns").size()).isEqualTo(4);
        var sessions = tree(get("/api/sessions"), 200).path("items");
        assertThat(sessions.get(0).path("sessionId").asText()).isEqualTo(session);
        assertThat(sessions.get(0).path("turnCount").asInt()).isEqualTo(2);
        assertThat(send("DELETE", "/api/sessions/" + session, BodyPublishers.noBody(), null, Map.of()).statusCode()).isEqualTo(204);
        assertError(get("/api/sessions/" + session), 404, "NOT_FOUND");

        var metrics = get("/actuator/prometheus");
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(text(metrics)).contains("rag_retrieval_stage_seconds", "rag_g1_decisions_total", "rag_model_calls_total");
    }

    @Test
    void seededConversationCanSwitchTopicsCompareAndRecoverAfterRefusal() throws Exception {
        for (String mode : List.of("basic", "deep")) {
            String id = tree(post("/api/sessions", Map.of()), 201).path("sessionId").asText();
            assertThat(turn(id, mode, "VX-204B 的额定功率和检查周期是多少？")).contains("7.5 kW", "60 days");
            assertThat(turn(id, mode, "那它的检查周期呢？")).contains("60 days");
            assertThat(turn(id, mode, "过滤器积灰怎么办？")).contains("断电清理");
            assertThat(turn(id, mode, "北美仓库的退货政策是什么？")).contains("未找到");
            assertThat(turn(id, mode, "VX-204A 和 VX-204B 的功率对比")).contains("5.5 kW", "7.5 kW");
            assertThat(turn(id, mode, "你好")).contains("你好").doesNotContain("kW");
            assertThat(turn(id, mode, "VX-204B 的保修期是多久？")).contains("未找到").doesNotContain("kW");
            assertThat(turn(id, mode, "LOTO 检修前的安全步骤是什么？")).contains("加锁挂牌");
            if (mode.equals("deep")) {
                assertThat(turn(id, mode, "VX-204C 的额定功率是多少？检修前有哪些安全步骤？"))
                        .contains("11 kW", "加锁挂牌", "[1]", "[2]");
            }
        }
    }

    private String turn(String id, String mode, String question) throws Exception {
        // Other tests upload unrelated documents into this shared application context.
        var stream = events(sendJson("POST", "/api/chat", Map.of("sessionId", id, "mode", mode,
                "docIds", List.of("demo-maintenance", "demo-specification"), "question", question)));
        assertThat(stream).noneMatch(ChatEvent.Error.class::isInstance);
        assertThat(stream.getLast()).isInstanceOf(ChatEvent.Done.class);
        return tokens(stream);
    }

    @Test
    void sessionDetailCannotReadForeignScope() throws Exception {
        String id = tree(post("/api/sessions", Map.of("title", "Scoped", "accessRole", " reader ", "department", " ops ")), 201)
                .path("sessionId").asText();
        String legacy = tree(post("/api/sessions", Map.of()), 201).path("sessionId").asText();
        String session = "/api/sessions/" + id;
        String own = "?accessRole=reader&department=ops";
        String foreign = "?accessRole=manager&department=ops";
        assertThat(tree(get(session + own), 200).path("turns").size()).isZero();
        assertError(get(session + foreign), 403, "FORBIDDEN");
        assertError(send("DELETE", session + foreign, BodyPublishers.noBody(), null, Map.of()), 403, "FORBIDDEN");
        assertThat(tree(get("/api/sessions" + own), 200).path("items").toString()).contains(id).doesNotContain(legacy);
        assertThat(tree(get("/api/sessions" + foreign), 200).path("items").toString()).doesNotContain(id, legacy);
        assertThat(tree(get("/api/sessions"), 200).path("items").toString()).contains(id, legacy);
        assertThat(tree(get("/api/sessions?accessRole=&department="), 200).path("items").toString()).contains(id, legacy);
        assertThat(tree(get(session), 200).path("sessionId").asText()).isEqualTo(id);
        assertError(get(session + "?accessRole=bad%20role"), 400, "INVALID_REQUEST");
        assertError(get("/api/sessions?department=" + "x".repeat(65)), 400, "INVALID_REQUEST");
        assertError(post("/api/sessions", Map.of("accessRole", "bad role")), 400, "INVALID_REQUEST");
        assertError(post("/api/sessions", Map.of("department", "x".repeat(65))), 400, "INVALID_REQUEST");

        events(sendJson("POST", "/api/chat", Map.of("sessionId", id, "accessRole", "reader",
                "department", "ops", "question", "first scoped question")));
        events(sendJson("POST", "/api/chat", Map.of("sessionId", id, "accessRole", "manager",
                "department", "ops", "question", "second scoped question")));
        assertError(get(session + own), 403, "FORBIDDEN");
        var turns = tree(get(session + foreign), 200).path("turns");
        assertThat(turns.size()).isEqualTo(2);
        assertThat(turns.toString()).contains("second scoped question").doesNotContain("first scoped question");
        assertThat(send("DELETE", session + foreign, BodyPublishers.noBody(), null, Map.of()).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", "/api/sessions/" + legacy, BodyPublishers.noBody(), null, Map.of()).statusCode()).isEqualTo(204);
    }

    private String uploadAndIndex(String name, byte[] data, String pipeline) throws Exception {
        var uploaded = upload(name, data, Map.of("pipelineType", pipeline, "department", "ops", "accessRoles", "[\"ops\"]"));
        String id = uploaded.path("document").path("id").asText();
        assertThat(uploaded.path("document").path("accessRoles").get(0).asText()).isEqualTo("ops");
        tree(post("/api/docs/" + id + "/parse", Map.of()), 202);
        awaitJob(id);
        if (chunks(id).stream().anyMatch(ChunkItem::needsReview)) {
            for (var chunk : chunks(id)) {
                if (chunk.needsReview()) tree(sendJson("PATCH", "/api/chunks/" + chunk.id(), Map.of("needsReview", false)), 200);
            }
        }
        tree(post("/api/docs/" + id + "/approve", Map.of()), 202);
        awaitJob(id);
        assertThat(tree(get("/api/docs/" + id), 200).path("document").path("status").asText()).isEqualTo("indexed");
        return id;
    }

    private List<ChunkItem> chunks(String id) throws Exception {
        var items = tree(get("/api/chunks?docId=" + id), 200).path("items");
        return json.readerForListOf(ChunkItem.class).readValue(items);
    }

    private void awaitJob(String id) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        JsonNode job;
        do {
            job = tree(get("/api/docs/" + id + "/job"), 200).path("job");
            if ("done".equals(job.path("state").asText())) return;
            assertThat(job.path("state").asText()).as(job.toString()).isNotEqualTo("failed");
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("Job did not reach done: " + job);
    }

    private RetrieveDebugResult debug(Map<String, ?> request) throws Exception {
        return json.treeToValue(tree(post("/api/retrieve/debug", request), 200), RetrieveDebugResult.class);
    }

    private static byte[] markdown(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private byte[] fixture(String filename) throws IOException {
        try (var input = getClass().getResourceAsStream("/phase3/" + filename)) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }

    private List<ChatEvent> events(HttpResponse<byte[]> response) throws IOException {
        assertThat(response.statusCode()).isEqualTo(200);
        var events = new ArrayList<ChatEvent>();
        for (String item : text(response).strip().split("\n\n")) {
            var lines = item.split("\n", 2);
            assertThat(lines).hasSize(2);
            assertThat(lines[1]).startsWith("data: ");
            var event = json.readValue(lines[1].substring(6), ChatEvent.class);
            assertThat(lines[0]).isEqualTo("event: " + event.type());
            events.add(event);
        }
        return events;
    }

    private static String tokens(List<ChatEvent> events) {
        return events.stream().filter(ChatEvent.Token.class::isInstance).map(ChatEvent.Token.class::cast)
                .map(ChatEvent.Token::delta).collect(Collectors.joining());
    }

    private JsonNode upload(String filename, byte[] data, Map<String, String> fields) throws Exception {
        return tree(multipart(filename, BodyPublishers.ofByteArray(data), fields), 201);
    }

    private HttpResponse<byte[]> multipart(String filename, BodyPublisher contents, Map<String, String> fields) throws Exception {
        var form = new StringBuilder();
        fields.forEach((key, value) -> form.append("--").append(BOUNDARY)
                .append("\r\nContent-Disposition: form-data; name=\"").append(key).append("\"\r\n\r\n").append(value).append("\r\n"));
        form.append("--").append(BOUNDARY).append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"")
                .append(filename).append("\"\r\nContent-Type: application/octet-stream\r\n\r\n");
        var body = BodyPublishers.concat(BodyPublishers.ofString(form.toString()), contents,
                BodyPublishers.ofString("\r\n--" + BOUNDARY + "--\r\n"));
        return send("POST", "/api/docs", body, "multipart/form-data; boundary=" + BOUNDARY, Map.of());
    }

    private HttpResponse<byte[]> range(String address, String range) throws Exception {
        return send("GET", address, BodyPublishers.noBody(), null, Map.of("Range", range));
    }

    private HttpResponse<byte[]> get(String address) throws Exception {
        return send("GET", address, BodyPublishers.noBody(), null, Map.of());
    }

    private HttpResponse<byte[]> post(String address, Object value) throws Exception { return sendJson("POST", address, value); }

    private HttpResponse<byte[]> sendJson(String method, String address, Object value) throws Exception {
        return send(method, address, BodyPublishers.ofByteArray(json.writeValueAsBytes(value)), "application/json", Map.of());
    }

    private HttpResponse<byte[]> send(String method, String address, BodyPublisher value, String type,
                                      Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + address)).timeout(TIMEOUT).method(method, value);
        if (type != null) request.header("Content-Type", type);
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode tree(HttpResponse<byte[]> response, int status) throws IOException {
        assertThat(response.statusCode()).as(text(response)).isEqualTo(status);
        return json.readTree(response.body());
    }

    private void assertError(HttpResponse<byte[]> response, int status, String code) throws IOException {
        assertThat(header(response, "Content-Type")).startsWith("application/json");
        assertThat(tree(response, status).path("error").path("code").asText()).isEqualTo(code);
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }

    private static String text(HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }
}
