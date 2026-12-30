package com.chatchat.agents.orchestration;

/** Deployment choice. Never read this from user input or a model response. */
public enum BusinessExecutionMode {
    JAVA_DAG, OPENCODE;

    public static BusinessExecutionMode configured() {
        return parse(System.getenv().getOrDefault("RUNTIME_BUSINESS_EXECUTION_MODE", "JAVA_DAG"));
    }

    static BusinessExecutionMode parse(String value) {
        return "PUBLISHED_DAG".equals(value) ? JAVA_DAG : valueOf(value);
    }

    public static final String OWNER = "__resolvedBusinessOwner";

    public enum Reason {
        DEFAULT_DAG, FIXED_WORKFLOW, PENDING_APPROVAL, REQUIRED_TOOL, MISSING_CAPABILITY,
        REQUEST_TOOL_SCOPE, DEFAULT_ASSET, NO_TEMPLATE_DISCOVERY, NO_AUTHORIZED_CATALOG,
        TOOL_BUDGET, STEP_BUDGET, COST_BUDGET, RESUME_DAG, NATIVE_ELIGIBLE
    }

    static java.time.Instant earliestDeadline(java.time.Instant inherited, long absolute, long relative,
                                               java.time.Instant started) {
        var result = inherited;
        if (absolute > 0) {
            var limit = java.time.Instant.ofEpochMilli(absolute);
            if (result == null || limit.isBefore(result)) result = limit;
        }
        if (relative > 0) {
            var limit = started.plusMillis(relative);
            if (result == null || limit.isBefore(result)) result = limit;
        }
        return result;
    }

    static Reason route(Object owner, boolean fixed, boolean approval, boolean mandatory,
                        boolean finiteTools, boolean limitedSteps, boolean priced) {
        if (configured() != OPENCODE) return Reason.DEFAULT_DAG;
        if (approval) return Reason.PENDING_APPROVAL;
        if (fixed) return Reason.FIXED_WORKFLOW;
        if (mandatory) return Reason.REQUIRED_TOOL;
        if (owner != OPENCODE)
            return owner instanceof Reason reason && reason != Reason.NATIVE_ELIGIBLE
                ? reason : Reason.NO_AUTHORIZED_CATALOG;
        if (finiteTools) return Reason.TOOL_BUDGET;
        if (limitedSteps) return Reason.STEP_BUDGET;
        if (priced) return Reason.COST_BUDGET;
        return Reason.NATIVE_ELIGIBLE;
    }
}
