package com.chatchat.common.runtime.coding;

import java.util.*;

/** Public, secret-free configuration snapshot. It grants no permissions beyond Authorization. */
public final class CodingRuntimeContext {
    public static final String ANALYSIS_CONTINUATION_ORIGIN = "analysisContinuationOrigin";
    private CodingRuntimeContext() { }
    public static final String INTERPRETATION_PLANNING = "INTERPRETATION_PLANNING";
    public static final String NATIVE_TASK_KIND = "nativeTaskKind";
    public static final String OPENCODE_QUESTIONS = "openCodeQuestions";
    public static final String NATIVE_ANALYSIS_TEXT = "nativeAnalysisText";
    public static final String NATIVE_DIALOG_USER_SHA256 = "nativeDialogUserSha256";
    public static final String NATIVE_DIALOG_OUTPUT_LIMIT = "nativeDialogOutputLimit";
    public static final String NATIVE_USER_ATTACHMENTS = "nativeHasUserAttachments";
    public static final String NATIVE_FROZEN_REPLAY = "nativeFrozenReplay";
    public static final String NATIVE_BUSINESS_NODE = "nativeBusinessNode";
    public static final String NODE_ARTIFACT_CONTRACT = "nodeArtifactContract";
    public static final String NATIVE_EXECUTION_CATALOG = "nativeExecutionCatalog";
    public static final String DATA_ANALYSIS = "DATA_ANALYSIS";
    public static final String DELIVERY_RULES = "nativeDeliveryRules";
    public static final String SOURCE_ONLY_WORKSPACE = "sourceOnlyWorkspace";
    public static final String REPORT_EVIDENCE_INDEX = "reportEvidenceIndex";
    public static final String PUBLISHED_ANALYSIS_PROGRAM = "publishedAnalysisProgram";

    public static boolean isInterpretationPlanning(Map<String,Object> context) {
        return context != null && INTERPRETATION_PLANNING.equals(context.get(NATIVE_TASK_KIND));
    }

    public static String businessNode(Map<String,Object> context) {
        if (isInterpretationPlanning(context)) return "INTERPRETATION";
        if (isNativeAnalysis(context)) return DATA_ANALYSIS;
        return context.get(NATIVE_BUSINESS_NODE) instanceof String node ? node : null;
    }

    public static boolean enforcesNativeModelBudget(Map<String,Object> context) {
        return isNativeAnalysis(context) || isInterpretationPlanning(context);
    }

    public static boolean enforcesNativeModelBudget(Map<String,Object> context,CodingTaskContract.Budget budget) {
        return enforcesNativeModelBudget(context)
            || "GENERIC".equals(context.get(NATIVE_TASK_KIND))
                && !context.containsKey(NODE_ARTIFACT_CONTRACT)&&!ReportPresentation.composable(context)
                && (budget.maxModelCalls()>=0||budget.maxModelTokens()>=0);
    }

    public static boolean isNativeAnalysis(Map<String,Object> context) {
        // Old snapshots retain their original policy and canonical hash.
        return context.containsKey(NATIVE_TASK_KIND) ? DATA_ANALYSIS.equals(context.get(NATIVE_TASK_KIND))
            : context.get("analysisMetadataPath") instanceof String;
    }

    public static boolean supportsUserAttachmentMarker(Map<String, Object> context) {
        return "GENERIC".equals(context.get(NATIVE_TASK_KIND))
            && !context.containsKey(NATIVE_BUSINESS_NODE) && !context.containsKey(NODE_ARTIFACT_CONTRACT)
            && !context.containsKey(NATIVE_FROZEN_REPLAY) && !context.containsKey(SOURCE_ONLY_WORKSPACE);
    }

