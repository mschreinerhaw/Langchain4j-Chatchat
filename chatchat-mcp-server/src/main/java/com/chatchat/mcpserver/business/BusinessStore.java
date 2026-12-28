package com.chatchat.mcpserver.business;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

@Service
public class BusinessStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String keyFile;

    @Value("${browser.dynamic-socket:}")
    private String dynamicSocket="";

    String worker(com.fasterxml.jackson.databind.JsonNode asset,String socket,String routes) {
        String entry=asset.path("url").asText();
        if(asset.path("dynamicAccess").asBoolean(false)){
            if(dynamicSocket.isBlank())throw new IllegalArgumentException();
            return dynamicSocket;
        }
        return entry.startsWith("http:")?legacyWorker(entry).toString():BusinessBrowser.route(socket,routes,entry);
    }

    // Cleartext legacy sites require a deployment-owned exact entry and an isolated worker.
    Path legacyWorker(String url) {
        if(keyFile==null || keyFile.isBlank()) throw new IllegalArgumentException();
        Path root=Path.of(keyFile).resolveSibling("workers");
        try {
            Map<String,String> entries=new HashMap<>();
            for(String line:Files.readAllLines(root.resolve("entries"))) {
                if(line.isBlank()) continue;
                String[] pair=line.split("=",2);
                if(pair.length!=2 || !pair[0].matches("[a-z0-9][a-z0-9_-]{0,32}")
                    || entries.containsValue(pair[0]) || entries.putIfAbsent(pair[1],pair[0])!=null)
                    throw new IllegalArgumentException();
            }
            String id=entries.get(url);
            if(id==null) throw new IllegalArgumentException();
            return root.resolve(id).resolve("browser.sock");
        } catch(java.io.IOException ex) { throw new IllegalArgumentException(); }
    }
    public BusinessStore(JdbcTemplate db,ObjectMapper json,@Value("${browser.key-file:}") String keyFile) {
        this.db=db; this.json=json; this.keyFile=keyFile;
    }
    public boolean configured(){return !keyFile.isBlank();}
    private static void check(boolean ok){
        if(!ok)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid business configuration or stale revision");
    }
    private String crypt(String input,String id,boolean encrypt){
        try{
            byte[] key=Files.readAllBytes(Path.of(keyFile));
            if(key.length!=32)throw new IllegalStateException();
            byte[] data=encrypt?input.getBytes(java.nio.charset.StandardCharsets.UTF_8):Base64.getDecoder().decode(input);
            byte[] nonce=Arrays.copyOf(data,12);
            if(encrypt)new SecureRandom().nextBytes(nonce);
            Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
            c.init(encrypt?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));
            c.updateAAD(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if(!encrypt)return new String(c.doFinal(data,12,data.length-12),java.nio.charset.StandardCharsets.UTF_8);
            byte[] block=c.doFinal(data);
            return Base64.getEncoder().encodeToString(java.nio.ByteBuffer.allocate(12+block.length).put(nonce).put(block).array());
        }catch(Exception ex){throw new IllegalStateException("Business credential unavailable");}
    }
    private ObjectNode parse(String s){
        try{return (ObjectNode)json.readTree(s);}catch(Exception ex){throw new IllegalStateException("Invalid business record");}
    }
    private String table(boolean template){return template?"mcp_browser_template":"mcp_browser_asset";}
    public List<ObjectNode> list(boolean template){
        if(!configured())return List.of();
        return db.query("select id,config,revision from "+table(template)+" order by id",(r,i)->
            parse(r.getString(2)).put("id",r.getString(1)).put("revision",r.getLong(3)));
    }
    public ObjectNode find(boolean template,String id){
        return list(template).stream().filter(n->id.equals(n.path("id").asText())).findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
    ObjectNode secret(String id){
        return parse(crypt(db.queryForObject("select credentials from mcp_browser_asset where id=?",String.class,id),id,false));
    }
    public List<ObjectNode> available(){
        var enabled=new HashSet<String>();
        for(var a:list(false))if(a.path("enabled").asBoolean())enabled.add(a.path("id").asText());
        return list(true).stream().filter(t->t.path("enabled").asBoolean()&&enabled.contains(t.path("assetId").asText())).toList();
    }
    public void audit(String actor,String id,String action,String result){
        db.update("insert into mcp_browser_audit(actor,template_id,action,outcome) values(?,?,?,?)",actor,id,action,result);
    }
    ObjectNode testAsset(ObjectNode input) {
        check(configured() && input.toString().length()<64000);
        var v=json.createObjectNode();
        for(String k:List.of("url","loginMode","captchaType","policy"))v.put(k,input.path(k).asText("").strip());
        String id=input.path("id").asText("");
        v.put("id",id.isBlank()?"draft":id).put("revision",input.path("revision").asLong());
        var creds=assetCredentials(id.isBlank()?null:id,input,v);
        var request=json.createObjectNode();
        request.set("asset",v);
        request.set("credentials",creds);
        return request;
    }
    private ObjectNode assetCredentials(String id,ObjectNode input,ObjectNode v){
        long revision=input.path("revision").asLong(-1);
        URI u=URI.create(v.get("url").asText());
        check(u.getHost()!=null&&u.getUserInfo()==null&&u.getQuery()==null);
        if(input.path("dynamicAccess").isBoolean() && input.path("dynamicAccess").booleanValue()){
            check(!dynamicSocket.isBlank());
            BrowserDestination.bind(u,input,v);
        } else if("http".equals(u.getScheme())) {
            try { legacyWorker(u.toString()); } catch(IllegalArgumentException denied) { check(false); }
        } else check("https".equals(u.getScheme()) && u.getFragment()==null);
        String mode=v.get("loginMode").asText();
        check(Set.of("PASSWORD","NONE").contains(mode));
        check(Set.of("NONE","IMAGE","SMS").contains(v.path("captchaType").asText()));
        v.put("captchaRequired",!"NONE".equals(v.get("captchaType").asText()));
        parse(v.get("policy").asText());
        var creds=json.createObjectNode();
        for(String k:List.of("username","password"))creds.put(k,input.path(k).asText(""));
        if(id!=null){
            var old=find(false,id);
            check(v.get("url").equals(old.get("url")) && old.path("revision").asLong()==revision);
            for(String k:List.of("dynamicAccess","siteIp","siteSpki"))
                check(v.path(k).equals(old.path(k)));
            if(v.get("policy").equals(old.get("policy"))&&v.get("loginMode").equals(old.get("loginMode"))){
                var stored=secret(id);
                if(creds.path("username").asText().isEmpty())creds.set("username",stored.path("username"));
                if(creds.path("password").asText().isEmpty() && creds.path("username").equals(stored.path("username")))
                    creds.set("password",stored.path("password"));
            }
        }
        if("PASSWORD".equals(mode))check(!creds.get("username").asText().isBlank()&&!creds.get("password").asText().isBlank());
        else creds.removeAll();
        return creds;
    }
    @Transactional
    public ObjectNode save(boolean template,String prior,ObjectNode input,String actor){
        check(configured()&&input.toString().length()<64000);
        String id=prior==null?UUID.randomUUID().toString():prior;
        var v=json.createObjectNode();
        var keys=template?List.of("name","assetId","description","skills","instructions","tenantId"):
            List.of("name","url","loginMode","captchaType","description","policy");
        for(String k:keys)v.put(k,input.path(k).asText("").strip());
        check(!v.get("name").asText().isBlank());
        v.put("enabled",input.path("enabled").asBoolean(false));
        long revision=input.path("revision").asLong(-1);
        if(template){
            String asset=v.get("assetId").asText();
            find(false,asset);
            check(!v.path("tenantId").asText().isBlank());
            if(prior==null)db.update("insert into mcp_browser_template(id,asset_id,config) values(?,?,?)",id,asset,v.toString());
            else{
                var old=find(true,id);
                check(asset.equals(old.path("assetId").asText())&&v.get("tenantId").equals(old.get("tenantId")));
                check(db.update("update mcp_browser_template set config=?,revision=revision+1 where id=? and revision=?",v.toString(),id,revision)==1);
            }
        }else{
            String operation=input.path("operationMode").asText("READ_ONLY");
            check(Set.of("READ_ONLY","EDIT").contains(operation));
            v.put("operationMode",operation);
            if("EDIT".equals(operation)){
                var policy=parse(v.path("policy").asText());
                String routes=input.path("editRoutes").asText("").strip();
                check(!routes.isBlank());
                for(String route:routes.lines().toList()){
                    check(route.length()<=1024 && route.matches("(POST|PATCH|PUT) /[A-Za-z0-9_~./-]+"));
                    check(!route.contains("//") && !route.contains("/.") && !route.endsWith("/"));
                    String path=route.substring(route.indexOf(' ')+1);
                    for(String key:List.of("graphql","loginPost","captchaCheck","loginSteps","readPost","read","timedRead")){
                        check(!path.equals(policy.path(key).asText()));
                        for(var item:policy.path(key))check(!path.equals(item.asText().split("[?]",2)[0]));
                    }
                }
                v.put("editRoutes",routes);
            }
            var creds=assetCredentials(prior,input,v);
            String sealed=crypt(creds.toString(),id,true);
            if(prior==null)db.update("insert into mcp_browser_asset(id,config,credentials) values(?,?,?)",id,v.toString(),sealed);
            else check(db.update("update mcp_browser_asset set config=?,credentials=?,revision=revision+1 where id=? and revision=?",v.toString(),sealed,id,revision)==1);
        }
        audit(actor,id,template?"template":"asset",prior==null?"created":"updated");
        return find(template,id);
    }
    @Transactional
    public void remove(boolean template,String id,String actor){
        check(db.update("delete from "+table(template)+" where id=?",id)==1);
        audit(actor,id,template?"template":"asset","deleted");
    }
}
