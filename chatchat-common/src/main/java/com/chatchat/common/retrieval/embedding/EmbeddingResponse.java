package com.chatchat.common.retrieval.embedding;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Validates complete batches before any vector is paired with a source record. */
public final class EmbeddingResponse {
    private EmbeddingResponse() {}

    public static List<List<Float>> decode(Object response, int count, int dimension) {
        if (!(response instanceof Map<?, ?> root) || count < 1 || dimension < 1) return List.of();
        Object rows = root.get("data");
        String indexField = "index";
        if (!root.containsKey("data") && root.get("output") instanceof Map<?, ?> output) {
            rows = output.get("embeddings");
            indexField = "text_index";
        }
        if (!root.containsKey("data") && !root.containsKey("output") && count == 1) {
            List<Float> single = vector(root.get("embedding"), dimension);
            return single.isEmpty() ? List.of() : List.of(single);
        }
        if (!(rows instanceof List<?> batch) || batch.size() != count) return List.of();

        List<List<Float>> result = new ArrayList<>(Collections.nCopies(count, null));
        for (Object item : batch) {
            if (!(item instanceof Map<?, ?> row)) return List.of();
            int position = count == 1 && !row.containsKey(indexField) ? 0 : position(row.get(indexField));
            if (position < 0 || position >= count || result.get(position) != null) return List.of();
            List<Float> vector = vector(row.get("embedding"), dimension);
            if (vector.isEmpty()) return List.of();
            result.set(position, vector);
        }
        return List.copyOf(result);
    }

    private static int position(Object index) {
        if (index instanceof Integer value) return value;
        if (index instanceof Long value && value >= 0 && value <= Integer.MAX_VALUE) return value.intValue();
        if (index instanceof BigInteger value && value.signum() >= 0 && value.bitLength() <= 31) return value.intValue();
        return -1;
    }

    private static List<Float> vector(Object value, int dimension) {
        if (!(value instanceof List<?> elements) || elements.size() != dimension) return List.of();
        List<Float> result = new ArrayList<>(dimension);
        for (Object element : elements) {
            if (!(element instanceof Number number)) return List.of();
            float coordinate = number.floatValue();
            if (!Float.isFinite(coordinate)) return List.of();
            result.add(coordinate);
        }
        return List.copyOf(result);
    }
}
