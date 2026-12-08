package com.ragworkbench.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.*;
import com.ragworkbench.provider.EmbeddingClient;
import com.ragworkbench.storage.cache.DistributedLock;
import com.ragworkbench.storage.docstore.DocStoreConnection;
import com.ragworkbench.storage.docstore.IndexedChunk;
import com.ragworkbench.storage.object.ObjectStore;
import com.ragworkbench.storage.repo.Repository;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Component
public class DemoFixtureSeeder {
    private static final long CREATED = 1796342400000L;
    private static final String MAINTENANCE = "demo-maintenance";
    private static final String SPECIFICATION = "demo-specification";
    private static final String SHAFT = "变频器过热时，应先确认风扇运行，再检查进风口和过滤器是否堵塞。过滤器积灰时应断电清理，清洁后恢复供电并观察温升。";
    private static final String SHUTDOWN = "检修前，断开主电源并加锁挂牌。等待直流母线电压降至 25 V 以下，再接触端子。";
    private static final String CHART = """
            | Model | Rated power | Inspection interval |
            | --- | --- | --- |
            | VX-204A | 5.5 kW | 90 days |
            | VX-204B | 7.5 kW | 60 days |
            | VX-204C | 11 kW | 30 days |""";

    private final Repository repository;
    private final DocStoreConnection store;
    private final ObjectStore objects;
    private final EmbeddingClient embed;
    private final ObjectMapper json;
    private final DistributedLock lock;

    public DemoFixtureSeeder(Repository repository, DocStoreConnection store, ObjectStore objects,
                             EmbeddingClient embed, ObjectMapper json, DistributedLock lock) {
        this.repository = repository;
        this.store = store;
        this.objects = objects;
        this.embed = embed;
        this.json = json;
        this.lock = lock;
    }

