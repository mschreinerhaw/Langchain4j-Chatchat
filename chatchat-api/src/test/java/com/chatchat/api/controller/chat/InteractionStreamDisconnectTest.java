package com.chatchat.api.controller.chat;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class InteractionStreamDisconnectTest {
    @Test
    void transportFailureStopsDeliveryAfterDurableAdmission() throws IOException {
        var emitter=mock(SseEmitter.class);
        var event=SseEmitter.event().name("activity").data("test");
        doThrow(new IOException("Connection closed")).when(emitter).send(event);
        var disconnected=new AtomicBoolean();
        var admitted=new AtomicBoolean(true);

        assertThat(InteractionController.sendWhileConnected(emitter,event,disconnected,admitted)).isFalse();
        assertThat(disconnected).isTrue();
        assertThat(InteractionController.sendWhileConnected(emitter,event,disconnected,admitted)).isFalse();
        verify(emitter,times(1)).send(event);
    }

    @Test
    void disconnectBeforeDurableAdmissionCancelsSynchronousExecution() {
        var emitter=mock(SseEmitter.class);
        var event=SseEmitter.event().name("activity").data("test");
        assertThatThrownBy(()->InteractionController.sendWhileConnected(
            emitter,event,new AtomicBoolean(true),new AtomicBoolean(false)))
            .isInstanceOf(CancellationException.class);
    }
}
