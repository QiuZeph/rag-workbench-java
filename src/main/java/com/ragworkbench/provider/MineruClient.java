package com.ragworkbench.provider;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.storage.cache.RateLimiterService;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.zip.ZipInputStream;

public class MineruClient {
    private static final long MAX_EXPANDED = 256L * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final long TIMEOUT_MS = 600_000;

    public record SubmitInput(byte[] file, String name, String mode, boolean ocr, String lang, List<Integer> pageRange) {}
    public record JobRef(String taskId) {}
    public record JobState(String state, Double progress, String message, String artifactUrl) {}
    public record Artifact(List<Block> blocks, String markdown, Map<String, byte[]> assets) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Block(String type, @JsonProperty("page_idx") Integer pageIdx, String text,
                        @JsonProperty("text_level") Integer textLevel, @JsonProperty("table_body") String tableBody,
                        @JsonProperty("table_caption") List<String> tableCaption, @JsonProperty("img_path") String imgPath,
                        @JsonProperty("image_caption") List<String> imageCaption, @JsonProperty("img_caption") List<String> imgCaption,
                        String latex, List<Double> bbox) {
        public List<String> caption() {
            return imageCaption != null ? imageCaption : imgCaption == null ? List.of() : imgCaption;
        }
    }

    private final boolean mock;
    private final RagProperties.Mineru config;
    private final RateLimiterService limiter;
    private final ProviderHttp.Transport transport;
    private final LongConsumer sleeper;

