package com.ragworkbench.storage.repo;

import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.GlossaryTerm;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface Repository {
    List<DocumentItem> documents();
    Optional<DocumentItem> document(String id);
    void insertDocument(DocumentItem doc);

    default void saveDocument(DocumentItem doc) {
        saveDocument(doc, null, null, null);
    }

    void saveDocument(DocumentItem doc, List<ChunkItem> chunks, List<ChunkEdit> edits, Map<String, List<Integer>> pages);
    void deleteDocument(String id);
    List<ChunkItem> chunks(String docId);
    Optional<ChunkItem> chunk(String id);
    Map<String, List<Integer>> chunkPages(String docId);
    List<GlossaryTerm> terms();
    void saveTerm(GlossaryTerm term);
    List<SessionRecord> sessions();
    Optional<SessionRecord> session(String id);
    void saveSession(SessionRecord record);
    void deleteSession(String id);
    List<EvalReportDetail> reports();
    Optional<EvalReportDetail> report(String id);
    void saveReport(EvalReportDetail report);
    boolean health();
}
