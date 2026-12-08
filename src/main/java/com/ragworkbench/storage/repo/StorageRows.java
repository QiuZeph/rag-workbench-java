package com.ragworkbench.storage.repo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.EvalReportDetail;
import com.ragworkbench.contract.GlossaryTerm;

import java.util.List;

public final class StorageRows {
    private StorageRows() {}

    @TableName(value = "documents", autoResultMap = true)
    public static class Document {
        @TableId(type = IdType.INPUT)
        public String id;
        public String sha256;
        public String name;
        public Integer version;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Document.class)
        public DocumentItem payload;
    }

    @TableName(value = "chunks", autoResultMap = true)
    public static class Chunk {
        @TableId(type = IdType.INPUT)
        public String id;
        @TableField("doc_id")
        public String docId;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Chunk.class)
        public ChunkItem payload;
        @TableField(value = "source_pages", typeHandler = JacksonPayloadTypeHandler.Pages.class)
        public List<Integer> sourcePages;

        public Chunk() {}

        Chunk(ChunkItem item, String docId, List<Integer> sourcePages) {
            this.id = item.id();
            this.docId = docId;
            this.payload = item;
            this.sourcePages = sourcePages;
        }
    }

    @TableName(value = "chunk_edits", autoResultMap = true)
    public static class Edit {
        @TableId(type = IdType.INPUT)
        public String id;
        @TableField("doc_id")
        public String docId;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Edit.class)
        public ChunkEdit payload;
    }

    @TableName(value = "glossary", autoResultMap = true)
    public static class Term {
        @TableId(type = IdType.INPUT)
        public String id;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Term.class)
        public GlossaryTerm payload;
    }

    @TableName(value = "sessions", autoResultMap = true)
    public static class Session {
        @TableId(type = IdType.INPUT)
        public String id;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Session.class)
        public SessionRecord payload;
    }

    @TableName(value = "eval_reports", autoResultMap = true)
    public static class Report {
        @TableId(type = IdType.INPUT)
        public String id;
        @TableField(typeHandler = JacksonPayloadTypeHandler.Report.class)
        public EvalReportDetail payload;
    }
}
