package com.ragworkbench.eval;

import java.util.HashSet;
import java.util.List;

public final class EvalMetrics {
    private EvalMetrics() {}

    public static double recallAtK(List<String> retrieved, List<String> gold, int k) {
        int size = new HashSet<>(gold).size();
        return size == 0 ? 0 : discountedGain(retrieved, gold, k, false) / size;
    }

    public static double precisionAtK(List<String> retrieved, List<String> gold, int k) {
        return k <= 0 ? 0 : discountedGain(retrieved, gold, k, false) / k;
    }

    public static double mrr(List<String> retrieved, List<String> gold) {
        var truth = new HashSet<>(gold);
        for (int i = 0; i < retrieved.size(); i++) {
            if (truth.contains(retrieved.get(i))) return 1.0 / (i + 1);
        }
        return 0;
    }

    public static double ndcgAtK(List<String> retrieved, List<String> gold, int k) {
        int idealCount = Math.min(k, new HashSet<>(gold).size());
        if (idealCount <= 0) return 0;
        double ideal = 0;
        for (int rank = 0; rank < idealCount; rank++) ideal += discount(rank);
        return discountedGain(retrieved, gold, k, true) / ideal;
    }

    public static double hitRateAt10(List<String> retrieved, List<String> gold) {
        return recallAtK(retrieved, gold, 10) > 0 ? 1 : 0;
    }

    public static double average(List<? extends Number> values) {
        return values.stream().mapToDouble(Number::doubleValue).average().orElse(0);
    }

    public static double median(List<? extends Number> values) {
        if (values.isEmpty()) return 0;
        double[] sorted = values.stream().mapToDouble(Number::doubleValue).sorted().toArray();
        int middle = sorted.length / 2;
        return sorted.length % 2 == 0 ? (sorted[middle - 1] + sorted[middle]) / 2 : sorted[middle];
    }

    private static double discountedGain(List<String> retrieved, List<String> gold, int k, boolean discount) {
        var remaining = new HashSet<>(gold);
        double result = 0;
        for (int rank = 0; rank < Math.min(k, retrieved.size()); rank++) {
            if (remaining.remove(retrieved.get(rank))) result += discount ? discount(rank) : 1;
        }
        return result;
    }

    private static double discount(int rank) {
        return Math.log(2) / Math.log(rank + 2);
    }
}
