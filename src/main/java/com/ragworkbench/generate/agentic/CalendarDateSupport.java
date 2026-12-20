package com.ragworkbench.generate.agentic;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognizes and canonicalizes calendar dates, year-months, month-days, calendar years, and ISO clock times
 * so temporal references are grounded faithfully against authorized same-entity evidence without being
 * misbound to nearby unitless numbers or durations, and without allowing date stitching across separate dates.
 */
final class CalendarDateSupport {
    private CalendarDateSupport() {}

    record RawToken(int start, int end, NumericMention.Kind kind, String value, String unit) {}

    record TemporalIndex(Set<String> fullDates, Set<String> yearMonths, Set<String> monthDays,
                         Set<String> standaloneMonthDays, Set<String> calendarYears, Set<String> clockTimes) {

        static TemporalIndex fromFacts(Collection<NumericMention> facts) {
            Set<String> fullDates = new HashSet<>();
            Set<String> yearMonths = new HashSet<>();
            Set<String> monthDays = new HashSet<>();
            Set<String> standaloneMonthDays = new HashSet<>();
            Set<String> calendarYears = new HashSet<>();
            Set<String> clockTimes = new HashSet<>();
            if (facts != null) {
                for (NumericMention f : facts) {
                    if (f == null || !f.isTemporal()) continue;
                    switch (f.kind()) {
                        case FULL_DATE -> {
                            fullDates.add(f.value());
                            yearMonths.add(f.value().substring(0, 7));
                            monthDays.add("--" + f.value().substring(5, 10));
                            calendarYears.add(f.value().substring(0, 4));
                        }
                        case YEAR_MONTH -> {
                            yearMonths.add(f.value());
                            calendarYears.add(f.value().substring(0, 4));
                        }
                        case MONTH_DAY -> {
                            monthDays.add(f.value());
                            standaloneMonthDays.add(f.value());
                        }
                        case CALENDAR_YEAR -> calendarYears.add(f.value());
                        case CLOCK_TIME -> clockTimes.add(f.value());
                        case NUMBER -> {}
                    }
                }
            }
            return new TemporalIndex(fullDates, yearMonths, monthDays, standaloneMonthDays, calendarYears, clockTimes);
        }

        boolean supports(NumericMention m, String clauseYear) {
            if (m == null || !m.isTemporal()) return false;
            return switch (m.kind()) {
                case FULL_DATE -> fullDates.contains(m.value());
                case YEAR_MONTH -> yearMonths.contains(m.value());
                case CALENDAR_YEAR -> calendarYears.contains(m.value());
                case CLOCK_TIME -> clockTimes.contains(m.value());
                case MONTH_DAY -> {
                    if (clauseYear != null) {
                        String resolved = resolveMonthDayWithYear(m.value(), clauseYear);
                        if (resolved != null && fullDates.contains(resolved)) yield true;
                        yield standaloneMonthDays.contains(m.value()) && calendarYears.contains(clauseYear);
                    }
                    yield monthDays.contains(m.value());
                }
                case NUMBER -> false;
            };
        }
    }

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile(
            "(?<!\\d)((?:19|20|21)\\d{2})([-/.])(0?[1-9]|1[0-2])\\2(0?[1-9]|[12]\\d|3[01])(?!\\d)");
    private static final Pattern CN_FULL_DATE_PATTERN = Pattern.compile(
            "(?<!\\d)((?:19|20|21)\\d{2})\\s*年\\s*(0?[1-9]|1[0-2])\\s*月\\s*(0?[1-9]|[12]\\d|3[01])\\s*[日号](?!\\d)");
    private static final Pattern CN_YEAR_MONTH_PATTERN = Pattern.compile(
            "(?<!\\d)((?:19|20|21)\\d{2})\\s*年\\s*(0?[1-9]|1[0-2])\\s*月(?!\\s*\\d+\\s*[日号])");
    private static final Pattern ISO_YEAR_MONTH_PATTERN = Pattern.compile(
            "(?<!\\d)((?:19|20|21)\\d{2})-(0[1-9]|1[0-2])(?![-\\d])");
    private static final Pattern CN_MONTH_DAY_PATTERN = Pattern.compile(
            "(?<!\\d)(0?[1-9]|1[0-2])\\s*月\\s*(0?[1-9]|[12]\\d|3[01])\\s*[日号](?!\\d)");
    // Require 2-digit hours (00..23) so ordinary ratios like "1:20" or "2:30" are never misclassified as ISO clock times.
    private static final Pattern CLOCK_TIME_PATTERN = Pattern.compile(
            "(?<![\\d:])([01]\\d|2[0-3]):([0-5]\\d)(?::([0-5]\\d))?(?!\\d)");
    private static final Pattern QUARTER_RIGHT_PATTERN = Pattern.compile("^q[1-4](?:$|[^a-z0-9]).*");

