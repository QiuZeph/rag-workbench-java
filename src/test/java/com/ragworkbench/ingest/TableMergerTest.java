package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkPosition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class TableMergerTest {
    @Test void mergesThreeAdjacentPagesAndDeduplicatesMatchingHeader() {
        var merged = TableMerger.mergeTables(List.of(table(1, 800, 40, "Ａ"), table(2, 600, 40, "a"),
                table(3, 700, 40, "A"), table(4, 600, 40, "A")));
        assertThat(merged).hasSize(2);
        var table = merged.getFirst();
        assertThat(table.rows()).hasSize(4);
        assertThat(table.meta().tableSpanPages()).containsExactly(1, 2, 3);
        assertThat(table.meta().tableHeaderDeduped()).isTrue();
        assertThat(table.positions()).extracting(p -> p.pageSize().get(1)).containsExactly(800d, 600d, 700d);
        var chunks = Chunker.chunkBlocks(Phase2Fixtures.document(com.ragworkbench.contract.PipelineType.TABLE_KV),
                List.of(table), null, List.of(), null);
        assertThat(chunks).singleElement().satisfies(c -> assertThat(c.contentForEmbed()).contains("\n"));
    }

    @Test void skipsSamePageNonAdjacentDistantAndUnlocatedTables() {
        var first = table(1, 800, 10, "A");
        var positioned = table(2, 700, 40, "A");
        var unlocated = new ParsedBlock("unlocated", ChunkKind.TABLE, positioned.text(), List.of(), List.of(), 2, 10d,
                positioned.rows(), null, false, null);
        for (var next : List.of(table(1, 800, 30, "A"), table(3, 800, 20, "A"), table(2, 800, 300, "A"), unlocated)) {
            assertThat(TableMerger.mergeTables(List.of(first, next))).containsExactly(first, next);
        }
    }

    @Test void marksBothTablesOnColumnMismatch() {
        var first = table(1, 800, 40, "A");
        var second = table(2, 600, 40, "A");
        var wrong = new ParsedBlock(second.id(), second.kind(), second.text(), second.positions(), List.of(), 2, 10d,
                List.of(List.of("A"), List.of("1", "extra")), null, false, null);
        assertThat(TableMerger.mergeTables(List.of(first, wrong))).hasSize(2).allMatch(ParsedBlock::needsReview);
    }

    @Test void preservesDifferentContinuationHeadersAndChecksTheRowLimitBoundary() {
        var merged = TableMerger.mergeTables(List.of(table(1, 800, 40, "A"), table(2, 600, 40, "B")));
        assertThat(merged).singleElement().satisfies(table -> {
            assertThat(table.meta().tableHeaderDeduped()).isFalse();
            assertThat(table.rows()).containsExactly(List.of("A"), List.of("1"), List.of("B"), List.of("2"));
        });
        assertThat(TableMerger.withinRowLimit(12, 4, 3)).isTrue();
        assertThat(TableMerger.withinRowLimit(13, 4, 3)).isFalse();
    }

    @Test void keepsTablesSeparateWhenContinuationHeaderColumnsAreSwapped() {
        var first = table(1, 800, 40, List.of(List.of("输入电压", "输出电压"), List.of("220 V", "12 V")));
        var second = table(2, 600, 40, List.of(List.of("输出电压", "输入电压"), List.of("24 V", "220 V")));

        var merged = TableMerger.mergeTables(List.of(first, second));

        assertThat(merged).hasSize(2).allMatch(ParsedBlock::needsReview);
        assertThat(merged).extracting(ParsedBlock::rows).containsExactly(first.rows(), second.rows());
        assertThat(merged).extracting(ParsedBlock::text).containsExactly(first.text(), second.text());
    }

    @Test void keepsTablesSeparateWhenHeaderCharacterSetsMatchButOrderDiffers() {
        var first = table(1, 800, 40, List.of(List.of("AB", "BA"), List.of("100", "200")));
        var second = table(2, 600, 40, List.of(List.of("BA", "AB"), List.of("300", "400")));

        var merged = TableMerger.mergeTables(List.of(first, second));

        assertThat(merged).hasSize(2).allMatch(ParsedBlock::needsReview);
        assertThat(merged).extracting(ParsedBlock::rows).containsExactly(first.rows(), second.rows());
    }

    @Test void measureOrderedTableReconstruction() throws Exception {
        // Score complete ordered matrices, including table boundaries. Also count false joins.
        var h = List.of("商品", "价格", "单位");
        var a = List.of("甲", "100", "元");
        var b = List.of("乙", "20", "元");
        var c = List.of("丙", "", "元");
        var first = table(1, 800, 20, List.of(h, a));
        var next = table(2, 800, 20, List.of(h, b));
        var last = table(3, 800, 20, List.of(h, c));
        var swapped = table(2, 800, 20, List.of(List.of("价格", "商品", "单位"), List.of("20", "乙", "元")));
        var broken = table(2, 800, 20, List.of(h, List.of("乙", "20")));
        var separate = table(2, 800, 350, List.of(h, b));
        record Case(String name, List<ParsedBlock> input, List<List<List<String>>> gold) {}
        var cases = List.of(
                new Case("two", List.of(first,next), List.of(List.of(h,a,b))),
                new Case("three-with-blank", List.of(first,next,last), List.of(List.of(h,a,b,c))),
                new Case("non-adjacent", List.of(first,last), List.of(first.rows(),last.rows())),
                new Case("swapped", List.of(first,swapped), List.of(first.rows(),swapped.rows())),
                new Case("incomplete", List.of(first,broken), List.of(first.rows(),broken.rows())),
                new Case("page-offset", List.of(first,separate), List.of(first.rows(),separate.rows())));
        int baseline = 0, correct = 0, falseJoins = 0;
        var failures = new java.util.ArrayList<String>();
        for (var sample : cases) {
            if (sample.input().stream().map(ParsedBlock::rows).toList().equals(sample.gold())) baseline++;
            var actual = TableMerger.mergeTables(sample.input()).stream().map(ParsedBlock::rows).toList();
            if (actual.equals(sample.gold())) correct++;
            else failures.add(sample.name());
            if (actual.size() < sample.gold().size()) falseJoins++;
        }
        var output = java.nio.file.Path.of("target", "rag-evidence", "table-quality.json");
        java.nio.file.Files.createDirectories(output.getParent());
        java.nio.file.Files.writeString(output, """
                {"metric":"ordered_matrix_exact_match","scope":"synthetic_post_parse","cases":%d,
                 "unmerged":%d,"merged":%d,"falseJoins":%d}
                """.formatted(cases.size(), baseline, correct, falseJoins));
        assertThat(failures).isEmpty();
        assertThat(falseJoins).isZero();
    }

    private static ParsedBlock table(int page, double height, double top, String header) {
        return table(page, height, top, List.of(List.of(header), List.of(String.valueOf(page))));
    }

    private static ParsedBlock table(int page, double height, double top, List<List<String>> rows) {
        return new ParsedBlock("p" + page, ChunkKind.TABLE, TableMerger.markdownTable(rows), List.of(new ChunkPosition(page,
                List.of(0d, 100d, top, height - 40), List.of(200d, height))), List.of(), page, 10d,
                rows, null, false, null);
    }
}
