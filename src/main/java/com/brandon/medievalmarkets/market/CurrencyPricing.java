package com.brandon.medievalmarkets.market;

import java.util.Map;

/** MPC rates express common-reference value per currency unit. */
final class CurrencyPricing {
    private CurrencyPricing() {}
    static double factor(String reference, String target, Map<String, Double> rates) {
        if (reference == null || target == null || reference.isBlank() || target.isBlank()) return Double.NaN;
        if (reference.equalsIgnoreCase(target)) return 1.0;
        if (rates == null) return Double.NaN;
        Double from = rates.get(reference), to = rates.get(target);
        if (from == null || to == null || !Double.isFinite(from) || !Double.isFinite(to)
                || from <= 0 || to <= 0) return Double.NaN;
        double ratio = from / to;
        return Double.isFinite(ratio) && ratio > 0 ? ratio : Double.NaN;
    }
}
