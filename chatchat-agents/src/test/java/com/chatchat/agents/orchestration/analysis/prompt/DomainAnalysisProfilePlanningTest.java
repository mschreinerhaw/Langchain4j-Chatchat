package com.chatchat.agents.orchestration.analysis.prompt;

import com.chatchat.agents.runtime.governance.GovernanceIsolationScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.chatchat.agents.orchestration.analysis.prompt.AdaptiveBusinessAnalysisPromptSynthesizerTest.*;
import static org.assertj.core.api.Assertions.*;

class DomainAnalysisProfilePlanningTest {
    private final GovernanceIsolationScope tenant =
        GovernanceIsolationScope.runtime("tenant-a", "user", "run", "request", "conversation");

    @Test
    void authorizesTheTaskWithinItsTenantWithoutInjectingABusinessScaffold() {
        var input = dataset("input", Map.of("domainLabel", "Publisher-defined domain label"), 1);
        run("Explore the delivered observations.", List.of(input), tenant, (request, inputs) -> {
            assertThat(request.isolationScope()).isEqualTo(tenant);
            assertThat(request.query()).isEqualTo("Explore the delivered observations.");
            assertThat(inputs.get("input").analysisContext()).containsEntry("domainLabel", "Publisher-defined domain label");
            return result(inputs, "input");
        });
    }

    @Test
    void genericAndUnrecognizedSourceLabelsDoNotChangeTheNativeObjective() {
        for (String label : List.of("GENERIC", "UNRECOGNIZED")) {
            var input = dataset("input", Map.of("domainLabel", label), 1);
            run("Analyze the source.", List.of(input), tenant, (request, inputs) -> {
                assertThat(request.query()).isEqualTo("Analyze the source.");
                assertThat(inputs).containsOnlyKeys("input");
                return result(inputs, "input");
            });
        }
    }

    @Test
    void currentPublishedMetadataReachesTheBoundaryWithoutSubstitutingAReportTemplate() {
        for (int version : List.of(1, 2)) {
            var input = dataset("input", Map.of("publisherLabel", "Source revision " + version), version);
            run("Compare measurements.", List.of(input), tenant, (request, inputs) -> {
                assertThat(request.query()).isEqualTo("Compare measurements.");
                assertThat(inputs.get("input").analysisContext()).containsEntry("publisherLabel", "Source revision " + version);
                return result(inputs, "input");
            });
        }
    }

    @Test
    void sameNamedInputsAndQuestionsNeverCauseCrossTenantReuseOfData() {
        var anotherTenant = GovernanceIsolationScope.runtime("tenant-b", "user", "run", "request", "conversation");
        var left = dataset("input", Map.of("publisherLabel", "Tenant A"), 1);
        var right = dataset("input", Map.of("publisherLabel", "Tenant B"), 2);
        assertThat(left.handle().contentSha256()).isNotEqualTo(right.handle().contentSha256());
        run("Compare measurements.", List.of(left), tenant, (request, inputs) -> {
            assertThat(request.isolationScope()).isEqualTo(tenant);
            assertThat(inputs.get("input").handle().contentSha256()).isEqualTo(left.handle().contentSha256());
            return result(inputs, "input");
        });
        run("Compare measurements.", List.of(right), anotherTenant, (request, inputs) -> {
            assertThat(request.isolationScope()).isEqualTo(anotherTenant);
            assertThat(inputs.get("input").handle().contentSha256()).isEqualTo(right.handle().contentSha256());
            return result(inputs, "input");
        });
    }
}
