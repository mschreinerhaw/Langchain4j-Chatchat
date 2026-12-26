package com.chatchat.mcpserver.business;

import com.chatchat.mcpserver.authorization.McpAuthorizationService;
import com.chatchat.mcpserver.templatepublication.catalog.TemplateAssetCatalogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.*;
import java.nio.channels.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BusinessBrowser {
    private final BusinessStore store;
    private final ObjectMapper json;
    private final TemplateAssetCatalogService catalog;
    private final McpAuthorizationService auth;
    private final String socket;
    @Value("${browser.routes:}")
    private String routes="";

    // Deployment-owned exact HTTPS origins. A configured table never falls back to another worker.
    static String route(String socket,String routes,String url) {
        if(routes.isBlank()) return socket;
        var uri=URI.create(url);
        if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null)
            throw new IllegalArgumentException("Invalid browser origin");
        String origin="https://"+uri.getHost().toLowerCase(Locale.ROOT)
            +(uri.getPort()==-1 || uri.getPort()==443?"":":"+uri.getPort());
        var targets=new HashMap<String,String>();
        for(String pair:routes.split(",",-1)) {
            String[] parts=pair.trim().split("=",-1);
            if(parts.length!=2 || !parts[1].matches("[a-z0-9][a-z0-9_-]{0,40}")
                || targets.containsValue(parts[1]) || targets.putIfAbsent(parts[0],parts[1])!=null)
                throw new IllegalArgumentException("Invalid browser routes");
        }
        String worker=targets.get(origin);
        if(worker==null) throw new IllegalArgumentException("No browser assigned");
        return java.nio.file.Path.of(socket).resolveSibling(worker).resolve("browser.sock").toString();
    }
    private final Semaphore slots=new Semaphore(6);
    public BusinessBrowser(BusinessStore store,ObjectMapper json,@Lazy TemplateAssetCatalogService catalog,
        @Lazy McpAuthorizationService auth,@Value("${browser.socket:}") String socket){
        this.store=store;this.json=json;this.catalog=catalog;this.auth=auth;this.socket=socket;
    }
    public boolean enabled(){return store.configured()&&!socket.isBlank();}
    public Map<String,Object> discover(){
        auth.refreshTemplateCaller();
        return Map.of("templates",catalog.businessTemplates(false).stream()
            .filter(t->"business_browser_execute".equals(t.executor())).map(t->Map.of(
                "template",t.binding().get("template"),"templateId",t.binding().get("template"),
                "name",t.title(),"description",t.description(),"assetType","business_system")).toList());
    }
    public ObjectNode execute(Map<String,Object> args){
        auth.refreshTemplateCaller();
        var caller=auth.currentCallerContext();
        String id=String.valueOf(args.get("template"));
        if(caller.userId()==null||caller.tenantId()==null||!id.matches("[a-f0-9-]{36}")||
            catalog.assignedTemplates(Set.of("business_system:"+id)).stream().noneMatch(t->
                "business_browser_execute".equals(t.executor())&&id.equals(t.binding().get("template"))))
            throw new SecurityException("Template access denied");
        String asset=store.find(true,id).path("assetId").asText();
        var ctx=com.chatchat.mcpserver.mcp.McpInvocationContext.current();
        if(ctx==null||!caller.tenantId().equals(ctx.tenantId())||!caller.userId().equals(ctx.userId())||
            !auth.authorizeResolvedResource("business_browser_execute","business_system",asset,"read").allowed()){
            store.audit(caller.userId(),id,"access","denied");
            throw new SecurityException("Business asset access denied");
        }
        ObjectNode request=json.valueToTree(args);
        // Always derive the reuse boundary from authenticated Java context, never from tool input.
        request.set("loginScope",json.createArrayNode().add(caller.tenantId()).add(caller.userId())
            .add(ctx.workspaceId()==null?null:ctx.workspaceId().toString())
            .add(ctx.clientId()==null?null:ctx.clientId().toString()));
        return invoke("caller/"+List.of(caller.tenantId(),caller.userId(),String.valueOf(ctx.workspaceId()),
            String.valueOf(ctx.clientId())),id,request,false);
    }
    ObjectNode invoke(String actor,String id,ObjectNode args,boolean management){
        var t=store.find(true,id);
        var asset=store.find(false,t.path("assetId").asText());
        String action=args.path("action").asText();
        String task=args.path("task").asText();
        if(!enabled()||!t.path("enabled").asBoolean()||!asset.path("enabled").asBoolean()
          ||!task.matches("[A-Za-z0-9_-]{12,96}")||!action.matches("[a-z_]{2,30}")
          ||!management&&Set.of("captcha","answer","download").contains(action))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String principal=actor+"/"+task;
        store.audit(principal,id,action,"requested");
        if(action.equals("skill")){
            store.audit(principal,id,action,"provided");
            return json.createObjectNode().put("skills",t.path("skills").asText()).put("instructions",t.path("instructions").asText());
        }
        var request=json.createObjectNode().put("owner",principal).put("template",id)
            .put("revision",t.path("revision").asLong()).put("action",action);
        // Only scoped UTF-8 script exports may leave the session. Raw downloads remain management-only.
        boolean script = !management && action.equals("export_text");
        if (script) request.put("action","download");
        String target;
        String entry=asset.path("url").asText();
        try { target=entry.startsWith("http:") ? store.legacyWorker(entry).toString() : route(socket,routes,entry); }
        catch(IllegalArgumentException invalid) {
            store.audit(principal,id,action,"ORIGIN_DENIED");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Browser origin unavailable");
        }
        if(!management && args.has("loginScope"))request.set("loginScope",args.get("loginScope"));
        request.set("asset",asset);
        request.set("credentials",store.secret(asset.path("id").asText()));
        request.set("input",args.path("input"));
        if(management)request.put("nativeTests",args.path("nativeTests").asBoolean());
        if(!slots.tryAcquire())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try(var channel=SocketChannel.open(StandardProtocolFamily.UNIX)){
            var result=CompletableFuture.supplyAsync(()->{
                try{
                    channel.connect(UnixDomainSocketAddress.of(target));
                    var out=Channels.newOutputStream(channel);
                    out.write(json.writeValueAsBytes(request));out.write(10);out.flush();
                    var bytes=Channels.newInputStream(channel).readNBytes(6000001);
                    if(bytes.length>6000000)throw new IOException();
                    return (ObjectNode)json.readTree(bytes);
                }catch(Exception e){throw new IllegalStateException("Browser unavailable");}
            }).get(45,TimeUnit.SECONDS);
            if (script && "OK".equals(result.path("status").asText())) {
                byte[] bytes=java.util.Base64.getDecoder().decode(result.path("data").asText());
                var text=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
                boolean safe=Set.of("sql","txt").contains(result.path("ext").asText())
                    && bytes.length>0 && bytes.length<=100000 && text.indexOf(0)<0
                    && java.util.Arrays.equals(bytes,text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                for(var value:request.path("credentials"))
                    if(!value.asText().isBlank() && text.contains(value.asText())) safe=false;
                result.remove("data");
                if (safe) result.put("text",text);
                else result.removeAll().put("status","UNSAFE_OR_TOO_LARGE");
            }
            store.audit(principal,id,action,result.path("status").asText().replaceAll("[^A-Z_]",""));
            return result;
        }catch(Exception ex){
            store.audit(principal,id,action,"unavailable");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Isolated browser unavailable");
        }finally{slots.release();}
    }
}
