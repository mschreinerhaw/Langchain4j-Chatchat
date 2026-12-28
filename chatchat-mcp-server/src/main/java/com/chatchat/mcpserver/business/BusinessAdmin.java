package com.chatchat.mcpserver.business;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/ops/business")
@RequiredArgsConstructor
public class BusinessAdmin {
    private final BusinessStore store;
    private final BusinessBrowser browser;
    @org.springframework.beans.factory.annotation.Value("${browser.admin-test:false}")
    private boolean testing;
    @GetMapping("/assets/{id}/account")
    public org.springframework.http.ResponseEntity<?> account(@PathVariable("id") String id,HttpServletRequest request){
        admin(request);
        store.find(false,id);
        return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .body(ApiResponse.success(store.secret(id).path("username").asText("")));
    }

    @PostMapping("/assets/test-login")
    public ApiResponse<?> testLogin(@RequestBody ObjectNode input,HttpServletRequest request){
        String actor=admin(request);
        String session=java.util.UUID.nameUUIDFromBytes(AdminMenuAccessService.token(request)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        return ApiResponse.success(browser.testLogin("asset-test/"+actor+"/"+session,input));
    }

    @PostMapping("/templates/{id}/test")
    public ApiResponse<?> test(@PathVariable("id") String id,@RequestBody ObjectNode input,HttpServletRequest request){
        String actor=admin(request);
        if(!testing)throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String session=java.util.UUID.nameUUIDFromBytes(AdminMenuAccessService.token(request)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        return ApiResponse.success(browser.invoke("admin-test/"+actor+"/"+session,id,input,true));
    }
    private final AdminMenuAccessService access;
    private String admin(HttpServletRequest request){
        if(!access.superAdmin(request))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return access.username(request);
    }
    @GetMapping("/access")
    public ApiResponse<?> access(HttpServletRequest request){
        return ApiResponse.success(access.superAdmin(request)&&store.configured());
    }
    @GetMapping("/{kind:assets|templates}")
    public ApiResponse<?> list(@PathVariable("kind") String kind,HttpServletRequest request){
        admin(request); return ApiResponse.success(store.list(kind.equals("templates")));
    }
    @RequestMapping(value={"/{kind:assets|templates}","/{kind:assets|templates}/{id}"},method={RequestMethod.POST,RequestMethod.PUT})
    public ApiResponse<?> save(@PathVariable("kind") String kind,@PathVariable(name="id",required=false) String id,
                               @RequestBody ObjectNode body,HttpServletRequest request){
        String actor=admin(request);
        if((id==null)!=request.getMethod().equals("POST"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var result=store.save(kind.equals("templates"),id,body,actor);
        if(id!=null && kind.equals("assets") && result.path("dynamicAccess").asBoolean())
            browser.releaseAsset(actor,id);
        return ApiResponse.success(result);
    }
    @DeleteMapping("/{kind:assets|templates}/{id}")
    public ApiResponse<?> remove(@PathVariable("kind") String kind,@PathVariable("id") String id,HttpServletRequest request){
        String actor=admin(request);
        boolean template=kind.equals("templates");
        boolean dynamic=!template && store.find(false,id).path("dynamicAccess").asBoolean();
        store.remove(template,id,actor);
        if(dynamic)browser.releaseAsset(actor,id);
        return ApiResponse.success(true);
    }
}
