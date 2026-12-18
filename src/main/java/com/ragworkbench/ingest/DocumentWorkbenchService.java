package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.config.PreprocessReviewProperties;
import com.ragworkbench.contract.ChunkItem;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.contract.DocumentItem;
import com.ragworkbench.contract.DocumentStatus;
import com.ragworkbench.contract.JobState;
import com.ragworkbench.contract.PipelineType;
import com.ragworkbench.contract.ReviewMode;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.shared.TextUtils;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.object.StoredObjectMeta;
import com.ragworkbench.storage.object.StoredObjectStream;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.repo.ChunkEdit;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.ragworkbench.contract.DocumentStatus.*;

@Service
public class DocumentWorkbenchService {
    private static final long MAX_UPLOAD = 50L * 1024 * 1024;
    private static final Pattern IMAGE = Pattern.compile("(?i)[a-z0-9_-][a-z0-9_.-]*\\.(png|gif|jpe?g|webp)");

    public record UploadResult(DocumentItem document, boolean deduplicated) {}
    public record ChunkPatch(String content, List<String> headingPath, Boolean needsReview, String reason) {}
    public record PatchResult(ChunkItem chunk, boolean requiresReindex) {}
    public record MergeResult(ChunkItem mergedChunk, List<String> deletedIds) {}
    public record SplitResult(List<ChunkItem> chunks) {}
    public record AccessResult(DocumentItem document, long syncedChunks) {}

    private final Repository repo;
    private final ObjectStore objects;
    private final DocStoreConnection store;
    private final DistributedLock lock;
    private final UploadMimeValidator validator;
    private final ObjectMapper json;
    private final IngestQueue queue;
    private final PreprocessReviewProperties reviewProperties;

    public DocumentWorkbenchService(Repository repo, ObjectStore objects, DocStoreConnection store,
                                    DistributedLock lock, UploadMimeValidator validator, ObjectMapper json, IngestQueue queue) {
        this(repo, objects, store, lock, validator, json, queue, PreprocessReviewProperties.defaults());
    }

    @Autowired
    public DocumentWorkbenchService(Repository repo, ObjectStore objects, DocStoreConnection store,
                                    DistributedLock lock, UploadMimeValidator validator, ObjectMapper json,
                                    IngestQueue queue, PreprocessReviewProperties reviewProperties) {
        this.repo = repo;
        this.objects = objects;
        this.store = store;
        this.lock = lock;
        this.validator = validator;
        this.json = json;
        this.queue = queue;
        this.reviewProperties = reviewProperties;
    }

    public UploadResult upload(String filename, InputStream input, long contentLength,
                               PipelineType pipelineType, DocumentAccess access) throws IOException {
        return upload(filename, input, contentLength, pipelineType, access, null);
    }

    public UploadResult upload(String filename, InputStream input, long contentLength,
                               PipelineType pipelineType, DocumentAccess access, ReviewMode requestedReviewMode) throws IOException {
        String normalized = Normalizer.normalize(Objects.requireNonNull(filename), Normalizer.Form.NFC).replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!UploadMimeValidator.EXTENSIONS.contains(ext)) {
            throw error("INVALID_FILE_TYPE", "仅支持 pdf / docx / md / txt / xlsx / csv / ppt / pptx 文件。", HttpStatus.UNSUPPORTED_MEDIA_TYPE, false);
        }
        if (name.length() > 255 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new RagException("INVALID_FILE_NAME", "文件名无效或长度超过 255 个字符。");
        }
        if (contentLength == 0) throw new RagException("EMPTY_FILE", "上传文件为空。");
        if (contentLength < -1) throw new RagException("INVALID_FILE_SIZE", "上传文件大小无效。");
        if (contentLength > MAX_UPLOAD) throw tooLarge();
        var limited = new LimitedUpload(input);
        var buffered = new BufferedInputStream(limited);
        validator.validate(ext, buffered);
        String id = UUID.randomUUID().toString();
        StoredObjectMeta metadata;
        try {
            // ObjectStore computes the digest while it consumes the stream.
            metadata = objects.putStream(source(id), buffered, contentLength, ObjectStore.mimeFor(name));
        } catch (IOException | RuntimeException e) {
            if (limited.overflow) {
                var failure = tooLarge();
                cleanupUpload(id, failure);
                throw failure;
            }
            cleanupUpload(id, e);
            throw e;
        }

