package com.ragworkbench.provider;

import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import org.springframework.http.HttpStatus;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@FunctionalInterface
public interface VlmOcrClient {
    String PROMPT = "按阅读顺序逐字转录这一页。保留表格（Markdown）、公式、标题、链接、编号。只输出转录原文。";

    String transcribe(byte[] pngBytes, String fallbackText);

    static VlmOcrClient create(RagProperties properties, ProviderHttp.Transport transport) {
        if (properties.mode() == RagMode.MOCK) {
            return (bytes, fallback) -> fallback == null || fallback.isBlank()
                    ? "设备维护记录。应在断电后检查过滤器和控制面板。" : fallback;
        }
        var config = properties.vlm();
        return (bytes, fallback) -> {
            ProviderHttp.requireKey(config.key(), "VLM_KEY_MISSING", "未配置视觉 OCR API Key。");
            boolean omni = config.model().matches("(?i)^qwen[\\d.]*-omni.*");
            var body = new HashMap<String, Object>();
            body.put("model", config.model());
            body.put("temperature", 0);
            body.put("messages", List.of(Map.of("role", "user", "content", List.of(
                    Map.of("type", "text", "text", PROMPT),
                    Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,"
                            + Base64.getEncoder().encodeToString(bytes)))))));
            if (omni) {
                body.put("stream", true);
                body.put("modalities", List.of("text"));
                if (config.model().matches("(?i)^qwen3\\.8-omni-flash(?:-.*)?$")) {
                    body.put("reasoning_effort", "none");
                    body.put("max_tokens", 2200);
                }
            }
            var request = ProviderHttp.post(ProviderHttp.endpoint(config.url(), "/chat/completions"),
                    config.key(), body, omni ? 90 : 30);
            return ProviderHttp.retry(() -> {
                String content;
                if (omni) {
                    content = ProviderHttp.exchange(transport, request, VlmOcrClient::deltas);
                } else {
                    var root = ProviderHttp.json(transport, request);
                    content = root == null ? null : root.path("choices").path(0).path("message").path("content").textValue();
                }
                if (content == null || content.isBlank()) {
                    throw ProviderHttp.error("OCR_EMPTY_RESPONSE", "视觉模型未返回转录文本。", HttpStatus.BAD_GATEWAY, true);
                }
                return content;
            });
        };
    }

    private static String deltas(InputStream body) throws IOException {
        var content = new StringBuilder();
        var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        for (String line; (line = reader.readLine()) != null; ) {
            if (!line.startsWith("data:")) continue;
            String value = line.substring(5).strip();
            if (value.equals("[DONE]")) break;
            if (value.isEmpty()) continue;
            var node = ProviderHttp.read(value);
            if (node == null) continue;
            if (node.hasNonNull("error")) {
                throw ProviderHttp.error("UPSTREAM_STREAM_ERROR", "模型流式响应中断。", HttpStatus.BAD_GATEWAY, true);
            }
            var delta = node.path("choices").path(0).path("delta").path("content");
            if (delta.isTextual()) content.append(delta.textValue());
        }
        return content.toString();
    }
}
