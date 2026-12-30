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
}
