package com.chatchat.api.runtime.coding.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentWorkbenchViewTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void projectsBrowserAssetsButNotInputValues() throws Exception {
        var view = AgentWorkbenchView.observation(json.readTree("""
            {"eventType":"tool.started","payload":{"toolName":"runtime_browser_test","input":{
            "path":"work/index.html","assets":["work/app.js","work/app.css"],"viewport":"phone",
            "steps":[{"action":"fill","value":"never-publish"}]}}}
            """));
        assertThat(view).containsEntry("viewport","phone");
        assertThat(view.toString()).contains("work/app.js","work/app.css").doesNotContain("never-publish");
    }

    @Test void projectsPublicTextWithoutPublishingReasoningOrHostPaths() throws Exception {
        var text = json.readTree("""
            {"eventType":"native.event","payload":{"event":{"type":"content_end","contentType":"text",
            "text":"Source saved under /workspace/output/analysis.py. Authorization: Bearer never-ship-this"}}}
            """);
        assertThat(AgentWorkbenchView.publicText(text)).isTrue();
        assertThat(AgentWorkbenchView.observation(text).get("text").toString())
            .contains("Source saved", "[REDACTED]").doesNotContain("/workspace/", "never-ship-this");
        var reasoning = json.readTree("""
            {"eventType":"native.event","payload":{"event":{"type":"content_end","contentType":"reasoning",
            "text":"private"}}}
            """);
        assertThat(AgentWorkbenchView.publicText(reasoning)).isFalse();
        assertThat(AgentWorkbenchView.observation(reasoning)).isEmpty();
    }

    @Test void exposesWorkspaceRelativePathsAndDropsHostInputs() throws Exception {
        var read = json.readTree("""
            {"eventType":"tool.started","payload":{"toolName":"read_files","input":{"files":[
            {"path":"/workspace/input/source.csv"},{"path":"/workspace/../settings"},
            {"path":"/var/lib/runtime-os/config.json"},{"path":".env"}]}}}
            """);
        assertThat(AgentWorkbenchView.observation(read).get("paths")).asList().containsExactly("input/source.csv");
        var mcp = json.readTree("""
            {"eventType":"tool.completed","payload":{"toolName":"tenant_data__secret","output":"private"}}
            """);
        assertThat(AgentWorkbenchView.observation(mcp)).isEmpty();
    }

    @Test void projectsOnlyIdentifiablePublicPreviews() throws Exception {
        var event = json.readTree("""
            {"eventType":"native.event","payload":{"event":{"type":"content_preview","contentType":"text",
             "part":"ses_parent:msg_answer:0","text":"Preview"}}}
            """);
        assertThat(AgentWorkbenchView.observation(event)).containsEntry("textPart","ses_parent:msg_answer:0")
            .containsEntry("textPreview",true).containsEntry("text","Preview");
        var metadata=(com.fasterxml.jackson.databind.node.ObjectNode)event.path("payload").path("event");
        metadata.remove("part");
        assertThat(AgentWorkbenchView.publicText(event)).isFalse();
    }
    @Test void exposesBoundedFailureDetailsForPythonAndShell() {
        for (String tool : java.util.List.of("runtime_python_execute", "shell")) {
            var event = json.createObjectNode().put("eventType", "tool.failed");
            event.putObject("payload").put("toolName",tool).put("exitCode",1).put("signal","SIGTERM")
                .put("error","Process exited with code 1").put("stderr","earlier line\n".repeat(12)+"ValueError: example\npassword=private");
            assertThat(AgentWorkbenchView.observation(event))
                .containsEntry("exitCode",1).containsEntry("signal","SIGTERM")
                .containsEntry("error","Process exited with code 1")
                .hasEntrySatisfying("stderr", text -> assertThat(text.toString().lines().toList()).hasSize(10))
                .hasEntrySatisfying("stderr", text -> assertThat(text.toString())
                    .contains("ValueError: example", "password=[REDACTED]").doesNotContain("private"));
        }
    }

    @Test void excelOnlyExposesOperationAndReceiptState() {
        var event = json.createObjectNode().put("eventType","tool.started");
        var payload = event.putObject("payload").put("toolName","runtime_python_excel_profile");
        payload.putObject("input").put("sheet","secret");
        assertThat(AgentWorkbenchView.observation(event)).containsEntry("result","统计指定工作表");
        event.put("eventType","tool.completed");
        payload.put("output","secret");
        assertThat(AgentWorkbenchView.observation(event).toString()).doesNotContain("secret");
    }

    @Test void fileDiagnosticsNeverIncludeContentsOrRawErrors() throws Exception {
        var event = json.createObjectNode().put("eventType", "tool.started");
        var payload = event.putObject("payload").put("toolName","runtime_python_files");
        payload.putObject("input").put("operation","compare").put("name","secret");
        assertThat(AgentWorkbenchView.observation(event)).containsEntry("result","比较文件版本");
        event.put("eventType","tool.failed");
        payload.put("error","MCP failed: DISTINCT_FILES_REQUIRED: secret");
        assertThat(AgentWorkbenchView.observation(event).toString()).contains("DISTINCT_FILES_REQUIRED").doesNotContain("secret");
        event.put("eventType","tool.completed");
        payload.put("output","{\"cached\":true,\"firstRow\":\"secret\"}");
        assertThat(AgentWorkbenchView.observation(event).toString()).contains("复用").doesNotContain("secret");
    }
}
