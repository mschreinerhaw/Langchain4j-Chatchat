package com.chatchat.agents.runtime.plan;

/** Published execution requirement carried into validation and evidence accounting. */
public record RequiredToolExecution(String toolName, String source, boolean required) {}
