package com.chatchat.agents.runtime.toolcall;

import com.chatchat.agents.protocol.AgentProtocolCatalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Canonical bridge between model-produced template arguments and Runtime-owned execution.
 *
 * <p>The model may analyze the user request and propose semantic argument values with evidence.
 * This bridge never lets it select execution metadata: Runtime supplies the selected template and
 * schema, then this class audits provenance, applies schema defaults/type conversion and produces
 * the concrete executor input.</p>
 */
public final class TemplateInvocationBridge {

    public static final String PROTOCOL_VERSION = AgentProtocolCatalog.TEMPLATE_PARAMETER;
    public static final String APPLIED_MARKER = "runtimeParameterProtocolApplied";
    public static final String BINDING_AUDIT = "runtimeParameterBindingAudit";
    public static final String USER_QUERY_SOURCE = "user_query";
    public static final String TOOL_RESULT_SOURCE = "tool_result";
    public static final String TEMPLATE_DEFAULT_SOURCE = "template_default";
    private static final Set<String> TOOL_RESULT_SOURCE_ALIASES = Set.of(
        TOOL_RESULT_SOURCE, "completed_step", "dependency_output"
    );

    private final ToolArgumentCompiler argumentCompiler;

    public TemplateInvocationBridge() {
        this(new ToolArgumentCompiler());
    }

    TemplateInvocationBridge(ToolArgumentCompiler argumentCompiler) {
        this.argumentCompiler = argumentCompiler == null ? new ToolArgumentCompiler() : argumentCompiler;
    }

