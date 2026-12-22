package com.ragworkbench.ingest.pdf;

import com.ragworkbench.contract.ChunkKind;
import com.ragworkbench.contract.ChunkMeta;
import com.ragworkbench.contract.ChunkPosition;
import com.ragworkbench.ingest.ParsedBlock;
import com.ragworkbench.ingest.PdfBoxParser;
import com.ragworkbench.ingest.TableMerger;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * General-purpose native PDF bordered table extractor built directly on PDFBox vector graphics
 * ({@link PDFGraphicsStreamEngine}) and glyph geometry in top-left {@code pdf_points} viewport coordinates.
 *
 * <p>Design goals:
 * <ul>
 *   <li>Domain-agnostic geometry: detects stroked horizontal/vertical grid lines and thin filled rule bars,
 *       clusters intersecting line segments into connected components, and reconstructs rectangular logical
 *       cells (including {@code colspan} and {@code rowspan}) via wall-bounded flood-fill.</li>
 *   <li>Strong confidence protection: requires closed/semi-closed grid perimeter, minimum 2x2 grid with
 *       {@code >= 4} logical cells, rectangular cell topology, non-empty multi-row/multi-column text occupancy,
 *       non-blank header row, and non-garbled text so decorative rules, page borders, diagrams, and empty form
 *       input boxes are rejected rather than misclassified as tables.</li>
 *   <li>Zero regression on non-table pages: when no candidate passes confidence gates, zero glyphs are consumed
 *       and {@link PdfBoxParser} produces identical output to plain text stripping.</li>
 * </ul>
 */
public final class PdfNativeTableExtractor {
    private static final double AXIS_TOL_PT = 1.2;
    private static final double MIN_STROKE_SEG_PT = 4.0;
    private static final double THIN_RULE_MAX_THICKNESS_PT = 3.5;
    private static final double THIN_H_MIN_LEN_PT = 8.0;
    private static final double THIN_V_MIN_LEN_PT = 6.0;
    private static final double SNAP_TOL_PT = 2.0;
    private static final double MERGE_GAP_PT = 2.5;
    private static final double INTERSECT_TOL_PT = 3.0;
    private static final double GRID_CLUSTER_TOL_PT = 4.0;
    private static final double WALL_COVERAGE_RATIO = 0.60;
    private static final double MIN_OUTER_WALL_RATIO = 0.70;
    private static final double MIN_TOP_BOTTOM_WALL_RATIO = 0.50;
    private static final double MIN_CELL_FILL_RATIO = 0.20;
    private static final int MIN_NON_EMPTY_CELLS = 4;
    private static final int MIN_MEANINGFUL_CHARS = 6;
    private static final double GLYPH_ASSIGN_PAD_PT = 1.5;

    /**
     * Hard per-page complexity guards to prevent CPU/memory runaway on vector-heavy pages
     * (e.g. CAD drawings, dense charts, hatched artwork). When any guard trips, table extraction
     * aborts cleanly for that page and returns {@link ExtractionResult#EMPTY} so {@link PdfBoxParser}
     * falls back losslessly to native text without swallowing any glyphs.
     */
    public record ComplexityLimits(
            int maxPathOpsPerPage,
            int maxActivePathPoints,
            int maxRawSegmentsPerPage,
            int maxNormalizedSegmentsPerPage,
            int maxIntersectionChecksPerPage,
            int maxIntersectionEdgesPerPage,
            int maxComponentsPerPage,
            int maxGridRows,
            int maxGridCols,
            int maxGridCellsPerComponent,
            int maxTotalGridCellsPerPage
    ) {
        public static final ComplexityLimits DEFAULT = new ComplexityLimits(
                65_536,
                16_384,
                16_000,
                2_000,
                250_000,
                40_000,
                64,
                200,
                64,
                4_000,
                8_000
        );
    }

    private static final class PageComplexityExceededException extends RuntimeException {
        PageComplexityExceededException(String message) {
            super(message, null, false, false);
        }
    }

    private PdfNativeTableExtractor() {}

    public record PositionedGlyph(int index, String text, double left, double right, double top, double bottom,
                                  int orientation, double baseline, double start, double end, double height) {
        double centerX() { return (left + right) * 0.5; }
        double centerY() { return (top + bottom) * 0.5; }
    }

    public record ExtractionResult(List<ParsedBlock> tableBlocks, Set<Integer> consumedGlyphIndices) {
        public static final ExtractionResult EMPTY = new ExtractionResult(List.of(), Set.of());
    }

    private record HSeg(double y, double x1, double x2) {
        double length() { return x2 - x1; }
    }

    private record VSeg(double x, double y1, double y2) {
        double length() { return y2 - y1; }
    }

    private record LogicalCell(int r0, int c0, int r1, int c1,
                               double left, double right, double top, double bottom) {
        int rowSpan() { return r1 - r0 + 1; }
        int colSpan() { return c1 - c0 + 1; }
        boolean contains(double x, double y, double pad) {
            return x >= left - pad && x <= right + pad && y >= top - pad && y <= bottom + pad;
        }
    }

    private record CandidateTable(double left, double right, double top, double bottom,
                                  List<List<String>> rows, String html, boolean hasColSpan,
                                  boolean hasRowSpan, int nonEmptyCells, double fillRatio,
                                  double charHeight, Set<Integer> glyphIndices) {
        double area() { return Math.max(0.0, right - left) * Math.max(0.0, bottom - top); }
    }