    public MineruClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport) {
        this(properties, limiter, transport, ProviderHttp::sleep);
    }

    public MineruClient(RagProperties properties, RateLimiterService limiter, ProviderHttp.Transport transport, LongConsumer sleeper) {
        mock = properties.mode() == RagMode.MOCK;
        config = properties.mineru();
        this.limiter = limiter;
        this.transport = transport;
        this.sleeper = sleeper;
    }

    public boolean configured() { return config.key() != null && !config.key().isBlank(); }

    public JobRef submit(SubmitInput input) {
        if (mock) return new JobRef("mock-mineru");
        requireKey();
        limiter.acquire(RateLimiterService.Bucket.INGEST_MINERU);
        var file = new LinkedHashMap<String, Object>();
        file.put("name", input.name());
        file.put("is_ocr", input.ocr());
        if (input.pageRange() != null) {
            file.put("page_ranges", String.join("-", input.pageRange().stream().map(String::valueOf).toList()));
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("files", List.of(file));
        body.put("model_version", input.mode());
        if (input.lang() != null) body.put("language", input.lang());
        var response = ProviderHttp.json(transport, ProviderHttp.post(
                ProviderHttp.endpoint(config.url(), "/file-urls/batch"), config.key(), body, 30));
        var data = response == null ? null : response.path("data");
        String id = data == null ? "" : data.path("batch_id").asText("");
        String upload = data == null ? "" : data.path("file_urls").path(0).asText("");
        if (response == null || response.path("code").asInt(-1) != 0 || id.isBlank() || upload.isBlank()) {
            throw badGateway("MINERU_SUBMIT_FAILED", "MinerU 提交失败。", true);
        }
        ProviderHttp.exchange(transport, ProviderHttp.request(upload, null, 90)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(input.file())).build(), stream -> null);
        return new JobRef(id);
    }

    public JobState poll(JobRef ref) {
        if (mock) return new JobState("done", 1d, null, "mock-mineru");
        requireKey();
        var result = ProviderHttp.json(transport, ProviderHttp.request(ProviderHttp.endpoint(config.url(),
                "/extract-results/batch/" + ProviderHttp.encode(ref.taskId())), config.key(), 30).GET().build());
        if (result == null || result.path("code").asInt(-1) != 0) {
            throw badGateway("MINERU_POLL_FAILED", "MinerU 查询任务失败。", true);
        }
        var item = result.path("data").path("extract_result").path(0);
        var progress = item.path("extract_progress");
        int total = progress.path("total_pages").asInt();
        String state = switch (item.path("state").asText()) {
            case "done", "failed", "running" -> item.path("state").asText();
            default -> "pending";
        };
        return new JobState(state, total > 0 ? progress.path("extracted_pages").asDouble() / total : null,
                item.path("err_msg").textValue(), item.path("full_zip_url").textValue());
    }

    public Artifact fetchArtifact(String url) {
        if (mock) return new Artifact(List.of(new Block("text", 0, "设备维护应先切断电源。",
                null, null, null, null, null, null, null, null)), "", Map.of());
        return ProviderHttp.exchange(transport, ProviderHttp.request(url, null, 90).GET().build(), MineruClient::extract);
    }

    public Artifact parse(SubmitInput input) {
        var ref = submit(input);
        long deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000;
        long wait = 2000;
        long scheduledWait = 0;
        while (System.nanoTime() < deadline && scheduledWait < TIMEOUT_MS) {
            var state = poll(ref);
            if (state.state().equals("done") && state.artifactUrl() != null && !state.artifactUrl().isBlank()) {
                return fetchArtifact(state.artifactUrl());
            }
            if (state.state().equals("failed") || state.state().equals("done")) {
                throw badGateway("MINERU_PARSE_FAILED", "MinerU 解析未返回可用产物。", false);
            }
            long remaining = Math.max(0, (deadline - System.nanoTime()) / 1_000_000);
            long pause = Math.min(wait, Math.min(TIMEOUT_MS - scheduledWait, remaining));
            if (pause == 0) break;
            sleeper.accept(pause);
            scheduledWait += pause;
            wait = Math.min(wait * 2, 8000);
        }
        throw ProviderHttp.error("MINERU_TIMEOUT", "MinerU 解析超时。", HttpStatus.GATEWAY_TIMEOUT, true);
    }

    private static Artifact extract(InputStream input) throws IOException {
        List<Block> blocks = List.of();
        String markdown = "";
        var assets = new LinkedHashMap<String, byte[]>();
        boolean contentRead = false, markdownRead = false;
        long expanded = 0;
        int entries = 0;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(input)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++entries > MAX_ENTRIES) {
                    throw badGateway("MINERU_ARTIFACT_TOO_LARGE", "MinerU 产物包含过多条目。", false);
                }
                String name = entry.getName();
                boolean safe = !entry.isDirectory() && safePath(name);
                String basename = name.substring(name.lastIndexOf('/') + 1);
                String lower = name.toLowerCase(Locale.ROOT);
                boolean content = safe && !contentRead && lower.endsWith("_content_list.json");
                boolean md = safe && !markdownRead && (lower.equals("full.md") || lower.endsWith("/full.md"));
                boolean image = safe && lower.matches("(?:.*/)?images/[^/]+")
                        && basename.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") && !basename.endsWith(".");
                var data = content || md || image ? new ByteArrayOutputStream() : null;
                for (int n; (n = zip.read(buffer)) >= 0; ) {
                    expanded += n;
                    if (expanded > MAX_EXPANDED) throw badGateway("MINERU_ARTIFACT_TOO_LARGE", "MinerU 产物超过大小限制。", false);
                    if (data != null) data.write(buffer, 0, n);
                }
                if (content) {
                    blocks = new ObjectMapper().readValue(data.toByteArray(), new TypeReference<List<Block>>() {});
                    if (blocks == null) blocks = List.of();
                    contentRead = true;
                } else if (md) {
                    markdown = data.toString(StandardCharsets.UTF_8);
                    markdownRead = true;
                } else if (image) {
                    assets.putIfAbsent(basename, data.toByteArray());
                }
            }
        }
        return new Artifact(blocks, markdown, assets);
    }

    private static boolean safePath(String name) {
        if (name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 || name.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String part : name.split("/", -1)) {
            if (part.isBlank() || part.strip().equals(".") || part.strip().equals("..")) return false;
        }
        return true;
    }

    private void requireKey() {
        ProviderHttp.requireKey(config.key(), "MINERU_TOKEN_MISSING", "未配置 MinerU API Token。");
    }

    private static RuntimeException badGateway(String code, String message, boolean retryable) {
        return ProviderHttp.error(code, message, HttpStatus.BAD_GATEWAY, retryable);
    }
}
