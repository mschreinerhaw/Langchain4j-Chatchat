package com.chatchat.agents.runtime.stage;

import com.chatchat.common.kernel.KernelViolationException;
import java.util.function.Function;
import java.util.function.Supplier;

/** Request-scoped checkpoint and review used by interactive database tasks. */
public final class AgentStageReview {
    private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();
    public static final String WAITING = "WAIT_STAGE_REVIEW";

    private AgentStageReview() {}

    public enum Stage { UNDERSTAND, PLAN, EXPLORE, ANALYZE, DELIVER }

    public interface Session {
        <T> T checkpoint(Stage stage, Class<T> type, Supplier<T> work, Function<T, String> presentation);

        default void publish(Stage stage, String milestone, String text) {}

        default void publishQueryResult(String milestone, StageQueryResult result) {}
    }

    public static Session current() {
        return CURRENT.get();
    }

    public static void publish(Session session, Stage stage, String milestone, String text) {
        if (session != null && text != null && !text.isBlank()) session.publish(stage, milestone, text);
    }

    public static <T> T withSession(Session session, Supplier<T> work) {
        Session previous = CURRENT.get();
        if (session == null) return work.get();
        CURRENT.set(session);
        try {
            return work.get();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static <T> T checkpoint(Session session, Stage stage, Class<T> type, Supplier<T> work,
                                   Function<T, String> presentation) {
        return session == null ? work.get() : session.checkpoint(stage, type, work, presentation);
    }

    public static final class Pending extends KernelViolationException {
        public Pending() {
            super(WAITING, "Waiting for interactive workflow stage review");
        }
    }
}
