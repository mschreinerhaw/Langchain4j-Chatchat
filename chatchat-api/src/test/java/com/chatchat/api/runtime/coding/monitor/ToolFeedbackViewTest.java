package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ToolFeedbackViewTest {
    @Test void previewExcludesArgumentsLiteralsAndWrapperCode(){
        var input=json.createObjectNode().put("sql","select count(*) from s1 where id=123 and name='private' -- sensitive");
        assertThat(ToolFeedbackView.sqlPreview("runtime_python_analysis_query",input))
            .contains("select count(*) from s1").doesNotContain("123","private","sensitive");
        input.put("code","return await tools.runtime_python_analysis_query({tables:{s3:'ref'},sql:'SELECT SUM(price) FROM s3 WHERE id = 42'});");
        assertThat(ToolFeedbackView.sqlPreview("execute",input)).isEqualTo("SELECT SUM(price) FROM s3 WHERE id = ?");
        assertThat(ToolFeedbackView.sqlPreview("execute",input.put("code","return tools.runtime_python_analysis_query({sql:dynamic})"))).isEmpty();
    }

    @Test void chatActionOnlyContainsOperationAndSnapshotAliases(){
        assertThat(ToolFeedbackView.projectedRowCount("42")).isNull();
        assertThat(ToolFeedbackView.projectedRowCount("{\"tool\":\"analysis.query\",\"rows\":0}")).isZero();
        var code=json.createObjectNode().put("code","const result = await tools.runtime_python_analysis_query({sql:'SELECT SUM(price) FROM s3 WHERE id = 42'});");
        assertThat(ToolFeedbackView.analysisAction("execute",code)).isEqualTo("AGGREGATE:s3");
        assertThat(ToolFeedbackView.analysisAction("runtime_python_analysis_query",json.createObjectNode()
            .put("sql","select name, count(*) from s1 join s2 on s1.id=s2.id where x='from s9' group by name"))).isEqualTo("GROUP:s1,s2");
        assertThat(ToolFeedbackView.analysisAction("execute",code.put("code","return await tools.market_get_history({})"))).isEqualTo("HISTORY");
        assertThat(ToolFeedbackView.analysisAction("execute",code.put("code","return secret"))).isEmpty();
    }
    private final ObjectMapper json=new ObjectMapper();
    private Map<String,Object> project(String type,String tool,Map<String,Object> payload){
        var event=json.createObjectNode().put("eventId",5).put("eventType",type);
        event.putObject("payload").put("toolCallId","call").put("toolName",tool)
            .setAll(json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(payload));
        return ToolFeedbackView.project(event,Map.of("tool",tool,"nativeEventType",type,"nativeEventId","5","toolCallId","call"));
    }
    private Map<String,Object> audit(String type,Map<String,Object> payload,String call){
        var event=json.createObjectNode().put("eventId",5).put("eventType",type);
        event.putObject("payload").put("toolCallId","call").put("toolName","plugin.custom")
            .setAll(json.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(payload));
        return ToolFeedbackView.audit(event,Map.of("tool","plugin.custom","nativeEventType",type,"nativeEventId","5","toolCallId",call));
    }

    @Test void shellTimeoutIsNumericOnlyInPreviewAndAudit() {
        var input = Map.<String,Object>of("input", Map.of("command","curl -H PRIVATE", "timeout",30000));
        assertThat(project("tool.started","shell",input).toString()).contains("timeout=30000").doesNotContain("PRIVATE");
        assertThat(audit("tool.started",input,"call").toString()).contains("timeout=30000").doesNotContain("PRIVATE");
        var unsafe = Map.<String,Object>of("input", Map.of("timeout","PRIVATE"));
        assertThat(project("tool.started","shell",unsafe).toString()).doesNotContain("PRIVATE");
        assertThat(audit("tool.started",unsafe,"call").toString()).doesNotContain("PRIVATE");
    }

    @Test void exportChecksIdentityHidesPrivateFieldsAndPreservesLocations(){
        var input=Map.<String,Object>of("input",Map.of("parameters",Map.of("action","open","token","PRIVATE"),
            "headers",Map.of("name","PRIVATE"),"code","PRIVATE","text","PRIVATE"));
        assertThat(audit("tool.started",input,"different")).containsOnlyKeys("archive");
        assertThat(audit("tool.started",input,"call").toString()).contains("open").doesNotContain("PRIVATE");
        var failed=audit("tool.failed",Map.of("error","INVALID_REQUEST: bad path Cookie: PRIVATE",
            "stderr","  File \"/home/PRIVATE/test.py\", line 9, in main\n    PRIVATE\n    at Foo.run(Foo.java:42)\n"),"call");
        assertThat(failed.toString()).contains("INVALID_REQUEST","test.py:9","Foo.java:42").doesNotContain("PRIVATE");
    }

    @Test void exportPreservesStructuredStatusWithoutRawDataAndMarksLimits(){
        var out=audit("tool.completed",Map.of("output","{\"status\":\"FAILED\",\"result\":{\"count\":4,\"rows\":[{\"name\":\"PRIVATE\"}]}}"),"call");
        assertThat(out.toString()).contains("resultError","count=4").doesNotContain("PRIVATE");
        assertThat(audit("tool.completed",Map.of("output","x".repeat(16384)),"call"))
            .containsEntry("outputPossiblyTruncated",true);
        assertThat(audit("tool.completed",Map.of("output",Map.of("results",java.util.Collections.nCopies(500,1))),"call"))
            .containsEntry("previewTruncated",true);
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
        assertThat(project("tool.failed","unknown",Map.of("error","missing field")))
            .containsEntry("error","missing field").containsEntry("fallbackCode","TOOL_FAILED");
        assertThat(ToolFeedbackView.project(json.readTree("""
            {"eventId":5,"eventType":"tool.failed","payload":{"toolCallId":"other","toolName":"runtime_python_analysis_query","error":"private"}}
            """),Map.of("nativeEventType","tool.failed","tool","runtime_python_analysis_query","toolCallId","call","nativeEventId","5"))).isEmpty();
    }

    @Test void templateAndPluginDiagnosticsHideSensitiveArguments() {
        var args=project("tool.started","template_workflow_execute_template",Map.of("input",Map.of(
            "templateId","id123","parameters",Map.of("action","copy_text","ref","e32",
            "text","PRIVATE","password","PRIVATE","headers",Map.of("name","PRIVATE")))));
        assertThat(args.toString()).contains("id123","copy_text","e32").doesNotContain("PRIVATE");
        var template=project("tool.failed","template_workflow_execute_template",
            Map.of("error","{\"error\":\"INVALID_PARAMETERS\"}"));
        assertThat(template).containsEntry("code","INVALID_PARAMETERS").doesNotContainKey("fallbackCode");
        var plugin=project("tool.failed","plugin.custom",Map.of("error",Map.of(
            "error",Map.of("code",403,"message","denied Cookie: PRIVATE"),"rows","PRIVATE")));
        assertThat(plugin).containsEntry("code","403");
        assertThat(plugin.toString()).contains("denied").doesNotContain("PRIVATE");
        var response=project("tool.completed","plugin.custom",Map.of("output",
            "{\"status\":\"LOGIN_UNAVAILABLE\",\"snapshot\":\"PRIVATE\"}"));
        assertThat(response).containsEntry("code","LOGIN_UNAVAILABLE").containsEntry("resultError",true);
        assertThat(response.toString()).doesNotContain("PRIVATE");
        assertThat(project("tool.completed","plugin.custom",Map.of("output",
            "{\"status\":\"WAITING\",\"text\":\"PRIVATE\"}"))).containsOnlyKeys("status");
    }

    @Test void reportsFileAndWrapperFailures() {
        for (String tool : new String[]{"runtime_python_files","execute","read","other"}) {
            var view=project("tool.failed",tool,Map.of("error","INVALID_REQUEST: Supply manifest is metadata. token=PRIVATE"));
            assertThat(view).containsEntry("code","INVALID_REQUEST");
            assertThat(view.toString()).contains("Supply manifest is metadata").doesNotContain("PRIVATE");
        }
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
