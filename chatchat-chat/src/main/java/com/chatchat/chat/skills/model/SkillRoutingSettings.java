package com.chatchat.chat.skills.model;

/**
 * Strategy settings used by one skill during tool routing.
 */
@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
public record SkillRoutingSettings(
    Boolean smartSelectionEnabled,
    Boolean limitParallelCalls,
    Integer maxParallelCalls,
    Integer maxRelevantMcpTools
) {
}
