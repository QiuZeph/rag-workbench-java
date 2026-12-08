package com.ragworkbench.ingest;

import com.ragworkbench.contract.*;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ChunkerTest {
    @Test void idsMatchTheCompactJsonHashForUnicodeAndControlCharacters() {
        assertThat(Chunker.chunkId("doc", 1024, "标题🙂\u000b")).isEqualTo("1c1165f6ea2769c549915a6701cbba39");
        assertThat(Chunker.chunkId("doc", 1024, "isolated \ud800")).isEqualTo("ae6dbfc3010024ee8fbbc7cdb2b5fd7e");
    }

    @Test void repeatedChildrenAreAttributedByCharacterRangeAndReuseIds() {
        var doc = Phase2Fixtures.document(PipelineType.GENERAL_SECTION);
        var blocks = List.of(block("a", "same words", 1), block("b", "same words", 2));
        var options = new ParseRequest(null, null, null, 10, 2, 0d);
        var pages = new HashMap<String, List<Integer>>();
        var chunks = Chunker.chunkBlocks(doc, blocks, options, List.of(), pages);
        assertThat(chunks).hasSize(3);
        assertThat(chunks.subList(1, 3)).extracting(c -> pages.get(c.id())).containsExactly(List.of(1), List.of(2));
        assertThat(chunks.subList(1, 3)).extracting(ChunkItem::parentId).containsOnly(chunks.getFirst().id());
        assertThat(Chunker.chunkBlocks(doc, blocks, options, chunks, new HashMap<>())).isEqualTo(chunks);
        assertThat(Chunker.chunkDiff(chunks, chunks).changed()).isEmpty();
    }

    @Test void policyPreservesClauseNumberAndCombinesShortClauses() {
        var doc = Phase2Fixtures.document(PipelineType.POLICY_CLAUSE);
        var chunks = Chunker.chunkBlocks(doc, List.of(block("c", "第一条 应查验。\n第二条 应签字。\n补充要求。", 1)),
                null, List.of(), new HashMap<>());
        assertThat(chunks).singleElement().satisfies(chunk -> {
            assertThat(chunk.meta().clauseNo()).isEqualTo("第一条");
            assertThat(chunk.content()).isEqualTo("第一条 应查验。\n第二条 应签字。\n补充要求。");
        });
    }

    @Test void tableRowsForwardFillAndScanKeepsPositionlessPages() {
        var table = OfficeAndTextParsers.tableBlock("t", List.of(List.of("项目", "值"),
                List.of("A", "1"), List.of("", "2")), List.of());
        var chunks = Chunker.chunkBlocks(Phase2Fixtures.document(PipelineType.TABLE_KV), List.of(table), null, List.of(), null);
        assertThat(chunks).extracting(ChunkItem::contentForEmbed).containsExactly("项目：A；值：1", "项目：A；值：2");
        Map<String, List<Integer>> pages = new HashMap<>();
        var scan = Chunker.chunkBlocks(Phase2Fixtures.document(PipelineType.SCAN_OCR),
                List.of(block("scan", "A scanned page", 3)), null, List.of(), pages).getFirst();
        assertThat(scan.needsReview()).isTrue();
        assertThat(scan.positions()).isEmpty();
        assertThat(pages.get(scan.id())).containsExactly(3);
    }

    @Test void preservesEveryCellInIrregularCsvWithReviewFlag() {
        var rows = OfficeAndTextParsers.parseCsv("Name,Value\nAlpha,Ten,Extra\nBeta");
        var table = OfficeAndTextParsers.tableBlock("csv", rows, List.of());
        var chunks = Chunker.chunkBlocks(Phase2Fixtures.document(PipelineType.TABLE_KV), List.of(table), null, List.of(), null);
        String markdown = "| Name | Value |\n| --- | --- |\n| Alpha | Ten | Extra |\n| Beta |";

        assertThat(chunks).singleElement().satisfies(chunk -> {
            assertThat(chunk.needsReview()).isTrue();
            assertThat(chunk.content()).isEqualTo(markdown);
            assertThat(chunk.contentForEmbed()).isEqualTo(markdown);
            assertThat(chunk.meta().tableHtml()).isEqualTo("<table><tr><th>Name</th><th>Value</th></tr>"
                    + "<tr><td>Alpha</td><td>Ten</td><td>Extra</td></tr><tr><td>Beta</td></tr></table>");
        });
    }

    private static ParsedBlock block(String id, String text, int page) {
        return ParsedBlock.text(id, text, List.of("Section")).onPage(page, false);
    }
}
