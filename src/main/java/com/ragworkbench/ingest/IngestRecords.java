package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.shared.DocumentStateMachine;
import com.ragworkbench.storage.repo.ChunkEdit;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

final class IngestRecords {
    private IngestRecords() {}

    static long after(DocumentItem doc) {
        return Math.max(System.currentTimeMillis(), doc.updatedAt() + 1);
    }

    static DocumentItem transition(DocumentItem doc, DocumentStatus next) {
        return DocumentStateMachine.transition(doc, next, after(doc), null);
    }

    static DocumentItem withAccess(DocumentItem d, DocumentStatus status, DocumentAccess access, long updatedAt, String error) {
        return new DocumentItem(d.id(), d.name(), d.ext(), d.bytes(), d.sha256(), d.version(), status, d.pipelineType(),
                d.parser(), d.chunker(), d.pageCount(), d.chunkCount(), d.needsReviewCount(), error,
                access.department(), access.accessRoles(), d.createdAt(), updatedAt,
                d.reviewMode(), d.qualityStatus(), d.qualityIssueCount(), d.approvalSource(),
                d.approvedBy(), d.approvedAt(), d.layoutSnapshotKey(), d.qualityReportKey(),
                d.docSummary(), d.docKeywords(), d.enrichmentStatus(), d.enrichmentError(), d.parentDocId(), d.sourceUrl());
    }

    static DocumentItem withParse(DocumentItem doc, PipelineType type, String parser, String chunker, Integer pages) {
        return new DocumentItem(doc.id(), doc.name(), doc.ext(), doc.bytes(), doc.sha256(), doc.version(), doc.status(),
                type, parser, chunker, pages, doc.chunkCount(), doc.needsReviewCount(), doc.errorMsg(),
                doc.department(), doc.accessRoles(), doc.createdAt(), doc.updatedAt(),
                doc.reviewMode(), doc.qualityStatus(), doc.qualityIssueCount(), doc.approvalSource(),
                doc.approvedBy(), doc.approvedAt(), doc.layoutSnapshotKey(), doc.qualityReportKey(),
                doc.docSummary(), doc.docKeywords(), doc.enrichmentStatus(), doc.enrichmentError(), doc.parentDocId(), doc.sourceUrl());
    }

    static DocumentItem withCounts(DocumentItem doc, List<ChunkItem> chunks) {
        int reviewed = (int) chunks.stream().filter(ChunkItem::needsReview).count();
        return new DocumentItem(doc.id(), doc.name(), doc.ext(), doc.bytes(), doc.sha256(), doc.version(), doc.status(),
                doc.pipelineType(), doc.parser(), doc.chunker(), doc.pageCount(), chunks.size(), reviewed, doc.errorMsg(),
                doc.department(), doc.accessRoles(), doc.createdAt(), doc.updatedAt(),
                doc.reviewMode(), doc.qualityStatus(), doc.qualityIssueCount(), doc.approvalSource(),
                doc.approvedBy(), doc.approvedAt(), doc.layoutSnapshotKey(), doc.qualityReportKey(),
                doc.docSummary(), doc.docKeywords(), doc.enrichmentStatus(), doc.enrichmentError(), doc.parentDocId(), doc.sourceUrl());
    }

    static ChunkEdit edit(ObjectMapper json, String id, String field, Object before, Object after, String reason) {
        return new ChunkEdit(UUID.randomUUID().toString(), id, field, json.valueToTree(before), json.valueToTree(after),
                System.currentTimeMillis(), reason);
    }

    static List<Integer> pages(ChunkItem chunk, Map<String, List<Integer>> provenance) {
        var pages = new TreeSet<>(provenance.getOrDefault(chunk.id(), List.of()));
        chunk.positions().forEach(position -> pages.add(position.page()));
        return List.copyOf(pages);
    }

    static ChunkItem relocate(ChunkItem c, String id, int ordinal, String parent, boolean review, int version) {
        return new ChunkItem(id, c.docId(), c.docName(), ordinal, c.kind(), c.content(), c.contentForEmbed(),
                parent, c.positions(), c.headingPath(), c.imageUrl(), c.tokens(), version, review, c.meta());
    }

    static List<ChunkItem> refreshSearchability(List<ChunkItem> before, List<ChunkItem> after) {
        var oldParents = before.stream().map(ChunkItem::parentId).filter(Objects::nonNull).collect(Collectors.toSet());
        var newParents = after.stream().map(ChunkItem::parentId).filter(Objects::nonNull).collect(Collectors.toSet());
        var old = before.stream().collect(Collectors.toMap(ChunkItem::id, c -> c.version()));
        return after.stream().map(c -> Objects.equals(old.get(c.id()), c.version())
                        && oldParents.contains(c.id()) != newParents.contains(c.id())
                ? relocate(c, c.id(), c.ordinal(), c.parentId(), c.needsReview(), c.version() + 1) : c).toList();
    }
}
