package com.chatchat.api.controller.datascience;

import com.chatchat.api.datascience.python.PythonCodeReuseService;
import com.chatchat.api.datascience.python.AnalysisProgramLibrary;
import com.chatchat.api.security.ObjectAccessService;
import com.chatchat.api.workspace.WorkspaceService;
import com.chatchat.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/data-science/python/code-reuse")
@ConditionalOnProperty(prefix="chatchat.assets",name="enabled",havingValue="true")
@ConditionalOnProperty(prefix="chatchat.coding.analysis",name="enabled",havingValue="true")
public class PythonCodeReuseController {
    private final PythonCodeReuseService service;
    private final ObjectAccessService access;
    private final WorkspaceService workspaces;
    private final AnalysisProgramLibrary library;
    private PythonCodeReuseService.Actor actor(HttpServletRequest http){workspaces.requireAvailable(http,"data-science");return new PythonCodeReuseService.Actor(access.tenant(http),access.user(http),access.legacyUser(http));}
    @PostMapping public ApiResponse<?> prepare(HttpServletRequest http,@RequestBody PythonCodeReuseService.Prepare body){return ApiResponse.success(service.prepare(actor(http),body));}
    @PostMapping("/{requestId}/execute") public ApiResponse<?> execute(HttpServletRequest http,@PathVariable("requestId")String id,@RequestBody PythonCodeReuseService.Execute body){return ApiResponse.success(service.execute(actor(http),id,body));}
    @GetMapping("/{requestId}") public ApiResponse<?> status(HttpServletRequest http,@PathVariable("requestId")String id){return ApiResponse.success(service.status(actor(http),id,false));}
    @PostMapping("/{requestId}/cancel") public ApiResponse<?> cancel(HttpServletRequest http,@PathVariable("requestId")String id){return ApiResponse.success(service.status(actor(http),id,true));}
    @PostMapping("/{requestId}/apply") public ApiResponse<?> apply(HttpServletRequest http,@PathVariable("requestId")String id,@RequestBody PythonCodeReuseService.Apply body){return ApiResponse.success(service.apply(actor(http),id,body));}

    @PostMapping("/{requestId}/program-candidate")
    public ApiResponse<?> propose(HttpServletRequest http, @PathVariable("requestId") String id,
                                  @RequestBody AnalysisProgramLibrary.Candidate body) {
        return ApiResponse.success(service.propose(actor(http), id, body));
    }

    @GetMapping("/programs")
    public ApiResponse<?> programs(HttpServletRequest http, @ModelAttribute AnalysisProgramLibrary.Filter filter) {
        return ApiResponse.success(library.search(actor(http), filter));
    }

    @GetMapping("/programs/{id}/project")
    public ApiResponse<?> project(HttpServletRequest http, @PathVariable("id") String id) {
        return ApiResponse.success(library.project(actor(http), id));
    }

    @PostMapping("/programs/{id}/status")
    public ApiResponse<?> transition(HttpServletRequest http, @PathVariable("id") String id,
                                     @RequestBody AnalysisProgramLibrary.Transition body) {
        return ApiResponse.success(library.transition(actor(http), id, body));
    }

    @PutMapping("/program-bindings/{agentId}")
    public ApiResponse<?> bind(HttpServletRequest http, @PathVariable String agentId,
                               @RequestBody AnalysisProgramLibrary.Binding binding) {
        return ApiResponse.success(library.bind(actor(http), agentId, binding));
    }

    @DeleteMapping("/program-bindings/{agentId}")
    public ApiResponse<?> unbind(HttpServletRequest http, @PathVariable String agentId, @RequestParam String objectiveSha256) {
        library.unbind(actor(http), agentId, objectiveSha256);
        return ApiResponse.success(java.util.Map.of("removed", true));
    }
}
