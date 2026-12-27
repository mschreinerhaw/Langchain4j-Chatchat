package com.chatchat.api.runtime.coding.knowledge;

import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.retrieval.AgentResourcePolicy;
import com.chatchat.common.retrieval.AgentResourceScopePort;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Read-only access to collected financial data under the Java-owned Agent grant. */
@Service
public final class CodingMarketAccess {
    public static final String PROFILE = "marketSearch";
    private static final String VERSION = "runtime_os.market_search.v1";
    public static final Set<String> TOOLS = Set.of("market_search", "market_resolve_security",
        "market_get_history", "market_get_indicators", "market_get_snapshot");
    private final AgentResourceScopePort scopes;
    private final CodingResourceReader reader;
    private final ObjectMapper json;

    public CodingMarketAccess(AgentResourceScopePort scopes, CodingResourceReader reader, ObjectMapper json) {
        this.scopes = scopes;
        this.reader = reader;
        this.json = json;
    }

    public Map<String, Object> snapshot(KernelDataScope scope, String agent, boolean requested) {
        if (!authorized(scope, agent, requested)) return Map.of();
        return Map.of("schemaVersion", VERSION, "agentId", agent, "explicitlyRequested", requested);
    }

    public Map<String, Object> specification(String tool) {
        requireTool(tool);
        var fields = new LinkedHashMap<String, Object>();
        String description;
        List<String> required;
        switch (tool) {
            case "market_search" -> {
                description = "Find collected financial datasets and inspect their fields and coverage.";
                fields.put("query", Map.of("type", "string", "maxLength", 200));
                required = List.of();
            }
            case "market_resolve_security" -> {
                description = "Resolve a company name or symbol in the collected security directory.";
                fields.put("query", Map.of("type", "string", "maxLength", 200));
                fields.put("exchange", Map.of("type", "string", "maxLength", 8));
                required = List.of("query");
            }
            default -> {
                description = switch (tool) {
                    case "market_get_snapshot" -> "Read the latest collected snapshot for a dataset and exact filters.";
                    case "market_get_indicators" -> "Read already-collected indicator fields from a financial dataset.";
                    default -> "Read paged historical observations from a collected financial dataset.";
                };
                fields.put("dataset", Map.of("type", "string", "maxLength", 64, "pattern", "^[a-z][a-z0-9_]{0,63}$",
                    "description", "Published dataset identifier, not its display label."));
                fields.put("filters", Map.of("type", "object", "maxProperties", 10,
                    "description", "Exact matches on collected field names with scalar values. An empty object leaves the window unfiltered."));
                fields.put("start_date", Map.of("type", "string", "format", "date"));
                fields.put("end_date", Map.of("type", "string", "format", "date"));
                fields.put("history_mode", Map.of("type", "string", "enum", List.of("auto", "daily", "weekly")));
                required = List.of("dataset");
            }
        }
        fields.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_ROWS,
            "description", "Maximum records in this page."));
        if (!tool.equals("market_resolve_security"))
            fields.put("offset", Map.of("type", "integer", "minimum", 0, "maximum", tool.equals("market_search") ? 40 : 150,
                "description", "Zero-based number of rows skipped, not a page number. Adjacent offsets can overlap."));
        return Map.of("name", tool, "description", description
            + " Collected data, not live quotes. JSON items[] holds records. count is the returned item count."
            + (fields.containsKey("offset")
                ? " next_offset is the next row position within the current window, subject to the input maximum. A null cursor ends this window. window_may_be_truncated indicates incomplete coverage."
                : " status describes directory coverage. Empty candidates do not prove absent observations."),
            "inputSchema", Map.of("type", "object", "properties", fields, "required", required, "additionalProperties", false));
    }

    public void requireCurrent(CodingTaskContract contract, String tool) {
        requireTool(tool);
        if (!contract.authorization().allowedTools().contains(tool)
                || !(contract.runtimeContext().get(PROFILE) instanceof Map<?, ?> profile)
                || !VERSION.equals(profile.get("schemaVersion")) || !(profile.get("agentId") instanceof String agent))
            throw new SecurityException("Financial data is outside this task capability");
        boolean requested = Boolean.TRUE.equals(profile.get("explicitlyRequested"));
        if (!authorized(contract.scope(), agent, requested))
            throw new SecurityException("Financial data authorization was revoked or not requested");
    }

    public Map<String, Object> read(CodingTaskContract contract, String tool, JsonNode args) {
        requireTool(tool);
        if (!contract.authorization().allowedTools().contains(tool)
                || !(contract.runtimeContext().get(PROFILE) instanceof Map<?, ?> profile)
                || !VERSION.equals(profile.get("schemaVersion")) || !(profile.get("agentId") instanceof String agent))
            throw new SecurityException("Financial data is outside this task capability");
        boolean requested = Boolean.TRUE.equals(profile.get("explicitlyRequested"));
        if (!authorized(contract.scope(), agent, requested))
            throw new SecurityException("Financial data authorization was revoked or not requested");
        validateArguments(args);
        var response = reader.read(tool, args);
        if (!authorized(contract.scope(), agent, requested))
            throw new SecurityException("Financial data authorization changed during the read");
        if (json.valueToTree(response).toString().length() > 160000)
            throw new IllegalArgumentException("Financial response exceeds the tool limit; request a narrower slice");
        return response;
    }

    private boolean authorized(KernelDataScope scope, String agent, boolean requested) {
        return agent != null && !agent.isBlank()
            && scopes.resolve(scope.tenantId(), scope.userId(), agent, requested).contains(AgentResourcePolicy.MARKET);
    }

    public static final class InvalidArguments extends IllegalArgumentException {
        private final Map<String,Object> issue;
        InvalidArguments(String reason, Map<String,Object> issue) {
            super(reason);
            this.issue=issue;
        }
        public Map<String,Object> receipt() {
            return Map.of("status","ERROR","errorCode","INVALID_REQUEST","executed",false,
                "upstreamDispatched",false,"detail",getMessage(),"issue",issue);
        }
    }

    static void validateArguments(JsonNode args) {
        if (args==null || !args.isObject() || args.toString().length()>10000)
            throw new InvalidArguments("Expected an arguments object of at most 10000 characters",
                Map.of("field","arguments","maxCharacters",10000));
        var limit=args.get("limit");
        if(limit!=null && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue()<1 || limit.intValue()>MAX_ROWS)){
            var detail=new LinkedHashMap<String,Object>();
            detail.put("field","limit"); detail.put("expected","integer");
            detail.put("minimum",1); detail.put("maximum",MAX_ROWS);
            if(limit.isIntegralNumber() && limit.canConvertToInt())detail.put("actual",limit.intValue());
            throw new InvalidArguments("limit must be an integer from 1 to "+MAX_ROWS+
                ". Use the returned next_offset for another page.",detail);
        }
    }
    private static final int MAX_ROWS=20;

    private static void requireTool(String tool) {
        if (!TOOLS.contains(tool)) throw new SecurityException("Unsupported financial data tool");
    }
}
