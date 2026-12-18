package com.chatchat.agents.orchestration.analysis.dataset;

import com.chatchat.agents.orchestration.analysis.contract.SemanticInsightContractProvider;
import com.chatchat.agents.orchestration.analysis.model.AnalysisSummaryResult;
import com.chatchat.agents.orchestration.analysis.model.DatasetRelationshipPlan;
import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.batch.ToolCallBatchResult;
import com.chatchat.agents.runtime.batch.ToolCallResult;
import com.chatchat.agents.runtime.context.AgentRoleAnalysisContext;
import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import com.chatchat.agents.runtime.plan.InterpretationPlanRuntime;
import com.chatchat.agents.runtime.protocol.RuntimeAnalysisContextProtocol;
import com.chatchat.agents.runtime.protocol.RuntimeResultAnalysisProtocol;
import com.chatchat.agents.runtime.tool.ToolRuntimeService;
import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.common.knowledge.template.matching.TemplateMatchAnalysis;
import com.chatchat.common.runtime.summary.analysis.spi.DataAnalysisSummaryProtocol;
import com.chatchat.agents.runtime.plan.DiscoveryEvidencePolicy;
import com.chatchat.common.tool.ToolMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.chatchat.agents.orchestration.support.AgentValueSupport.*;

/** Projects arbitrary Runtime evidence into governed, relationship-aware analysis datasets. */
public final class AnalysisEvidenceCoordinator {

    private static final Logger log = LoggerFactory.getLogger(AnalysisEvidenceCoordinator.class);
    private static final com.fasterxml.jackson.databind.ObjectReader ENVELOPE_JSON =
        new com.fasterxml.jackson.databind.ObjectMapper().readerFor(Object.class)
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final ToolRegistry toolRegistry;
    private final ToolRuntimeService toolRuntimeService;
    private final StructuredDataProjector structuredDataProjector;
    private final AnalysisRecordChunkPlanner recordChunkPlanner;
    private final int maximumChunkChars;
    private RuntimeAnalysisContextProtocol analysisContextProtocol;
    private RuntimeResultAnalysisProtocol resultAnalysisProtocol;
    private SemanticInsightContractProvider semanticInsightContractProvider;

    public AnalysisEvidenceCoordinator(
        ToolRegistry toolRegistry,
        ToolRuntimeService toolRuntimeService,
        StructuredDataProjector structuredDataProjector,
        AnalysisRecordChunkPlanner recordChunkPlanner,
        int maximumChunkChars,
        RuntimeAnalysisContextProtocol analysisContextProtocol,
        RuntimeResultAnalysisProtocol resultAnalysisProtocol,
        SemanticInsightContractProvider semanticInsightContractProvider
    ) {
        this.toolRegistry = toolRegistry;
        this.toolRuntimeService = toolRuntimeService;
        this.structuredDataProjector = structuredDataProjector;
        this.recordChunkPlanner = recordChunkPlanner;
        this.maximumChunkChars = maximumChunkChars;
        this.analysisContextProtocol = analysisContextProtocol;
        this.resultAnalysisProtocol = resultAnalysisProtocol;
        this.semanticInsightContractProvider = semanticInsightContractProvider;
    }

    public void setProtocols(RuntimeAnalysisContextProtocol contextProtocol,
                             RuntimeResultAnalysisProtocol resultProtocol) {
        if (contextProtocol != null) this.analysisContextProtocol = contextProtocol;
        if (resultProtocol != null) this.resultAnalysisProtocol = resultProtocol;
    }

    public void setSemanticInsightContractProvider(SemanticInsightContractProvider provider) {
        if (provider != null) this.semanticInsightContractProvider = provider;
    }

    private boolean isRoutingDiscovery(String toolName) {
        return toolRegistry != null && toolName != null
            && DiscoveryEvidencePolicy.discovery(toolRegistry.getWorkflowRole(toolName));
    }

    public Projection project(InterpretationPlanRuntime.ExecutionResult result) {
        return project(result, Map.of());
    }

