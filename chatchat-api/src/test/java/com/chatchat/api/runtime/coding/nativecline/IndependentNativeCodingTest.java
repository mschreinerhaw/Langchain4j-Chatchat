package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.runtime.coding.analysis.CodingReasoningPolicy;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.common.runtime.coding.AnalysisExecutionDeadline;
import com.chatchat.common.runtime.coding.CodingReasoning;
import com.chatchat.common.runtime.coding.ReportPresentation;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndependentNativeCodingTest {
    private final NativeCodingTasks tasks = mock(NativeCodingTasks.class);
    private final CodingReasoningPolicy policy = mock(CodingReasoningPolicy.class);
    private final IndependentNativeCoding route = new IndependentNativeCoding(tasks, null, null, policy);

    @Test void carriesOnlyValidatedCodingPreferencesAndDeadline() {
        when(tasks.usesOpenCode("selected")).thenReturn(true);
        var frozen = Map.of("requested","off");
        when(policy.freeze("off","selected",1,0)).thenReturn(frozen);
        var deadline = Instant.now().plusSeconds(90);
        var request = InteractionRequest.builder().analysisDeadline(deadline).toolInput(Map.of(
            CodingReasoning.REQUEST_KEY,"off","reportMode","visual",
            "reportPresentation",Map.of("chartOutputMode","HTML_JS"),"toolPermissions","extra")).build();
        var settings = route.preferences(request,"selected",1);
        assertEquals(frozen,settings.get(CodingReasoning.CONTEXT_KEY));
        assertEquals(deadline,settings.get(AnalysisExecutionDeadline.ATTRIBUTE));
        assertEquals("visual",settings.get("reportMode"));
        assertEquals(ReportPresentation.OutputMode.HTML_JS,ReportPresentation.outputMode(settings));
        assertFalse(settings.containsKey("toolPermissions"));
        assertEquals(Map.of(AnalysisExecutionDeadline.ATTRIBUTE,deadline),route.preferences(request,"legacy",1));
    }

    @Test void onlySmallFlatVisualTablesUseSingleQueryGuidance() {
        var settings = Map.<String,Object>of("reportMode","visual","reportPresentation",Map.of("chartOutputMode","HTML_JS"));
        assertTrue(route.smallTable(settings,"data.CSV",182));
        assertTrue(route.smallTable(settings,"data.tsv",131072));
        assertFalse(route.smallTable(settings,"data.tsv",131073));
        assertFalse(route.smallTable(settings,"data.xlsx",182));
        assertFalse(route.smallTable(Map.of(),"data.csv",182));
    }

    @Test void preservesDefaultsAndRejectsInvalidModes() {
        when(tasks.usesOpenCode("selected")).thenReturn(true);
        var request = InteractionRequest.builder().build();
        assertTrue(route.preferences(request,"selected",0).isEmpty());
        request.setToolInput(Map.of("reportMode","visual","reportPresentation",Map.of("renderer","composable")));
        assertTrue(route.preferences(request,"selected",0).isEmpty());
        request.setToolInput(Map.of("reportMode","visual","reportPresentation",Map.of("chartOutputMode","invalid")));
        assertThrows(IllegalArgumentException.class,()->route.preferences(request,"selected",0));
        request.setToolInput(Map.of(CodingReasoning.REQUEST_KEY,"invalid"));
        assertThrows(IllegalArgumentException.class,()->route.preferences(request,"selected",0));
        verifyNoInteractions(policy);
    }
}
