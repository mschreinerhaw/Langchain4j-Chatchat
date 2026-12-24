package com.chatchat.chat.interaction.service.handler;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.interaction.service.DirectAnswerWorkflow;
import com.chatchat.chat.interaction.service.DirectModelGateway;
import com.chatchat.chat.interaction.service.TaskRouter;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LlmChatModeHandlerTest {
    @Test void persistedMetadataRequestsAvoidCodingWhileOrdinaryQuestionsKeepTheirExistingRoute(){
        var direct=mock(DirectAnswerWorkflow.class);var metadata=mock(com.chatchat.chat.interaction.service.SqlMetadataAnswerPort.class);
        var handler=new LlmChatModeHandler(direct);handler.setSqlMetadata(metadata);
        var request=request("chosen");when(metadata.supports(request)).thenReturn(true);
        when(metadata.answer(request,context)).thenReturn(InteractionResponse.builder().answer("Metadata answer").build());
        assertThat(handler.handle(request,context).getAnswer()).isEqualTo("Metadata answer");verifyNoInteractions(direct);
        when(metadata.supports(request)).thenReturn(false);when(direct.route(any(),any(),isNull())).thenReturn(directReply("Gateway answer", Map.of()));
        assertThat(handler.handle(request,context).getAnswer()).isEqualTo("Gateway answer");
    }
    private final DirectAnswerWorkflow direct = mock(DirectAnswerWorkflow.class);
    private final LlmChatModeHandler handler = new LlmChatModeHandler(direct);
    private final InteractionContext context = InteractionContext.builder().history(List.of()).build();
    @Test void currentVisualUploadUsesAuthorizedAnalysisWithoutClassification() {
        var req=request("chosen");
        req.setToolInput(Map.of("__userAssetIds",java.util.List.of("file-1"),"reportMode","visual"));
        when(direct.analyzeFiles(eq(req),eq(context),isNull(),any())).thenReturn(
            InteractionResponse.builder().answer("ok").metadata(Map.of()).build());
        var response=handler.handle(req,context);
        assertThat(response.getAnswer()).isEqualTo("ok");
        verify(direct,never()).route(any(),any(),any());
        assertThat(response.getMetadata()).containsEntry("turnAttachmentIds",java.util.List.of("file-1"));
        req.setToolInput(Map.of("__userAssetIds",java.util.List.of("file-1"),"reportMode","visual","webSearch",true));
        assertThat(LlmChatModeHandler.currentFileReport(req,context)).isFalse();
        req.setToolInput(Map.of("__userAssetIds",java.util.List.of("file-1")));
        assertThat(LlmChatModeHandler.currentFileReport(req,context)).isFalse();
    }

    private InteractionRequest request(String model) {
        return InteractionRequest.builder().modelName(model).query("Generate SQL")
            .systemPrompt("Return sql-studio.output.v1 JSON").build();
    }
    @Test void engineeringTextContractAndSelectedModelReachTheGateway() {
        when(direct.route(any(),any(),isNull())).thenAnswer(call -> {
            assertThat(call.<InteractionRequest>getArgument(0).getModelName()).isEqualTo("chosen");
            assertThat(call.<InteractionRequest>getArgument(0).getSystemPrompt()).contains("sql-studio.output.v1");
            return directReply("{\"files\":[]}", Map.of("modelReceipt", "receipt"));
        });
        var response = handler.handle(request("chosen"),context);
        assertThat(response.getAnswer()).isEqualTo("{\"files\":[]}");
        assertThat(response.getMetadata()).containsEntry("modelReceipt","receipt");
    }
    @Test void blankModelRemainsAnExplicitRequestForTheConfiguredDefault() {
        when(direct.route(any(),any(),isNull())).thenAnswer(call -> {
            assertThat(call.<InteractionRequest>getArgument(0).getModelName()).isEmpty();
            return directReply("answer", Map.of());
        });
        assertThat(handler.handle(request(""),context).getAnswer()).isEqualTo("answer");
    }
    @Test void cancellationPreventsDeliveryAndRejectsLateResponses() {
        var cancelled = new AtomicBoolean(true);
        var request = request(""); request.setToolInput(Map.of("__agentCancellation",(BooleanSupplier)cancelled::get));
        assertThatThrownBy(() -> handler.handle(request,context)).isInstanceOf(CancellationException.class);
        verifyNoInteractions(direct);
        cancelled.set(false);
        when(direct.route(any(),any(),isNull())).thenAnswer(call -> {
            cancelled.set(true); return directReply("late", Map.of());
        });
        assertThatThrownBy(() -> handler.handle(request,context)).isInstanceOf(CancellationException.class);
    }
    private static DirectModelGateway.Reply directReply(String answer, Map<String,Object> metadata) {
        return new DirectModelGateway.Reply(TaskRouter.direct(),
            InteractionResponse.builder().answer(answer).metadata(metadata).build(), Map.of());
    }
}