    public Projection project(InterpretationPlanRuntime.ExecutionResult result,
                              Map<String, Object> runtimeAttributes) {
        if (result == null || result.steps() == null) return new Projection(List.of(), List.of());
        Map<String, Map<String, Object>> templateMatches = templateRequirementMatches(result.steps());
        List<Dataset> datasets = new ArrayList<>();
        List<Map<String, Object>> excluded = new ArrayList<>();
        for (InterpretationPlanRuntime.StepExecution step : result.steps()) {
            if (step == null) continue;
            // final_answer is a presentation artifact assembled from evidence. Feeding it back
            // into business-data analysis creates a circular source (final_answer#payload) and
            // can turn synthesis caveats into apparent observations.
            if ("final_answer".equalsIgnoreCase(step.actionType())) continue;
            String stepReference = firstNonBlank(step.toolName(),
                "plan-step-" + (step.stepId() == null ? "unknown" : step.stepId()));
            Object resolved = isRoutingDiscovery(step.toolName()) ? step.output() : resolveEvidenceData(step);
            // A failed parent batch still owns authoritative child outcomes (including blocks).
            if (!step.success() && !(resolved instanceof ToolCallBatchResult)) {
                if (step.toolName() != null && !step.toolName().isBlank()
                    && !isRoutingDiscovery(step.toolName())) {
                    excluded.add(metadataOf("datasetReference", stepReference,
                        "toolName", step.toolName(), "reason", "SOURCE_EXECUTION_FAILED",
                        "accountingStatus", "FAILED", "executionStatus", "FAILED",
                        "error", firstNonBlank(step.errorMessage(), "tool execution failed")));
                }
                continue;
            }
            if (isRoutingDiscovery(step.toolName())) continue;
            if (resolved instanceof ToolCallBatchResult batch) {
                for (ToolCallResult child : batch.results()) {
                    if (isRoutingDiscovery(child.toolName())) continue;
                    String templateReference = firstNonBlank(child.templateId(),
                        firstNonBlank(child.templateCode(), "result"));
                    // One template may be invoked for multiple entity bindings. A template-only
                    // reference would collapse those datasets during deduplication and allow facts
                    // from different subjects to contaminate one another. Batch call identity is
                    // therefore part of the dataset partition, without interpreting business fields.
                    String reference = child.callId() == null || child.callId().isBlank()
                        ? templateReference : templateReference + "#" + child.callId();
                    if (!"SUCCESS".equalsIgnoreCase(child.status())) {
                        String reason = switch (firstNonBlank(child.status(), "").toUpperCase(Locale.ROOT)) {
                            case "BLOCKED" -> "SOURCE_EXECUTION_BLOCKED";
                            case "NOT_EXECUTED", "SKIPPED" -> "SOURCE_NOT_EXECUTED";
                            case "CANCELLED" -> "SOURCE_EXECUTION_CANCELLED";
                            default -> "SOURCE_EXECUTION_FAILED";
                        };
                        excluded.add(metadataOf("datasetReference", reference,
                            "toolName", child.toolName(), "reason", reason,
                            "accountingStatus", "SOURCE_EXECUTION_FAILED".equals(reason) ? "FAILED" : "EXCLUDED",
                            "executionStatus", child.status(),
                            "invoked", child.invoked(),
                            "error", child.error()));
                        continue;
                    }
                    if (!child.evidenceUsable()) {
                        excluded.add(metadataOf("datasetReference", reference,
                            "toolName", child.toolName(), "reason", "SOURCE_EVIDENCE_UNUSABLE",
                            "accountingStatus", "EXCLUDED", "executionStatus", child.status()));
                        continue;
                    }
                    List<Dataset> childDatasets = outputDatasets(
                        child.output(), reference, toolMetadata(child.toolName()));
                    if (childDatasets.isEmpty()) {
                        excluded.add(metadataOf("datasetReference", reference,
                            "toolName", child.toolName(), "reason", unavailableDataReason(child.output()),
                            "accountingStatus", "EXCLUDED", "executionStatus", child.status()));
                    } else {
                        datasets.addAll(withParameterBinding(withTemplateRequirementMatch(childDatasets,
                            firstNonBlank(child.templateId(), child.templateCode()), templateMatches),step,child));
                    }
                }
                continue;
            }
            if (step.toolName() == null || step.toolName().isBlank()
                || isRoutingDiscovery(step.toolName())) continue;
            List<Dataset> stepDatasets = withParameterBinding(withTemplateRequirementMatch(
                outputDatasets(resolved, step.toolName(), toolMetadata(step.toolName())),
                null, templateMatches),step,null);
            if (stepDatasets.isEmpty()) {
                excluded.add(metadataOf("datasetReference", stepReference,
                    "toolName", step.toolName(), "reason", unavailableDataReason(resolved),
                    "accountingStatus", "EXCLUDED", "executionStatus", "SUCCESS"));
            } else {
                datasets.addAll(stepDatasets);
            }
        }
        List<Dataset> scopedDatasets = datasets.stream()
            .map(dataset -> new Dataset(dataset.reference(),
                com.chatchat.agents.runtime.context.SkillAnalysisContext.attach(
                    AgentRoleAnalysisContext.attach(dataset.analysisContext(), runtimeAttributes), runtimeAttributes),
                dataset.handle()))
            .toList();
        List<Dataset> projected = uniqueReferences(deduplicateRepeatedExecutions(scopedDatasets));
        log.info("Runtime business dataset projection: successfulStepCount={}, datasetCount={}, "
                + "excludedCount={}, datasetReferences={}",
            result.steps().stream().filter(step -> step != null && step.success()).count(),
            projected.size(), excluded.size(), projected.stream().map(Dataset::reference).toList());
        return new Projection(projected, List.copyOf(excluded));
    }

    /** Preserve the execution target even when a template has no parameter audit. */
    private List<Dataset> withParameterBinding(List<Dataset> datasets, InterpretationPlanRuntime.StepExecution step, ToolCallResult result) {
        String callId = result == null ? null : result.callId();
        String assetId = result == null ? null : result.assetId();
        String label = result == null ? null : result.assetDisplayName();
        boolean named = assetId != null && !assetId.isBlank() && label != null && !label.isBlank() && label.length() <= 256;
        Map<String,Object> input=map(step.metadata().get("resolvedInput"));
        if(callId!=null && input.get("calls") instanceof Iterable<?> calls) {
            Map<String,Object> child=Map.of();
            for(Object raw:calls) {
                Map<String,Object> call=map(raw);
                if(callId.equals(call.get("callId"))) {child=map(call.get("arguments"));break;}
            }
            input=child;
        }
        Map<String,Object> audit=map(input.get(com.chatchat.agents.runtime.toolcall.TemplateInvocationBridge.BINDING_AUDIT));
        if(audit.isEmpty() && !named)return datasets;
        String target=firstNonBlank(assetId,firstNonBlank(
            java.util.Objects.toString(map(input.get("executionContext")).get("assetId"),""),
            java.util.Objects.toString(map(input.get("runtimeTemplateBinding")).get("assetId"),"")));
        return datasets.stream().map(dataset->{
            var context=new LinkedHashMap<>(dataset.analysisContext());
            if (named) {
                var source = new LinkedHashMap<>(map(context.get("source")));
                if (assetId.equals(source.getOrDefault("assetId", assetId))) {
                    source.put("assetDisplayName", label.strip());
                    context.put("source", source);
                }
            }
            if (!audit.isEmpty()) context.put("templateParameterBinding",audit);
            if(audit.get("templateId") instanceof String id && !id.isBlank() && step.toolName()!=null) {
                context.putIfAbsent("sourceTemplateId",id);
                context.put("executionTargetId",target==null?"":target);
                context.put("executionTool",step.toolName());
            }
            if("REQUIRES_SCOPE_VERIFICATION".equals(audit.get("scopeStatus")))context.put("businessScopeVerified",false);
            return new Dataset(dataset.reference(),context,dataset.handle());
        }).toList();
    }

