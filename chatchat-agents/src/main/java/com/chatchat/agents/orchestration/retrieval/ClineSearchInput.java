package com.chatchat.agents.orchestration.retrieval;

import com.chatchat.agents.runtime.toolcall.ToolInputSchemaResolver;
import com.chatchat.agents.runtime.plan.template.TemplateWorkflowMetadata;
import com.chatchat.common.tool.ToolDataType;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolWorkflowContract;
import com.chatchat.common.tool.ToolWorkflowRole;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Limits Cline's proposal to the existing retrieval channels, preserving Runtime routing fields. */
public final class ClineSearchInput {
    public static final int MAX_TERMS = 4;
    public static final String FINANCIAL_DATA_REQUIRED = "financial_data_required";
    private static final List<String> SEARCH_FIELDS = List.of("query", "queryTerms", "keywords", "keyword",
        "retrievalSignals", "intentCandidates", "intent", "goal", "modelSearchProfile", "queries",
        "expandedQueries", "expanded_queries", "intentAliases", "bilingualIntent", "intentZh", "intentEn");

    private static final ToolInputSchemaResolver INPUT_SCHEMAS = new ToolInputSchemaResolver();

    private ClineSearchInput() {}

    public static boolean directRetrieval(ToolMetadata metadata) {
        if (metadata == null || ToolWorkflowContract.resolveRole(null, metadata) != ToolWorkflowRole.DIRECT) {
            return false;
        }
        String purpose = ToolDataType.declared(metadata);
        if (ToolDataType.DOCUMENT_SEARCH.name().equalsIgnoreCase(purpose)) return true;
        if (!contract(metadata).isEmpty()) return true;
        if (purpose != null && !ToolDataType.UNKNOWN.name().equalsIgnoreCase(purpose)) return false;
        // Older publishers declare retrieval in their capability manifest instead of data_type.
        return published(metadata, "capabilityManifest") instanceof Map<?, ?> manifest
            && "capability_manifest.v1".equals(manifest.get("version"))
            && manifest.get("operations") instanceof List<?> operations && operations.contains("search")
            && declaresQuery(metadata);
    }

    public static boolean supportsFinancialDataDecision(ToolMetadata metadata) {
        return declaresField(metadata, FINANCIAL_DATA_REQUIRED, "boolean")
            && published(metadata, "capabilityManifest") instanceof Map<?, ?> manifest
            && manifest.get("operations") instanceof List<?> operations && operations.contains("read_dataset");
    }

    public static boolean declaresQuery(ToolMetadata metadata) {
        return declaresField(metadata, "query", "string");
    }

    private static boolean declaresField(ToolMetadata metadata, String field, String type) {
        return INPUT_SCHEMAS.resolve(metadata).get("properties") instanceof Map<?, ?> properties
            && properties.get(field) instanceof Map<?, ?> schema && type.equals(schema.get("type"));
    }

    public static boolean assetSearch(String tool, ToolMetadata metadata, Map<String, Object> input) {
        return "asset".equals(input.get("stage"))
            || ToolWorkflowContract.resolveRole(tool, metadata) == ToolWorkflowRole.ASSET_DISCOVERY
            || pendingCatalogAssetSelection(metadata, input);
    }

    public static boolean pendingCatalogAssetSelection(ToolMetadata metadata, Map<String, Object> input) {
        if (!"AUTHORIZED_CATALOG".equals(input.get("catalogMode")) || input.containsKey("templateIds")
                || !Boolean.TRUE.equals(TemplateWorkflowMetadata.publisher(metadata).get("authorizedAssetCatalog"))
                || TemplateWorkflowMetadata.fixedScope(metadata).isPresent()) return false;
        return !(input.get("filters") instanceof Map<?, ?> filters
            && filters.get("assetIds") instanceof java.util.Collection<?> ids && !ids.isEmpty());
    }

    public static boolean applies(String tool, ToolMetadata metadata, Map<String, Object> input) {
        return assetSearch(tool, metadata, input) || !contract(metadata).isEmpty();
    }

    public static int maximumTerms(ToolMetadata metadata) {
        Object value = contract(metadata).get("maximumQueryTerms");
        return value instanceof Number limit && limit.intValue() > 0
            ? Math.min(MAX_TERMS, limit.intValue()) : MAX_TERMS;
    }