    public static ExtractionResult extract(PDPage page, int pageNumber, List<Double> pageSize,
                                           List<PositionedGlyph> glyphs) {
        return extract(page, pageNumber, pageSize, glyphs, ComplexityLimits.DEFAULT);
    }

    public static ExtractionResult extract(PDPage page, int pageNumber, List<Double> pageSize,
                                           List<PositionedGlyph> glyphs, ComplexityLimits limits) {
        if (page == null || glyphs == null || glyphs.isEmpty() || pageSize == null || pageSize.size() != 2) {
            return ExtractionResult.EMPTY;
        }
        ComplexityLimits effectiveLimits = limits == null ? ComplexityLimits.DEFAULT : limits;
        double pageW = pageSize.get(0);
        double pageH = pageSize.get(1);
        if (pageW <= 0 || pageH <= 0) return ExtractionResult.EMPTY;

        try {
            GridLineCollector collector = new GridLineCollector(page, effectiveLimits);
            collector.collect();

            List<HSeg> hSegs = normalizeHorizontal(collector.rawH, pageW, pageH);
            List<VSeg> vSegs = normalizeVertical(collector.rawV, pageW, pageH);
            if (hSegs.size() < 3 || vSegs.size() < 3) {
                return ExtractionResult.EMPTY;
            }
            if (hSegs.size() + vSegs.size() > effectiveLimits.maxNormalizedSegmentsPerPage()) {
                throw new PageComplexityExceededException("Normalized segment limit exceeded");
            }

            List<Component> components = connectedComponents(hSegs, vSegs, effectiveLimits);
            if (components.isEmpty()) return ExtractionResult.EMPTY;

            var candidates = new ArrayList<CandidateTable>();
            long pageGridCells = 0L;
            for (Component comp : components) {
                CandidateBuild build = buildCandidate(comp, glyphs, effectiveLimits, pageGridCells);
                pageGridCells = build.pageGridCells();
                if (build.candidate() != null) {
                    candidates.add(build.candidate());
                }
            }
            if (candidates.isEmpty()) return ExtractionResult.EMPTY;

            List<CandidateTable> accepted = deduplicateOverlapping(candidates);
            accepted.sort(Comparator.comparingDouble(CandidateTable::top).thenComparingDouble(CandidateTable::left));

            var blocks = new ArrayList<ParsedBlock>(accepted.size());
            var consumed = new HashSet<Integer>();
            for (int i = 0; i < accepted.size(); i++) {
                CandidateTable t = accepted.get(i);
                consumed.addAll(t.glyphIndices());
                var position = new ChunkPosition(pageNumber, List.of(t.left(), t.right(), t.top(), t.bottom()), pageSize);
                String markdown = TableMerger.markdownTable(t.rows());
                // Flag complex horizontal-colspan tables for optional review because flat Markdown cannot express colspan.
                boolean needsReview = t.hasColSpan();
                var meta = new ChunkMeta(PdfBoxParser.ROUTE, null, null, t.rows().size(), null, null, t.html(),
                        null, null, null, null, null, null, null, 1, t.rows().size());
                blocks.add(new ParsedBlock("p" + pageNumber + "-table" + i, ChunkKind.TABLE, markdown,
                        List.of(position), List.of(), pageNumber, t.charHeight(), t.rows(), null, needsReview, meta));
            }
            return new ExtractionResult(List.copyOf(blocks), Set.copyOf(consumed));
        } catch (PageComplexityExceededException e) {
            return ExtractionResult.EMPTY;
        } catch (IOException | RuntimeException e) {
            return ExtractionResult.EMPTY;
        }
    }

    private record CandidateBuild(CandidateTable candidate, long pageGridCells) {}