    private List<Dataset> deduplicateRepeatedExecutions(List<Dataset> datasets) {
        Map<String, Dataset> unique = new LinkedHashMap<>();
        for (Dataset dataset : datasets) {
            if (dataset == null || (dataset.recordCount() == 0 && !Boolean.TRUE.equals(dataset.analysisContext().get("sourceVerifiedEmpty")))) continue;
            String key = dataset.reference() + "\n" + dataset.handle().contentSha256();
            unique.putIfAbsent(key, dataset);
        }
        return List.copyOf(unique.values());
    }

    public static Dataset supplyStatusDataset(InterpretationPlanRuntime.ExecutionResult result, GovernanceIsolationScope scope,
            List<Map<String,Object>> exclusions) {
        List<Map<String,Object>> operations=new ArrayList<>();
        if(result!=null) for(var step:result.steps()) {
            var call=step.toolExecution();
            Boolean toolSucceeded=call==null||call.output()==null?null:call.output().isSuccess();
            operations.add(metadataOf("stepId",step.stepId(),"toolName",step.toolName(),
                "stepCompleted",step.success(),"toolResultSucceeded",toolSucceeded,
                "toolExecutionOutcome",call==null?null:call.outcome(),
                "mcpDiscoverySucceeded",step.metadata().get("mcpDiscoverySucceeded"),
                "modelDecision",step.metadata().get("modelCandidateDecision"),
                "selectionStatus",step.metadata().get("candidateSelectionStatus"),
                "modelSelectedTemplateIds",step.metadata().get("modelSelectedTemplateIds"),
                "error",step.errorMessage()));
        }
        Map<String,Object> status=metadataOf("recordType","DATA_SUPPLY_STATUS","businessDataAvailable",false,
            "operations",List.copyOf(operations),"excludedSources",exclusions);
        status.put("dataSupply",DataSupplyStatus.describe(result,List.of(),exclusions));
        String reference="supply-status:"+scope.runId();
        return new Dataset(reference,Map.of("recordType","DATA_SUPPLY_STATUS",
            "businessData",false,"source",Map.of("kind","RUNTIME_SUPPLY_STATUS")),List.of(status));
    }

    public DatasetRelationshipPlan relationshipPlan(
        List<Dataset> datasets,
        DataAnalysisSummaryProtocol<AnalysisSummaryResult, GovernanceIsolationScope> protocol
    ) {
        Map<String, Long> counts = datasets.stream().collect(java.util.stream.Collectors.groupingBy(
            Dataset::reference, LinkedHashMap::new, java.util.stream.Collectors.counting()));
        DatasetReferenceSequence references = new DatasetReferenceSequence(
            datasets.stream().map(Dataset::reference).toList());
        List<DatasetRelationshipPlan.Dataset> governed = new ArrayList<>();
        for (Dataset dataset : datasets) {
            String reference = references.next(dataset.reference());
            Map<String, Object> context = protocol.govern(
                reference, dataset.analysisContext(), dataset.records());
            if (counts.getOrDefault(dataset.reference(), 0L) > 1L) {
                context = withOccurrenceRelationship(context, dataset.reference());
            }
            governed.add(new DatasetRelationshipPlan.Dataset(reference, context));
        }
        return DatasetRelationshipPlan.create(governed);
    }

    public SemanticInsightContractProvider.Resolution resolveSemanticInsights(
        GovernanceIsolationScope scope, String datasetReference, Map<String, Object> governedContext,
        Map<String, Object> runtimeAttributes, Map<String, Object> metadata
    ) {
        Map<String, Object> attributes = runtimeAttributes == null ? Map.of() : runtimeAttributes;
        List<String> requestedIds = stringList(firstObject(attributes,
            "semanticInsightContractIds", "semantic_insight_contract_ids"));
        boolean requested = !requestedIds.isEmpty() || booleanValue(firstObject(attributes,
            "semanticInsightRequested", "semantic_insight_requested"));
        Map<String, Object> source = map(governedContext == null ? null : governedContext.get("source"));
        String toolName = firstNonBlank(stringValue(source.get("remoteToolName")),
            firstNonBlank(stringValue(source.get("toolName")), stringValue(source.get("id"))));
        String agentId = firstNonBlank(stringValue(attributes.get("agentId")),
            stringValue(attributes.get("agent_id")));
        String taskType = firstNonBlank(metadata == null ? null : stringValue(metadata.get("taskType")),
            stringValue(attributes.get("taskType")));
        return semanticInsightContractProvider.resolve(new SemanticInsightContractProvider.Request(
            scope == null ? null : scope.tenantId(), agentId, taskType, toolName,
            datasetReference, requested, requestedIds));
    }

    public boolean hasTraceableEvidence(AnalysisSummaryResult summary) {
        if (summary == null || summary.evidence() == null) return false;
        Map<String, Object> evidence = summary.evidence();
        return DataAnalysisSummaryProtocol.EVIDENCE_SCHEMA_VERSION.equals(evidence.get("schemaVersion"))
            && !firstNonBlank(stringValue(evidence.get("evidenceId")), "").isBlank()
            && !firstNonBlank(stringValue(evidence.get("contentSha256")), "").isBlank()
            && booleanValue(evidence.get("rawReplayAvailable"));
    }

    public boolean requiresRawReplay(AnalysisSummaryResult summary) {
        if (!hasTraceableEvidence(summary)) return true;
        Map<String, Object> evidence = summary.evidence();
        return !booleanValue(evidence.get("structured"))
            || booleanValue(evidence.get("rawReplayRecommended"))
            || !booleanValue(evidence.get("factRecordCoverageComplete"))
            || !booleanValue(evidence.get("sourceComplete"))
            || collectionSize(evidence.get("conflicts")) > 0
            || intValue(evidence.get("rejectedFactCount"), 0) > 0;
    }

