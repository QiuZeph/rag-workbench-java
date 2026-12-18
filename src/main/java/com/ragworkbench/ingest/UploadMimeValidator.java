package com.ragworkbench.ingest;

import com.ragworkbench.error.RagException;
import com.ragworkbench.storage.object.ObjectStore;
import org.apache.tika.Tika;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;

@Component
public class UploadMimeValidator {
    public static final Set<String> EXTENSIONS = Set.of("pdf", "docx", "xlsx", "md", "txt", "csv", "ppt", "pptx");
    private static final int PEEK = 64 * 1024;
    private final Tika tika = new Tika();

    public void validate(String ext, BufferedInputStream input) throws IOException {
        input.mark(PEEK + 1);
        byte[] prefix;
        try {
            prefix = input.readNBytes(PEEK);
        } finally {
            input.reset();
        }
        if (prefix.length == 0) throw new RagException("EMPTY_FILE", "文件为空。");
        String mime = tika.detect(new ByteArrayInputStream(prefix));
        boolean allowed = switch (ext) {
            case "pdf" -> mime.equals("application/pdf");
            case "docx", "xlsx", "pptx" -> mime.equals("application/zip") || mime.equals("application/x-tika-ooxml")
                    || mime.equals(ObjectStore.mimeFor("file." + ext));
            case "ppt" -> mime.equals("application/x-tika-msoffice")
                    || mime.equals("application/vnd.ms-powerpoint");
            case "md", "txt", "csv" -> isText(prefix, mime);
            default -> false;
        };
        if (!allowed) {
            throw new RagException("INVALID_FILE_TYPE", "文件内容与扩展名不匹配。",
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, false, Map.of());
        }
    }

    private static boolean isText(byte[] prefix, String mime) {
        if (!(mime.startsWith("text/") || mime.equals("application/xml") || mime.equals("application/json"))) return false;
        for (byte value : prefix) if (value == 0) return false;
        return true;
    }
}
