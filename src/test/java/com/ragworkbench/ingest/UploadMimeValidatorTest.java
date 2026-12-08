package com.ragworkbench.ingest;

import com.ragworkbench.error.RagException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class UploadMimeValidatorTest {
    private final UploadMimeValidator validator = new UploadMimeValidator();

    @Test void acceptsTheSupportedBinaryFormatsAndUtf8TextWithoutConsumingTheStream() throws Exception {
        var root = PdfBoxBboxRegressionTest.BASELINE;
        var samples = root.resolve("eval/samples");
        var bytesByExtension = Map.of(
                "pdf", Files.readAllBytes(root.resolve("data/corpus/gree/格力/格力电器：关于董事辞任的公告.pdf")),
                "docx", Files.readAllBytes(samples.resolve("policy-service-rules.docx")),
                "xlsx", Files.readAllBytes(samples.resolve("category-rates-matrix.xlsx")),
                "md", utf8("# 指南\n\n维护说明"),
                "txt", utf8("维修记录"),
                "csv", utf8("地区,数量\n华东,2"));
        for (var entry : bytesByExtension.entrySet()) {
            try (var stream = buffer(entry.getValue())) {
                validator.validate(entry.getKey(), stream);
                assertThat(stream.readAllBytes()).containsExactly(entry.getValue());
            }
        }
    }

    @Test void rejectsSpoofedExtensionsAndEmbeddedNuls() {
        byte[] pdf = PdfBoxBboxRegressionTest.demoPdf();
        assertInvalid("txt", pdf);
        assertInvalid("pdf", utf8("<html><body>fake</body></html>"));
        assertInvalid("pdf", utf8("plain text"));
        assertInvalid("docx", utf8("plain text"));
        assertInvalid("xlsx", pdf);
        assertInvalid("csv", new byte[] {'a', ',', 0, 'b'});
        assertInvalid("pdf", new byte[] {'M', 'Z', 0, 0, 0, 0});
    }

    private void assertInvalid(String extension, byte[] bytes) {
        assertThatThrownBy(() -> validator.validate(extension, buffer(bytes))).isInstanceOfSatisfying(RagException.class, e -> {
            assertThat(e.detail().code()).isEqualTo("INVALID_FILE_TYPE");
            assertThat(e.status()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        });
    }

    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static BufferedInputStream buffer(byte[] bytes) {
        return new BufferedInputStream(new ByteArrayInputStream(bytes));
    }
}
