package com.ragworkbench.ingest;

import com.ragworkbench.config.PptProperties;
import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.error.RagException;
import org.apache.poi.xslf.usermodel.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Converts PPT/PPTX presentations either via an external LibreOffice ({@code soffice}) process to PDF
 * (so the document flows through the unified {@link ParserRouter} PDF pipeline) or, when {@code soffice}
 * is unavailable, extracts {@code .pptx} slides natively via Apache POI {@link XMLSlideShow}.
 * Legacy binary {@code .ppt} without {@code soffice} fails explicitly with {@code PPT_CONVERTER_UNAVAILABLE}.
 * Note: does NOT invoke YOLO or DeepDoc.
 */
@Component
public class PptConverter {
    public static final String PPTX_NATIVE_ROUTE = "pptx-poi-native";
    public static final String PPT_SOFFICE_ROUTE = "ppt-soffice-pdf";

    @FunctionalInterface
    public interface SofficeRunner {
        byte[] convertToPdf(byte[] inputBytes, String ext) throws IOException;
    }

    public sealed interface Result permits PdfResult, NativeSlidesResult {}
    public record PdfResult(byte[] pdfBytes) implements Result {}
    public record NativeSlidesResult(List<ParsedBlock> blocks, int slideCount) implements Result {}

    private final PptProperties properties;
    private final SofficeRunner customRunner;

    @Autowired
    public PptConverter(PptProperties properties) {
        this(properties, null);
    }

    public PptConverter(PptProperties properties, SofficeRunner customRunner) {
        this.properties = properties == null ? PptProperties.defaults() : properties;
        this.customRunner = customRunner;
    }

    public boolean isSofficeAvailable() {
        if (customRunner != null) return true;
        return resolveSofficeExecutable().isPresent();
    }

    public Result convertOrExtract(byte[] bytes, String ext) {
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        if (customRunner != null || resolveSofficeExecutable().isPresent()) {
            try {
                byte[] pdf = customRunner != null
                        ? customRunner.convertToPdf(bytes, lower)
                        : runSoffice(resolveSofficeExecutable().orElseThrow(), bytes, lower);
                if (pdf != null && pdf.length > 0) {
                    if (pdf.length > properties.maxOutputBytes()) {
                        throw new RagException("PPT_CONVERT_TOO_LARGE",
                                "PPT 转换后的 PDF 体积超过限制（" + properties.maxOutputBytes() + " 字节）。",
                                HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
                    }
                    return new PdfResult(pdf);
                }
            } catch (RagException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                if ("ppt".equals(lower)) {
                    throw new RagException("PPT_CONVERT_FAILED",
                            "LibreOffice 转换 .ppt 失败：" + e.getMessage(),
                            HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
                }
                // Fall through to native PPTX extraction when soffice fails on .pptx
            }
        }
        if ("pptx".equals(lower)) {
            return extractPptxNative(bytes);
        }
        throw new RagException("PPT_CONVERTER_UNAVAILABLE",
                "当前环境未安装 LibreOffice（soffice），无法解析旧版二进制 .ppt 文件；请安装 LibreOffice 或将文件另存为 .pptx / .pdf。",
                HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
    }

    public static NativeSlidesResult extractPptxNative(byte[] bytes) {
        try (var show = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            var slides = show.getSlides();
            var blocks = new ArrayList<ParsedBlock>(slides.size());
            for (int i = 0; i < slides.size(); i++) {
                XSLFSlide slide = slides.get(i);
                int slideNo = i + 1;
                String title = slide.getTitle() == null ? "" : slide.getTitle().strip();
                String heading = title.isEmpty() ? "Slide " + slideNo : "Slide " + slideNo + ": " + title;
                var parts = new ArrayList<String>();
                if (!title.isEmpty()) parts.add(title);
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape textShape) {
                        String text = textShape.getText() == null ? "" : textShape.getText().strip();
                        if (!text.isEmpty() && !text.equals(title)) {
                            parts.add(text);
                        }
                    } else if (shape instanceof XSLFTable table) {
                        var rows = new ArrayList<List<String>>();
                        for (XSLFTableRow row : table.getRows()) {
                            var cells = new ArrayList<String>();
                            for (XSLFTableCell cell : row.getCells()) {
                                cells.add(cell.getText() == null ? "" : cell.getText().strip());
                            }
                            if (cells.stream().anyMatch(c -> !c.isEmpty())) rows.add(cells);
                        }
                        if (!rows.isEmpty()) parts.add(TableMerger.markdownTable(rows));
                    }
                }
                String body = String.join("\n", parts).strip();
                if (body.isEmpty()) body = "[Slide " + slideNo + " 无可提取文本]";
                var meta = new ChunkMeta(PPTX_NATIVE_ROUTE, null, null, null, null, null, null, null, null, null);
                blocks.add(new ParsedBlock("slide-" + slideNo, ChunkKind.TEXT, body, List.of(),
                        List.of(heading), slideNo, null, null, null, false, meta));
            }
            return new NativeSlidesResult(List.copyOf(blocks), slides.size());
        } catch (IOException | RuntimeException e) {
            throw new RagException("INVALID_PPTX", "PPTX 文件无法读取。");
        }
    }

    private Optional<String> resolveSofficeExecutable() {
        String configured = properties.sofficePath();
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.strip());
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return Optional.of(p.toAbsolutePath().toString());
            }
            return Optional.empty();
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return Optional.empty();
        for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (String candidate : List.of("soffice", "soffice.exe")) {
                Path p = Path.of(dir, candidate);
                if (Files.isRegularFile(p)) return Optional.of(p.toAbsolutePath().toString());
            }
        }
        return Optional.empty();
    }

    private byte[] runSoffice(String executable, byte[] inputBytes, String ext) throws IOException {
        Path tempDir = Files.createTempDirectory("rag-ppt-");
        try {
            Path profileDir = tempDir.resolve("profile");
            Path inputFile = tempDir.resolve("input." + ext);
            Files.write(inputFile, inputBytes);
            var pb = new ProcessBuilder(
                    executable,
                    "--headless",
                    "--norestore",
                    "--nodefault",
                    "--nolockcheck",
                    "--nofirststartwizard",
                    "-env:UserInstallation=" + profileDir.toUri(),
                    "--convert-to", "pdf",
                    "--outdir", tempDir.toAbsolutePath().toString(),
                    inputFile.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try {
                boolean finished = process.waitFor(properties.timeoutMs(), TimeUnit.MILLISECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    throw new IOException("soffice conversion timed out after " + properties.timeoutMs() + "ms");
                }
                if (process.exitValue() != 0) {
                    throw new IOException("soffice exited with code " + process.exitValue());
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("soffice conversion interrupted", e);
            }
            Path outPdf = tempDir.resolve("input.pdf");
            if (!Files.isRegularFile(outPdf)) {
                throw new IOException("soffice produced no PDF output");
            }
            long size = Files.size(outPdf);
            if (size > properties.maxOutputBytes()) {
                throw new RagException("PPT_CONVERT_TOO_LARGE",
                        "PPT 转换后的 PDF 体积超过限制。", HttpStatus.UNPROCESSABLE_ENTITY, false, Map.of());
            }
            return Files.readAllBytes(outPdf);
        } finally {
            try (Stream<Path> walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }
    }
}
