package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.ingest.DocumentWorkbenchService;
import com.ragworkbench.ingest.IngestPipelineService;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/chunks")
public class ChunksController {
    private final Repository repository;
    private final DocumentWorkbenchService documents;
    private final IngestPipelineService ingest;

    public ChunksController(Repository repository, DocumentWorkbenchService documents, IngestPipelineService ingest) {
        this.repository = repository;
        this.documents = documents;
        this.ingest = ingest;
    }

    @GetMapping
    ChunkList list(@RequestParam(required = false) String docId, @RequestParam(required = false) String kind,
                   @RequestParam(required = false) String needsReview, @RequestParam(required = false) String level,
                   @RequestParam(required = false) Integer page, @RequestParam(required = false) String issueCode,
                   @RequestParam(required = false) String sort) {
        var type = ApiInput.optionalEnum(kind, ChunkKind::fromValue);
        if (needsReview != null && !needsReview.isEmpty() && !Set.of("true", "false").contains(needsReview)
                || level != null && !level.isEmpty() && !Set.of("parent", "child", "all").contains(level)
                || page != null && page < 1) throw ApiInput.invalid();
        Boolean review = needsReview == null || needsReview.isEmpty() ? null : Boolean.valueOf(needsReview);
        String codeFilter = issueCode == null || issueCode.isBlank() ? null : issueCode.strip();
        List<ChunkItem> all;
        if (docId == null || docId.isEmpty()) {
            all = repository.documents().stream().flatMap(doc -> repository.chunks(doc.id()).stream()).toList();
        } else {
            repository.document(docId).orElseThrow(() -> RagException.notFound("文档"));
            all = repository.chunks(docId);
        }
        var parents = all.stream().map(ChunkItem::parentId).filter(Objects::nonNull).collect(Collectors.toSet());
        var stream = all.stream().filter(chunk -> (type == null || chunk.kind() == type)
                && (review == null || chunk.needsReview() == review)
                && (!"parent".equals(level) || parents.contains(chunk.id()))
                && (!"child".equals(level) || chunk.parentId() != null)
                && (page == null || chunk.positions().stream().anyMatch(p -> p.page() == page))
                && (codeFilter == null || (chunk.meta() != null && chunk.meta().qualityIssueCodes() != null
                && chunk.meta().qualityIssueCodes().contains(codeFilter))));
        if ("risk".equals(sort)) {
            stream = stream.sorted(java.util.Comparator.comparing((ChunkItem c) -> !c.needsReview())
                    .thenComparingInt(ChunkItem::ordinal));
        }
        var items = stream.toList();
        return new ChunkList(items, items.size());
    }

    @PatchMapping("/{id}")
    DocumentWorkbenchService.PatchResult patch(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        return documents.patch(id, new DocumentWorkbenchService.ChunkPatch(input.content("content"), input.headings(),
                input.bool("needsReview"), input.text("reason")));
    }

    @PostMapping("/merge")
    DocumentWorkbenchService.MergeResult merge(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        return documents.merge(input.requiredId("docId"), ApiInput.require(input.ids("chunkIds", 2)), input.text("reason"));
    }

    @PostMapping("/split")
    DocumentWorkbenchService.SplitResult split(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        return documents.split(input.requiredId("chunkId"), ApiInput.require(input.integer("splitOffset", 1, Integer.MAX_VALUE)),
                input.text("reason"));
    }

    @PostMapping("/{id}/reparse")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> reparse(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var mode = input.enumeration("parserMode", ParserMode::fromValue);
        if (mode == ParserMode.AUTO) throw ApiInput.invalid();
        return Map.of("jobId", ingest.reparse(id, new ParseRequest(null, mode, null, null, null, null),
                input.integer("dpi", 72, 300)));
    }

    record ChunkList(List<ChunkItem> items, int total) {}
}
