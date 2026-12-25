package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ToolFeedbackViewTest {
    private final ObjectMapper json=new ObjectMapper();
    private Map<String,Object> project(String type,String tool,Map<String,Object> payload){
        var event=json.createObjectNode().put("eventId",5).put("eventType",type);
        event.putObject("payload").put("toolCallId","call").put("toolName",tool)
            .setAll(json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(payload));
        return ToolFeedbackView.project(event,Map.of("tool",tool,"nativeEventType",type,"nativeEventId","5","toolCallId","call"));
    }
    @Test void unwrapsLiteralQueryWithoutExposingCodeOrPayload() {
        String code="const r = await tools.runtime_python_analysis_query({sql: `SELECT x FROM t`, tables:{t:'private'}});\nreturn JSON.stringify(r.rows);";
        var args=project("tool.started","execute",Map.of("input",Map.of("code",code)));
        assertThat(args).containsEntry("sql","SELECT x FROM t").containsEntry("returnsRowCount",true)
            .containsEntry("requestedTool","runtime_python_analysis_query");
        assertThat(args.toString()).doesNotContain("private");
        assertThat(project("tool.completed","execute",Map.of("output","16"))).containsEntry("scalar","16");
        assertThat(project("tool.completed","execute",Map.of("output","[123]"))).isEmpty();
        assertThat(project("tool.started","execute",Map.of("input",Map.of("code","return secret;")))).isEmpty();
        assertThat(project("tool.completed","read",Map.of("output","private"))).isEmpty();
    }
    @Test void doubleQuotedQueryAndProjectedReceipt(){
        String dynamic="const r = await tools.runtime_python_analysis_query({sql: `SELECT "+ "$" + "{secret} FROM t`});";
        assertThat(project("tool.started","execute",Map.of("input",Map.of("code",dynamic)))).doesNotContainKey("sql");
        String code="const out = await tools.runtime_python_analysis_query({sql: \"SELECT x FROM t WHERE a='q' OFFSET 3\",tables:{}});";
        assertThat(project("tool.started","execute",Map.of("input",Map.of("code",code))))
            .containsEntry("sql","SELECT x FROM t WHERE a='q' OFFSET 3");
        assertThat(project("tool.completed","execute",Map.of("output","[123]\n[Runtime query] {\"rows\":10,\"previewComplete\":false}")))
            .containsEntry("rows",10).containsEntry("previewComplete",false).doesNotContainKey("preview");
    }
    @Test void preservesQueryButHidesParametersAndRawResults(){
        var input=project("tool.started","runtime_python_analysis_query",Map.of("input",Map.of(
            "sql","SELECT * FROM q WHERE password='secret123'","parameters",Map.of("key","raw-value"))));
        assertThat(input).containsEntry("parameterCount",1);
        assertThat(input.toString()).contains("SELECT","REDACTED").doesNotContain("secret123","raw-value");
        var output=project("tool.completed","runtime_python_analysis_query",Map.of("output",
            "{\"rows\":2,\"fields\":[\"name\"],\"preview\":[\"private\"]}"));
        assertThat(output).containsEntry("rows",2).doesNotContainKey("preview");
    }
    @Test void limitsProjectionToMatchingRegisteredEvents() throws Exception {
        var output=project("tool.failed","runtime_python_analysis_query",Map.of("error","{\"code\":\"SQL_EXECUTION_ERROR\",\"detail\":\"Binder Error\"}"));
        assertThat(output).containsEntry("detail","Binder Error");
        assertThat(project("tool.failed","unknown",Map.of("error","private"))).isEmpty();
        assertThat(ToolFeedbackView.project(json.readTree("""
            {"eventId":5,"eventType":"tool.failed","payload":{"toolCallId":"other","toolName":"runtime_python_analysis_query","error":"private"}}
            """),Map.of("nativeEventType","tool.failed","tool","runtime_python_analysis_query","toolCallId","call","nativeEventId","5"))).isEmpty();
    }

    @Test void explainsNativeValidationAndPythonFailuresWithoutDumpingArgumentsOrStderr(){
        var invalid=project("tool.failed","runtime_python_frontend_generate_report",
            Map.of("error","Invalid arguments for tool report:\n- sections: Expected array\n\nArguments provided:\nPRIVATE"));
        assertThat(invalid.get("error").toString()).contains("Expected array").doesNotContain("PRIVATE");
        var python=project("tool.failed","runtime_python_execute",
            Map.of("error","Python exited with code 1","stderr","PRIVATE\nTypeError: tuple indices must be integers or slices, not str\n"));
        assertThat(python.get("detail").toString()).contains("TypeError","named row");
        assertThat(python.toString()).doesNotContain("PRIVATE");
    }
}
