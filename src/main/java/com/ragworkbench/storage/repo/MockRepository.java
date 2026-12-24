package com.ragworkbench.storage.repo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalReportSummary;
import com.ragworkbench.contract.GlossaryTerm;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "mock", matchIfMissing = true)
public class MockRepository implements Repository {
    static final int MAX_SESSIONS = 200;
    private final ObjectMapper json;
    private final Map<String, DocumentItem> docs = new LinkedHashMap<>();
    private final Map<String, List<ChunkItem>> chunks = new LinkedHashMap<>();
    private final Map<String, Map<String, List<Integer>>> pages = new LinkedHashMap<>();
    private final Map<String, List<ChunkEdit>> edits = new LinkedHashMap<>();
    private final Map<String, GlossaryTerm> terms = new LinkedHashMap<>();
    private final Map<String, SessionRecord> sessions = new LinkedHashMap<>();
    private final Map<String, EvalReportDetail> reports = new LinkedHashMap<>();

    public MockRepository(ObjectMapper json) {
        this.json = json;
    }

    private <T> T copy(T value, Class<T> type) {
        return json.convertValue(value, type);
    }

    private <T> List<T> values(Map<String, T> map, Class<T> type) {
        return map.values().stream().map(value -> copy(value, type)).toList();
    }

    private <T> Optional<T> find(Map<String, T> map, String id, Class<T> type) {
        return Optional.ofNullable(map.get(id)).map(value -> copy(value, type));
    }

    @Override
    public synchronized List<DocumentItem> documents() {
        return values(docs, DocumentItem.class);
    }

    @Override
    public synchronized Optional<DocumentItem> document(String id) {
        return find(docs, id, DocumentItem.class);
    }

    @Override
    public synchronized void insertDocument(DocumentItem doc) {
        docs.put(doc.id(), copy(doc, DocumentItem.class));
    }

    @Override
    public synchronized void saveDocument(DocumentItem doc, List<ChunkItem> items, List<ChunkEdit> changes,
                                          Map<String, List<Integer>> sourcePages) {
        var document = copy(doc, DocumentItem.class);
        var newEdits = changes == null ? List.<ChunkEdit>of() : changes.stream().map(e -> copy(e, ChunkEdit.class)).toList();
        if (items != null) {
            var copied = items.stream().map(c -> copy(c, ChunkItem.class)).sorted(Comparator.comparingInt(ChunkItem::ordinal)).toList();
            var old = pages.getOrDefault(doc.id(), Map.of());
            var next = new LinkedHashMap<String, List<Integer>>();
            copied.forEach(c -> next.put(c.id(), ChunkPages.resolve(c, sourcePages, old.get(c.id()))));
            chunks.put(doc.id(), copied);
            pages.put(doc.id(), next);
        }
        docs.put(doc.id(), document);
        if (!newEdits.isEmpty()) edits.computeIfAbsent(doc.id(), id -> new ArrayList<>()).addAll(newEdits);
    }

    @Override
    public synchronized void deleteDocument(String id) {
        docs.remove(id);
        chunks.remove(id);
        pages.remove(id);
        edits.remove(id);
    }

    @Override
    public synchronized List<ChunkItem> chunks(String docId) {
        return chunks.getOrDefault(docId, List.of()).stream().map(c -> copy(c, ChunkItem.class)).toList();
    }

    @Override
    public synchronized Optional<ChunkItem> chunk(String id) {
        return chunks.values().stream().flatMap(List::stream).filter(c -> c.id().equals(id)).findFirst()
                .map(c -> copy(c, ChunkItem.class));
    }

    @Override
    public synchronized Map<String, List<Integer>> chunkPages(String docId) {
        return Map.copyOf(pages.getOrDefault(docId, Map.of()));
    }

    public synchronized List<ChunkEdit> chunkEdits(String docId) {
        return edits.getOrDefault(docId, List.of()).stream().map(edit -> copy(edit, ChunkEdit.class)).toList();
    }

    @Override
    public synchronized List<GlossaryTerm> terms() {
        return values(terms, GlossaryTerm.class);
    }

    @Override
    public synchronized void saveTerm(GlossaryTerm term) {
        terms.put(Objects.requireNonNull(term.id()), copy(term, GlossaryTerm.class));
    }

    @Override
    public synchronized List<SessionRecord> sessions() {
        return values(sessions, SessionRecord.class);
    }

    @Override
    public synchronized Optional<SessionRecord> session(String id) {
        return find(sessions, id, SessionRecord.class);
    }

    @Override
    public synchronized void saveSession(SessionRecord record) {
        String id = record.state().sessionId();
        sessions.remove(id);
        sessions.put(id, copy(record, SessionRecord.class));
        while (sessions.size() > MAX_SESSIONS) {
            sessions.remove(sessions.keySet().iterator().next());
        }
    }

    @Override
    public synchronized void deleteSession(String id) {
        sessions.remove(id);
    }

    @Override
    public synchronized List<EvalReportDetail> reports() {
        return values(reports, EvalReportDetail.class);
    }

    @Override
    public synchronized List<EvalReportSummary> reportSummaries() {
        return reports.values().stream().sorted(Comparator.comparingLong(EvalReportDetail::createdAt).reversed())
                .map(EvalReportSummary::from).toList();
    }

    @Override
    public synchronized Optional<EvalReportDetail> report(String id) {
        return find(reports, id, EvalReportDetail.class);
    }

    @Override
    public synchronized void saveReport(EvalReportDetail report) {
        reports.put(report.id(), copy(report, EvalReportDetail.class));
    }

    @Override
    public boolean health() {
        return true;
    }
}
