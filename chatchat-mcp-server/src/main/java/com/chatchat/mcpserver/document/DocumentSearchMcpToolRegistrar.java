package com.chatchat.mcpserver.document;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.mcpserver.authorization.McpAuthorizationService;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.common.mcp.service.McpResultKind;
import com.chatchat.common.mcp.service.McpResultProvenance;
import com.chatchat.common.mcp.service.McpServiceResult;
import com.chatchat.common.tool.ToolInput;
import com.chatchat.common.tool.ToolMetadata;
import com.chatchat.common.tool.ToolOutput;
import com.chatchat.common.tool.ToolParameter;
import com.chatchat.knowledgebase.search.document.application.DocumentSearchEvidenceService;
import com.chatchat.knowledgebase.search.document.api.search.DocumentSearchRequest;
import com.chatchat.knowledgebase.search.document.api.search.DocumentSearchResult;
import com.chatchat.knowledgebase.search.document.api.search.DocumentSearchHit;
import com.chatchat.knowledgebase.search.query.application.QueryExpander;
import com.chatchat.knowledgebase.search.query.application.SearchTokenizer;
import com.chatchat.tools.mcp.McpServerToolRegistrar;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Publishes document retrieval as an MCP-owned capability backed directly by the retrieval kernel. */
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentSearchMcpToolRegistrar implements McpServerToolRegistrar {

    public static final String TOOL_NAME = "document_search";
    private static final String RESULT_SCHEMA = "document_evidence_v1";
    private static final int MAX_QUERY_TERMS = 4;
    private static final int MAX_TERM_LENGTH = 160;
    private static final String GUIDANCE = String.join(" ",
        "Retrieves bounded document evidence chunks for grounded answers.",
        "Use a concise query containing exact titles, entities, codes, versions, dates or domain terms.",
        "Supply independent fallback phrases in queryTerms when available. Never perform an exhaustive scan.",
        "Use returned citations and snippets as the sole grounding source."
    );

    private final DocumentSearchEvidenceService evidenceService;
    private final DocumentSearchRequestMapper requestMapper;
    private final Environment environment;
    private final ApiDocumentEvidenceClient apiClient;
    private final FederatedDocumentEvidenceSelector selector;
    private final DocumentEvidenceAuthorizationFilter authorizationFilter;
    private final McpAuthorizationService authorizationService;
    private final QueryExpander queryExpander;
    private final SearchTokenizer tokenizer;

    @Override
    public void registerTools(ToolRegistry toolRegistry) {
        int defaultTopK = environment.getProperty("chatchat.mcp.server.document-search.default-limit", Integer.class, 8);
        int maxTopK = environment.getProperty("chatchat.mcp.server.document-search.max-limit", Integer.class, 20);
        ToolMetadata metadata = ToolMetadata.builder()
            .dataType("DOCUMENT_SEARCH")
            .id(TOOL_NAME)
            .title("Document Evidence Search")
            .description(GUIDANCE)
            .version("1.0.0")
            .author("ChatChat MCP Server")
            .categories(List.of("search", "knowledge-base", "document"))
            .category("knowledge_document_search")
            .riskLevel(environment.getProperty("chatchat.mcp.server.document-search.risk-level", "medium"))
            .operationType("read")
            .runtimeLevel(environment.getProperty("chatchat.mcp.server.document-search.runtime-level", "readonly"))
            .userVisible(true)
            .confirmation(Map.of(
                "default", environment.getProperty(
                    "chatchat.mcp.server.document-search.confirmation-default", "ask_before_execute"),
                "allow_user_override", true
            ))
            .inputPolicy(Map.of("must_show_parameters", true, "allow_auto_fill", true,
                "sensitive_params", List.of("fileIds")))
            .outputPolicy(Map.of("mask_fields", List.of(), "max_rows_without_confirm", maxTopK))
            .outputType("json")
            .returnDirect(false)
            .timeoutMillis(environment.getProperty("chatchat.mcp.server.document-search.timeout-ms", Long.class, 300000L))
            .agentCompatible(true)
            .parameters(List.of(
                ToolParameter.builder().name("query").type("string").description(GUIDANCE)
                    .required(true).minLength(1).maxLength(1000).build(),
                ToolParameter.builder().name("queryTerms").type("array")
                    .description("Independent short fallback phrases to try when the primary query has no passages.")
                    .required(false).metadata(Map.of("maxItems", MAX_QUERY_TERMS,
                        "items", Map.of("type", "string", "minLength", 1, "maxLength", MAX_TERM_LENGTH))).build(),
                ToolParameter.builder().name("topK").type("integer").description("Maximum evidence chunks to return.")
                    .required(false).defaultValue(defaultTopK).minimum(1).maximum(maxTopK).build(),
                ToolParameter.builder().name("fileIds").type("array").description("Optional allowed document IDs.")
                    .required(false).metadata(Map.of("items", Map.of("type", "string"))).build(),
                ToolParameter.builder().name("filters").type("object").description("Optional document metadata and chunk filters.")
                    .required(false).metadata(Map.of("additionalProperties", true)).build(),
                ToolParameter.builder().name("tenantId").type("string").description("Tenant permission scope.").required(false).build(),
                ToolParameter.builder().name("userId").type("string").description("User permission scope.").required(false).build(),
                ToolParameter.builder().name("roles").type("array").description("Role permission scope.")
                    .required(false).metadata(Map.of("items", Map.of("type", "string"))).build(),
                ToolParameter.builder().name("debug").type("boolean").description("Include retrieval diagnostics.")
                    .required(false).defaultValue(false).build()
            ))
            .tags(List.of("search", "document", "knowledge-base", "agent"))
            .metadata(Map.of(
                "readOnly", true,
                "resultContract", "document_evidence_chunks",
                "contractVersion", RESULT_SCHEMA,
                McpServiceResult.RESULT_KIND_KEY, McpResultKind.DOCUMENT.name(),
                McpServiceResult.RESULT_SCHEMA_REF_KEY, RESULT_SCHEMA,
                "paginationSupported", false
            ))
            .build();

        toolRegistry.registerTool(TOOL_NAME, metadata, new LocalDocumentSearchTool(defaultTopK));
    }

    private final class LocalDocumentSearchTool implements ToolRegistry.EnhancedTool {
        private final int defaultTopK;

        private LocalDocumentSearchTool(int defaultTopK) {
            this.defaultTopK = defaultTopK;
        }

        @Override
        public ToolMetadata getMetadata() {
            return null;
        }

        @Override
        public ToolOutput execute(ToolInput input) {
            try {
                Map<String, Object> parameters = new LinkedHashMap<>(input == null ? Map.of() : input.getParameters());
                McpAuthorizationService.CallerAuthorizationContext caller =
                    authorizationService.currentCallerContext(parameters);
                if (caller.tenantId() == null || caller.tenantId().isBlank()
                    || caller.userId() == null || caller.userId().isBlank()) {
                    return ToolOutput.builder().success(false)
                        .exceptionType("AUTHORIZATION_CONTEXT_MISSING")
                        .errorMessage("Authenticated tenant and user context is required").build();
                }
                parameters.remove("tenantId");
                parameters.remove("userId");
                parameters.remove("roles");
                if (caller.tenantId() != null) parameters.put("tenantId", caller.tenantId());
                if (caller.userId() != null) parameters.put("userId", caller.userId());
                parameters.put("roles", caller.roleIds());
                Object agentScope = input == null || input.getContext() == null
                    ? null : input.getContext().get("authorizationAgentId");
                DocumentSearchRequest request = requestMapper.map(parameters, defaultTopK)
                    .withAgentId(agentScope == null || String.valueOf(agentScope).isBlank()
                        ? null : String.valueOf(agentScope));
                SearchAttempt selected = search(request);
                DocumentSearchResult result = selected.result();
                // A title hit is a useful candidate, but it is not quoted evidence.
                // Revisit at most two authorized documents with the original query and
                // an exact document scope before returning a metadata-only result.
                if (result != null && result.results() != null && result.results().isEmpty()
                    && result.documents() != null && !result.documents().isEmpty()
                    && (request.fileIds() == null || request.fileIds().isEmpty())) {
                    for (DocumentSearchHit hit : result.documents().stream().limit(2).toList()) {
                        DocumentSearchRequest scoped = new DocumentSearchRequest(request.query(), request.topK(),
                            List.of(hit.docId()), request.selectedFileIds(), request.selectedDocumentIds(),
                            request.documentVisibilityEnforced(), request.filters(), request.tenantId(),
                            request.userId(), request.roles(), request.debug()).withAgentId(request.agentId());
                        SearchAttempt attempt = search(scoped);
                        if (hasPassages(attempt.result())) {
                            result = selector.select(request.query(), request.topK(), attempt.result(), result);
                            selected = new SearchAttempt(request, result, selected.usedApi() || attempt.usedApi());
                            break;
                        }
                    }
                }
                List<String> alternatives = fallbackTerms(parameters.get("queryTerms"), request.query());
                for (String term : alternatives) {
                    if (hasPassages(selected.result())) break;
                    SearchAttempt attempt = search(request.withQuery(term));
                    if (hasPassages(attempt.result())
                        || !hasDocuments(selected.result()) && hasDocuments(attempt.result())) {
                        selected = attempt;
                    }
                }
                // The optional synonym retry runs only after the original query
                // found neither passages nor a title and no fallback phrases were supplied.
                if (alternatives.isEmpty() && (request.fileIds() == null || request.fileIds().isEmpty())
                    && !hasPassages(selected.result()) && !hasDocuments(selected.result())) {
                    String term = firstSafeExpansion(request.query());
                    if (term != null) {
                        selected = search(request.withQuery(request.query() + " " + term));
                    }
                }
                result = selected.result();
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put(McpServiceResult.RESULT_KIND_KEY, McpResultKind.DOCUMENT.name());
                metadata.put(McpServiceResult.RESULT_SCHEMA_REF_KEY,
                    result.contractVersion() == null || result.contractVersion().isBlank()
                        ? RESULT_SCHEMA : result.contractVersion());
                metadata.put(McpServiceResult.PROVENANCE_KEY, new McpResultProvenance(
                    selected.usedApi()
                        ? "knowledge-base://api-and-mcp-document-index" : "knowledge-base://mcp-document-index",
                    null,
                    Instant.now().toString(),
                    "sha256:" + ModelProtocolJson.sha256Hex(selected.request()),
                    Map.of("offset", 0, "returnedCount", Math.max(0, result.total())),
                    filterSummary(request)
                ));
                return ToolOutput.builder()
                    .success(true)
                    .data(result)
                    .message("Document evidence search completed successfully")
                    .metadata(metadata)
                    .build();
            } catch (IllegalArgumentException exception) {
                return ToolOutput.failure(exception.getMessage());
            } catch (IllegalStateException exception) {
                log.warn("Document evidence authorization unavailable: {}", exception.getMessage());
                return ToolOutput.failure("Document evidence authorization is unavailable");
            }
        }

        private Map<String, Object> filterSummary(DocumentSearchRequest request) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("requestedFileCount", request.fileIds() == null ? 0 : request.fileIds().size());
            summary.put("selectedFileCount", request.selectedFileIds() == null ? 0 : request.selectedFileIds().size());
            summary.put("selectedDocumentCount",
                request.selectedDocumentIds() == null ? 0 : request.selectedDocumentIds().size());
            summary.put("visibilityEnforced", Boolean.TRUE.equals(request.documentVisibilityEnforced()));
            if (request.filters() != null) summary.put("documentFiltersApplied", true);
            return summary;
        }
    }

    private SearchAttempt search(DocumentSearchRequest request) {
        DocumentSearchResult local = evidenceService.search(request);
        DocumentSearchResult api = null;
        try {
            api = apiClient.search(request).orElse(null);
        } catch (RuntimeException ex) {
            log.warn("API document evidence search unavailable; using MCP corpus: {}", ex.getMessage());
        }
        DocumentSearchResult result = authorizationFilter.filter(request,
            selector.select(request.query(), request.topK(), local, api));
        return new SearchAttempt(request, result, api != null);
    }

    private static List<String> fallbackTerms(Object raw, String primary) {
        if (!(raw instanceof List<?> terms)) return List.of();
        return terms.stream().limit(MAX_QUERY_TERMS).filter(String.class::isInstance).map(String.class::cast)
            .map(String::strip).filter(term -> !term.isEmpty() && term.length() <= MAX_TERM_LENGTH)
            .filter(term -> !term.equalsIgnoreCase(primary)).distinct().toList();
    }

    private static boolean hasPassages(DocumentSearchResult result) {
        return result != null && result.results() != null && !result.results().isEmpty();
    }

    private static boolean hasDocuments(DocumentSearchResult result) {
        return result != null && result.documents() != null && !result.documents().isEmpty();
    }

    private record SearchAttempt(DocumentSearchRequest request, DocumentSearchResult result, boolean usedApi) {}

    private String firstSafeExpansion(String query) {
        List<String> original = tokenizer.searchTokens(query);
        if (original.isEmpty()) return null;
        String subject = original.get(0).toLowerCase(java.util.Locale.ROOT);
        boolean namedSubject = subject.length() >= 5 && subject.matches("[a-z0-9]+")
            && !List.of("install", "guide", "document", "search").contains(subject);
        List<String> alternatives = queryExpander.expandQuery(query);
        if (alternatives == null) return null;
        for (String term : alternatives) {
            if (term == null) continue;
            String candidate = term.toLowerCase(java.util.Locale.ROOT).trim();
            if (candidate.length() < 2 || original.contains(candidate)
                || query.toLowerCase(java.util.Locale.ROOT).contains(candidate)
                || (namedSubject && !candidate.contains(subject))) continue;
            return term;
        }
        return null;
    }
}
