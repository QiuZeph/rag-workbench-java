package com.ragworkbench.api;

import com.ragworkbench.ingest.DocumentWorkbenchService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;

@RestController
public class AssetsController {
    private final DocumentWorkbenchService documents;

    public AssetsController(DocumentWorkbenchService documents) { this.documents = documents; }

    @GetMapping("/api/assets/{docId}/{file}")
    ResponseEntity<StreamingResponseBody> asset(@PathVariable String docId, @PathVariable String file,
            @RequestHeader(name = HttpHeaders.RANGE, required = false) String range) throws IOException {
        return ObjectResponses.stream(documents.assetMeta(docId, file), () -> documents.asset(docId, file), range);
    }
}