    public static boolean hasOnlyUnboundNumericTerms(Map<String, Object> proposal, Map<String, Object> constraints) {
        if (proposal == null || !(proposal.get("queryTerms") instanceof List<?> terms) || terms.isEmpty()) return false;
        return terms.stream().allMatch(term -> term instanceof String text
            && text.strip().matches("\\p{Nd}+")
            && !text.strip().equals(constraints.get("assetId"))
            && !text.strip().equals(constraints.get("assetName")));
    }

    public static Map<String, Object> apply(String tool, ToolMetadata metadata, Map<String, Object> input,
            Map<String, Object> proposal) {
        return apply(tool, metadata, input, proposal, null);
    }

    public static Map<String, Object> apply(String tool, ToolMetadata metadata, Map<String, Object> input,
            Map<String, Object> proposal, String question) {
        boolean asset = assetSearch(tool, metadata, input);
        boolean knowledge = !asset && directRetrieval(metadata);
        boolean financialDecision = knowledge && supportsFinancialDataDecision(metadata);
        if (proposal == null || proposal.size() != (financialDecision ? 2 : 1)
            || financialDecision && !(proposal.get(FINANCIAL_DATA_REQUIRED) instanceof Boolean)
            || !(proposal.get("queryTerms") instanceof List<?> terms)
            || terms.size() > maximumTerms(metadata) || terms.stream().anyMatch(term ->
                !(term instanceof String text) || text.isBlank() || text.length() > 160))
            throw new IllegalArgumentException("Invalid Cline search terms");
        Object paths = contract(metadata).get("allowedArgumentPaths");
        boolean nestedTerms = paths instanceof List<?> allowed && allowed.contains("filters.queryTerms");
        boolean explicitTerms = nestedTerms || declaresField(metadata, "queryTerms", "array")
            || paths instanceof List<?> allowed && allowed.contains("queryTerms");
        boolean queryField = declaresQuery(metadata);
        String context = question == null || question.isBlank()
            ? input.get("query") instanceof String previous ? previous : "" : question;
        String original = comparable(context);
        String literalQuestion = Normalizer.normalize(context, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        boolean literalAssetKeywords = asset && "AUTHORIZED_CATALOG".equals(input.get("catalogMode")) && !literalQuestion.isBlank();
        List<String> keywords = terms.stream().map(String.class::cast).map(String::strip)
            .filter(term -> !knowledge || !comparable(term).equalsIgnoreCase(original))
            .filter(term -> !literalAssetKeywords
                || literalQuestion.contains(Normalizer.normalize(term, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)))
            .distinct().toList();
        if (knowledge && keywords.isEmpty()) {
            throw new IllegalArgumentException("The search analysis did not produce usable terms.");
        }
        var result = new LinkedHashMap<>(input);
        SEARCH_FIELDS.forEach(result::remove);
        if (financialDecision) result.put(FINANCIAL_DATA_REQUIRED, proposal.get(FINANCIAL_DATA_REQUIRED));
        if (knowledge && queryField) {
            boolean independentDocumentTerms = explicitTerms
                && ToolDataType.DOCUMENT_SEARCH.name().equalsIgnoreCase(ToolDataType.declared(metadata));
            result.put("query", independentDocumentTerms ? keywords.get(0) : String.join(" ", keywords));
        }
        result.remove("__modelRetrievalQualityGate");
        var filters = new LinkedHashMap<String, Object>();
        if (input.get("filters") instanceof Map<?, ?> raw) {
            raw.forEach((key, value) -> { if (key instanceof String name) filters.put(name, value); });
            SEARCH_FIELDS.forEach(filters::remove);
            result.put("filters", filters);
        }
        if (asset || nestedTerms) {
            filters.put("queryTerms", keywords);
            result.put("filters", filters);
        } else if (!knowledge || explicitTerms || !queryField) {
            result.put("queryTerms", keywords);
        }
        return result;
    }

    private static String comparable(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
            .replaceAll("\\s+", " ").strip().replaceAll("[\\p{Punct}\\p{P}]+$", "").strip();
    }

    private static Map<?, ?> contract(ToolMetadata metadata) {
        return published(metadata, "modelInputBridgeContract") instanceof Map<?, ?> value ? value : Map.of();
    }

    private static Object published(ToolMetadata metadata, String field) {
        if (metadata == null || metadata.getMetadata() == null) return null;
        Map<String, Object> extras = metadata.getMetadata();
        Object value = extras.get(field);
        if (value == null && extras.get("mcpToolMeta") instanceof Map<?, ?> publisher) {
            value = publisher.get(field);
        }
        return value;
    }
}
