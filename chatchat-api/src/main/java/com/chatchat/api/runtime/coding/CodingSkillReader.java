package com.chatchat.api.runtime.coding;

import com.chatchat.agents.protocol.ModelProtocolJson;
import com.chatchat.agents.runtime.coding.*;
import com.chatchat.common.retrieval.SkillExecutionScopePort;
import com.chatchat.common.runtime.coding.*;
import com.chatchat.runtime.skill.api.identity.SkillRoleContext;
import com.chatchat.runtime.skill.api.resolution.SkillResolutionRequest;
import com.chatchat.runtime.skill.api.resource.SkillResourceRequest;
import com.chatchat.runtime.skill.port.inbound.SkillResolver;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;

/** Progressive disclosure through the existing Skill catalog; no model or execution authority. */
@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="chatchat.coding",name="enabled",havingValue="true")
public final class CodingSkillReader {
    private final SkillResolver resolver;
    private final SkillExecutionScopePort scopes;
    private final DurableCodingTaskService tasks;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    public CodingSkillReader(SkillResolver resolver, SkillExecutionScopePort scopes,
            DurableCodingTaskService tasks, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.resolver=resolver; this.scopes=scopes; this.tasks=tasks; this.json=json;
    }
    /** Pin this Agent's assigned packages before its first model call, without
     * disclosing their bodies to Cline or changing the dynamic artifact source. */
    public void freezeCatalog(CodingTaskContract contract, CodingJournal.Lease lease) {
        if (!(CodingProtocol.ANALYSIS_VERSION.equals(contract.schemaVersion()) || com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.supports(contract))
                || !(contract.authorization().allowedTools().contains("skills") || contract.authorization().allowedTools().contains("skill_read"))) return;
        if (contract.runtimeContext().get("skills") instanceof Map<?,?> catalog
                && catalog.get("skills") instanceof List<?> cards)
            for (Object item : cards) if (item instanceof Map<?,?> card && card.get("id") instanceof String id) {
                if("ON_DEMAND".equals(card.get("version")))continue;
                // Native SDK plugin namespaces keep image and Agent package names
                // separate. Freeze every authorized identity, not a Java name selection.
                String key="skill-snapshot:"+ModelProtocolJson.sha256Hex(id);
                if (tasks.privateState(contract.scope(),contract.taskId(),key)==null) read(contract,lease,id,"");
            }
    }
    public Map<String,Object> read(CodingTaskContract contract, CodingJournal.Lease lease, String id, String path) {
        if (!(CodingProtocol.ANALYSIS_VERSION.equals(contract.schemaVersion()) || com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.supports(contract))
                || !(contract.authorization().allowedTools().contains("skills") || contract.authorization().allowedTools().contains("skill_read"))) throw denied();
        Object raw=contract.runtimeContext().get("skills");
        if (!(raw instanceof Map<?,?> catalog) || !(catalog.get("skills") instanceof List<?> cards)) throw denied();
        var matches=cards.stream().filter(Map.class::isInstance).map(Map.class::cast)
            .filter(card -> id.equals(card.get("id"))).toList();
        if (matches.size()!=1) throw denied();
        Map<?,?> card=matches.get(0);
        if (!(card.get("agentId") instanceof String agentId) || agentId.isBlank()
                || !(card.get("version") instanceof String version) || version.isBlank()) throw denied();
        CapabilityDisclosure.check(Objects.toString(card.get("description"), ""));
        CapabilityDisclosure.check(Objects.toString(card.get("name"), ""));
        var current=scopes.resolve(contract.scope().tenantId(),contract.scope().userId(),agentId,List.of(),List.of());
        if (!current.skillAllowed()) throw denied();
        var identity=new SkillRoleContext(contract.scope().tenantId(),contract.scope().userId(),current.roles(),
            List.of(),Map.of("agentId",agentId,"skillPurpose","AGENT_NATIVE"));
        String snapshotKey="skill-snapshot:"+ModelProtocolJson.sha256Hex(id);
        var snapshot=tasks.privateState(contract.scope(),contract.taskId(),snapshotKey);
        // Recheck live authorization, while retaining the content already acquired by
        // this task. Publishing a new version affects subsequent tasks only.
        var resolution=resolver.resolve(new SkillResolutionRequest(id,snapshot==null&&!"ON_DEMAND".equals(version)?version:"",identity));
        if (!resolution.resolved() || !id.equals(resolution.skill().descriptor().id())
                || snapshot==null && !"ON_DEMAND".equals(version) && !version.equals(resolution.skill().descriptor().version())) throw denied();
        if (snapshot!=null) return frozenRead(snapshot,id,snapshot.path("version").asText(version),path);
        version=resolution.skill().descriptor().version();
        var skill=resolution.skill();
        boolean nativeOriginal=Boolean.TRUE.equals(skill.metadata().get("nativeOriginal"));
        CapabilityDisclosure.check(skill.instructions());
        String hash=ModelProtocolJson.sha256Hex(skill.instructions());
        if (card.get("contentSha256") instanceof String expected && !expected.equals(hash)) throw denied();
        // First read freezes the content manifest. Resume/repeated reads cannot silently change it.
        String key="skill-content:"+ModelProtocolJson.sha256Hex(id);
        var manifest=json.valueToTree(Map.of("instructionsSha256",hash,"resources",skill.resources()));
        var frozen=tasks.privateState(contract.scope(),contract.taskId(),key);
        if (frozen!=null && !frozen.equals(manifest)) throw denied();
        if (frozen==null) tasks.privateState(contract.scope(),contract.taskId(),lease,key,null,manifest);
        if (skill.instructions().length()>72000 || skill.resources().size()>64)
            throw new IllegalArgumentException("Skill content exceeds disclosure budget");
        boolean nativeTask=com.chatchat.api.runtime.coding.nativecline.NativeSiloTaskService.supports(contract);
        var resources=new ArrayList<Map<String,Object>>();
        for (var declared : skill.resources()) {
            String relative=declared.relativePath();
            if (!nativeOriginal && !nativeTask && relative.startsWith("scripts/")) continue;
            if (!nativeOriginal && !nativeTask && !(declared.mediaType().startsWith("text/") || relative.matches(".*\\.(md|txt|json|ya?ml|csv)$"))) continue;
            if (relative.length()>512 || relative.startsWith("/") || relative.contains("\\") || relative.contains("..")) throw denied();
            var resource=resolver.readResource(new SkillResourceRequest(id,declared.resourceId(),identity)).orElseThrow(CodingSkillReader::denied);
            byte[] bytes=resource.content();
            try {
                String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
                if (bytes.length>(nativeTask?2*1024*1024:24000) || !declared.digest().equals(digest)
                        || !declared.digest().equals(resource.descriptor().digest())) throw denied();
                String text; String encoding="utf-8";
                try { text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
                catch(java.nio.charset.CharacterCodingException invalid) {
                    if(!nativeOriginal && !nativeTask) throw invalid;
                    text=Base64.getEncoder().encodeToString(bytes); encoding="base64";
                }
                CapabilityDisclosure.check(text);
                resources.add(Map.of("path",relative,"sha256",digest,"content",text,"encoding",encoding));
            } catch (java.nio.charset.CharacterCodingException | java.security.NoSuchAlgorithmException invalid) {
                throw new IllegalArgumentException("Skill resource cannot be disclosed",invalid);
            }
        }
        if (nativeTask && !nativeOriginal) {
            String guide=com.chatchat.chat.skills.domain.application.StructuredAnalysis.extract(skill.instructions());
            if (guide!=null) {
                if(resources.size()>=64 || resources.stream().anyMatch(r ->
                    Set.of("analysis.json","references/analysis.json").contains(r.get("path"))))
                    throw new IllegalArgumentException("Duplicate analysis configuration or Skill resource limit reached");
                resources.add(Map.of("path","references/analysis.json","content",guide,"encoding","utf-8",
                    "sha256",com.chatchat.api.assets.UserAssetService.hash(guide.getBytes(StandardCharsets.UTF_8))));
            }
        }
        snapshot=json.valueToTree(Map.of("version",version,"instructions",skill.instructions(),"contentSha256",hash,"resources",resources,"nativeOriginal",nativeOriginal));
        if (snapshot.toString().length()>(nativeTask?6*1024*1024:250000)) throw new IllegalArgumentException("Skill snapshot exceeds disclosure budget");
        tasks.privateState(contract.scope(),contract.taskId(),lease,snapshotKey,null,snapshot);
        return frozenRead(snapshot,id,version,path);
    }
    private Map<String,Object> frozenRead(com.fasterxml.jackson.databind.JsonNode snapshot,String id,String version,String path) {
        // Recheck snapshots acquired before deployment of this guard.
        CapabilityDisclosure.check(snapshot.path("instructions").asText());
        if (path==null || path.isBlank() || path.equals("SKILL.md")) {
            var resources=new ArrayList<Map<String,Object>>();
            snapshot.path("resources").forEach(r -> resources.add(Map.of("path",r.path("path").asText(),"sha256",r.path("sha256").asText(),"encoding",r.path("encoding").asText("utf-8"))));
            return Map.of("skillId",id,"version",version,"contentSha256",snapshot.path("contentSha256").asText(),
                "instructions",snapshot.path("instructions").asText(),"resources",resources,
                "authority","METHODOLOGY_ONLY","nativeOriginal",snapshot.path("nativeOriginal").asBoolean());
        }
        if (path.length()>512 || path.startsWith("/") || path.contains("\\") || path.contains("..")
                ) throw denied();
        for (var resource : snapshot.path("resources")) if (path.equals(resource.path("path").asText())) {
            CapabilityDisclosure.check(resource.path("content").asText());
            return Map.of("skillId",id,"version",version,"path",path,"sha256",resource.path("sha256").asText(),
                "content",resource.path("content").asText(),"encoding",resource.path("encoding").asText("utf-8"),"authority","METHODOLOGY_ONLY");
        }
        throw denied();
    }
    private static SecurityException denied() { return new SecurityException("Skill is outside the task catalog, revoked or changed"); }
}