    public BridgeResult prepare(BridgeRequest request) {
        if (request == null) {
            throw failure("TEMPLATE_ARGUMENT_CONTRACT_FAILED", "bridge request is required");
        }
        Map<String, Object> input = new LinkedHashMap<>(
            request.input() == null ? Map.of() : request.input());
        Map<String, Object> template = request.templateMetadata() == null
            ? Map.of() : request.templateMetadata();

        String runtimeTemplateId = canonicalTemplateId(request.runtimeTemplateId());
        if (runtimeTemplateId == null) {
            runtimeTemplateId = canonicalTemplateId(firstPresent(input,
                "templateId", "template", "template_id"));
        }
        String metadataTemplateId = canonicalTemplateId(firstPresent(template,
            "templateId", "template_id", "id", "code", "template"));
        if (runtimeTemplateId == null) {
            runtimeTemplateId = metadataTemplateId;
        }
        if (runtimeTemplateId == null) {
            throw failure("TEMPLATE_REQUIRED", "Runtime must bind a selected template before execution");
        }
        if (metadataTemplateId != null && !metadataTemplateId.equals(runtimeTemplateId)) {
            throw failure("TEMPLATE_ARGUMENT_CONTRACT_FAILED",
                "selected template metadata does not match Runtime template " + runtimeTemplateId);
        }

        input.put("templateId", runtimeTemplateId);
        input.put("template", runtimeTemplateId);
        removeReadOnlyTemplateMetadata(input);

        Map<String, Object> schema = objectMap(firstPresent(template,
            "parameterSchema", "parameter_schema", "inputSchema", "schema"));
        Map<String, Object> parameters = objectMap(input.get("parameters"));
        boolean protocolApplied = false;
        boolean runtimeEvidenceRecovered = false;
        ParameterAudit parameterAudit = ParameterAudit.empty();
        if (request.parameterProtocol() != null) {
            parameterAudit = auditModelProtocol(
                request.parameterProtocol(),
                request.stepId(),
                runtimeTemplateId,
                request.runtimeTemplateAuthoritative(),
                schema,
                request.evidenceContext());
            // The audited protocol is authoritative. Never merge unreviewed model fields from
            // input.parameters with evidence-backed values.
            parameters.clear();
            parameters.putAll(parameterAudit.parameters());
            protocolApplied = true;
        } else {
            ParameterAudit recoveredInput = parameters.isEmpty()
                ? ParameterAudit.empty()
                : auditRuntimeRecoverableParameters(
                runtimeTemplateId, parameters, schema, request.evidenceContext());
            ParameterAudit discoveredBinding = auditRuntimeDiscoveredParameters(
                template, schema, runtimeTemplateId);
            parameters.clear();
            parameters.putAll(recoveredInput.parameters());
            parameters.putAll(discoveredBinding.parameters());
            Map<String, ParameterEvidence> combinedEvidence = new LinkedHashMap<>(recoveredInput.evidence());
            combinedEvidence.putAll(discoveredBinding.evidence());
            List<String> combinedUnresolved = new ArrayList<>(recoveredInput.unresolved());
            combinedUnresolved.removeAll(discoveredBinding.parameters().keySet());
            parameterAudit = new ParameterAudit(
                Map.copyOf(parameters), Map.copyOf(combinedEvidence), List.copyOf(combinedUnresolved));
            runtimeEvidenceRecovered = !parameterAudit.evidence().isEmpty();
        }

        parameterAudit=recoverExplicitQueryParameters(parameters,parameterAudit,schema,request.evidenceContext());
        List<String> required = requiredParameters(template, schema);

        ToolArgumentCompiler.CompilationResult compilation = argumentCompiler.compileTemplate(parameters, schema);
        if(request.evidenceContext()!=null){
            for(var repair:compilation.repairs()){
                if("INVALID_OVERRIDE_DROPPED_DEFAULT_APPLIED".equals(repair.repairCode())
                    &&TemplateQueryLiterals.identifiers(request.evidenceContext().userQuery(),
                        objectMap(objectMap(schema.get("properties")).get(repair.field()))).size()==1)
                    throw failure("TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE",
                        "The explicit identifier does not satisfy the published schema for "+repair.field()+".");
            }
        }
        if (!compilation.valid()) {
            String code="INVALID_TOOL_ARGUMENTS";
            if(compilation.validationErrors().stream().allMatch(error->"REQUIRED_PARAMETER_MISSING".equals(error.errorCode()))) {
                if(parameterAudit.unresolved().stream().anyMatch(required::contains))code="TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE";
                else if(!protocolApplied)code="TEMPLATE_PARAMETER_PROTOCOL_REQUIRED";
            }
            throw new TemplateBridgeException(code,code+": "+
                compilation.structuredError(request.executorTool(),runtimeTemplateId),compilation.validationErrors());
        }
        if (request.evidenceContext()!=null&&TemplateQueryLiterals.requestsCurrentData(request.evidenceContext().userQuery())) {
            var staleDefaults=compilation.repairs().stream()
                .filter(repair->Set.of("DEFAULT_VALUE_APPLIED","INVALID_OVERRIDE_DROPPED_DEFAULT_APPLIED")
                    .contains(repair.repairCode()))
                .map(ToolArgumentCompiler.Repair::field)
                .filter(field->TemplateQueryLiterals.fixedDateDefault(objectMap(objectMap(schema.get("properties")).get(field))))
                .toList();
            if (!staleDefaults.isEmpty()) throw failure("TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE",
                "Specify the observation date or date range for "+staleDefaults
                    +"; fixed template dates cannot establish current data.");
        }
        List<String> unresolvedWithoutDefault = parameterAudit.unresolved().stream()
            .filter(required::contains)
            .filter(name -> !compilation.parameters().containsKey(name))
            .toList();
        if (!unresolvedWithoutDefault.isEmpty()) {
            throw failure("TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE",
                "unresolved parameters without template defaults " + unresolvedWithoutDefault
                    + "; rewrite the plan or request missing values instead of executing");
        }
        List<String> requiredWithoutValuesOrDefaults = required.stream()
            .filter(name -> !compilation.parameters().containsKey(name))
            .toList();
        if (!protocolApplied && !requiredWithoutValuesOrDefaults.isEmpty()) {
            throw failure("TEMPLATE_PARAMETER_PROTOCOL_REQUIRED",
                "template " + runtimeTemplateId + " has required parameters without defaults "
                    + requiredWithoutValuesOrDefaults + "; the model must emit " + PROTOCOL_VERSION
                    + " with evidence-backed overrides");
        }
        List<String> missing = required.stream()
            .filter(name -> !compilation.parameters().containsKey(name))
            .toList();
        if (!missing.isEmpty()) {
            List<ToolArgumentCompiler.ValidationError> errors = missing.stream()
                .map(name -> new ToolArgumentCompiler.ValidationError(
                    name,
                    "REQUIRED_PARAMETER_MISSING",
                    "Missing required parameter " + name,
                    parameters.get(name),
                    "value"
                ))
                .toList();
            throw new TemplateBridgeException(
                "INVALID_TOOL_ARGUMENTS",
                "INVALID_TOOL_ARGUMENTS: template " + runtimeTemplateId
                    + " is missing required parameters " + missing,
                errors
            );
        }
        input.put("parameters", new LinkedHashMap<>(compilation.parameters()));
        if (protocolApplied) {
            input.put(APPLIED_MARKER, true);
        } else {
            input.remove(APPLIED_MARKER);
        }
        Map<String, ParameterEvidence> compiledEvidence = new LinkedHashMap<>(parameterAudit.evidence());
        compiledEvidence.keySet().retainAll(compilation.parameters().keySet());
        for (ToolArgumentCompiler.Repair repair : compilation.repairs()) {
            if ("DEFAULT_VALUE_APPLIED".equals(repair.repairCode())
                || "INVALID_OVERRIDE_DROPPED_DEFAULT_APPLIED".equals(repair.repairCode())) {
                ParameterEvidence defaultEvidence = new ParameterEvidence(
                    TEMPLATE_DEFAULT_SOURCE,
                    Map.of("templateId", runtimeTemplateId, "schemaField", repair.field()),
                    repair.repairedValue()
                );
                if ("INVALID_OVERRIDE_DROPPED_DEFAULT_APPLIED".equals(repair.repairCode())) {
                    compiledEvidence.put(repair.field(), defaultEvidence);
                } else {
                    compiledEvidence.putIfAbsent(repair.field(), defaultEvidence);
                }
            }
        }
        Map<String, Object> protocolTrace = new LinkedHashMap<>(AgentProtocolCatalog.trace(
            request.stepId() == null ? "legacy_agent_template_bridge" : "interpretation_plan_template_bridge",
            runtimeTemplateId,
            request.executorTool(),
            protocolApplied
        ));
        protocolTrace.put("reviewedParameterCount", parameterAudit.evidence().size());
        protocolTrace.put("runtimeParameterEvidenceRecovered", runtimeEvidenceRecovered);
        protocolTrace.put("droppedUnverifiedParameterOverrides", parameterAudit.unresolved());
        if (protocolApplied) {
            Map<String, Object> submitted = objectMap(firstPresent(request.parameterProtocol(), "arguments", "parameters"));
            Set<String> submittedFields = new LinkedHashSet<>(submitted.keySet());
            submitted.keySet().stream().map(name -> argumentCompiler.declaredTemplateParameter(name, schema))
                .filter(Objects::nonNull).forEach(submittedFields::add);
            protocolTrace.put("unverifiedSubmittedFields",
                parameterAudit.unresolved().stream().filter(submittedFields::contains).toList());
        }
        protocolTrace.put("templateDefaultParameterCount",
            (int)compiledEvidence.values().stream().filter(item->TEMPLATE_DEFAULT_SOURCE.equals(item.source())).count());
        protocolTrace.put("parameterEvidenceSources", compiledEvidence.values().stream()
            .map(ParameterEvidence::source)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)));
        Map<String,String> sources=new LinkedHashMap<>();
        compiledEvidence.forEach((name,evidence)->sources.put(name,evidence.source()));
        Set<String> rejected=new LinkedHashSet<>(parameterAudit.unresolved());
        compilation.repairs().stream().filter(repair->repair.repairCode().contains("DROPPED"))
            .map(ToolArgumentCompiler.Repair::field).forEach(rejected::add);
        if(request.parameterProtocol()!=null)
            rejected.addAll(strings(request.parameterProtocol().get("dropped_parameter_overrides")));
        List<String> unmapped=request.parameterProtocol()==null?List.of():strings(request.parameterProtocol().get("unmapped_constraints"));
        Map<String,Object> bindingAudit=new LinkedHashMap<>();
        bindingAudit.put("schemaVersion","runtime_os.template_parameter_binding.v1");
        bindingAudit.put("templateId",runtimeTemplateId);
        bindingAudit.put("effectiveParameters",new LinkedHashMap<>(compilation.parameters()));
        bindingAudit.put("parameterSources",sources);
        bindingAudit.put("droppedOverrideFields",List.copyOf(rejected));
        List<Map<String,Object>> rejectedValues=new ArrayList<>();
        if(request.parameterProtocol()!=null && request.parameterProtocol().get("rejected_parameter_overrides") instanceof Iterable<?> entries)
            for(Object entry:entries)if(entry instanceof Map<?,?> raw)rejectedValues.add(objectMap(raw));
        for(var repair:compilation.repairs())if(repair.repairCode().contains("DROPPED")) {
            var item=new LinkedHashMap<String,Object>();item.put("field",repair.field());item.put("value",repair.originalValue());
            item.put("reasonCode",repair.repairCode());rejectedValues.add(java.util.Collections.unmodifiableMap(item));
        }
        bindingAudit.put("rejectedOverrides",List.copyOf(rejectedValues));
        bindingAudit.put("defaultFields",sources.entrySet().stream().filter(item->TEMPLATE_DEFAULT_SOURCE.equals(item.getValue())).map(Map.Entry::getKey).toList());
        bindingAudit.put("unmappedConstraints",unmapped);
        bindingAudit.put("scopeStatus",sources.containsValue(TEMPLATE_DEFAULT_SOURCE)||!rejected.isEmpty()||!unmapped.isEmpty()
            ?"REQUIRES_SCOPE_VERIFICATION":"USER_PARAMETERS_VERIFIED");
        bindingAudit.put("scopeRule","Technical execution success does not prove the requested business scope. Compare effective parameters with the original request; never attribute default-scope rows to an unmatched requested entity or time range.");
        input.put(BINDING_AUDIT,java.util.Collections.unmodifiableMap(bindingAudit));
        return new BridgeResult(
            new LinkedHashMap<>(input),
            runtimeTemplateId,
            java.util.Collections.unmodifiableMap(new LinkedHashMap<>(compilation.parameters())),
            protocolApplied,
            compilation.repairs(),
            Map.copyOf(compiledEvidence),
            Map.copyOf(protocolTrace)
        );
    }

    /**
     * Recovers provenance deterministically when the controller omitted the model protocol.
     * Values are accepted only when they are declared by the selected template and occur
     * verbatim in the Runtime-owned user query. A value equal to the declared schema default is
     * removed so the compiler reapplies the authoritative default instead of trusting the model.
     */
    private ParameterAudit auditRuntimeRecoverableParameters(String templateId,
                                                              Map<String, Object> proposed,
                                                              Map<String, Object> schema,
                                                              EvidenceContext context) {
        Map<String, Object> properties = objectMap(schema.get("properties"));
        Map<String, Object> recovered = new LinkedHashMap<>();
        Map<String, ParameterEvidence> evidence = new LinkedHashMap<>();
        List<String> denied = new ArrayList<>();
        String userQuery = context == null ? null : context.userQuery();
        for (Map.Entry<String, Object> entry : proposed.entrySet()) {
            String name = entry.getKey();
            Object value = entry.getValue();
            String declaredName=argumentCompiler.declaredTemplateParameter(name,schema);
            Map<String, Object> property = objectMap(properties.get(declaredName));
            if (declaredName==null || !hasValue(value)) {
                denied.add(name);
                continue;
            }
            Object declaredDefault = firstPresent(property, "default", "defaultValue", "default_value");
            if (hasValue(declaredDefault) && equivalent(value, declaredDefault)) {
                continue;
            }
            String quote = userQueryEvidenceQuote(userQuery, value);
            if (quote == null && hasValue(declaredDefault)) {
                // An unverified model/controller override must not poison an otherwise executable
                // default-backed template. Drop it and let the compiler reapply the authoritative
                // schema default. Explicit values still win when they occur in Runtime evidence.
                denied.add(name);continue;
            }
            if (quote == null) {
                denied.add(name);
                continue;
            }
            recovered.put(name, value);
            evidence.put(declaredName, new ParameterEvidence(
                USER_QUERY_SOURCE,
                Map.of("quote", quote, "recoveredBy", "runtime_exact_match"),
                value
            ));
        }
        recoverUniqueRequiredFileAlias(
            proposed, properties, schema, userQuery, recovered, evidence, denied);
        // Execution is the primary objective. Unknown or unverified controller/model
        // overrides are not forwarded, but they also must not poison a template whose
        // authoritative schema defaults are sufficient. Required fields without a
        // default are checked after default compilation and still fail this child only.
        return new ParameterAudit(
            Map.copyOf(recovered), Map.copyOf(evidence), List.copyOf(denied));
    }

    /**
     * Accepts parameters that were resolved by a completed, Runtime-owned template discovery
     * tool. In particular, FILE values are opaque ids selected inside the tenant/owner sandbox;
     * they are not expected to occur verbatim in the user's natural-language query.
     */
    private ParameterAudit auditRuntimeDiscoveredParameters(Map<String, Object> template,
                                                             Map<String, Object> schema,
                                                             String templateId) {
        Map<String, Object> executionArguments = objectMap(firstPresent(template,
            "executionArguments", "execution_arguments"));
        Map<String, Object> observed = objectMap(firstPresent(executionArguments,
            "parameters", "arguments"));
        if (observed.isEmpty()) {
            return ParameterAudit.empty();
        }
        String observedTemplateId = canonicalTemplateId(firstPresent(executionArguments,
            "templateId", "template_id", "template"));
        if (observedTemplateId != null && !templateId.equals(observedTemplateId)) {
            throw failure("TEMPLATE_ARGUMENT_CONTRACT_FAILED",
                "discovery execution arguments do not match Runtime template " + templateId);
        }
        Map<String, Object> properties = objectMap(schema.get("properties"));
        Map<String, Object> recovered = new LinkedHashMap<>();
        Map<String, ParameterEvidence> evidence = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : observed.entrySet()) {
            if (!properties.containsKey(entry.getKey()) || !hasValue(entry.getValue())) {
                continue;
            }
            recovered.put(entry.getKey(), entry.getValue());
            evidence.put(entry.getKey(), new ParameterEvidence(
                TOOL_RESULT_SOURCE,
                Map.of(
                    "templateId", templateId,
                    "output_path", "executionArguments.parameters." + entry.getKey(),
                    "verifiedBy", "runtime_discovery_binding"),
                entry.getValue()));
        }
        return new ParameterAudit(Map.copyOf(recovered), Map.copyOf(evidence), List.of());
    }

    private void recoverUniqueRequiredFileAlias(Map<String, Object> proposed,
                                                Map<String, Object> properties,
                                                Map<String, Object> schema,
                                                String userQuery,
                                                Map<String, Object> recovered,
                                                Map<String, ParameterEvidence> evidence,
                                                List<String> denied) {
        List<String> unresolvedFileFields = strings(schema.get("required")).stream()
            .filter(name -> !recovered.containsKey(name))
            .filter(name -> "FILE".equalsIgnoreCase(
                text(objectMap(properties.get(name)).get("type"))))
            .toList();
        if (unresolvedFileFields.size() != 1) return;
        List<Map.Entry<String, Object>> candidates = proposed.entrySet().stream()
            .filter(entry -> !properties.containsKey(entry.getKey()))
            .filter(entry -> entry.getValue() instanceof String)
            .filter(entry -> userQueryEvidenceQuote(userQuery, entry.getValue()) != null)
            .toList();
        if (candidates.size() != 1) return;
        String field = unresolvedFileFields.get(0);
        Map.Entry<String, Object> candidate = candidates.get(0);
        String quote = userQueryEvidenceQuote(userQuery, candidate.getValue());
        recovered.put(field, candidate.getValue());
        evidence.put(field, new ParameterEvidence(
            USER_QUERY_SOURCE,
            Map.of(
                "quote", quote,
                "recoveredBy", "runtime_unique_required_file_alias",
                "sourceField", candidate.getKey()),
            candidate.getValue()
        ));
        denied.remove(candidate.getKey());
    }

    private String userQueryEvidenceQuote(String userQuery, Object value) {
        if (!hasText(userQuery) || !hasValue(value)) {
            return null;
        }
        String needle = String.valueOf(value).trim();
        if (compact(needle).length() < 2) {
            return null;
        }
        String lowerQuery = userQuery.toLowerCase(Locale.ROOT);
        int index = lowerQuery.indexOf(needle.toLowerCase(Locale.ROOT));
        if (index < 0) {
            return null;
        }
        int start = Math.max(0, index - 32);
        int end = Math.min(userQuery.length(), index + needle.length() + 32);
        return userQuery.substring(start, end);
    }

    @SuppressWarnings("unchecked")
    private ParameterAudit auditModelProtocol(Map<String, Object> rawProtocol,
                                              Integer expectedStepId,
                                              String runtimeTemplateId,
                                              boolean runtimeTemplateAuthoritative,
                                              Map<String, Object> schema,
                                              EvidenceContext evidenceContext) {
        Map<String, Object> protocol = new LinkedHashMap<>(rawProtocol);
        String version = text(firstPresent(protocol, "protocol_version", "protocolVersion"));
        if (!AgentProtocolCatalog.ACCEPTED_TEMPLATE_PARAMETER_PROTOCOLS.contains(version)) {
            throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID",
                "unsupported protocol version " + version);
        }
        if (protocol.containsKey("binding_error")) {
            throw failure("TEMPLATE_PARAMETER_BINDING_FAILED",
                "controlled parameter binding did not authorize this template invocation");
        }
        if (expectedStepId != null) {
            Integer protocolStepId = integer(firstPresent(protocol, "step_id", "stepId"));
            if (!expectedStepId.equals(protocolStepId)) {
                throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID",
                    "protocol step_id must match selected execution step " + expectedStepId);
            }
        }
        String proposedTemplateId = canonicalTemplateId(firstPresent(protocol,
            "template_id", "templateId"));
        if (proposedTemplateId == null
            || (!runtimeTemplateAuthoritative && !runtimeTemplateId.equals(proposedTemplateId))) {
            throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID",
                "protocol template_id " + proposedTemplateId
                    + " does not match the Runtime-bound template " + runtimeTemplateId);
        }
        List<String> unresolved = new ArrayList<>(strings(firstPresent(protocol,
            "unresolved_parameters", "unresolvedParameters")));
        Object argumentsValue = firstPresent(protocol, "arguments", "parameters");
        if (!(argumentsValue instanceof Map<?, ?> rawArguments)) {
            throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID", "arguments must be an object");
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        Map<String, ParameterEvidence> evidenceByParameter = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawArguments.entrySet()) {
            String name = String.valueOf(entry.getKey());
            String declaredName=argumentCompiler.declaredTemplateParameter(name,schema);
            if(declaredName==null) {unresolved.add(name);continue;}
            if (!(entry.getValue() instanceof Map<?, ?> rawArgument)) {
                throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID",
                    "argument " + name + " must contain value, source and evidence");
            }
            Map<String, Object> argument = new LinkedHashMap<>((Map<String, Object>) rawArgument);
            Object value = argument.get("value");
            if (TEMPLATE_DEFAULT_SOURCE.equals(text(argument.get("source")))) {
                Map<String, Object> property = objectMap(objectMap(schema.get("properties")).get(declaredName));
                Object declaredDefault = firstPresent(property, "default", "defaultValue", "default_value");
                if (!hasValue(declaredDefault) || !equivalent(value, declaredDefault)) {
                    throw failure("TEMPLATE_PARAMETER_EVIDENCE_MISMATCH",
                        "argument " + name + " does not match the Runtime template default");
                }
                // Discard the model's copy. The compiler reapplies the selected schema's
                // authoritative default and records Runtime-owned provenance below.
                continue;
            }
            String source = normalizeSource(argument.get("source"));
            Object evidence = argument.get("evidence");
            if (!hasValue(value) || source == null || evidence == null) {
                if(strings(schema.get("required")).contains(declaredName) && !hasDeclaredDefault(objectMap(objectMap(schema.get("properties")).get(declaredName))))
                    throw failure("TEMPLATE_PARAMETER_PROTOCOL_INVALID","argument "+name+" requires a valid value, source and evidence");
                unresolved.add(declaredName);continue;
            }
            try {
                Map<String, Object> property = objectMap(objectMap(schema.get("properties")).get(declaredName));
                ParameterEvidence verifiedEvidence = verifyEvidence(name, value, source, evidence, evidenceContext,
                    TemplateQueryLiterals.temporal(property));
                parameters.put(name, value);
                evidenceByParameter.put(declaredName, verifiedEvidence);
            } catch(TemplateBridgeException unverified) {
                if(strings(schema.get("required")).contains(declaredName) && !hasDeclaredDefault(objectMap(objectMap(schema.get("properties")).get(declaredName))))throw unverified;
                unresolved.add(declaredName);
            }
        }
        return new ParameterAudit(Map.copyOf(parameters), Map.copyOf(evidenceByParameter), unresolved);
    }

    private ParameterAudit recoverExplicitQueryParameters(Map<String,Object> parameters,ParameterAudit prior,
            Map<String,Object> schema,EvidenceContext context) {
        if(context==null||!hasText(context.userQuery()))return prior;
        var evidence=new LinkedHashMap<>(prior.evidence());
        var unresolved=new LinkedHashSet<>(prior.unresolved());
        objectMap(schema.get("properties")).forEach((field,definition)->{
            var literals=TemplateQueryLiterals.identifiers(context.userQuery(),objectMap(definition));
            var audited=evidence.get(field);
            if(literals.size()>1&&(audited==null
                    ||USER_QUERY_SOURCE.equals(audited.source())&&!literals.containsKey(String.valueOf(parameters.get(field)))))
                throw failure("TEMPLATE_PARAMETER_PROTOCOL_INCOMPLETE","More than one identifier matches "+field+"; specify its intended scope.");
            if(literals.size()==1&&(audited==null||USER_QUERY_SOURCE.equals(audited.source()))){
                var literal=literals.entrySet().iterator().next();
                parameters.put(field,literal.getKey());
                evidence.put(field,new ParameterEvidence(USER_QUERY_SOURCE,Map.of("quote",literal.getValue()),literal.getKey()));
                unresolved.remove(field);
            }
        });
        return new ParameterAudit(Map.copyOf(parameters),Map.copyOf(evidence),List.copyOf(unresolved));
    }

    public static Map<String,Object> literalQueryArguments(String query,Map<String,Object> schema) {
        var verified=new LinkedHashMap<String,Object>();
        objectMap(schema.get("properties")).forEach((field,definition)->{
            var values=TemplateQueryLiterals.identifiers(query,objectMap(definition));
            if(values.size()==1){
                var literal=values.entrySet().iterator().next();
                verified.put(field,Map.of("value",literal.getKey(),"source",USER_QUERY_SOURCE,
                    "evidence",Map.of("quote",literal.getValue())));
            }
        });
        return Map.copyOf(verified);
    }

    private ParameterEvidence verifyEvidence(String parameter,
                                             Object proposedValue,
                                             String source,
                                             Object rawEvidence,
                                             EvidenceContext context,
                                             boolean temporal) {
        EvidenceContext evidenceContext = context == null ? EvidenceContext.empty() : context;
        if (USER_QUERY_SOURCE.equals(source)) {
            String quote = rawEvidence instanceof Map<?, ?> map
                ? text(firstPresent(objectMap(map), "quote", "text", "excerpt"))
                : text(rawEvidence);
            if (quote == null) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_INVALID",
                    "argument " + parameter + " requires a user-query evidence quote");
            }
            if (!hasText(evidenceContext.userQuery())) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_UNAVAILABLE",
                    "argument " + parameter + " cannot be verified without the Runtime user query");
            }
            if (!compact(evidenceContext.userQuery()).contains(compact(quote))) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_MISMATCH",
                    "argument " + parameter + " evidence quote is absent from the Runtime user query");
            }
            // The model owns interpretation (for example relative dates and arrays).
            // Runtime verifies the cited input exists; schema and authorization remain
            // enforced separately. Tool-result values below still require exact equality.
            boolean modelInterpretation = rawEvidence instanceof Map<?, ?> evidence
                && "model".equals(evidence.get("interpretation"));
            if (temporal && modelInterpretation
                && !RequiredTemporalArgumentGrounding.hasTemporalEvidence(quote, proposedValue)) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_MISMATCH",
                    "argument " + parameter + " requires a user-query date or time expression");
            }
            if (!modelInterpretation && !compact(quote).contains(compact(String.valueOf(proposedValue)))) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_MISMATCH",
                    "argument " + parameter + " value is not present in its user-query evidence quote");
            }
            return new ParameterEvidence(USER_QUERY_SOURCE, modelInterpretation
                ? Map.of("quote", quote, "interpretation", "model") : Map.of("quote", quote), proposedValue);
        }
        if (TOOL_RESULT_SOURCE.equals(source)) {
            if (!(rawEvidence instanceof Map<?, ?> rawMap)) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_INVALID",
                    "argument " + parameter + " tool-result evidence must contain step_id and output_path");
            }
            Map<String, Object> evidence = objectMap(rawMap);
            Integer stepId = integer(firstPresent(evidence, "step_id", "stepId"));
            String outputPath = text(firstPresent(evidence, "output_path", "outputPath", "path"));
            if (stepId == null || outputPath == null) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_INVALID",
                    "argument " + parameter + " tool-result evidence must contain step_id and output_path");
            }
            if (!evidenceContext.completedStepOutputs().containsKey(stepId)) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_UNAVAILABLE",
                    "argument " + parameter + " references unavailable completed step " + stepId);
            }
            Object verifiedValue = valueAtPath(evidenceContext.completedStepOutputs().get(stepId), outputPath);
            if (verifiedValue == null || !equivalent(proposedValue, verifiedValue)) {
                throw failure("TEMPLATE_PARAMETER_EVIDENCE_MISMATCH",
                    "argument " + parameter + " does not match completed step " + stepId
                        + " at " + outputPath);
            }
            return new ParameterEvidence(TOOL_RESULT_SOURCE, Map.of(
                "step_id", stepId,
                "output_path", outputPath
            ), verifiedValue);
        }
        throw failure("TEMPLATE_PARAMETER_SOURCE_DENIED",
            "argument " + parameter + " uses unsupported source " + source);
    }

    private Object valueAtPath(Object root, String rawPath) {
        if (root == null || rawPath == null || rawPath.isBlank()
            || "$".equals(rawPath.trim())) {
            return root;
        }
        String path = rawPath.trim();
        if (path.startsWith("$.")) {
            path = path.substring(2);
        } else if (path.startsWith("$")) {
            path = path.substring(1);
        }
        Object current = root;
        for (String token : path.replace("[", ".").replace("]", "").split("\\.")) {
            if (token.isBlank()) {
                continue;
            }
            if (current instanceof Map<?, ?> map) {
                current = map.get(token);
            } else if (current instanceof List<?> list) {
                try {
                    int index = Integer.parseInt(token);
                    current = index >= 0 && index < list.size() ? list.get(index) : null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            } else {
                return null;
            }
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private boolean equivalent(Object proposed, Object verified) {
        if (Objects.equals(proposed, verified)) {
            return true;
        }
        if (proposed == null || verified == null) {
            return false;
        }
        return compact(String.valueOf(proposed)).equals(compact(String.valueOf(verified)));
    }

    private String normalizeSource(Object value) {
        String source = text(value);
        if (source == null) {
            return null;
        }
        String normalized = source.toLowerCase(Locale.ROOT);
        return TOOL_RESULT_SOURCE_ALIASES.contains(normalized) ? TOOL_RESULT_SOURCE : normalized;
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private String compact(String value) {
        return value == null ? "" : value.replaceAll("\\s+", "").trim().toLowerCase(Locale.ROOT);
    }

    private List<String> requiredParameters(Map<String, Object> template, Map<String, Object> schema) {
        Object value = schema.get("required");
        if (!(value instanceof Iterable<?>)) {
            value = firstPresent(template, "requiredParameters", "required_parameters");
        }
        return strings(value);
    }

    private void removeReadOnlyTemplateMetadata(Map<String, Object> input) {
        for (String key : List.of(
            "template_id", "selectedTemplate", "selected_template",
            "parameterSchema", "parameter_schema", "parameterContract", "parameter_contract",
            "requiredParameters", "required_parameters", "invocationExample", "invocation_example",
            "parameterProtocol", "parameter_protocol")) {
            input.remove(key);
        }
        input.remove(BINDING_AUDIT);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectMap(Object value) {
        return value instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : new LinkedHashMap<>();
    }

    private Object firstPresent(Map<String, Object> source, String... keys) {
        if (source == null) {
            return null;
        }
        for (String key : keys) {
            if (source.containsKey(key)) {
                return source.get(key);
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String canonicalTemplateId(Object value) {
        if (value instanceof Map<?, ?> map) {
            return canonicalTemplateId(firstPresent(
                new LinkedHashMap<>((Map<String, Object>) map),
                "templateId", "template_id", "id", "code", "template"));
        }
        if (value == null || value instanceof Iterable<?> || value.getClass().isArray()) {
            return null;
        }
        return text(value);
    }

    private List<String> strings(Object value) {
        if (!(value instanceof Iterable<?> iterable)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : iterable) {
            String text = text(item);
            if (text != null) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    private Integer integer(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? null : Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String text(Object value) {
        if (value == null || value instanceof Map<?, ?> || value instanceof Iterable<?>) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private boolean hasValue(Object value) {
        return value != null && (!(value instanceof String text) || !text.isBlank());
    }

    private boolean hasDeclaredDefault(Map<String,Object> property) {
        return property.containsKey("default")||property.containsKey("defaultValue")||property.containsKey("default_value");
    }

    private TemplateBridgeException failure(String code, String message) {
        return new TemplateBridgeException(code, code + ": " + message, List.of());
    }

    public record BridgeRequest(
        String executorTool,
        Integer stepId,
        String runtimeTemplateId,
        Map<String, Object> templateMetadata,
        Map<String, Object> input,
        Map<String, Object> parameterProtocol,
        boolean requireModelProtocol,
        boolean runtimeTemplateAuthoritative,
        EvidenceContext evidenceContext
    ) {
        public BridgeRequest(String executorTool,
                             Integer stepId,
                             String runtimeTemplateId,
                             Map<String, Object> templateMetadata,
                             Map<String, Object> input,
                             Map<String, Object> parameterProtocol,
                             boolean requireModelProtocol,
                             boolean runtimeTemplateAuthoritative) {
            this(executorTool, stepId, runtimeTemplateId, templateMetadata, input, parameterProtocol,
                requireModelProtocol, runtimeTemplateAuthoritative, EvidenceContext.empty());
        }
    }

    public record BridgeResult(
        Map<String, Object> executorInput,
        String templateId,
        Map<String, Object> parameters,
        boolean modelProtocolApplied,
        List<ToolArgumentCompiler.Repair> repairs,
        Map<String, ParameterEvidence> parameterEvidence,
        Map<String, Object> protocolTrace
    ) {
    }

    public record EvidenceContext(
        String userQuery,
        Map<Integer, Object> completedStepOutputs
    ) {
        public EvidenceContext {
            completedStepOutputs = completedStepOutputs == null
                ? Map.of() : Map.copyOf(completedStepOutputs);
        }

        public static EvidenceContext empty() {
            return new EvidenceContext(null, Map.of());
        }
    }

    public record ParameterEvidence(
        String source,
        Map<String, Object> reference,
        Object verifiedValue
    ) {
    }

    private record ParameterAudit(
        Map<String, Object> parameters,
        Map<String, ParameterEvidence> evidence,
        List<String> unresolved
    ) {
        private static ParameterAudit empty() {
            return new ParameterAudit(Map.of(), Map.of(), List.of());
        }
    }

    public static final class TemplateBridgeException extends IllegalStateException {
        private final String code;
        private final List<ToolArgumentCompiler.ValidationError> validationErrors;

        TemplateBridgeException(String code,
                                String message,
                                List<ToolArgumentCompiler.ValidationError> validationErrors) {
            super(message);
            this.code = code;
            this.validationErrors = validationErrors == null ? List.of() : List.copyOf(validationErrors);
        }

        public String code() {
            return code;
        }

        public List<ToolArgumentCompiler.ValidationError> validationErrors() {
            return validationErrors;
        }
    }
}
