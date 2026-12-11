package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.chatchat.common.runtime.coding.CodingEngineType;
import java.nio.file.*;
import java.net.URI;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Deployment-owned connection capabilities. Never supplied in a task body. */
@Component
@ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class NativeS3Settings {
    private static final int DEFAULT_OPENCODE_CONTEXT_LIMIT = 8192;
    private static final int DEFAULT_OPENCODE_OUTPUT_LIMIT = 4096;

    public final NativeS3NodeClient client;
    public final String issuerKey,defaultModel;
    public final Map<String,String> profiles;
    public final boolean dynamicModels;
    private final String defaultNodeId,openCodeNodeId;
    private final Map<String,NativeS3NodeClient> nodes,recovery;
    @Value("${chatchat.runtime.coding.temporal.node-id:}") private String localNodeId="";
    public String nodeId(){String id=localNodeId.isBlank()?defaultNodeId:localNodeId;if(!nodes.containsKey(id))throw new IllegalArgumentException("Unknown deployment-owned Native node");return id;}
    public String nodeId(CodingEngineType engine){
        return engine==CodingEngineType.OPENCODE&&openCodeNodeId!=null?openCodeNodeId:nodeId();
    }
    public NativeS3NodeClient client(String id){var selected=nodes.get(id);if(selected==null)throw new SecurityException("Unknown persisted Native node");return selected;}
    public NativeS3NodeClient recovery(String id){var selected=recovery.get(id);if(selected==null)throw new IllegalStateException("Independent Native stop control is not configured");return selected;}
    public Set<String> nodeIds(){return nodes.keySet();}
    public boolean hasLiveNode(String id){return nodes.containsKey(id);}
    @Value("${chatchat.runtime.coding.unified.open-code-vision-models:}") private String openCodeVisionModels = "";
    private com.chatchat.api.model.PlatformModelCatalogService catalog;
    @org.springframework.beans.factory.annotation.Autowired public void setCatalog(com.chatchat.api.model.PlatformModelCatalogService value){catalog=value;}
    public String defaultModel(){return dynamicModels?Objects.requireNonNull(catalog.defaultChatModel(),"No published default model"):defaultModel;}
    private com.chatchat.common.config.ModelsConfig.ModelConnectionConfig resolve(String model){
        if(catalog==null||!catalog.chatModelNames().contains(model))throw new IllegalArgumentException("Selected model is not published or is disabled");
        var resolved=catalog.resolveChatModel(model);
        if(resolved==null)throw new IllegalArgumentException("Selected model publication unavailable");
        return resolved.config();
    }
    com.chatchat.common.runtime.coding.CodingEngineType codingEngine(String model) {
        return resolve(model).getCodingEngine();
    }
    public Map<String,String> descriptor(String model){
        if(!dynamicModels)return Map.of();
        var config=resolve(model);
        return Map.of("logicalName",model,"providerModel",config.getModelName());
    }
    public Map<String,Object> connection(String model, CodingEngineType engine){
        var config=resolve(model);
        if(!Set.of("openai","auto").contains(Objects.toString(config.getProtocol(),"auto").toLowerCase(Locale.ROOT)))throw new IllegalArgumentException("Native model requires OpenAI compatible transport");
        var uri=URI.create(config.getBaseUrl());
        if(!Set.of("http","https").contains(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||config.getApiKey()==null||config.getApiKey().isBlank())throw new IllegalArgumentException("Invalid published model connection");
        String path=uri.getPath().replaceAll("/+$", "");
        if(path.endsWith("/chat/completions"))path=path.substring(0,path.length()-"/chat/completions".length());
        var connection=new LinkedHashMap<String,Object>(Map.of("model",config.getModelName(),
            "baseUrl",uri.getScheme()+"://"+uri.getRawAuthority()+path,"apiKey",config.getApiKey(),"maxTokens",config.getMaxTokens()));
        Integer context = config.getContextWindowTokens();
        if (engine == CodingEngineType.OPENCODE) {
            int effectiveContext = context == null ? DEFAULT_OPENCODE_CONTEXT_LIMIT : context;
            int output = config.getMaxTokens() > 0 ? config.getMaxTokens()
                : Math.min(DEFAULT_OPENCODE_OUTPUT_LIMIT, effectiveContext / 2);
            if (output < 1 || output >= effectiveContext)
                throw new IllegalArgumentException("OpenCode requires a context window larger than its maximum output");
            connection.put("contextWindow", effectiveContext);
            if (Arrays.stream(openCodeVisionModels.split(",")).map(String::strip).anyMatch(model::equals))
                connection.put("imageInput", true);
            connection.put("maxTokens", output);
        } else if (context != null) {
            connection.put("contextWindow", context);
        }
        return Map.copyOf(connection);
    }
    public NativeS3Settings(@Value("${chatchat.runtime.coding.unified.config-file}")String file,ObjectMapper json)throws Exception{
        Path path=Path.of(file);
        if(!path.isAbsolute()||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>65536)throw new IllegalArgumentException("Private Native connection configuration required");
        var config=json.readTree(Files.readAllBytes(path));dynamicModels=config.path("dynamicModels").asBoolean(false);issuerKey=config.path("issuerKey").asText();defaultModel=config.path("defaultModel").asText();
        var values=new LinkedHashMap<String,String>();config.path("modelProfiles").fields().forEachRemaining(e->values.put(e.getKey(),e.getValue().asText()));profiles=Map.copyOf(values);
        if(issuerKey.length()<32||!dynamicModels&&!profiles.containsKey(defaultModel))throw new IllegalArgumentException("Frozen Native model/issuer configuration required");
        client=new NativeS3NodeClient(URI.create(config.path("endpoint").asText()),json);
        defaultNodeId=config.path("defaultNodeId").asText("default");
        var clients=new LinkedHashMap<String,NativeS3NodeClient>();clients.put(defaultNodeId,client);
        var controls=new LinkedHashMap<String,NativeS3NodeClient>();
        config.path("nodes").fields().forEachRemaining(entry->{
            if(!entry.getKey().matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("Bounded Native node ID required");
            clients.put(entry.getKey(),new NativeS3NodeClient(URI.create(entry.getValue().path("endpoint").asText()),json));
            if(entry.getValue().hasNonNull("recoveryEndpoint"))controls.put(entry.getKey(),new NativeS3NodeClient(URI.create(entry.getValue().path("recoveryEndpoint").asText()),json));
        });
        config.path("recoveryNodes").fields().forEachRemaining(entry->{
            if(!entry.getKey().matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("Bounded Native recovery node ID required");
            controls.put(entry.getKey(),new NativeS3NodeClient(URI.create(entry.getValue().asText()),json));
        });
        openCodeNodeId=config.hasNonNull("openCodeNodeId")?config.get("openCodeNodeId").asText():null;
        if(openCodeNodeId!=null&&(defaultNodeId.equals(openCodeNodeId)||!clients.containsKey(openCodeNodeId)
                ||!controls.containsKey(openCodeNodeId)))
            throw new IllegalArgumentException("A dedicated OpenCode node requires live and recovery endpoints");
        nodes=Map.copyOf(clients);recovery=Map.copyOf(controls);
    }
    public String profile(String model){if(dynamicModels){var descriptor=descriptor(model);try{return "runtime-"+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((descriptor.get("logicalName")+"\0"+descriptor.get("providerModel")).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}var profile=profiles.get(model);if(profile==null)throw new IllegalArgumentException("Selected model is not published on this Native node");return profile;}
}
