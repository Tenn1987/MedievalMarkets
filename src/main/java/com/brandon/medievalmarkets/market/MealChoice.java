package com.brandon.medievalmarkets.market;

/** Total charged to a citizen, including town sales tax. */
record MealChoice(String commodityId, long total) {
    static MealChoice cheaper(MealChoice best, String id, long total) {
        if (id == null || id.isBlank() || total <= 0 || total > 9_007_199_254_740_991L) return best;
        if (best == null || total < best.total()
                || (total == best.total() && id.compareTo(best.commodityId()) < 0)) {
            return new MealChoice(id, total);
        }
        return best;
    }
}
