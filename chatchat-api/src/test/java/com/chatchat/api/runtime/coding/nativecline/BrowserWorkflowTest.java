package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BrowserWorkflowTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void browserScriptAccessCannotBeUsedForReportsOrUnboundFiles() {
        for (String source : List.of("browser-export:selection","browser-export:download","coding-node:report","browser-export:other")) {
            for (String name : List.of("query.sql","report.html","../bad.txt","a.json")) {
                var file=new com.chatchat.api.assets.UserAssetService.File("id","ARTIFACT",name,"text/plain",
                    "hash",1024,"AVAILABLE","task","run",source,1L);
                assertEquals(name.equals("query.sql") && (source.endsWith(":selection") || source.endsWith(":download")),
                    NativeCodingTasks.validBrowserScript(file));
            }
        }
        var unbound=new com.chatchat.api.assets.UserAssetService.File("id","ARTIFACT","query.sql","text/plain",
            "hash",1024,"AVAILABLE",null,null,"browser-export:selection",1L);
        assertFalse(NativeCodingTasks.validBrowserScript(unbound));
    }

    @Test void browserHintsAreScopedToTheSelectedSystemAndDoNotRetryDenials() {
        for(String status:List.of("OPEN_REQUIRED","LOGIN_REQUIRED","BROWSER_ACCESS_DECLINED","HUMAN_REQUIRED","OK")){
            Map<String,Object> result=new HashMap<>(Map.of("status",status));
            TemplateWorkflowMcp.browserSessionHints(result,"current");
            if(!Set.of("OPEN_REQUIRED","LOGIN_REQUIRED").contains(status)){
                assertFalse(result.containsKey("nextCall"));
                continue;
            }
            var next=json.valueToTree(result.get("nextCall"));
            assertEquals("current",next.path("templateId").asText());
            assertEquals(status.equals("OPEN_REQUIRED")?"open":"login",next.at("/parameters/action").asText());
            TemplateWorkflowMcp.validateBrowser(next.path("parameters"));
        }
    }

    @Test void flatBrowserRefsAreAcceptedWithoutOverridingExplicitOrProtectedInputs() {
        var click = TemplateWorkflowMcp.browserParameters(json.valueToTree(Map.of("action","click","ref","e22")));
        assertEquals("e22",click.at("/input/ref").asText());
        TemplateWorkflowMcp.validateBrowser(click);
        for (var args : List.of(Map.of("action","click","ref","e22","input",Map.of("ref","e23")),
                Map.of("action","login","username","x"), Map.of("action","export_text","fileName","a.sql"))) {
            assertThrows(IllegalArgumentException.class, () -> TemplateWorkflowMcp.validateBrowser(
                TemplateWorkflowMcp.browserParameters(json.valueToTree(args))));
        }
    }

    @Test void sessionIdentityAndSecretsAreNeverModelArguments() {
        for (var field : List.of("task", "template", "asset", "username", "password", "url")) {
            assertThrows(IllegalArgumentException.class, () -> TemplateWorkflowMcp.validateBrowser(
                json.valueToTree(Map.of("action","login", field,"untrusted"))));
            assertThrows(IllegalArgumentException.class, () -> TemplateWorkflowMcp.validateBrowser(
                json.valueToTree(Map.of("action","login", "input",Map.of(field,"untrusted")))));
        }
        for (String action : List.of("download","answer","captcha","evaluate","submit","execute"))
            assertThrows(IllegalArgumentException.class, () -> TemplateWorkflowMcp.validateBrowser(
                json.valueToTree(Map.of("action",action))));
    }

    @Test void scriptNamesCannotSelectPathsOrActiveContent() {
        String id=UUID.randomUUID().toString();
        for (String name : List.of("../bad.sql","a/b.sql","a.html","a.sql.exe"))
            assertThrows(IllegalArgumentException.class, () -> TemplateWorkflowMcp.validateBrowser(
                json.valueToTree(Map.of("action","export_text","input",Map.of("id",id,"fileName",name)))));
        TemplateWorkflowMcp.validateBrowser(json.valueToTree(Map.of("action","export_text",
            "input",Map.of("id",id,"fileName","查询.sql"))));
    }

    @Test void scopeRequiresLiveReadOnlyAsset() {
        for (String level : List.of("read","write")) {
            var entry=new TemplateWorkflowDirectory.Entry("id","asset","target","query","executor",1L,
                "business-template-workflow.v1",json.valueToTree(Map.of("templateKey","business_system:template","operationLevel",level)));
            if ("read".equals(level)) assertEquals("mcp:business_system:execute:query@tenant=tenant;domain=target;level=read",
                TemplateWorkflowMcp.executionScope(entry,"tenant").get("scopeExpression"));
            else assertThrows(SecurityException.class, () -> TemplateWorkflowMcp.executionScope(entry,"tenant"));
        }
    }
}