    public Object resolveEvidenceData(InterpretationPlanRuntime.StepExecution step) {
        if (step == null) return null;
        Object data = step.output();
        if (data instanceof ToolCallBatchResult batch) {
            return toolRuntimeService.resolveBatchOutputForEvidenceReview(batch);
        }
        return step.toolExecution() == null
            ? data : toolRuntimeService.resolveOutputForEvidenceReview(step.toolExecution().output());
    }

    public List<String> valueGroup(Map<String, Object> record, String question) {
        return recordChunkPlanner.valueGroup(record, question);
    }

    private String unavailableDataReason(Object output) {
        return unresolvedExternalizedOutput(output) ? "FULL_SOURCE_OUTPUT_UNAVAILABLE" : "NO_PROJECTED_CONTENT";
    }

    private boolean unresolvedExternalizedOutput(Object output) {
        Map<String, Object> data = map(output);
        return (Boolean.TRUE.equals(data.get("outputExternal"))
                || Boolean.TRUE.equals(data.get("runtimeReviewAvailable")))
            && (Boolean.TRUE.equals(data.get("outputTruncated"))
                || Boolean.TRUE.equals(data.get("summaryTruncated")));
    }

    private List<Dataset> outputDatasets(Object output, String reference, ToolMetadata metadata) {
        if (unresolvedExternalizedOutput(output)) return List.of();
        Map<String,Object> envelope=sqlEnvelope(output);
        Map<String, Object> rootContext = sourceContext(reference, metadata, output, envelope);
        if ("sql_result.v1".equals(envelope.get("dataSchema"))
                && map(envelope.get("data")).get("rows") instanceof List<?> empty && empty.isEmpty()) {
            // An incomplete/failed empty SQL result is unavailable evidence. Its
            // transport envelope must never become a countable business record.
            return sqlDatasets(envelope,reference,rootContext);
        }
        var declared=resultAnalysisProtocol.analysisResult(reference,output,Math.max(1_000,maximumChunkChars-2_000),false);
        List<Dataset> typed = handleDatasets(declared,reference,rootContext);
        if (!typed.isEmpty() || declared!=null && java.util.Set.of("EMPTY","ERROR_PAGE").contains(declared.evidenceRole())) return typed;
        List<Dataset> sets = governedProjection(output, reference, rootContext, false);
        if (!sets.isEmpty()) return sets;
        sets = sqlDatasets(output, reference, rootContext);
        if (!sets.isEmpty()) return sets;
        sets = structuredDatasets(output, reference, rootContext);
        if (!sets.isEmpty()) return sets;
        List<Map<String, Object>> records = protocolRecords(output);
        if (!records.isEmpty()) return List.of(new Dataset(reference, rootContext, records));
        sets = structuredDataProjector.project(output).stream()
            .map(dataset -> new Dataset(reference + dataset.path(), rootContext, dataset.rows())).toList();
        if (!sets.isEmpty()) return deduplicate(sets);
        typed = governedHandleProjection(output, reference, rootContext, true);
        return !typed.isEmpty() ? typed : governedProjection(output, reference, rootContext, true);
    }

    /** Only complete governed execution evidence can finish a technical step.
     * Business scope and conclusions are still evaluated against the report. */
    public boolean completeTemplateResult(InterpretationPlanRuntime.StepExecution step) {
        if (!step.success() || step.output() instanceof ToolCallBatchResult) return false;
        var output=resolveEvidenceData(step);
        if(output==null || unresolvedExternalizedOutput(output)) return false;
        var envelope=sqlEnvelope(output);
        var receipt=output instanceof com.chatchat.common.mcp.runtime.McpAnalysisPayload payload
            ? payload.toMap() : map(output);
        if(sourceIncomplete(receipt) || sourceIncomplete(envelope)
                || Boolean.FALSE.equals(envelope.get("success")) || Boolean.FALSE.equals(receipt.get("success"))) return false;
        var complete=map(receipt.get("completeness"));
        var data=map(envelope.get("data"));
        if (Boolean.TRUE.equals(complete.get("gatewayTruncated")) || Boolean.TRUE.equals(complete.get("truncated"))
                || !Boolean.TRUE.equals(complete.get("complete")) && !Boolean.TRUE.equals(data.get("complete"))
                && !Boolean.TRUE.equals(envelope.get("complete"))) return false;
        return !data.isEmpty() || envelope.get("data") instanceof List<?> rows && !rows.isEmpty();
    }

    private Map<String, Object> sourceContext(String reference, ToolMetadata metadata, Object output,
                                              Map<String, Object> envelope) {
        var context = sqlExecutionParameterContext(analysisContextProtocol.adapt(reference, metadata, output), envelope);
        var transport = output instanceof com.chatchat.common.mcp.runtime.McpAnalysisPayload payload
            ? payload.toMap() : map(output);
        var cursor = map(map(transport.get("runtimeMetadata")).get("dataSupplyCursor"));
        boolean incomplete = sourceIncomplete(transport) || sourceIncomplete(envelope);
        boolean declaredComplete = Boolean.TRUE.equals(map(envelope.get("data")).get("complete"))
            || Boolean.TRUE.equals(envelope.get("complete")) || Boolean.TRUE.equals(transport.get("complete"))
            || Boolean.TRUE.equals(map(transport.get("completeness")).get("complete"));
        if (cursor.isEmpty() && !incomplete && !declaredComplete) return context;
        var result = new LinkedHashMap<>(context);
        if (!cursor.isEmpty()) result.put("dataSupplyCursor", cursor);
        if (incomplete || declaredComplete) result.put("sourceComplete", !incomplete);
        return result;
    }

