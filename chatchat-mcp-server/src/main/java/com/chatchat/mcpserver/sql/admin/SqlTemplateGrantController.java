package com.chatchat.mcpserver.sql.admin;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import com.chatchat.mcpserver.sql.datasource.SqlTemplateGrants;
import com.chatchat.mcpserver.sql.tool.SqlMcpToolPublisher;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/sql/datasources/{id}/template-grants")
public class SqlTemplateGrantController {
    private final AdminMenuAccessService access;
    private final SqlTemplateGrants grants;
    private final SqlMcpToolPublisher publisher;

    private String admin(HttpServletRequest request){
        access.require(request,"assetCenter");
        String actor=access.username(request);
        if(!"admin".equalsIgnoreCase(actor))throw new SecurityException("仅平台管理员可管理数据库模板授权");
        return actor;
    }

    @GetMapping public ApiResponse<?> view(HttpServletRequest request,@PathVariable("id") String id){
        admin(request);
        return ApiResponse.success(grants.view(id));
    }

    @GetMapping("/history") public ApiResponse<?> history(HttpServletRequest request,@PathVariable("id") String id,
        @RequestParam(value="page",defaultValue="1") int page){
        admin(request);
        return ApiResponse.success(grants.history(id,page));
    }

    @PostMapping public ApiResponse<?> change(HttpServletRequest request,@PathVariable("id") String id,
        @RequestBody SqlTemplateGrants.Change change){
        var asset=grants.change(id,change,admin(request));
        // The asset search document has no grant fields. Rebuilding table metadata here
        // would block a permission change on an unrelated external search service.
        if(asset.isEnabled())publisher.refresh();
        return ApiResponse.success(grants.view(id));
    }
}
