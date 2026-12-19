package com.chatchat.mcpserver.externalapi;

import com.chatchat.common.response.ApiResponse;
import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/api-services/external-sources")
public class ExternalApiController {
    private final ExternalApiMarket market;
    private final AdminMenuAccessService access;

    private String admin(HttpServletRequest request) {
        if (!access.enabled(request) || !"admin".equalsIgnoreCase(access.username(request)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Platform administrator required");
        return access.username(request);
    }

    @GetMapping
    public ApiResponse<?> sources(HttpServletRequest request) {
        admin(request);
        return ApiResponse.success(market.sources());
    }
    @PostMapping
    public ApiResponse<?> add(HttpServletRequest request,@RequestBody ExternalApiSource source) {
        return ApiResponse.success(market.add(source,admin(request)));
    }
    @DeleteMapping("/{source}")
    public ApiResponse<?> remove(HttpServletRequest request,@PathVariable("source") String source) {
        market.remove(source,admin(request));
        return ApiResponse.success(true);
    }
    @PutMapping("/{source}/schedule")
    public ApiResponse<?> schedule(HttpServletRequest request,@PathVariable("source") String source,
                                   @RequestParam("minutes") int minutes) {
        market.schedule(source,minutes,admin(request));
        return ApiResponse.success(true);
    }
    @PostMapping("/{source}/imports")
    public ApiResponse<?> receive(HttpServletRequest request,@PathVariable("source") String source,
                                  @RequestBody com.fasterxml.jackson.databind.JsonNode rows) {
        return ApiResponse.success(market.receive(source,rows,admin(request)));
    }
    @PostMapping("/{source}/sync")
    public ApiResponse<?> sync(HttpServletRequest request,@PathVariable("source") String source) {
        return ApiResponse.success(market.sync(source,admin(request),false));
    }
    @GetMapping("/{source}/items")
    public ApiResponse<?> items(HttpServletRequest request,@PathVariable("source") String source,
                                @RequestParam(name="q",defaultValue="") String query,
                                @RequestParam(name="status",defaultValue="") String status,
                                @RequestParam(name="page",defaultValue="1") int page) {
        admin(request);
        return ApiResponse.success(market.list(source,query,page,status));
    }
    @GetMapping("/{source}/items/{id}")
    public ApiResponse<?> detail(HttpServletRequest request,@PathVariable("source") String source,
                                 @PathVariable("id") String id,@RequestParam("revision") String revision) {
        admin(request);
        return ApiResponse.success(market.detail(source,id,revision));
    }
    @PostMapping("/{source}/items/{id}/draft")
    public ApiResponse<?> register(HttpServletRequest request,@PathVariable("source") String source,
                                   @PathVariable("id") String id,@RequestBody ExternalApiMarket.Review review) {
        return ApiResponse.success(market.register(source,id,review,admin(request)));
    }
}