    private boolean sourceIncomplete(Map<String, Object> envelope) {
        Map<String, Object> data = map(envelope.get("data"));
        Map<String, Object> limits = map(data.get("outputLimits"));
        return hasIncompleteReceipt(envelope) || hasIncompleteReceipt(data)
            || Boolean.FALSE.equals(limits.get("fullAggregateAvailable"))
            || Boolean.TRUE.equals(limits.get("stdoutTruncated"))
            || Boolean.TRUE.equals(limits.get("stderrTruncated"))
            || Boolean.TRUE.equals(map(data.get("bodyCompleteness")).get("gatewayTruncated"))
            || hasMorePages(map(data.get("body")).get("pagination"))
            || maps(firstNonNull(data.get("results"), data.get("resultSets"))).stream()
                .anyMatch(result -> Boolean.TRUE.equals(result.get("possiblyTruncated")));
    }

    private boolean hasIncompleteReceipt(Map<String, Object> receipt) {
        return "PARTIAL".equalsIgnoreCase(String.valueOf(receipt.get("status")))
            || "PREVIEW".equalsIgnoreCase(String.valueOf(receipt.get("status")))
            || Boolean.TRUE.equals(receipt.get("preview"))
            || Boolean.FALSE.equals(receipt.get("sourceComplete"))
            || Boolean.FALSE.equals(receipt.get("complete"))
            || Boolean.TRUE.equals(receipt.get("possiblyTruncated"))
            || Boolean.TRUE.equals(receipt.get("hasMore"))
            || Boolean.FALSE.equals(map(receipt.get("completeness")).get("complete"))
            || hasMorePages(receipt.get("pagination"));
    }

    private boolean hasMorePages(Object pagination) {
        return pagination instanceof com.chatchat.common.mcp.service.McpPaginationResult page
            ? page.hasMore() : Boolean.TRUE.equals(map(pagination).get("hasMore"));
    }

    private Map<String,Object> sqlExecutionParameterContext(Map<String,Object> context,Map<String,Object> envelope) {
        if(!"sql_result.v1".equals(envelope.get("dataSchema"))
            || !Boolean.TRUE.equals(envelope.get("success")))return context;
        var source=map(envelope.get("sourceMetadata"));var operation=map(source.get("operation"));
        if(!"SQL_QUERY".equals(source.get("executionType")) || !(operation.get("templateId") instanceof String templateId) || templateId.isBlank())return context;
        // Preserve actual producer declarations and executed expressions alongside the rows.
        // Expressions establish calculation lineage, never an unprovided unit/currency or business meaning.
        var result=new LinkedHashMap<>(context);var declaration=new LinkedHashMap<>(map(context.get("source")));
        var business=map(source.get("business"));
        if(business.get("description") instanceof String description && !description.isBlank())declaration.put("description",description);
        if(business.get("name") instanceof String name && !name.isBlank())declaration.put("displayName",name);
        if(map(envelope.get("operation")).get("statement") instanceof String sql && !sql.isBlank()) {
            declaration.put("queryDefinition",sql);declaration.put("queryDefinitionOrigin","MCP_SQL_EXECUTION_RECEIPT");
        }
        var data=map(envelope.get("data"));
        declaration.put("resultComplete",Boolean.TRUE.equals(data.get("complete")) && !Boolean.TRUE.equals(data.get("possiblyTruncated")));
        if(data.get("rowCount") instanceof Number count)declaration.put("returnedRowCount",count);
        result.put("source",declaration);result.put("sourceTemplateId",templateId);
        if(context.containsKey("templateParameterBinding"))return result;
        var diagnostics=map(map(envelope.get("operation")).get("diagnostics"));
        if(!(diagnostics.get("templateParameters") instanceof Map<?,?>))return result;
        var effective=new LinkedHashMap<>(map(diagnostics.get("templateParameters")));
        var schema=map(map(diagnostics.get("templateMetadata")).get("inputSchema"));
        if(schema.get("properties") instanceof Map<?,?> fields)effective.keySet().retainAll(fields.keySet());
        var provenance=new LinkedHashMap<String,Object>();effective.keySet().forEach(key->provenance.put(key,"EXECUTION_RECEIPT"));
        var audit=new LinkedHashMap<String,Object>();audit.put("templateId",templateId);audit.put("effectiveParameters",effective);
        audit.put("parameterSources",provenance);audit.put("scopeStatus","EXECUTION_VALUES_RECORDED");
        if("PREPARED_STATEMENT".equals(diagnostics.get("executionMode"))
            && diagnostics.get("boundParameterNames") instanceof List<?> names
            && names.stream().allMatch(String.class::isInstance)) {
            audit.put("executionMode","PREPARED_STATEMENT");
            audit.put("orderedParameterNames",List.copyOf(names));
        }
        audit.put("userConstraintAlignment","NOT_EVALUATED");audit.put("provenanceSource","MCP_SQL_EXECUTION_RECEIPT");
        audit.put("statementHash",operation.get("statementHash"));audit.put("datasourceId",map(source.get("asset")).get("id"));
        result.put("templateParameterBinding",audit);return result;
    }

    private Map<String,Object> sqlEnvelope(Object output) {
        Object payload=output;
        for (int depth=0;depth<12;depth++) {
            try {
                if (payload instanceof com.fasterxml.jackson.databind.JsonNode node)
                    payload=ENVELOPE_JSON.readValue(node.traverse());
                if (payload instanceof String text) {
                    if (!text.stripLeading().startsWith("{")) return Map.of();
                    payload=ENVELOPE_JSON.readValue(text);
                }
            } catch (java.io.IOException invalidEnvelope) {
                return Map.of(); // Ordinary text retains its existing governed projection.
            }
            if(payload instanceof com.chatchat.common.tool.ToolOutput tool) {
                if(!tool.isSuccess())return Map.of();
                payload=tool.getData();continue;
            }
            // MCP JSON transport serializes nested ToolOutput instances to maps. Do not stop
            // at that transport layer and silently discard the actual SQL declaration/bindings.
            if(payload instanceof Map<?,?> transport && !transport.containsKey("dataSchema")
                && transport.get("success") instanceof Boolean success && transport.containsKey("data")
                && (transport.containsKey("executionTimeMs") || transport.containsKey("exceptionType"))) {
                if(!success)return Map.of();
                payload=transport.get("data");continue;
            }
            String declaredKind=payload instanceof com.chatchat.common.mcp.runtime.McpAnalysisPayload declared
                ? declared.resultKind().name()
                : payload instanceof Map<?,?> declared
                    && com.chatchat.common.mcp.runtime.McpAnalysisPayload.SCHEMA_VERSION.equals(declared.get("schemaVersion"))
                    ? String.valueOf(declared.get("resultKind")) : "";
            if (java.util.Set.of("DOCUMENT","CALCULATION","COMMAND_STREAM","ERROR_PAGE").contains(declaredKind))
                return Map.of(); // Honor explicitly declared text/calculation semantics.
            Object governed=com.chatchat.common.mcp.runtime.McpAnalysisPayload.canonicalData(payload);
            if (governed==payload) return map(payload);
            payload=governed;
        }
        throw new IllegalArgumentException("MCP SQL envelope nesting exceeds the contract limit");
    }

