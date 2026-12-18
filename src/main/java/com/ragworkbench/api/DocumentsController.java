package com.ragworkbench.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.DocumentWorkbenchService;
import com.ragworkbench.ingest.IngestPipelineService;
import com.ragworkbench.provider.ProviderHttp;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/docs")
public class DocumentsController {
    private final Repository repository;
    private final DocumentWorkbenchService documents;
    private final IngestPipelineService ingest;
    private final IngestQueue queue;

    public DocumentsController(Repository repository, DocumentWorkbenchService documents, IngestPipelineService ingest, IngestQueue queue) {
        this.repository = repository;
        this.documents = documents;
        this.ingest = ingest;
        this.queue = queue;
    }

    @GetMapping
    Map<String, List<DocumentItem>> list(@RequestParam(required = false) String status,
                                        @RequestParam(required = false) String pipelineType,
                                        @RequestParam(required = false) String reviewMode,
                                        @RequestParam(required = false) String qualityStatus,
                                        @RequestParam(required = false) String q) {
        var state = ApiInput.optionalEnum(status, DocumentStatus::fromValue);
        var pipeline = ApiInput.optionalEnum(pipelineType, PipelineType::fromValue);
        var mode = ApiInput.optionalEnum(reviewMode, ReviewMode::fromValue);
        String qStatus = qualityStatus == null || qualityStatus.isBlank() ? null : qualityStatus.strip();
        String query = q == null ? "" : q.toLowerCase(Locale.ROOT);
        var items = repository.documents().stream().filter(doc -> (state == null || doc.status() == state)
                && (pipeline == null || doc.pipelineType() == pipeline)
                && (mode == null || doc.reviewMode() == mode)
                && (qStatus == null || qStatus.equals(doc.qualityStatus()))
                && doc.name().toLowerCase(Locale.ROOT).contains(query))
                .sorted(Comparator.comparingLong(DocumentItem::createdAt).thenComparingInt(DocumentItem::version).reversed()).toList();
        return Map.of("items", items);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    DocumentWorkbenchService.UploadResult upload(@RequestParam MultipartFile file,
                                                 @RequestParam(required = false) String pipelineType,
                                                 @RequestParam(required = false) String department,
                                                 @RequestParam(required = false) String accessRoles,
                                                 @RequestParam(required = false) String reviewMode) throws IOException {
        var pipeline = ApiInput.optionalEnum(pipelineType, PipelineType::fromValue);
        var mode = ApiInput.optionalEnum(reviewMode, ReviewMode::fromValue);
        var access = new DocumentAccess(ApiInput.department(department), formRoles(accessRoles));
        try (var input = file.getInputStream()) {
            return documents.upload(file.getOriginalFilename() == null ? "" : file.getOriginalFilename(), input,
                    file.getSize(), pipeline, access, mode);
        }
    }

    private static List<String> formRoles(String value) {
        if (value == null) return null;
        var data = JsonNodeFactory.instance.objectNode();
        try {
            if (value.strip().startsWith("[")) {
                data.set("accessRoles", ProviderHttp.read(value));
            } else {
                var roles = data.putArray("accessRoles");
                for (String role : value.split(",", -1)) roles.add(role);
            }
        } catch (IOException ignored) {
            throw ApiInput.invalid();
        }
        return new ApiInput(data).roles();
    }

    @GetMapping("/{id}")
    Map<String, DocumentItem> get(@PathVariable String id) { return Map.of("document", require(id)); }

    @PatchMapping("/{id}")
    DocumentWorkbenchService.AccessResult patch(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var reviewMode = input.enumeration("reviewMode", ReviewMode::fromValue);
        return documents.patchDocMetadata(id, new DocumentAccess(input.department(), input.roles()), reviewMode);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id) throws IOException { documents.deleteDoc(id); }

    @GetMapping("/{id}/file")
    ResponseEntity<StreamingResponseBody> file(@PathVariable String id,
            @RequestHeader(name = HttpHeaders.RANGE, required = false) String range) throws IOException {
        return ObjectResponses.stream(documents.documentFileMeta(id), () -> documents.documentFile(id), range);
    }

    @GetMapping("/{id}/job")
    JobResult job(@PathVariable String id) {
        require(id);
        return new JobResult(queue.latest(id));
    }

    @PostMapping("/{id}/parse")
    @ResponseStatus(HttpStatus.ACCEPTED)
    JobStarted parse(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        Integer parent = input.integer("parentTarget", 1, 10_000);
        Integer child = input.integer("childTarget", 1, 3_000);
        if (parent != null && child != null && child > parent) throw ApiInput.invalid();
        var options = new ParseRequest(input.enumeration("pipelineType", PipelineType::fromValue),
                input.enumeration("parserMode", ParserMode::fromValue), input.bool("enableOcrFix"), parent, child,
                input.number("overlap", 0, .9), input.text("xlsxMode"), input.integer("xlsxRowsPerChunk", 1, 1000),
                input.text("xlsxQuestionCol"), input.text("xlsxAnswerCol"), input.bool("enableUrlSubdocs"));
        return new JobStarted(ingest.parse(id, options), "parsing");
    }

    @PostMapping("/{id}/approve")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Approval approve(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var approval = ingest.approve(id, !Boolean.FALSE.equals(input.bool("autoIndex")),
                input.integer("expectedVersion", 1, Integer.MAX_VALUE), input.text("operator"));
        return new Approval(approval.document(), approval.jobId());
    }

    @PostMapping("/{id}/rechunk")
    IngestPipelineService.RechunkResult rechunk(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        Integer parent = input.integer("parentTarget", 1, 10_000);
        Integer child = input.integer("childTarget", 1, 3_000);
        if (parent != null && child != null && child > parent) throw ApiInput.invalid();
        var options = new ParseRequest(input.enumeration("pipelineType", PipelineType::fromValue),
                null, null, parent, child, input.number("overlap", 0, .9),
                input.text("xlsxMode"), input.integer("xlsxRowsPerChunk", 1, 1000),
                input.text("xlsxQuestionCol"), input.text("xlsxAnswerCol"), null);
        return ingest.rechunk(id, options, Boolean.TRUE.equals(input.bool("forceOverwrite")));
    }

    @GetMapping("/{id}/layout")
    Map<String, Object> layout(@PathVariable String id) throws IOException {
        return Map.of("layout", ingest.layoutSnapshot(id));
    }

    @GetMapping("/{id}/quality")
    Map<String, Object> quality(@PathVariable String id) {
        return Map.of("quality", ingest.qualityReport(id));
    }

    @PostMapping("/{id}/quality/recheck")
    Map<String, Object> recheckQuality(@PathVariable String id) {
        return Map.of("quality", ingest.recheckQuality(id));
    }

    @PostMapping("/{id}/quality/issues/{issueId}/ack")
    Map<String, Object> acknowledgeIssue(@PathVariable String id, @PathVariable String issueId,
                                         @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        return Map.of("quality", ingest.acknowledgeIssue(id, issueId, input.text("operator")));
    }

    @PostMapping("/{id}/enrichment")
    Map<String, DocumentItem> enrichment(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        String summary = input.text("summary");
        List<String> keywords = input.ids("keywords", 0);
        boolean retry = Boolean.TRUE.equals(input.bool("retry"));
        return Map.of("document", ingest.updateEnrichment(id, summary, keywords, retry));
    }

    @PostMapping("/{id}/reindex")
    @ResponseStatus(HttpStatus.ACCEPTED)
    JobStarted reindex(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var ids = new ApiInput(body).ids("chunkIds", 0);
        return new JobStarted(ingest.index(id, ids == null || ids.isEmpty() ? null : ids), "indexing");
    }

    private DocumentItem require(String id) {
        return repository.document(id).orElseThrow(() -> RagException.notFound("文档"));
    }

    record JobResult(@JsonInclude(JsonInclude.Include.ALWAYS) ParseJobStatus job) {}
    record JobStarted(String jobId, String status) {}
    record Approval(DocumentItem document, @JsonInclude(JsonInclude.Include.NON_NULL) String jobId) {}
}
