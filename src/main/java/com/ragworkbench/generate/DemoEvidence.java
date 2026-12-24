package com.ragworkbench.generate;

import com.ragworkbench.contract.RetrieveHit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Deterministic mock extraction for seeded demo corpora (industrial test fixtures & e-commerce showcase).
 * All values come strictly from retrieved chunks.
 */
public final class DemoEvidence {
    private static final Pattern MODEL = Pattern.compile("(?i)VX-\\d+[A-Z]*");
    private static final Pattern POWER = Pattern.compile("(?i)功率|power|kw");
    private static final Pattern PERIOD = Pattern.compile("(?i)周期|间隔|多少天|多久检查|interval");

    private static final Pattern ECOM_CODE = Pattern.compile("(?i)EC-(?:3C|HOME|APPAREL|FRESH)");
    private static final Pattern ECOM_COMMISSION = Pattern.compile("(?i)佣金|费率|技术服务费|扣点|抽佣|commission");
    private static final Pattern ECOM_SLA = Pattern.compile("(?i)发货时效|履约|多久发货|几小时发货|揽收|ship");
    private static final Pattern ECOM_DEPOSIT = Pattern.compile("(?i)保证金|押金|年费|返还|冷链资质");
    private static final Map<String, String> ECOM_ALIASES = new LinkedHashMap<>();
    static {
        ECOM_ALIASES.put("数码家电", "EC-3C");
        ECOM_ALIASES.put("数码", "EC-3C");
        ECOM_ALIASES.put("家电", "EC-3C");
        ECOM_ALIASES.put("家居百货", "EC-HOME");
        ECOM_ALIASES.put("家居", "EC-HOME");
        ECOM_ALIASES.put("百货", "EC-HOME");
        ECOM_ALIASES.put("服饰鞋包", "EC-APPAREL");
        ECOM_ALIASES.put("服饰", "EC-APPAREL");
        ECOM_ALIASES.put("鞋包", "EC-APPAREL");
        ECOM_ALIASES.put("生鲜食品", "EC-FRESH");
        ECOM_ALIASES.put("生鲜", "EC-FRESH");
    }

    private DemoEvidence() {}

    public static List<String> models(String text) {
        if (text == null || text.isBlank()) return List.of();
        var ids = new ArrayList<String>();
        MODEL.matcher(text.toUpperCase(Locale.ROOT)).results().map(MatchResult::group)
                .forEach(id -> { if (!ids.contains(id)) ids.add(id); });
        ECOM_CODE.matcher(text.toUpperCase(Locale.ROOT)).results().map(MatchResult::group)
                .forEach(id -> { if (!ids.contains(id)) ids.add(id); });
        for (var entry : ECOM_ALIASES.entrySet()) {
            if (text.contains(entry.getKey()) && !ids.contains(entry.getValue())) {
                ids.add(entry.getValue());
            }
        }
        return List.copyOf(ids);
    }

    public static boolean isEcommerceEntity(String id) {
        return id != null && id.startsWith("EC-");
    }

    static String followUp(String prior, String question, String fallback) {
        var current = models(question);
        if (!current.isEmpty()) return question;
        var previous = models(prior);
        if (previous.size() == 1 && (POWER.matcher(question).find() || PERIOD.matcher(question).find()
                || ECOM_COMMISSION.matcher(question).find() || ECOM_SLA.matcher(question).find()
                || question.matches(".*(?:保修|质保|价格|重量|尺寸|保证金|年费).*"))) {
            return previous.getFirst() + " " + question;
        }
        return fallback;
    }

    public static boolean supports(String query, RetrieveHit hit) {
        if ("demo-power-table".equals(hit.chunkId())) {
            var ids = models(query).stream().filter(id -> !isEcommerceEntity(id)).toList();
            boolean lookup = POWER.matcher(query).find() || PERIOD.matcher(query).find()
                    || MODEL.matcher(query).replaceAll("").matches("(?s)[那它的呢吗和与、？?！!。 ]*|.*(?:规格|参数|对比|比较).*");
            return lookup && !ids.isEmpty() && ids.stream().allMatch(id -> hit.snippet().contains("| " + id + " |"))
                    && !query.matches("(?is).*(?:保修|质保|退货|价格|多少钱|重量|尺寸|电压|电流|转速|温度|warranty|price).*");
        }
        if ("demo-ecom-commission-table".equals(hit.chunkId())) {
            var ids = models(query).stream().filter(DemoEvidence::isEcommerceEntity).toList();
            boolean lookup = ECOM_COMMISSION.matcher(query).find() || ECOM_SLA.matcher(query).find()
                    || query.matches("(?s).*(?:对比|比较|区别|多少|标准|类目).*");
            return lookup && !ids.isEmpty() && ids.stream().allMatch(id -> hit.snippet().contains("| " + id + " |"))
                    && !ECOM_DEPOSIT.matcher(query).find()
                    && !query.matches("(?is).*(?:关税|海外仓|加盟费|保修|质保|广告费).*");
        }
        if ("demo-ecom-commission-deposit".equals(hit.chunkId())) {
            var ids = models(query).stream().filter(DemoEvidence::isEcommerceEntity).toList();
            return ECOM_DEPOSIT.matcher(query).find()
                    && (ids.isEmpty() || ids.stream().allMatch(id -> hit.snippet().contains("| " + id + " |")))
                    && !query.matches("(?is).*(?:关税|海外仓|加盟费|保修|质保|广告费).*");
        }
        if (isEcommerceTextChunk(hit)) {
            return !ecommerceChunkMatches(query, hit).isEmpty();
        }
        return true;
    }

