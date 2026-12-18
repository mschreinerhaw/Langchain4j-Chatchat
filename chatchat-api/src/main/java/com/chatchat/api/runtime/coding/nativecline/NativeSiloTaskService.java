package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.CodingTaskAccess;
import com.chatchat.api.assets.SiloCodingWorkspaceService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.evidence.JdbcRuntimeEvidenceStore;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.common.runtime.evidence.EvidenceLineage;
import com.chatchat.common.runtime.evidence.EvidenceRecord;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Opt-in immutable input/contract capture for the existing Coding SPI.
 * The durable Coding task remains the task authority; Silo state is its transport
 * checkpoint. This component neither starts a model nor generates/repairs code.
 * Public HTTP and Native dispatch require separate, negotiated transport wiring.
 */
@Service
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
@ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
public final class NativeSiloTaskService {
    public static boolean openCodeRuntimeTool(String tool) {
        return TemplateWorkflowMcp.TOOLS.contains(tool) || NativeBusinessResources.TOOLS.contains(tool) || Set.of("web_search", "web_fetch", "document_search").contains(tool)
            || com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess.TOOLS.contains(tool);
    }
    public static boolean textDelivery(CodingTaskContract contract) {
        return supports(contract) && List.of("TEXT").equals(contract.objective().deliverables());
    }
    static final String FROZEN_REPLAY = CodingRuntimeContext.NATIVE_FROZEN_REPLAY;
    public static final String PROFILE="runtime-coding:native-python-silo:v1";
    public static final List<String> STUDIO_TOOLS=List.of("workspace_metadata","workspace_validate");
    public static final String STUDIO_PROFILE="runtime-coding:native-studio:v1";
    public static boolean studio(CodingTaskContract contract){return contract.metadataRefs().contains(STUDIO_PROFILE);}
    private static final String INPUT_TYPE="CODING_NATIVE_SILO_INPUT";
    private static final List<String> TOOLS=List.of("read_files","search_codebase","editor","apply_patch","skills","run_commands");
    private final CodingInvocationContext identity;
    private final SiloCodingWorkspaceService workspace;
    private final JdbcRuntimeEvidenceStore evidence;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired private NativeS3Settings settings;

    public NativeSiloTaskService(CodingInvocationContext identity,SiloCodingWorkspaceService workspace,
            JdbcRuntimeEvidenceStore evidence,ObjectMapper json){
        this.identity=identity;this.workspace=workspace;this.evidence=evidence;this.json=json;
    }
    public static boolean supports(CodingTaskContract contract){
        return CodingProtocol.WORKSPACE_VERSION.equals(contract.schemaVersion())
            && contract.outputContract().resultFormat()==CodingTaskContract.ResultFormat.WORKSPACE_FILES
            && contract.metadataRefs().contains(PROFILE);
    }
    private static String contractKey(String task){return "coding:native-silo-contract:"+task;}
    private static String inputId(String task){return "coding:native-silo-input:"+task;}

