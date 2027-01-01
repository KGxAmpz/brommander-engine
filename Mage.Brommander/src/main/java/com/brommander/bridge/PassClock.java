package com.brommander.bridge;

import com.google.gson.JsonObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Shared countdown before a step-ending pass resolves (4 s by default).
 *
 * <p>When every other seat has already passed in the current priority round
 * and nothing is on the stack, a client's auto-pass would end the step. Instead
 * of answering immediately the client sends {@code pass_intent}; the bridge
 * holds that pass for a beat (4 s by default, see
 * {@code BROMMANDER_PASS_CLOCK_MS}), broadcasts {@code pass_timer} countdown
 * frames to every seat and spectator, and answers the pass itself when the
 * clock runs out ("fired"). Any seat may "hold": the countdown is cancelled
 * ("cancelled", heldBy) and the held pass is never answered - the query stays
 * pending at the engine and the held seat's prompt comes back while its
 * client stops auto-passing for the step, giving people a chance to act before
 * the phase slips by.</p>
 *
 * <p>Any real answer, a new query, a pass-ahead action, a concede, game over or
 * disconnect cancels the countdown.</p>
 *
 * <p><b>Locking:</b> the clock monitor ({@link #lock}) only guards the timer
 * fields. {@link Hooks#hasQuery} and {@link Hooks#deliverPass} touch the
 * session's query lock, so they are <i>never</i> called while {@link #lock} is
 * held (the old lock order - clock monitor then query lock, against
 * query lock then clock monitor in the answer path - deadlocked a live pod
 * when the auto-pass fired at the same moment a player answered).
 * {@link Hooks#broadcast} must only enqueue/send frames and must not call back
 * into the clock or the session's query lock.</p>
 */
final class PassClock {

    interface Hooks {
        /** Broadcast one pass_timer message to every seat and spectator. */
        void broadcast(JsonObject msg);

        /** Deliver the held pass (boolean false) for seat/queryId, consuming the query. */
        void deliverPass(int seat, String queryId);

        /** True while seat is really waiting on queryId. Caller holds no clock lock. */
        boolean hasQuery(int seat, String queryId);
    }

    static final long DEFAULT_MS = 4000L;
    /** Package-private override so the self-test does not wait the full 4 s. */
    static volatile Long testOverrideMs = null;
    /** Package-private wall-clock override for deterministic snapshot checks (null = real clock). */
    static volatile Long testNowMs = null;
    static final String PHASE_RUNNING = "running";
    static final String PHASE_FIRED = "fired";
    static final String PHASE_CANCELLED = "cancelled";

    /** BROMMANDER_PASS_CLOCK_MS overrides the duration (automated runs only). */
    static long configuredMs() {
        Long test = testOverrideMs;
        if (test != null && test >= 0) {
            return test;
        }
        String env = System.getenv("BROMMANDER_PASS_CLOCK_MS");
        if (env != null && !env.trim().isEmpty()) {
            try {
                long v = Long.parseLong(env.trim());
                if (v >= 0 && v <= 60000) {
                    return v;
                }
            } catch (Exception ignore) {
            }
        }
        return DEFAULT_MS;
    }

    private final Hooks hooks;
    private final Object lock = new Object();

    private static long nowMs() {
        Long test = testNowMs;
        return test != null ? test : System.currentTimeMillis();
    }
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "brommander-pass-clock");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> future;
    private String queryId;
    private int seat = -1;
    private long durationMs;
    private long startedAtMs;
    private boolean fired;

    PassClock(Hooks hooks) {
        this.hooks = hooks;
    }

    boolean isArmed() {
        synchronized (lock) {
            return queryId != null;
        }
    }

    String armedQueryId() {
        synchronized (lock) {
            return queryId;
        }
    }

    int armedSeat() {
        synchronized (lock) {
            return seat;
        }
    }

    /** Current countdown message (for reconnecting seats), or null when idle. */
    JsonObject snapshot() {
        synchronized (lock) {
            if (queryId == null) {
                return null;
            }
            long elapsed = Math.max(0L, nowMs() - startedAtMs);
            return runningMessage(seat, queryId, durationMs, Math.max(0L, durationMs - elapsed));
        }
    }

    /** Arms the countdown for one seat's pending pass. Idempotent for the same query. */
    boolean arm(int pSeat, String pQueryId) {
        if (pQueryId == null || pQueryId.isEmpty()) {
            return false;
        }
        // Query-lock hook: called with no clock lock held.
        if (!hooks.hasQuery(pSeat, pQueryId)) {
            return false;
        }
        boolean deliverNow = false;
        long dur;
        synchronized (lock) {
            if (queryId != null) {
                if (pQueryId.equals(queryId) && seat == pSeat) {
                    return true;
                }
                clearAndBroadcastLocked("replaced", -1);
            }
            dur = configuredMs();
            durationMs = dur;
            startedAtMs = nowMs();
            fired = false;
            if (dur <= 0) {
                // Clock disabled (BROMMANDER_PASS_CLOCK_MS=0): pass right away.
                fired = true;
                JsonObject msg = base(PHASE_FIRED, pSeat, pQueryId);
                msg.addProperty("durationMs", 0);
                msg.addProperty("remainingMs", 0);
                hooks.broadcast(msg);
                deliverNow = true;
            } else {
                seat = pSeat;
                queryId = pQueryId;
                hooks.broadcast(runningMessage(pSeat, pQueryId, dur, dur));
                final int fSeat = pSeat;
                final String fQuery = pQueryId;
                future = exec.schedule(() -> onTimer(fSeat, fQuery), dur, TimeUnit.MILLISECONDS);
            }
        }
        if (deliverNow) {
            // Query-lock hook: never under the clock lock.
            hooks.deliverPass(pSeat, pQueryId);
        }
        return true;
    }

    /**
     * Cancels the countdown on behalf of actorSeat (any seated player may
     * hold, not only the one whose pass is held). The held pass is never
     * answered: the query stays pending at the engine and the held seat's
     * prompt comes back so they can act or pass by hand.
     */
    boolean hold(int actorSeat) {
        int heldSeat;
        String q;
        synchronized (lock) {
            if (queryId == null) {
                return false;
            }
            heldSeat = seat;
            q = queryId;
        }
        // Query-lock hook: called with no clock lock held.
        boolean present = hooks.hasQuery(heldSeat, q);
        synchronized (lock) {
            if (queryId == null || !q.equals(queryId) || seat != heldSeat) {
                return false;
            }
            if (!present) {
                clearAndBroadcastLocked("stale", actorSeat);
                return false;
            }
            clearTimer();
            queryId = null;
            seat = -1;
            JsonObject msg = base(PHASE_CANCELLED, heldSeat, q);
            msg.addProperty("reason", "hold");
            msg.addProperty("heldBy", actorSeat);
            hooks.broadcast(msg);
            return true;
        }
    }

    /** Cancels the countdown because the query was answered, replaced, etc. */
    void cancel(String reason) {
        synchronized (lock) {
            if (queryId == null || fired) {
                return;
            }
            clearAndBroadcastLocked(reason, -1);
        }
    }

    void shutdown() {
        synchronized (lock) {
            if (queryId != null && !fired) {
                clearAndBroadcastLocked("shutdown", -1);
            }
        }
        try {
            exec.shutdownNow();
        } catch (Throwable ignore) {
        }
    }

    private void onTimer(int fSeat, String fQuery) {
        synchronized (lock) {
            if (queryId == null || fired || seat != fSeat || !fQuery.equals(queryId)) {
                return;
            }
        }
        // Query-lock hook: called with no clock lock held.
        boolean present = hooks.hasQuery(fSeat, fQuery);
        synchronized (lock) {
            if (queryId == null || fired || seat != fSeat || !fQuery.equals(queryId)) {
                return;
            }
            if (!present) {
                clearAndBroadcastLocked("stale", -1);
                return;
            }
            clearTimer();
            queryId = null;
            seat = -1;
            fired = true;
            JsonObject msg = base(PHASE_FIRED, fSeat, fQuery);
            msg.addProperty("durationMs", durationMs);
            msg.addProperty("remainingMs", 0);
            hooks.broadcast(msg);
        }
        // Query-lock hook: deliver outside the clock lock. The query may have
        // been answered in the meantime; deliverClockPass re-checks ownership.
        hooks.deliverPass(fSeat, fQuery);
    }

    private void clearTimer() {
        if (future != null) {
            future.cancel(false);
            future = null;
        }
    }

    /** Caller holds {@link #lock}. Broadcasts one cancelled frame. */
    private void clearAndBroadcastLocked(String reason, int actorSeat) {
        int heldSeat = seat;
        String q = queryId;
        clearTimer();
        queryId = null;
        seat = -1;
        JsonObject msg = base(PHASE_CANCELLED, heldSeat, q);
        msg.addProperty("reason", reason == null ? "" : reason);
        if (actorSeat >= 0) {
            msg.addProperty("heldBy", actorSeat);
        }
        hooks.broadcast(msg);
    }

    private static JsonObject runningMessage(int seat, String queryId, long durationMs, long remainingMs) {
        JsonObject msg = base(PHASE_RUNNING, seat, queryId);
        msg.addProperty("durationMs", durationMs);
        msg.addProperty("remainingMs", remainingMs);
        return msg;
    }

    private static JsonObject base(String phase, int seat, String queryId) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "pass_timer");
        msg.addProperty("phase", phase);
        msg.addProperty("seat", seat);
        msg.addProperty("queryId", queryId != null ? queryId : "");
        return msg;
    }
}