    private static final List<String> DURATION_YEAR_LEFT_CUES = List.of(
            "长达", "为期", "历时", "距今", "共计", "累计", "满", "超过", "超出", "不足",
            "不超过", "不低于", "不高于", "低于", "高于", "至少", "最多", "最少", "约", "近");
    private static final List<String> YEAR_LEFT_CUES = List.of(
            "年份", "年份为", "年份是", "年份:", "年份：", "年度", "年度为", "年度是", "年度:", "年度：", "year", "year:");
    private static final Set<String> RANGE_CONNECTORS = Set.of("至", "到", "-", "~", "—", "–");

    static List<RawToken> scanSubClause(String sub, Pattern numberPattern) {
        List<RawToken> tokens = new ArrayList<>();

        addDateMatches(sub, ISO_DATE_PATTERN, 1, 3, 4, tokens);
        addDateMatches(sub, CN_FULL_DATE_PATTERN, 1, 2, 3, tokens);
        addYearMonthMatches(sub, CN_YEAR_MONTH_PATTERN, tokens);
        addYearMonthMatches(sub, ISO_YEAR_MONTH_PATTERN, tokens);
        addMonthDayMatches(sub, CN_MONTH_DAY_PATTERN, tokens);
        addClockTimeMatches(sub, CLOCK_TIME_PATTERN, tokens);

        Matcher nm = numberPattern.matcher(sub);
        while (nm.find()) {
            if (overlapsAny(tokens, nm.start(), nm.end())) continue;
            String u = nm.group(2) != null ? nm.group(2) : (nm.group(3) != null ? nm.group(3) : "");
            tokens.add(new RawToken(nm.start(), nm.end(), NumericMention.Kind.NUMBER, nm.group(1), u));
        }

        tokens.sort(Comparator.comparingInt(RawToken::start));

        // Resolve inline range endpoints like "2026年6月1日至6月20日" into full dates when directly chained.
        for (int i = 1; i < tokens.size(); i++) {
            RawToken prev = tokens.get(i - 1);
            RawToken cur = tokens.get(i);
            String between = sub.substring(prev.end(), cur.start()).strip();
            if (!RANGE_CONNECTORS.contains(between)) continue;
            if (prev.kind() == NumericMention.Kind.FULL_DATE && cur.kind() == NumericMention.Kind.MONTH_DAY) {
                String prevYear = prev.value().substring(0, 4);
                String prevMd = prev.value().substring(5, 10);
                String curMd = cur.value().substring(2);
                if (curMd.compareTo(prevMd) >= 0) {
                    String resolved = resolveMonthDayWithYear(cur.value(), prevYear);
                    if (resolved != null && isValidIsoDate(resolved)) {
                        tokens.set(i, new RawToken(cur.start(), cur.end(), NumericMention.Kind.FULL_DATE, resolved, ""));
                    }
                }
            } else if (prev.kind() == NumericMention.Kind.NUMBER && cur.kind() == NumericMention.Kind.NUMBER
                    && prev.unit().isEmpty() && cur.unit().isEmpty()
                    && isCalendarYearValue(prev.value()) && isCalendarYearValue(cur.value())) {
                int y1 = Integer.parseInt(prev.value());
                int y2 = Integer.parseInt(cur.value());
                if (y1 <= y2 && y2 - y1 <= 50) {
                    tokens.set(i - 1, new RawToken(prev.start(), prev.end(), NumericMention.Kind.CALENDAR_YEAR, prev.value(), "年"));
                    tokens.set(i, new RawToken(cur.start(), cur.end(), NumericMention.Kind.CALENDAR_YEAR, cur.value(), "年"));
                }
            }
        }

        return tokens;
    }

