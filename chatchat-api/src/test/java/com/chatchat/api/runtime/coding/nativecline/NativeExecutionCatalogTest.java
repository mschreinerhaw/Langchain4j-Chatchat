package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.tool.ToolRegistry;
import com.chatchat.api.service.CapabilityAccessService;
import com.chatchat.chat.task.core.AgentTaskLatestEntity;
import com.chatchat.chat.task.core.AgentTaskLatestRepository;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.tool.ToolMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeExecutionCatalogTest {
    private final AgentTaskLatestRepository business = mock(AgentTaskLatestRepository.class);
    private final CapabilityAccessService policy = mock(CapabilityAccessService.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final NativeExecutionCatalog catalog = new NativeExecutionCatalog(
        registry, policy, null, null, null, new ObjectMapper(), null, business);

    private final KernelDataScope scope = new KernelDataScope("tenant", "user", "request", "session", "attempt", null, Map.of());
    private final byte[] frozenPlan = """
        {"authorizedTools":[{"name":"registered_catalog"},{"name":"unrelated_execution"}]}
        """.getBytes(StandardCharsets.UTF_8);

    @Test
    void freezesOnlyPublishedAndAuthorizedDiscoveryCapabilitiesForTheFormalAttempt() {
        when(business.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(task("tenant")));
        when(registry.getToolMetadata("registered_catalog")).thenReturn(ToolMetadata.builder()
            .description("Published catalog").userVisible(true).agentCompatible(true)
            .metadata(Map.of("mcpToolMeta", Map.of("authorizedAssetCatalog", true, "readOnly", true,
                "runtimeAction", "read_only"), "inputSchema", Map.of("type", "object"))).build());
        when(registry.getToolRevision("registered_catalog")).thenReturn(47L);
        when(policy.allowedRegisteredTool(new CapabilityAccessService.Scope("tenant", "user", "agent"),
            "registered_catalog")).thenReturn(true);
        assertEquals(Map.of("version", "authorized_catalog.v1", "businessTaskId", "business", "agentId", "agent",
            "tools", Map.of("registered_catalog", "47")), catalog.freeze(scope, frozenPlan));
    }

    @Test
    void rejectsAnotherTenantEvenWhenTheAttemptIdentifierMatches() {
        when(business.findByExecutionAttemptId("attempt")).thenReturn(Optional.of(task("another-tenant")));
        assertEquals(Map.of(), catalog.freeze(scope, frozenPlan));
    }

    @Test
    void onlyExplicitExecutionRequestsAndRequiredPublishedToolsNeedAnExecutableRelease() throws Exception {
        var json = new ObjectMapper();
        var optional = json.readTree("{\"mandatoryTools\":[\"registered_catalog\"]}");
        var explicit = json.readTree("{\"requiresPublishedTemplateExecution\":true}");
        var disclosureOnly = Map.<String, Object>of("tools", Map.of("registered_catalog", "47"));
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(optional, disclosureOnly));
        assertThrows(NativeExecutionCatalog.PublishedExecutionUnavailable.class,
            () -> catalog.requirePublishedExecution(explicit, disclosureOnly));

        String tool = "tpl_" + "1".repeat(32);
        var mandatory = json.createObjectNode();
        mandatory.putArray("mandatoryTools").add(tool);
        var permitted = Map.<String, Object>of("tools", Map.of(tool, "47"));
        assertThrows(NativeExecutionCatalog.PublishedExecutionUnavailable.class,
            () -> catalog.requirePublishedExecution(mandatory, permitted));
        when(registry.getToolMetadata(tool)).thenReturn(ToolMetadata.builder().userVisible(true)
            .agentCompatible(true).description("Template").metadata(Map.of("inputSchema", Map.of("type", "object"),
                "mcpToolMeta", Map.of("templateCapability", true, "schemaVersion", "template-capability.v1",
                    "reviewedTemplateRelease", "release-a"))).build());
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(explicit, permitted));
        assertDoesNotThrow(() -> catalog.requirePublishedExecution(mandatory, permitted));
    }

    @Test
    void requiresAReviewedReleaseFromPublisherMetadata() {
        var metadata = ToolMetadata.builder().userVisible(true).agentCompatible(true).description("Template")
            .metadata(Map.of("inputSchema", Map.of("type", "object"), "mcpToolMeta", Map.of(
                "templateCapability", true, "schemaVersion", "template-capability.v1", "reviewedTemplateRelease", "release-a"))).build();
        assertEquals("release-a", NativeExecutionCatalog.publicationId(metadata));
        metadata.setMetadata(Map.of("inputSchema", Map.of("type", "object"), "runtimeAction", "readonly"));
        assertEquals(null, NativeExecutionCatalog.publicationId(metadata));
    }

    @Test
    void validatesTypesConstraintsAndTrustedDefaultsBeforeTemporalDispatch() throws Exception {
        var json = new ObjectMapper();
        var schema = json.readTree("""
            {"type":"object","required":["limit","tenantId"],"properties":{
              "limit":{"type":"integer","maximum":10,"default":3},
              "tenantId":{"type":"string","const":"tenant"}}}
            """);
        assertEquals(true, NativeExecutionCatalog.validPublishedParameters(schema, json.readTree("{}"), scope, "agent"));
        assertEquals(false, NativeExecutionCatalog.validPublishedParameters(schema,
            json.readTree("{\"limit\":11}"), scope, "agent"));
        assertEquals(false, NativeExecutionCatalog.validPublishedParameters(schema,
            json.readTree("{\"limit\":\"3\"}"), scope, "agent"));
    }

    private AgentTaskLatestEntity task(String tenant) {
        var task = new AgentTaskLatestEntity();
        task.setTenantId(tenant);
        task.setUserId("user");
        task.setAgentId("agent");
        task.setTaskId("business");
        task.setExecutionAttemptId("attempt");
        task.setCanonicalState("PLANNING");
        return task;
    }
}
