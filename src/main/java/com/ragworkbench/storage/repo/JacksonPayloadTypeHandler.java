package com.ragworkbench.storage.repo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.EvalReportSummary;
import com.ragworkbench.contract.GlossaryTerm;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.openapitools.jackson.nullable.JsonNullableModule;

import java.lang.reflect.Type;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

public abstract class JacksonPayloadTypeHandler<T> extends BaseTypeHandler<T> {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JsonNullableModule());
    private final JavaType type;

    protected JacksonPayloadTypeHandler(Type type) {
        this.type = JSON.constructType(type);
    }

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, T value, JdbcType jdbcType)
            throws SQLException {
        try {
            statement.setString(index, JSON.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            throw new SQLException("Could not serialize " + type.toCanonical());
        }
    }

    @Override
    public T getNullableResult(ResultSet result, String column) throws SQLException {
        return read(result.getString(column));
    }

    @Override
    public T getNullableResult(ResultSet result, int column) throws SQLException {
        return read(result.getString(column));
    }

    @Override
    public T getNullableResult(CallableStatement result, int column) throws SQLException {
        return read(result.getString(column));
    }

    private T read(String value) throws SQLException {
        if (value == null) return null;
        try {
            return JSON.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new SQLException("Could not deserialize " + type.toCanonical());
        }
    }

    public static final class Document extends JacksonPayloadTypeHandler<DocumentItem> {
        public Document() { super(DocumentItem.class); }
    }

    public static final class Chunk extends JacksonPayloadTypeHandler<ChunkItem> {
        public Chunk() { super(ChunkItem.class); }
    }

    public static final class Edit extends JacksonPayloadTypeHandler<ChunkEdit> {
        public Edit() { super(ChunkEdit.class); }
    }

    public static final class Term extends JacksonPayloadTypeHandler<GlossaryTerm> {
        public Term() { super(GlossaryTerm.class); }
    }

    public static final class Session extends JacksonPayloadTypeHandler<SessionRecord> {
        public Session() { super(SessionRecord.class); }
    }

    public static final class Report extends JacksonPayloadTypeHandler<EvalReportDetail> {
        public Report() { super(EvalReportDetail.class); }
    }

    static final class ReportSummary extends JacksonPayloadTypeHandler<EvalReportSummary> {
        ReportSummary() { super(EvalReportSummary.class); }
    }

    public static final class Pages extends JacksonPayloadTypeHandler<List<Integer>> {
        public Pages() { super(new TypeReference<List<Integer>>() {}.getType()); }
    }
}
