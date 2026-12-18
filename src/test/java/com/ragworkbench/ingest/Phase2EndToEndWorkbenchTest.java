package com.ragworkbench.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.*;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.DocumentAccess;
import com.ragworkbench.storage.cache.MockDistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.MockDocStore;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.docstore.SearchOptions;
import com.ragworkbench.storage.docstore.SearchHit;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.queue.IngestQueue;
import com.ragworkbench.storage.repo.MockRepository;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"rag.mode=mock", "rag.review.default-mode=manual"})
class Phase2EndToEndWorkbenchTest {
    private static final ParseRequest OPTIONS = new ParseRequest(null, ParserMode.PDFJS, null, 2, 2, 0d);
    private static final ParseRequest PAGE_OPTIONS = new ParseRequest(PipelineType.TABLE_KV, ParserMode.PDFJS, null, null, null, null);
    @Autowired DocumentWorkbenchService workbench;
    @Autowired IngestPipelineService pipeline;
    @Autowired MockRepository repo;
    @MockitoSpyBean MockDocStore store;
    @MockitoSpyBean MockDistributedLock lock;
    @Autowired ObjectStore objects;
    @Autowired IngestQueue queue;
    @Autowired UploadMimeValidator validator;
    @Autowired ObjectMapper json;

    @Test void uploadsReviewsReparsesIndexesArchivesSynchronizesAccessAndDeletes() throws Exception {
        byte[] original = pdf("maintenance search", "second page");
        var first = upload("versioned.pdf", original);
        String v1 = first.document().id();
        var duplicate = upload("duplicate.pdf", original);
        assertThat(duplicate.deduplicated()).isTrue();
        assertThat(duplicate.document().id()).isEqualTo(v1);
        assertThat(first.document().version()).isEqualTo(1);

        await(v1, pipeline.parse(v1, OPTIONS));
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.PARSED);
        var target = repo.chunks(v1).stream().filter(c -> c.parentId() != null && c.content().startsWith("maintenance")).findFirst().orElseThrow();
        var otherPage = repo.chunks(v1).stream().filter(c -> repo.chunkPages(v1).get(c.id()).equals(List.of(2))).toList();
        assertThat(otherPage).isNotEmpty();
        assertThat(workbench.patch(target.id(), new DocumentWorkbenchService.ChunkPatch(
                "maintenance revised", null, true, "review")).requiresReindex()).isTrue();
        var parts = workbench.split(target.id(), 11, "split review").chunks();
        var merged = workbench.merge(v1, parts.stream().map(ChunkItem::id).toList(), "merge review").mergedChunk();
        assertThat(repo.chunkPages(v1).get(merged.id())).containsExactly(1);
        var unaffected = repo.chunks(v1).stream().filter(c -> repo.chunkPages(v1).get(c.id()).equals(List.of(2))).toList();
        await(v1, pipeline.reparse(merged.id(), OPTIONS, 72));
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.REVIEWING);
        assertThat(repo.chunks(v1)).containsAll(unaffected);
        assertThat(repo.chunkEdits(v1)).extracting(edit -> edit.field()).contains("content", "needsReview", "split", "merge");
        assertThatThrownBy(() -> pipeline.index(v1, null)).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("DOCUMENT_NOT_APPROVED"));
        await(v1, pipeline.approve(v1, true).jobId());
        var indexed = doc(v1);
        var chunks = repo.chunks(v1);
        assertThat(store.versionsByDoc(v1)).hasSize(chunks.size());
        ArgumentCaptor<List<IndexedChunk>> writes = ArgumentCaptor.captor();
        verify(store, atLeastOnce()).upsertChunks(writes.capture(), any());
        var parents = chunks.stream().map(ChunkItem::parentId).filter(java.util.Objects::nonNull).toList();
        assertThat(writes.getValue()).hasSize(chunks.size()).allSatisfy(row ->
                assertThat(row.searchable()).isEqualTo(!parents.contains(row.chunk().id())));
        assertThat(store.searchBm25("maintenance", search(v1, null))).isNotEmpty()
                .extracting(SearchHit::chunk).allMatch(c -> c.parentId() != null);
        assertThatThrownBy(() -> pipeline.index(v1, List.of("unknown"))).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("INVALID_CHUNK_IDS"));

        String v2 = uploadAndIndex(pdf("maintenance update", "version two"), 2);
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v1).updatedAt()).isGreaterThan(indexed.updatedAt());
        assertThat(repo.chunks(v1)).isEqualTo(chunks);
        try (var file = workbench.documentFile(v1)) {
            assertThat(file.input().readAllBytes()).containsExactly(original);
        }
        assertThat(store.searchBm25("maintenance", search(v1, null))).isNotEmpty();
        assertThat(doc(v2).status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(workbench.docVersionsByIds(List.of(v1, v2))).containsEntry(v1, 1).containsEntry(v2, 2);

        var vector = com.ragworkbench.provider.EmbeddingClient.mockEmbedding("maintenance", 1024);
        var before = store.searchVector(vector, search(v1, null));
        assertThat(before).isNotEmpty();
        var acl1 = workbench.patchDocAccess(v1, new DocumentAccess("ops", List.of("engineer")));
        assertThat(acl1.document().status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(acl1.syncedChunks()).isEqualTo(chunks.size());
        assertThat(acl1.document().version()).isEqualTo(1);
        assertThat(store.searchVector(vector, search(v1, "engineer"))).isEqualTo(before);
        assertThat(store.searchBm25("maintenance", search(v1, "guest"))).isEmpty();
        var acl2 = workbench.patchDocAccess(v2, new DocumentAccess("ops", List.of("engineer")));
        assertThat(acl2.document().status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(acl2.syncedChunks()).isEqualTo(doc(v2).chunkCount());

        String v3 = uploadAndIndex(pdf("maintenance expanded", "version three"), 3);
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v2).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v3).status()).isEqualTo(DocumentStatus.INDEXED);

        store.deleteChunks(List.of(repo.chunks(v2).getFirst().id()));
        assertThatThrownBy(() -> workbench.patchDocAccess(v2, new DocumentAccess("sales", List.of("support"))))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("ACL_INDEX_INCOMPLETE"));
        assertThat(doc(v2).status()).isEqualTo(DocumentStatus.INDEX_FAILED);
        assertThat(doc(v2).errorMsg()).isEqualTo("权限同步失败，请重新入库。");
        workbench.deleteDoc(v1);
        assertThat(repo.document(v1)).isEmpty();
        assertThat(repo.chunks(v1)).isEmpty();
        assertThat(repo.chunkEdits(v1)).isEmpty();
        assertThat(store.versionsByDoc(v1)).isEmpty();
        assertThatThrownBy(() -> objects.openStream(v1 + "/original")).isInstanceOf(RagException.class);
    }

    @Test void archivesOlderVersionWhenNewerVersionFinishesIndexingFirst() throws Exception {
        String name = "out-of-order.pdf";
        var v1 = upload(name, pdf("older draft", "older appendix")).document();
        var v2 = upload(name, pdf("newer draft", "newer appendix")).document();
        assertThat(v1.version()).isEqualTo(1);
        assertThat(v2.version()).isEqualTo(2);

        parseAndIndex(v2.id());
        assertThat(doc(v1.id()).status()).isEqualTo(DocumentStatus.UPLOADED);
        parseAndIndex(v1.id());

        assertThat(doc(v1.id()).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v2.id()).status()).isEqualTo(DocumentStatus.INDEXED);
        assertThat(store.versionsByDoc(v1.id())).hasSize(doc(v1.id()).chunkCount());
    }

    @Test void rearchivesOlderVersionAfterReindexing() throws Exception {
        String name = "archived-reindex.pdf";
        String v1 = upload(name, pdf("archived draft", "archived appendix")).document().id();
        parseAndIndex(v1);
        String v2 = upload(name, pdf("current draft", "current appendix")).document().id();
        parseAndIndex(v2);
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);

        await(v1, pipeline.index(v1, null));

        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v2).status()).isEqualTo(DocumentStatus.INDEXED);
    }

    @Test void rearchivesOlderVersionWhenReindexOverlapsNewerVersionAccessPatch() throws Exception {
        String name = "archive-during-access-patch.pdf";
        String v1 = upload(name, pdf("older archive draft")).document().id();
        parseAndIndex(v1);
        String v2 = upload(name, pdf("newer access draft")).document().id();
        parseAndIndex(v2);
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);

        var accessPaused = new CountDownLatch(1);
        var finishAccess = new CountDownLatch(1);
        var accessUsesNameLock = new AtomicBoolean();
        var archiveAttempt = new CompletableFuture<Boolean>();
        doAnswer(call -> {
            if (accessPaused.getCount() > 0) {
                accessUsesNameLock.set(true);
            } else {
                archiveAttempt.complete(accessUsesNameLock.get());
            }
            return call.callRealMethod();
        }).when(lock).runWithLock(eq("ingest-archive:" + name), org.mockito.ArgumentMatchers.<Supplier<?>>any());
        // Pause before entering the synchronized store so v1 can write its index concurrently.
        var accessStore = mock(DocStoreConnection.class);
        doAnswer(call -> {
            accessPaused.countDown();
            assertThat(finishAccess.await(15, TimeUnit.SECONDS)).isTrue();
            return store.updateAccess(v2, call.getArgument(1), call.getArgument(2));
        }).when(accessStore).updateAccess(eq(v2), any(), any());
        var accessWorkbench = new DocumentWorkbenchService(repo, objects, accessStore, lock, validator, json, queue);
        var patch = new FutureTask<>(() -> accessWorkbench.patchDocAccess(v2, new DocumentAccess("ops", List.of("engineer"))));
        Thread.startVirtualThread(patch);
        String reindexJob;
        try {
            assertThat(accessPaused.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(doc(v2).status()).isEqualTo(DocumentStatus.INDEXING);
            reindexJob = pipeline.index(v1, null);
            // Without the name lock, let the archive callback finish while v2 is still INDEXING.
            if (!archiveAttempt.get(10, TimeUnit.SECONDS)) {
                await(v1, reindexJob);
            }
        } finally {
            finishAccess.countDown();
        }

        assertThat(patch.get(10, TimeUnit.SECONDS).document().status()).isEqualTo(DocumentStatus.INDEXED);
        await(v1, reindexJob);
        assertThat(doc(v1).status()).isEqualTo(DocumentStatus.ARCHIVED);
        assertThat(doc(v2).status()).isEqualTo(DocumentStatus.INDEXED);
    }

    @Test void reparsesTheContinuousClosureOfOverlappingChunkPagesInOrder() throws Exception {
        String id = upload("overlapping-pages.pdf", pdf("Page one", "Page two", "Page three", "Page four",
                "Page five", "Page six", "Page seven", "Page eight")).document().id();
        await(id, pipeline.parse(id, PAGE_OPTIONS));
        var original = repo.chunks(id);
        assertThat(original).hasSize(8);
        var pages = new HashMap<>(repo.chunkPages(id));
        var target = original.get(2);
        pages.put(target.id(), List.of(3, 5));
        pages.put(original.get(1).id(), List.of(2, 6));
        pages.put(original.get(3).id(), List.of(4, 6));
        pages.put(original.get(4).id(), List.of(5, 7));
        // Page seven is represented only by the chunk spanning pages five and seven.
        var previous = new java.util.ArrayList<>(original);
        previous.remove(6);
        repo.saveDocument(IngestRecords.withCounts(doc(id), previous), previous, List.of(), pages);

        await(id, pipeline.reparse(target.id(), PAGE_OPTIONS, null));

        var chunks = repo.chunks(id);
        var refreshedPages = repo.chunkPages(id);
        assertThat(chunks).extracting(ChunkItem::content).containsExactly("Page one", "Page two", "Page three",
                "Page four", "Page five", "Page six", "Page seven", "Page eight");
        assertThat(chunks).extracting(c -> refreshedPages.get(c.id())).containsExactly(
                List.of(1), List.of(2), List.of(3), List.of(4), List.of(5), List.of(6), List.of(7), List.of(8));
        assertThat(chunks.getFirst()).isEqualTo(original.getFirst());
        assertThat(chunks.getLast()).isEqualTo(original.getLast());
        assertThat(chunks.subList(1, 7)).allMatch(ChunkItem::needsReview);
    }

    @Test void enforcesUnknownUploadLengthWhileStreaming() {
        var oversized = new InputStream() {
            long remaining = 50L * 1024 * 1024 + 1;
            @Override public int read() { return remaining-- > 0 ? 'a' : -1; }
            @Override public int read(byte[] bytes, int offset, int length) {
                if (remaining == 0) return -1;
                int count = (int) Math.min(length, remaining);
                java.util.Arrays.fill(bytes, offset, offset + count, (byte) 'a');
                remaining -= count;
                return count;
            }
        };
        assertThatThrownBy(() -> workbench.upload("large.txt", oversized, -1, null, null))
                .isInstanceOfSatisfying(RagException.class, e -> assertThat(e.detail().code()).isEqualTo("FILE_TOO_LARGE"));
        assertThat(repo.documents()).noneMatch(doc -> doc.name().equals("large.txt"));
    }

    @Test void rejectsApprovalBeforeParsingAndExhaustsTheFailedParseRetryBudget() throws Exception {
        byte[] bytes = "region,amount\nA,\"unterminated".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String id = upload("invalid.csv", bytes).document().id();
        assertThatThrownBy(() -> pipeline.approve(id, false)).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("EMPTY_DOCUMENT"));
        for (int attempt = 0; attempt <= 3; attempt++) {
            String job = pipeline.parse(id, null);
            var status = awaitTerminal(id, job);
            assertThat(status.state()).isEqualTo(JobState.FAILED);
            assertThat(status.retryCount()).isEqualTo(attempt * 4 + 3);
            assertThat(doc(id).status()).isEqualTo(DocumentStatus.PARSE_FAILED);
        }
        assertThatThrownBy(() -> pipeline.parse(id, null)).isInstanceOfSatisfying(RagException.class,
                e -> assertThat(e.detail().code()).isEqualTo("PARSE_RETRIES_EXHAUSTED"));
    }

    private String uploadAndIndex(byte[] bytes, int version) throws Exception {
        var uploaded = upload("versioned.pdf", bytes).document();
        assertThat(uploaded.version()).isEqualTo(version);
        parseAndIndex(uploaded.id());
        return uploaded.id();
    }

    private void parseAndIndex(String id) throws Exception {
        await(id, pipeline.parse(id, OPTIONS));
        await(id, pipeline.approve(id, true).jobId());
    }

    private DocumentWorkbenchService.UploadResult upload(String name, byte[] bytes) throws Exception {
        return workbench.upload(name, new ByteArrayInputStream(bytes), -1, null, null);
    }

    private DocumentItem doc(String id) {
        return repo.document(id).orElseThrow();
    }

    private void await(String docId, String jobId) throws Exception {
        var status = awaitTerminal(docId, jobId);
        assertThat(status.state()).as("%s", status).isEqualTo(JobState.DONE);
    }

    private ParseJobStatus awaitTerminal(String docId, String jobId) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        ParseJobStatus status;
        do {
            status = queue.latest(docId);
            if (status != null && (status.state() == JobState.DONE || status.state() == JobState.FAILED)) break;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertThat(status).isNotNull();
        assertThat(status.jobId()).isEqualTo(jobId);
        assertThat(status.state()).isIn(JobState.DONE, JobState.FAILED);
        return status;
    }

    private static SearchOptions search(String id, String role) {
        return new SearchOptions(10, List.of(id), null, role, null, null);
    }

    private static byte[] pdf(String... pages) throws Exception {
        try (var doc = new PDDocument()) {
            for (String text : pages) {
                PdfBoxBboxRegressionTest.addPage(doc, 200, 250, 10, 120, text, ignored -> {});
            }
            return PdfBoxBboxRegressionTest.save(doc);
        }
    }
}
