package com.ragworkbench.storage.repo;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalReportSummary;
import com.ragworkbench.contract.GlossaryTerm;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
public class MysqlRepository implements Repository {
    private final StorageMappers.Documents documents;
    private final StorageMappers.Chunks chunks;
    private final StorageMappers.Edits edits;
    private final StorageMappers.Terms terms;
    private final StorageMappers.Sessions sessions;
    private final StorageMappers.Reports reports;
    private final JdbcTemplate jdbc;

    public MysqlRepository(StorageMappers.Documents documents, StorageMappers.Chunks chunks, StorageMappers.Edits edits,
                           StorageMappers.Terms terms, StorageMappers.Sessions sessions, StorageMappers.Reports reports,
                           JdbcTemplate jdbc) {
        this.documents = documents;
        this.chunks = chunks;
        this.edits = edits;
        this.terms = terms;
        this.sessions = sessions;
        this.reports = reports;
        this.jdbc = jdbc;
    }

    @Override
    public List<DocumentItem> documents() {
        return documents.selectList(null).stream().map(row -> row.payload).toList();
    }

    @Override
    public Optional<DocumentItem> document(String id) {
        return Optional.ofNullable(documents.selectById(id)).map(row -> row.payload);
    }

    @Override
    public void insertDocument(DocumentItem doc) {
        var row = new StorageRows.Document();
        row.id = doc.id();
        row.name = doc.name();
        row.sha256 = doc.sha256();
        row.version = doc.version();
        row.payload = doc;
        documents.insert(row);
    }

    @Override
    @Transactional
    public void saveDocument(DocumentItem doc, List<ChunkItem> items, List<ChunkEdit> changes,
                             Map<String, List<Integer>> sourcePages) {
        documents.updatePayload(doc.id(), doc);
        if (items != null) {
            var prior = new LinkedHashMap<String, StorageRows.Chunk>();
            chunks.selectList(byDoc(doc.id()).last("FOR UPDATE")).forEach(row -> prior.put(row.id, row));
            for (var item : items) {
                var before = prior.remove(item.id());
                var pages = ChunkPages.resolve(item, sourcePages, before == null ? null : before.sourcePages);
                var row = new StorageRows.Chunk(item, doc.id(), pages);
                if (before == null) {
                    chunks.insert(row);
                } else if (!item.equals(before.payload) || !pages.equals(before.sourcePages)) {
                    chunks.updateById(row);
                }
            }
            prior.keySet().forEach(chunks::deleteById);
        }
        if (changes != null) {
            for (var change : changes) {
                var row = new StorageRows.Edit();
                row.id = change.id();
                row.docId = doc.id();
                row.payload = change;
                edits.insert(row);
            }
        }
    }

    @Override
    public void deleteDocument(String id) {
        documents.deleteById(id);
    }

    @Override
    public List<ChunkItem> chunks(String docId) {
        return chunks.selectList(byDoc(docId)).stream().map(row -> row.payload)
                .sorted(Comparator.comparingInt(ChunkItem::ordinal)).toList();
    }

    @Override
    public Optional<ChunkItem> chunk(String id) {
        return Optional.ofNullable(chunks.selectById(id)).map(row -> row.payload);
    }

    @Override
    public Map<String, List<Integer>> chunkPages(String docId) {
        var pages = new LinkedHashMap<String, List<Integer>>();
        chunks.selectList(byDoc(docId)).forEach(row -> pages.put(row.id,
                row.sourcePages == null ? List.of() : List.copyOf(row.sourcePages)));
        return pages;
    }

    private static QueryWrapper<StorageRows.Chunk> byDoc(String id) {
        return new QueryWrapper<StorageRows.Chunk>().eq("doc_id", id);
    }

    @Override
    public List<GlossaryTerm> terms() {
        return terms.selectList(null).stream().map(row -> row.payload).toList();
    }

    @Override
    public void saveTerm(GlossaryTerm term) {
        terms.upsert(Objects.requireNonNull(term.id()), term);
    }

    @Override
    public List<SessionRecord> sessions() {
        return sessions.selectList(null).stream().map(row -> row.payload).toList();
    }

    @Override
    public Optional<SessionRecord> session(String id) {
        return Optional.ofNullable(sessions.selectById(id)).map(row -> row.payload);
    }

    @Override
    public void saveSession(SessionRecord record) {
        sessions.upsert(record.state().sessionId(), record);
    }

    @Override
    public void deleteSession(String id) {
        sessions.deleteById(id);
    }

    @Override
    public List<EvalReportDetail> reports() {
        return reports.selectList(null).stream().map(row -> row.payload).toList();
    }

    @Override
    public List<EvalReportSummary> reportSummaries() {
        var summary = new JacksonPayloadTypeHandler.ReportSummary();
        return jdbc.query("""
                SELECT JSON_OBJECT(
                    'id', id,
                    'datasetId', JSON_EXTRACT(payload, '$.datasetId'),
                    'createdAt', CAST(JSON_EXTRACT(payload, '$.createdAt') AS UNSIGNED),
                    'corpusVersion', JSON_EXTRACT(payload, '$.corpusVersion'),
                    'gitSha', JSON_EXTRACT(payload, '$.gitSha'),
                    'groups', JSON_EXTRACT(payload, '$.groups'))
                FROM eval_reports
                ORDER BY CAST(JSON_EXTRACT(payload, '$.createdAt') AS UNSIGNED) DESC
                """, (row, index) -> summary.getNullableResult(row, 1));
    }

    @Override
    public Optional<EvalReportDetail> report(String id) {
        return Optional.ofNullable(reports.selectById(id)).map(row -> row.payload);
    }

    @Override
    public void saveReport(EvalReportDetail report) {
        reports.upsert(report.id(), report);
    }

    @Override
    public boolean health() {
        try {
            return Integer.valueOf(1).equals(jdbc.queryForObject("SELECT 1", Integer.class));
        } catch (org.springframework.dao.DataAccessException e) {
            return false;
        }
    }
}
