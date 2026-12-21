package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import java.util.Map;
import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import com.chatchat.chat.skills.catalog.SkillCatalogService;
import com.chatchat.enterprise.service.EnterpriseAdminService;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionArtifactCatalogTest {
    @Test void disabledAgentOrRevokedAccessBlocksDiscoveryAndMountBeforeLookup() {
        var access = mock(EnterpriseAdminService.class);
        var skills = mock(SkillCatalogService.class);
        var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var catalog = new NativeSessionArtifactCatalog(jdbc, new com.fasterxml.jackson.databind.ObjectMapper(),
            access, skills, null, null, null, null);
        var skill = mock(SkillDefinition.class);
        when(skill.id()).thenReturn("agent");
        var request = new InteractionRequest();
        request.setUserId("user");
        var context = InteractionContext.builder().conversationId("session").requestId("turn").build();
        assertTrue(catalog.list(request,context,skill).isEmpty());
        when(skills.isPublished("agent")).thenReturn(true);
        when(access.canAccessAgent("user","agent")).thenReturn(false);
        assertThrows(SecurityException.class, () -> catalog.resolve(request,context,skill,java.util.List.of("ref")));
        verify(access).canAccessAgent("user","agent");
        verifyNoInteractions(jdbc);
    }

    @Test void selectionIsNotDeserializable() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var request = json.readValue("{\"sessionArtifactRefs\":[\"forged\"]}",InteractionRequest.class);
        assertNull(request.getSessionArtifactRefs());
        request.setSessionArtifactRefs(java.util.List.of("private"));
        assertFalse(json.writeValueAsString(request).contains("sessionArtifactRefs"));
    }

    @Test void completionNeedsConfirmedDelivery() {
        assertTrue(IndependentNativeCoding.committed(Map.of("status","COMPLETED","fileDeliveryCompleted",true)));
        assertTrue(IndependentNativeCoding.committed(Map.of("status","COMPLETED","consoleDeliveryCompleted",true)));
        assertFalse(IndependentNativeCoding.committed(Map.of("status","COMPLETED")));
        assertFalse(IndependentNativeCoding.committed(Map.of("status","PARTIAL","fileDeliveryCompleted",true)));
        for (String flag : java.util.List.of("reconciliationRequired","cancellationRequested"))
            assertFalse(IndependentNativeCoding.committed(Map.of("status","COMPLETED","fileDeliveryCompleted",true,flag,true)));
    }

    @Test void restrictToBoundedSealedOutputsWithinRun() {
        var file = file("summary.csv", 200, "coding-node:v1:output/summary.csv");
        assertTrue(NativeSessionArtifactCatalog.eligibleFile("run","task",file));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("other","task",file));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","other",file));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file("summary.csv",200,"partial")));
        for (String name : java.util.List.of("../summary.csv","program.py","debug.log"))
            assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file(name,200,"coding-node:v1:"+name)));
        assertFalse(NativeSessionArtifactCatalog.eligibleFile("run","task",file("large.csv",5000000,"coding-node:v1:large.csv")));
    }

    private UserAssetService.File file(String name, long bytes, String source) {
        return new UserAssetService.File("a".repeat(64),"ARTIFACT",name,"text/plain","b".repeat(64),bytes,
            "AVAILABLE","task","run",source,10L);
    }
}
