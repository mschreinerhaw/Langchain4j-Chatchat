package com.chatchat.agents.orchestration.planning.validation;

import com.chatchat.agents.runtime.plan.InterpretationPlanJsonSchema;
import java.util.List;

/** Deterministic validation receipt for a candidate in a frozen Runtime plan context. */
public record PlanValidationFeedback(String status, String contractVersion, boolean repairable, List<Issue> issues) {
    private static final int MAX_ISSUES = 8;

    public PlanValidationFeedback {
        issues = issues.stream().limit(MAX_ISSUES).toList();
    }

    public record Issue(String code, String field, String rule) {
        public Issue {
            rule = rule.substring(0, Math.min(300, rule.length()));
        }
    }

    public static PlanValidationFeedback passed() {
        return new PlanValidationFeedback("PASSED", InterpretationPlanJsonSchema.VERSION, false, List.of());
    }

    public static PlanValidationFeedback rejected(boolean repairable, List<Issue> issues) {
        return new PlanValidationFeedback("REJECTED", InterpretationPlanJsonSchema.VERSION, repairable, issues);
    }
}