    private List<Dataset> governedHandleProjection(Object output, String reference,
                                                   Map<String, Object> rootContext, boolean fallback) {
        int maximumRecordChars = Math.max(1_000, maximumChunkChars - 2_000);
        var result = resultAnalysisProtocol.analysisResult(
            reference, output, maximumRecordChars, fallback);
        return handleDatasets(result,reference,rootContext);
    }

    private List<Dataset> handleDatasets(com.chatchat.agents.runtime.protocol.RuntimeResultAnalysisAdapter.AnalysisResult result,
            String reference,Map<String,Object> rootContext) {
        if (result == null || result.datasets().isEmpty()) return List.of();
        List<Dataset> sets = new ArrayList<>();
        for (var projected : result.datasets()) {
            if (projected == null || projected.handle().recordCount() == 0
                    && (!projected.handle().recordCountExact()
                        || !Boolean.TRUE.equals(projected.analysisContext().get("sourceVerifiedEmpty")))) continue;
            Map<String, Object> context = new LinkedHashMap<>(projected.analysisContext());
            context.put("sourcePayloadPreservation", metadataOf(
                "sourceSchemaVersion", result.sourceSchemaVersion(),
                "sourcePayloadPreserved", true,
                "authoritativePayloadMutated", false,
                "projectionContainsBusinessDataOnly", true,
                "evidenceRole", result.evidenceRole(),
                "datasetHandle", projected.handle().descriptor()));
            sets.add(new Dataset(firstNonBlank(projected.datasetReference(), reference),
                merge(rootContext, context), projected.handle()));
        }
        return List.copyOf(sets);
    }

    private List<Dataset> governedProjection(Object output, String reference,
                                             Map<String, Object> rootContext, boolean fallback) {
        int maximumRecordChars = Math.max(1_000, maximumChunkChars - 2_000);
        Map<String, Object> projection = fallback
            ? resultAnalysisProtocol.analysisProjection(reference, output, maximumRecordChars)
            : resultAnalysisProtocol.protocolAnalysisProjection(reference, output, maximumRecordChars);
        Map<String, Object> preservation = metadataOf(
            "sourceSchemaVersion", projection.get("sourceSchemaVersion"),
            "sourcePayloadPreserved", projection.get("sourcePayloadPreserved"),
            "sourcePayloadSha256", projection.get("sourcePayloadSha256"),
            "sourcePayloadChars", projection.get("sourcePayloadChars"),
            "authoritativePayloadMutated", projection.get("authoritativePayloadMutated"),
            "projectionContainsBusinessDataOnly", projection.get("projectionContainsBusinessDataOnly"));
        List<Dataset> sets = new ArrayList<>();
        for (Map<String, Object> dataset : maps(projection.get("datasets"))) {
            List<Map<String, Object>> records = maps(dataset.get("records"));
            Map<String, Object> context = new LinkedHashMap<>(map(dataset.get("analysisContext")));
            if (records.isEmpty() && !Boolean.TRUE.equals(context.get("sourceVerifiedEmpty"))) continue;
            context.put("sourcePayloadPreservation", preservation);
            sets.add(new Dataset(firstNonBlank(stringValue(dataset.get("datasetReference")), reference),
                merge(rootContext, context), records));
        }
        return List.copyOf(sets);
    }

    private List<Dataset> structuredDatasets(Object output, String reference,
                                             Map<String, Object> rootContext) {
        Map<String, Object> root = map(output);
        List<Map<String, Object>> containers = new ArrayList<>();
        if (!root.isEmpty()) containers.add(root);
        for (String key : List.of("data", "result", "payload", "structuredContent", "structured_content")) {
            Map<String, Object> nested = map(root.get(key));
            if (!nested.isEmpty()) containers.add(nested);
        }
        for (Map<String, Object> container : containers) {
            List<Map<String, Object>> declared = maps(container.get("structuredData"));
            if (declared.isEmpty()) continue;
            List<Dataset> sets = new ArrayList<>();
            for (int index = 0; index < declared.size(); index++) {
                Map<String, Object> dataset = declared.get(index);
                List<Map<String, Object>> rows = firstRecords(dataset, "records", "rows", "results");
                if (rows.isEmpty()) continue;
                String datasetReference = firstNonBlank(stringValue(firstNonNull(
                    dataset.get("dataset"), dataset.get("id"))), reference + "#dataset-" + (index + 1));
                sets.add(new Dataset(datasetReference,
                    analysisContextProtocol.adaptDataset(rootContext, dataset), rows));
            }
            if (!sets.isEmpty()) return List.copyOf(sets);
        }
        return List.of();
    }

