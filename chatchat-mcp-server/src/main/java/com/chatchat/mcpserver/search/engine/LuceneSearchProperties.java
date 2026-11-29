package com.chatchat.mcpserver.search.engine;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
@ConfigurationProperties(prefix = "chatchat.mcp.lucene")
public class LuceneSearchProperties {

    private boolean enabled = true;

    private String engine = "lucene";

    private String indexDir = "./data/lucene/mcp";

    private int maxResults = 50;

    private OpenSearch openSearch = new OpenSearch();

    /** Operator-maintained terminology. No business vocabulary is embedded in code. */
    private BusinessTerms businessTerms = new BusinessTerms();

    public boolean isOpenSearchEngine() {
        return "opensearch".equalsIgnoreCase(engine) || "open-search".equalsIgnoreCase(engine);
    }

    public boolean isLuceneEngine() {
        return engine == null || engine.isBlank() || "lucene".equalsIgnoreCase(engine);
    }

    @Data
    public static class OpenSearch {
        private boolean enabled = true;
        private String url = "https://127.0.0.1:9200";
        private String username = "admin";
        private String password = "";
        private String indexPrefix = "chatchat_mcp_";
        private boolean insecureSsl = false;
        private int requestTimeoutMs = 30000;
        /** Maximum UTF-8 NDJSON payload per bulk request, independent of vector dimension. */
        private int bulkMaxBytes = 4 * 1024 * 1024;
        private boolean debugSearch = false;
        private volatile Embedding embedding = new Embedding();
        private SearchConcurrency searchConcurrency = new SearchConcurrency();

        @Data
        public static class SearchConcurrency {
            private boolean enabled = true;
            private int requestTimeoutMs = 8000;
            private int retry429Attempts = 1;
            private int retryBackoffMinMs = 100;
            private int retryBackoffMaxMs = 300;
            private Limit lexical = new Limit(12, 30, 1500);
            private Limit vector = new Limit(4, 10, 500);
        }

        @Data
        public static class Limit {
            private int maxRunning;
            private int queueCapacity;
            private int queueTimeoutMs;

            public Limit() {
            }

            public Limit(int maxRunning, int queueCapacity, int queueTimeoutMs) {
                this.maxRunning = maxRunning;
                this.queueCapacity = queueCapacity;
                this.queueTimeoutMs = queueTimeoutMs;
            }
        }

        @Data
        public static class Embedding {
            public enum DimensionRequestMode {
                AUTO,
                ALWAYS,
                NEVER
            }

            private boolean enabled = false;
            private String endpoint = "";
            private String apiKey = "";
            private String model = "";
            private int dimension = 1024;
            private DimensionRequestMode dimensionRequestMode = DimensionRequestMode.AUTO;
            private String vectorField = "mcpContentVector";
            private int maxInputChars = 6000;
            private int requestTimeoutMs = 300000;
            private int vectorCandidateLimit = 50;
            private float bm25Weight = 0.55F;
            private float vectorWeight = 0.45F;
        }
    }

    @Data
    public static class BusinessTerms {
        private boolean enabled = true;
        private int maxExpansionsPerQuery = 16;
        /** Concept/canonical term -> equivalent terms. Expansion is bidirectional. */
        private Map<String, List<String>> synonymGroups = new LinkedHashMap<>();
    }
}
