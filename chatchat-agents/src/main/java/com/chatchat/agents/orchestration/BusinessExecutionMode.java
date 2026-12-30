package com.chatchat.agents.orchestration;

/** Deployment choice. Never read this from user input or a model response. */
public enum BusinessExecutionMode {
    JAVA_DAG, PUBLISHED_DAG, OPENCODE;

    public static BusinessExecutionMode configured() {
        return valueOf(System.getenv().getOrDefault("RUNTIME_BUSINESS_EXECUTION_MODE", "JAVA_DAG"));
    }

    public static final String OWNER = "__resolvedBusinessOwner";
}
