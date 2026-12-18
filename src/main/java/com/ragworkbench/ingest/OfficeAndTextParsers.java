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

    private static final com.ibm.icu.text.Transliterator HAN_TO_LATIN =
            com.ibm.icu.text.Transliterator.getInstance("Han-Latin; NFD; [:Nonspacing Mark:] Remove; NFC");
    private static final java.util.Set<String> FAQ_Q_HEADERS = java.util.Set.of("问题", "问", "q", "question", "faq", "提问", "常见问");
    private static final java.util.Set<String> FAQ_A_HEADERS = java.util.Set.of("答案", "答", "a", "answer", "回复", "解答", "回答");

    public static List<ParsedBlock> parseXlsx(byte[] bytes) {
        return parseXlsx(bytes, null);
    }

    public static List<ParsedBlock> parseXlsx(byte[] bytes, com.ragworkbench.contract.ParseRequest options) {
        String mode = options == null || options.xlsxMode() == null ? "kv" : options.xlsxMode().strip().toLowerCase(Locale.ROOT);
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var format = new DataFormatter(Locale.ROOT);
            var evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            var blocks = new ArrayList<ParsedBlock>();
            for (Sheet sheet : workbook) {
                var rows = sheetRows(sheet, format, evaluator);
                String sheetName = sheet.getSheetName();
                if ("faq".equals(mode)) {
                    blocks.addAll(parseXlsxFaqSheet(sheetName, rows, options));
                } else if ("row_json".equals(mode)) {
                    int groupSize = options != null && options.xlsxRowsPerChunk() != null && options.xlsxRowsPerChunk() > 0
                            ? options.xlsxRowsPerChunk() : 1;
                    blocks.addAll(parseXlsxRowJsonSheet(sheetName, rows, groupSize));
                } else {
                    blocks.add(tableBlock("xlsx-" + blocks.size(), rows, List.of(sheetName)));
                }
            }
            return List.copyOf(blocks);
        } catch (IOException | RuntimeException e) {
            if (e instanceof RagException re) throw re;
            throw new RagException("INVALID_XLSX", "XLSX 工作表无法读取。");
        }
    }

    private static List<ParsedBlock> parseXlsxFaqSheet(String sheetName, List<List<String>> rows,
                                                       com.ragworkbench.contract.ParseRequest options) {
        if (rows.size() < 2) return List.of();
        var header = rows.getFirst();
        String explicitQ = options == null ? null : options.xlsxQuestionCol();
        String explicitA = options == null ? null : options.xlsxAnswerCol();
        int qIdx = findColumn(header, explicitQ, FAQ_Q_HEADERS, 0);
        int aIdx = findColumn(header, explicitA, FAQ_A_HEADERS, header.size() > 1 ? 1 : -1);
        var out = new ArrayList<ParsedBlock>();
        for (int i = 1; i < rows.size(); i++) {
            var row = rows.get(i);
            String q = qIdx >= 0 && qIdx < row.size() ? row.get(qIdx).strip() : "";
            String a = aIdx >= 0 && aIdx < row.size() ? row.get(aIdx).strip() : "";
            if (q.isEmpty() && a.isEmpty()) continue;
            boolean needsReview = a.isEmpty();
            String content = "问：" + q + "\n答：" + (a.isEmpty() ? "（待补充）" : a);
            var keyMap = new java.util.LinkedHashMap<String, String>();
            keyMap.put("question", qIdx >= 0 && qIdx < header.size() ? header.get(qIdx) : "col_1");
            if (aIdx >= 0 && aIdx < header.size()) keyMap.put("answer", header.get(aIdx));
            var meta = new ChunkMeta("excel-faq", null, null, 1, null, null, null, null, null, null,
                    null, null, null, sheetName, i + 1, i + 1, java.util.Map.copyOf(keyMap));
            out.add(new ParsedBlock("xlsx-faq-" + sheetName + "-" + (i + 1), ChunkKind.TEXT, content,
                    null, List.of(sheetName), null, null, null, null, needsReview, meta));
        }
        return out;
    }

    private static List<ParsedBlock> parseXlsxRowJsonSheet(String sheetName, List<List<String>> rows, int rowsPerChunk) {
        if (rows.size() < 2) return List.of();
        var header = rows.getFirst();
        var keys = new ArrayList<String>(header.size());
        var seen = new java.util.HashMap<String, Integer>();
        var keyMap = new java.util.LinkedHashMap<String, String>();
        for (int c = 0; c < header.size(); c++) {
            String rawHeader = header.get(c) == null ? "" : header.get(c).strip();
            String base = rawHeader.isEmpty() ? "col_" + (c + 1) : toPinyinSnakeKey(rawHeader, c + 1);
            int count = seen.merge(base, 1, Integer::sum);
            String finalKey = count == 1 ? base : base + "_" + count;
            keys.add(finalKey);
            keyMap.put(finalKey, rawHeader.isEmpty() ? "col_" + (c + 1) : rawHeader);
        }
        var dataRows = rows.subList(1, rows.size());
        var out = new ArrayList<ParsedBlock>();
        for (int start = 0; start < dataRows.size(); start += rowsPerChunk) {
            int end = Math.min(dataRows.size(), start + rowsPerChunk);
            var jsonList = new ArrayList<java.util.Map<String, String>>();
            for (int r = start; r < end; r++) {
                var row = dataRows.get(r);
                var obj = new java.util.LinkedHashMap<String, String>();
                for (int c = 0; c < keys.size(); c++) {
                    obj.put(keys.get(c), c < row.size() ? row.get(c).strip() : "");
                }
                jsonList.add(obj);
            }
            String text = jsonList.size() == 1
                    ? com.ragworkbench.provider.ProviderHttp.json(jsonList.getFirst())
                    : com.ragworkbench.provider.ProviderHttp.json(jsonList);
            var meta = new ChunkMeta("excel-row-json", null, null, jsonList.size(), null, null, null, null, null, null,
                    null, null, null, sheetName, start + 2, end + 1, java.util.Map.copyOf(keyMap));
            out.add(new ParsedBlock("xlsx-json-" + sheetName + "-" + (start + 2), ChunkKind.TEXT, text,
                    null, List.of(sheetName), null, null, null, null, false, meta));
        }
        return out;
    }

    public static String toPinyinSnakeKey(String header, int fallbackIndex) {
        if (header == null || header.isBlank()) return "col_" + fallbackIndex;
        String latin = HAN_TO_LATIN.transliterate(header).toLowerCase(Locale.ROOT);
        String slug = latin.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (slug.isEmpty()) return "col_" + fallbackIndex;
        if (Character.isDigit(slug.charAt(0))) slug = "col_" + slug;
        return slug;
    }

    private static int findColumn(List<String> header, String explicit, java.util.Set<String> defaults, int fallback) {
        if (explicit != null && !explicit.isBlank()) {
            String target = explicit.strip().toLowerCase(Locale.ROOT);
            for (int i = 0; i < header.size(); i++) {
                if (header.get(i).strip().toLowerCase(Locale.ROOT).equals(target)) return i;
            }
        }
        for (int i = 0; i < header.size(); i++) {
            String norm = header.get(i).strip().toLowerCase(Locale.ROOT);
            if (defaults.contains(norm)) return i;
        }
        return fallback < header.size() ? fallback : -1;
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
