package com.brommander.bridge;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Detects a prompt ping-pong loop: for example a confused engine/client pair
 * alternating the same two prompts hundreds of times per second. Tracks each
 * normalized prompt independently in a sliding time window so alternating
 * prompts A,B,A,B still count toward their own limits.
 */
public final class PromptLoopGuard {

    private final int repeatLimit;
    private final long windowMs;
    private final Map<String, ArrayDeque<Long>> seen = new HashMap<>();

    public PromptLoopGuard(int repeatLimit, long windowMs) {
        this.repeatLimit = Math.max(2, repeatLimit);
        this.windowMs = Math.max(1L, windowMs);
    }

    public synchronized int observe(String prompt, long nowMs) {
        String key = LogLoopGuard.normalize(prompt);
        if (key.isEmpty()) {
            return 0;
        }
        ArrayDeque<Long> times = seen.computeIfAbsent(key, k -> new ArrayDeque<>());
        times.addLast(nowMs);
        while (!times.isEmpty() && nowMs - times.peekFirst() > windowMs) {
            times.removeFirst();
        }
        return times.size();
    }

    public synchronized boolean tripped(String prompt, long nowMs) {
        return observe(prompt, nowMs) >= repeatLimit;
    }

    public synchronized void reset() {
        seen.clear();
    }
}
