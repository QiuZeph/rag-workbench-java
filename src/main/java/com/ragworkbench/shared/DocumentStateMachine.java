package com.ragworkbench.shared;

import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.error.RagException;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.Set;

import static com.ragworkbench.contract.DocumentStatus.*;

public final class DocumentStateMachine {
    private static final Map<DocumentStatus, Set<DocumentStatus>> TRANSITIONS = Map.of(
            UPLOADED, Set.of(PARSING),
            PARSING, Set.of(PARSED, REVIEWING, PARSE_FAILED),
            PARSED, Set.of(PARSING, REVIEWING, APPROVED),
            REVIEWING, Set.of(PARSING, APPROVED, INDEXING),
            APPROVED, Set.of(PARSING, REVIEWING, INDEXING),
            INDEXING, Set.of(INDEXED, INDEX_FAILED),
            INDEXED, Set.of(PARSING, REVIEWING, INDEXING, ARCHIVED),
            ARCHIVED, Set.of(PARSING, REVIEWING, INDEXING),
            PARSE_FAILED, Set.of(PARSING),
            INDEX_FAILED, Set.of(PARSING, REVIEWING, APPROVED, INDEXING));

    private DocumentStateMachine() {}

    public static DocumentItem transition(DocumentItem doc, DocumentStatus status) {
        return transition(doc, status, System.currentTimeMillis(), null);
    }

    public static DocumentItem transition(DocumentItem doc, DocumentStatus status, long at, String error) {
        validate(doc.status(), status);
        return new DocumentItem(doc.id(), doc.name(), doc.ext(), doc.bytes(), doc.sha256(), doc.version(), status,
                doc.pipelineType(), doc.parser(), doc.chunker(), doc.pageCount(), doc.chunkCount(),
                doc.needsReviewCount(), error, doc.department(), doc.accessRoles(), doc.createdAt(), at);
    }

    public static void validate(DocumentStatus from, DocumentStatus to) {
        if (from != to && !TRANSITIONS.get(from).contains(to)) {
            throw new RagException("INVALID_DOCUMENT_STATE",
                    "文档状态不能从 " + from.value() + " 切换至 " + to.value() + "。",
                    HttpStatus.CONFLICT, false, Map.of());
        }
    }
}
