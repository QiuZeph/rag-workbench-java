package com.ragworkbench.storage.repo;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.EvalGroup;
import com.ragworkbench.contract.EvalReportSummary;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static com.ragworkbench.Phase1Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MysqlRepositoryTest {
    private final StorageMappers.Documents documents = mock(StorageMappers.Documents.class);
    private final StorageMappers.Chunks chunks = mock(StorageMappers.Chunks.class);
    private final StorageMappers.Edits edits = mock(StorageMappers.Edits.class);
    private final StorageMappers.Reports reports = mock(StorageMappers.Reports.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MysqlRepository repo = new MysqlRepository(documents, chunks, edits, mock(StorageMappers.Terms.class),
            mock(StorageMappers.Sessions.class), reports, jdbc);

    @Test
    void reportSummariesSelectAndDeserializeOnlyProjectedFields() throws Exception {
        var rows = mock(ResultSet.class);
        when(rows.getString(1)).thenReturn("""
                {"id":"r1","datasetId":"d1","createdAt":1234567890123,"corpusVersion":"v1",
                 "gitSha":"abc123","groups":["B0","B3"]}
                """);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<EvalReportSummary>>any()))
                .thenAnswer(call -> {
                    String sql = call.getArgument(0);
                    assertThat(sql).contains("JSON_OBJECT(", "$.datasetId", "$.createdAt", "$.corpusVersion",
                            "$.gitSha", "$.groups", "FROM eval_reports",
                            "ORDER BY CAST(JSON_EXTRACT(payload, '$.createdAt') AS UNSIGNED) DESC")
                            .doesNotContain("$.questions", "$.metrics", "SELECT payload");
                    RowMapper<EvalReportSummary> mapper = call.getArgument(1);
                    return List.of(mapper.mapRow(rows, 0));
                });
        assertThat(repo.reportSummaries())
                .containsExactly(new EvalReportSummary("r1", "d1", 1234567890123L, "v1", "abc123",
                        List.of(EvalGroup.B0, EvalGroup.B3)));
        verifyNoInteractions(reports);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void locksRowsAndWritesOnlyChangedOrInsertedChunksAndDeletesRemovedRows() throws Exception {
        var doc = document(DocumentStatus.REVIEWING);
        var unchanged = chunk("keep", 1, null, "same");
        var changed = chunk("changed", 2, null, "new");
        var added = chunk("new", 3, null, "new");
        var edit = new ChunkEdit("edit", changed.id(), "content", null, null, 10, null);
        when(chunks.selectList(any())).thenReturn(List.of(
                new StorageRows.Chunk(unchanged, doc.id(), List.of(2)),
                new StorageRows.Chunk(chunk("changed", 2, null, "old"), doc.id(), List.of(3)),
                new StorageRows.Chunk(chunk("removed", 4, null, "removed"), doc.id(), null)));
        repo.saveDocument(doc, List.of(unchanged, changed, added), List.of(edit), Map.of(added.id(), List.of(7)));

        var read = ArgumentCaptor.forClass(Wrapper.class);
        var update = ArgumentCaptor.forClass(StorageRows.Chunk.class);
        var insert = ArgumentCaptor.forClass(StorageRows.Chunk.class);
        var editRow = ArgumentCaptor.forClass(StorageRows.Edit.class);
        var calls = inOrder(documents, chunks, edits);
        calls.verify(documents).updatePayload(doc.id(), doc);
        calls.verify(chunks).selectList(read.capture());
        calls.verify(chunks).updateById(update.capture());
        calls.verify(chunks).insert(insert.capture());
        calls.verify(chunks).deleteById("removed");
        calls.verify(edits).insert(editRow.capture());
        calls.verifyNoMoreInteractions();
        assertThat(read.getValue().getCustomSqlSegment()).contains("doc_id").endsWith("FOR UPDATE");
        assertThat(update.getValue().payload).isEqualTo(changed);
        assertThat(update.getValue().sourcePages).containsExactly(3);
        assertThat(insert.getValue().sourcePages).containsExactly(7);
        assertThat(editRow.getValue().docId).isEqualTo(doc.id());
        assertThat(editRow.getValue().payload).isEqualTo(edit);
        var save = MysqlRepository.class.getMethod("saveDocument", doc.getClass(), List.class, List.class, Map.class);
        assertThat(new AnnotationTransactionAttributeSource().getTransactionAttribute(save, MysqlRepository.class)).isNotNull();
    }

    @Test
    void payloadOnlySaveAndDeleteLeaveChildRowsToExistingForeignKeys() {
        var doc = document(DocumentStatus.ARCHIVED);
        repo.saveDocument(doc);
        repo.deleteDocument(doc.id());
        verify(documents).updatePayload(doc.id(), doc);
        verify(documents).deleteById(doc.id());
        verifyNoInteractions(chunks, edits);
    }

    @Test
    void liveMapperScannerRegistersSixExactTablesWithoutOpeningAConnection() {
        var dataSource = mock(javax.sql.DataSource.class);
        new ApplicationContextRunner().withPropertyValues("rag.mode=live")
                .withUserConfiguration(MysqlMapperConfiguration.class)
                .withBean(org.apache.ibatis.session.SqlSessionFactory.class, () -> {
                    var configuration = new MybatisConfiguration();
                    configuration.setEnvironment(new org.apache.ibatis.mapping.Environment("offline-test",
                            new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), dataSource));
                    return new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(configuration);
                })
                .run(context -> {
                    assertThat(context).hasNotFailed()
                            .hasSingleBean(StorageMappers.Documents.class).hasSingleBean(StorageMappers.Chunks.class)
                            .hasSingleBean(StorageMappers.Edits.class).hasSingleBean(StorageMappers.Terms.class)
                            .hasSingleBean(StorageMappers.Sessions.class).hasSingleBean(StorageMappers.Reports.class);
                    var configuration = context.getBean(org.apache.ibatis.session.SqlSessionFactory.class).getConfiguration();
                    assertSelect(configuration, StorageMappers.Documents.class, "documents");
                    assertSelect(configuration, StorageMappers.Chunks.class, "chunks");
                    assertSelect(configuration, StorageMappers.Edits.class, "chunk_edits");
                    assertSelect(configuration, StorageMappers.Terms.class, "glossary");
                    assertSelect(configuration, StorageMappers.Sessions.class, "sessions");
                    assertSelect(configuration, StorageMappers.Reports.class, "eval_reports");
                });
        verifyNoInteractions(dataSource);
    }

    private static void assertSelect(org.apache.ibatis.session.Configuration configuration, Class<?> mapper, String table) {
        var statement = configuration.getMappedStatement(mapper.getName() + ".selectById");
        assertThat(statement.getBoundSql("id").getSql()).contains("FROM " + table + " ");
        var payload = statement.getResultMaps().getFirst().getResultMappings().stream()
                .filter(mapping -> mapping.getProperty().equals("payload")).findFirst().orElseThrow();
        assertThat(payload.getTypeHandler()).isInstanceOf(JacksonPayloadTypeHandler.class);
    }
}