    private static CandidateBuild buildCandidate(Component comp, List<PositionedGlyph> glyphs,
                                                 ComplexityLimits limits, long pageGridCellsSoFar) {
        if (comp.hSegs.size() < 3 || comp.vSegs.size() < 3) return new CandidateBuild(null, pageGridCellsSoFar);

        double[] ys = clusterCoordinates(comp.hSegs.stream().mapToDouble(HSeg::y).toArray(), GRID_CLUSTER_TOL_PT);
        double[] xs = clusterCoordinates(comp.vSegs.stream().mapToDouble(VSeg::x).toArray(), GRID_CLUSTER_TOL_PT);
        int R = ys.length - 1;
        int C = xs.length - 1;
        if (R < 2 || C < 2) return new CandidateBuild(null, pageGridCellsSoFar);
        long gridCells = (long) R * C;
        long updatedPageGridCells = pageGridCellsSoFar + gridCells;
        if (R > limits.maxGridRows()
                || C > limits.maxGridCols()
                || gridCells > limits.maxGridCellsPerComponent()
                || updatedPageGridCells > limits.maxTotalGridCellsPerPage()) {
            throw new PageComplexityExceededException("Grid complexity limit exceeded: " + R + "x" + C);
        }

        double tableLeft = xs[0], tableRight = xs[C], tableTop = ys[0], tableBottom = ys[R];
        if (tableRight - tableLeft < 24.0 || tableBottom - tableTop < 16.0) {
            return new CandidateBuild(null, updatedPageGridCells);
        }

        // Compute horizontal and vertical wall presence on the atomic grid with per-row/per-col segment pre-filtering.
        boolean[][] hWall = new boolean[R + 1][C];
        var rowSegs = new ArrayList<HSeg>();
        for (int r = 0; r <= R; r++) {
            double y = ys[r];
            rowSegs.clear();
            for (HSeg s : comp.hSegs) {
                if (Math.abs(s.y() - y) <= INTERSECT_TOL_PT) rowSegs.add(s);
            }
            if (rowSegs.isEmpty()) continue;
            for (int c = 0; c < C; c++) {
                hWall[r][c] = hasHorizontalWall(rowSegs, xs[c], xs[c + 1]);
            }
        }
        boolean[][] vWall = new boolean[R][C + 1];
        var colSegs = new ArrayList<VSeg>();
        for (int c = 0; c <= C; c++) {
            double x = xs[c];
            colSegs.clear();
            for (VSeg s : comp.vSegs) {
                if (Math.abs(s.x() - x) <= INTERSECT_TOL_PT) colSegs.add(s);
            }
            if (colSegs.isEmpty()) continue;
            for (int r = 0; r < R; r++) {
                vWall[r][c] = hasVerticalWall(colSegs, ys[r], ys[r + 1]);
            }
        }

        // Confidence check 1: outer perimeter wall integrity (rejects open axes, brackets, stray lines).
        int topWalls = 0, botWalls = 0, leftWalls = 0, rightWalls = 0;
        for (int c = 0; c < C; c++) {
            if (hWall[0][c]) topWalls++;
            if (hWall[R][c]) botWalls++;
        }
        for (int r = 0; r < R; r++) {
            if (vWall[r][0]) leftWalls++;
            if (vWall[r][C]) rightWalls++;
        }
        double topCov = (double) topWalls / C;
        double botCov = (double) botWalls / C;
        double outerWallRatio = (double) (topWalls + botWalls + leftWalls + rightWalls) / (2 * C + 2 * R);
        if (outerWallRatio < MIN_OUTER_WALL_RATIO || topCov < MIN_TOP_BOTTOM_WALL_RATIO || botCov < MIN_TOP_BOTTOM_WALL_RATIO) {
            return new CandidateBuild(null, updatedPageGridCells);
        }

        // Reconstruct logical cells via flood-fill across missing internal walls.
        boolean[][] visited = new boolean[R][C];
        int[][] cellIdAt = new int[R][C];
        var logicalCells = new ArrayList<LogicalCell>();
        for (int r = 0; r < R; r++) {
            for (int c = 0; c < C; c++) {
                if (visited[r][c]) continue;
                int cellId = logicalCells.size();
                int minR = r, maxR = r, minC = c, maxC = c, count = 0;
                var queue = new ArrayDeque<int[]>();
                visited[r][c] = true;
                queue.add(new int[]{r, c});
                while (!queue.isEmpty()) {
                    int[] cur = queue.poll();
                    int cr = cur[0], cc = cur[1];
                    cellIdAt[cr][cc] = cellId;
                    count++;
                    minR = Math.min(minR, cr);
                    maxR = Math.max(maxR, cr);
                    minC = Math.min(minC, cc);
                    maxC = Math.max(maxC, cc);
                    if (cc + 1 < C && !visited[cr][cc + 1] && !vWall[cr][cc + 1]) {
                        visited[cr][cc + 1] = true;
                        queue.add(new int[]{cr, cc + 1});
                    }
                    if (cc - 1 >= 0 && !visited[cr][cc - 1] && !vWall[cr][cc]) {
                        visited[cr][cc - 1] = true;
                        queue.add(new int[]{cr, cc - 1});
                    }
                    if (cr + 1 < R && !visited[cr + 1][cc] && !hWall[cr + 1][cc]) {
                        visited[cr + 1][cc] = true;
                        queue.add(new int[]{cr + 1, cc});
                    }
                    if (cr - 1 >= 0 && !visited[cr - 1][cc] && !hWall[cr][cc]) {
                        visited[cr - 1][cc] = true;
                        queue.add(new int[]{cr - 1, cc});
                    }
                }
                // Confidence check 2: reject non-rectangular (L-shaped) connected regions typical of diagrams/charts.
                if (count != (maxR - minR + 1) * (maxC - minC + 1)) {
                    return new CandidateBuild(null, updatedPageGridCells);
                }
                logicalCells.add(new LogicalCell(minR, minC, maxR, maxC,
                        xs[minC], xs[maxC + 1], ys[minR], ys[maxR + 1]));
            }
        }
        if (logicalCells.size() < 4) return new CandidateBuild(null, updatedPageGridCells);

        // Assign glyphs inside the table bbox to their enclosing logical cell in O(log R + log C).
        @SuppressWarnings("unchecked")
        List<PositionedGlyph>[] cellGlyphs = new List[logicalCells.size()];
        for (int i = 0; i < logicalCells.size(); i++) cellGlyphs[i] = new ArrayList<>();
        var consumedIndices = new HashSet<Integer>();
        double heightSum = 0.0;
        int heightCount = 0;

        for (PositionedGlyph g : glyphs) {
            double cx = g.centerX();
            double cy = g.centerY();
            if (cx < tableLeft - GLYPH_ASSIGN_PAD_PT || cx > tableRight + GLYPH_ASSIGN_PAD_PT
                    || cy < tableTop - GLYPH_ASSIGN_PAD_PT || cy > tableBottom + GLYPH_ASSIGN_PAD_PT) {
                continue;
            }
            int matchedCell = findCellForPoint(xs, ys, cellIdAt, logicalCells, cx, cy);
            if (matchedCell >= 0) {
                cellGlyphs[matchedCell].add(g);
                consumedIndices.add(g.index());
                heightSum += g.height();
                heightCount++;
            }
        }
        if (consumedIndices.isEmpty()) return new CandidateBuild(null, updatedPageGridCells);

        // Build R x C matrix and collect text occupancy statistics.
        String[][] matrix = new String[R][C];
        for (String[] row : matrix) Arrays.fill(row, "");
        LogicalCell[][] anchorAt = new LogicalCell[R][C];
        String[][] textAt = new String[R][C];

        int nonEmptyCells = 0;
        var nonEmptyRowSet = new HashSet<Integer>();
        var nonEmptyColSet = new HashSet<Integer>();
        long meaningfulChars = 0;
        long totalNonWs = 0;
        long garbledChars = 0;
        boolean hasColSpan = false;
        boolean hasRowSpan = false;

        for (int i = 0; i < logicalCells.size(); i++) {
            LogicalCell cell = logicalCells.get(i);
            if (cell.colSpan() > 1) hasColSpan = true;
            if (cell.rowSpan() > 1) hasRowSpan = true;
            String cellText = reconstructCellText(cellGlyphs[i]);
            matrix[cell.r0()][cell.c0()] = cellText;
            anchorAt[cell.r0()][cell.c0()] = cell;
            textAt[cell.r0()][cell.c0()] = cellText;
            if (!cellText.isBlank()) {
                nonEmptyCells++;
                nonEmptyRowSet.add(cell.r0());
                nonEmptyColSet.add(cell.c0());
                for (int p = 0; p < cellText.length(); ) {
                    int cp = cellText.codePointAt(p);
                    p += Character.charCount(cp);
                    boolean bad = isBadGlyph(cp);
                    if (Character.isWhitespace(cp) && !bad) continue;
                    totalNonWs++;
                    if (bad) garbledChars++;
                    else if (Character.isLetterOrDigit(cp)) meaningfulChars++;
                }
            }
        }

        // Confidence check 3: text occupancy, multi-row/multi-column population, non-blank header, non-garbled.
        double fillRatio = (double) nonEmptyCells / logicalCells.size();
        if (nonEmptyCells < MIN_NON_EMPTY_CELLS
                || nonEmptyRowSet.size() < 2
                || nonEmptyColSet.size() < 2
                || fillRatio < MIN_CELL_FILL_RATIO
                || meaningfulChars < MIN_MEANINGFUL_CHARS) {
            return new CandidateBuild(null, updatedPageGridCells);
        }
        if (totalNonWs > 0 && (double) garbledChars / totalNonWs > 0.30) {
            return new CandidateBuild(null, updatedPageGridCells);
        }
        boolean headerHasContent = false;
        for (int c = 0; c < C; c++) {
            if (!matrix[0][c].isBlank()) {
                headerHasContent = true;
                break;
            }
        }
        if (!headerHasContent) return new CandidateBuild(null, updatedPageGridCells);

        var rows = new ArrayList<List<String>>(R);
        for (int r = 0; r < R; r++) {
            rows.add(List.of(matrix[r]));
        }
        String html = buildSpanAwareHtml(R, C, anchorAt, textAt);
        double avgHeight = heightCount == 0 ? 10.0 : heightSum / heightCount;
        var candidate = new CandidateTable(tableLeft, tableRight, tableTop, tableBottom,
                List.copyOf(rows), html, hasColSpan, hasRowSpan, nonEmptyCells, fillRatio, avgHeight, consumedIndices);
        return new CandidateBuild(candidate, updatedPageGridCells);
    }

