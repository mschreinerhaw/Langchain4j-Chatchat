package com.chatchat.common.runtime.analysis.execution;

import java.util.Locale;
import java.util.Objects;

/** A failure at the analysis handoff before a result can be published. */
public final class AnalysisProtocolException extends IllegalStateException {
    public static final String METADATA_KEY = "analysisFailureCode";

    public enum Code { EVIDENCE_ANALYSIS_REQUIRED, CODING_ANALYSIS_REQUIRED, PYTHON_ANALYSIS_UNAVAILABLE }

    private final Code code;

    public AnalysisProtocolException(Code code, String detail) {
        super(Objects.requireNonNull(code).name() + (detail.isBlank() ? "" : ": " + detail));
        this.code = code;
    }

    public Code code() {
        return code;
    }

    /** Accept only known wire reasons, including the one emitted by older workers. */
    public static Code recognize(Object reason) {
        if (!(reason instanceof String text)) return null;
        return switch (text.split(":", 2)[0].strip().toUpperCase(Locale.ROOT)) {
            case "CLINE_EVIDENCE_ANALYSIS_REQUIRED", "EVIDENCE_ANALYSIS_REQUIRED" -> Code.EVIDENCE_ANALYSIS_REQUIRED;
            case "CODING_ANALYSIS_REQUIRED" -> Code.CODING_ANALYSIS_REQUIRED;
            case "PYTHON_ANALYSIS_UNAVAILABLE" -> Code.PYTHON_ANALYSIS_UNAVAILABLE;
            default -> null;
        };
    }
}
