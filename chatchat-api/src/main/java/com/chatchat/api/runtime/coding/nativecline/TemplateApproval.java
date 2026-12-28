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
    static final String CHOICE="browser-choice-v1", EDIT="browser-edit-v1";
    static final String BROWSER = "browser-consent-v1";
    private static final String IMAGE="browser-image:";
    // Keep the human reply out of the journal and the model. A restart invalidates pending images.
    private final java.util.concurrent.ConcurrentHashMap<String,Verification> images=new java.util.concurrent.ConcurrentHashMap<>();
    static final String REFRESH_IMAGE=":refresh:";
    private record Verification(String image,String answer,boolean refreshable) {}
    boolean challenge(CodingTaskContract c,String execution,String binding,String name,String png,boolean refreshable) {
        if(!png.startsWith("iVBOR") || png.length()>64000 || images.size()>=64)return false;
        String key=IMAGE+UUID.randomUUID();
        images.put(key,new Verification(png,null,refreshable));
        java.util.concurrent.CompletableFuture.delayedExecutor(165,java.util.concurrent.TimeUnit.SECONDS)
            .execute(()->images.remove(key));
        boolean opened=open(c,execution,binding,name,key);
        if(!opened) images.remove(key);
        return opened;
    }
    String consume(Decision decision) {
        if(decision.token()==null || !decision.token().startsWith(IMAGE))return null;
        var reply=images.remove(decision.token());
        return reply==null?null:reply.answer();
    }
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
        Instant now=clock.instant();
        long expires=now.plus(window).toEpochMilli();
        if(token.startsWith(IMAGE))expires=Math.min(expires,now.plusSeconds(150).toEpochMilli());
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
        String token=state.required("token").asText();
        if("APPROVAL_EXPIRED".equals(status) && token.startsWith(IMAGE)){
            var stale=images.remove(token);
            if(stale!=null && stale.refreshable())return new Decision("IMAGE_EXPIRED",null);
        }
        return new Decision(status,"APPROVED".equals(status)?token:null);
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
        String token=pending.path("token").asText();
        if(token.startsWith(IMAGE)) {
            var challenge=images.get(token);
            if(challenge==null)return Map.of();
            return Map.of("id",pending.get("id").asText(),"fields",List.of(Map.of("key","q0","type","string",
                "title","请完成登录验证","description",pending.path("description").asText(),
                "remaining",Math.max(0,(pending.path("expires").asLong()-clock.millis()+999)/1000),
                "refreshable",challenge.refreshable(),"challenge",challenge.image(),"options",List.of())));
        }
        boolean browser=BROWSER.equals(token)||CHOICE.equals(token);
        var choices = List.of(Map.of("label",browser?"只读":"仅允许本次","value","approve","description",
                browser?"允许托管登录或复用本人有效登录状态、只读浏览和授权导出。登录状态最多暂存 10 分钟，可停止任务。":"按所示参数执行一次"),
            Map.of("label","拒绝","value","reject","description","不执行本次调用"));
        if(CHOICE.equals(token))choices=List.of(choices.get(0),Map.of("label","允许编辑","value","edit",
            "description","允许本次任务在已登记的接口保存修改，可能改变业务数据。"),choices.get(1));
        return Map.of("id",pending.get("id").asText(),"fields",List.of(Map.of("key","q0","type","string",
            "title",browser?"允许助手访问此系统？":"确认执行模板","description",pending.get("description").asText(),"options",choices)));
    }

    void respond(KernelDataScope scope,String task,String form,Map<String,Object> answer) {
        var pending=waiting(scope,task);
        if(pending==null || !pending.path("id").asText().equals(form))
            throw new IllegalStateException("Approval is no longer pending");
        String token=pending.path("token").asText();
        if(token.startsWith(IMAGE) && answer!=null && !answer.equals(Map.of("q0","reject"))) {
            var old=images.get(token);
            if(old==null || old.answer()!=null)throw new IllegalStateException("Verification expired");
            String code;
            if(answer.equals(Map.of("refresh",true)) && old.refreshable())code=REFRESH_IMAGE;
            else if(answer.size()==1 && answer.get("q0") instanceof String value && value.matches("[A-Za-z0-9]{1,12}"))code=value;
            else throw new IllegalArgumentException("Invalid verification");
            var submitted=new Verification(old.image(),code,old.refreshable());
            if(!images.replace(token,old,submitted))throw new IllegalStateException("Verification expired");
            try { tasks.answerTemplateApproval(scope,task,form,true); }
            catch(RuntimeException failure) { images.replace(token,submitted,old);throw failure; }
            return;
        }
        if(CHOICE.equals(token) && Map.of("q0","edit").equals(answer)){
            tasks.answerTemplateApproval(scope,task,form,true,true);
            return;
        }
        if (answer == null || !(answer.equals(Map.of("q0","approve")) || answer.equals(Map.of("q0","reject"))))
            throw new IllegalArgumentException("Explicit approval choice required");
        tasks.answerTemplateApproval(scope,task,form,"approve".equals(answer.get("q0")));
    }
}
