package com.ragworkbench.storage.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.GlossaryTerm;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public final class StorageMappers {
    private StorageMappers() {}

    private static final String HANDLER = ",typeHandler=com.ragworkbench.storage.repo.JacksonPayloadTypeHandler$";

    @Mapper
    public interface Documents extends BaseMapper<StorageRows.Document> {
        @Update("UPDATE documents SET payload=#{payload" + HANDLER + "Document} WHERE id=#{id}")
        void updatePayload(@Param("id") String id, @Param("payload") DocumentItem payload);
    }

    @Mapper
    public interface Chunks extends BaseMapper<StorageRows.Chunk> {}

    @Mapper
    public interface Edits extends BaseMapper<StorageRows.Edit> {}

    @Mapper
    public interface Terms extends BaseMapper<StorageRows.Term> {
        @Insert("INSERT INTO glossary (id,payload) VALUES (#{id},#{payload" + HANDLER + "Term}) AS incoming "
                + "ON DUPLICATE KEY UPDATE payload=incoming.payload")
        void upsert(@Param("id") String id, @Param("payload") GlossaryTerm payload);
    }

    @Mapper
    public interface Sessions extends BaseMapper<StorageRows.Session> {
        @Insert("INSERT INTO sessions (id,payload) VALUES (#{id},#{payload" + HANDLER + "Session}) AS incoming "
                + "ON DUPLICATE KEY UPDATE payload=incoming.payload")
        void upsert(@Param("id") String id, @Param("payload") SessionRecord payload);
    }

    @Mapper
    public interface Reports extends BaseMapper<StorageRows.Report> {
        @Insert("INSERT INTO eval_reports (id,payload) VALUES (#{id},#{payload" + HANDLER + "Report}) AS incoming "
                + "ON DUPLICATE KEY UPDATE payload=incoming.payload")
        void upsert(@Param("id") String id, @Param("payload") EvalReportDetail payload);
    }
}
