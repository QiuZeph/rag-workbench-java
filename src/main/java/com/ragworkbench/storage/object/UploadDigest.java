package com.ragworkbench.storage.object;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class UploadDigest extends InputStream {
    private final DigestInputStream input;
    private final long expected;
    private long count;
    private boolean eof;

    UploadDigest(InputStream input, long expected) throws IOException {
        if (expected < -1) throw new IllegalArgumentException("Content length must be nonnegative or -1");
        this.input = new DigestInputStream(input, sha256());
        this.expected = expected;
        if (expected == 0) checkEnd();
    }

    @Override
    public int read() throws IOException {
        if (eof) return -1;
        int value = input.read();
        consumed(value == -1 ? -1 : 1);
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) return 0;
        if (eof) return -1;
        if (expected >= 0) length = (int) Math.min(length, expected - count);
        int read = input.read(buffer, offset, length);
        consumed(read);
        return read;
    }

    private void consumed(int read) throws IOException {
        if (read == -1) {
            eof = true;
            if (expected >= 0 && count != expected) throw lengthMismatch();
        } else {
            count += read;
            if (count == expected) checkEnd();
        }
    }

    private void checkEnd() throws IOException {
        if (input.read() != -1) throw lengthMismatch();
        eof = true;
    }

    StoredObjectMeta metadata(String key, String mime) throws IOException {
        if (!eof) throw new IOException("Storage did not consume the complete upload");
        return new StoredObjectMeta(key, mime, count, HexFormat.of().formatHex(input.getMessageDigest().digest()));
    }

    private static IOException lengthMismatch() {
        return new IOException("Upload length does not match Content-Length");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
