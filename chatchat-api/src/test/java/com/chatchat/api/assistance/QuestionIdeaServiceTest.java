package com.chatchat.api.assistance;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.CodingInvocationContext;
import com.chatchat.api.runtime.coding.nativecline.NativeCodingTasks;
import com.chatchat.common.kernel.KernelDataScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QuestionIdeaServiceTest {
    private final NativeCodingTasks tasks = mock(NativeCodingTasks.class);
    private final UserAssetService assets = mock(UserAssetService.class);
    private final UserAssetService.Owner owner = new UserAssetService.Owner("tenant", "viewer");

    @Test
    void deniesAnUnownedFileBeforeCreatingANativeTask() {
        when(assets.get(owner, "private-file")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> service(Runnable::run).generate(owner, null, Map.of(), List.of("private-file")))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(tasks);
    }

    @Test
    void readsTheVerifiedSuggestionArtifactFromTheAuthenticatedRun() {
        stubDelivery();
        assertThat(service(Runnable::run).generate(owner, "model", Map.of("draft", "Check sales"), List.of()))
            .containsExactly(new QuestionIdeaService.Idea("Check totals", "What is the total?"));
    }

    @Test
    void joinsMatchingRequestsAfterTheOriginalWaiterDisconnects() throws Exception {
        stubDelivery();
        var work = new LinkedBlockingQueue<Runnable>();
        var service = service(work::add);
        var originalContext = Map.<String, Object>of("draft", "Check sales", "agent", "Sales");
        var reorderedContext = new LinkedHashMap<String, Object>();
        reorderedContext.put("agent", "Sales");
        reorderedContext.put("draft", "Check sales");
        var first = new FutureTask<>(() -> service.generate(owner, null, originalContext, List.of()));
        var second = new FutureTask<>(() -> service.generate(owner, "model", reorderedContext, List.of()));
        var firstCaller = new Thread(first);
        var secondCaller = new Thread(second);
        firstCaller.start();
        try {
            Runnable generation = work.poll(5, TimeUnit.SECONDS);
            assertThat(generation).isNotNull();
            firstCaller.interrupt();
            assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(CancellationException.class);
            secondCaller.start();
            awaitCallerWaiting(secondCaller);
            assertThat(work).isEmpty();
            generation.run();
            assertThat(second.get(5, TimeUnit.SECONDS))
                .containsExactly(new QuestionIdeaService.Idea("Check totals", "What is the total?"));

            var refresh = new FutureTask<>(() -> service.generate(owner, "model", originalContext, List.of()));
            var refreshCaller = new Thread(refresh);
            refreshCaller.start();
            try {
                Runnable newGeneration = work.poll(5, TimeUnit.SECONDS);
                assertThat(newGeneration).isNotNull();
                newGeneration.run();
                assertThat(refresh.get(5, TimeUnit.SECONDS)).isEqualTo(second.get());
            } finally {
                refreshCaller.interrupt();
            }
            verify(tasks, times(2)).submit(any(), eq("ideas"), eq(List.of("context")), anyString(),
                eq("model"), eq(List.of("RESULT")), eq(Map.of()));
        } finally {
            firstCaller.interrupt();
            secondCaller.interrupt();
        }
    }

    @Test
    void identicalInputsFromDifferentTenantsDoNotShareAFlight() throws Exception {
        var work = new LinkedBlockingQueue<Runnable>();
        var service = service(work::add);
        var otherOwner = new UserAssetService.Owner("other-tenant", owner.user());
        var context = Map.<String, Object>of("draft", "Check sales");
        var first = new Thread(new FutureTask<>(() -> service.generate(owner, "model", context, List.of())));
        var second = new Thread(new FutureTask<>(() -> service.generate(otherOwner, "model", context, List.of())));
        first.start();
        try {
            Runnable firstGeneration = work.poll(5, TimeUnit.SECONDS);
            assertThat(firstGeneration).isNotNull();
            second.start();
            assertThat(work.poll(5, TimeUnit.SECONDS)).isNotNull().isNotSameAs(firstGeneration);
        } finally {
            first.interrupt();
            second.interrupt();
            service.shutdown();
        }
    }

    @Test
    void onlyTheAuthenticatedWaiterCanReadOpenCodeIdeaProgress() throws Exception {
        stubDelivery();
        when(tasks.usesOpenCode("model")).thenReturn(true);
        var work = new LinkedBlockingQueue<Runnable>();
        var service = service(work::add);
        String progressId = "progress-abcdef012345";
        var observed = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        when(tasks.await(any(), eq("native-ideas"), any(), any())).thenAnswer(call -> {
            java.util.function.Consumer<Map<String, Object>> progress = call.getArgument(3);
            progress.accept(Map.of("openCode", true, "eventKind", "CODING_TRACE", "payload",
                Map.of("normalizedType", "AGENT_PUBLIC_TEXT", "publicText", "Checking context")));
            observed.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            return tasks.await(call.getArgument(0), "native-ideas", call.getArgument(2));
        });
        var generation = new FutureTask<>(() -> service.generate(owner, "model", Map.of(), List.of(), progressId));
        var caller = new Thread(generation);
        caller.start();
        Thread worker = null;
        try {
            var job = work.poll(5, TimeUnit.SECONDS);
            assertThat(job).isNotNull();
            awaitCallerWaiting(caller);
            worker = new Thread(job);
            worker.start();
            assertThat(observed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(service.progress(owner, progressId).toString()).contains("Checking context");
            assertThat(service.progress(new UserAssetService.Owner("other-tenant", owner.user()), progressId)).isEmpty();
            assertThat(service.progress(new UserAssetService.Owner(owner.tenant(), "other-user"), progressId)).isEmpty();
            finish.countDown();
            assertThat(generation.get(5, TimeUnit.SECONDS)).hasSize(1);
            assertThat(service.progress(owner, progressId)).isEmpty();
        } finally {
            finish.countDown();
            caller.interrupt();
            if (worker != null) worker.join(5_000);
        }
    }

    private static void awaitCallerWaiting(Thread caller) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (caller.isAlive() && caller.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(caller.getState()).isEqualTo(Thread.State.WAITING);
    }

    private void stubDelivery() {
        when(tasks.resolveModel(null)).thenReturn("model");
        when(tasks.resolveModel("model")).thenReturn("model");
        byte[] result = "[{\"title\":\"Check totals\",\"prompt\":\"What is the total?\"}]".getBytes(StandardCharsets.UTF_8);
        when(tasks.taskIdentity(any(), eq("ideas"))).thenReturn("native-ideas");
        when(assets.store(eq(owner), eq(UserAssetService.Kind.CONTEXT), eq("native-ideas"), anyString(),
            eq("idea-context"), eq("idea-context.json"), eq("application/json"), any())).thenReturn(
                new UserAssetService.File("context", "CONTEXT", "idea-context.json", "application/json",
                    "hash", 15, "AVAILABLE", "native-ideas", "run", null, 0));
        when(tasks.submit(any(), eq("ideas"), eq(List.of("context")), anyString(), eq("model"),
            eq(List.of("RESULT")), eq(Map.of()))).thenAnswer(call -> {
                KernelDataScope scope = call.getArgument(0);
                assertThat(scope.userId()).isEqualTo("viewer");
                assertThat(scope.tenantId()).isEqualTo("tenant");
                return new NativeCodingTasks.Submitted("native-ideas", scope.runId(), null);
            });
        when(tasks.await(any(), eq("native-ideas"), any())).thenAnswer(call -> {
            KernelDataScope scope = call.getArgument(0);
            return Map.of("status", "COMPLETED", "artifacts", List.of(new UserAssetService.File("result", "ARTIFACT",
                "question-ideas.json", "application/json", UserAssetService.hash(result), result.length, "AVAILABLE",
                "native-ideas", scope.runId(), null, 0)));
        });
        when(assets.readTask(any(), eq("native-ideas"), eq("result"))).thenReturn(result);
    }

    @Test
    void failedNativeDeliveryReleasesTheKeyForRetry() {
        stubDelivery();
        when(tasks.await(any(), eq("native-ideas"), any())).thenReturn(Map.of("status", "FAILED"));
        var service = service(Runnable::run);
        var context = Map.<String, Object>of("draft", "Check sales");

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> service.generate(owner, "model", context, List.of()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        }
        verify(tasks, times(2)).submit(any(), eq("ideas"), eq(List.of("context")), anyString(),
            eq("model"), eq(List.of("RESULT")), eq(Map.of()));
    }

    @SuppressWarnings("unchecked")
    private QuestionIdeaService service(Executor executor) {
        ObjectProvider<NativeCodingTasks> nativeProvider = mock(ObjectProvider.class);
        ObjectProvider<CodingInvocationContext> identity = mock(ObjectProvider.class);
        when(nativeProvider.getIfAvailable()).thenReturn(tasks);
        when(identity.getIfAvailable()).thenReturn(new CodingInvocationContext());
        var worker = mock(ExecutorService.class);
        doAnswer(call -> {
            executor.execute(call.getArgument(0));
            return null;
        }).when(worker).execute(any());
        return new QuestionIdeaService(nativeProvider, identity, assets, new ObjectMapper(), worker);
    }
}
