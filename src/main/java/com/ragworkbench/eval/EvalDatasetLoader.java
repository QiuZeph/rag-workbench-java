package com.ragworkbench.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

@Component
public final class EvalDatasetLoader {
    private static final Pattern DATASET_ID = Pattern.compile("[a-zA-Z0-9_-]+");
    private static final List<EvalQuestion> MOCK = List.of(
            new EvalQuestion("q-01", "变频器过热如何排查？", List.of("demo-thermal"), List.of("demo-maintenance"),
                    null, null, null, null, null),
            new EvalQuestion("q-02", "VX-204B 的功率和检查周期？", List.of("demo-power-table"), List.of("demo-specification"),
                    null, null, null, null, null),
            new EvalQuestion("q-03", "北美仓库的退货政策是什么？", List.of(), null, false, null, null, null, null),
            new EvalQuestion("q-04", "LOTO", List.of("demo-isolation"), List.of("demo-maintenance"),
                    null, null, null, null, null));

    private final EvalProperties settings;
    private final RagMode mode;
    private final ObjectMapper json;

    public EvalDatasetLoader(EvalProperties settings, RagProperties properties, ObjectMapper json) {
        this.settings = settings;
        this.mode = properties.mode();
        this.json = json;
    }

    public String datasetId(String requested) {
        String id = requested == null ? Objects.requireNonNullElse(settings.datasetId(),
                mode == RagMode.MOCK ? "mock" : "dataset") : requested;
        if (!DATASET_ID.matcher(id).matches()) throw new RagException("INVALID_DATASET_ID", "评测集 ID 无效。");
        return id;
    }

    public List<EvalQuestion> load(String requested) {
        String id = datasetId(requested);
        var explicit = settings.datasetPath();
        if (explicit == null && mode == RagMode.MOCK && ("mock".equals(id) || "dataset".equals(id))) return MOCK;
        var path = explicit == null ? settings.datasetDir().resolve(id + ".jsonl") : explicit;
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            var questions = new ArrayList<EvalQuestion>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) questions.add(question(json.readTree(line)));
            }
            return List.copyOf(questions);
        } catch (NoSuchFileException ignored) {
            throw new RagException("DATASET_NOT_FOUND", "找不到评测集。", HttpStatus.NOT_FOUND, false, Map.of());
        } catch (IOException | IllegalArgumentException ignored) {
            throw new RagException("INVALID_DATASET", "评测集格式不正确。", HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
        }
    }

    private static EvalQuestion question(JsonNode node) {
        if (!node.isObject()) throw new IllegalArgumentException();
        String id = string(node, "id");
        String query = string(node, "query");
        var gold = strings(node, "goldChunkIds");
        if (id == null || id.isEmpty() || query == null || query.isEmpty() || gold == null) {
            throw new IllegalArgumentException();
        }
        return new EvalQuestion(id, query, gold, strings(node, "goldDocIds"), bool(node, "answerable"),
                bool(node, "judgeSample"), string(node, "category"), string(node, "expectedAnswer"), strings(node, "tags"));
    }

    private static String string(JsonNode object, String field) {
        var value = object.get(field);
        if (value == null) return null;
        if (!value.isTextual()) throw new IllegalArgumentException();
        return value.textValue();
    }

    private static Boolean bool(JsonNode object, String field) {
        var value = object.get(field);
        if (value == null) return null;
        if (!value.isBoolean()) throw new IllegalArgumentException();
        return value.booleanValue();
    }

    private static List<String> strings(JsonNode object, String field) {
        var value = object.get(field);
        if (value == null) return null;
        if (!value.isArray()) throw new IllegalArgumentException();
        var values = new ArrayList<String>(value.size());
        value.forEach(item -> {
            if (!item.isTextual()) throw new IllegalArgumentException();
            values.add(item.textValue());
        });
        return values;
    }
}