    public void seed() {
        lock.runWithLock("seed-demo", () -> {
            try {
                seedDocuments();
                var terms = List.of(new GlossaryTerm("demo-vfd", "变频器", List.of("变频模块", "VFD", "变频驱动"),
                                "通过调节供电频率控制交流电机转速的设备。", List.of("电机", "风扇", "控制柜"),
                                "设备维护", "检查变频器散热风扇。", null),
                        new GlossaryTerm("demo-loto", "加锁挂牌", List.of("LOTO", "上锁挂牌"),
                                "隔离能量源后上锁并标识，防止意外送电。", List.of("断电", "检修"), "设备维护", null, null));
                var present = repository.terms().stream().map(GlossaryTerm::id).toList();
                terms.stream().filter(term -> !present.contains(term.id())).forEach(repository::saveTerm);
                if (repository.report("demo-report").isEmpty()) {
                    try (var report = new ClassPathResource("demo/report.json").getInputStream()) {
                        repository.saveReport(json.readValue(report, EvalReportDetail.class));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to seed demo fixtures", e);
            }
        });
    }

    private void seedDocuments() throws IOException {
        if (needsSeed(MAINTENANCE)) {
            String manual = "# 变频器维护手册\n\n## 故障排查\n" + SHAFT + "\n\n## 安全检修\n" + SHUTDOWN + "\n";
            String name = "变频器维护手册.md";
            var type = PipelineType.GENERAL_SECTION;
            var chunks = List.of(
                    chunk("demo-maintenance-parent", MAINTENANCE, name, 1024, SHAFT + "\n" + SHUTDOWN,
                            List.of("变频器维护手册"), null, type, "markdown-tree"),
                    chunk("demo-thermal", MAINTENANCE, name, 2048, SHAFT,
                            List.of("变频器维护手册", "故障排查"), "demo-maintenance-parent", type, "markdown-tree"),
                    chunk("demo-isolation", MAINTENANCE, name, 3072, SHUTDOWN,
                            List.of("变频器维护手册", "安全检修"), "demo-maintenance-parent", type, "markdown-tree"));
            save(MAINTENANCE, name, "md", manual.getBytes(StandardCharsets.UTF_8), type, "markdown-tree", null, chunks);
        }
        if (needsSeed(SPECIFICATION)) {
            String name = "VX-204 Drive Specifications.pdf";
            var type = PipelineType.TABLE_KV;
            var positions = List.of(new ChunkPosition(1, List.of(48.5, 299.25, 721.0, 753.75), List.of(595.28, 841.89)),
                    new ChunkPosition(2, List.of(52.25, 316.25, 34.75, 88.0), List.of(841.89, 595.28)));
            var table = new ChunkItem("demo-power-table", SPECIFICATION, name, 1024, ChunkKind.TABLE, CHART,
                    "VX-204 drive 额定功率 检查周期\n" + CHART, null, positions, List.of("VX-204", "Maintenance intervals"),
                    null, CHART.length(), 1, false,
                    new ChunkMeta("pdfjs-native", type, null, 4, List.of(1, 2), true, null, null, null, null));
            objects.putBytes(SPECIFICATION + "/assets/control-panel.png", panel(), "image/png");
            save(SPECIFICATION, name, "pdf", demoPdf(), type, "pdfjs-native", 2, List.of(table));
        }
    }

    private boolean needsSeed(String id) {
        return repository.document(id).isEmpty() || repository.chunks(id).isEmpty();
    }

    private void save(String id, String name, String ext, byte[] bytes, PipelineType type, String parser,
                      Integer pageCount, List<ChunkItem> chunks) throws IOException {
        var object = objects.putBytes(id + "/original", bytes, ObjectStore.mimeFor(ext));
        var vectors = embed.embed(chunks.stream().map(ChunkItem::contentForEmbed).toList());
        var parentIds = chunks.stream().map(ChunkItem::parentId).filter(java.util.Objects::nonNull).toList();
        var indexed = new ArrayList<IndexedChunk>();
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            indexed.add(new IndexedChunk(chunk, vectors.get(i), null, null, !parentIds.contains(chunk.id())));
        }
        store.upsertChunks(indexed);
        var doc = new DocumentItem(id, name, ext, bytes.length, object.sha256(), 1, DocumentStatus.INDEXED, type,
                parser, type.value(), pageCount, chunks.size(), 0, null, null, null, CREATED, CREATED);
        if (repository.document(id).isEmpty()) repository.insertDocument(doc);
        repository.saveDocument(doc, chunks, null, null);
    }

    private static ChunkItem chunk(String id, String docId, String name, int ordinal, String content, List<String> path,
                                   String parent, PipelineType type, String parser) {
        var meta = new ChunkMeta(parser, type, null, null, null, null, null, null, null, null);
        return new ChunkItem(id, docId, name, ordinal, ChunkKind.TEXT, content, String.join("\n", path) + "\n" + content,
                parent, List.of(), path, null, content.length(), 1, false, meta);
    }

    public static byte[] demoPdf() {
        var first = """
                (VX-204 drive maintenance)
                Tj
                0 -24 Td
                (Model | Rated power | Inspection interval)
                Tj
                0 -18 Td
                (VX-204A | 5.5 kW | 90 days)
                Tj
                """;
        var second = """
                (Model | Rated power | Inspection interval)
                Tj
                0 -18 Td
                (VX-204B | 7.5 kW | 60 days)
                Tj
                0 -18 Td
                (VX-204C | 11 kW | 30 days)
                Tj
                """;
        var objects = List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595.28 841.89] /Resources << /Font << /F1 5 0 R >> >> /Contents 6 0 R >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 841.89 595.28] /Resources << /Font << /F1 5 0 R >> >> /Contents 7 0 R >>",
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
                pdfStream(first, "48.5 132.25"), pdfStream(second, "52.25 548.5"));
        var pdf = new StringBuilder("%PDF-1.4\n");
        var offsets = new ArrayList<Integer>();
        for (int i = 0; i < objects.size(); i++) {
            offsets.add(pdf.length());
            pdf.append(i + 1).append(" 0 obj\n").append(objects.get(i)).append("\nendobj\n");
        }
        int xref = pdf.length();
        pdf.append("xref\n0 ").append(offsets.size() + 1).append("\n0000000000 65535 f \n");
        offsets.forEach(offset -> pdf.append(String.format(Locale.ROOT, "%010d 00000 n \n", offset)));
        return pdf.append("trailer\n<< /Size ").append(offsets.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String pdfStream(String content, String position) {
        String body = "BT /F1 12 Tf " + position + " Td\n" + content + "ET\n";
        return "<< /Length " + body.length() + " >>\nstream\n" + body + "endstream";
    }

    private static byte[] panel() throws IOException {
        var image = new BufferedImage(360, 176, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(0x263237));
            graphics.fillRect(0, 0, 360, 176);
            graphics.setColor(new Color(0x14392f));
            graphics.fillRect(30, 25, 300, 67);
            graphics.setColor(new Color(0xa7f3d0));
            graphics.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 24));
            graphics.drawString("VX-204    50 Hz", 44, 67);
            graphics.setColor(new Color(0xedc948));
            graphics.fillRect(30, 115, 135, 34);
            graphics.setColor(new Color(0xdddddd));
            graphics.fillRect(194, 115, 135, 34);
            graphics.setColor(new Color(0x1d2427));
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 16));
            graphics.drawString("STATUS", 57, 137);
            graphics.drawString("RESET", 233, 137);
        } finally {
            graphics.dispose();
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}

@Configuration(proxyBeanMethods = false)
class DemoFixtureConfiguration {
    @Bean
    @org.springframework.core.annotation.Order(0)
    @ConditionalOnProperty(name = "rag.seed-demo", havingValue = "true")
    ApplicationRunner demoFixtureRunner(DemoFixtureSeeder seeder) {
        return args -> seeder.seed();
    }
}
