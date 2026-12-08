package com.ragworkbench.shared;

import com.ibm.icu.text.BreakIterator;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class TextUtils {
    private TextUtils() {}

    public static List<String> tokenize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var words = BreakIterator.getWordInstance(Locale.CHINESE);
        words.setText(normalized);
        var terms = new ArrayList<String>();
        int start = words.first();
        for (int end = words.next(); end != BreakIterator.DONE; start = end, end = words.next()) {
            if (words.getRuleStatus() >= BreakIterator.WORD_NUMBER) terms.add(normalized.substring(start, end));
        }
        return terms;
    }

    public static double cosine(double[] a, double[] b) {
        if (a.length != b.length) return 0;
        double product = 0, a2 = 0, b2 = 0;
        for (int i = 0; i < a.length; i++) {
            product += a[i] * b[i];
            a2 += a[i] * a[i];
            b2 += b[i] * b[i];
        }
        return a2 == 0 || b2 == 0 ? 0 : product / Math.sqrt(a2 * b2);
    }

    public static double cosine(float[] a, float[] b) {
        if (a.length != b.length) return 0;
        double product = 0, a2 = 0, b2 = 0;
        for (int i = 0; i < a.length; i++) {
            double x = a[i], y = b[i];
            product += x * y;
            a2 += x * x;
            b2 += y * y;
        }
        return a2 == 0 || b2 == 0 ? 0 : product / Math.sqrt(a2 * b2);
    }

    public static int compareIds(String a, String b) {
        return Integer.signum(a.compareTo(b));
    }
}
