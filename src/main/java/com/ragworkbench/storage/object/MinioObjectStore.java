package com.ragworkbench.storage.object;

import com.ragworkbench.error.RagException;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

public class MinioObjectStore implements ObjectStore {
    private static final long PART_SIZE = 5L * 1024 * 1024;
    private static final Set<String> MISSING = Set.of("NoSuchKey", "NoSuchBucket", "NotFound");

    private final MinioClient client;
    private final String bucket;
    private boolean bucketReady;

    public MinioObjectStore(MinioClient client, String bucket) {
        this.client = client;
        this.bucket = bucket;
    }

    @Override
    public StoredObjectMeta putStream(String key, InputStream input, long contentLength, String mime) throws IOException {
        ObjectStore.safeKey(key);
        var transfer = new UploadDigest(input, contentLength);
        try {
            ensureBucket();
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key).contentType(mime)
                    .stream(transfer, contentLength, contentLength == -1 ? PART_SIZE : -1).build());
            return transfer.metadata(key, mime);
        } catch (Exception e) {
            if (isMissing(e)) {
                markBucketUnknown();
                throw RagException.notFound("文件");
            }
            throw storageFailure(e);
        }
    }

    @Override
    public StoredObjectMeta stat(String key) throws IOException {
        ObjectStore.safeKey(key);
        try {
            var stat = client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            String mime = stat.contentType() == null ? "application/octet-stream" : stat.contentType();
            return new StoredObjectMeta(key, mime, stat.size(), null);
        } catch (Exception e) {
            if (isMissing(e)) throw RagException.notFound("文件");
            throw storageFailure(e);
        }
    }

    @Override
    public StoredObjectStream openStream(String key) throws IOException {
        var meta = stat(key);
        try {
            var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
            return new StoredObjectStream(meta.mime(), meta.contentLength(), input);
        } catch (Exception e) {
            if (isMissing(e)) throw RagException.notFound("文件");
            throw storageFailure(e);
        }
    }

    @Override
    public void deleteDocument(String docId) throws IOException {
        String prefix = ObjectStore.safeKey(docId) + "/";
        try {
            if (!bucketExists()) return;
            for (var result : client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).build())) {
                var object = result.get();
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(object.objectName()).build());
            }
        } catch (Exception e) {
            if (!isMissing(e)) throw storageFailure(e);
        }
    }

    @Override
    public boolean health() {
        try {
            return bucketExists();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean bucketExists() throws Exception {
        return client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
    }

    private synchronized void ensureBucket() throws Exception {
        if (bucketReady) return;
        if (!bucketExists()) {
            try {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            } catch (ErrorResponseException e) {
                if (!"BucketAlreadyOwnedByYou".equals(e.errorResponse().code())) throw e;
            }
        }
        bucketReady = true;
    }

    private synchronized void markBucketUnknown() {
        bucketReady = false;
    }

    private static boolean isMissing(Exception e) {
        return e instanceof ErrorResponseException response && response.errorResponse() != null
                && MISSING.contains(response.errorResponse().code());
    }

    private static IOException storageFailure(Exception e) {
        if (e instanceof IOException inputError) return inputError;
        return new IOException("MinIO object operation failed", e);
    }
}
