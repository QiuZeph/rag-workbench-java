package com.ragworkbench.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.RagProperties;
import com.ragworkbench.contract.RagMode;
import com.ragworkbench.error.RagException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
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
        if (!DATASET_ID.matcher(id).matches()) throw invalidDatasetId();
        return id;
    }

    public List<EvalQuestion> load(String requested) {
        String id = datasetId(requested);
        var explicit = settings.datasetPath();
        if (explicit == null && mode == RagMode.MOCK && ("mock".equals(id) || "dataset".equals(id))) return MOCK;
        try {
            Path path = explicit == null ? resolveDataset(id) : explicit;
            if (Files.size(path) > settings.maxFileBytes()) throw invalidDataset();
            try (var bytes = new LimitedInput(Files.newInputStream(path), settings.maxFileBytes());
                 var reader = new BufferedReader(new InputStreamReader(bytes, StandardCharsets.UTF_8.newDecoder()))) {
                var questions = new ArrayList<EvalQuestion>();
                var seen = new HashSet<String>();
                String line;
                while ((line = readLine(reader)) != null) {
                    if (line.isBlank()) continue;
                    if (questions.size() == settings.maxQuestions()) throw invalidDataset();
                    var question = question(json.readTree(line));
                    if (!seen.add(question.id())) throw invalidDataset();
                    questions.add(question);
                }
                if (questions.isEmpty()) throw invalidDataset();
                return List.copyOf(questions);
            }
        } catch (NoSuchFileException ignored) {
            throw new RagException("DATASET_NOT_FOUND", "找不到评测集。", HttpStatus.NOT_FOUND, false, Map.of());
        } catch (IOException | IllegalArgumentException ignored) {
            throw invalidDataset();
        }
    }

    private Path resolveDataset(String id) throws IOException {
        Path base = settings.datasetDir().toAbsolutePath().normalize().toRealPath();
        Path candidate = base.resolve(id + ".jsonl").normalize();
        if (Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException(id);
        Path target;
        try {
            target = candidate.toRealPath();
        } catch (NoSuchFileException missing) {
            if (!Files.isSymbolicLink(candidate)) throw missing;
            throw invalidDatasetId();
        } catch (FileSystemLoopException loop) {
            throw invalidDatasetId();
        }
        return requireContainedFile(base, target);
    }

    static Path requireContainedFile(Path base, Path target) {
        if (!target.startsWith(base) || !Files.isRegularFile(target)) throw invalidDatasetId();
        return target;
    }

    private String readLine(BufferedReader reader) throws IOException {
        var line = new StringBuilder();
        int character;
        while ((character = reader.read()) != -1) {
            if (character == '\n' || character == '\r') return line.toString();
            if (line.length() == settings.maxLineChars()) throw invalidDataset();
            line.append((char) character);
        }
        return line.isEmpty() ? null : line.toString();
    }

    private static EvalQuestion question(JsonNode node) {
        if (node == null || !node.isObject()) throw invalidDataset();
        String id = string(node, "id");
        String query = string(node, "query");
        var gold = strings(node, "goldChunkIds");
        var documents = strings(node, "goldDocIds");
        if (id == null || id.isBlank() || query == null || query.isBlank() || gold == null
                || gold.stream().anyMatch(String::isBlank)
                || documents != null && documents.stream().anyMatch(String::isBlank)) {
            throw invalidDataset();
        }
        return new EvalQuestion(id, query, gold, documents, bool(node, "answerable"),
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

    private static RagException invalidDataset() {
        return new RagException("INVALID_DATASET", "评测集格式不正确。", HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
    }

    private static RagException invalidDatasetId() {
        return new RagException("INVALID_DATASET_ID", "评测集 ID 无效。");
    }

    private static final class LimitedInput extends FilterInputStream {
        private long remaining;

        private LimitedInput(InputStream input, long limit) {
            super(input);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value != -1) consume(1);
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int count = in.read(bytes, offset, (int) Math.min(length - 1L, remaining) + 1);
            if (count > 0) consume(count);
            return count;
        }

        private void consume(int count) {
            remaining -= count;
            if (remaining < 0) throw invalidDataset();
        }
    }
}