    private List<Dataset> sqlDatasets(Object output, String reference, Map<String, Object> rootContext) {
        Map<String, Object> root = map(output);
        String schema = stringValue(root.get("dataSchema"));
        Map<String, Object> data = map(root.get("data"));
        if ("sql_result.v1".equals(schema)) {
            List<Map<String, Object>> rows = annotateRows(maps(data.get("rows")),
                !booleanValue(data.get("possiblyTruncated")), null, null);
            if (rows.isEmpty() && data.get("rows") instanceof List<?> raw && raw.isEmpty()
                && !Boolean.FALSE.equals(root.get("success")) && root.get("error")==null
                && Boolean.TRUE.equals(data.get("complete")) && !booleanValue(data.get("possiblyTruncated"))
                && data.get("rowCount") instanceof Number count && count.longValue()==0) {
                var emptyContext=new LinkedHashMap<String,Object>(rootContext);
                emptyContext.put("sourceVerifiedEmpty",true);
                emptyContext.put("sourceDataSchema",schema);
                return List.of(new Dataset(reference,emptyContext,List.of()));
            }
            return rows.isEmpty() ? List.of() : List.of(new Dataset(reference, rootContext, rows));
        }
        if (!"sql_script_result.v1".equals(schema)
            && !"database_query_multi_sql_result.v1".equals(schema)
            && !"database_query_workflow_result.v1".equals(schema)) return List.of();
        List<Dataset> sets = new ArrayList<>();
        for (Map<String, Object> result : maps(firstNonNull(data.get("results"), data.get("resultSets")))) {
            Object statement = firstNonNull(result.get("statementIndex"), result.get("executionOrder"));
            Object step = firstNonNull(result.get("stepCode"), result.get("sqlCode"));
            List<Map<String, Object>> rows = annotateRows(maps(result.get("rows")),
                !booleanValue(result.get("possiblyTruncated")), statement, step);
            if (rows.isEmpty()) continue;
            sets.add(new Dataset(reference + "#statement-"
                + firstNonBlank(stringValue(statement), "?"),
                analysisContextProtocol.adaptDataset(rootContext, result), rows));
        }
        return List.copyOf(sets);
    }

