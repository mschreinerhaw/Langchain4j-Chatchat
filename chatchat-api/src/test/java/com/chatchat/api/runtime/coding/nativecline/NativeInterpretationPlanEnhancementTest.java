package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NativeInterpretationPlanEnhancementTest {
    @Test
    void wrapsFrozenJsonOnlyAtStructuralBoundaries() throws Exception {
        var mapper = new ObjectMapper();
        var context = mapper.createObjectNode();
        context.put("systemPrompt", "规划文本 contains { [, :, \"quoted\" and \\ }. ".repeat(25));
        var tools = context.putArray("tools");
        for (int i = 0; i < 80; i++) {
            tools.addObject().put("name", "capability_" + i).put("description", "Use only authorized records.");
        }

        String packed = NativeInterpretationPlanEnhancement.readableContext(context.toString());

        assertThat(mapper.readTree(packed)).isEqualTo(context);
        assertThat(packed.lines().count()).isBetween(2L, 10L);
        assertThat(packed.lines().mapToInt(String::length).max().orElseThrow()).isLessThan(2000);
    }
}
