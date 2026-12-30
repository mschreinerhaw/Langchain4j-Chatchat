package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.agents.orchestration.planning.generation.InterpretationPlanEnhancementPort;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.evidence.*;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Authenticated Runtime entry, used by HTTP and existing analysis services. */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class NativeCodingTasks {
    @org.springframework.beans.factory.annotation.Autowired private NativeVisualReport visualReports;
    @org.springframework.beans.factory.annotation.Autowired private NativeBasicReport basicReports;
    @org.springframework.beans.factory.annotation.Autowired private com.chatchat.api.runtime.coding.data.NativePublishedTemplate publishedTemplates;
    @org.springframework.beans.factory.annotation.Autowired
    private com.chatchat.api.runtime.coding.analysis.CodingReasoningPolicy reasoningPolicy;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.validation-baseline:false}")
    private boolean validationBaseline;
    @org.springframework.beans.factory.annotation.Value("${chatchat.agent.task.analysis-max-duration:PT1H}")
    private Duration analysisMaxDuration = AnalysisExecutionDeadline.MAX_DURATION;
    @org.springframework.beans.factory.annotation.Value("${chatchat.agent.task.analysis-closeout-preparation:PT5M}")
    private Duration closeoutPreparation = Duration.ofMinutes(5);
    @org.springframework.beans.factory.annotation.Value("${chatchat.agent.task.analysis-stop-confirmation:PT35S}")
    private Duration stopConfirmation = Duration.ofSeconds(35);
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.generic-max-model-calls:-1}")
    private long genericMaxModelCalls = -1;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.unified.generic-max-model-tokens:-1}")
    private long genericMaxModelTokens = -1;
    @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.interpretation-plan-enhancement.native-execution:true}")
    private boolean nativeExecution;
    @org.springframework.beans.factory.annotation.Autowired private NativeExecutionCatalog executionCatalog;
    private static final String PLANNING_REQUEST = "interpretation-plan-enhancement-v4";

    boolean supportsPlanningInput() {
        return !nativeExecution;
    }
    @org.springframework.beans.factory.annotation.Autowired private TemplateApproval approvals;
    private final NativeSiloTaskService capture;
    private final NativeS3CodingAdapter adapter;
    private final NativeS3Settings settings;
    private final CodingInvocationContext identity;
    private final UserAssetService assets;
    private final CodingEvidenceCollector collector;
    private final DurableCodingTaskService tasks;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<TemplateWorkflowDirectory> workflowDirectories;

    static boolean validBrowserScript(UserAssetService.File file) {
        return "ARTIFACT".equals(file.kind()) && "AVAILABLE".equals(file.state())
            && ("browser-export:selection".equals(file.sourceRef()) || "browser-export:download".equals(file.sourceRef()))
            && file.fileName()!=null && file.fileName().matches("[\\p{L}0-9_-]{1,110}\\.(sql|txt)")
            && file.size()>0 && file.size()<=100000 && file.taskId()!=null && file.runId()!=null;
    }

    /** Owner comes from the authenticated request. The file, task and binding are server records. */
    public byte[] readBrowserScript(UserAssetService.Owner owner, UserAssetService.File file) {
        boolean workbook="ARTIFACT".equals(file.kind()) && "AVAILABLE".equals(file.state())
            && file.taskId()!=null && file.runId()!=null && file.size()>0 && file.size()<=4000000
            && file.sourceRef()!=null && file.sourceRef().matches("browser-export:xlsx:[a-f0-9]{64}")
            && file.fileName()!=null && file.fileName().matches("[\\p{L}0-9_-]{1,110}\\.xlsx")
            && "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet".equals(file.contentType());
        if (!workbook && !validBrowserScript(file)) throw new SecurityException();
        var scope=new KernelDataScope(owner.tenant(),owner.user(),null,null,file.runId(),null,Map.of());
        return identity.as(scope,Set.of(com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ),()->{
            var contract=tasks.contract(scope,file.taskId());
            if (!file.equals(assets.get(owner,file.id()))
                    || !file.taskId().equals(contract.taskId())
                    || !file.runId().equals(contract.scope().runId())
                    || !owner.equals(UserAssetService.Owner.of(contract.scope()))
                    || tasks.get(scope,file.taskId()).status()!=CodingTaskOutcome.Status.COMPLETED
                    || !contract.authorization().allowedTools().contains("execute_template")) throw new SecurityException();
            var entries=workflowDirectories.getObject().live(contract);
            if (entries.values().stream().noneMatch(e->(!workbook || file.sourceRef().equals("browser-export:xlsx:"+e.id()))
                    && "business-template-workflow.v1".equals(e.plugin())
                    && e.row().path("templateKey").asText().startsWith("business_system:")
                    && "read".equals(e.row().path("operationLevel").asText()))) throw new SecurityException();
            var bytes=assets.readTask(scope,file.taskId(),file.id());
            if(bytes.length!=file.size() || !UserAssetService.hash(bytes).equals(file.sha256()))throw new SecurityException();
            return bytes;
        });
    }

    public NativeCodingTasks(NativeSiloTaskService capture,NativeS3CodingAdapter adapter,NativeS3Settings settings,CodingInvocationContext identity,UserAssetService assets,CodingEvidenceCollector collector,DurableCodingTaskService tasks){
        this.capture=capture;this.adapter=adapter;this.settings=settings;this.identity=identity;this.assets=assets;this.collector=collector;this.tasks=tasks;
    }
    public record Submitted(String taskId,String runId,CodingTaskOutcome outcome){}
    public static String taskId(KernelDataScope scope,String requestId){return "native-"+UserAssetService.hash((scope.tenantId()+"\0"+scope.userId()+"\0"+scope.runId()+"\0"+requestId).getBytes(StandardCharsets.UTF_8));}
    public String taskIdentity(KernelDataScope scope,String requestId){String legacy=taskId(scope,requestId);return capture.taskIdentity(scope,legacy,adapter.temporalScheduling()?"temporal-"+legacy:legacy);}
    public String resolveModel(String requestedModel) {
        return requestedModel == null || requestedModel.isBlank() ? settings.defaultModel() : requestedModel;
    }
    public boolean usesOpenCode(String requestedModel) {
        return settings.dynamicModels && settings.codingEngine(resolveModel(requestedModel)) == CodingEngineType.OPENCODE;
    }
    void applyRouteDefault(Map<String,Object> settings, String model) {
        if (!validationBaseline) reasoningPolicy.applyStructuredDefault(settings, model);
    }

    public void applyReasoning(Map<String,Object> snapshot,String model,String requested,int sources) {
        if(!usesOpenCode(model)) throw new IllegalArgumentException("OpenCode model required");
        var preference=reasoningPolicy.freezeCoding(requested,resolveModel(model),sources);
        if(!preference.isEmpty()) snapshot.put(CodingReasoning.CONTEXT_KEY,preference);
    }
    public Submitted submit(KernelDataScope scope,String requestId,List<String> files,String instruction,String model,List<String> artifactTypes,Map<String,Object> schema){
        return submit(scope,requestId,files,instruction,model,artifactTypes,schema,Map.of());
    }
    public Submitted submit(KernelDataScope scope,String requestId,List<String> files,String instruction,String model,List<String> artifactTypes,Map<String,Object> schema,Map<String,Object> capabilities){
        return submit(scope,requestId,files,instruction,model,artifactTypes,schema,capabilities,null);
    }
    public Submitted submit(KernelDataScope scope,String requestId,List<String> files,String instruction,String model,List<String> artifactTypes,Map<String,Object> schema,Map<String,Object> capabilities,Integer maxDurationSeconds){
        return submit(scope,requestId,files,instruction,model,artifactTypes,schema,capabilities,maxDurationSeconds,List.of());
    }
    public Submitted replay(KernelDataScope scope,String requestId,String instruction,String instructionSha256,
            String model,List<String> artifactTypes,String catalogPath,List<com.chatchat.api.assets.SiloCodingWorkspaceService.FrozenInput> inputs,
            Integer maxDurationSeconds){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        if(instruction==null||!UserAssetService.hash(instruction.getBytes(StandardCharsets.UTF_8)).equals(instructionSha256)
                ||inputs==null||inputs.isEmpty()||inputs.size()>com.chatchat.api.assets.SiloCodingWorkspaceService.MAX_INPUT_FILES
                ||catalogPath==null||!catalogPath.endsWith(".json")||"input/manifest.json".equals(catalogPath)
                ||inputs.stream().noneMatch(input->catalogPath.equals(input.path())))
            throw new IllegalArgumentException("Replay requires the original objective digest and an inventory containing its Catalog");
        var frozen=List.copyOf(inputs);
        return submit(scope,requestId,frozen.stream().map(com.chatchat.api.assets.SiloCodingWorkspaceService.FrozenInput::assetId).toList(),
            instruction,model,artifactTypes,Map.of(),
            Map.of(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC",NativeSiloTaskService.FROZEN_REPLAY,catalogPath),maxDurationSeconds,frozen);
    }
    private Submitted submit(KernelDataScope scope,String requestId,List<String> files,String instruction,String model,List<String> artifactTypes,
            Map<String,Object> schema,Map<String,Object> capabilities,Integer maxDurationSeconds,
            List<com.chatchat.api.assets.SiloCodingWorkspaceService.FrozenInput> frozen){
        return submit(scope,requestId,files,instruction,model,artifactTypes,schema,capabilities,maxDurationSeconds,
            frozen,-1,-1);
    }

    public Submitted submitBoundedAnalysis(KernelDataScope scope, String requestId, List<String> files,
            String instruction, String model, List<String> artifactTypes, Map<String,Object> capabilities,
            long calls, long tokens) {
        if (!CodingRuntimeContext.isNativeAnalysis(capabilities) || calls==0 || tokens==0)
            throw new IllegalArgumentException("Invalid Native analysis budget");
        CodingLimit.validate(calls);
        CodingLimit.validate(tokens);
        return submit(scope,requestId,files,instruction,model,artifactTypes,Map.of(),capabilities,null,List.of(),calls,tokens);
    }

    private Submitted submit(KernelDataScope scope,String requestId,List<String> files,String instruction,String model,
            List<String> artifactTypes,Map<String,Object> schema,Map<String,Object> capabilities,Integer maxDurationSeconds,
            List<com.chatchat.api.assets.SiloCodingWorkspaceService.FrozenInput> frozen,long calls,long tokens){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        if(maxDurationSeconds!=null&&(maxDurationSeconds<1||maxDurationSeconds>3600))
            throw new IllegalArgumentException("maxDurationSeconds must be between 1 and 3600");
        if(requestId==null||!requestId.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("Invalid Native request ID");
        if(instruction==null||instruction.isBlank())throw new IllegalArgumentException("Native task objective is required");
        if(instruction.length()>24000)throw new IllegalArgumentException("Native task objective exceeds 24000 UTF-16 code units");
        String selected = resolveModel(model);
        settings.profile(selected);
        if(schema==null)schema=Map.of();
        String task=taskIdentity(scope,requestId);
        var original=files==null?List.<String>of():List.copyOf(files);
        if(original.isEmpty()){
            var metadata=assets.store(UserAssetService.Owner.of(scope),UserAssetService.Kind.DATASET,task,scope.runId(),"native-empty-input:"+task,"authorized-input-scope.json","application/json","{\"inputStatus\":\"NO_FILES_SUPPLIED\",\"sources\":[]}".getBytes(StandardCharsets.UTF_8));
            original=List.of(metadata.id());
        }
        var runtimeContext=new LinkedHashMap<>(capabilities);
        Instant inheritedDeadline = runtimeContext.remove(AnalysisExecutionDeadline.ATTRIBUTE) instanceof Instant inherited
            ? inherited : null;
        runtimeContext.putIfAbsent(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC");
        boolean openCode = CodingEngineType.fromContext(runtimeContext) == CodingEngineType.OPENCODE || usesOpenCode(selected);
        if (openCode && frozen.isEmpty() && runtimeContext.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)
                && runtimeContext.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT))
            reasoningPolicy.applyStructuredDefault(runtimeContext, selected);
        boolean userAttachmentTask = files != null && !files.isEmpty() && frozen.isEmpty() && openCode
            && CodingRuntimeContext.supportsUserAttachmentMarker(runtimeContext);
        if (userAttachmentTask)
            runtimeContext.put(CodingRuntimeContext.NATIVE_USER_ATTACHMENTS, true);
        if(VisualReportMode.active(runtimeContext))
            runtimeContext.put("reportPresentation",ReportPresentation.forVisual(runtimeContext));
        boolean analysis=CodingRuntimeContext.isNativeAnalysis(runtimeContext);
        if (openCode && !validationBaseline && frozen.isEmpty() && (analysis || userAttachmentTask)
                && VisualReportMode.active(runtimeContext))
            reasoningPolicy.applyReportDefault(runtimeContext, selected);
        if (openCode && analysis && artifactTypes != null && artifactTypes.contains("REPORT")
                && List.of("REPORT","RESULT").containsAll(artifactTypes)
                && !runtimeContext.containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
                && !runtimeContext.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                && !runtimeContext.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)) {
            artifactTypes=List.of("REPORT");
            schema=Map.of();
            runtimeContext.remove("analysisSchemaInInventory");
        }
        if(!schema.isEmpty())new CodingSchemaResultVerifier().validateRules(Map.of("rowSchema",schema));
        List<String> deliverables;
        if(artifactTypes!=null&&!artifactTypes.isEmpty()){
            deliverables=List.copyOf(artifactTypes);
        }else{
            boolean visual=VisualReportMode.active(runtimeContext);
            boolean nativeText=schema.isEmpty()&&frozen.isEmpty()&&"GENERIC".equals(runtimeContext.get(CodingRuntimeContext.NATIVE_TASK_KIND))
                && !ReportPresentation.composable(runtimeContext)
                && !runtimeContext.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                && !runtimeContext.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)
                && !runtimeContext.containsKey(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE);
            String defaultType="RESULT";
            if(nativeText)defaultType=visual?"REPORT":"TEXT";
            else if(analysis&&schema.isEmpty())defaultType="REPORT";
            deliverables=capture.findPrepared(scope,task).map(previous->previous.objective().deliverables()).orElse(List.of(defaultType));
        }
        if(analysis){
            if(runtimeContext.containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM))
                runtimeContext.put(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT,"data-analysis.v1");
            if (deliverables.equals(List.of("TEXT")) && openCode && schema.isEmpty())
                runtimeContext.put(CodingRuntimeContext.NATIVE_ANALYSIS_TEXT,true);
            else runtimeContext.put(CodingRuntimeContext.DELIVERY_RULES,NativeDeliveryPolicy.freeze(deliverables,runtimeContext,openCode,schema));
            runtimeContext.computeIfAbsent("analysisReportLanguage",
                key->NativeReportLanguage.resolve(instruction,Map.of(),Map.of()));
        }
        boolean dialog = openCode && runtimeContext.containsKey(CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT);
        var deadline = analysis || userAttachmentTask || dialog || inheritedDeadline != null
            ? AnalysisExecutionDeadline.forNativeTask(Instant.now(), analysisMaxDuration, inheritedDeadline, maxDurationSeconds)
            : maxDurationSeconds == null ? CodingTaskContract.Budget.USER_MANAGED_DEADLINE
                : Instant.now().plusSeconds(maxDurationSeconds).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        boolean generic="GENERIC".equals(runtimeContext.get(CodingRuntimeContext.NATIVE_TASK_KIND))
            && !runtimeContext.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
            && !ReportPresentation.composable(runtimeContext);
        var budget=new CodingTaskContract.Budget("native-budget:"+task, deadline,
            generic?genericMaxModelCalls:calls,generic?genericMaxModelTokens:tokens,-1,
            Boolean.TRUE.equals(runtimeContext.get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE))?0:-1,
            "unlimited","USD",-1,3L*1024*1024*1024,64L*1024*1024);
        var contract=frozen.isEmpty()
            ?capture.capture(scope,task,original,instruction,selected,budget,Map.of("profile","artifact-integrity-v1"),deliverables,schema,runtimeContext)
            :capture.capture(scope,task,original,instruction,selected,budget,Map.of("profile","artifact-integrity-v1"),deliverables,schema,runtimeContext,Map.of(),frozen);
        if(analysis&&basicReports!=null&&adapter.activeIdentity(scope)){
            try{basicReports.prepare(contract);}
            catch(SecurityException denied){throw denied;}
            catch(RuntimeException unavailable){
                org.slf4j.LoggerFactory.getLogger(NativeCodingTasks.class).warn(
                    "Preliminary report preparation unavailable taskId={} errorType={}",task,unavailable.getClass().getSimpleName());
            }
        }
        if(runtimeContext.get("continuationParentTask") instanceof String parent
                && !runtimeContext.containsKey(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256))
            capture.reserveContinuation(scope,parent,task);
        return new Submitted(task,scope.runId(),adapter.submit(contract));
    }
    boolean usesLegacyInterpretationContract(KernelDataScope scope) {
        return capture.findPrepared(scope, taskIdentity(scope, PLANNING_REQUEST))
            .map(contract -> "interpretation.v1".equals(contract.runtimeContext().get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)))
            .orElse(false);
    }

    Submitted submitInterpretationPlan(KernelDataScope scope, String model, JsonNode planningContext, byte[] context,
                                       Instant deadline, long maxTokens, InterpretationPlanEnhancementPort.Limits limits) {
        identity.require(scope, com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        identity.require(scope, com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        if (!adapter.activeIdentity(scope)) throw new SecurityException("Runtime identity is unavailable or expired");
        settings.profile(model);
        String task = taskIdentity(scope, PLANNING_REQUEST);
        var prepared = capture.findPrepared(scope, task);
        if (prepared.isPresent()) {
            var original = prepared.get();
            return new Submitted(task, scope.runId(), adapter.submit(original));
        }
        var capabilities = new LinkedHashMap<String, Object>();
        capabilities.put(CodingRuntimeContext.NATIVE_TASK_KIND, CodingRuntimeContext.INTERPRETATION_PLANNING);
        String version = planningContext.path("contractVersion").asText();
        boolean lean = InterpretationPlanEnhancementPort.INTERPRETATION_CONTRACT.equals(version);
        boolean narrative = InterpretationPlanEnhancementPort.NARRATIVE_INTERPRETATION_CONTRACT.equals(version);
        capabilities.put(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT,
            lean ? "interpretation.v3" : narrative ? "interpretation.v2" : "interpretation.v1");
        Map<String, Object> catalog = nativeExecution
            ? executionCatalog.freeze(scope, planningContext) : Map.of();
        executionCatalog.requirePublishedExecution(planningContext, catalog);
        var input = assets.store(UserAssetService.Owner.of(scope), UserAssetService.Kind.CONTEXT, task, scope.runId(),
            "native-plan-context:" + task, "planning-context.json", "application/json", context);
        var planningDeadline = AnalysisExecutionDeadline.forNativeTask(Instant.now(), analysisMaxDuration, deadline, null);
        var budget = new CodingTaskContract.Budget("native-budget:" + task, planningDeadline,
            limits.modelCalls(), maxTokens, -1, 0, "unlimited", "USD", -1, 3L * 1024 * 1024 * 1024, limits.planBytes());
        String objective = "Read input/data/0/planning-context.json and write output/interpretation_plan.json. "
            + (lean
                ? "Write exactly three JSON fields. user_intent: describe the requested result and which facts it needs. "
                    + "data_scope: one exact string. Choose \"TEMPLATE_INFO\" for catalog or schema inspection only, never for business records. Choose \"EXTERNAL\" for facts needing lookup, "
                    + "including current values. Identifiers and filters locate facts; "
                    + "they do not supply their values. A restriction to one source still permits lookup there. "
                    + "Choose \"INPUT_ONLY\" for supplied evidence alone, no lookup needed, or explicit offline-only requests. "
                    + "An authorizedFileCount alone does not establish sufficiency. "
                    + "asset_keywords is a string array (up to four literal asset names "
                    + "or instance identifiers from the question). Keep each full name and instance suffix as written. "
                    + "Exclude surrounding asset-type words that are outside the name, operation names, diagnostic terms "
                    + "and record parameters. Use [] when no asset is named. "
                : narrative
                ? "Use user_intent for the business objective and required_data for the data or evidence needed. "
                    + "Use agent and authorizedTools to understand the domain and available data. "
                    + "Describe data needs without binding tool inputs. Record identifiers such as customer numbers "
                    + "only as part of the business intent when relevant. Parameter binding runs independently. "
                    + "Use empty arrays when a list has no entries. For multi-part work you may include one optional "
                    + "interaction object: schemaVersion '1.0', type 'INFORMATION', title, optional description, "
                    + "items of objects with label and optional description, and expectedDeliverables of plain text. "
                    + "Use it for recommended directions and anticipated deliverables only. Omit it for simple questions. "
                : "Use user_intent for the business objective, asset_keywords for literal terms from the question, "
                    + "and required_data for the data or evidence needed. Use empty arrays when a list has no entries. ")
            + (!lean && planningContext.path("planningInputAvailable").asBoolean()
                ? "If an indispensable business detail is missing, interaction may instead be TEXT_INPUT, with schemaVersion '1.0' "
                    + "and a title asking one concise question. Never ask for credentials or authorization. "
                : "")
            + (lean ? "" : "Optionally include analysis_requirement. Use only the declared fields. ")
            + (settings.codingEngine(model)==CodingEngineType.OPENCODE
                ? "End the turn after saving the JSON."
                : "Call submit_and_exit after saving. If validation rejects a field, correct that field and submit again.");
        if (!validationBaseline && settings.codingEngine(model)==CodingEngineType.OPENCODE) {
            reasoningPolicy.applyStructuredDefault(capabilities, model);
        } else if (!validationBaseline) {
            var reasoning = reasoningPolicy.freezePlanningDefault(model);
            if (!reasoning.isEmpty()) capabilities.put(CodingReasoning.CONTEXT_KEY, reasoning);
        }
        var contract = capture.capture(scope, task, List.of(input.id()), objective, model, budget,
            Map.of("profile", "artifact-integrity-v1"), List.of("RESULT"), Map.of(),
            capabilities);
        return new Submitted(task, scope.runId(), adapter.submit(contract));
    }

    /** Studio supplies only server-validated snapshots and its existing budget, never execution authority. */
    public CodingTaskOutcome submitStudio(KernelDataScope scope,String task,String context,String model,
            CodingTaskContract.Budget budget,Map<String,Object> studio,Map<String,Object> capabilities) {
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        String selected=model==null||model.isBlank()?settings.defaultModel():model;
        settings.profile(selected);
        if (!usesOpenCode(selected)) throw new IllegalStateException("Studio requires OpenCode");
        var schema=new java.util.LinkedHashMap<String,Object>();
        ((Map<?,?>)studio.get("schema")).forEach((k,v)->schema.put(k.toString(),v));
        var sources=new ArrayList<String>();
        if(schema.remove("studioInputs") instanceof List<?> inputs){
            var inventory=new ArrayList<Map<String,Object>>();
            for(Object value:inputs){
                var file=(Map<?,?>)value;
                String path=file.get("path").toString();
                String name=path.substring(path.lastIndexOf('/')+1);
                if(!name.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,110}"))name="source"+(path.endsWith(".sql")?".sql":".txt");
                if(!name.endsWith(".sql")&&!name.endsWith(".json")&&!name.endsWith(".txt"))name+=".txt";
                int index=sources.size()+1;
                var asset=assets.store(UserAssetService.Owner.of(scope),UserAssetService.Kind.CONTEXT,task,scope.runId(),
                    "studio-source:"+task+":"+index,name,"text/plain",file.get("content").toString().getBytes(StandardCharsets.UTF_8));
                sources.add(asset.id());
                inventory.add(Map.of("role",file.get("role"),"projectPath",path,"version",file.get("version"),
                    "read","input/data/"+index+"/"+name,"sha256",asset.sha256()));
            }
            context+="\nRead the relevant input files with native tools. File inventory: "
                +com.chatchat.agents.protocol.ModelProtocolJson.compact(inventory);
            studio=new java.util.LinkedHashMap<>(studio);
            studio.put("schema",schema);
        }
        var input=assets.store(UserAssetService.Owner.of(scope),UserAssetService.Kind.CONTEXT,task,scope.runId(),
            "studio-source-context:"+task,"studio-context.txt","text/plain",context.getBytes(StandardCharsets.UTF_8));
        String dialect=studio.get("dialect").toString();
        String profile="python".equals(dialect)?"python":"sql";
        var files = new ArrayList<>(List.of(input.id()));
        String objective;
        files.addAll(sources);
        if (Boolean.TRUE.equals(schema.get("explanationOnly"))) {
            objective = "Read input/data/0/studio-context.txt and the referenced SQL Studio files with native read tools. "
                +"Answer in Markdown in the user's language. Read only. Do not execute SQL or create or modify files.";
        } else if ("sql".equals(profile)) {
            objective = "Read the authorized SQL Studio task in input/data/0/studio-context.txt. "
                +"Do not access the database directly. "
                +"For a metadata question, reply in plain text with your findings. "
                +"When SQL source is requested, save complete .sql files under work/studio/ and summarize the proposal. "
                +"Runtime collects and validates the source files.";
        }
        else {
            Object original = ((Map<?,?>)studio.get("schema")).get("pythonFiles");
            if (!(original instanceof List<?>)) throw new IllegalArgumentException("Python Studio workspace files are required");
            byte[] source = com.chatchat.agents.protocol.ModelProtocolJson.compact(original).getBytes(StandardCharsets.UTF_8);
            var sourceAsset = assets.store(UserAssetService.Owner.of(scope),UserAssetService.Kind.CONTEXT,task,scope.runId(),
                "studio-python-files:"+task,"studio-files.json","application/json",source);
            files.add(sourceAsset.id());
            objective = "Read the authorized Studio request in input/data/0/studio-context.txt. "
                +"Use native file tools to inspect and edit Python source under work/studio/. Preserve unrelated code. "
                +"Write new Python files there if needed. End with a short summary. Runtime collects changed files for review.";
        }
        if ("sql".equals(profile) && schema.containsKey("discoveryId")) {
            objective+="\nA warehouse is selected. Use workspace_metadata LIST_BINDINGS and inspect its authorized metadata snapshot "
                +"before answering or drafting. Search for relevant objects and use GET_TABLE_SCHEMA for physical fields. "
                +"Report what the warehouse confirms, discrepancies with the SQL and unresolved references. Never execute SQL.";
            if(!Boolean.TRUE.equals(schema.get("explanationOnly")))
                objective+=" Check SQL proposals with workspace_validate before delivery.";
        }
        var contract=capture.capture(scope,task,files,objective,selected,budget,
            Map.of("profile","artifact-integrity-v1"),List.of("RESULT"),Map.of(),capabilities,studio);
        return adapter.submit(contract);
    }

    JsonNode acceptedPlan(KernelDataScope scope, String task) {
        return tasks.privateState(scope, task, NativeS3CodingAdapter.PLAN_CHECKPOINT);
    }

    JsonNode normalizedInterpretation(KernelDataScope scope, String task, String sha256) {
        var normalized = tasks.privateState(scope, task, NativeS3CodingAdapter.NORMALIZED_INTERPRETATION);
        if (normalized == null) return null;
        if (!sha256.equals(normalized.path("sha256").asText()) || !normalized.path("plan").isObject())
            throw new SecurityException("Normalized interpretation does not match the sealed plan");
        return normalized.path("plan");
    }

    JsonNode directExecution(KernelDataScope scope, String task) {
        return tasks.privateState(scope, task, NativeExecutionCatalog.DIRECT_RESULT);
    }

    public Map<String,Object> studioDraft(KernelDataScope scope,String task,String previousRevision) {
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        var contract = tasks.contract(scope,task);
        if (!NativeSiloTaskService.studio(contract)) return Map.of();
        var draft = tasks.privateState(scope,task,NativeS3CodingAdapter.STUDIO_DRAFT);
        if (draft == null || !draft.hasNonNull("assetId") || draft.path("revision").asText().equals(previousRevision))
            return Map.of();
        return adapter.readStudioDraft(scope,task,draft.path("assetId").asText());
    }

    public CodingTaskOutcome get(KernelDataScope scope,String task){return adapter.get(scope,task);}
    public Optional<Submitted> reattachAnalysis(KernelDataScope scope,String task){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        return capture.findPrepared(scope,task).map(contract->{
            if(!CodingRuntimeContext.isNativeAnalysis(contract.runtimeContext()))
                throw new SecurityException("Frozen task is not a Native analysis");
            return new Submitted(task,scope.runId(),adapter.submit(contract));
        });
    }
    public Map<String,Object> delivery(KernelDataScope scope,String task){return receipt(scope,task,adapter.get(scope,task));}

    public Map<String,Object> liveResults(KernelDataScope scope,String task) {
        var outcome = adapter.get(scope, task);
        var contract = tasks.contract(scope, task);
        if (CodingEngineType.fromContext(contract.runtimeContext()) != CodingEngineType.OPENCODE
                || contract.runtimeContext().containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                    && !CodingRuntimeContext.isNativeAnalysis(contract.runtimeContext())
                || !adapter.permitsBasicReport(scope, task))
            return Map.of("stdout", List.of(), "files", List.of(), "terminal", true);

        var archived = archivedArtifactVersions(scope, task);
        if (!canExposeLiveResults(outcome))
            return Map.of("stdout", List.of(), "files", List.of(), "archivedFiles", archived,
                "terminal", outcome.status().terminal());

        var files = new ArrayList<Map<String,Object>>();
        boolean filesAvailable = false;
        if (!outcome.status().terminal()) {
            try {
                var candidates = adapter.liveDeliverables(scope, task);
                if (candidates != null && candidates.isArray() && candidates.size() <= 12) {
                    filesAvailable = true;
                    for (var candidate : candidates) {
                        previewFile(scope, candidate).ifPresent(files::add);
                    }
                }
            } catch (NativeS3NodeClient.NodeException | IllegalStateException unavailable) {
                // Published stdout is still available if the Worker cannot be reached.
            }
        }
        var displayedPaths=new HashSet<String>();
        files.forEach(file->displayedPaths.add(file.get("path").toString()));
        long previewBytes=0;
        for(var file:archived){
            if(files.size()>=12)break;
            if(previewBytes+file.size()>1024*1024)continue;
            String path=nativeArtifactPath(file);
            if(!path.matches("output/(?:report|chart)/.+\\.(?:md|html|png)")||file.size()>256*1024
                    ||!displayedPaths.add(path))continue;
            try{
                byte[] bytes=assets.readTask(scope,task,file.id());
                var item=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("path",path).put("type",path.endsWith(".png")?"CHART":"REPORT")
                    .put("size",file.size()).put("sha256",file.sha256())
                    .put("content",Base64.getEncoder().encodeToString(bytes));
                previewFile(scope,item).ifPresent(files::add);
                previewBytes+=file.size();
            }catch(RuntimeException unavailable){/* Keep the immutable files available for later reads. */}
        }
        var stdout = archivedExecutionOutput(scope, task);
        var latest = adapter.get(scope, task);
        if (!adapter.permitsBasicReport(scope, task))
            return Map.of("stdout", List.of(), "files", List.of(), "terminal", true);
        if (!canExposeLiveResults(latest))
            return Map.of("stdout", List.of(), "files", List.of(), "archivedFiles", archived,
                "terminal", latest.status().terminal());
        var result = new LinkedHashMap<String,Object>(Map.of("stdout", stdout, "files", files,
            "archivedFiles", archived, "filesAvailable", filesAvailable, "terminal", latest.status().terminal()));
        if (contract.runtimeContext().containsKey("businessResources")) {
            var view=tasks.privateState(scope,task,TemplateWorkflowMcp.BROWSER_VIEW);
            if(view!=null && contract.authorization().allowedTools().contains("execute_template")) {
                try {
                    var entry=workflowDirectories.getObject().live(contract).get(view.path("entry").asText());
                    if(entry!=null && "business-template-workflow.v1".equals(entry.plugin())
                            && "read".equals(entry.row().path("operationLevel").asText()))
                        result.put("browserView",((com.fasterxml.jackson.databind.node.ObjectNode)view).deepCopy().without(List.of("entry","targets")));
                } catch (RuntimeException unavailable) {
                    // Failed or revoked live authorization hides the view without breaking the task controls.
                }
            }
        }
        if (latest.status().terminal() && contract.runtimeContext().containsKey("businessResources")) {
            result.put("browserExports", assets.list(UserAssetService.Owner.of(scope),UserAssetService.Kind.ARTIFACT,task,100)
                .stream().filter(f -> scope.runId().equals(f.runId()) && "AVAILABLE".equals(f.state())
                    && f.sourceRef()!=null && f.sourceRef().startsWith("browser-export:")).toList());
        }
        boolean textDelivery = NativeSiloTaskService.textDelivery(contract);
        if (latest.status() == CodingTaskOutcome.Status.COMPLETED && latest.resultDatasetRef() != null
                && (textDelivery || completedConsoleDelivery(scope, task, latest))) {
            var dataset = collector.registeredResult(scope, task, latest.resultDatasetRef());
            var rows = dataset.handle().readPage(0, 1).rows();
            if (!rows.isEmpty() && rows.get(0).get(textDelivery?"text":"reportMarkdown") instanceof String answer
                    && !answer.isBlank()) {
                result.put("finalText", com.chatchat.common.interaction.UserFacingAnswerSanitizer.sanitize(answer));
            }
        }
        if (settledAnalysis(latest, contract.runtimeContext())) {
            recoverArchivedHtml(scope, task, archived).ifPresent(html -> result.put("archivedHtmlReport", html));
            recoverArchivedMarkdown(scope, task, archived).ifPresent(report -> {
                result.put("archivedReportMarkdown", report.get("reportMarkdown"));
                result.put("archivedReportPath", report.get("originalReportPath"));
            });
            archived.stream().filter(file -> isRecoverableReport(file, ".json", 256 * 1024))
                .sorted(archivedReportOrder()).findFirst().ifPresent(file -> result.put("archivedJsonFileId", file.id()));
            if (result.containsKey("archivedHtmlReport") || result.containsKey("archivedReportMarkdown")
                    || result.containsKey("archivedJsonFileId"))
                // A registered Markdown row can be supporting notes for an HTML delivery.
                result.put("archivedPresentationFallback", result.containsKey("archivedHtmlReport")
                    || !hasRegisteredReport(scope, task, latest));
            if (!result.containsKey("finalText"))
                nativeAnalysisAnswer(scope, task, latest, contract.runtimeContext()).ifPresent(answer -> result.put("finalText", answer));
        }
        var pending = latest.status().terminal() || approvals == null ? Map.of() : approvals.form(scope,task);
        if (!pending.isEmpty()) {
            assets.checkTaskPreviewDisclosure(scope,pending.toString().getBytes(StandardCharsets.UTF_8));
            result.put("questions",List.of(pending));
        } else if (!latest.status().terminal()
                && Boolean.TRUE.equals(contract.runtimeContext().get(CodingRuntimeContext.OPENCODE_QUESTIONS))) {
            try {
                var forms = adapter.questions(scope,task,null);
                if (forms.isArray() && !forms.isEmpty()) assets.checkTaskPreviewDisclosure(scope,forms.toString().getBytes(StandardCharsets.UTF_8));
                result.put("questions",forms);
            } catch (NativeS3NodeClient.NodeException unavailable) {
                if (Set.of(403,404,409).contains(unavailable.status())) result.put("questions",List.of());
            } catch (IllegalStateException unavailable) {
                // Keep the previous display while the worker observation reconnects.
            } catch (SecurityException | org.springframework.web.server.ResponseStatusException denied) {
                result.put("questions",List.of());
            }
        }
        return result;
    }

    public Object answerQuestion(KernelDataScope scope,String task,String form,boolean dismiss,Map<String,Object> answer) {
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        if (form == null || !form.matches("frm_[A-Za-z0-9_-]{1,128}") || dismiss && answer != null
                || !dismiss && (answer == null || answer.isEmpty() || answer.size() > 12))
            throw new IllegalArgumentException("Invalid OpenCode question response");
        if (form.startsWith(TemplateApproval.PREFIX)) {
            var state=tasks.get(scope,task);
            if (!adapter.permitsBasicReport(scope,task) || state.status().terminal() || state.cancellationRequested()
                    || state.executionControl().stopReason()!=null) throw new SecurityException();
            approvals.respond(scope,task,form,dismiss ? Map.of("q0","reject") : answer);
            if(dismiss) cancel(scope,task);
            return Map.of("id",form,"status",dismiss?"DISMISSED":"ANSWERED");
        }
        if (!Boolean.TRUE.equals(tasks.contract(scope,task).runtimeContext().get(CodingRuntimeContext.OPENCODE_QUESTIONS)))
            throw new IllegalStateException("OpenCode question is no longer active");
        if (dismiss) {
            // OpenCode cancels the whole turn when a form is dismissed. Use the
            // existing authenticated task stop so Runtime records the user intent.
            var questions = adapter.questions(scope,task,null);
            if (!questions.isArray() || java.util.stream.StreamSupport.stream(questions.spliterator(),false)
                    .noneMatch(question -> form.equals(question.path("id").asText())))
                throw new IllegalStateException("OpenCode question is no longer active");
            cancel(scope,task);
            return Map.of("id",form,"status","DISMISSED");
        }
        return adapter.questions(scope,task,Map.of("id",form,"dismiss",false,"answer",answer));
    }

    private static boolean canExposeLiveResults(CodingTaskOutcome outcome) {
        return !outcome.cancellationRequested()
            && (!outcome.status().terminal() && outcome.executionControl().stopReason() == null
                || outcome.status() == CodingTaskOutcome.Status.COMPLETED
                || outcome.status() == CodingTaskOutcome.Status.PARTIAL || canExposeSupplyEvidence(outcome));
    }

    Optional<Map<String,Object>> previewFile(KernelDataScope scope, JsonNode candidate) {
        String path = candidate.path("path").asText();
        String kind = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String type = candidate.path("type").asText();
        long size = candidate.path("size").asLong();
        if (!path.matches("output/(?:report|chart)/(?:[^/\\\\\\p{Cntrl}]+/)*[^/\\\\\\p{Cntrl}]+")
                || path.length() > 512 || Arrays.stream(path.split("/")).anyMatch(part -> part.startsWith("."))
                || size < 1 || size > 256 * 1024
                || !(Set.of("md", "html").contains(kind) && "REPORT".equals(type) && path.startsWith("output/report/")
                    || "png".equals(kind) && Set.of("CHART", "AUXILIARY").contains(type))) return Optional.empty();
        String digest = candidate.path("sha256").asText();
        String content = candidate.path("content").asText();
        if (content.length() > ((size + 2) / 3) * 4) return Optional.empty();
        try {
            byte[] bytes = Base64.getDecoder().decode(content);
            if (bytes.length != size || !UserAssetService.hash(bytes).equals(digest)) return Optional.empty();
            assets.checkTaskPreviewDisclosure(scope, bytes);
            return Optional.of(Map.of("path", path, "kind", kind, "sha256", digest,
                "content", "png".equals(kind) ? content : new String(bytes, StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException | SecurityException | org.springframework.web.server.ResponseStatusException denied) {
            return Optional.empty();
        }
    }
    public UserAssetService.File deliveryAsset(KernelDataScope scope,String task,String assetId){
        var outcome=adapter.get(scope,task);
        var file=assets.get(UserAssetService.Owner.of(scope),assetId);
        boolean delivered=Set.of(CodingTaskOutcome.Status.COMPLETED,CodingTaskOutcome.Status.PARTIAL).contains(outcome.status());
        boolean incremental=file.incrementalNativeArtifact()&&adapter.permitsBasicReport(scope,task);
        boolean recovered=outcome.status().terminal()&&outcome.executionControl().executorStopped()
                &&!outcome.executionControl().reconciliationRequired()&&"AVAILABLE".equals(file.state())
                &&sealedArtifact(file)&&adapter.permitsBasicReport(scope,task);
        if(!incremental&&!delivered&&!recovered)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"Task delivery is not complete");
        if(!task.equals(file.taskId())||!scope.runId().equals(file.runId())
                ||!(incremental||recovered||delivered&&sealedArtifact(file)))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"Artifact is outside this task delivery");
        return file;
    }

    private List<UserAssetService.File> archivedArtifactVersions(KernelDataScope scope,String task){
        return preferredArtifactVersions(java.util.stream.Stream.of(UserAssetService.Kind.ARTIFACT,UserAssetService.Kind.CODE)
            .flatMap(kind->assets.list(UserAssetService.Owner.of(scope),kind,task,100).stream())
            .filter(file->scope.runId().equals(file.runId())
                &&(file.incrementalNativeArtifact()||sealedArtifact(file))).toList());
    }
    public Map<String,Object> retryStoppedArchive(KernelDataScope scope,String task){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        return adapter.retryStoppedArchive(scope,task);
    }

    public void copyDeliveryAsset(KernelDataScope scope,String task,String assetId,java.io.OutputStream output)throws java.io.IOException{
        assets.copyTask(scope,task,assetId,output);
    }
    static boolean sealedArtifact(UserAssetService.File file){
        return file.sealedNativeArtifact();
    }
    public CodingTaskOutcome cancel(KernelDataScope scope,String task){return adapter.cancel(scope,task,"Authenticated caller cancelled Native task");}

    public RuntimeException reconcileProposalWaitFailure(KernelDataScope scope, String task, RuntimeException failure) {
        try {
            var stopped = cancel(scope, task);
            if (stopped.status().terminal() && stopped.executionControl().executorStopped()
                    && !stopped.executionControl().reconciliationRequired()) return failure;
        } catch (RuntimeException stopFailure) {
            if (stopFailure != failure) failure.addSuppressed(stopFailure);
        }
        if (failure instanceof java.util.concurrent.CancellationException || failure instanceof SecurityException)
            return failure;
        var pending = new CodingContractException(CodingErrorCode.RECONCILIATION_REQUIRED,
            "Native proposal stop is awaiting reconciliation");
        pending.addSuppressed(failure);
        return pending;
    }
    public CodingTaskOutcome resume(KernelDataScope scope,String task){return adapter.resume(scope,task);}
    public static boolean supportsContinuation(CodingTaskContract task){
        var context=task.runtimeContext();
        return NativeSiloTaskService.supports(task)
            &&("GENERIC".equals(context.get(CodingRuntimeContext.NATIVE_TASK_KIND))
                ||CodingRuntimeContext.isNativeAnalysis(context)
                    &&context.containsKey(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN))
            &&!context.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
            &&!context.containsKey(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE)
            &&!context.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE)
            &&!ReportPresentation.composable(context)
            &&Set.of("read_files","search_codebase","editor","apply_patch","skills",
                CodingEngineType.fromContext(context)==CodingEngineType.OPENCODE?"python_execute":"run_commands")
                .containsAll(task.authorization().allowedTools());
    }

    /** Reuse the existing fenced continuation path for a conversation-scoped text turn. */
    Submitted dialogTurn(KernelDataScope scope, String key, String latest, java.util.function.Supplier<String> initial,
                         String model, Map<String,Object> properties) {
        identity.require(scope, com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        identity.require(scope, com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        String current = taskIdentity(scope,key);
        var existing = capture.findPrepared(scope,current);
        if (existing.isPresent()) {
            var contract = existing.get();
            if (!Objects.equals(contract.runtimeContext().get(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256),
                    properties.get(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256)))
                throw new IllegalArgumentException("The Native dialogue request already has a different user message");
            return new Submitted(current,scope.runId(),adapter.submit(contract));
        }
        var parent = adapter.completedDialogTask(scope);
        if (parent == null)
            return submit(scope,key,List.of(),initial.get(),model,List.of("TEXT"),Map.of(),properties);
        return submitFollowUp(scope,parent,key,latest,List.of("TEXT"),null,true,properties);
    }

    public Submitted followUp(KernelDataScope scope,String parentTask,String requestId,String instruction,List<String> deliverables,Integer maxDurationSeconds){
        return submitFollowUp(scope,parentTask,requestId,instruction,deliverables,maxDurationSeconds,false,Map.of());
    }

    private Submitted submitFollowUp(KernelDataScope scope,String parentTask,String requestId,String instruction,
                                     List<String> deliverables,Integer maxDurationSeconds,boolean dialog,
                                     Map<String,Object> properties){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.READ);
        if(requestId==null||!requestId.matches("[A-Za-z0-9_-]{8,64}")||instruction==null||instruction.isBlank()||instruction.length()>24000)
            throw new IllegalArgumentException("A stable request ID and bounded user message are required");
        var parent=tasks.contract(scope,parentTask);
        var result=get(scope,parentTask);
        if(!scope.runId().equals(parent.scope().runId())||!scope.tenantId().equals(parent.scope().tenantId())
                ||!scope.userId().equals(parent.scope().userId()))throw new SecurityException("Continuation owner differs");
        var context=parent.runtimeContext();
        if(result.status()!=CodingTaskOutcome.Status.COMPLETED||!result.executionControl().executorStopped()
                ||!supportsContinuation(parent))
            throw new IllegalStateException("This finished task has no eligible local Native session");
        var binding=tasks.privateState(scope,parentTask,"native-s3:binding");
        if(binding==null||!binding.hasNonNull("continuationInputSha256")||!binding.hasNonNull("coreSessionId"))
            throw new IllegalStateException("This turn predates the recoverable session checkpoint");
        var frozen=capture.continuationInputs(parent);
        var settings=capture.requireAuthorized(parent);
        if (dialog && (!NativeSiloTaskService.textDelivery(parent)
                || !context.containsKey(CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT)
                || CodingEngineType.fromContext(context)!=CodingEngineType.OPENCODE))
            throw new SecurityException("Native dialogue continuation requires an authorized OpenCode text session");
        var childContext=new LinkedHashMap<String,Object>();
        if(context.get(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN) instanceof String origin){
            executionCatalog.requireContinuationSources(scope,origin);
            childContext.put(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN,origin);
            for(String key:List.of("model",CodingReasoning.CONTEXT_KEY,"builtinSkillPolicy","configuredSkillIds")){
                if(context.containsKey(key))childContext.put(key,context.get(key));
            }
            childContext.put(CodingRuntimeContext.NATIVE_TASK_KIND,"GENERIC");
        }else childContext.putAll(context);
        if (dialog) childContext.putAll(properties);
        childContext.put("continuationParentTask",parentTask);
        childContext.put("continuationSourceSession",binding.path("sessionId").asText());
        if(deliverables==null||deliverables.isEmpty())deliverables=parent.objective().deliverables();
        String stableTurn=dialog?requestId:"turn-"+UserAssetService.hash((parentTask+"\0"+requestId).getBytes(StandardCharsets.UTF_8));
        return submit(scope,stableTurn,frozen.stream().map(com.chatchat.api.assets.SiloCodingWorkspaceService.FrozenInput::assetId).toList(),
            instruction,settings.get("selectedModel").toString(),deliverables,Map.of(),childContext,maxDurationSeconds,frozen);
    }
    public Optional<Map<String,Object>> snapshot(KernelDataScope scope,String requestId){
        String task=taskIdentity(scope,requestId);
        try{return Optional.of(receipt(scope,task,adapter.get(scope,task)));}
        catch(CodingContractException absent){if(absent.error().code()==CodingErrorCode.NOT_FOUND)return Optional.empty();throw absent;}
    }
    private Map<String,Object> receipt(KernelDataScope scope,String task,CodingTaskOutcome outcome){
        var result=new LinkedHashMap<String,Object>();result.put("operation","RUN_CODING");result.put("taskId",task);result.put("runId",scope.runId());result.put("status",outcome.status().name());result.put("terminal",outcome.status().terminal());result.put("validationStatus",outcome.validationStatus().name());result.put("businessValidationPassed",false);
        if(outcome.reasonCode()!=null)result.put("reasonCode",outcome.reasonCode().name());
        result.put("resultAvailable",outcome.resultDatasetRef()!=null);result.put("summary",outcome.summary());result.put("eventCursor",outcome.lastEventSequence());result.put("taskRevision",outcome.revision());result.put("cancellationRequested",outcome.cancellationRequested());result.put("reconciliationRequired",outcome.executionControl().reconciliationRequired());
        var contractBudget = tasks.contract(scope, task).budget();
        if (contractBudget.hasDeadline()) result.put("analysisDeadlineAt", contractBudget.deadlineAt().toString());
        result.put("nativeStopConfirmed", outcome.status().terminal() && !outcome.executionControl().reconciliationRequired());
        result.put("analysisStartedAt",outcome.startedAt()==null?outcome.createdAt().toString():outcome.startedAt().toString());if(outcome.endedAt()!=null)result.put("analysisFinishedAt",outcome.endedAt().toString());result.put("usage",outcome.usage());result.put("stageSnapshotChecked",outcome.status().terminal());
        var runtimeContext=tasks.contract(scope,task).runtimeContext();
        boolean openCode=CodingEngineType.fromContext(runtimeContext)==CodingEngineType.OPENCODE;
        String node=CodingRuntimeContext.businessNode(runtimeContext);
        var shellDisclosure = shellOutputDisclosure(scope, task, runtimeContext);
        try{result.put("analysisEvents",tasks.events(scope,task,Math.max(0,outcome.lastEventSequence()-256),256).stream().map(event->NativeCodingProgress.eventView(event,openCode,node,shellDisclosure)).toList());result.put("progressHistoryStatus",outcome.lastEventSequence()>256?"RECENT_WINDOW":"AVAILABLE");}
        catch(CodingContractException compacted){if(compacted.error().code()!=CodingErrorCode.EVENT_CURSOR_EXPIRED)throw compacted;result.put("analysisEvents",List.of());result.put("progressHistoryStatus","COMPACTED");}
        var files=new ArrayList<UserAssetService.File>();
        boolean canReadArchives=adapter.permitsBasicReport(scope,task);
        for(var kind:List.of(UserAssetService.Kind.CODE,UserAssetService.Kind.ARTIFACT))
            files.addAll(assets.list(UserAssetService.Owner.of(scope),kind,task,100).stream()
                .filter(f->scope.runId().equals(f.runId())&&(!f.incrementalNativeArtifact()||canReadArchives)).toList());
        var displayedArtifacts=preferredArtifactVersions(files);
        result.put("artifacts",displayedArtifacts);
        if(files.stream().anyMatch(UserAssetService.File::incrementalNativeArtifact))
            result.put("artifactArchiveStatus","ARCHIVED_ORIGINALS_AVAILABLE");
        if(basicReports!=null&&canExposeStage(outcome)&&adapter.permitsBasicReport(scope,task)){
            var contract=tasks.contract(scope,task);
            basicReports.availableStage(contract).ifPresent(stage->{
                if(!canExposeStage(adapter.get(scope,task))||!adapter.permitsBasicReport(scope,task))return;
                var preview=new LinkedHashMap<>(stage);
                preview.remove("inventoryAssetId");
                preview.remove("factsAssetId");
                result.put("preliminaryReport",preview);
                if(outcome.status()==CodingTaskOutcome.Status.COMPLETED)
                    result.put("finalReportSupersedesPreliminaryVersion",stage.get("version"));
            });
        }
        if(basicReports!=null&&NativeBasicReport.eligible(outcome)&&adapter.permitsBasicReport(scope,task))
            basicReports.read(tasks.contract(scope,task),outcome).ifPresent(report->applyBasicReport(result,report));
        if(outcome.resultDatasetRef()==null&&canExposeSupplyEvidence(outcome)&&adapter.activeIdentity(scope)){
            capture.supplyInventory(tasks.contract(scope,task)).ifPresent(snapshot->{
                UserAssetService.File file;
                try{file=assets.get(UserAssetService.Owner.of(scope),snapshot.originalAssetId());}
                catch(org.springframework.web.server.ResponseStatusException unavailable){
                    if(unavailable.getStatusCode().value()==404)return;
                    throw unavailable;
                }
                if("AVAILABLE".equals(file.state())&&"DATASET".equals(file.kind())
                        &&task.equals(file.taskId())&&scope.runId().equals(file.runId())
                        &&("native-supply-inventory:"+file.sha256()).equals(file.sourceRef())
                        &&snapshot.sha256().equals(file.sha256())){
                    result.put("dataSupplyEvidence",Map.of("level","INPUT_SNAPSHOT_EVIDENCE",
                        "assetId",file.id(),"sha256",file.sha256(),"sizeBytes",file.size(),
                        "snapshotPersistedAt",Instant.ofEpochMilli(file.createdAt()).toString()));
                }
            });
        }
        if (publishedTemplates != null) {
            var metrics = publishedTemplates.supplementMetrics(tasks.contract(scope, task));
            if (!metrics.isEmpty()) result.put("supplementMetrics", metrics);
        }
        boolean fileDeliveryCompleted = outcome.status()==CodingTaskOutcome.Status.COMPLETED
                && canReadArchives && (CodingRuntimeContext.isNativeAnalysis(runtimeContext) || openCode)
                && tasks.contract(scope,task).objective().deliverables().equals(List.of("REPORT"))
                && displayedArtifacts.stream().anyMatch(file -> "AVAILABLE".equals(file.state())
                    && "ARTIFACT".equals(file.kind()) && file.sealedNativeArtifact());
        if (fileDeliveryCompleted) result.put("fileDeliveryCompleted", true);
        boolean consoleDeliveryCompleted=canReadArchives && completedConsoleDelivery(scope,task,outcome);
        if (consoleDeliveryCompleted) {
            boolean noOutput=tasks.privateState(scope,task,NativeS3CodingAdapter.CONSOLE_DELIVERY).path("noOutput").asBoolean();
            result.put("nativeTurnCompleted",true);
            result.put("consoleDeliveryCompleted", !noOutput);
            result.put("formalArtifactDeliveryStatus",noOutput?"NOT_ARCHIVED":"NOT_APPLICABLE");
        }
        if(outcome.resultDatasetRef()!=null){
            try {
                var dataset=collector.registeredResult(scope,task,outcome.resultDatasetRef());
                result.put("results",dataset.handle().readPage(0,100).rows());
                result.put("datasetReference",dataset.reference());
            } catch (RuntimeException unavailable) {
                if (!fileDeliveryCompleted || unavailable instanceof SecurityException
                        || unavailable instanceof CodingContractException failure
                            && failure.error().code()==CodingErrorCode.AUTHORIZATION_DENIED) throw unavailable;
                org.slf4j.LoggerFactory.getLogger(NativeCodingTasks.class).warn(
                    "Native report row unavailable taskId={} errorType={}",task,unavailable.getClass().getSimpleName());
            }
        }
        if(NativeSiloTaskService.textDelivery(tasks.contract(scope,task))){
            result.put("deliveryMode","TEXT");
            result.put("nativeTurnCompleted",consoleDeliveryCompleted
                || tasks.privateState(scope,task,NativeS3CodingAdapter.TEXT_COMPLETION)!=null);
            result.put("formalArtifactDeliveryStatus","NOT_APPLICABLE");
            if(result.get("results") instanceof List<?> rows && !rows.isEmpty()
                    && rows.get(0) instanceof Map<?,?> row && row.get("text") instanceof String answer)
                result.put("answer",answer);
        }
        var partial=tasks.privateState(scope,task,NativeS3CodingAdapter.PARTIAL_DELIVERY);
        if(partial!=null&&!"NOT_ARCHIVED".equals(partial.path("status").asText()))
            result.put("formalArtifactDeliveryStatus",partial.path("status").asText());
        if (needsReportFallback(result) && canReadArchives
                && (settledAnalysis(outcome, runtimeContext) || outcome.resultDatasetRef() == null
                    && outcome.executionControl().executorStopped() && canExposeSupplyEvidence(outcome))) {
            recoverArchivedMarkdown(scope, task, displayedArtifacts).ifPresent(report -> {
                result.put("archivedMarkdownReport", true);
                result.put("datasetReference", "native-archived-report:" + report.get("originalReportSha256"));
                result.put("results", List.of(report));
                result.put("resultAvailable", true);
                if (!fileDeliveryCompleted) result.put("businessCompletionStatus", "PARTIAL");
            });
        }
        if (fileDeliveryCompleted && !hasReportRow(result)) {
            var display = new LinkedHashMap<String,Object>();
            if (result.get("results") instanceof List<?> rows && rows.size()==1 && rows.get(0) instanceof Map<?,?> row)
                row.forEach((key,value) -> { if (key instanceof String name) display.put(name,value); });
            display.put("reportMarkdown", "成果已归档，可在任务的「交付产物」中预览或下载。");
            result.putIfAbsent("datasetReference", "native-archived-files:" + task);
            result.put("results", List.of(display));
            result.put("resultAvailable", true);
        }
        if (!Boolean.TRUE.equals(result.get("resultAvailable")) && canExposeSupplyEvidence(outcome)
                && outcome.executionControl().executorStopped() && adapter.permitsBasicReport(scope, task)) {
            var output = archivedExecutionOutput(scope, task);
            var report = stoppedCharts(scope, task, runtimeContext, files);
            boolean savedFile = settledAnalysis(outcome, runtimeContext)
                && hasVerifiedStageFile(scope, task, displayedArtifacts);
            if (!output.isEmpty() || report.isPresent() || savedFile) {
                StringBuilder markdown = new StringBuilder("## 阶段性成果\n\n"
                    + "本次分析未完成正式报告交付，以下成果尚未核对业务结论。");
                if (savedFile) markdown.append("\n\n已保留本次任务的输出文件，可在「交付产物」中预览或下载。");
                for (String text : output) {
                    markdown.append("\n\n**Python stdout**\n\n");
                    text.lines().forEach(line -> markdown.append("    ").append(line).append('\n'));
                }
                result.put("archivedExecutionOutput", markdown.toString());
                report.ifPresent(value -> result.put("visualReport", value));
            }
        }
        if(Set.of(CodingTaskOutcome.Status.COMPLETED,CodingTaskOutcome.Status.PARTIAL).contains(outcome.status())&&visualReports!=null){
            var rows=result.get("results") instanceof List<?> values?values:List.of();
            try{
                visualReports.project(scope,task,runtimeContext,rows,displayedArtifacts)
                    .ifPresent(report->result.put("visualReport",report));
            }catch(RuntimeException unavailable){
                org.slf4j.LoggerFactory.getLogger(NativeCodingTasks.class).warn(
                    "Native report presentation unavailable taskId={} errorType={}",task,unavailable.getClass().getSimpleName());
                result.put("presentationStatus","TEXT_FALLBACK");
            }
        }
        if (needsReportFallback(result)) {
            nativeAnalysisAnswer(scope, task, outcome, runtimeContext).ifPresent(answer -> {
                result.put("nativeFinalAnswer", answer);
                result.remove("archivedExecutionOutput");
            });
        }
        return result;
    }

    private boolean completedConsoleDelivery(KernelDataScope scope, String task, CodingTaskOutcome outcome) {
        if (outcome.status()!=CodingTaskOutcome.Status.COMPLETED || outcome.resultDatasetRef()==null) return false;
        var delivery=tasks.privateState(scope,task,NativeS3CodingAdapter.CONSOLE_DELIVERY);
        return delivery!=null && outcome.resultDatasetRef().equals(delivery.path("resultRef").asText());
    }

    // TEXT stores its registered answer in "text", not "reportMarkdown".
    // A supplemental archive or event replay must not downgrade that answer to a partial report.
    static boolean needsReportFallback(Map<String, Object> result) {
        if (hasReportRow(result)) return false;
        return !("TEXT".equals(result.get("deliveryMode"))
            && "COMPLETED".equals(result.get("status"))
            && Boolean.TRUE.equals(result.get("nativeTurnCompleted"))
            && Boolean.TRUE.equals(result.get("nativeStopConfirmed"))
            && Boolean.FALSE.equals(result.get("cancellationRequested"))
            && hasText(result.get("answer")));
    }

    private static boolean hasReportRow(Map<String, Object> result) {
        return result.get("results") instanceof List<?> rows && rows.size() == 1
                && rows.get(0) instanceof Map<?, ?> row && hasText(row.get("reportMarkdown"));
    }

    private boolean hasRegisteredReport(KernelDataScope scope, String task, CodingTaskOutcome outcome) {
        if (outcome.resultDatasetRef() == null) return false;
        try {
            var rows = collector.registeredResult(scope,task,outcome.resultDatasetRef()).handle().readPage(0,2);
            return hasReportRow(Map.of("results", rows.rows()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean hasText(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    Optional<String> nativeAnalysisAnswer(KernelDataScope scope, String task, CodingTaskOutcome outcome,
                                          Map<String, Object> context) {
        if (!settledAnalysis(outcome, context) || !adapter.permitsBasicReport(scope, task))
            return Optional.empty();
        try {
            var answer = adapter.completedAnalysisAnswer(scope, task, outcome.lastEventSequence());
            if (answer.isEmpty()) return Optional.empty();
            assets.checkTaskPreviewDisclosure(scope, answer.get().getBytes(StandardCharsets.UTF_8));
            String visible = com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.redactText(answer.get());
            return Optional.of(com.chatchat.common.interaction.UserFacingAnswerSanitizer.sanitize(visible))
                .filter(text -> !text.isBlank());
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    private static boolean settledAnalysis(CodingTaskOutcome outcome, Map<String, Object> context) {
        return outcome.status().terminal() && !outcome.cancellationRequested()
            && !outcome.executionControl().reconciliationRequired() && outcome.executionControl().executorStopped()
            && CodingEngineType.fromContext(context) == CodingEngineType.OPENCODE
            && CodingRuntimeContext.isNativeAnalysis(context);
    }

    public static List<UserAssetService.File> preferredArtifactVersions(List<UserAssetService.File> files) {
        var selected = new LinkedHashMap<List<String>, UserAssetService.File>();
        for (var file : files) {
            String path = nativeArtifactPath(file);
            var key = path.isEmpty() ? List.of(file.id())
                : List.of(file.taskId(), file.runId(), path);
            selected.merge(key, file, (first, next) -> {
                if (sealedArtifact(first) != sealedArtifact(next)) return sealedArtifact(first) ? first : next;
                if (first.createdAt() != next.createdAt()) return first.createdAt() > next.createdAt() ? first : next;
                return first.id().compareTo(next.id()) <= 0 ? first : next;
            });
        }
        return selected.values().stream().sorted(Comparator.comparingInt(NativeCodingTasks::reportPriority)).toList();
    }

    private static int reportPriority(UserAssetService.File file) {
        if (!"ARTIFACT".equals(file.kind()) || file.fileName() == null) return 3;
        String name = file.fileName().toLowerCase(Locale.ROOT);
        return name.endsWith(".html") ? 0 : name.endsWith(".md") ? 1 : name.endsWith(".json") ? 2 : 3;
    }

    private static String nativeArtifactPath(UserAssetService.File file) {
        if (!"AVAILABLE".equals(file.state()) || file.taskId() == null || file.runId() == null
                || file.sha256() == null || !(sealedArtifact(file) || file.incrementalNativeArtifact())) return "";
        String[] source = file.sourceRef().split(":", 3);
        return source.length == 3 ? source[2] : "";
    }
    List<String> archivedExecutionOutput(KernelDataScope scope, String task) {
        return archivedExecutionOutput(tasks, assets, scope, task);
    }

    static List<String> archivedExecutionOutput(DurableCodingTaskService tasks, UserAssetService assets,
            KernelDataScope scope, String task) {
        var previews = new LinkedHashSet<String>();
        var receipts = tasks.nativeTelemetry(scope, task, "execution").stream()
            .filter(row -> row.path("finishedAt").isTextual() && "SUCCEEDED".equals(row.path("status").asText())
                && row.path("exitCode").asInt(-1) == 0 && !row.hasNonNull("exceptionSummary")
                && row.path("stdoutAssetId").isTextual()
                && (row.path("pythonObserved").asBoolean()
                    || com.chatchat.api.runtime.coding.monitor.CodingMonitorMetrics.pythonProcess(row.path("command"))))
            .sorted(Comparator.comparing((JsonNode row) -> row.path("finishedAt").asText()).reversed())
            .limit(12).toList();
        for (var receipt : receipts) {
            var id = receipt.path("stdoutAssetId").asText();
            try {
                var file = assets.get(UserAssetService.Owner.of(scope), id);
                if (!task.equals(file.taskId()) || !scope.runId().equals(file.runId())
                        || !file.commandLog() || !file.fileName().equals("command-"
                            + receipt.path("recordId").asText() + "-stdout.txt")
                        || file.size() < 1 || file.size() > 256 * 1024
                        || file.size() != receipt.path("stdout").path("size").asLong(-1)
                        || !file.sha256().equals(receipt.path("stdout").path("sha256").asText())) continue;
                byte[] bytes = assets.readTaskOutputForDelivery(scope, task, id);
                if (bytes.length != file.size() || !UserAssetService.hash(bytes).equals(file.sha256())) continue;
                String text = com.chatchat.api.runtime.coding.monitor.AgentWorkbenchView.redactText(
                    new String(bytes, StandardCharsets.UTF_8)).replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "").strip();
                if (text.isEmpty()) continue;
                previews.add(text.length() > 1600 ? text.substring(0, 1600) + "\n[输出已截断]" : text);
                if (previews.size() == 4) break;
            } catch (org.springframework.web.server.ResponseStatusException | IllegalStateException | SecurityException unavailable) {
                // A missing or expired log cannot prevent another verified result from being shown.
            }
        }
        return List.copyOf(previews);
    }

    // Only claim a partial output after checking its original object and disclosure policy.
    // Never expose logs, source code, input snapshots or cross-run files as a report.
    boolean hasVerifiedStageFile(KernelDataScope scope, String task, List<UserAssetService.File> files) {
        long remainingBytes = 16L * 1024 * 1024;
        for (var file : files) {
            if (!task.equals(file.taskId()) || !scope.runId().equals(file.runId())
                    || !isRecoverableReport(file, "", remainingBytes)) continue;
            remainingBytes -= file.size();
            try {
                var original = assets.get(UserAssetService.Owner.of(scope), file.id());
                if (!file.equals(original)) continue;
                var bytes = assets.readTask(scope, task, file.id());
                if (bytes.length != file.size() || !UserAssetService.hash(bytes).equals(file.sha256())) continue;
                assets.checkTaskPreviewDisclosure(scope, bytes);
                return true;
            } catch (IllegalArgumentException | IllegalStateException | SecurityException
                     | org.springframework.web.server.ResponseStatusException unavailable) {
                // A missing or revoked file cannot substantiate a partial delivery.
            }
        }
        return false;
    }

    Optional<Map<String,Object>> stoppedCharts(KernelDataScope scope, String task,
            Map<String,Object> context, List<UserAssetService.File> files) {
        if (visualReports == null) return Optional.empty();
        var charts = files.stream()
            .filter(file -> "ARTIFACT".equals(file.kind()) && file.archivedNativeOriginal()
                && task.equals(file.taskId()) && scope.runId().equals(file.runId())
                && file.fileName().toLowerCase(Locale.ROOT).endsWith(".png") && "AVAILABLE".equals(file.state()))
            .toList();
        if (charts.isEmpty()) return Optional.empty();
        var visualContext = new LinkedHashMap<>(context);
        visualContext.put("reportMode", "visual");
        return visualReports.project(scope, task, visualContext,
            List.of(Map.of("reportMarkdown", "# 阶段性图表")), charts).flatMap(projected -> {
                if (!(projected.get("charts") instanceof List<?> items)
                    || items.stream().noneMatch(item -> item instanceof Map<?,?> chart && "png".equals(chart.get("kind"))))
                    return Optional.empty();
                var result = new LinkedHashMap<>(projected);
                result.put("status", "PARTIAL");
                result.put("markdown", "");
                result.put("sections", List.of());
                return Optional.of(result);
            });
    }

    Optional<Map<String, Object>> recoverArchivedMarkdown(KernelDataScope scope, String task,
                                                                 List<UserAssetService.File> files) {
        var candidates = files.stream()
            .filter(file -> task.equals(file.taskId()) && scope.runId().equals(file.runId()))
            .filter(file -> isRecoverableReport(file, ".md", NativeMarkdownReport.MAX_REPORT_BYTES))
            .sorted(archivedReportOrder())
            .toList();
        for (var entry : candidates) {
            try {
                var authorized = deliveryAsset(scope, task, entry.id());
                if (!isRecoverableReport(authorized, ".md", NativeMarkdownReport.MAX_REPORT_BYTES)) continue;
                byte[] bytes = assets.readTask(scope, task, authorized.id());
                if (bytes.length != authorized.size() || !UserAssetService.hash(bytes).equals(authorized.sha256())) continue;
                NativeMarkdownReport.references(bytes);
                assets.checkTaskPreviewDisclosure(scope, bytes);
                String markdown = new String(bytes, StandardCharsets.UTF_8);
                if (markdown.isBlank()) continue;
                return Optional.of(Map.of("reportMarkdown", markdown,
                    "analysisStatus", "PARTIAL", "originalReportAssetId", authorized.id(),
                    "originalReportPath", NativeHtmlReport.path(authorized),
                    "originalReportSha256", authorized.sha256(), "businessEvaluated", false));
            } catch (IllegalArgumentException | IllegalStateException | SecurityException
                     | org.springframework.web.server.ResponseStatusException unavailable) {
                // Keep the original downloadable if Markdown presentation is unavailable.
            }
        }
        return Optional.empty();
    }

    private Optional<Map<String,Object>> recoverArchivedHtml(KernelDataScope scope,String task,List<UserAssetService.File> files) {
        return files.stream().filter(file -> task.equals(file.taskId()) && scope.runId().equals(file.runId()))
            .filter(file -> isRecoverableReport(file, ".html", 8 * 1024 * 1024))
            .sorted(archivedReportOrder()).findFirst().map(NativeHtmlReport::descriptor);
    }

    private static boolean isRecoverableReport(UserAssetService.File file,String suffix,long limit) {
        if (!"ARTIFACT".equals(file.kind()) || !file.archivedNativeOriginal() || !"AVAILABLE".equals(file.state())
                || file.size() <= 0 || file.size() > limit) return false;
        try {
            String path=NativeHtmlReport.path(file);
            return path.startsWith("output/") && path.toLowerCase(Locale.ROOT).endsWith(suffix);
        } catch (SecurityException invalid) {
            return false;
        }
    }

    private static Comparator<UserAssetService.File> archivedReportOrder() {
        return Comparator.comparing((UserAssetService.File file) -> !sealedArtifact(file))
            .thenComparing(Comparator.comparingLong(UserAssetService.File::createdAt).reversed())
            .thenComparing(UserAssetService.File::sourceRef).thenComparing(UserAssetService.File::id);
    }

    private static void applyBasicReport(Map<String,Object> result,NativeBasicReport.Delivered report){
        result.put("resultAvailable",true);
        result.put("resultLevel",NativeBasicReport.LEVEL);
        result.put("reportOrigin",NativeBasicReport.LEVEL);
        result.put("dataSupplyStatus","AUTHORIZED_SNAPSHOTS_VERIFIED");
        result.put("deterministicComputationStatus","BOUNDED_FIELD_STATISTICS");
        result.put("intelligentAnalysisStatus",result.get("status"));
        result.put("reportDeliveryStatus","PASSED");
        result.put("businessCompletionStatus","PARTIAL");
        result.put("basicReportReceipt",report.proof());
        result.put("datasetReference","runtime-basic-report:"+report.files().get(1).sha256());
        result.put("results",List.of(report.row()));
        var files=new LinkedHashMap<String,UserAssetService.File>();
        if(result.get("artifacts") instanceof List<?> previous)
            for(var item:previous)if(item instanceof UserAssetService.File file)files.put(file.id(),file);
        for(var file:report.files())files.put(file.id(),file);
        result.put("artifacts",List.copyOf(files.values()));
    }
    static boolean canExposeSupplyEvidence(CodingTaskOutcome outcome){
        return outcome.status().terminal()&&!outcome.cancellationRequested()
            &&!outcome.executionControl().reconciliationRequired()
            &&outcome.reasonCode()!=null&&Set.of(CodingErrorCode.EXECUTION_FAILED,
                CodingErrorCode.OUTPUT_CONTRACT_VIOLATION,CodingErrorCode.BUDGET_EXCEEDED,
                CodingErrorCode.DEADLINE_EXCEEDED).contains(outcome.reasonCode());
    }
    static boolean canExposeStage(CodingTaskOutcome outcome){
        return !outcome.cancellationRequested()&&!outcome.executionControl().reconciliationRequired()
            &&(outcome.status()==CodingTaskOutcome.Status.COMPLETED
                ||!outcome.status().terminal()&&outcome.executionControl().stopReason()==null
                ||NativeBasicReport.eligible(outcome));
    }

    JsonNode planCheckpoint(KernelDataScope scope,String task){
        var checkpoint=tasks.privateState(scope,task,NativeS3CodingAdapter.PLAN_CHECKPOINT);
        return checkpoint==null||checkpoint.isNull()?null:checkpoint;
    }

    public Map<String,Object> await(KernelDataScope scope,String task,BooleanSupplier cancelled){
        return await(scope,task,cancelled,null);
    }
    public Map<String,Object> await(KernelDataScope scope,String task,BooleanSupplier cancelled,java.util.function.Consumer<Map<String,Object>> observer){
        return await(scope,task,cancelled,observer,false);
    }
    public Map<String,Object> awaitWithBasicReport(KernelDataScope scope,String task,BooleanSupplier cancelled,
            java.util.function.Consumer<Map<String,Object>> observer){
        identity.require(scope,com.chatchat.agents.runtime.coding.CodingTaskAccess.Action.SUBMIT);
        return await(scope,task,cancelled,observer,true);
    }
    private Map<String,Object> await(KernelDataScope scope,String task,BooleanSupplier cancelled,
            java.util.function.Consumer<Map<String,Object>> observer,boolean allowBasicReport){
        try {
            return waitForDelivery(scope,task,cancelled,observer,allowBasicReport);
        } catch(java.util.concurrent.CancellationException stopped) {
            boolean interrupted=Thread.interrupted();
            try { adapter.cancel(scope,task,"Parent stopped waiting for Native analysis"); }
            catch(RuntimeException unavailable) { stopped.addSuppressed(unavailable); }
            finally { if(interrupted) Thread.currentThread().interrupt(); }
            throw stopped;
        }
    }

    private java.util.function.Predicate<String> shellOutputDisclosure(KernelDataScope scope, String task,
            Map<String, Object> context) {
        if (!CodingRuntimeContext.isNativeAnalysis(context)) return ignored -> false;
        return output -> {
            try {
                if (!adapter.permitsBasicReport(scope, task)) return false;
                assets.checkTaskPreviewDisclosure(scope, output.getBytes(StandardCharsets.UTF_8));
                return true;
            } catch (RuntimeException unavailable) {
                return false;
            }
        };
    }

    private Map<String,Object> waitForDelivery(KernelDataScope scope,String task,BooleanSupplier cancelled,
            java.util.function.Consumer<Map<String,Object>> observer,boolean allowBasicReport){
        var contract=tasks.contract(scope,task);
        var budget=contract.budget();
        boolean openCode=CodingEngineType.fromContext(contract.runtimeContext())==CodingEngineType.OPENCODE;
        var shellDisclosure = shellOutputDisclosure(scope, task, contract.runtimeContext());
        long cursor=0;
        boolean closeoutPrepared = false;
        for(;;){
            if(Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
                throw new java.util.concurrent.CancellationException("Parent Native wait stopped");
            var outcome=adapter.get(scope,task);
            if(observer!=null){
                try{for(int page=0;page<4;page++){
                    var events=tasks.events(scope,task,cursor,128);for(var event:events){observer.accept(NativeCodingProgress.trace(event,openCode,shellDisclosure));cursor=event.sequence();}if(events.size()<128)break;
                }}catch(CodingContractException compacted){if(compacted.error().code()!=CodingErrorCode.EVENT_CURSOR_EXPIRED)throw compacted;observer.accept(Map.of("eventKind","CODING_PROGRESS_HISTORY_COMPACTED","taskId",task,"eventCursor",outcome.lastEventSequence()));cursor=Math.max(cursor,outcome.lastEventSequence()-1);}
                if(outcome.status().terminal()&&cursor<outcome.lastEventSequence())continue;
            }
            long remaining = budget.hasDeadline() ? Duration.between(Instant.now(), budget.deadlineAt()).toMillis() : 500;
            if (allowBasicReport && observer != null && budget.hasDeadline() && !closeoutPrepared
                && remaining > 0 && remaining <= closeoutPreparation.toMillis() && !outcome.status().terminal()) {
                closeoutPrepared = true;
                var preparation = new LinkedHashMap<String, Object>();
                preparation.put("eventKind", "ANALYSIS_CLOSEOUT_PREPARATION");
                preparation.put("taskId", task);
                preparation.put("nativeStatus", outcome.status().name());
                preparation.put("eventCursor", cursor);
                preparation.put("deadlineAt", budget.deadlineAt().toString());
                preparation.put("preparedAt", Instant.now().toString());
                if (basicReports != null && adapter.permitsBasicReport(scope, task)) {
                    preparation.put("verifiedPreliminaryReportAvailable",
                        basicReports.availableStage(tasks.contract(scope, task)).isPresent());
                }
                observer.accept(Map.copyOf(preparation));
            }
            if(outcome.status().terminal()){
                if(allowBasicReport&&basicReports!=null&&NativeBasicReport.eligible(outcome)
                        &&!cancelled.getAsBoolean()&&adapter.permitsBasicReport(scope,task)){
                    basicReports.publish(tasks.contract(scope,task),outcome,
                        ()->!cancelled.getAsBoolean()&&adapter.permitsBasicReport(scope,task)).ifPresent(report->{
                            if(observer!=null)observer.accept(Map.of("eventKind","RUNTIME_BASIC_REPORT_VERIFIED",
                                "taskId",task,"reportOrigin",NativeBasicReport.LEVEL,
                                "artifactCount",report.files().size(),"reasonCode",outcome.reasonCode().name()));
                        });
                }
                return receipt(scope,task,outcome);
            }
            if(remaining<=0){
                // The durable deadline initiates stop. Keep waiting briefly for authoritative reconciliation.
                if (remaining > -stopConfirmation.toMillis()) {
                    try{Thread.sleep(500);}
                    catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new java.util.concurrent.CancellationException("Native wait interrupted");}
                    continue;
                }
                var pending=receipt(scope,task,outcome);
                pending.put("waitDeadlineReached",true);
                return pending;
            }
            try{Thread.sleep(Math.min(500,remaining));}catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new java.util.concurrent.CancellationException("Native wait interrupted");}
        }
    }
}