    private List<Map<String, Object>> annotateRows(List<Map<String, Object>> rows,
                                                    boolean complete, Object statement, Object step) {
        List<Map<String, Object>> annotated = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            Map<String, Object> row = new LinkedHashMap<>(rows.get(index));
            if (statement != null) row.put("_statementIndex", statement);
            if (step != null) row.put("_stepCode", step);
            row.put("_resultRowIndex", index + 1);
            row.put("sourceComplete", complete);
            annotated.add(Collections.unmodifiableMap(row));
        }
        return List.copyOf(annotated);
    }

    private List<Dataset> deduplicate(List<Dataset> datasets) {
        Map<String, Dataset> unique = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> aliases = new LinkedHashMap<>();
        for (Dataset dataset : datasets) {
            if (dataset == null || (dataset.recordCount() == 0 && !Boolean.TRUE.equals(dataset.analysisContext().get("sourceVerifiedEmpty")))) continue;
            String fingerprint = ModelProtocolJson.sha256Hex(dataset.recordCount()==0
                ? Map.of("reference",dataset.reference(),"handle",dataset.handle().descriptor()) : dataset.handle().descriptor());
            unique.putIfAbsent(fingerprint, dataset);
            aliases.computeIfAbsent(fingerprint, ignored -> new LinkedHashSet<>()).add(dataset.reference());
        }
        List<Dataset> result = new ArrayList<>();
        unique.forEach((fingerprint, dataset) -> {
            List<String> sourceAliases = List.copyOf(aliases.get(fingerprint));
            if (sourceAliases.size() == 1) result.add(dataset);
            else {
                Map<String, Object> context = new LinkedHashMap<>(dataset.analysisContext());
                context.put("sourceAliases", sourceAliases);
                context.put("projectionDeduplicated", true);
                result.add(new Dataset(dataset.reference(), context, dataset.handle()));
            }
        });
        return List.copyOf(result);
    }

    private List<Dataset> withTemplateRequirementMatch(List<Dataset> datasets, String templateId,
        Map<String, Map<String, Object>> matches) {
        if (datasets == null || datasets.isEmpty()) return datasets == null ? List.of() : datasets;
        if(templateId!=null) datasets=datasets.stream().map(dataset->{
            var context=new LinkedHashMap<String,Object>(dataset.analysisContext());
            context.put("sourceTemplateId",templateId);
            return new Dataset(dataset.reference(),context,dataset.handle());
        }).toList();
        if(matches.isEmpty())return datasets;
        Map<String, Object> match = templateId == null
            ? (matches.size() == 1 ? matches.values().iterator().next() : Map.of())
            : matches.getOrDefault(templateId.toLowerCase(Locale.ROOT), Map.of());
        if (match.isEmpty()) return datasets;
        var matchedIds=stringList(match.get("selectedTemplateIds"));
        String effectiveId = templateId == null ? (matchedIds.size()==1?matchedIds.get(0):null) : templateId;
        return datasets.stream().map(dataset -> {
            Map<String, Object> context = new LinkedHashMap<>(dataset.analysisContext());
            context.put(TemplateMatchAnalysis.ANALYSIS_CONTEXT_KEY, match);
            Map<String, Object> current = maps(match.get("templateMatches")).stream()
                .filter(item -> effectiveId != null
                    && effectiveId.equalsIgnoreCase(stringValue(item.get("templateId"))))
                .findFirst().orElse(Map.of());
            if (!current.isEmpty()) {
                List<Map<String, Object>> related = maps(match.get("templateRelationships")).stream()
                    .filter(item -> effectiveId.equalsIgnoreCase(stringValue(item.get("fromTemplateId")))
                        || effectiveId.equalsIgnoreCase(stringValue(item.get("toTemplateId")))).toList();
                if (!related.isEmpty()) {
                    List<Object> relationships = new ArrayList<>();
                    Object declared = context.get("relationships");
                    if (declared instanceof Iterable<?> values) values.forEach(relationships::add);
                    else if (declared != null) relationships.add(declared);
                    relationships.addAll(related);
                    context.put("relationships", List.copyOf(relationships));
                }
            }
            return new Dataset(dataset.reference(), context, dataset.handle());
        }).toList();
    }

    private Map<String, Map<String, Object>> templateRequirementMatches(
        List<InterpretationPlanRuntime.StepExecution> steps) {
        Map<String, Map<String, Object>> matches = new LinkedHashMap<>();
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (InterpretationPlanRuntime.StepExecution step : steps) {
            if (step == null || step.metadata() == null) continue;
            Map<String, Object> analysis = map(step.metadata().get(TemplateMatchAnalysis.ANALYSIS_CONTEXT_KEY));
            if (!analysis.isEmpty()) unique.putIfAbsent(ModelProtocolJson.sha256Hex(analysis), analysis);
        }
        for (Map<String, Object> match : unique.values()) {
            for (String id : stringList(match.get("selectedTemplateIds"))) {
                matches.put(id.toLowerCase(Locale.ROOT), match);
            }
        }
        return Map.copyOf(matches);
    }

    /** Assign delivery identities without dropping distinct content or changing immutable handles. */
    public static List<Dataset> uniqueReferences(List<Dataset> datasets) {
        var counts = datasets.stream().collect(java.util.stream.Collectors.groupingBy(
            Dataset::reference, LinkedHashMap::new, java.util.stream.Collectors.counting()));
        var references = new DatasetReferenceSequence(datasets.stream().map(Dataset::reference).toList());
        var result = new ArrayList<Dataset>(datasets.size());
        for (var dataset : datasets) {
            if (counts.get(dataset.reference()) == 1L) {
                references.next(dataset.reference());
                result.add(dataset);
                continue;
            }
            String reference = references.next(dataset.reference());
            var context = new LinkedHashMap<>(withOccurrenceRelationship(dataset.analysisContext(), dataset.reference()));
            context.put("sourceDatasetReference", dataset.reference());
            context.put("projectionReferenceDisambiguated", true);
            result.add(new Dataset(reference, context, dataset.handle()));
        }
        return List.copyOf(result);
    }

    private static Map<String, Object> withOccurrenceRelationship(Map<String, Object> context, String reference) {
        Map<String, Object> result = new LinkedHashMap<>(context == null ? Map.of() : context);
        List<Object> relationships = new ArrayList<>();
        Object declared = result.get("relationships");
        if (declared instanceof Iterable<?> values) values.forEach(relationships::add);
        else if (declared != null) relationships.add(declared);
        relationships.add(Map.of("groupId", "runtime-occurrence:" + reference,
            "relationType", "SAME_LOGICAL_DATASET_OCCURRENCE",
            "authority", "RUNTIME_DATASET_REFERENCE"));
        result.put("relationships", List.copyOf(relationships));
        return Map.copyOf(result);
    }

    private List<Map<String, Object>> protocolRecords(Object output) {
        Map<String, Object> root = map(output);
        if (root.isEmpty()) return List.of();
        List<Map<String, Object>> records = firstRecords(root, "records", "rows", "results");
        if (!records.isEmpty()) return records;
        Map<String, Object> data = map(root.get("data"));
        records = firstRecords(data, "records", "rows", "results");
        if (!records.isEmpty()) return records;
        Map<String, Object> body = map(data.get("body"));
        records = firstRecords(body, "records", "rows", "results");
        if (!records.isEmpty()) return records;
        records = maps(data.get("body"));
        return records.isEmpty() ? firstRecords(map(root.get("result")), "records", "rows", "results") : records;
    }

    private List<Map<String, Object>> firstRecords(Map<String, Object> source, String... keys) {
        for (String key : keys) {
            List<Map<String, Object>> records = maps(source.get(key));
            if (!records.isEmpty()) return records;
        }
        return List.of();
    }

    private ToolMetadata toolMetadata(String name) {
        return name == null || name.isBlank() ? null : toolRegistry.getToolMetadata(name);
    }

    private Map<String, Object> merge(Map<String, Object> root, Map<String, Object> addition) {
        if (addition == null || addition.isEmpty()) return root;
        Map<String, Object> merged = new LinkedHashMap<>(root == null ? Map.of() : root);
        merged.putAll(addition);
        if (root != null && Boolean.FALSE.equals(root.get("sourceComplete"))) merged.put("sourceComplete", false);
        return Map.copyOf(merged);
    }

    private Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof Iterable<?> values)) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : values) {
            Map<String, Object> mapped = map(item);
            if (!mapped.isEmpty()) result.add(mapped);
        }
        return List.copyOf(result);
    }

    private int collectionSize(Object value) {
        if (value instanceof Collection<?> values) return values.size();
        if (value instanceof Map<?, ?> values) return values.size();
        return value == null ? 0 : 1;
    }

    public static final class Dataset implements AutoCloseable {
        private final String reference;
        private final Map<String, Object> analysisContext;
        private final DatasetHandle handle;

        public Dataset(String reference, Map<String, Object> analysisContext,
                       List<Map<String, Object>> records) {
            this(reference, analysisContext, new InMemoryDatasetHandle(records));
        }

        public Dataset(String reference, Map<String, Object> analysisContext,
                       DatasetHandle handle) {
            this.reference = reference;
            this.analysisContext = analysisContext == null ? Map.of() : Map.copyOf(analysisContext);
            this.handle = java.util.Objects.requireNonNull(handle, "handle");
        }

        public String reference() { return reference; }
        public Map<String, Object> analysisContext() { return analysisContext; }
        public DatasetHandle handle() { return handle; }
        public long recordCount() { return handle.recordCount(); }

        /**
         * Transitional compatibility accessor. New analysis code must use {@link #handle()} so a
         * cursor-backed dataset is never accidentally materialized.
         */
        public List<Map<String, Object>> records() {
            return handle.asListView();
        }

        @Override public void close() { handle.close(); }
    }

    public record Projection(List<Dataset> datasets, List<Map<String, Object>> excludedDatasets) {
        public Projection {
            datasets = datasets == null ? List.of() : List.copyOf(datasets);
            excludedDatasets = excludedDatasets == null ? List.of() : List.copyOf(excludedDatasets);
        }
    }
}
