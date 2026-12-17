package com.chatchat.integration.mcp.service.client;
import com.chatchat.common.mcp.python.McpPythonControlPlanePort;

import com.chatchat.common.security.InternalCredentialProperties;
import com.chatchat.common.security.InternalSecretCipher;
import com.chatchat.integration.mcp.config.McpCenterProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import java.time.Duration;
import java.util.*;

@Service @RequiredArgsConstructor
public class McpPythonControlPlaneClient implements McpPythonControlPlanePort {
    private final McpCenterProperties properties;
    private final InternalCredentialProperties credentials;
    private final ObjectMapper mapper;
    private final WebClient webClient=WebClient.builder().exchangeStrategies(ExchangeStrategies.builder()
        .codecs(c->c.defaultCodecs().maxInMemorySize(64*1024*1024)).build()).build();

    public List<EnvironmentView> environments(){Object data=get("/api/v1/python/environments?published=true&includeUnavailable=true");if(!(data instanceof List<?> list))return List.of();return list.stream().filter(Map.class::isInstance).map(item->mapper.convertValue(item,EnvironmentView.class)).toList();}
    public EnvironmentView environment(String id){return convert(get("/api/v1/python/environments/"+encode(id)),EnvironmentView.class);}
    @Override public EnvironmentRuntime environmentRuntime(String id) {
        return convert(get("/api/v1/python/environments/" + encode(id) + "/runtime"), EnvironmentRuntime.class);
    }
    public ProvisionResult provision(String environmentId,String tenantId,String ownerId,String assetId){return convert(post("/api/v1/python/runtime/assets/provision",Map.of("environmentId",environmentId,"tenantId",tenantId,"ownerId",ownerId,"assetId",assetId)),ProvisionResult.class);}
    public ExecutionResult preview(String environmentId,String tenantId,String ownerId,String assetId,String fileName,String source,Map<String,Object> parameters,String inputSchemaJson){
        return previewRun(environmentId,tenantId,ownerId,assetId,fileName,source,parameters,inputSchemaJson,null);
    }
    @Override public boolean stopPreview(String tenant,String owner,String runId) {
        return Boolean.TRUE.equals(post("/api/v1/python/runtime/preview/stop",
            Map.of("tenantId",tenant,"ownerId",owner,"runId",runId)));
    }
    @Override public ExecutionResult previewRun(String environmentId,String tenantId,String ownerId,String assetId,
            String fileName,String source,Map<String,Object> parameters,String inputSchemaJson,String runId){
        Map<String,Object> body=new LinkedHashMap<>();
        if(runId!=null)body.put("runId",runId);
        body.put("environmentId",environmentId);body.put("tenantId",tenantId);body.put("ownerId",ownerId);body.put("assetId",assetId);body.put("fileName",fileName);body.put("sourceCiphertext",encrypt(source));body.put("parameters",parameters==null?Map.of():parameters);body.put("inputSchemaJson",inputSchemaJson==null?"{}":inputSchemaJson);return convert(post("/api/v1/python/runtime/preview",body),ExecutionResult.class);}
    public SyncResult synchronizeTemplate(String id,TemplatePayload payload){Map<String,Object> body=mapper.convertValue(payload,new TypeReference<>(){});body.put("sourceCiphertext",encrypt(payload.source()));body.remove("source");return convert(put("/api/v1/python/templates/"+encode(id),body),SyncResult.class);}
    public ExecutionResult executeTemplate(String id,String tenantId,String ownerId,Map<String,Object> parameters){String token=login();Object raw=webClient.post().uri(url("/api/v1/python/templates/"+encode(id)+"/execute")).header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId)).contentType(MediaType.APPLICATION_JSON).bodyValue(parameters==null?Map.of():parameters).retrieve().bodyToMono(Object.class).timeout(timeout()).block();return convert(unwrap(raw),ExecutionResult.class);}
    public void setTemplateEnabled(String id,boolean enabled){post("/api/v1/python/templates/"+encode(id)+"/enabled?enabled="+enabled,Map.of());}
    public List<String> inputCapabilities(){Object raw=get("/api/v1/python/input-capabilities");return mapper.convertValue(raw,new TypeReference<List<String>>(){});}
    public DataFileResult registerSharedDataFile(String tenantId,String ownerId,String fileId,String fileName,String fileHash,long fileSize){
        Object raw=webClient.post().uri(url("/api/v1/python/data-files/"+encode(fileId)+"/shared"))
            .header(HttpHeaders.AUTHORIZATION,"Bearer "+login()).header("X-Tenant-Scope",scopeHeader(tenantId))
            .header("X-Owner-Scope",scopeHeader(ownerId)).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("fileName",fileName,"sha256",fileHash,"sizeBytes",fileSize)).retrieve()
            .bodyToMono(Object.class).timeout(timeout()).block();return convert(unwrap(raw),DataFileResult.class);
    }
    public DataFileResult uploadDataFile(String tenantId,String ownerId,String fileId,String fileName,String fileHash,byte[] content){
        byte[] encrypted=InternalSecretCipher.encryptBytes(content,secret());String token=login();
        Object raw=webClient.post().uri(url("/api/v1/python/data-files/"+encode(fileId)))
            .header(HttpHeaders.AUTHORIZATION,"Bearer "+token)
            .header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId))
            .header("X-File-Name",Base64.getUrlEncoder().withoutPadding().encodeToString(fileName.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .header("X-File-Sha256",fileHash).contentType(MediaType.APPLICATION_OCTET_STREAM)
            .bodyValue(encrypted).retrieve().bodyToMono(Object.class).timeout(timeout()).block();
        return convert(unwrap(raw),DataFileResult.class);
    }
    public byte[] downloadDataFile(String tenantId,String ownerId,String fileId){String token=login();byte[] encrypted=webClient.get().uri(url("/api/v1/python/data-files/"+encode(fileId)+"/content"))
        .header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId))
        .retrieve().bodyToMono(byte[].class).timeout(timeout()).block();return InternalSecretCipher.decryptBytes(encrypted,secret());}
    public void deleteDataFile(String tenantId,String ownerId,String fileId){String token=login();webClient.delete().uri(url("/api/v1/python/data-files/"+encode(fileId)))
        .header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId))
        .retrieve().bodyToMono(Object.class).timeout(timeout()).block();}
    @Override public OperationView start(StartRequest request){Map<String,Object> body=mapper.convertValue(request,new TypeReference<>(){});body.put("sourceCiphertext",encrypt(request.source()));body.remove("source");return convert(scoped("POST",request.tenantId(),request.ownerId(),"/api/v1/python/runtime/operations",body),OperationView.class);}
    @Override public OperationView get(String tenantId,String ownerId,String runId,String taskId,String operationId){return convert(scoped("GET",tenantId,ownerId,"/api/v1/python/runtime/operations/"+encode(operationId)+"?runId="+encode(runId)+"&taskId="+encode(taskId),null),OperationView.class);}
    @Override public OperationView cancel(String tenantId,String ownerId,String runId,String taskId,String operationId,long fencingToken){return convert(scoped("POST",tenantId,ownerId,"/api/v1/python/runtime/operations/"+encode(operationId)+"/cancel?runId="+encode(runId)+"&taskId="+encode(taskId)+"&fencingToken="+fencingToken,Map.of()),OperationView.class);}
    @Override public byte[] artifact(String tenantId,String ownerId,String runId,String taskId,String operationId,String channel,String fileName){String token=login();return webClient.get().uri(url("/api/v1/python/runtime/operations/"+encode(operationId)+"/artifacts/"+encode(channel)+"/"+encode(fileName)+"?runId="+encode(runId)+"&taskId="+encode(taskId))).header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId)).retrieve().bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).timeout(timeout()).block();}
    @Override public void downloadArtifact(String tenantId,String ownerId,String runId,String taskId,String operationId,String channel,String fileName,java.io.OutputStream target) throws java.io.IOException {
        String token=login();
        try {
            webClient.get().uri(url("/api/v1/python/runtime/operations/"+encode(operationId)+"/artifacts/"+encode(channel)+"/"+encode(fileName)+"?runId="+encode(runId)+"&taskId="+encode(taskId)))
                .header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId))
                .retrieve().bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class).doOnNext(buffer -> {
                    try { byte[] chunk=new byte[buffer.readableByteCount()];buffer.read(chunk);target.write(chunk); }
                    catch(java.io.IOException ex){throw new java.io.UncheckedIOException(ex);}
                    finally {org.springframework.core.io.buffer.DataBufferUtils.release(buffer);}
                }).timeout(timeout()).blockLast();
        } catch(java.io.UncheckedIOException ex) { throw ex.getCause(); }
    }
    private Object scoped(String method,String tenantId,String ownerId,String path,Object body){String token=login();WebClient.RequestBodySpec request=webClient.method(org.springframework.http.HttpMethod.valueOf(method)).uri(url(path)).header(HttpHeaders.AUTHORIZATION,"Bearer "+token).header("X-Tenant-Scope",scopeHeader(tenantId)).header("X-Owner-Scope",scopeHeader(ownerId));Object raw=(body==null?request.retrieve():request.contentType(MediaType.APPLICATION_JSON).bodyValue(body).retrieve()).bodyToMono(Object.class).timeout(timeout()).block();return unwrap(raw);}
    private String encrypt(String source){return InternalSecretCipher.encrypt(source,secret());}
    private String secret(){String secret=credentials.resolvedSecret();if(secret.isBlank())throw new IllegalStateException("内部加密凭据未配置，禁止传输数据");return secret;}
    private String scopeHeader(String value){if(value==null||value.isBlank()||value.length()>256)throw new IllegalArgumentException("非法内部数据作用域");return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    private Object get(String path){return exchange("GET",path,null);}private Object post(String path,Object body){return exchange("POST",path,body);}private Object put(String path,Object body){return exchange("PUT",path,body);}
    private Object exchange(String method,String path,Object body){String token=requestToken();WebClient.RequestBodySpec request=webClient.method(org.springframework.http.HttpMethod.valueOf(method)).uri(url(path)).header(HttpHeaders.AUTHORIZATION,"Bearer "+token).accept(MediaType.APPLICATION_JSON);Object raw=(body==null?request.retrieve():request.contentType(MediaType.APPLICATION_JSON).bodyValue(body).retrieve()).bodyToMono(Object.class).timeout(timeout()).block();return unwrap(raw);}
    // The readiness check, dispatch and evidence check belong to the same inbound request.
    // Never share credentials between HTTP requests or replay a submitted script.
    private String requestToken() {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes == null) return login();
        String key = getClass().getName() + ".token";
        if (attributes.getAttribute(key, 0) instanceof String token) return token;
        String token = login();
        attributes.setAttribute(key, token, 0);
        return token;
    }
    private String login(){Map<String,String> body=Map.of("username",properties.resolvedAdminUsername(credentials),"password",properties.resolvedAdminPassword(credentials));Object raw=webClient.post().uri(url(properties.getAdminLoginPath())).contentType(MediaType.APPLICATION_JSON).bodyValue(body).retrieve().bodyToMono(Object.class).timeout(timeout()).block();Object data=unwrap(raw);if(!(data instanceof Map<?,?> map)||map.get("token")==null)throw new IllegalStateException("MCP 管理端登录未返回 token");return String.valueOf(map.get("token"));}
    private Object unwrap(Object raw){if(raw instanceof Map<?,?> map&&map.containsKey("code")){int code=Integer.parseInt(String.valueOf(map.get("code")));if(code!=200)throw new IllegalStateException(String.valueOf(map.get("message")));return map.get("data");}return raw;}
    private <T>T convert(Object data,Class<T> type){return mapper.convertValue(data,type);}private java.net.URI url(String path){String base=properties.getBaseUrl()==null?"":properties.getBaseUrl().replaceAll("/+$","");return java.net.URI.create(base+(path.startsWith("/")?path:"/"+path));}private Duration timeout(){return Duration.ofMillis(properties.getTimeoutMs()>0?properties.getTimeoutMs():300_000);}private String encode(String value){return java.net.URLEncoder.encode(value,java.nio.charset.StandardCharsets.UTF_8).replace("+","%20");}
}