        final UploadResult result;
        try {
            result = lock.runWithLock("upload", () -> registerUpload(id, name, ext, metadata, pipelineType, access, requestedReviewMode));
        } catch (RuntimeException e) {
            cleanupUpload(id, e);
            throw e;
        }
        if (result.deduplicated()) objects.deleteDocument(id);
        return result;
    }

    private UploadResult registerUpload(String id, String name, String ext, StoredObjectMeta metadata,
                                        PipelineType pipeline, DocumentAccess access, ReviewMode requestedReviewMode) {
        var docs = repo.documents();
        var same = docs.stream().filter(d -> d.sha256().equals(metadata.sha256())).findFirst();
        if (same.isPresent()) return new UploadResult(same.get(), true);

        int version = docs.stream().filter(d -> d.name().equals(name)).mapToInt(DocumentItem::version).max().orElse(0) + 1;
        long now = System.currentTimeMillis();
        String dept = access == null ? null : access.department();
        ReviewMode effectiveMode = reviewProperties.effectiveMode(requestedReviewMode, name, dept);
        var doc = new DocumentItem(id, name, ext, metadata.contentLength(), metadata.sha256(), version, UPLOADED,
                pipeline == null ? ParserRouter.defaultPipeline(ext) : pipeline, null, null, null, 0, 0, null,
                dept, access == null ? null : access.accessRoles(), now, now)
                .withReviewAndArtifacts(effectiveMode, null, null, null, null, null, null, null);
        try {
            repo.insertDocument(doc);
        } catch (RuntimeException e) {
            var winner = repo.documents().stream().filter(d -> d.sha256().equals(metadata.sha256())).findFirst();
            if (winner.isPresent()) return new UploadResult(winner.get(), !winner.get().id().equals(id));
            throw e;
        }
        return new UploadResult(doc, false);
    }

    private void cleanupUpload(String id, Exception cause) {
        try {
            objects.deleteDocument(id);
        } catch (IOException | RuntimeException cleanup) {
            cause.addSuppressed(cleanup);
        }
    }

    public StoredObjectStream documentFile(String id) throws IOException {
        requireDocument(id);
        return objects.openStream(source(id));
    }

    public StoredObjectMeta documentFileMeta(String id) throws IOException {
        requireDocument(id);
        return objects.stat(source(id));
    }

    public StoredObjectStream asset(String id, String filename) throws IOException {
        return objects.openStream(assetKey(id, filename));
    }

    public StoredObjectMeta assetMeta(String id, String filename) throws IOException {
        return objects.stat(assetKey(id, filename));
    }

    private String assetKey(String id, String filename) {
        requireDocument(id);
        if (filename == null || !IMAGE.matcher(filename).matches()) throw RagException.notFound("图片");
        return id + "/assets/" + filename;
    }

    public Integer resolveDocVersion(String docId) {
        return repo.document(docId).map(DocumentItem::version).orElse(null);
    }

    public Map<String, Integer> docVersionsByIds(Collection<String> docIds) {
        var versions = new LinkedHashMap<String, Integer>();
        for (String id : new LinkedHashSet<>(docIds)) {
            Integer version = resolveDocVersion(id);
            if (version != null) versions.put(id, version);
        }
        return Map.copyOf(versions);
    }

    public PatchResult patch(String chunkId, ChunkPatch patch) {
        return lock.runWithLock(requireChunk(chunkId).docId(), () -> {
            var chunk = requireChunk(chunkId);
            var doc = requireDocument(chunk.docId());
            requireIdle(doc);
            var path = patch.headingPath() == null ? chunk.headingPath() : List.copyOf(patch.headingPath());
            var content = patch.content() == null ? chunk.content() : patch.content();
            var edits = new ArrayList<ChunkEdit>();
            addEdit(edits, chunkId, "content", chunk.content(), content, patch.reason());
            addEdit(edits, chunkId, "headingPath", chunk.headingPath(), path, patch.reason());
            boolean reindex = !edits.isEmpty();
            boolean needsReview = patch.needsReview() == null ? chunk.needsReview() : patch.needsReview();
            addEdit(edits, chunkId, "needsReview", chunk.needsReview(), needsReview, patch.reason());
            if (edits.isEmpty()) return new PatchResult(chunk, false);
            var changed = reindex ? withContent(chunk, chunk.id(), chunk.ordinal(), content, path, chunk.positions(), needsReview)
                    : IngestRecords.relocate(chunk, chunk.id(), chunk.ordinal(), chunk.parentId(), needsReview, chunk.version());
            var chunks = repo.chunks(doc.id()).stream().map(c -> c.id().equals(chunkId) ? changed : c).toList();
            saveReview(doc, doc.status() == INDEXED && !reindex ? INDEXED : REVIEWING, chunks, edits, null);
            return new PatchResult(changed, reindex);
        });
    }

    public MergeResult merge(String docId, List<String> chunkIds, String reason) {
        return lock.runWithLock(docId, () -> {
            var doc = requireDocument(docId);
            requireIdle(doc);
            var chunks = repo.chunks(docId);
            var wanted = new HashSet<>(chunkIds);
            var selected = chunks.stream().filter(c -> wanted.contains(c.id())).toList();
            if (selected.size() < 2 || selected.size() != chunkIds.size()) throw invalidMerge();
            var first = selected.getFirst();
            if (selected.stream().anyMatch(c -> c.kind() != first.kind() || !Objects.equals(c.parentId(), first.parentId()))) {
                throw invalidMerge();
            }
            var siblings = chunks.stream().filter(c -> Objects.equals(c.parentId(), first.parentId())).toList();
            int start = siblings.indexOf(first);
            if (!siblings.subList(start, start + selected.size()).equals(selected)) throw invalidMerge();
            String content = String.join("\n\n", selected.stream().map(ChunkItem::content).toList());
            var positions = PositionUtils.mergePositions(selected.stream().flatMap(c -> c.positions().stream()).toList());
            String id = freeId(docId, first.ordinal(), content, chunks, wanted);
            var merged = withContent(first, id, first.ordinal(), content, first.headingPath(), positions,
                    selected.stream().anyMatch(ChunkItem::needsReview));
            var result = new ArrayList<ChunkItem>();
            for (var chunk : chunks) {
                if (wanted.contains(chunk.id())) continue;
                result.add(wanted.contains(chunk.parentId()) ? IngestRecords.relocate(chunk, chunk.id(), chunk.ordinal(),
                        id, chunk.needsReview(), chunk.version() + 1) : chunk);
            }
            result.add(merged);
            result.sort(Comparator.comparingInt(ChunkItem::ordinal));
            var priorPages = repo.chunkPages(docId);
            var pages = new HashMap<>(priorPages);
            var mergedPages = new TreeSet<Integer>();
            selected.forEach(c -> mergedPages.addAll(IngestRecords.pages(c, priorPages)));
            pages.put(id, List.copyOf(mergedPages));
            saveReview(doc, REVIEWING, IngestRecords.refreshSearchability(chunks, result),
                    List.of(IngestRecords.edit(json, id, "merge", selected, merged, reason)), pages);
            return new MergeResult(merged, selected.stream().map(ChunkItem::id).toList());
        });
    }

    public SplitResult split(String chunkId, int offset, String reason) {
        return lock.runWithLock(requireChunk(chunkId).docId(), () -> {
            var item = requireChunk(chunkId);
            var doc = requireDocument(item.docId());
            requireIdle(doc);
            String content = item.content();
            if (offset <= 0 || offset >= content.length()
                    || Character.isSurrogatePair(content.charAt(offset - 1), content.charAt(offset))) {
                throw new RagException("INVALID_SPLIT_OFFSET", "拆分位置必须位于分块正文内部的字符边界。");
            }
            var chunks = repo.chunks(doc.id());
            String left = content.substring(0, offset), right = content.substring(offset);
            var ignored = Set.of(chunkId);
            var first = withContent(item, freeId(doc.id(), item.ordinal(), left, chunks, ignored), item.ordinal(),
                    left, item.headingPath(), item.positions(), item.needsReview());
            var second = withContent(item, freeId(doc.id(), item.ordinal() + 1, right, chunks, ignored), item.ordinal() + 1,
                    right, item.headingPath(), item.positions(), item.needsReview());
            var parts = List.of(first, second);
            var result = new ArrayList<ChunkItem>();
            int ordinal = 0;
            for (var chunk : chunks) {
                if (chunk.id().equals(chunkId)) {
                    result.addAll(parts);
                    ordinal = second.ordinal();
                    continue;
                }
                String parent = chunk.parentId();
                if (chunkId.equals(parent)) {
                    parent = right.contains(chunk.content()) && !left.contains(chunk.content()) ? second.id() : first.id();
                }
                ordinal = Math.max(ordinal + 1, chunk.ordinal());
                if (ordinal == chunk.ordinal() && Objects.equals(parent, chunk.parentId())) result.add(chunk);
                else result.add(IngestRecords.relocate(chunk, chunk.id(), ordinal, parent, chunk.needsReview(), chunk.version() + 1));
            }
            var pages = new HashMap<>(repo.chunkPages(doc.id()));
            var sourcePages = IngestRecords.pages(item, pages);
            for (var part : parts) pages.put(part.id(), sourcePages);
            saveReview(doc, REVIEWING, IngestRecords.refreshSearchability(chunks, result),
                    List.of(IngestRecords.edit(json, chunkId, "split", item, parts, reason)), pages);
            return new SplitResult(parts);
        });
    }

    public AccessResult patchDocAccess(String id, DocumentAccess changes) {
        return patchDocMetadata(id, changes, null);
    }

    public AccessResult patchDocMetadata(String id, DocumentAccess changes, ReviewMode requestedReviewMode) {
        return lock.runWithLock("ingest-archive:" + requireDocument(id).name(), () -> lock.runWithLock(id, () -> {
            var doc = requireDocument(id);
            requireIdle(doc);
            var updated = new DocumentAccess(changes.department() == null ? doc.department() : changes.department(),
                    changes.accessRoles() == null ? doc.accessRoles() : changes.accessRoles());
            ReviewMode targetMode = requestedReviewMode != null
                    ? reviewProperties.effectiveMode(requestedReviewMode, doc.name(), updated.department())
                    : reviewProperties.effectiveMode(doc.reviewMode(), doc.name(), updated.department());
            if (requestedReviewMode != null && requestedReviewMode != ReviewMode.MANUAL
                    && reviewProperties.requiresForcedManual(doc.name(), updated.department())) {
                throw error("FORCED_MANUAL_POLICY",
                        "高风险文档或部门策略要求强制人工审核（MANUAL），不允许普通请求降级审核模式。",
                        HttpStatus.FORBIDDEN, false);
            }
            boolean accessUnchanged = Objects.equals(updated.department(), doc.department())
                    && Objects.equals(updated.accessRoles(), doc.accessRoles());
            boolean modeUnchanged = Objects.equals(targetMode, doc.reviewMode());
            if (accessUnchanged && modeUnchanged) {
                return new AccessResult(doc, 0);
            }
            long now = IngestRecords.after(doc);
            var document = IngestRecords.withAccess(doc, doc.status(), updated, now, doc.errorMsg())
                    .withReviewAndArtifacts(targetMode, doc.qualityStatus(), doc.qualityIssueCount(),
                            doc.approvalSource(), doc.approvedBy(), doc.approvedAt(),
                            doc.layoutSnapshotKey(), doc.qualityReportKey());
            if (accessUnchanged || (doc.status() != INDEXED && doc.status() != ARCHIVED)) {
                repo.saveDocument(document);
                return new AccessResult(document, 0);
            }
            var ids = repo.chunks(id).stream().map(ChunkItem::id).toList();
            repo.saveDocument(IngestRecords.withAccess(doc, INDEXING, updated, now, null)
                    .withReviewAndArtifacts(targetMode, doc.qualityStatus(), doc.qualityIssueCount(),
                            doc.approvalSource(), doc.approvedBy(), doc.approvedAt(),
                            doc.layoutSnapshotKey(), doc.qualityReportKey()));
            try {
                long synced = store.updateAccess(id, updated, ids);
                if (synced != ids.size()) {
                    throw error("ACL_INDEX_INCOMPLETE", "索引分块不完整，请重新入库。", HttpStatus.CONFLICT, true);
                }
                repo.saveDocument(document);
                return new AccessResult(document, synced);
            } catch (RuntimeException e) {
                try {
                    repo.saveDocument(IngestRecords.withAccess(doc, INDEX_FAILED, updated, now, "权限同步失败，请重新入库。")
                            .withReviewAndArtifacts(targetMode, doc.qualityStatus(), doc.qualityIssueCount(),
                                    doc.approvalSource(), doc.approvedBy(), doc.approvedAt(),
                                    doc.layoutSnapshotKey(), doc.qualityReportKey()));
                } catch (RuntimeException persistenceFailure) {
                    e.addSuppressed(persistenceFailure);
                }
                throw e;
            }
        }));
    }

    public void deleteDoc(String id) throws IOException {
        try {
            lock.runWithLock(id, () -> {
                var doc = requireDocument(id);
                requireIdle(doc);
                if (doc.status() != UPLOADED) store.deleteByDoc(id);
                try {
                    objects.deleteDocument(id);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                repo.deleteDocument(id);
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private void saveReview(DocumentItem doc, DocumentStatus status, List<ChunkItem> chunks,
                            List<ChunkEdit> edits, Map<String, List<Integer>> pages) {
        repo.saveDocument(IngestRecords.withCounts(IngestRecords.transition(doc, status), chunks), chunks, edits, pages);
    }

    private void addEdit(List<ChunkEdit> edits, String id, String field, Object before, Object after, String reason) {
        if (!Objects.equals(before, after)) edits.add(IngestRecords.edit(json, id, field, before, after, reason));
    }

    private static ChunkItem withContent(ChunkItem chunk, String id, int ordinal, String content, List<String> path,
                                         List<ChunkPosition> positions, boolean review) {
        return new ChunkItem(id, chunk.docId(), chunk.docName(), ordinal, chunk.kind(), content,
                Chunker.contentForEmbed(content, path), chunk.parentId(), positions, path, chunk.imageUrl(),
                TextUtils.tokenize(content).size(), chunk.version() + 1, review, chunk.meta());
    }

    private static String freeId(String docId, int ordinal, String content, List<ChunkItem> chunks, Set<String> ignored) {
        String id = Chunker.chunkId(docId, ordinal, content);
        return chunks.stream().anyMatch(c -> c.id().equals(id) && !ignored.contains(id)) ? UUID.randomUUID().toString() : id;
    }

    private DocumentItem requireDocument(String id) {
        return repo.document(id).orElseThrow(() -> RagException.notFound("文档"));
    }

    private ChunkItem requireChunk(String id) {
        return repo.chunk(id).orElseThrow(() -> RagException.notFound("分块"));
    }

    private void requireIdle(DocumentItem doc) {
        var status = queue.latest(doc.id());
        if (doc.status() == PARSING || doc.status() == INDEXING
                || status != null && (status.state() == JobState.QUEUED || status.state() == JobState.RUNNING)) {
            throw error("JOB_ALREADY_RUNNING", "文档已有排队或运行中的任务。", HttpStatus.CONFLICT, true);
        }
    }

    static String source(String id) { return id + "/original"; }

    static RagException error(String code, String message, HttpStatus status, boolean retryable) {
        return new RagException(code, message, status, retryable, Map.of());
    }

    private static RagException invalidMerge() {
        return new RagException("INVALID_MERGE", "请选择同一文档、同一层级和类型的相邻分块。");
    }

    private static RagException tooLarge() {
        return error("FILE_TOO_LARGE", "上传文件不能超过 50 MiB。", HttpStatus.PAYLOAD_TOO_LARGE, false);
    }

    private static final class LimitedUpload extends FilterInputStream {
        private long remaining = MAX_UPLOAD;
        private boolean overflow;

        LimitedUpload(InputStream input) { super(input); }

        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && remaining-- == 0) fail();
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int count = super.read(bytes, offset, (int) Math.min(length, remaining + 1));
            if (count > 0 && (remaining -= count) < 0) fail();
            return count;
        }

        private void fail() {
            overflow = true;
            throw tooLarge();
        }
    }
}