    /** Caller must already bind the authenticated Runtime actor. Budget and
     * selected model are server choices, never privileges accepted from Cline.
     * Runtime verifies the generic delivery contract, not domain report semantics.
     */
    public CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,
            String instruction,String selectedModel,CodingTaskContract.Budget budget){
        return capture(scope,task,originalFileIds,instruction,selectedModel,budget,
            Map.of("profile","artifact-integrity-v1"),List.of("SOURCE","REPORT","RESULT","CHART"));
    }
    public CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,
            String instruction,String selectedModel,CodingTaskContract.Budget budget,
            Map<String,Object> verification,List<String> artifactTypes){
        return capture(scope,task,originalFileIds,instruction,selectedModel,budget,verification,artifactTypes,Map.of());
    }
    public CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,
            String instruction,String selectedModel,CodingTaskContract.Budget budget,
            Map<String,Object> verification,List<String> artifactTypes,Map<String,Object> resultSchema){
        return capture(scope,task,originalFileIds,instruction,selectedModel,budget,verification,artifactTypes,resultSchema,Map.of());
    }
    public CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,String instruction,String selectedModel,CodingTaskContract.Budget budget,Map<String,Object> verification,List<String> artifactTypes,Map<String,Object> resultSchema,Map<String,Object> capabilities){
        return capture(scope,task,originalFileIds,instruction,selectedModel,budget,verification,artifactTypes,resultSchema,capabilities,Map.of());
    }

    CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,String instruction,String selectedModel,
            CodingTaskContract.Budget budget,Map<String,Object> verification,List<String> artifactTypes,
            Map<String,Object> resultSchema,Map<String,Object> capabilities,Map<String,Object> studio){
        return capture(scope,task,originalFileIds,instruction,selectedModel,budget,verification,artifactTypes,
            resultSchema,capabilities,studio,List.of());
    }
    CodingTaskContract capture(KernelDataScope scope,String task,List<String> originalFileIds,String instruction,String selectedModel,
            CodingTaskContract.Budget budget,Map<String,Object> verification,List<String> artifactTypes,
            Map<String,Object> resultSchema,Map<String,Object> capabilities,Map<String,Object> studio,
            List<SiloCodingWorkspaceService.FrozenInput> frozen){
        identity.require(scope,CodingTaskAccess.Action.SUBMIT);
        identity.require(scope,CodingTaskAccess.Action.READ);
        boolean replay = capabilities.containsKey(FROZEN_REPLAY);
        boolean continuation = capabilities.containsKey("continuationParentTask");
        // A verified dialogue checkpoint has no input objects to reopen or replace.
        boolean emptyDialogContinuation = continuation && originalFileIds.isEmpty() && frozen.isEmpty() && !replay
            && capabilities.containsKey(CodingRuntimeContext.NATIVE_DIALOG_USER_SHA256)
            && List.of("TEXT").equals(artifactTypes) && CodingEngineType.fromContext(capabilities)==CodingEngineType.OPENCODE;
        if ((replay || continuation) == frozen.isEmpty() && !emptyDialogContinuation)
            throw new IllegalArgumentException("Replay requires a complete frozen inventory");
        boolean workspaceReview=!studio.isEmpty();
        boolean planning=CodingRuntimeContext.isInterpretationPlanning(capabilities);
        boolean sourceOnly=Boolean.TRUE.equals(capabilities.get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE));
        boolean composable=ReportPresentation.composable(capabilities);
        if (planning && (workspaceReview || !Set.of(CodingRuntimeContext.NATIVE_TASK_KIND, CodingReasoning.CONTEXT_KEY, NativeExecutionCatalog.CONTEXT, CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                    .containsAll(capabilities.keySet()) || originalFileIds.size()!=1
                || !List.of("RESULT").equals(artifactTypes) || !resultSchema.isEmpty()
                || budget==null || !(budget.maxModelCalls()==-1 && budget.maxModelTokens()==-1
                    || budget.hasDeadline() && budget.maxModelCalls()>0 && budget.maxModelTokens()>0)
                || budget.maxCodeExecutions()!=0 || budget.maxOutputBytes()<1))
            throw new IllegalArgumentException("Native planning requires one frozen input and a bounded plan-only task");
        boolean workspaceOnly=workspaceReview||planning||sourceOnly;
        if(sourceOnly&&(workspaceReview||planning||budget==null||budget.maxCodeExecutions()!=0
                ||!List.of("RESULT").equals(artifactTypes)
                ||!Set.of(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE,CodingRuntimeContext.NATIVE_TASK_KIND).containsAll(capabilities.keySet())))
            throw new IllegalArgumentException("An offline source workspace can only deliver a result");
        if(workspaceReview&&(budget==null||budget.maxCodeExecutions()!=0
                ||!budget.hasDeadline()&&(budget.maxModelCalls()!=-1||budget.maxModelTokens()!=-1)
                ||!artifactTypes.equals(List.of("RESULT"))))
            throw new IllegalArgumentException("Studio permits only source proposals under its captured task contract");
        String profile=Objects.toString(verification.get("profile"),"");
        if(!verification.equals(Map.of("profile","artifact-integrity-v1")))throw new IllegalArgumentException("Only generic artifact integrity verification is supported");
        boolean text=List.of("TEXT").equals(artifactTypes);
        boolean analysisText = text && Boolean.TRUE.equals(capabilities.get(CodingRuntimeContext.NATIVE_ANALYSIS_TEXT));
        if(text && (workspaceOnly || composable || VisualReportMode.active(capabilities)
                || !analysisText && !"GENERIC".equals(capabilities.get(CodingRuntimeContext.NATIVE_TASK_KIND))
                || capabilities.containsKey(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT)
                || capabilities.containsKey(CodingRuntimeContext.NATIVE_BUSINESS_NODE) || !resultSchema.isEmpty()))
            throw new IllegalArgumentException("TEXT requires a generic task without an artifact contract or result schema");
        if(!text&&(artifactTypes==null||artifactTypes.isEmpty()||!Set.of("SOURCE","REPORT","RESULT","CHART","TEST","AUXILIARY").containsAll(artifactTypes)))throw new IllegalArgumentException("Known delivery types required");
        if(composable&&(!VisualReportMode.active(capabilities)||!artifactTypes.contains("REPORT")))
            throw new IllegalArgumentException("The composable renderer requires visual REPORT delivery");
        if(task==null||!task.matches("[A-Za-z0-9_-]{1,96}"))
            throw new IllegalArgumentException("Native task ID must contain 1–96 ASCII letters, digits, underscores or hyphens");
        if(instruction==null||instruction.isBlank())
            throw new IllegalArgumentException("Native task objective is required");
        if(instruction.length()>32768)
            throw new IllegalArgumentException("Native task objective exceeds 32768 UTF-16 code units");
        if(selectedModel==null||selectedModel.isBlank()||selectedModel.length()>256
                ||selectedModel.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Native model logical name must contain 1–256 UTF-16 code units and no control characters");
        if(budget==null||!workspaceOnly&&(budget.maxModelCalls()!=-1
                &&!CodingRuntimeContext.enforcesNativeModelBudget(capabilities,budget)||budget.maxToolCalls()!=-1||budget.maxCodeExecutions()!=-1))
            throw new IllegalArgumentException("Native profile requires supported model limits and unlimited tool/code execution counts");
        if(!workspaceReview&&(budget.maxMemoryBytes()<1||budget.maxOutputBytes()<1))
            throw new IllegalArgumentException("Native profile requires explicit memory and output resource protection");
        List<String> files=List.copyOf(originalFileIds);
        var saved=evidence.readExecutionCheckpoint(scope,contractKey(task));
        if(saved.isPresent()){
            var contract=decode(saved.get());var input=requireAuthorized(contract);
            if(!Objects.equals(capabilities.get(FROZEN_REPLAY),contract.runtimeContext().get(FROZEN_REPLAY)))
                throw new IllegalArgumentException("Immutable replay mode conflict");
            if(!Objects.equals(capabilities.get("continuationParentTask"),contract.runtimeContext().get("continuationParentTask"))
                ||!Objects.equals(capabilities.get("continuationSourceSession"),contract.runtimeContext().get("continuationSourceSession"))
                ||!Objects.equals(capabilities.get(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN),
                    contract.runtimeContext().get(CodingRuntimeContext.ANALYSIS_CONTINUATION_ORIGIN)))
                throw new IllegalArgumentException("Immutable Native continuation conflict");
            if(!frozen.isEmpty())
                workspace.create(scope,task,files,frozen);
            if(!files.equals(input.get("originalFileIds"))||!instruction.equals(contract.objective().instruction())
                    ||!selectedModel.equals(input.get("selectedModel"))
                    ||input.containsKey("verification")&&!verification.equals(input.get("verification"))
                    ||!Objects.equals(com.chatchat.common.runtime.coding.CodingReasoning.submittedFromContext(contract.runtimeContext()),
                        com.chatchat.common.runtime.coding.CodingReasoning.submittedFromContext(capabilities))
                    ||!studio.equals(input.getOrDefault("studio",Map.of()))
                    ||sourceOnly!=Boolean.TRUE.equals(contract.runtimeContext().get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE))
                    ||composable!=ReportPresentation.composable(contract.runtimeContext())
                    ||VisualReportMode.active(capabilities) && !ReportPresentation.read(capabilities)
                        .equals(ReportPresentation.read(contract.runtimeContext()))
                    ||!Objects.equals(capabilities.get("publishedTemplate"),contract.runtimeContext().get("publishedTemplate"))
                    ||!Objects.equals(capabilities.get(NativeExecutionCatalog.CONTEXT),contract.runtimeContext().get(NativeExecutionCatalog.CONTEXT))
                    ||!Objects.equals(capabilities.get(CodingRuntimeContext.NATIVE_BUSINESS_NODE),
                        contract.runtimeContext().get(CodingRuntimeContext.NATIVE_BUSINESS_NODE))
                    ||!Objects.equals(capabilities.get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT),
                        contract.runtimeContext().get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT))
                    ||contract.runtimeContext().containsKey(CodingRuntimeContext.NATIVE_TASK_KIND)
                        &&(!Objects.equals(contract.runtimeContext().get(CodingRuntimeContext.NATIVE_TASK_KIND),capabilities.get(CodingRuntimeContext.NATIVE_TASK_KIND))
                        ||!Objects.equals(contract.runtimeContext().get(CodingRuntimeContext.DELIVERY_RULES),capabilities.get(CodingRuntimeContext.DELIVERY_RULES)))
                    ||!artifactTypes.equals(input.get("artifactTypes"))||!resultSchema.equals(input.getOrDefault("resultSchema",Map.of())))
                throw new IllegalArgumentException("Immutable Native task request conflict");
            if ((planning || CodingRuntimeContext.isNativeAnalysis(capabilities))
                    && (!CodingLimit.unlimited(budget.maxModelTokens())
                        && !CodingLimit.permits(budget.maxModelTokens(),contract.budget().maxModelTokens())
                        || !CodingLimit.unlimited(budget.maxModelCalls())
                        && !CodingLimit.permits(budget.maxModelCalls(),contract.budget().maxModelCalls())
                        || planning && contract.budget().maxOutputBytes() > budget.maxOutputBytes()
                        || contract.budget().deadlineAt().isAfter(budget.deadlineAt())))
                throw new IllegalArgumentException("Existing Native task exceeds current parent budget");
            return contract; // Never extend its deadline or replace a failed task.
        }
        // Historical contracts above retain their recorded engine. Never create a new Cline session.
        if (settings != null && (!settings.dynamicModels || settings.codingEngine(selectedModel) != CodingEngineType.OPENCODE
                || capabilities.containsKey("continuationParentTask") && CodingEngineType.fromContext(capabilities) != CodingEngineType.OPENCODE))
            throw new IllegalStateException("OpenCode requires a published dynamic model. Start a new session for legacy tasks.");
        // Existing owner checks happen inside Silo create before reading any
        // object. Original bytes/names/types are retained, not converted to rows.
        boolean emptyDialogue = text && files.isEmpty()
            && capabilities.containsKey(CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT)
            && CodingEngineType.fromContext(capabilities)==CodingEngineType.OPENCODE;
        var state=emptyDialogue ? workspace.createTextDialogue(scope,task)
            : frozen.isEmpty()?workspace.create(scope,task,files):workspace.create(scope,task,files,frozen);
        if(composable&&state.inputs().stream().filter(file->file.path().endsWith("/data-supply-manifest.json")).count()!=1)
            throw new IllegalArgumentException("The composable renderer requires exactly one frozen data supply Catalog");
        String decision="native-silo-owner-inputs:"+task,work="native-silo-workspace:"+task;
        var input=new LinkedHashMap<String,Object>();
        input.put("profile",PROFILE);input.put("taskId",task);input.put("runId",scope.runId());
        input.put("tenantId",scope.tenantId());input.put("userId",scope.userId());
        input.put("originalFileIds",files);input.put("inputs",state.inputs());
        input.put("snapshotVersion",state.snapshotVersion());input.put("transportEpoch",state.epoch());
        input.put("selectedModel",selectedModel);input.put("verification",Map.copyOf(verification));input.put("artifactTypes",List.copyOf(artifactTypes));
        input.put("resultSchema",Map.copyOf(resultSchema));
        if(workspaceReview)input.put("studio",Map.copyOf(studio));
        input.put("decisionRef",decision);input.put("workspaceRef",work);
        input.put("objectiveSha256",com.chatchat.api.assets.UserAssetService.hash(instruction.getBytes(StandardCharsets.UTF_8)));
        Map<String,Object> payload=json.convertValue(input,new TypeReference<>(){});
        evidence.register(new EvidenceRecord(null,inputId(task),scope,INPUT_TYPE,"NativeSiloTaskService",
                evidence.contentHash(payload),payload,null,System.currentTimeMillis(),Map.of()),
            new EvidenceLineage(null,inputId(task),scope,List.of(),task,"NativeSiloTaskService",null,Map.of()));
        var runtime=new LinkedHashMap<String,Object>(capabilities);runtime.put("schemaVersion","runtime_os.coding.context.v1");runtime.put("consistency","TASK_SNAPSHOT");var effectiveModel=new LinkedHashMap<String,Object>();if(runtime.get("model") instanceof Map<?,?> captured)captured.forEach((k,v)->effectiveModel.put(k.toString(),v));effectiveModel.put("selectedModel",selectedModel);
        if (settings != null)
            effectiveModel.put("codingEngine", CodingEngineType.OPENCODE.name());
        runtime.put("model",effectiveModel);CodingRuntimeContext.validate(runtime);
        boolean openCode = CodingEngineType.fromContext(runtime) == CodingEngineType.OPENCODE;
        // OpenCode owns defaults. Keep only an explicitly submitted preference.
        if (openCode && CodingReasoning.submittedFromContext(runtime) == null)
            runtime.remove(CodingReasoning.CONTEXT_KEY);
        var tools=new ArrayList<String>(TOOLS);
        var profiles=new ArrayList<>(List.of(PROFILE));
        Object nodeContract = runtime.get(CodingRuntimeContext.NODE_ARTIFACT_CONTRACT);
        boolean parameterBinding = "parameter-binding.v1".equals(nodeContract);
        if(sourceOnly || planning || parameterBinding) tools.remove("run_commands");
        if(planning || nodeContract != null) tools.add("submit_and_exit");
        if(workspaceReview){
            profiles.add(STUDIO_PROFILE);
            tools.remove("run_commands");
            if(studio.get("schema") instanceof Map<?,?> schema && schema.containsKey("discoveryId")){
                profiles.add(com.chatchat.api.datascience.sql.SqlWorkspaceMetadataTools.PROFILE);
                tools.addAll(STUDIO_TOOLS);
                if (!openCode) tools.addAll(List.of("runtime__workspace_metadata","runtime__workspace_validate",
                    "tenant_data__workspace_metadata","tenant_data__workspace_validate"));
            }
        }
        if(!openCode && runtime.get("skills") instanceof Map<?,?> catalog && catalog.get("skills") instanceof List<?> cards
                && cards.stream().anyMatch(card->card instanceof Map<?,?> m&&"ON_DEMAND".equals(m.get("version")))) {
            tools.add("agent_skill_read");tools.add("runtime__agent_skill_read");
        }
        if(runtime.containsKey("internetSearch")){
            if (openCode) tools.addAll(List.of("web_search", "web_fetch"));
            else {
                tools.addAll(com.chatchat.api.runtime.coding.knowledge.CodingInternetAccess.NATIVE_TOOLS);
                tools.add("runtime__*");
            }
        }
        if(runtime.containsKey("documentSearch")){
            tools.add("document_search");
            if (!openCode) tools.add("runtime__document_search");
        }
        if (openCode && !planning && !workspaceReview && nodeContract == null
                && runtime.get("businessResources") instanceof Map<?,?> business) {
            tools.addAll(NativeBusinessResources.tools(business));
            if (business.get("resources") instanceof Map<?,?> pins && pins.containsKey(TemplateWorkflowDirectory.PIN))
                tools.addAll(TemplateWorkflowMcp.TOOLS);
        }
        if(openCode && runtime.containsKey("marketSearch"))
            tools.addAll(com.chatchat.api.runtime.coding.knowledge.CodingMarketAccess.TOOLS.stream().sorted().toList());
        if(!workspaceReview&&runtime.containsKey("publishedTemplate")){
            tools.add("execute_published_template");
            tools.add("tenant_data__execute_published_template");
            tools.add("runtime__execute_published_template");
        }
        boolean openCodeLocalProposal = openCode && nodeContract instanceof String type
            && Set.of("asset-search.v1", "asset-selection.v1", "catalog-selection.v1", "parameter-binding.v1").contains(type);
        if (openCode) {
            if (openCodeLocalProposal || planning && nodeContract instanceof String type
                    && Set.of("interpretation.v1", "interpretation.v2", "interpretation.v3").contains(type)) {
                tools.remove("submit_and_exit");
                tools.remove("run_commands");
            }
            else if (workspaceOnly && !workspaceReview || nodeContract != null)
                throw new IllegalArgumentException("This OpenCode task requires an unavailable Native capability");
            if (runtime.containsKey(CodingRuntimeContext.PUBLISHED_ANALYSIS_PROGRAM)
                    || !tools.stream().allMatch(tool -> TOOLS.contains(tool)
                        || !planning && nodeContract == null && openCodeRuntimeTool(tool)
                        || workspaceReview && STUDIO_TOOLS.contains(tool)))
                throw new IllegalArgumentException("This OpenCode task requires an unavailable Native capability");
            if (tools.remove("run_commands") && (!text || analysisText)) tools.add("python_execute");
            if (text && !analysisText) tools.removeAll(List.of("editor", "apply_patch"));
            if (runtime.containsKey(CodingRuntimeContext.NATIVE_DIALOG_OUTPUT_LIMIT)) {
                if (!text) throw new IllegalArgumentException("Native dialog must use text delivery");
                tools.clear();
            }
        }
        var contract=new CodingTaskContract(CodingProtocol.WORKSPACE_VERSION,task,scope,
            new CodingTaskContract.Objective(instruction,artifactTypes,List.of(profile)),
            "runtime-evidence:"+inputId(task),List.copyOf(profiles),work,
            new CodingTaskContract.Authorization(decision,tools,state.inputs().stream().map(SiloCodingWorkspaceService.Input::assetId).toList(),
                List.of("native-task-input"),List.of("native-task-workspace"),CodingTaskContract.NetworkPolicy.NONE,List.of(),
                (workspaceOnly || parameterBinding || openCodeLocalProposal)?List.of(CodingTaskContract.SideEffect.WORKSPACE_WRITE):List.of(CodingTaskContract.SideEffect.WORKSPACE_WRITE,CodingTaskContract.SideEffect.CODE_EXECUTION)),
            budget,openCode?"native-runtime:opencode2.6.3-python3.11":"native-runtime:cline4.1.28-python3.11",profile,
            new CodingTaskContract.OutputContract(CodingTaskContract.ResultFormat.WORKSPACE_FILES,"native-delivery-result.v1","native-delivery-validation.v1",
                text?List.of():List.of("delivery_manifest.json"),text?List.of("text/plain"):List.of("application/json","text/markdown","image/png","text/x-python"),
                workspaceOnly?1:CodingProtocol.MAX_SAFE_INTEGER,workspaceReview?512*1024:budget.maxOutputBytes(),
                List.of(CodingTaskContract.RequiredEvidence.values())),
            runtime);
        if(!evidence.compareAndSetExecutionCheckpoint(scope,contractKey(task),null,encode(contract)))
            contract=decode(evidence.readExecutionCheckpoint(scope,contractKey(task)).orElseThrow());
        requireAuthorized(contract);
        return contract;
    }

    /** Rechecks the immutable task contract and owner-scoped snapshot. No caller
     * supplied task path, provider key, S3 URL or verifier can grant authority.
     */
    public Map<String,Object> requireAuthorized(CodingTaskContract contract){
        identity.require(contract.scope(),CodingTaskAccess.Action.READ);
        if(!supports(contract))throw new SecurityException("Native Silo profile required");
        var saved=decode(evidence.readExecutionCheckpoint(contract.scope(),contractKey(contract.taskId())).orElseThrow());
        if(!CodingCanonicalHash.sha256(contract).equals(CodingCanonicalHash.sha256(saved)))
            throw new SecurityException("Native contract differs from its authorized immutable snapshot");
        if(!contract.inputSnapshotRef().equals("runtime-evidence:"+inputId(contract.taskId())))
            throw new SecurityException("Native input reference does not belong to task");
        var record=evidence.find(contract.scope(),inputId(contract.taskId())).orElseThrow();
        var lineage=evidence.lineage(contract.scope(),inputId(contract.taskId())).orElseThrow();
        if(!INPUT_TYPE.equals(record.evidenceType())||!contract.taskId().equals(lineage.producingTaskId())||!evidence.contentHash(record.payload()).equals(record.contentSha256()))
            throw new SecurityException("Native input provenance differs");
        var state=workspace.get(contract.scope(),contract.taskId());var input=record.payload();
        if(!Map.of("profile","artifact-integrity-v1").equals(input.get("verification")))
            throw new SecurityException("Stored task requires an unsupported verification contract");
        if(studio(contract)!=input.containsKey("studio")||studio(contract)&&(contract.budget().maxCodeExecutions()!=0
                ||contract.authorization().allowedTools().contains("run_commands")
                ||!contract.authorization().allowedSideEffects().equals(List.of(CodingTaskContract.SideEffect.WORKSPACE_WRITE))))
            throw new SecurityException("Studio source-only capability differs");
        if(Boolean.TRUE.equals(contract.runtimeContext().get(CodingRuntimeContext.SOURCE_ONLY_WORKSPACE))
                &&(contract.budget().maxCodeExecutions()!=0||contract.authorization().allowedTools().contains("run_commands")
                ||!contract.authorization().allowedSideEffects().equals(List.of(CodingTaskContract.SideEffect.WORKSPACE_WRITE))))
            throw new SecurityException("Offline source workspace capability differs");
        if(!state.snapshotVersion().equals(input.get("snapshotVersion"))||!state.epoch().equals(input.get("transportEpoch"))
                ||!contract.authorization().allowedDataRefs().equals(state.inputs().stream().map(SiloCodingWorkspaceService.Input::assetId).sorted().toList()))
            throw new SecurityException("Native input versions or scope changed");
        return input;
    }

    /** Owner-scoped inventory for the monitor, without source bytes or signed URLs. */
    public List<Map<String,Object>> describeInputs(CodingTaskContract contract) {
        requireAuthorized(contract);
        var state=workspace.get(contract.scope(),contract.taskId());
        return state.inputs().stream().map(file -> Map.<String,Object>of(
            "reference",contract.inputSnapshotRef(),"fileId",file.assetId(),"fileName",file.path(),
            "snapshotVersion",state.snapshotVersion(),"size",file.size(),"sha256",file.sha256(),"format","NATIVE_SILO"))
            .toList();
    }

    record SupplyInventory(String originalAssetId,String sha256){}
    private static String basicReportStageKey(CodingTaskContract contract) {
        return "coding:native-basic-report-stage:"+contract.taskId();
    }
    Optional<String> readBasicReportStage(CodingTaskContract contract) {
        requireAuthorized(contract);
        return evidence.readExecutionCheckpoint(contract.scope(),basicReportStageKey(contract));
    }
    void freezeBasicReportStage(CodingTaskContract contract,String stage) {
        requireAuthorized(contract);
        String key=basicReportStageKey(contract);
        if (!evidence.compareAndSetExecutionCheckpoint(contract.scope(),key,null,stage)
                && !stage.equals(evidence.readExecutionCheckpoint(contract.scope(),key).orElse(null)))
            throw new SecurityException("Preliminary report differs from the frozen checkpoint");
    }
    Optional<SupplyInventory> supplyInventory(CodingTaskContract contract){
        if(!(contract.runtimeContext().get("analysisMetadataPath") instanceof String path)
                || !Boolean.TRUE.equals(contract.runtimeContext().get("analysisSchemaInInventory")))return Optional.empty();
        var authorized=requireAuthorized(contract);
        if(!(authorized.get("originalFileIds") instanceof List<?> originals))return Optional.empty();
        var inputs=workspace.get(contract.scope(),contract.taskId()).inputs();
        if(inputs.size()!=originals.size())return Optional.empty();
        for(int i=0;i<inputs.size();i++){
            var input=inputs.get(i);
            if(path.equals(input.path())&&originals.get(i) instanceof String id)
                return Optional.of(new SupplyInventory(id,input.sha256()));
        }
        return Optional.empty();
    }

    /** Trusted Node callback only; signed capabilities must never become a
     * public user response, model context or a file inside the Agent workspace.
     */
    public CodingTaskContract prepared(com.chatchat.common.kernel.KernelDataScope scope,String task){
        return findPrepared(scope,task).orElseThrow();
    }
    Optional<CodingTaskContract> findPrepared(com.chatchat.common.kernel.KernelDataScope scope,String task){
        identity.require(scope,CodingTaskAccess.Action.READ);
        return evidence.readExecutionCheckpoint(scope,contractKey(task)).map(this::decode).map(contract->{
            requireAuthorized(contract);
            return contract;
        });
    }
    /** Durable request-to-execution identity, including across scheduler
     * rollback. Existing local requests never become a second Temporal task. */
    public String taskIdentity(com.chatchat.common.kernel.KernelDataScope scope,String legacy,String preferred){
        identity.require(scope,CodingTaskAccess.Action.READ);
        String key="native-dispatch-identity:"+legacy;
        String saved=existingTaskIdentity(scope,legacy);if(saved!=null)return saved;
        String selected=evidence.readExecutionCheckpoint(scope,contractKey(legacy)).isPresent()?legacy:preferred;
        evidence.compareAndSetExecutionCheckpoint(scope,key,null,selected);
        return evidence.readExecutionCheckpoint(scope,key).orElseThrow();
    }
    String existingTaskIdentity(KernelDataScope scope,String legacy){
        identity.require(scope,CodingTaskAccess.Action.READ);
        return evidence.readExecutionCheckpoint(scope,"native-dispatch-identity:"+legacy).orElse(null);
    }
    public List<SiloCodingWorkspaceService.InputCapability> inputCapabilities(CodingTaskContract contract){
        requireAuthorized(contract);var state=workspace.get(contract.scope(),contract.taskId());
        return workspace.inputCapabilities(contract.scope(),contract.taskId(),state.epoch());
    }
    List<SiloCodingWorkspaceService.FrozenInput> continuationInputs(CodingTaskContract parent){
        var authorized=requireAuthorized(parent);
        var originals=(List<?>)authorized.get("originalFileIds");
        var snapshots=workspace.get(parent.scope(),parent.taskId()).inputs();
        if(originals.size()!=snapshots.size())throw new SecurityException("Parent input inventory differs");
        var frozen=java.util.stream.IntStream.range(0,snapshots.size()).mapToObj(index->{
            var file=snapshots.get(index);
            return new SiloCodingWorkspaceService.FrozenInput((String)originals.get(index),file.path(),file.sha256());
        }).toList();
        workspace.verifyContinuationAssets(parent.scope(),frozen);
        return frozen;
    }
    void reserveContinuation(KernelDataScope scope,String parent,String child){
        String key="native-silo-continuation:"+parent;
        if(!evidence.compareAndSetExecutionCheckpoint(scope,key,null,child)
                &&!child.equals(evidence.readExecutionCheckpoint(scope,key).orElseThrow()))
            throw new IllegalStateException("This turn already has a continuation");
    }
    private String encode(CodingTaskContract contract){try{return json.writeValueAsString(contract);}catch(Exception e){throw new IllegalStateException("Native contract encoding failed",e);}}
    private CodingTaskContract decode(String text){try{return json.readValue(text,CodingTaskContract.class);}catch(Exception e){throw new IllegalStateException("Native contract decoding failed",e);}}
}
