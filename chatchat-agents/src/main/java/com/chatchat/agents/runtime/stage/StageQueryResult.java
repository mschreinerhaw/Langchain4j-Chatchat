package com.chatchat.agents.runtime.stage;

import java.util.List;

/** Bounded display of a committed read result. The original result stays in Runtime evidence. */
public record StageQueryResult(String title, List<String> columns, List<List<Object>> rows,
                               List<Source> sources, long count, boolean truncated, String assetId) {
    public StageQueryResult(String title, List<String> columns, List<List<Object>> rows, List<Source> sources,
                            long count, boolean truncated) {
        this(title, columns, rows, sources, count, truncated, null);
    }
    public record Source(String title, String excerpt, String url, String documentId) {}
}
