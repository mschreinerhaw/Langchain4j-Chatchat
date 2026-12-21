package com.chatchat.chat.interaction.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified request model for enterprise interaction orchestration.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InteractionRequest {
    // Server-side selection for this turn only. Never accept or persist client-supplied refs.
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient java.util.List<String> sessionArtifactRefs;


    private String conversationId;
    private String requestSource;
    private com.chatchat.agents.runtime.stage.AgentStageReview.CollaborationMode collaborationMode;
    private String tenantId;
    private String userId;
    private String mode;
    private String query;
    private String systemPrompt;
    private String modelName;
    private String skillId;
    private String toolName;

    @Builder.Default
    private Map<String, Object> toolInput = new HashMap<>();

    @Builder.Default
    private List<String> availableTools = new ArrayList<>();

    @Builder.Default
    private List<String> imageAnalysisIds = new ArrayList<>();

    private Integer maxResults;
    private Integer historyWindow;
    private Boolean stream;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.Instant analysisDeadline;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.function.Consumer<com.chatchat.chat.interaction.service.TaskRouter.Route> routeObserver;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.function.Consumer<Map<String,String>> modelProgressObserver;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.function.Consumer<Map<String,Object>> nativeProgressObserver;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private Runnable nativeDialogCommitted;
}
