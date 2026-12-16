package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NativeBusinessResourcesTest {
    @Test void validatesFullOutputAndTypedParametersBeforeReusingAPreview() throws Exception {
        var json = new ObjectMapper();
        var run = new com.chatchat.api.datascience.python.PythonExecutionEntity();
        run.setId("execution");
        run.setParametersJson("{\"qty\":1,\"tags\":[2,3]}");
        var args=json.readTree("{\"tags\":[2,3],\"qty\":1}");
        String preview="x".repeat(12000);
        run.setStdout(preview+"A");
        var receipt=json.createObjectNode().put("executionId","execution").put("status","SUCCEEDED")
            .put("output",preview).put("truncated",true).put("stdoutSha256",
                com.chatchat.api.assets.UserAssetService.hash(run.getStdout().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(NativeBusinessResources.matchesReceipt(json,receipt,run,args)).isTrue();
        assertThat(NativeBusinessResources.matchesReceipt(json,receipt.deepCopy().put("output","changed"),run,args)).isFalse();
        assertThat(NativeBusinessResources.matchesReceipt(json,receipt,run,json.readTree("{\"qty\":1,\"tags\":[3,2]}"))).isFalse();
        assertThat(NativeBusinessResources.matchesReceipt(json,receipt,run,json.readTree("{\"qty\":\"1\",\"tags\":[2,3]}"))).isFalse();
        run.setStdout(preview+"B");
        assertThat(NativeBusinessResources.matchesReceipt(json,receipt,run,args)).isFalse();
    }
    @Test void requiresLiveTenantSubjectAndExactEnabledBinding() {
        var json=new ObjectMapper();
        var scope=new KernelDataScope("tenant","actor",null,null,"run",null,Map.of());
        var def=json.createObjectNode().put("domainCode","example").put("roleId","role").put("subjectType","USER");
        var row=def.deepCopy().put("parentToolName","python_analysis_query")
            .put("tenantId","tenant").put("userId","actor").put("enabled",true);
        row.putArray("templateKeys").add("python_runtime:program");
        var rows=json.createArrayNode().add(row);
        assertThat(NativeBusinessResources.binding(rows,scope,def,"python_runtime:program")).isSameAs(row);
        assertThat(NativeBusinessResources.binding(rows,scope,def,"python_runtime:other").isMissingNode()).isTrue();
        for (String key:List.of("tenantId","userId","subjectType","roleId","domainCode","parentToolName","enabled")) {
            var changed=row.deepCopy().put(key,"other");
            assertThat(NativeBusinessResources.binding(json.createArrayNode().add(changed),scope,def,
                "python_runtime:program").isMissingNode()).as(key).isTrue();
        }
    }

    @Test void doesNotInferAccessFromAgentName() {
        assertThat(NativeBusinessResources.tools(Map.of("agentId","python_programs"))).isEmpty();
        assertThat(NativeBusinessResources.tools(Map.of("resources",Map.of("business_agents:analyst","pin"))))
            .containsExactly("business_agents");
    }
}
