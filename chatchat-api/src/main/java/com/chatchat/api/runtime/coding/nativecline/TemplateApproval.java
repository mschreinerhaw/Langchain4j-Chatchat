package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

/** Task-private approval checkpoint. Neither the token nor the checkpoint goes into the MCP receipt. */
@org.springframework.stereotype.Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class TemplateApproval {
    static final String PREFIX = "frm_workflow_";
    static final String BROWSER = "browser-consent-v1";
    private static final String KEY = DurableCodingTaskService.TEMPLATE_APPROVAL;
    private final DurableCodingTaskService tasks;
    private final Clock clock;
    private final Duration window;

    @org.springframework.beans.factory.annotation.Autowired
    public TemplateApproval(DurableCodingTaskService tasks,
            @org.springframework.beans.factory.annotation.Value("${chatchat.runtime.coding.template-approval-window:PT5M}") Duration window) {
        this(tasks,Clock.systemUTC(),window);
    }

    TemplateApproval(DurableCodingTaskService tasks, Clock clock, Duration window) {
        if(window.toMillis()<1 || window.compareTo(Duration.ofMinutes(15))>0)
            throw new IllegalArgumentException("Approval window must be positive and at most 15 minutes");
        this.tasks=tasks;
        this.clock=clock;
        this.window=window;
    }

    private boolean expired(JsonNode state) {
        return clock.millis()>=state.path("expires").asLong();
    }

    private void save(KernelDataScope scope,String task,JsonNode expected,ObjectNode next) {
        tasks.privateState(scope,task,tasks.ownership(scope,task),KEY,expected,next);
    }

    boolean open(CodingTaskContract c,String execution,String binding,String description,String token) {
        var previous=tasks.privateState(c.scope(),c.taskId(),KEY);
        if(previous!=null && !"CLAIMED".equals(previous.path("state").asText()) && !expired(previous)) return false;
        long expires=clock.instant().plus(window).toEpochMilli();
        if(c.budget().hasDeadline()) expires=Math.min(expires,c.budget().deadlineAt().toEpochMilli());
        var pending=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
            .put("id",PREFIX+UUID.randomUUID()).put("execution",execution).put("binding",binding)
            .put("description",description).put("token",token).put("state","WAITING").put("expires",expires);
        save(c.scope(),c.taskId(),previous,pending);
        return true;
    }

    record Decision(String status,String token) {}

    // Claim before dispatch. A lost reply after claim must never repeat a business operation.
    Decision claim(CodingTaskContract c,String execution,String binding) {
        var state=tasks.privateState(c.scope(),c.taskId(),KEY);
        if(state==null || !execution.equals(state.path("execution").asText()) ||
                "CLAIMED".equals(state.path("state").asText())) return null;
        if(!binding.equals(state.path("binding").asText())) throw new SecurityException();
        String status=expired(state) ? "APPROVAL_EXPIRED" : state.path("state").asText();
        if("WAITING".equals(status)) return new Decision(status,null);
        ObjectNode claimed=state.deepCopy();
        claimed.put("state","CLAIMED").put("decision",status).remove("token");
        save(c.scope(),c.taskId(),state,claimed);
        return new Decision(status,"APPROVED".equals(status)?state.required("token").asText():null);
    }

    private JsonNode waiting(KernelDataScope scope,String task) {
        var state=tasks.privateState(scope,task,KEY);
        return state!=null && "WAITING".equals(state.path("state").asText()) && !expired(state) ? state : null;
    }

    boolean waitingFor(CodingTaskContract c,String execution) {
        var pending=waiting(c.scope(),c.taskId());
        return pending!=null && execution.equals(pending.path("execution").asText());
    }

    Map<String,Object> form(KernelDataScope scope,String task) {
        var pending=waiting(scope,task);
        if(pending==null) return Map.of();
        boolean browser=BROWSER.equals(pending.path("token").asText());
        var choices = List.of(Map.of("label",browser?"允许本次任务":"仅允许本次","value","approve","description",
                browser?"允许托管登录、只读浏览和授权范围内的导出，可随时停止任务":"按所示参数执行一次"),
            Map.of("label","拒绝","value","reject","description","不执行本次调用"));
        return Map.of("id",pending.get("id").asText(),"fields",List.of(Map.of("key","q0","type","string",
            "title",browser?"允许助手访问此系统？":"确认执行模板","description",pending.get("description").asText(),"options",choices)));
    }

    void respond(KernelDataScope scope,String task,String form,Map<String,Object> answer) {
        if (answer == null || !(answer.equals(Map.of("q0","approve")) || answer.equals(Map.of("q0","reject"))))
            throw new IllegalArgumentException("Explicit approval choice required");
        var pending=waiting(scope,task);
        if(pending==null || !pending.path("id").asText().equals(form))
            throw new IllegalStateException("Approval is no longer pending");
        tasks.answerTemplateApproval(scope,task,form,"approve".equals(answer.get("q0")));
    }
}
