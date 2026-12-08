package com.ragworkbench.ingest;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.error.RagException;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class OfficeAndTextParsers {
    private static final Pattern HEADING = Pattern.compile("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*#*$");
    private static final Pattern FENCE = Pattern.compile("^\\s*\\x60{3}");
    private static final Pattern SEPARATOR = Pattern.compile("^\\s*\\|?\\s*:?-{3,}");
    private static final Pattern OFFICE_HEADING = Pattern.compile("(?i)(?:Heading|标题)\\s*([1-9])");
    private static final Pattern HTML_ROW = Pattern.compile("(?is)<tr\\b[^>]*>(.*?)</tr>");
    private static final Pattern HTML_CELL = Pattern.compile("(?is)<t[dh]\\b[^>]*>(.*?)</t[dh]>");

    private OfficeAndTextParsers() {}

    public static List<ParsedBlock> parseMarkdown(String text, String prefix) {
        var blocks = new ArrayList<ParsedBlock>();
        var path = new ArrayList<String>();
        var paragraph = new ArrayList<String>();
        boolean fenced = false;
        String[] lines = stripBom(text).split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (FENCE.matcher(line).find()) {
                fenced = !fenced;
                paragraph.add(line);
                continue;
            }
            if (fenced) {
                paragraph.add(line);
                continue;
            }
            var match = HEADING.matcher(line);
            if (match.matches()) {
                flushParagraph(blocks, prefix, path, paragraph);
                setHeading(path, match.group(1).length(), match.group(2));
            } else if (line.isBlank()) {
                flushParagraph(blocks, prefix, path, paragraph);
            } else if (line.contains("|") && i + 1 < lines.length && SEPARATOR.matcher(lines[i + 1]).find()) {
                flushParagraph(blocks, prefix, path, paragraph);
                var rows = new ArrayList<List<String>>();
                rows.add(pipeCells(line));
                i++;
                while (i + 1 < lines.length && lines[i + 1].contains("|")) rows.add(pipeCells(lines[++i]));
                blocks.add(tableBlock(prefix + "-" + blocks.size(), rows, headings(path)));
            } else {
                paragraph.add(line);
            }
        }
        flushParagraph(blocks, prefix, path, paragraph);
        if (blocks.isEmpty() && !path.isEmpty()) {
            blocks.add(ParsedBlock.text(prefix + "-0", String.join(" / ", headings(path)), List.of()));
        }
        return List.copyOf(blocks);
    }

    private static void flushParagraph(List<ParsedBlock> blocks, String prefix, List<String> path, List<String> paragraph) {
        if (paragraph.isEmpty()) return;
        blocks.add(ParsedBlock.text(prefix + "-" + blocks.size(), String.join("\n", paragraph), headings(path)));
        paragraph.clear();
    }

    private static List<String> pipeCells(String line) {
        String trimmed = line.strip().replaceFirst("^\\|", "").replaceFirst("(?<!\\\\)\\|$", "");
        return Arrays.stream(trimmed.split("(?<!\\\\)\\|", -1)).map(cell -> cell.strip().replace("\\|", "|")).toList();
    }

    public static List<List<String>> parseCsv(String text) {
        text = stripBom(text);
        var rows = new ArrayList<List<String>>();
        var row = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (quoted || field.isEmpty()) {
                    quoted = !quoted;
                } else field.append(c);
            } else if (!quoted && (c == ',' || c == '\n' || c == '\r')) {
                row.add(field.toString());
                field.setLength(0);
                if (c != ',') {
                    if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                    if (row.stream().anyMatch(cell -> !cell.isEmpty())) rows.add(List.copyOf(row));
                    row.clear();
                }
            } else field.append(c);
        }
        if (quoted) throw new RagException("INVALID_CSV", "CSV 包含未闭合的引号。");
        if (!field.isEmpty() || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(List.copyOf(row));
        }
        return List.copyOf(rows);
    }

    public static List<ParsedBlock> parseDocx(byte[] bytes) {
        try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            var blocks = new ArrayList<ParsedBlock>();
            var path = new ArrayList<String>();
            for (var element : doc.getBodyElements()) {
                String id = "docx-" + blocks.size();
                if (element instanceof XWPFParagraph paragraph) {
                    String text = paragraph.getText().strip();
                    if (text.isEmpty()) continue;
                    int level = headingLevel(doc, paragraph);
                    if (level > 0) setHeading(path, level, text);
                    else blocks.add(ParsedBlock.text(id, text, headings(path)));
                } else if (element instanceof XWPFTable table) {
                    var rows = table.getRows().stream().map(row -> row.getTableCells().stream()
                            .map(cell -> cell.getText().strip()).toList()).toList();
                    blocks.add(tableBlock(id, rows, headings(path)));
                }
            }
            return List.copyOf(blocks);
        } catch (IOException | RuntimeException e) {
            throw new RagException("INVALID_DOCX", "DOCX 正文无法读取。");
        }
    }

    private static int headingLevel(XWPFDocument doc, XWPFParagraph p) {
        String id = p.getStyle();
        int level = headingStyle(id);
        if (level > 0) return level;
        var props = p.getCTP().getPPr();
        if (props != null && props.isSetOutlineLvl()) {
            int outline = props.getOutlineLvl().getVal().intValue();
            if (outline >= 0 && outline <= 8) return outline + 1;
        }
        if (id == null || doc.getStyles() == null) return 0;
        var style = doc.getStyles().getStyle(id);
        if (style == null) return 0;
        level = headingStyle(style.getName());
        if (level > 0) return level;
        var styleProps = style.getCTStyle().getPPr();
        if (styleProps == null || !styleProps.isSetOutlineLvl()) return 0;
        int outline = styleProps.getOutlineLvl().getVal().intValue();
        return outline >= 0 && outline <= 8 ? outline + 1 : 0;
    }

    private static int headingStyle(String name) {
        if (name == null) return 0;
        var matcher = OFFICE_HEADING.matcher(name);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    public static List<ParsedBlock> parseXlsx(byte[] bytes) {
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var format = new DataFormatter(Locale.ROOT);
            var evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            var blocks = new ArrayList<ParsedBlock>();
            for (Sheet sheet : workbook) {
                blocks.add(tableBlock("xlsx-" + blocks.size(), sheetRows(sheet, format, evaluator), List.of(sheet.getSheetName())));
            }
            return List.copyOf(blocks);
        } catch (IOException | RuntimeException e) {
            throw new RagException("INVALID_XLSX", "XLSX 工作表无法读取。");
        }
    }

    private record FilledRegion(int firstRow, int lastRow, int firstColumn, int lastColumn, String value) {}

    private static List<List<String>> sheetRows(Sheet sheet, DataFormatter format, FormulaEvaluator evaluator) {
        int columns = 0, lastRow = sheet.getLastRowNum();
        for (Row row : sheet) columns = Math.max(columns, row.getLastCellNum());
        var fills = new ArrayList<FilledRegion>();
        for (var region : sheet.getMergedRegions()) {
            String value = cell(sheet.getRow(region.getFirstRow()), region.getFirstColumn(), format, evaluator);
            columns = Math.max(columns, region.getLastColumn() + 1);
            if (value.isBlank()) continue;
            lastRow = Math.max(lastRow, region.getLastRow());
            fills.add(new FilledRegion(region.getFirstRow(), region.getLastRow(), region.getFirstColumn(),
                    region.getLastColumn(), value));
        }
        fills.sort(java.util.Comparator.comparingInt(FilledRegion::firstRow));
        var active = new ArrayList<FilledRegion>();
        var rows = new ArrayList<List<String>>();
        int nextFill = 0;
        for (int i = Math.max(0, sheet.getFirstRowNum()); i <= lastRow; i++) {
            int rowIndex = i;
            active.removeIf(fill -> fill.lastRow() < rowIndex);
            while (nextFill < fills.size() && fills.get(nextFill).firstRow() <= i) active.add(fills.get(nextFill++));
            Row source = sheet.getRow(i);
            if (source == null && active.isEmpty()) continue;
            String[] row = new String[columns];
            Arrays.fill(row, "");
            if (source != null) {
                for (var cell : source) row[cell.getColumnIndex()] = format.formatCellValue(cell, evaluator);
            }
            for (var fill : active) Arrays.fill(row, fill.firstColumn(), fill.lastColumn() + 1, fill.value());
            if (Arrays.stream(row).anyMatch(value -> !value.isBlank())) rows.add(List.of(row));
        }
        return rows;
    }

    private static String cell(Row row, int column, DataFormatter format, FormulaEvaluator evaluator) {
        return row == null ? "" : format.formatCellValue(row.getCell(column), evaluator);
    }

    static List<List<String>> cellsFromHtml(String html) {
        if (html == null) return List.of();
        return HTML_ROW.matcher(html).results().map(row -> HTML_CELL.matcher(row.group(1)).results()
                .map(cell -> HtmlUtils.htmlUnescape(cell.group(1).replaceAll("<[^>]*>", "")).replace('\u00a0', ' ').strip())
                .toList()).toList();
    }

    static ParsedBlock tableBlock(String id, List<List<String>> rows, List<String> headings) {
        var meta = new ChunkMeta(null, null, null, rows.size(), null, null, TableMerger.tableHtml(rows), null, null, null);
        return new ParsedBlock(id, ChunkKind.TABLE, TableMerger.markdownTable(rows), null,
                headings, null, null, rows, null, false, meta);
    }

    static void setHeading(List<String> path, int level, String text) {
        while (path.size() >= level) path.removeLast();
        while (path.size() < level - 1) path.add("");
        path.add(text);
    }

    static List<String> headings(List<String> path) {
        return path.stream().filter(s -> !s.isEmpty()).toList();
    }

    private static String stripBom(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }
}
