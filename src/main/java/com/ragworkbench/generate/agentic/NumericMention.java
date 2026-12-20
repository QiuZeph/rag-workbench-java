package com.ragworkbench.generate.agentic;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A number bound to its position: the local sub-clause it sits in, the text between it and its neighbouring numbers
 * (left / right context), the optional "key：" label of its line, and its unit.
 *
 * <p>Context never crosses a sub-clause boundary (，、；。？！ or newline) and never crosses another number, so a number is
 * only ever described by its own local phrase (no fixed character window). Phrase flags are derived from that local
 * context only:
 * <ul>
 *   <li>{@code negated}: a value negation ("不是 / 并非 / 而非 / 不为 / 不等于") stands directly before this number</li>
 *   <li>{@code threshold}: the number is phrased as a rule bound ("满199元", "超过72小时", "30天内", "最低5元")</li>
 *   <li>{@code assertive}: the number is stated as the value of an attribute ("价保期为20天", "售价：299元",
 *       "按5%", "199元吗？") or as a threshold</li>
 *   <li>{@code aspectMarked} / {@code personMarked}: the number describes the asker's own situation
 *       ("已80小时", "购买20天了", "您签收5天")</li>
 * </ul>
 */
record NumericMention(Kind kind, String value, String unit, String left, String right, String lineKey,
                      boolean negated, boolean threshold, boolean assertive,
                      boolean aspectMarked, boolean personMarked) {

    enum Kind {
        NUMBER,
        CALENDAR_YEAR,
        FULL_DATE,
        YEAR_MONTH,
        MONTH_DAY,
        CLOCK_TIME;

        boolean isTemporal() {
            return this != NUMBER;
        }
    }

    private static final Pattern MENTION_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:(mah|wh|ah|min|kg|gb|tb|mb|ml|cm|mm|db|h|g|w)(?![a-z])|(元|天|工作日|个月|年|%|折|寸))?");
    private static final Pattern SUBCLAUSE_SPLIT = Pattern.compile("[，,、；;。！!？?\\n]+");
    private static final List<String> VALUE_NEGATION_CUES = List.of("不是", "并非", "而非", "不为", "不等于");
    private static final List<String> THRESHOLD_LEFT_CUES = List.of(
            "不超过", "不低于", "不高于", "超过", "超出", "不足", "低于", "高于", "至少", "最多", "最少", "最低", "最高", "达到", "满");
    private static final List<String> THRESHOLD_RIGHT_CUES = List.of("以内", "之内", "以上", "以下", "内", "起");
    private static final List<String> COPULA_CUES = List.of("为", "是", "按", "有", "等于");
    private static final List<String> QUESTION_RIGHT_CUES = List.of("吗", "么", "嘛");
    private static final List<String> ASPECT_CUES = List.of("已", "了");
    private static final List<String> PERSON_CUES = List.of("我", "您", "你");
    /** Grammatical characters that never carry attribute meaning on their own; bigrams containing them are ignored. */
    private static final String FUNCTION_CHARS = "的了为是在已按与和及或等约共仅达有内满起后之以您我你其该此这那即可将会都也就还仍则若如需须吗么呢啊被把对从于";
    private static final Set<String> GENERIC_BIGRAMS = Set.of("商品", "产品", "订单", "申请", "用户");

    boolean isTemporal() {
        return kind.isTemporal();
    }

    boolean hasThresholdCue() {
        if (threshold) return true;
        String lbl = label();
        return THRESHOLD_LEFT_CUES.stream().anyMatch(lbl::contains)
                || lbl.contains("上限") || lbl.contains("下限") || lbl.contains("封顶") || lbl.contains("门槛");
    }

    String label() {
        return lineKey + " " + left + " " + right;
    }

    /** Re-labels a table cell mention with its column header and the header-inferred unit when the cell had none. */
    NumericMention withColumn(String header, String inferredUnit) {
        String key = header == null ? lineKey : header.strip();
        if (kind == Kind.NUMBER && unit.isEmpty()
                && CalendarDateSupport.isYearHeader(key)
                && CalendarDateSupport.isCalendarYearValue(value)) {
            return new NumericMention(Kind.CALENDAR_YEAR, value, "年", left, right, key,
                    negated, threshold, assertive, aspectMarked, personMarked);
        }
        String u = kind == Kind.NUMBER && unit.isEmpty() && inferredUnit != null ? inferredUnit : unit;
        return new NumericMention(kind, value, u, left, right, key,
                negated, threshold, assertive, aspectMarked, personMarked);
    }

    boolean describesPayment() {
        return kind == Kind.NUMBER
                && left.matches(".*(?:(?:实付|实际支付)(?:金额)?|支付金额|订单金额)(?:为|是|:)?")
                && QUESTION_RIGHT_CUES.stream().noneMatch(right::startsWith);
    }

    /**
     * Whether this mention states the value of the same attribute as {@code fact}: compatible kind and unit,
     * shared attribute wording in the local labels, and phrasing that can address the fact (a bare measured quantity
     * such as "购买20天" is compared against a rule threshold such as "30天内", it does not restate it; a calendar
     * year such as "2026年" never binds to a unitless ordinary number such as "618" or a non-predicate duration).
     */
    boolean binds(NumericMention fact, Set<String> aliases) {
        return switch (kind) {
            case NUMBER -> fact.kind == Kind.NUMBER
                    && unitsCompatible(unit, fact.unit)
                    && !(fact.threshold && !assertive)
                    && labelsOverlap(label(), fact.label(), aliases);
            case CALENDAR_YEAR -> {
                if (fact.kind == Kind.CALENDAR_YEAR || fact.kind == Kind.FULL_DATE || fact.kind == Kind.YEAR_MONTH) {
                    yield labelsOverlap(label(), fact.label(), aliases);
                }
                if (fact.kind == Kind.NUMBER && "年".equals(fact.unit) && assertive && isBarePredicateTail(right)) {
                    yield labelsOverlap(label(), fact.label(), aliases);
                }
                yield false;
            }
            case FULL_DATE -> fact.kind == Kind.FULL_DATE && labelsOverlap(label(), fact.label(), aliases);
            case YEAR_MONTH -> (fact.kind == Kind.YEAR_MONTH || fact.kind == Kind.FULL_DATE)
                    && labelsOverlap(label(), fact.label(), aliases);
            case MONTH_DAY -> (fact.kind == Kind.MONTH_DAY || fact.kind == Kind.FULL_DATE)
                    && labelsOverlap(label(), fact.label(), aliases);
            case CLOCK_TIME -> fact.kind == Kind.CLOCK_TIME && labelsOverlap(label(), fact.label(), aliases);
        };
    }

    /**
     * Whether {@code this} and {@code fact} share a strong (non-incidental) attribute label match rather than
     * a partial 2-character bigram collision between distinct fields of the same entity.
     */
    boolean strongLabelMatch(NumericMention fact, Set<String> aliases) {
        Set<String> x = bigrams(label(), aliases);
        if (x.isEmpty()) return false;
        Set<String> y = bigrams(fact.label(), aliases);
        if (y.isEmpty()) return false;
        int overlap = 0;
        for (String g : x) {
            if (y.contains(g)) overlap++;
        }
        if (overlap == 0) return false;
        boolean coversFact = overlap == y.size() && (overlap >= 2 || overlap * 2 >= x.size());
        boolean coversClaim = overlap == x.size() && (overlap >= 2 || overlap * 2 >= y.size());
        return coversFact || coversClaim;
    }

    /**
     * Strong attribute binding that warrants deterministic hard rejection on value mismatch:
     * temporal bindings remain strong; for ordinary numbers, requires both non-asymmetric threshold roles
     * (a non-threshold claim mention binding only to a rule bound is weak) and a strong label match.
     */
    boolean stronglyBinds(NumericMention fact, Set<String> aliases) {
        if (!binds(fact, aliases)) return false;
        if (isTemporal()) return true;
        if (fact.hasThresholdCue() && !hasThresholdCue()) return false;
        return strongLabelMatch(fact, aliases);
    }

    boolean matchesBoundFact(NumericMention fact, String clauseYear) {
        return switch (kind) {
            case NUMBER -> fact.kind == Kind.NUMBER && sameValueAs(fact.value);
            case CALENDAR_YEAR -> fact.kind != Kind.NUMBER && value.equals(CalendarDateSupport.yearOf(fact));
            case FULL_DATE -> fact.kind == Kind.FULL_DATE && value.equals(fact.value);
            case YEAR_MONTH -> value.equals(CalendarDateSupport.yearMonthOf(fact));
            case MONTH_DAY -> {
                if (fact.kind == Kind.FULL_DATE) {
                    if (clauseYear != null) {
                        String resolved = CalendarDateSupport.resolveMonthDayWithYear(value, clauseYear);
                        yield fact.value.equals(resolved);
                    }
                    yield value.equals(CalendarDateSupport.monthDayOf(fact));
                }
                yield fact.kind == Kind.MONTH_DAY && value.equals(fact.value);
            }
            case CLOCK_TIME -> fact.kind == Kind.CLOCK_TIME && value.equals(fact.value);
        };
    }

    boolean sameTypedValue(NumericMention other) {
        if (other == null) return false;
        if (kind == Kind.NUMBER && other.kind == Kind.NUMBER) {
            return sameValueAs(other.value) && unitsCompatible(unit, other.unit);
        }
        if (kind == other.kind) {
            return value.equals(other.value);
        }
        return false;
    }

    private static boolean isBarePredicateTail(String right) {
        return right.isEmpty() || QUESTION_RIGHT_CUES.stream().anyMatch(right::equals);
    }

    boolean sameValueAs(String other) {
        return sameValue(value, other);
    }

    static boolean sameValue(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        try {
            return Math.abs(Double.parseDouble(a) - Double.parseDouble(b)) < 1e-9;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static boolean unitsCompatible(String a, String b) {
        if (a == null || a.isEmpty() || b == null || b.isEmpty()) return true;
        return canonicalUnit(a).equals(canonicalUnit(b));
    }

    private static String canonicalUnit(String u) {
        return "工作日".equals(u) ? "天" : u;
    }

    /** Extracts typed mentions from text already passed through {@link NumericEvidenceVerifier#normalizeUnitsForGrounding}. */
    static List<NumericMention> extract(String normText) {
        if (normText == null || normText.isBlank()) return List.of();
        String s = NumericEvidenceVerifier.HEADING_ORDINAL_PREFIX.matcher(normText).replaceAll("$1");
        s = NumericEvidenceVerifier.LIST_ORDINAL_PREFIX.matcher(s).replaceAll("");
        s = NumericEvidenceVerifier.ENTITY_CODE_PATTERN.matcher(s).replaceAll(" ");
        List<NumericMention> out = new ArrayList<>();
        for (String rawLine : s.split("\\r?\\n")) {
            String line = rawLine.strip().replaceFirst("^#{1,6}\\s*", "").replaceFirst("^[-*•+]\\s*", "");
            if (line.isEmpty()) continue;
            String key = lineKey(line);
            for (String sub : SUBCLAUSE_SPLIT.split(line)) {
                if (sub.isBlank()) continue;
                List<CalendarDateSupport.RawToken> tokens = CalendarDateSupport.scanSubClause(sub, MENTION_PATTERN);
                for (int i = 0; i < tokens.size(); i++) {
                    CalendarDateSupport.RawToken tok = tokens.get(i);
                    int leftStart = i == 0 ? 0 : tokens.get(i - 1).end();
                    int rightEnd = i + 1 < tokens.size() ? tokens.get(i + 1).start() : sub.length();
                    String left = sub.substring(leftStart, tok.start()).strip();
                    String right = sub.substring(tok.end(), rightEnd).strip();
                    out.add(of(tok.kind(), tok.value(), tok.unit(), left, right, key));
                }
            }
        }
        return out;
    }

    private static NumericMention of(Kind kind, String value, String unit, String left, String right, String key) {
        boolean negated = VALUE_NEGATION_CUES.stream().anyMatch(left::endsWith);
        boolean threshold = THRESHOLD_LEFT_CUES.stream().anyMatch(left::endsWith)
                || THRESHOLD_RIGHT_CUES.stream().anyMatch(right::startsWith);
        boolean assertive = threshold
                || COPULA_CUES.stream().anyMatch(left::contains)
                || left.endsWith("：") || left.endsWith(":") || left.endsWith("=")
                || QUESTION_RIGHT_CUES.stream().anyMatch(right::startsWith);
        boolean aspect = ASPECT_CUES.stream().anyMatch(left::contains) || right.startsWith("了");
        boolean person = PERSON_CUES.stream().anyMatch(left::contains);
        Kind effectiveKind = kind;
        String effectiveUnit = unit;
        if (effectiveKind == Kind.NUMBER
                && CalendarDateSupport.isCalendarYearMention(value, unit, left, right, key)) {
            effectiveKind = Kind.CALENDAR_YEAR;
            effectiveUnit = "年";
        }
        return new NumericMention(effectiveKind, value, effectiveUnit, left, right, key,
                negated, threshold, assertive, aspect, person);
    }

    private static String lineKey(String line) {
        int idx = line.indexOf('：');
        if (idx < 0) idx = line.indexOf(':');
        if (idx < 1 || idx > 16) return "";
        String key = line.substring(0, idx).strip();
        return key.chars().anyMatch(Character::isDigit) ? "" : key;
    }

    static boolean labelsOverlap(String a, String b, Set<String> aliases) {
        Set<String> x = bigrams(a, aliases);
        if (x.isEmpty()) return false;
        Set<String> y = bigrams(b, aliases);
        for (String g : x) {
            if (y.contains(g)) return true;
        }
        return false;
    }

    private static Set<String> bigrams(String text, Set<String> aliases) {
        String t = text == null ? "" : text;
        if (aliases != null) {
            for (String alias : aliases) {
                if (alias != null && !alias.isBlank()) t = t.replace(alias, " ");
            }
        }
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 1 < t.length(); i++) {
            char c1 = t.charAt(i);
            char c2 = t.charAt(i + 1);
            if (!isCjk(c1) || !isCjk(c2)) continue;
            if (FUNCTION_CHARS.indexOf(c1) >= 0 || FUNCTION_CHARS.indexOf(c2) >= 0) continue;
            String g = String.valueOf(c1) + c2;
            if (!GENERIC_BIGRAMS.contains(g)) out.add(g);
        }
        return out;
    }

    private static boolean isCjk(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }
}
