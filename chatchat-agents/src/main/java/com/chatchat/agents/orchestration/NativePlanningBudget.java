package com.chatchat.agents.orchestration;

import java.util.Map;

/** Accounts the Native planning receipt against the parent run's budget. */
final class NativePlanningBudget {
    private final Map<String, Object> usage;
    private final long tokenBudget;
    private final double monetaryBudget;
    private long chargedTokens;

    NativePlanningBudget(Map<String, Object> usage, long tokenBudget, double monetaryBudget) {
        this.usage = usage;
        this.tokenBudget = Math.max(0, tokenBudget);
        this.monetaryBudget = Math.max(0, monetaryBudget);
        usage.put("contractVersion", "agent_model_usage_v1");
        usage.put("invocations", 0);
        usage.put("tokenBudget", this.tokenBudget > 0 ? this.tokenBudget : null);
        usage.put("costBudget", this.monetaryBudget > 0 ? this.monetaryBudget : null);
    }

    synchronized long reserve(long limit) {
        // The Native receipt covers tokens. A monetary ceiling requires priced usage.
        if (monetaryBudget > 0) return 0;
        long available = tokenBudget == 0 ? limit : tokenBudget - chargedTokens;
        long reserved = Math.max(0, Math.min(limit, available));
        chargedTokens += reserved;
        return reserved;
    }

    synchronized void settle(long reserved, long settled, long calls) {
        // Retain the conservative charge when the task did not produce verified totals.
        if (settled >= 0) chargedTokens += settled - reserved;
        usage.put("nativePlanningModelCalls", calls);
        usage.put("nativePlanningTokensCharged", chargedTokens);
    }
}
