package com.ragworkbench.api;

import com.ragworkbench.storage.object.StoredObjectMeta;
import com.ragworkbench.storage.object.StoredObjectStream;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.math.BigInteger;
import java.util.regex.Pattern;

final class ObjectResponses {
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    private ObjectResponses() {}

    @FunctionalInterface
    interface StreamOpener {
        StoredObjectStream open() throws IOException;
    }

    static ResponseEntity<StreamingResponseBody> stream(StoredObjectMeta metadata, StreamOpener opener, String range) {
        long length = metadata.contentLength();
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(metadata.mime()));
        headers.set("Accept-Ranges", "bytes");
        headers.set("X-Content-Type-Options", "nosniff");
        var selection = range == null || range.isEmpty() ? new Range(0, length - 1) : parse(range, length);
        boolean partial = range != null && !range.isEmpty();
        if (selection == null) {
            headers.set("Content-Range", "bytes */" + length);
            return new ResponseEntity<>(null, headers, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
        }
        long count = selection.end() - selection.start() + 1;
        headers.setContentLength(count);
        if (partial) headers.set("Content-Range", "bytes " + selection.start() + "-" + selection.end() + "/" + length);
        StreamingResponseBody body = output -> {
            try (var object = opener.open()) {
                var input = object.input();
                input.skipNBytes(selection.start());
                var buffer = new byte[16_384];
                long remaining = count;
                while (remaining > 0) {
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read < 0) throw new IOException("Stored object ended before its advertised length");
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
            }
        };
        return new ResponseEntity<>(body, headers, partial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK);
    }

    private static Range parse(String header, long length) {
        var match = RANGE.matcher(header);
        if (length <= 0 || !match.matches() || match.group(1).isEmpty() && match.group(2).isEmpty()) return null;
        String first = match.group(1);
        String last = match.group(2);
        long start = first.isEmpty() ? Math.max(0, length - bound(last, length)) : bound(first, length);
        long end = first.isEmpty() || last.isEmpty() ? length - 1 : bound(last, length - 1);
        return start >= length || end < start ? null : new Range(start, end);
    }

    private static long bound(String value, long max) {
        return new BigInteger(value).min(BigInteger.valueOf(max)).longValueExact();
    }

    private record Range(long start, long end) {}
}
