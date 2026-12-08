package com.chatchat.common.runtime.coding;

import java.util.Map;

public enum CodingEngineType {
    CLINE, OPENCODE;

    public static CodingEngineType fromSnapshot(Object value) {
        if (value == null) return CLINE;
        if (!(value instanceof String name)) throw new IllegalArgumentException("Invalid Coding Agent engine");
        return valueOf(name);
    }

    public static CodingEngineType fromContext(Map<String, Object> context) {
        return fromSnapshot(context.get("model") instanceof Map<?, ?> model ? model.get("codingEngine") : null);
    }
}
