package com.brommander.bridge;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Focused self-test for the shared 4 s pass clock (PassClock).
 *
 * <p>Runs without an XMage game: the clock is driven through fake hooks that
 * record broadcasts and delivered passes, and assert the protocol contract the
 * Godot client depends on - arm -> running -> fired (deliver once), hold ->
 * cancelled (never deliver, query stays pending), stale intents ignored,
 * answered/new-query cancels stop the timer, and snapshots for reconnects.</p>
 */
public final class PassClockTest {

    private static int checks = 0;
    private static int failed = 0;

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
        }
        System.out.println((ok ? "  ok   " : "  FAIL ") + label);
    }

    private static final class FakeHooks implements PassClock.Hooks {
        final List<JsonObject> messages = Collections.synchronizedList(new ArrayList<>());
        final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
        final Set<String> pending = Collections.synchronizedSet(new HashSet<>());

        @Override
        public void broadcast(JsonObject msg) {
            messages.add(msg);
        }

        @Override
        public void deliverPass(int seat, String queryId) {
            if (pending.remove(queryId)) {
                delivered.add(seat + ":" + queryId);
            }
        }

        @Override
        public boolean hasQuery(int seat, String queryId) {
            return pending.contains(queryId);
        }

        List<JsonObject> ofPhase(String phase) {
            List<JsonObject> out = new ArrayList<>();
            synchronized (messages) {
                for (JsonObject m : messages) {
                    if (phase.equals(m.get("phase").getAsString())) {
                        out.add(m);
                    }
                }
            }
            return out;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    public static void main(String[] args) {
        System.out.println("PassClockTest");
        check(PassClock.DEFAULT_MS == 4000L, "default pass clock is 4000 ms");
        check(PassClock.configuredMs() == 4000L || System.getenv("BROMMANDER_PASS_CLOCK_MS") != null,
                "configuredMs() reports 4000 ms unless BROMMANDER_PASS_CLOCK_MS overrides it");
        // Speed up the timer scenarios; the production default stays 4000 ms.
        PassClock.testOverrideMs = 400L;
        final long dur = PassClock.configuredMs();

        // --- 1) stale intents are refused ------------------------------------
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            check(!c.arm(0, "q-none"), "arm refused when the seat has no pending query");
            check(!c.arm(0, ""), "arm refused for an empty query id");
            h.pending.add("q-real");
            check(!c.arm(0, "q-wrong"), "arm refused when the query id does not match the pending query");
            check(h.ofPhase("running").isEmpty() && h.delivered.isEmpty() && !c.isArmed(),
                    "stale intent broadcasts nothing and delivers nothing");
            c.shutdown();
        }

        // --- 2) arm -> running -> fired (deliver once, query consumed) -------
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q1");
            long t0 = System.currentTimeMillis();
            // Deterministic reconnect snapshot: freeze the clock so a loaded
            // machine cannot fire the 400 ms timer between arm() and snapshot().
            PassClock.testNowMs = 1_000_000L;
            check(c.arm(1, "q1"), "arm accepts the pending step-ending pass");
            check(c.isArmed() && "q1".equals(c.armedQueryId()) && c.armedSeat() == 1,
                    "clock is armed for seat 1 / q1");
            check(c.arm(1, "q1"), "arm is idempotent for the same seat + query");
            List<JsonObject> running = h.ofPhase("running");
            check(running.size() == 1, "exactly one running frame is broadcast for an idempotent arm");
            JsonObject r = running.isEmpty() ? new JsonObject() : running.get(0);
            check(r.has("durationMs") && r.get("durationMs").getAsLong() == dur,
                    "running frame carries the configured durationMs (" + dur + ")");
            check(r.has("remainingMs") && r.get("remainingMs").getAsLong() == dur,
                    "running frame starts at the full remainingMs (" + dur + ")");
            check(r.has("seat") && r.get("seat").getAsInt() == 1, "running frame names the held seat");
            check("pass_timer".equals(r.get("type").getAsString()), "frame type is pass_timer");
            PassClock.testNowMs = 1_000_100L;
            JsonObject snap = c.snapshot();
            PassClock.testNowMs = null;
            check(snap != null && "running".equals(snap.get("phase").getAsString())
                            && snap.get("remainingMs").getAsLong() == dur - 100,
                    "snapshot carries the live remaining time for reconnects (got "
                            + (snap == null ? "null" : snap.get("remainingMs")) + ")");
            check(h.delivered.isEmpty(), "nothing is delivered before the clock runs out");

            long deadline = t0 + dur + 1200;
            // fired broadcast happens just before deliverPass runs on the timer
            // thread; wait for both so this check is not a scheduler race.
            while (System.currentTimeMillis() < deadline
                    && (h.ofPhase("fired").isEmpty() || h.delivered.isEmpty())) {
                sleep(20);
            }
            long elapsed = System.currentTimeMillis() - t0;
            List<JsonObject> fired = h.ofPhase("fired");
            check(fired.size() == 1, "exactly one fired frame after the countdown");
            check(elapsed >= dur - 20, "the pass waits for the full countdown (waited " + elapsed + " ms)");
            check(!h.pending.contains("q1") && h.delivered.size() == 1 && "1:q1".equals(h.delivered.get(0)),
                    "fired delivers the held boolean pass exactly once for the held seat");
            check(!c.isArmed() && c.snapshot() == null, "clock is idle again after firing");
            sleep(120);
            check(h.ofPhase("fired").size() == 1 && h.delivered.size() == 1, "the timer never fires twice");
            check(h.ofPhase("cancelled").isEmpty(), "firing does not emit a cancelled frame");
            c.shutdown();
        }

        // --- 3) hold -> cancelled(hold, heldBy), never delivers; query stays --
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q2");
            c.arm(1, "q2");
            check(c.hold(0), "any seat may hold the countdown");
            List<JsonObject> cancelled = h.ofPhase("cancelled");
            check(cancelled.size() == 1, "hold emits one cancelled frame");
            JsonObject m = cancelled.isEmpty() ? new JsonObject() : cancelled.get(0);
            check("hold".equals(m.get("reason").getAsString()), "cancelled frame reason is hold");
            check(m.has("heldBy") && m.get("heldBy").getAsInt() == 0, "cancelled frame names the seat that pressed Hold");
            check(m.has("seat") && m.get("seat").getAsInt() == 1, "cancelled frame names the held seat");
            check(h.delivered.isEmpty(), "hold never answers the held pass");
            check(h.pending.contains("q2"), "the held query stays pending so the player can still act or pass by hand");
            check(!c.isArmed() && c.snapshot() == null, "clock is idle after hold");
            check(!c.hold(0), "holding an idle clock is a no-op");
            sleep(dur + 80);
            check(h.ofPhase("fired").isEmpty() && h.delivered.isEmpty(),
                    "the cancelled timer never fires or delivers late");
            c.shutdown();
        }

        // --- 4) answered / new query / action / concede cancel the timer -----
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q3");
            c.arm(0, "q3");
            h.pending.remove("q3"); // the seat answered (or a new query replaced it)
            c.cancel("answered");
            List<JsonObject> cancelled = h.ofPhase("cancelled");
            check(cancelled.size() == 1 && "answered".equals(cancelled.get(0).get("reason").getAsString()),
                    "cancel(reason) broadcasts the answered reason");
            check(h.delivered.isEmpty(), "cancel never delivers the pass");
            sleep(dur + 80);
            check(h.ofPhase("fired").isEmpty(), "a cancelled clock never fires");
            c.shutdown();
        }

        // --- 5) hold after the query was answered is reported stale ----------
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q4");
            c.arm(0, "q4");
            h.pending.remove("q4");
            check(!c.hold(0), "hold is refused when the held query is already gone");
            List<JsonObject> cancelled = h.ofPhase("cancelled");
            check(cancelled.size() == 1 && "stale".equals(cancelled.get(0).get("reason").getAsString()),
                    "stale hold cancels with reason stale");
            check(h.delivered.isEmpty(), "stale hold does not deliver a pass");
            c.shutdown();
        }

        // --- 6) shutdown cancels a running timer ------------------------------
        {
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q5");
            c.arm(0, "q5");
            c.shutdown();
            check(h.delivered.isEmpty() && h.ofPhase("cancelled").size() == 1, "shutdown cancels without delivering");
        }

        // --- 7) timer firing cannot deadlock an answer holding the query lock --
        {
            final Object queryMonitor = new Object();
            final Set<String> pending = Collections.synchronizedSet(new HashSet<>());
            final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
            PassClock.Hooks hooks = new PassClock.Hooks() {
                @Override
                public void broadcast(JsonObject msg) {
                }

                @Override
                public void deliverPass(int seat, String queryId) {
                    synchronized (queryMonitor) {
                        if (pending.remove(queryId)) {
                            delivered.add(seat + ":" + queryId);
                        }
                    }
                }

                @Override
                public boolean hasQuery(int seat, String queryId) {
                    synchronized (queryMonitor) {
                        return pending.contains(queryId);
                    }
                }
            };
            final PassClock c = new PassClock(hooks);
            pending.add("q-race");
            PassClock.testOverrideMs = 60L;
            check(c.arm(0, "q-race"), "race: arm accepts the query");
            Thread answer = new Thread(() -> {
                synchronized (queryMonitor) {
                    try {
                        Thread.sleep(220);
                    } catch (InterruptedException ignore) {
                    }
                    pending.remove("q-race");
                    c.cancel("answered");
                }
            }, "pass-clock-race-answer");
            answer.setDaemon(true);
            answer.start();
            // The timer fires now and reaches hasQuery while the answer holds queryMonitor.
            try {
                answer.join(1500);
            } catch (InterruptedException ignore) {
            }
            check(!answer.isAlive(), "race: answering while the timer fires does not deadlock the answer thread");
            check(delivered.isEmpty(), "race: the answered query is not delivered as a clock pass");
            answer.interrupt();
            PassClock.testOverrideMs = 400L;
            c.shutdown();
        }

        // --- 8) deliverPass blocking on the query lock never blocks cancel() --
        {
            final Object queryMonitor = new Object();
            final Set<String> pending = Collections.synchronizedSet(new HashSet<>());
            final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
            PassClock.Hooks hooks = new PassClock.Hooks() {
                @Override
                public void broadcast(JsonObject msg) {
                }

                @Override
                public void deliverPass(int seat, String queryId) {
                    synchronized (queryMonitor) {
                        if (pending.remove(queryId)) {
                            delivered.add(seat + ":" + queryId);
                        }
                    }
                }

                @Override
                public boolean hasQuery(int seat, String queryId) {
                    return pending.contains(queryId);
                }
            };
            final PassClock c = new PassClock(hooks);
            pending.add("q-race2");
            PassClock.testOverrideMs = 60L;
            check(c.arm(0, "q-race2"), "race2: arm accepts the query");
            Thread answer = new Thread(() -> {
                synchronized (queryMonitor) {
                    try {
                        Thread.sleep(220);
                    } catch (InterruptedException ignore) {
                    }
                    pending.remove("q-race2");
                    c.cancel("answered");
                }
            }, "pass-clock-race2-answer");
            answer.setDaemon(true);
            answer.start();
            // The timer fires, clears its state and blocks inside deliverPass on queryMonitor;
            // cancel() must still return for the answer thread.
            try {
                answer.join(1500);
            } catch (InterruptedException ignore) {
            }
            check(!answer.isAlive(), "race2: deliverPass waiting on the query lock never deadlocks cancel()");
            check(delivered.isEmpty(), "race2: the answered query is not delivered twice");
            answer.interrupt();
            PassClock.testOverrideMs = 400L;
            c.shutdown();
        }

        // --- 9) zero-duration override delivers immediately and once ---------
        {
            PassClock.testOverrideMs = 0L;
            FakeHooks h = new FakeHooks();
            PassClock c = new PassClock(h);
            h.pending.add("q-zero");
            check(c.arm(0, "q-zero"), "zero-duration override: arm accepted for the pending query");
            check(h.ofPhase("fired").size() == 1 && h.delivered.size() == 1 && "0:q-zero".equals(h.delivered.get(0)) && !c.isArmed(),
                    "zero-duration override delivers the held pass once, broadcasts fired once and stays idle");
            check(!c.arm(0, "q-zero"), "zero-duration override: re-arming the consumed query is refused");
            c.shutdown();
        }

        // --- 10) stress: timer vs answer race never deadlocks / double-delivers --
        {
            final Object queryMonitor = new Object();
            final Set<String> pending = Collections.synchronizedSet(new HashSet<>());
            final List<String> delivered = Collections.synchronizedList(new ArrayList<>());
            PassClock.Hooks hooks = new PassClock.Hooks() {
                @Override
                public void broadcast(JsonObject msg) {
                }

                @Override
                public void deliverPass(int seat, String queryId) {
                    synchronized (queryMonitor) {
                        if (pending.remove(queryId)) {
                            delivered.add(seat + ":" + queryId);
                        }
                    }
                }

                @Override
                public boolean hasQuery(int seat, String queryId) {
                    synchronized (queryMonitor) {
                        return pending.contains(queryId);
                    }
                }
            };
            final PassClock c = new PassClock(hooks);
            PassClock.testOverrideMs = 3L;
            final Throwable[] failure = new Throwable[1];
            final boolean[] stuck = new boolean[1];
            int iterations = 150;
            Thread[] threads = new Thread[iterations];
            try {
                for (int i = 0; i < iterations; i++) {
                    final String q = "stress-" + i;
                    pending.add(q);
                    if (!c.arm(0, q)) {
                        failure[0] = new AssertionError("arm refused for " + q);
                        break;
                    }
                    Thread t = new Thread(() -> {
                        try {
                            Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(0, 18));
                            synchronized (queryMonitor) {
                                pending.remove(q);
                                c.cancel("answered");
                            }
                        } catch (Throwable e) {
                            failure[0] = e;
                        }
                    }, "pass-clock-stress-" + i);
                    t.setDaemon(true);
                    threads[i] = t;
                    t.start();
                    t.join(2000);
                    if (t.isAlive()) {
                        stuck[0] = true;
                        break;
                    }
                    if (failure[0] != null || c.isArmed()) {
                        break;
                    }
                }
            } catch (InterruptedException ignore) {
            }
            check(!stuck[0], "stress: 150 timer-vs-answer races never deadlock a thread");
            check(failure[0] == null, "stress: no race raised an exception" + (failure[0] == null ? "" : " (" + failure[0] + ")"));
            int doubles = 0;
            for (int i = 0; i < iterations; i++) {
                String key = "0:stress-" + i;
                int n = 0;
                synchronized (delivered) {
                    for (String d : delivered) {
                        if (d.equals(key)) {
                            n++;
                        }
                    }
                }
                if (n > 1) {
                    doubles++;
                }
            }
            check(doubles == 0, "stress: a raced query is never delivered more than once (delivered=" + delivered.size() + ")");
            check(!c.isArmed() && pending.isEmpty(), "stress: every race settles with the clock idle and no leftover pending query");
            c.shutdown();
            PassClock.testOverrideMs = 400L;
        }

        PassClock.testOverrideMs = null;
        PassClock.testNowMs = null;
        System.out.println("== PassClockTest: " + checks + " checks, " + failed + " failed ==");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