    static boolean isCalendarYearValue(String value) {
        if (value == null || value.length() != 4) return false;
        for (int i = 0; i < 4; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        int y = Integer.parseInt(value);
        return y >= 1900 && y <= 2199;
    }

    static boolean isCalendarYearMention(String value, String unit, String left, String right, String lineKey) {
        if (!isCalendarYearValue(value)) return false;
        if ("年".equals(unit)) {
            return DURATION_YEAR_LEFT_CUES.stream().noneMatch(left::endsWith);
        }
        if (unit.isEmpty()) {
            if (isYearHeader(lineKey)) return true;
            if (YEAR_LEFT_CUES.stream().anyMatch(left::endsWith)) return true;
            if ("in".equals(left) || left.endsWith(" in")) return true;
            return right.startsWith("年度") || QUARTER_RIGHT_PATTERN.matcher(right).matches();
        }
        return false;
    }

    static boolean isYearHeader(String header) {
        if (header == null || header.isBlank()) return false;
        String h = header.strip();
        if (h.contains("年限") || h.contains("年数")) return false;
        return h.contains("年份") || h.contains("年度") || h.endsWith("年");
    }

    static boolean isDurationYearHeader(String header) {
        if (header == null || header.isBlank()) return false;
        String h = header.strip();
        return h.contains("年限") || h.contains("年数") || h.contains("(年)") || h.contains("（年）");
    }

    static String yearOf(NumericMention m) {
        if (m == null) return null;
        return switch (m.kind()) {
            case CALENDAR_YEAR -> m.value();
            case FULL_DATE, YEAR_MONTH -> m.value().substring(0, 4);
            default -> null;
        };
    }

    static String yearMonthOf(NumericMention m) {
        if (m == null) return null;
        return switch (m.kind()) {
            case YEAR_MONTH -> m.value();
            case FULL_DATE -> m.value().substring(0, 7);
            default -> null;
        };
    }

    static String monthDayOf(NumericMention m) {
        if (m == null) return null;
        return switch (m.kind()) {
            case MONTH_DAY -> m.value();
            case FULL_DATE -> "--" + m.value().substring(5, 10);
            default -> null;
        };
    }

    static String resolveMonthDayWithYear(String monthDay, String clauseYear) {
        if (clauseYear == null || monthDay == null || !monthDay.startsWith("--") || monthDay.length() != 7) {
            return null;
        }
        return clauseYear + monthDay.substring(1);
    }

    /**
     * Resolves the calendar year governing a MONTH_DAY mention in a claim clause:
     * prefers the nearest preceding calendar year / full date / year-month in the same clause,
     * falling back to a unique trailing year in the same clause.
     */
    static String resolveClauseYear(List<NumericMention> mentions, int index) {
        for (int i = index - 1; i >= 0; i--) {
            String y = yearOf(mentions.get(i));
            if (y != null) return y;
        }
        String uniqueAfter = null;
        for (int i = index + 1; i < mentions.size(); i++) {
            String y = yearOf(mentions.get(i));
            if (y == null) continue;
            if (uniqueAfter == null) {
                uniqueAfter = y;
            } else if (!uniqueAfter.equals(y)) {
                return null;
            }
        }
        return uniqueAfter;
    }

    private static void addDateMatches(String sub, Pattern p, int yGrp, int mGrp, int dGrp, List<RawToken> out) {
        Matcher m = p.matcher(sub);
        while (m.find()) {
            if (overlapsAny(out, m.start(), m.end())) continue;
            int year = Integer.parseInt(m.group(yGrp));
            int month = Integer.parseInt(m.group(mGrp));
            int day = Integer.parseInt(m.group(dGrp));
            try {
                LocalDate d = LocalDate.of(year, month, day);
                String iso = String.format(Locale.ROOT, "%04d-%02d-%02d", d.getYear(), d.getMonthValue(), d.getDayOfMonth());
                out.add(new RawToken(m.start(), m.end(), NumericMention.Kind.FULL_DATE, iso, ""));
            } catch (DateTimeException ignored) {
                // Invalid calendar date (e.g. Feb 30) is not registered as a valid full date.
            }
        }
    }

    private static void addYearMonthMatches(String sub, Pattern p, List<RawToken> out) {
        Matcher m = p.matcher(sub);
        while (m.find()) {
            if (overlapsAny(out, m.start(), m.end())) continue;
            int year = Integer.parseInt(m.group(1));
            int month = Integer.parseInt(m.group(2));
            String ym = String.format(Locale.ROOT, "%04d-%02d", year, month);
            out.add(new RawToken(m.start(), m.end(), NumericMention.Kind.YEAR_MONTH, ym, ""));
        }
    }

    private static void addMonthDayMatches(String sub, Pattern p, List<RawToken> out) {
        Matcher m = p.matcher(sub);
        while (m.find()) {
            if (overlapsAny(out, m.start(), m.end())) continue;
            int month = Integer.parseInt(m.group(1));
            int day = Integer.parseInt(m.group(2));
            try {
                MonthDay md = MonthDay.of(month, day);
                String canonical = String.format(Locale.ROOT, "--%02d-%02d", md.getMonthValue(), md.getDayOfMonth());
                out.add(new RawToken(m.start(), m.end(), NumericMention.Kind.MONTH_DAY, canonical, ""));
            } catch (DateTimeException ignored) {
                // Invalid month-day (e.g. Feb 30) is skipped.
            }
        }
    }

    private static void addClockTimeMatches(String sub, Pattern p, List<RawToken> out) {
        Matcher m = p.matcher(sub);
        while (m.find()) {
            if (overlapsAny(out, m.start(), m.end())) continue;
            String hh = m.group(1);
            String mm = m.group(2);
            String ss = m.group(3);
            String canonical = (ss == null || "00".equals(ss)) ? (hh + ":" + mm) : (hh + ":" + mm + ":" + ss);
            out.add(new RawToken(m.start(), m.end(), NumericMention.Kind.CLOCK_TIME, canonical, ""));
        }
    }

    private static boolean overlapsAny(List<RawToken> existing, int start, int end) {
        for (RawToken t : existing) {
            if (start < t.end() && end > t.start()) return true;
        }
        return false;
    }

    private static boolean isValidIsoDate(String iso) {
        try {
            LocalDate.parse(iso);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }
}
