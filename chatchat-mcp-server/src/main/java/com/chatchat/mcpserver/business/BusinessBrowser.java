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
    @Value("${browser.dynamic-socket:}")
    private String dynamicSocket="";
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
    public boolean enabled(){return store.configured()&&(!socket.isBlank()||!dynamicSocket.isBlank());}
    public Map<String,Object> discover(){
        auth.refreshTemplateCaller();
        return Map.of("templates",catalog.businessTemplates(false).stream()
            .filter(t->"business_browser_execute".equals(t.executor())).map(t->Map.of(
                "template",t.binding().get("template"),"templateId",t.binding().get("template"),
                "name",t.title(),"description",t.description(),"assetType","business_system")).toList());
    }
    // Only the service control plane issues single-use approvals. A public tool flag is never consent.
    private final java.util.concurrent.ConcurrentMap<String,ObjectNode> approvals=new java.util.concurrent.ConcurrentHashMap<>();
    public String issueEditApproval(ObjectNode input){
        String id=java.util.UUID.randomUUID().toString();
        if(approvals.size()>=2048)throw new IllegalStateException("Approval capacity reached");
        approvals.put(id,input.deepCopy());
        java.util.concurrent.CompletableFuture.delayedExecutor(60,java.util.concurrent.TimeUnit.SECONDS)
            .execute(()->approvals.remove(id));
        return id;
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
        if("EDIT".equals(request.path("operationMode").asText())){
            var approval=approvals.remove(request.path("editApproval").asText());
            request.remove("editApproval");
            var expected=request.deepCopy();
            if("login".equals(expected.path("action").asText()))expected.remove("input");
            if(approval==null || !approval.path("tenant").asText().equals(caller.tenantId())
                    || !approval.path("user").asText().equals(caller.userId())
                    || !expected.equals(approval.path("arguments"))){
                store.audit(caller.userId(),id,"edit","denied");
                throw new SecurityException("Task edit approval missing or expired");
            }
        }
        // Always derive the reuse boundary from authenticated Java context, never from tool input.
        request.set("loginScope",json.createArrayNode().add(caller.tenantId()).add(caller.userId())
            .add(ctx.workspaceId()==null?null:ctx.workspaceId().toString())
            .add(ctx.clientId()==null?null:ctx.clientId().toString()));
        return invoke("caller/"+List.of(caller.tenantId(),caller.userId(),String.valueOf(ctx.workspaceId()),
            String.valueOf(ctx.clientId())),id,request,false);
    }
    // Table data is accepted only from this task's isolated browser. Never evaluate cell strings.
    static void visibleWorkbook(ObjectNode result) throws Exception {
        var table=result.remove("table");
        var rows=table.path("rows");
        var headers=table.path("headers");
        int columns=rows.path(0).size();
        if(!rows.isArray()||!headers.isArray()||headers.size()>1||rows.size()<1||rows.size()>2001
                ||columns<1||columns>100||table.toString().length()>1000000)throw new IOException();
        String page=table.path("page").asText("");
        if(!page.matches("[0-9]{1,7}"))page="";
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var bytes=new ByteArrayOutputStream()){
            var sheet=book.createSheet("可见数据");
            for(int i=0;i<columns;i++)sheet.setColumnWidth(i,20*256);
            int index=0;
            for(var group:List.of(headers,rows))for(var values:group){
                if(!values.isArray()||values.size()!=columns)throw new IOException();
                var row=sheet.createRow(index++);
                for(int i=0;i<columns;i++){
                    var value=values.get(i);
                    if(!value.isTextual()||value.asText().length()>8192)throw new IOException();
                    row.createCell(i).setCellValue(value.asText());
                }
            }
            if(headers.size()==1)sheet.createFreezePane(0,1);
            var scope=book.createSheet("导出范围");
            scope.setColumnWidth(0,90*256);
            scope.createRow(0).createCell(0).setCellValue("仅包含当前页面已显示的表格行，不代表全量数据。");
            scope.createRow(1).createCell(0).setCellValue("页码："+(page.isEmpty()?"未确认":page)+"，数据行数："+rows.size());
            scope.createRow(2).createCell(0).setCellValue(headers.isEmpty()?"未识别到同表表头，保留原列顺序。":"已保留表头。");
            book.write(bytes);
            byte[] content=bytes.toByteArray();
            result.put("data",Base64.getEncoder().encodeToString(content))
                .put("sha256",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content)))
                .put("rows",rows.size()).put("page",page.isEmpty()?"unknown":page);
        }
    }

    // Accept only bounded, passive workbooks. Keep the original bytes and reject active content.
    static boolean safeWorkbook(String encoded) {
        return safeWorkbook(encoded,null);
    }
    private static boolean safeWorkbook(String encoded,ObjectNode receipt) {
        if (encoded.length()>5333336) return false;
        try {
            byte[] bytes=Base64.getDecoder().decode(encoded);
            if (bytes.length<4 || bytes.length>4000000 || bytes[0]!='P' || bytes[1]!='K') return false;
            try(var zip=new java.util.zip.ZipInputStream(new ByteArrayInputStream(bytes))) {
                int left=32000000;
                long pixels=16777216;
                var seen=new HashSet<String>();
                byte[] buf=new byte[8192];
                for(var e=zip.getNextEntry();e!=null;e=zip.getNextEntry()) {
                    String name=e.getName().toLowerCase(Locale.ROOT);
                    boolean png=name.matches("xl/media/image[0-9]+\\.png");
                    if (!seen.add(name) || seen.size()>1000 || name.contains("..") || name.startsWith("/")
                        || !(e.isDirectory()||name.endsWith(".xml")||name.endsWith(".rels")||png)) return false;
                    if(png){
                        // Only bounded PNG canvas images, never arbitrary embedded binaries.
                        var image=zip.readNBytes(4000001);
                        if(image.length>4000000 || (left-=image.length)<0 || image.length<45)return false;
                        var header=java.nio.ByteBuffer.wrap(image);
                        if(header.getLong()!=0x89504e470d0a1a0aL || header.getLong()!=0x0000000d49484452L
                            || header.getLong(image.length-8)!=0x49454e44ae426082L)return false;
                        int width=header.getInt(),height=header.getInt();
                        if(width<1||height<1||width>16384||height>16384||(pixels-=(long)width*height)<0)return false;
                        if(javax.imageio.ImageIO.read(new ByteArrayInputStream(image))==null)return false;
                    }else for(int count;(count=zip.read(buf))!=-1;) if((left-=count)<0)return false;
                }
            }
            try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(bytes))) {
                if(book.isMacroEnabled() || book.getNumberOfSheets()==0 || !book.getExternalLinksTable().isEmpty())return false;
                for(var part:book.getPackage().getParts()){
                    if(part.isRelationshipPart())continue;
                    for(var rel:part.getRelationships())
                        if(rel.getTargetMode()==org.apache.poi.openxml4j.opc.TargetMode.EXTERNAL)return false;
                }
                boolean cells=false;
                for(var sheet:book)for(var row:sheet)for(var cell:row){
                    if(cell.getCellType()==org.apache.poi.ss.usermodel.CellType.FORMULA)return false;
                    if(cell.getCellType()!=org.apache.poi.ss.usermodel.CellType.BLANK)cells=true;
                }
                if(receipt!=null)receipt.put("workbookContent",cells?"CELLS":book.getAllPictures().isEmpty()?"EMPTY":"IMAGE_ONLY");
                return true;
            }
        } catch(Exception invalid) {return false;}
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
        // Workbook transfer is opt-in per asset. Keep raw downloads management-only.
        boolean workbook=!management && action.equals("export_xlsx");
        if (workbook) {
            try {
                if (!json.readTree(asset.path("policy").asText()).path("allowXlsxExport").equals(
                        com.fasterxml.jackson.databind.node.BooleanNode.TRUE))
                    return json.createObjectNode().put("status","DENIED").put("reason","WORKBOOK_NOT_AUTHORIZED");
            } catch(IOException invalid) { throw new SecurityException(); }
            request.put("action","download").put("workbook",true);
        }
        boolean script = !management && action.equals("export_text");
        if (script) request.put("action","download");
        String target;
        try { target=store.worker(asset,socket,routes); }
        catch(IllegalArgumentException invalid) {
            store.audit(principal,id,action,"ORIGIN_DENIED");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Browser origin unavailable");
        }
        if(!management && args.has("loginScope"))request.set("loginScope",args.get("loginScope"));
        boolean edit=!management && "EDIT".equals(args.path("operationMode").asText());
        if(edit && (!"EDIT".equals(asset.path("operationMode").asText())
                || !asset.path("revision").asText().equals(args.path("assetRevision").asText())
                || !auth.authorizeResolvedResource("business_browser_execute","business_system",asset.path("id").asText(),"write").allowed())){
            store.audit(principal,id,action,"edit_denied");
            throw new SecurityException("Business edit access denied");
        }
        if(!edit)asset.remove(List.of("operationMode","editRoutes"));
        else store.audit(principal,id,action,"edit_authorized");
        request.set("asset",asset);
        request.set("credentials",store.secret(asset.path("id").asText()));
        request.set("input",args.path("input"));
        if(management)request.put("nativeTests",args.path("nativeTests").asBoolean());
        return send(request,target,principal,id,action,workbook,script);
    }

    // No template execution, cookies, page text or general-purpose browser actions in the draft API.
    ObjectNode testLogin(String actor,ObjectNode input) {
        if(!enabled())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var request=store.testAsset(input);
        var asset=request.path("asset");
        String id=asset.path("id").asText();
        String target;
        try {target=store.worker(asset,socket,routes);}
        catch(IllegalArgumentException invalid){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Browser origin unavailable");}
        String ticket=input.path("ticket").asText("");
        boolean start=ticket.isEmpty();
        if(start)ticket=UUID.randomUUID().toString();
        if(!ticket.matches("[0-9a-f-]{36}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String principal=actor+"/"+ticket;
        // Bind challenge to the exact draft. Never publish the fingerprint or store the draft.
        String version=UUID.nameUUIDFromBytes(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        request.put("owner",principal).put("template",id).put("revision",version);
        var args=request.putObject("input");
        String code=input.path("verification").asText("").strip();
        if(code.length()>128)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        boolean refresh=input.path("refreshImage").asBoolean();
        if(!start && !refresh && code.isEmpty())throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        boolean pending=false;
        try {
            store.audit(principal,id,"test_login","requested");
            ObjectNode result=start?send(request.put("action","open"),target,principal,id,"test_open",false,false):null;
            if(!start || "LOGIN_REQUIRED".equals(result.path("status").asText())){
                if(!start){
                    if(refresh)args.put("refreshImage",true);
                    else args.put("verification",code);
                }
                result=send(request.put("action","login"),target,principal,id,"test_login",false,false);
            }
            String status=result.path("status").asText("UNKNOWN");
            var out=json.createObjectNode().put("status",status);
            if(result.has("reason"))out.put("reason",result.path("reason").asText());
            if(result.has("pageIssue"))out.put("pageIssue",result.path("pageIssue").asText());
            if("HUMAN_REQUIRED".equals(status) && result.hasNonNull("challenge")){
                out.put("ticket",ticket).put("challenge",result.path("challenge").asText())
                    .put("refreshable",result.path("refreshable").asBoolean());
                pending=true;
            }
            if("AUTHENTICATED".equals(status))out.put("username",request.path("credentials").path("username").asText());
            return out;
        } finally {
            if(!pending)try {send(request.put("action","close"),target,principal,id,"test_close",false,false);}
            catch(RuntimeException unavailable){ /* The worker also expires inactive sessions. */ }
        }
    }

    // Admin-only control, never derived from a model action or its input.
    void releaseAsset(String actor,String id){
        if(dynamicSocket.isBlank())return;
        try {
            send(json.createObjectNode().put("releaseAsset",id),dynamicSocket,actor,id,"release",false,false);
        } catch(ResponseStatusException ex){
            // Changes have committed. Subsequent actions must reload the asset and its revision.
            store.audit(actor,id,"release","expired_or_unavailable");
        }
    }

    private ObjectNode send(ObjectNode request,String target,String principal,String id,String action,boolean workbook,boolean script){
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
            if (workbook && "OK".equals(result.path("status").asText())) {
                boolean visible="visible_table".equals(result.path("origin").asText());
                if(visible)visibleWorkbook(result);
                if ((!visible && !"download".equals(result.path("origin").asText())) || !"xlsx".equals(result.path("ext").asText())
                    || !safeWorkbook(result.path("data").asText(),result))
                    result.removeAll().put("status","UNSAFE_OR_TOO_LARGE");
            }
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