    public static Map<String, Object> validate(Map<String, Object> value) {
        if (value == null || value.isEmpty()) return Map.of();
        CodingProtocol.require(value.keySet().stream().allMatch(Set.of("schemaVersion", "capturedAt",
            "consistency", "model", "skills", "builtinSkillPolicy", "configuredSkillIds", "inputFiles", "executionProfile", "reasoning", "reportMode", "reportPresentation", "pythonEnvironment", "scriptPurpose", "codingLifecycle", "analysisResultMode", "analysisInstructions", "codeProject", "knowledgeExploration", "internetSearch", "internetAvailability", "documentSearch", "marketSearch", "businessResources", "publishedTemplate", NATIVE_TASK_KIND, NATIVE_DIALOG_OUTPUT_LIMIT, NATIVE_DIALOG_USER_SHA256, OPENCODE_QUESTIONS, NATIVE_ANALYSIS_TEXT, NATIVE_USER_ATTACHMENTS, NATIVE_FROZEN_REPLAY, NATIVE_BUSINESS_NODE, NODE_ARTIFACT_CONTRACT, NATIVE_EXECUTION_CATALOG, DELIVERY_RULES, SOURCE_ONLY_WORKSPACE, REPORT_EVIDENCE_INDEX, PUBLISHED_ANALYSIS_PROGRAM, ANALYSIS_CONTINUATION_ORIGIN, "analysisMetadataPath", "analysisSchemaInInventory", "analysisReportLanguage", "analysisResultSchemaPath", "continuationParentTask", "continuationSourceSession", "nativeUserObjective", "workflowSnapshots")::contains), "Unknown Coding context field");
        if (value.containsKey(NATIVE_DIALOG_USER_SHA256))
            CodingProtocol.require(value.containsKey(NATIVE_DIALOG_OUTPUT_LIMIT)
                && value.get(NATIVE_DIALOG_USER_SHA256) instanceof String hash && hash.matches("[a-f0-9]{64}"),
                "Invalid Native dialogue request digest");
        if (value.containsKey(OPENCODE_QUESTIONS))
            CodingProtocol.require(Boolean.TRUE.equals(value.get(OPENCODE_QUESTIONS))
                && isNativeAnalysis(value) && value.containsKey("analysisMetadataPath")
                && !value.containsKey(NODE_ARTIFACT_CONTRACT) && CodingEngineType.fromContext(value)==CodingEngineType.OPENCODE,
                "OpenCode question forms require an interactive analysis task");
        if (value.containsKey(NATIVE_ANALYSIS_TEXT))
            CodingProtocol.require(Boolean.TRUE.equals(value.get(NATIVE_ANALYSIS_TEXT))
                && DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND)) && value.containsKey("analysisMetadataPath")
                && !value.containsKey(DELIVERY_RULES) && !value.containsKey(NODE_ARTIFACT_CONTRACT)
                && CodingEngineType.fromContext(value)==CodingEngineType.OPENCODE, "Invalid Native analysis text delivery");
        if (value.containsKey(NATIVE_DIALOG_OUTPUT_LIMIT))
            CodingProtocol.require(value.get(NATIVE_DIALOG_OUTPUT_LIMIT) instanceof Integer limit && limit >= 0
                && "GENERIC".equals(value.get(NATIVE_TASK_KIND)) && CodingEngineType.fromContext(value) == CodingEngineType.OPENCODE,
                "Native text dialog requires a bounded OpenCode output");
        if (value.containsKey(NATIVE_USER_ATTACHMENTS))
            CodingProtocol.require(Boolean.TRUE.equals(value.get(NATIVE_USER_ATTACHMENTS))
                && supportsUserAttachmentMarker(value),
                "Native attachment marker requires a generic user task");
        if(value.containsKey("workflowSnapshots")) {
            CodingProtocol.require(isNativeAnalysis(value) && CodingEngineType.fromContext(value)==CodingEngineType.OPENCODE
                && value.containsKey("businessResources") && value.get("workflowSnapshots") instanceof java.util.List<?> list
                && !list.isEmpty() && list.size()<=128 && list.stream().allMatch(item -> item instanceof Map<?,?> m
                    && m.keySet().equals(Set.of("template","executor","target","file","sha256","rows","parameterHash"))
                    && m.get("template") instanceof String template && !template.isBlank()
                    && m.get("executor") instanceof String executor && !executor.isBlank()
                    && m.get("target") instanceof String
                    && m.get("rows") instanceof Number rows && rows.longValue()>=0
                    && Set.of("file","sha256","parameterHash").stream().allMatch(k ->
                        m.get(k) instanceof String hash && hash.matches("[a-f0-9]{64}"))),
                "Invalid template input snapshots");
        }
        if(value.containsKey("nativeUserObjective"))
            CodingProtocol.require(isNativeAnalysis(value)&&value.get("nativeUserObjective") instanceof String objective
                &&!objective.isBlank()&&objective.length()<=32_768, "Invalid Native analysis user objective");
        if(value.containsKey(ANALYSIS_CONTINUATION_ORIGIN))
            CodingProtocol.require(value.get(ANALYSIS_CONTINUATION_ORIGIN) instanceof String origin
                &&origin.matches("[A-Za-z0-9_-]{1,96}")
                &&(DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND))||value.containsKey("continuationParentTask")),
                "Invalid Java analysis continuation source");
        if(value.containsKey("continuationParentTask")||value.containsKey("continuationSourceSession"))
            CodingProtocol.require("GENERIC".equals(value.get(NATIVE_TASK_KIND))
                &&value.get("continuationParentTask") instanceof String parent&&parent.matches("[A-Za-z0-9_-]{1,96}")
                &&value.get("continuationSourceSession") instanceof String session&&session.matches("native-[a-f0-9-]{36}"),
                "Invalid Native user continuation binding");
        if(value.containsKey(NATIVE_FROZEN_REPLAY))
            CodingProtocol.require("GENERIC".equals(value.get(NATIVE_TASK_KIND))
                && value.get(NATIVE_FROZEN_REPLAY) instanceof String catalog && catalog.startsWith("input/")&&catalog.endsWith(".json")
                && value.keySet().stream().noneMatch(Set.of("internetSearch","documentSearch","marketSearch","publishedTemplate","skills",
                    NATIVE_EXECUTION_CATALOG,NATIVE_BUSINESS_NODE,NODE_ARTIFACT_CONTRACT,"analysisMetadataPath")::contains),
                "Frozen replay accepts only frozen inputs and local Native tools");
        if (value.containsKey(PUBLISHED_ANALYSIS_PROGRAM)) {
            CodingProtocol.require(DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND))
                && "data-analysis.v1".equals(value.get(NODE_ARTIFACT_CONTRACT))
                && value.get(PUBLISHED_ANALYSIS_PROGRAM) instanceof Map<?, ?> binding
                && binding.keySet().equals(Set.of("path", "size", "sha256"))
                && binding.get("path") instanceof String path
                && path.matches("input/data/[0-9]{1,2}/published-analysis-program\\.json")
                && binding.get("size") instanceof Number size && size.longValue() > 0 && size.longValue() <= 2L * 1024 * 1024
                && binding.get("sha256") instanceof String hash && hash.matches("[a-f0-9]{64}"),
                "Invalid Native published analysis program");
        }
        if (value.containsKey(NODE_ARTIFACT_CONTRACT)) {
            Object contract = value.get(NODE_ARTIFACT_CONTRACT);
            Object node = value.get(NATIVE_BUSINESS_NODE);
            CodingProtocol.require(!value.containsKey(NATIVE_EXECUTION_CATALOG)
                && (isInterpretationPlanning(value) && Set.of("interpretation.v1", "interpretation.v2", "interpretation.v3").contains(contract)
                    || isNativeAnalysis(value) && "data-analysis.v1".equals(contract)
                    || "GENERIC".equals(value.get(NATIVE_TASK_KIND)) && (
                        "PARAMETER_BINDING".equals(node) && "parameter-binding.v1".equals(contract)
                        || "CATALOG_SELECTION".equals(node) && contract instanceof String id
                        && Set.of("catalog-selection.v1", "asset-selection.v1", "asset-search.v1").contains(id))),
                "Invalid node artifact contract");
        }
        if (value.containsKey(NATIVE_BUSINESS_NODE)) {
            CodingProtocol.require("GENERIC".equals(value.get(NATIVE_TASK_KIND))
                && value.get(NATIVE_BUSINESS_NODE) instanceof String node
                && Set.of("CATALOG_SELECTION", "PARAMETER_BINDING").contains(node)
                && !value.containsKey("publishedTemplate") && !value.containsKey("internetSearch")
                && !value.containsKey("documentSearch") && !value.containsKey("marketSearch"), "Invalid Native business node");
        }
        if (value.containsKey(NATIVE_EXECUTION_CATALOG)) {
            CodingProtocol.require(isInterpretationPlanning(value)
                && value.get(NATIVE_EXECUTION_CATALOG) instanceof Map<?, ?> catalog
                && (catalog.keySet().equals(Set.of("businessTaskId", "agentId", "tools", "version"))
                    || catalog.keySet().equals(Set.of("businessTaskId", "agentId", "tools", "version", "orderedTools")))
                && "authorized_catalog.v1".equals(catalog.get("version"))
                && catalog.get("businessTaskId") instanceof String task && task.matches("[A-Za-z0-9_.:-]{1,160}")
                && catalog.get("agentId") instanceof String agent && agent.matches("[A-Za-z0-9_.:-]{1,160}")
                && catalog.get("tools") instanceof Map<?, ?> tools && !tools.isEmpty() && tools.size() <= 64
                && tools.entrySet().stream().allMatch(entry -> entry.getKey() instanceof String tool
                    && tool.matches("[A-Za-z0-9_-]{1,128}") && entry.getValue() instanceof String revision
                    && revision.matches("[0-9]{1,19}"))
                && (!catalog.containsKey("orderedTools")
                    || catalog.get("orderedTools") instanceof List<?> ordered && !ordered.isEmpty()
                        && ordered.stream().allMatch(tools::containsKey)
                        && new java.util.HashSet<>(ordered).size() == ordered.size()), "Invalid Native execution catalog");
        }
        if (value.containsKey(SOURCE_ONLY_WORKSPACE)) {
            CodingProtocol.require(Boolean.TRUE.equals(value.get(SOURCE_ONLY_WORKSPACE))
                && "GENERIC".equals(value.get(NATIVE_TASK_KIND)), "Invalid offline source workspace");
        }
        if(value.containsKey(NATIVE_TASK_KIND)) {
            CodingProtocol.require(value.get(NATIVE_TASK_KIND) instanceof String kind&&Set.of(DATA_ANALYSIS,"GENERIC",INTERPRETATION_PLANNING).contains(kind),
                "Unknown Native task kind");
            CodingProtocol.require(DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND))==(value.containsKey(DELIVERY_RULES)||value.containsKey(NATIVE_ANALYSIS_TEXT)),
                "Native analysis requires frozen delivery rules");
        }
        if(value.containsKey(DELIVERY_RULES)) {
            CodingProtocol.require(DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND))
                &&value.get(DELIVERY_RULES) instanceof List<?> rules&&!rules.isEmpty()&&rules.size()<=6,
                "Invalid Native delivery rules");
        }
        if (value.containsKey(REPORT_EVIDENCE_INDEX)) {
            CodingProtocol.require(DATA_ANALYSIS.equals(value.get(NATIVE_TASK_KIND))
                && value.get(REPORT_EVIDENCE_INDEX) instanceof Map<?, ?> index
                && index.keySet().equals(Set.of("assetId", "sha256", "size"))
                && index.get("assetId") instanceof String assetId && !assetId.isBlank() && assetId.length() <= 256
                && index.get("sha256") instanceof String hash && hash.matches("[a-f0-9]{64}")
                && index.get("size") instanceof Number size && size.longValue() > 0 && size.longValue() <= 2L * 1024 * 1024,
                "Invalid Native report evidence index");
        }
        if(value.containsKey("analysisMetadataPath")){
            CodingProtocol.require(value.get("analysisMetadataPath") instanceof String path
                &&path.matches("input/data/[0-9]{1,2}/data-supply-manifest\\.json"),"Invalid analysis metadata path");
        }
        if(value.containsKey("analysisSchemaInInventory")){
            CodingProtocol.require(value.containsKey("analysisMetadataPath")
                &&Boolean.TRUE.equals(value.get("analysisSchemaInInventory")),"Analysis result schema requires a frozen inventory");
        }
        if(value.containsKey("analysisResultSchemaPath")){
            CodingProtocol.require(value.containsKey("analysisMetadataPath")
                &&value.get("analysisResultSchemaPath") instanceof String path
                &&path.matches("input/data/[0-9]{1,2}/result-schema[.]json"),"Invalid legacy analysis result schema path");
        }
        if(value.containsKey("analysisReportLanguage")){
            CodingProtocol.require(isNativeAnalysis(value)
                &&value.get("analysisReportLanguage") instanceof String language&&language.length()<=64
                &&language.matches("AUTO|[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*"),"Invalid analysis report language");
        }
        if(value.containsKey("documentSearch")){
            CodingProtocol.require(value.get("documentSearch") instanceof Map<?,?>,"Document capability required");
            var p=(Map<?,?>)value.get("documentSearch");
            CodingProtocol.require(p.keySet().equals(Set.of("schemaVersion","agentId","toolName","explicitlyRequested"))
                &&"runtime_os.document_search.v1".equals(p.get("schemaVersion"))
                &&"mcp_chatchat_mcp_server_document_search".equals(p.get("toolName"))
                &&p.get("agentId") instanceof String agent&&!agent.isBlank()&&agent.length()<=256
                &&p.get("explicitlyRequested") instanceof Boolean,"Invalid document capability");
        }
        if (value.containsKey("businessResources")) {
            CodingProtocol.require(!isInterpretationPlanning(value) && !value.containsKey(SOURCE_ONLY_WORKSPACE)
                && !value.containsKey(NATIVE_BUSINESS_NODE) && !value.containsKey(NODE_ARTIFACT_CONTRACT)
                && !value.containsKey(PUBLISHED_ANALYSIS_PROGRAM) && !value.containsKey(NATIVE_FROZEN_REPLAY)
                && value.get("businessResources") instanceof Map<?,?> grant
                && grant.keySet().equals(Set.of("agentId","releaseId","resources"))
                && grant.get("agentId") instanceof String id && !id.isBlank() && id.length() <= 256
                && grant.get("releaseId") instanceof String release && !release.isBlank() && release.length() <= 256
                && grant.get("resources") instanceof Map<?,?> pins && !pins.isEmpty() && pins.size() <= 256
                && pins.entrySet().stream().allMatch(e -> e.getKey() instanceof String key && key.length() <= 280
                    && e.getValue() instanceof String hash && hash.matches("[a-f0-9]{64}")), "Invalid business resources");
        }
        if (value.containsKey("marketSearch")) {
            CodingProtocol.require(!isInterpretationPlanning(value) && !value.containsKey(SOURCE_ONLY_WORKSPACE)
                && value.get("marketSearch") instanceof Map<?, ?> profile
                && profile.keySet().equals(Set.of("schemaVersion", "agentId", "explicitlyRequested"))
                && "runtime_os.market_search.v1".equals(profile.get("schemaVersion"))
                && profile.get("agentId") instanceof String agent && !agent.isBlank() && agent.length() <= 256
                && profile.get("explicitlyRequested") instanceof Boolean, "Invalid financial data capability");
        }
        if(value.containsKey("internetAvailability")){
            CodingProtocol.require(value.get("internetAvailability") instanceof Map<?,?>,"Internet availability status required");
            var p=(Map<?,?>)value.get("internetAvailability");
            CodingProtocol.require(p.keySet().equals(Set.of("schemaVersion","status","reasonCode","serviceChecked","toolsAvailable"))
                &&"runtime_os.internet.availability.v1".equals(p.get("schemaVersion"))
                &&p.get("status") instanceof String status&&Set.of("AVAILABLE","UNAVAILABLE","UNKNOWN").contains(status)
                &&p.get("reasonCode") instanceof String code&&code.matches("[A-Z_]{1,64}")
                &&Boolean.FALSE.equals(p.get("serviceChecked"))&&p.get("toolsAvailable") instanceof Boolean,
                "Invalid Internet availability status");
            boolean available="AVAILABLE".equals(p.get("status"));
            CodingProtocol.require(available==Boolean.TRUE.equals(p.get("toolsAvailable"))&&(!available||value.containsKey("internetSearch")),
                "Availability cannot grant an Internet capability");
        }
        if(value.containsKey("internetSearch")){
            CodingProtocol.require(value.get("internetSearch") instanceof Map<?,?>,"Internet capability required");var p=(Map<?,?>)value.get("internetSearch");
            var required=Set.of("schemaVersion","modelName","modelRevision","providerId","providerRevision","agentId","explicitlyRequested");
            var allowed=new HashSet<>(required);allowed.add("providers");
            CodingProtocol.require(p.keySet().containsAll(required)&&allowed.containsAll(p.keySet())
                &&"runtime_os.internet.v1".equals(p.get("schemaVersion"))&&p.get("modelRevision") instanceof Number m&&m.longValue()>0
                &&p.get("providerRevision") instanceof Number r&&r.longValue()>0&&p.get("explicitlyRequested") instanceof Boolean,"Invalid Internet capability");
            for(String k:List.of("modelName","agentId","providerId"))CodingProtocol.require(p.get(k) instanceof String s&&!s.isBlank()&&s.length()<=256,"Invalid Internet identity");
            if(p.containsKey("providers")){
                CodingProtocol.require(p.get("providers") instanceof List<?> list&&!list.isEmpty()&&list.size()<=16,"Invalid Internet providers");
                var ids=new HashSet<String>();var list=(List<?>)p.get("providers");
                for(Object item:list){
                    CodingProtocol.require(item instanceof Map<?,?>,"Invalid Internet provider");var provider=(Map<?,?>)item;
                    CodingProtocol.require(provider.keySet().containsAll(Set.of("id","name","revision"))
                        &&Set.of("id","name","revision","supportsNews","supportsLanguageFilter").containsAll(provider.keySet())
                        &&provider.get("id") instanceof String id&&id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")&&ids.add(id)
                        &&provider.get("name") instanceof String name&&!name.isBlank()&&name.length()<=128
                        &&provider.get("revision") instanceof Number revision&&revision.longValue()>0,"Invalid Internet provider binding");
                    for(String flag:List.of("supportsNews","supportsLanguageFilter"))if(provider.containsKey(flag))
                        CodingProtocol.require(provider.get(flag) instanceof Boolean,"Invalid Internet provider feature");
                }
                var first=(Map<?,?>)list.get(0);
                CodingProtocol.require(Objects.equals(first.get("id"),p.get("providerId"))&&((Number)first.get("revision")).longValue()==((Number)p.get("providerRevision")).longValue(),"Invalid primary Internet provider");
            }
        }
        if(value.containsKey("knowledgeExploration")) {
            CodingProtocol.require(value.get("knowledgeExploration") instanceof Map<?,?>, "Knowledge profile required");
            var profile=(Map<?,?>)value.get("knowledgeExploration");
            CodingProtocol.require(profile.keySet().containsAll(Set.of("schemaVersion","agentId"))
                && Set.of("schemaVersion","agentId","resourceIds","explicitlyRequested").containsAll(profile.keySet())
                && "runtime_os.knowledge.v1".equals(profile.get("schemaVersion"))
                && profile.get("agentId") instanceof String id && !id.isBlank() && id.length()<=256,
                "Invalid knowledge exploration profile");
            if(profile.containsKey("explicitlyRequested"))CodingProtocol.require(profile.get("explicitlyRequested") instanceof Boolean,"Invalid explicit resource choice");
            if(profile.containsKey("resourceIds"))CodingProtocol.require(profile.get("resourceIds") instanceof List<?> ids&&ids.size()<=4
                &&new HashSet<>(ids).size()==ids.size()&&ids.stream().allMatch(id->id instanceof String&&com.chatchat.common.retrieval.AgentResourcePolicy.IDS.contains(id)),"Invalid logical resource set");
        }
        if(value.containsKey("analysisInstructions"))CodingProtocol.require(
            value.get("analysisInstructions") instanceof List<?> rules && !rules.isEmpty() && rules.size()<=16
                && rules.stream().allMatch(rule->rule instanceof String text && text.length()<=12000),
            "Invalid Runtime analysis instructions");
        if(value.containsKey("codeProject"))PythonCodeProject.fromContext(value.get("codeProject"));
        if(value.containsKey("analysisResultMode"))CodingProtocol.require("TEXT_OR_CODE".equals(value.get("analysisResultMode")),"Invalid analysis result mode");
        if(value.containsKey("scriptPurpose"))CodingProtocol.require(value.get("scriptPurpose") instanceof String purpose
            &&!purpose.isBlank()&&purpose.length()<=512,"Invalid script business purpose");
        if (value.containsKey("pythonEnvironment")) {
            CodingProtocol.require(value.get("pythonEnvironment") instanceof Map<?,?>, "Python environment snapshot required");
            var env = (Map<?,?>) value.get("pythonEnvironment");
            CodingProtocol.require(env.keySet().stream().allMatch(Set.of("environmentId", "environmentVersion", "dockerImage",
                "imageDigest", "pythonVersion", "packages", "source", "assetId")::contains), "Unknown Python environment field");
            CodingProtocol.require(env.get("environmentId") instanceof String id && !id.isBlank(), "Python environment identity required");
            CodingProtocol.require(env.get("environmentVersion") instanceof Number n && n.longValue() > 0, "Python environment version required");
            if (env.containsKey("imageDigest")) CodingProtocol.require(env.get("imageDigest") instanceof String digest
                && digest.matches("sha256:[0-9a-f]{64}"), "Invalid Python image digest");
        }
        if(value.containsKey("codingLifecycle")) {
            CodingProtocol.require(value.get("codingLifecycle") instanceof Map<?,?>,"Code lifecycle policy required");
            var policy=(Map<?,?>)value.get("codingLifecycle");
            CodingProtocol.require(policy.keySet().equals(Set.of("schemaVersion","patchOnlyAfterFirst"))
                && "runtime_os.code_lifecycle.v1".equals(policy.get("schemaVersion"))
                && Boolean.TRUE.equals(policy.get("patchOnlyAfterFirst")),"Unsupported code lifecycle policy");
        }
        if (value.containsKey(CodingReasoning.CONTEXT_KEY)) CodingReasoning.validate(value.get(CodingReasoning.CONTEXT_KEY));
        VisualReportMode.read(value);
        ReportPresentation.read(value);
        if(value.containsKey("executionProfile")) {
            CodingProtocol.require(value.get("executionProfile") instanceof Map<?,?>,"Coding execution profile required");
            var profile=(Map<?,?>)value.get("executionProfile");
            CodingProtocol.require(profile.keySet().stream().allMatch(Set.of("schemaVersion","complexity","sourceCount","inputRows","selectedModel","providerModel","protocol","implementation","reasoningEffort")::contains)
                && "runtime_os.coding.execution_profile.v1".equals(profile.get("schemaVersion"))
                && profile.get("complexity") instanceof String complexity && Set.of("SIMPLE","COMPLEX").contains(complexity)
                && profile.get("sourceCount") instanceof Number sources && sources.longValue()>=1 && sources.longValue()<=CodingProtocol.MAX_ANALYSIS_SOURCES
                && profile.get("inputRows") instanceof Number rows && rows.longValue()>=0,
                "Invalid Coding execution profile");
            if(profile.containsKey("selectedModel"))CodingProtocol.require(profile.get("selectedModel") instanceof String alias
                && alias.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
                && profile.containsKey("providerModel") && profile.containsKey("protocol")
                && profile.containsKey("implementation"),"Invalid Coding model alias or unfrozen provider identity");
            for(String key:List.of("providerModel","protocol","implementation"))
                if(profile.containsKey(key))CodingProtocol.require(profile.get(key) instanceof String text && text.length()<=512,
                    "Invalid Coding provider identity");
            if(profile.containsKey("reasoningEffort"))CodingProtocol.require(profile.get("reasoningEffort") instanceof String effort
                && Set.of("none","minimal","low","medium","high","xhigh").contains(effort),"Invalid Coding reasoning effort");
        }
        if(value.containsKey("inputFiles")) {
            CodingProtocol.require(value.get("inputFiles") instanceof Map<?,?>,"Input capability descriptor required");
            var input=(Map<?,?>)value.get("inputFiles");
            CodingProtocol.require(input.keySet().equals(Set.of("schemaVersion","format","delivery","manifestFileId","manifestSha256"))
                && CodingInputManifest.VERSION.equals(input.get("schemaVersion")) && "SHARED_DIRECTORY".equals(input.get("delivery"))
                && Set.of("PARQUET","CSV").contains(input.get("format")),"Unsupported input capability descriptor");
            CodingInputManifest.fileId(String.valueOf(input.get("manifestFileId")));CodingInputManifest.hash(String.valueOf(input.get("manifestSha256")));
        }
        CodingProtocol.require("runtime_os.coding.context.v1".equals(value.get("schemaVersion")), "Unknown Coding context version");
        CodingProtocol.require("TASK_SNAPSHOT".equals(value.get("consistency")), "Coding context must be task scoped");
        return freeze(value, 0, "");
    }
    private static Map<String, Object> freeze(Map<?, ?> value, int depth, String path) {
        CodingProtocol.require(depth < 12 && value.size() <= 128, "Coding context is too large");
        Map<String, Object> result = new TreeMap<>();
        value.forEach((key, item) -> {
            CodingProtocol.require(key instanceof String, "Coding context keys must be strings");
            String name = (String) key;
            CodingProtocol.require(!name.toLowerCase(Locale.ROOT).matches(".*(password|secret|api.?key|authorization|credential|baseurl|proxy).*"),
                "Sensitive configuration is forbidden in Coding context");
            result.put(name, freezeValue(item, depth + 1, path+"/"+name.replace("~","~0").replace("/","~1")));
        });
        return Collections.unmodifiableMap(result);
    }
    private static Object freezeValue(Object value, int depth, String path) {
        CodingProtocol.require(depth < 12, "Coding context nesting limit");
        if (value instanceof Map<?, ?> map) return freeze(map, depth, path);
        if (value instanceof List<?> list) {
            if (path.equals("/configuredSkillIds"))
                CodingProtocol.require(list.stream().allMatch(String.class::isInstance), "Invalid configured Skill identities");
            else if (path.equals("/skills/skills"))
                CodingProtocol.require(list.stream().allMatch(Map.class::isInstance), "Invalid Skill capability catalog");
            else CodingProtocol.require(list.size() <= 128, "Coding context list limit");
            // Skill metadata is bounded by the unchanged transport/model budgets,
            // not an arbitrary package count. All nested card safeguards remain.
            return list.stream().map(item -> freezeValue(item, depth + 1, path+"[]")).toList();
        }
        if (value instanceof String text) {
            CodingProtocol.require(text.length() <= 16000, "Coding context text limit");
            return text;
        }
        CodingProtocol.require(value == null || value instanceof Boolean || value instanceof Number,
            "Unsupported Coding context value");
        return value;
    }
}
