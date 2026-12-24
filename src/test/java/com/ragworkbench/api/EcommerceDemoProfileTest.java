package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChatEvent;
import com.ragworkbench.contract.VerificationStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"rag.mode=mock", "rag.seed-demo=true", "rag.demo-profile=ecommerce"})
class EcommerceDemoProfileTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Test
    void seedsEcommerceCorpusAndSupportsTableConflictRbacAndRefusal() throws Exception {
        var docs = getTree("/api/docs").path("items");
        assertThat(docs.size()).isEqualTo(10);
        int indexedCount = 0;
        for (JsonNode d : docs) {
            if ("indexed".equals(d.path("status").asText())) indexedCount++;
        }
        assertThat(indexedCount).isEqualTo(5);
        assertThat(docs.toString()).contains(
                "平台售后服务与退换货规范.md",
                "电商类目佣金与履约时效表.pdf",
                "商家结算与财务对账制度.md",
                "大促活动报名与价格保护规则.md",
                "仓储揽收与异常物流赔付SOP.md",
                "直播带货合规与违禁词审核指引.pdf");

        var pdf = get("/api/docs/demo-ecom-commission/file");
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(new String(pdf.body(), StandardCharsets.US_ASCII)).startsWith("%PDF-");
        var commissionChunks = getTree("/api/chunks?docId=demo-ecom-commission").path("items");
        assertThat(commissionChunks.size()).isEqualTo(3);

        var adQuality = getTree("/api/docs/demo-ecom-ad-review/quality").path("quality");
        assertThat(adQuality.path("overallStatus").asText()).isEqualTo("review_required");
        assertThat(adQuality.path("openReviewCount").asInt()).isEqualTo(1);

        var glossary = getTree("/api/glossary").path("items");
        assertThat(glossary.size()).isEqualTo(10);
        assertThat(glossary.toString()).contains("技术服务费", "运费险", "T+7 结算", "价格保护", "虚假发货", "类目保证金");

        var reports = getTree("/api/eval/reports").path("reports");
        assertThat(reports.toString()).contains("live-benchmark-48q");
        var evalDetail = getTree("/api/eval/reports/live-benchmark-48q");
        assertThat(evalDetail.path("datasetId").asText()).isEqualTo("dataset-u1");
        assertThat(evalDetail.path("metrics").size()).isEqualTo(6);
        assertThat(evalDetail.path("metrics").get(0).path("n").asInt()).isEqualTo(48);
        assertThat(evalDetail.path("metrics").get(3).path("mrr").asDouble()).isGreaterThan(0.79);
        assertThat(evalDetail.path("metrics").get(2).path("refusalAccuracy").asDouble()).isEqualTo(0.875);

        for (String mode : List.of("basic", "deep")) {
            String sid = postTree("/api/sessions", Map.of()).path("sessionId").asText();

            // 1. Table lookup with 2-page PDF Bbox citation
            var firstEvents = ask(sid, mode, "数码家电（EC-3C）的佣金费率和发货时效是多少？", "admin");
            assertThat(tokens(firstEvents)).contains("2.5%", "24 小时");
            var citations = firstEvents.stream().filter(ChatEvent.Citations.class::isInstance)
                    .map(ChatEvent.Citations.class::cast).findFirst().orElseThrow();
            assertThat(citations.items()).isNotEmpty();
            if (mode.equals("basic")) {
                assertThat(citations.items().getFirst().verification()).isEqualTo(VerificationStatus.VERIFIED);
            } else {
                assertThat(citations.items().getFirst().verification())
                        .isIn(VerificationStatus.VERIFIED, VerificationStatus.REFERENCE);
            }
            assertThat(citations.items().getFirst().positions()).extracting(p -> p.page()).containsExactly(1, 2);

            // 2. Dual-category comparison
            var cmp = tokens(ask(sid, mode, "数码家电和服饰鞋包的佣金费率有什么区别？", "admin"));
            assertThat(cmp).contains("2.5%", "5.0%");

            // 3. Conflict clause dual citation (normal 48h vs promo 72h)
            var conflict = tokens(ask(sid, mode, "退货退款审核时效是多久？大促期间有冲突吗？", "admin"));
            assertThat(conflict).contains("48 小时", "72 小时");

            // 4. After-sales return & freight insurance
            var freight = tokens(ask(sid, mode, "七天无理由退货和运费险怎么理赔？", "admin"));
            assertThat(freight).contains("7 天", "12 元");

            // 5. Out-of-scope refusal
            var refused = tokens(ask(sid, mode, "跨境海外仓关税补贴标准是什么？", "admin"));
            assertThat(refused).contains("未找到");

            // 6. RBAC isolation on finance settlement doc & ops logistics doc
            var financeAllowed = tokens(ask(sid, mode, "商家结算周期和对账时间是什么？", "finance"));
            assertThat(financeAllowed).contains("T+7", "每月 5 日前");
            var opsBlocked = tokens(ask(sid, mode, "商家结算周期和对账时间是什么？", "ops"));
            assertThat(opsBlocked).contains("未找到").doesNotContain("T+7");

            var opsLogistics = tokens(ask(sid, mode, "虚假发货怎么判定和赔付？", "ops"));
            assertThat(opsLogistics).contains("24 小时", "10%");
            var financeBlockedLogistics = tokens(ask(sid, mode, "虚假发货怎么判定和赔付？", "finance"));
            assertThat(financeBlockedLogistics).contains("未找到").doesNotContain("虚假发货");

            // 7. New promotion & deposit docs
            var promo = tokens(ask(sid, mode, "大促商品的价格保护和跨店满减怎么算？", "admin"));
            assertThat(promo).contains("15 天", "300");
            var deposit = tokens(ask(sid, mode, "数码家电类目的保证金是多少？", "admin"));
            assertThat(deposit).contains("50000 元");

            // 8. Greeting does not leak domain facts
            var hi = tokens(ask(sid, mode, "你好", "admin"));
            assertThat(hi).contains("你好").doesNotContain("2.5%");
        }
    }

    @Test
    void isolatesChatSessionsByClientIdHeader() throws Exception {
        String clientA = "visitor-alpha-0001";
        String clientB = "visitor-beta-0002";

        String sidA = postTree("/api/sessions", Map.of("title", "访客A会话"), clientA).path("sessionId").asText();
        var eventsA = ask(sidA, "basic", "数码家电（EC-3C）的佣金费率和发货时效是多少？", "admin", clientA);
        assertThat(tokens(eventsA)).contains("2.5%", "24 小时");

        // Visitor A sees their own session with 1 recorded turn
        var listA = getTree("/api/sessions", clientA).path("items");
        assertThat(listA.size()).isEqualTo(1);
        assertThat(listA.get(0).path("sessionId").asText()).isEqualTo(sidA);
        assertThat(listA.get(0).path("turnCount").asInt()).isEqualTo(1);
        assertThat(get("/api/sessions/" + sidA, clientA).statusCode()).isEqualTo(200);

        // Visitor B cannot list, read, chat into, or delete Visitor A's session
        assertThat(getTree("/api/sessions", clientB).path("items").size()).isZero();
        assertThat(get("/api/sessions/" + sidA, clientB).statusCode()).isEqualTo(404);
        assertThat(delete("/api/sessions/" + sidA, clientB).statusCode()).isEqualTo(404);
        var crossChat = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/chat"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Client-Id", clientB)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("sessionId", sidA, "question", "你好"))))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(crossChat.statusCode()).isEqualTo(404);

        // Requests without X-Client-Id cannot see or access browser-scoped sessions
        var anonList = getTree("/api/sessions").path("items");
        assertThat(anonList.toString()).doesNotContain(sidA);
        assertThat(get("/api/sessions/" + sidA).statusCode()).isEqualTo(404);

        // Malformed X-Client-Id fails closed with 400
        assertThat(get("/api/sessions", "bad/client!").statusCode()).isEqualTo(400);

        // Visitor A can delete their own session cleanly
        assertThat(delete("/api/sessions/" + sidA, clientA).statusCode()).isEqualTo(204);
        assertThat(getTree("/api/sessions", clientA).path("items").size()).isZero();
    }

    private List<ChatEvent> ask(String sid, String mode, String question, String accessRole) throws Exception {
        return ask(sid, mode, question, accessRole, null);
    }

    private List<ChatEvent> ask(String sid, String mode, String question, String accessRole, String clientId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/chat"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json");
        if (clientId != null) builder.header("X-Client-Id", clientId);
        var req = builder.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("sessionId", sid, "mode", mode, "question", question, "accessRole", accessRole))))
                .build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(res.statusCode()).isEqualTo(200);
        var events = new ArrayList<ChatEvent>();
        for (String item : new String(res.body(), StandardCharsets.UTF_8).strip().split("\n\n")) {
            var lines = item.split("\n", 2);
            events.add(json.readValue(lines[1].substring(6), ChatEvent.class));
        }
        assertThat(events).noneMatch(ChatEvent.Error.class::isInstance);
        assertThat(events.getLast()).isInstanceOf(ChatEvent.Done.class);
        return events;
    }

    private static String tokens(List<ChatEvent> events) {
        return events.stream().filter(ChatEvent.Token.class::isInstance)
                .map(ChatEvent.Token.class::cast).map(ChatEvent.Token::delta).collect(Collectors.joining());
    }

    private HttpResponse<byte[]> get(String path) throws Exception {
        return get(path, null);
    }

    private HttpResponse<byte[]> get(String path, String clientId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT).GET();
        if (clientId != null) builder.header("X-Client-Id", clientId);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> delete(String path, String clientId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT).DELETE();
        if (clientId != null) builder.header("X-Client-Id", clientId);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode getTree(String path) throws Exception {
        return getTree(path, null);
    }

    private JsonNode getTree(String path, String clientId) throws Exception {
        var r = get(path, clientId);
        assertThat(r.statusCode()).isEqualTo(200);
        return json.readTree(r.body());
    }

    private JsonNode postTree(String path, Object body) throws Exception {
        return postTree(path, body, null);
    }

    private JsonNode postTree(String path, Object body, String clientId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json");
        if (clientId != null) builder.header("X-Client-Id", clientId);
        var req = builder.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        var r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(r.statusCode()).isIn(200, 201);
        return json.readTree(r.body());
    }
}