    private static int findCellForPoint(double[] xs, double[] ys, int[][] cellIdAt,
                                        List<LogicalCell> cells, double x, double y) {
        int r = findBin(ys, y);
        int c = findBin(xs, x);
        int idx = cellIdAt[r][c];
        return cells.get(idx).contains(x, y, GLYPH_ASSIGN_PAD_PT) ? idx : -1;
    }

    private static int findBin(double[] edges, double v) {
        int n = edges.length - 1;
        if (v <= edges[0]) return 0;
        if (v >= edges[n]) return n - 1;
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (v <= edges[mid + 1]) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    private static String reconstructCellText(List<PositionedGlyph> glyphs) {
        if (glyphs == null || glyphs.isEmpty()) return "";
        var sorted = new ArrayList<>(glyphs);
        sorted.sort(Comparator.comparingInt(PositionedGlyph::orientation)
                .thenComparingDouble(PositionedGlyph::baseline)
                .thenComparingDouble(PositionedGlyph::start));

        var lines = new ArrayList<List<PositionedGlyph>>();
        List<PositionedGlyph> currentLine = null;
        PositionedGlyph anchor = null;
        for (var g : sorted) {
            if (anchor == null || g.orientation() != anchor.orientation()
                    || Math.abs(g.baseline() - anchor.baseline()) > 0.65 * Math.max(anchor.height(), g.height())) {
                currentLine = new ArrayList<>();
                lines.add(currentLine);
                anchor = g;
            }
            currentLine.add(g);
        }

        record LineText(double top, double left, String text) {}
        var built = new ArrayList<LineText>(lines.size());
        for (var line : lines) {
            line.sort(Comparator.comparingDouble(PositionedGlyph::start));
            var sb = new StringBuilder();
            PositionedGlyph prev = null;
            double minTop = Double.MAX_VALUE, minLeft = Double.MAX_VALUE;
            for (var g : line) {
                if (g.text().isBlank() && g.text().codePoints().noneMatch(PdfNativeTableExtractor::isBadGlyph)) {
                    if (!sb.isEmpty() && !Character.isWhitespace(sb.charAt(sb.length() - 1))) sb.append(' ');
                    continue;
                }
                if (prev != null && g.text().equals(prev.text())
                        && g.start() == prev.start() && g.baseline() == prev.baseline()) {
                    continue;
                }
                double gap = prev == null ? 0.0 : g.start() - prev.end();
                if (gap > 0.2 * g.height() && !sb.isEmpty() && !Character.isWhitespace(sb.charAt(sb.length() - 1))) {
                    sb.append(' ');
                }
                sb.append(g.text());
                minTop = Math.min(minTop, g.top());
                minLeft = Math.min(minLeft, g.left());
                prev = g;
            }
            String text = sb.toString().strip();
            if (!text.isEmpty()) built.add(new LineText(minTop, minLeft, text));
        }
        built.sort(Comparator.comparingDouble(LineText::top).thenComparingDouble(LineText::left));
        if (built.isEmpty()) return "";

        var joined = new StringBuilder();
        for (var lt : built) {
            if (joined.isEmpty()) {
                joined.append(lt.text());
                continue;
            }
            int lastCp = joined.codePointBefore(joined.length());
            int firstCp = lt.text().codePointAt(0);
            if (needsSpaceBetweenLines(lastCp, firstCp)) {
                joined.append(' ');
            }
            joined.append(lt.text());
        }
        return joined.toString().strip();
    }

    private static boolean needsSpaceBetweenLines(int leftCp, int rightCp) {
        if (Character.isWhitespace(leftCp) || Character.isWhitespace(rightCp)) return false;
        if (isCjkOrWidePunct(leftCp) || isCjkOrWidePunct(rightCp)) return false;
        if (leftCp == '-' || leftCp == '/' || leftCp == '(' || rightCp == ')' || rightCp == ',' || rightCp == '.') {
            return false;
        }
        return true;
    }

    private static boolean isCjkOrWidePunct(int cp) {
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        if (script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.HANGUL) {
            return true;
        }
        return (cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFFEF);
    }

    private static String buildSpanAwareHtml(int rows, int cols, LogicalCell[][] anchorAt, String[][] textAt) {
        var html = new StringBuilder("<table>");
        for (int r = 0; r < rows; r++) {
            String tag = r == 0 ? "th" : "td";
            html.append("<tr>");
            for (int c = 0; c < cols; c++) {
                LogicalCell cell = anchorAt[r][c];
                if (cell == null) continue;
                html.append('<').append(tag);
                if (cell.rowSpan() > 1) html.append(" rowspan=\"").append(cell.rowSpan()).append('"');
                if (cell.colSpan() > 1) html.append(" colspan=\"").append(cell.colSpan()).append('"');
                html.append('>');
                String val = textAt[r][c] == null ? "" : textAt[r][c];
                html.append(val.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"));
                html.append("</").append(tag).append('>');
            }
            html.append("</tr>");
        }
        return html.append("</table>").toString();
    }

    private static List<CandidateTable> deduplicateOverlapping(List<CandidateTable> candidates) {
        var sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingInt(CandidateTable::nonEmptyCells).reversed()
                .thenComparingDouble(CandidateTable::fillRatio).reversed());
        var kept = new ArrayList<CandidateTable>();
        for (CandidateTable cand : sorted) {
            boolean overlaps = false;
            for (CandidateTable existing : kept) {
                double ix = Math.max(0.0, Math.min(cand.right(), existing.right()) - Math.max(cand.left(), existing.left()));
                double iy = Math.max(0.0, Math.min(cand.bottom(), existing.bottom()) - Math.max(cand.top(), existing.top()));
                double inter = ix * iy;
                double minArea = Math.min(cand.area(), existing.area());
                if (minArea > 0 && inter / minArea > 0.50) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) kept.add(cand);
        }
        return kept;
    }

    private static boolean hasHorizontalWall(List<HSeg> rowSegs, double x1, double x2) {
        double span = x2 - x1;
        if (span <= 0) return false;
        var intervals = new ArrayList<double[]>();
        for (HSeg s : rowSegs) {
            double l = Math.max(x1, s.x1());
            double r = Math.min(x2, s.x2());
            if (r > l) intervals.add(new double[]{l, r});
        }
        return coveredLength(intervals) / span >= WALL_COVERAGE_RATIO;
    }

    private static boolean hasVerticalWall(List<VSeg> colSegs, double y1, double y2) {
        double span = y2 - y1;
        if (span <= 0) return false;
        var intervals = new ArrayList<double[]>();
        for (VSeg s : colSegs) {
            double t = Math.max(y1, s.y1());
            double b = Math.min(y2, s.y2());
            if (b > t) intervals.add(new double[]{t, b});
        }
        return coveredLength(intervals) / span >= WALL_COVERAGE_RATIO;
    }

    private static double coveredLength(List<double[]> intervals) {
        if (intervals.isEmpty()) return 0.0;
        intervals.sort(Comparator.comparingDouble(a -> a[0]));
        double total = 0.0;
        double curStart = intervals.getFirst()[0];
        double curEnd = intervals.getFirst()[1];
        for (int i = 1; i < intervals.size(); i++) {
            double[] next = intervals.get(i);
            if (next[0] <= curEnd + 0.5) {
                curEnd = Math.max(curEnd, next[1]);
            } else {
                total += curEnd - curStart;
                curStart = next[0];
                curEnd = next[1];
            }
        }
        total += curEnd - curStart;
        return total;
    }

    private static double[] clusterCoordinates(double[] coords, double tol) {
        if (coords.length == 0) return new double[0];
        Arrays.sort(coords);
        var clusters = new ArrayList<Double>();
        double sum = coords[0];
        int count = 1;
        double prev = coords[0];
        for (int i = 1; i < coords.length; i++) {
            if (coords[i] - prev <= tol) {
                sum += coords[i];
                count++;
                prev = coords[i];
            } else {
                clusters.add(sum / count);
                sum = coords[i];
                count = 1;
                prev = coords[i];
            }
        }
        clusters.add(sum / count);
        return clusters.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private static List<HSeg> normalizeHorizontal(List<HSeg> raw, double pageW, double pageH) {
        var clipped = new ArrayList<HSeg>(raw.size());
        for (HSeg s : raw) {
            if (s.y() < -1.0 || s.y() > pageH + 1.0) continue;
            double x1 = Math.max(0.0, Math.min(pageW, s.x1()));
            double x2 = Math.max(0.0, Math.min(pageW, s.x2()));
            double y = Math.max(0.0, Math.min(pageH, s.y()));
            if (x2 - x1 >= MIN_STROKE_SEG_PT) clipped.add(new HSeg(y, x1, x2));
        }
        if (clipped.isEmpty()) return List.of();
        clipped.sort(Comparator.comparingDouble(HSeg::y).thenComparingDouble(HSeg::x1));

        var result = new ArrayList<HSeg>();
        int i = 0;
        while (i < clipped.size()) {
            int j = i + 1;
            double yBase = clipped.get(i).y();
            while (j < clipped.size() && clipped.get(j).y() - yBase <= SNAP_TOL_PT) {
                j++;
            }
            var group = new ArrayList<>(clipped.subList(i, j));
            double yWeighted = 0.0, lenSum = 0.0;
            for (HSeg s : group) {
                yWeighted += s.y() * s.length();
                lenSum += s.length();
            }
            double yCanon = lenSum > 0 ? yWeighted / lenSum : yBase;
            group.sort(Comparator.comparingDouble(HSeg::x1));
            double curStart = group.getFirst().x1();
            double curEnd = group.getFirst().x2();
            for (int k = 1; k < group.size(); k++) {
                HSeg next = group.get(k);
                if (next.x1() <= curEnd + MERGE_GAP_PT) {
                    curEnd = Math.max(curEnd, next.x2());
                } else {
                    result.add(new HSeg(yCanon, curStart, curEnd));
                    curStart = next.x1();
                    curEnd = next.x2();
                }
            }
            result.add(new HSeg(yCanon, curStart, curEnd));
            i = j;
        }
        return result;
    }

    private static List<VSeg> normalizeVertical(List<VSeg> raw, double pageW, double pageH) {
        var clipped = new ArrayList<VSeg>(raw.size());
        for (VSeg s : raw) {
            if (s.x() < -1.0 || s.x() > pageW + 1.0) continue;
            double y1 = Math.max(0.0, Math.min(pageH, s.y1()));
            double y2 = Math.max(0.0, Math.min(pageH, s.y2()));
            double x = Math.max(0.0, Math.min(pageW, s.x()));
            if (y2 - y1 >= MIN_STROKE_SEG_PT) clipped.add(new VSeg(x, y1, y2));
        }
        if (clipped.isEmpty()) return List.of();
        clipped.sort(Comparator.comparingDouble(VSeg::x).thenComparingDouble(VSeg::y1));

        var result = new ArrayList<VSeg>();
        int i = 0;
        while (i < clipped.size()) {
            int j = i + 1;
            double xBase = clipped.get(i).x();
            while (j < clipped.size() && clipped.get(j).x() - xBase <= SNAP_TOL_PT) {
                j++;
            }
            var group = new ArrayList<>(clipped.subList(i, j));
            double xWeighted = 0.0, lenSum = 0.0;
            for (VSeg s : group) {
                xWeighted += s.x() * s.length();
                lenSum += s.length();
            }
            double xCanon = lenSum > 0 ? xWeighted / lenSum : xBase;
            group.sort(Comparator.comparingDouble(VSeg::y1));
            double curStart = group.getFirst().y1();
            double curEnd = group.getFirst().y2();
            for (int k = 1; k < group.size(); k++) {
                VSeg next = group.get(k);
                if (next.y1() <= curEnd + MERGE_GAP_PT) {
                    curEnd = Math.max(curEnd, next.y2());
                } else {
                    result.add(new VSeg(xCanon, curStart, curEnd));
                    curStart = next.y1();
                    curEnd = next.y2();
                }
            }
            result.add(new VSeg(xCanon, curStart, curEnd));
            i = j;
        }
        return result;
    }

    private record Component(List<HSeg> hSegs, List<VSeg> vSegs) {}

    private static List<Component> connectedComponents(List<HSeg> hSegs, List<VSeg> vSegs, ComplexityLimits limits) {
        int nh = hSegs.size();
        var vSorted = new ArrayList<>(vSegs);
        vSorted.sort(Comparator.comparingDouble(VSeg::x));
        int nv = vSorted.size();
        @SuppressWarnings("unchecked")
        List<Integer>[] hAdj = new List[nh];
        @SuppressWarnings("unchecked")
        List<Integer>[] vAdj = new List[nv];
        for (int i = 0; i < nh; i++) hAdj[i] = new ArrayList<>();
        for (int i = 0; i < nv; i++) vAdj[i] = new ArrayList<>();

        int pairChecks = 0;
        int edgeCount = 0;
        for (int hi = 0; hi < nh; hi++) {
            HSeg h = hSegs.get(hi);
            double minX = h.x1() - INTERSECT_TOL_PT;
            double maxX = h.x2() + INTERSECT_TOL_PT;
            int lo = lowerBoundVSeg(vSorted, minX);
            for (int vi = lo; vi < nv; vi++) {
                VSeg v = vSorted.get(vi);
                if (v.x() > maxX) break;
                pairChecks++;
                if (pairChecks > limits.maxIntersectionChecksPerPage()) {
                    throw new PageComplexityExceededException("Intersection check budget exceeded");
                }
                if (h.y() >= v.y1() - INTERSECT_TOL_PT && h.y() <= v.y2() + INTERSECT_TOL_PT) {
                    edgeCount++;
                    if (edgeCount > limits.maxIntersectionEdgesPerPage()) {
                        throw new PageComplexityExceededException("Intersection edge budget exceeded");
                    }
                    hAdj[hi].add(vi);
                    vAdj[vi].add(hi);
                }
            }
        }

        boolean[] visitedH = new boolean[nh];
        boolean[] visitedV = new boolean[nv];
        var components = new ArrayList<Component>();

        for (int hi = 0; hi < nh; hi++) {
            if (visitedH[hi] || hAdj[hi].isEmpty()) continue;
            var compH = new ArrayList<HSeg>();
            var compV = new ArrayList<VSeg>();
            var q = new ArrayDeque<int[]>();
            visitedH[hi] = true;
            q.add(new int[]{0, hi});
            while (!q.isEmpty()) {
                int[] node = q.poll();
                if (node[0] == 0) {
                    int idx = node[1];
                    compH.add(hSegs.get(idx));
                    for (int vi : hAdj[idx]) {
                        if (!visitedV[vi]) {
                            visitedV[vi] = true;
                            q.add(new int[]{1, vi});
                        }
                    }
                } else {
                    int idx = node[1];
                    compV.add(vSorted.get(idx));
                    for (int nextH : vAdj[idx]) {
                        if (!visitedH[nextH]) {
                            visitedH[nextH] = true;
                            q.add(new int[]{0, nextH});
                        }
                    }
                }
            }
            if (compH.size() >= 3 && compV.size() >= 3) {
                if (components.size() >= limits.maxComponentsPerPage()) {
                    throw new PageComplexityExceededException("Connected component limit exceeded");
                }
                components.add(new Component(compH, compV));
            }
        }
        return components;
    }

    private static int lowerBoundVSeg(List<VSeg> vSorted, double targetX) {
        int lo = 0, hi = vSorted.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (vSorted.get(mid).x() < targetX) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static boolean isBadGlyph(int code) {
        return code == 0xFFFD || code == '□' || code <= 8 || (code >= 0xE000 && code <= 0xF8FF);
    }

    private static final class Subpath {
        final List<double[]> points = new ArrayList<>();
        boolean closed;
        boolean rect;
        boolean hasCurve;
    }

    private static final class GridLineCollector extends PDFGraphicsStreamEngine {
        private final double cropX;
        private final double cropY;
        private final double cropW;
        private final double cropH;
        private final int rotation;
        private final ComplexityLimits limits;
        private final List<Subpath> path = new ArrayList<>();
        private Subpath current;
        private Point2D lastPoint = new Point2D.Double(0, 0);
        private int pathOps;
        private int activePathPoints;

        final List<HSeg> rawH = new ArrayList<>();
        final List<VSeg> rawV = new ArrayList<>();

        GridLineCollector(PDPage page, ComplexityLimits limits) {
            super(page);
            var crop = page.getCropBox();
            this.cropX = crop.getLowerLeftX();
            this.cropY = crop.getLowerLeftY();
            this.cropW = crop.getWidth();
            this.cropH = crop.getHeight();
            this.rotation = page.getRotation();
            this.limits = limits;
        }

        void collect() throws IOException {
            processPage(getPage());
        }

        private void recordPathOp(int addedPoints) {
            pathOps++;
            if (pathOps > limits.maxPathOpsPerPage()) {
                throw new PageComplexityExceededException("Path operation budget exceeded");
            }
            activePathPoints += addedPoints;
            if (activePathPoints > limits.maxActivePathPoints()) {
                throw new PageComplexityExceededException("Active path point budget exceeded");
            }
        }

        private void clearPath() {
            path.clear();
            current = null;
            activePathPoints = 0;
        }

        private void addRawH(double y, double x1, double x2) {
            if (rawH.size() + rawV.size() >= limits.maxRawSegmentsPerPage()) {
                throw new PageComplexityExceededException("Raw segment budget exceeded");
            }
            rawH.add(new HSeg(y, x1, x2));
        }

        private void addRawV(double x, double y1, double y2) {
            if (rawH.size() + rawV.size() >= limits.maxRawSegmentsPerPage()) {
                throw new PageComplexityExceededException("Raw segment budget exceeded");
            }
            rawV.add(new VSeg(x, y1, y2));
        }

        private double[] toViewport(double x, double y) {
            double rx = x - cropX;
            double ry = y - cropY;
            return switch (rotation) {
                case 90 -> new double[]{ry, rx};
                case 180 -> new double[]{cropW - rx, ry};
                case 270 -> new double[]{cropH - ry, cropW - rx};
                default -> new double[]{rx, cropH - ry};
            };
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            recordPathOp(4);
            var sp = new Subpath();
            sp.rect = true;
            sp.closed = true;
            sp.points.add(toViewport(p0.getX(), p0.getY()));
            sp.points.add(toViewport(p1.getX(), p1.getY()));
            sp.points.add(toViewport(p2.getX(), p2.getY()));
            sp.points.add(toViewport(p3.getX(), p3.getY()));
            path.add(sp);
            current = null;
            lastPoint = p0;
        }

        @Override
        public void moveTo(float x, float y) {
            recordPathOp(1);
            current = new Subpath();
            current.points.add(toViewport(x, y));
            path.add(current);
            lastPoint = new Point2D.Double(x, y);
        }

        @Override
        public void lineTo(float x, float y) {
            if (current == null) {
                moveTo(x, y);
                return;
            }
            if (current.hasCurve) {
                recordPathOp(0);
            } else {
                recordPathOp(1);
                current.points.add(toViewport(x, y));
            }
            lastPoint = new Point2D.Double(x, y);
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
            recordPathOp(0);
            if (current != null && !current.hasCurve) {
                current.hasCurve = true;
                activePathPoints = Math.max(0, activePathPoints - current.points.size());
                current.points.clear();
            }
            lastPoint = new Point2D.Double(x3, y3);
        }

        @Override
        public Point2D getCurrentPoint() {
            return lastPoint;
        }

        @Override
        public void closePath() {
            if (current != null) current.closed = true;
        }

        @Override
        public void endPath() {
            clearPath();
        }

        @Override
        public void strokePath() {
            emitStrokedSegments();
            clearPath();
        }

        @Override
        public void fillPath(int windingRule) {
            emitThinFilledRules();
            clearPath();
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            emitThinFilledRules();
            emitStrokedSegments();
            clearPath();
        }

        private void emitStrokedSegments() {
            if (getGraphicsState().getAlphaConstant() <= 0.01) return;
            if (isNearWhite(getGraphicsState().getStrokingColor())) return;
            for (Subpath sp : path) {
                if (sp.hasCurve || sp.points.size() < 2) continue;
                int n = sp.points.size();
                for (int i = 0; i < n - 1; i++) {
                    addAxisSegment(sp.points.get(i), sp.points.get(i + 1));
                }
                if (sp.closed && n >= 3) {
                    addAxisSegment(sp.points.get(n - 1), sp.points.get(0));
                }
            }
        }

        private void emitThinFilledRules() {
            if (getGraphicsState().getNonStrokeAlphaConstant() <= 0.01) return;
            if (isNearWhite(getGraphicsState().getNonStrokingColor())) return;
            for (Subpath sp : path) {
                if (sp.hasCurve || sp.points.size() < 4) continue;
                if (!sp.rect && !looksLikeAxisAlignedQuad(sp.points)) continue;
                double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
                double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
                for (double[] pt : sp.points) {
                    minX = Math.min(minX, pt[0]);
                    maxX = Math.max(maxX, pt[0]);
                    minY = Math.min(minY, pt[1]);
                    maxY = Math.max(maxY, pt[1]);
                }
                double w = maxX - minX;
                double h = maxY - minY;
                if (w >= THIN_H_MIN_LEN_PT && h > 0.0 && h <= THIN_RULE_MAX_THICKNESS_PT && w / Math.max(h, 0.1) >= 4.0) {
                    addRawH((minY + maxY) * 0.5, minX, maxX);
                } else if (h >= THIN_V_MIN_LEN_PT && w > 0.0 && w <= THIN_RULE_MAX_THICKNESS_PT && h / Math.max(w, 0.1) >= 3.0) {
                    addRawV((minX + maxX) * 0.5, minY, maxY);
                }
            }
        }

        private static boolean looksLikeAxisAlignedQuad(List<double[]> pts) {
            if (pts.size() < 4 || pts.size() > 5) return false;
            int n = pts.size();
            for (int i = 0; i < n - 1; i++) {
                double dx = Math.abs(pts.get(i)[0] - pts.get(i + 1)[0]);
                double dy = Math.abs(pts.get(i)[1] - pts.get(i + 1)[1]);
                if (dx > AXIS_TOL_PT && dy > AXIS_TOL_PT) return false;
            }
            return true;
        }

        private void addAxisSegment(double[] a, double[] b) {
            double dx = Math.abs(a[0] - b[0]);
            double dy = Math.abs(a[1] - b[1]);
            if (dy <= AXIS_TOL_PT && dx >= MIN_STROKE_SEG_PT) {
                addRawH((a[1] + b[1]) * 0.5, Math.min(a[0], b[0]), Math.max(a[0], b[0]));
            } else if (dx <= AXIS_TOL_PT && dy >= MIN_STROKE_SEG_PT) {
                addRawV((a[0] + b[0]) * 0.5, Math.min(a[1], b[1]), Math.max(a[1], b[1]));
            }
        }

        private static boolean isNearWhite(PDColor color) {
            if (color == null) return false;
            float[] comps = color.getComponents();
            if (comps == null || comps.length == 0) return false;
            if (comps.length == 1) return comps[0] >= 0.97f;
            if (comps.length == 3) return comps[0] >= 0.97f && comps[1] >= 0.97f && comps[2] >= 0.97f;
            if (comps.length == 4) return comps[0] <= 0.03f && comps[1] <= 0.03f && comps[2] <= 0.03f && comps[3] <= 0.03f;
            return false;
        }

        @Override public void clip(int windingRule) {}
        @Override public void drawImage(PDImage pdImage) {}
        @Override public void shadingFill(COSName shadingName) {}
    }
}