    static boolean isSeeded(RetrieveHit hit) {
        return "demo-power-table".equals(hit.chunkId())
                || "demo-maintenance".equals(hit.docId())
                || (hit.docId() != null && hit.docId().startsWith("demo-ecom-"));
    }

    private static boolean isEcommerceTextChunk(RetrieveHit hit) {
        return "demo-ecom-aftersale".equals(hit.docId())
                || "demo-ecom-settlement".equals(hit.docId())
                || "demo-ecom-promotion".equals(hit.docId())
                || "demo-ecom-logistics".equals(hit.docId())
                || "demo-ecom-commission-notes".equals(hit.chunkId());
    }

    static String answer(String query, List<RetrieveHit> hits) {
        boolean hasEcommerce = hits.stream().anyMatch(h ->
                "demo-ecom-commission-table".equals(h.chunkId())
                        || "demo-ecom-commission-deposit".equals(h.chunkId())
                        || isEcommerceTextChunk(h));
        if (hasEcommerce) {
            return answerEcommerce(query, hits);
        }
        return answerIndustrial(query, hits);
    }

    private static String answerIndustrial(String query, List<RetrieveHit> hits) {
        boolean thermal = query.matches("(?s).*(过热|风扇|积灰|过滤器|进风口|散热|温升).*");
        boolean safety = query.matches("(?is).*(检修|安全|加锁|挂牌|loto|母线|端子).*");
        var answer = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            if ("demo-power-table".equals(hit.chunkId())) {
                answer.append(industrialSpecification(query, hit, i + 1));
                continue;
            }
            boolean troubleshooting = "demo-thermal".equals(hit.chunkId());
            if (!(thermal && troubleshooting || safety && "demo-isolation".equals(hit.chunkId()))) continue;
            for (String sentence : hit.snippet().split("。")) {
                if (troubleshooting && query.contains("积灰") && !sentence.contains("积灰")) continue;
                if (!sentence.isBlank()) answer.append(sentence.strip()).append("[").append(i + 1).append("]。");
            }
        }
        return answer.toString();
    }

    private static String answerEcommerce(String query, List<RetrieveHit> hits) {
        if (query.matches("(?is).*(?:海外仓|关税|加盟费|线下门店|北美仓库|火星).*")) {
            return "";
        }
        var answer = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            if ("demo-ecom-commission-table".equals(hit.chunkId())) {
                answer.append(ecommerceCommission(query, hit, i + 1));
                continue;
            }
            if ("demo-ecom-commission-deposit".equals(hit.chunkId())) {
                answer.append(ecommerceDeposit(query, hit, i + 1));
                continue;
            }
            if (isEcommerceTextChunk(hit)) {
                for (String sentence : ecommerceChunkMatches(query, hit)) {
                    answer.append(sentence).append("[").append(i + 1).append("]。");
                }
            }
        }
        return answer.toString();
    }

    private static List<String> ecommerceChunkMatches(String query, RetrieveHit hit) {
        String id = hit.chunkId();
        boolean askReturn = query.matches("(?s).*(七天|7天|无理由|退换货|退货条件|不支持退货|拆封|定制).*");
        boolean askFreight = query.matches("(?s).*(运费险|退货运费|首重|质量问题|错发|漏发|理赔).*");
        boolean askSla = query.matches("(?s).*(审核时效|多久审核|逾期|自动同意|延迟发货|赔付|冲突|大促|618|双十一|双11|豁免).*");
        boolean askPromoOnly = query.matches("(?s).*(大促|618|双十一|双11|冲突|豁免).*");
        boolean askDelay = query.matches("(?s).*(延迟发货|赔付).*");
        boolean askSettle = query.matches("(?is).*(结算|账期|回款|t\\+7|t\\+3|提现|手续费|旗舰店).*");
        boolean askReconcile = query.matches("(?s).*(对账|开票|账单|结算单|工单|差异).*");
        boolean askPriceProtect = query.matches("(?s).*(价保|价格保护|退差价|最低成交价|最低价).*");
        boolean askCrossShop = query.matches("(?s).*(跨店满减|满减|叠加|优惠券|满300|300减50).*");
        boolean askFakeShip = query.matches("(?s).*(虚假发货|空包|无揽收|揽收轨迹).*");
        boolean askDamage = query.matches("(?s).*(丢件|破损|少件|先行赔付|冷链|断链|变质).*");
        boolean askNewMerchant = query.matches("(?s).*(新入驻|新商家|首月|减半|扶持|预售|尾款).*");

        boolean matched = switch (id) {
            case "demo-ecom-return" -> askReturn;
            case "demo-ecom-freight" -> askFreight;
            case "demo-ecom-sla-normal" -> askSla && !askPriceProtect && !askCrossShop && !askFakeShip && !askDamage;
            case "demo-ecom-sla-promo" -> (askPromoOnly || askDelay || query.contains("审核时效"))
                    && !askPriceProtect && !askCrossShop && !askFakeShip && !askDamage;
            case "demo-ecom-settle-cycle" -> askSettle;
            case "demo-ecom-settle-reconcile" -> askReconcile || query.contains("对账");
            case "demo-ecom-promo-price" -> askPriceProtect;
            case "demo-ecom-promo-stack" -> askCrossShop;
            case "demo-ecom-logistics-fake" -> askFakeShip;
            case "demo-ecom-logistics-damage" -> askDamage;
            case "demo-ecom-commission-notes" -> askNewMerchant;
            default -> false;
        };
        if (!matched) return List.of();

        var out = new ArrayList<String>();
        for (String sentence : hit.snippet().split("。")) {
            String trimmed = sentence.strip();
            if (trimmed.isBlank()) continue;
            if (("demo-ecom-sla-normal".equals(id) || "demo-ecom-sla-promo".equals(id))
                    && askDelay && !query.contains("审核") && !query.contains("冲突") && !trimmed.contains("延迟发货")) {
                continue;
            }
            out.add(trimmed);
        }
        return out;
    }

    private static String industrialSpecification(String query, RetrieveHit hit, int index) {
        if (!supports(query, hit)) return "";
        boolean power = POWER.matcher(query).find();
        boolean period = PERIOD.matcher(query).find();
        var answer = new StringBuilder();
        for (String model : models(query)) {
            if (isEcommerceEntity(model)) continue;
            hit.snippet().lines().filter(line -> line.startsWith("| " + model + " |"))
                    .map(line -> Arrays.stream(line.split("\\|")).map(String::strip).toList())
                    .filter(cells -> cells.size() == 4).findFirst().ifPresent(cells -> {
                        answer.append(model);
                        if (power == period) answer.append("，").append(cells.get(2)).append("，").append(cells.get(3));
                        else if (power) answer.append(" 的额定功率为 ").append(cells.get(2));
                        else answer.append(" 的检查周期为 ").append(cells.get(3));
                        answer.append("[").append(index).append("]。");
                    });
        }
        return answer.toString();
    }

    private static String ecommerceCommission(String query, RetrieveHit hit, int index) {
        if (!supports(query, hit)) return "";
        boolean commission = ECOM_COMMISSION.matcher(query).find();
        boolean sla = ECOM_SLA.matcher(query).find();
        var answer = new StringBuilder();
        for (String code : models(query)) {
            if (!isEcommerceEntity(code)) continue;
            hit.snippet().lines().filter(line -> line.startsWith("| " + code + " |"))
                    .map(line -> Arrays.stream(line.split("\\|")).map(String::strip).toList())
                    .filter(cells -> cells.size() >= 5).findFirst().ifPresent(cells -> {
                        String label = code + "，" + cells.get(2);
                        answer.append(label);
                        if (commission && !sla) {
                            answer.append("，").append(cells.get(3));
                        } else {
                            answer.append("，").append(cells.get(3)).append("，").append(cells.get(4));
                        }
                        answer.append("[").append(index).append("]。");
                    });
        }
        return answer.toString();
    }

    private static String ecommerceDeposit(String query, RetrieveHit hit, int index) {
        if (!supports(query, hit)) return "";
        var requested = models(query).stream().filter(DemoEvidence::isEcommerceEntity).toList();
        var targetCodes = requested.isEmpty()
                ? List.of("EC-3C", "EC-HOME", "EC-APPAREL", "EC-FRESH")
                : requested;
        var answer = new StringBuilder();
        for (String code : targetCodes) {
            hit.snippet().lines().filter(line -> line.startsWith("| " + code + " |"))
                    .map(line -> Arrays.stream(line.split("\\|")).map(String::strip).toList())
                    .filter(cells -> cells.size() >= 5).findFirst().ifPresent(cells -> answer
                            .append(code).append("，").append(cells.get(2)).append("，")
                            .append(cells.get(3)).append("，").append(cells.get(4))
                            .append("[").append(index).append("]。"));
        }
        return answer.toString();
    }
}
