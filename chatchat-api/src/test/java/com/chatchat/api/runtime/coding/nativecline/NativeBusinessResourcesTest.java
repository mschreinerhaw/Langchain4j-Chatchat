package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NativeBusinessResourcesTest {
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
