package com.brommander.bridge;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Detects a runaway engine/AI loop from repeating game log lines (for example
 * an AI casting the same card over and over). Kept pure so tests can drive it
 * with synthetic timestamps.
 *
 * <p>Only "action" lines are considered (cast / activate / put on stack /
 * copy) so ordinary repeated lines like "draws a card", damage totals or turn
 * headers never trigger a false positive.</p>
 */
public final class LogLoopGuard {

    private final int repeatLimit;
    private final long windowMs;
    private final Map<String, ArrayDeque<Long>> seen = new HashMap<>();

    public LogLoopGuard(int repeatLimit, long windowMs) {
        this.repeatLimit = Math.max(2, repeatLimit);
        this.windowMs = Math.max(1L, windowMs);
    }

    /** True for log lines that describe a repeating game action. */
    public static boolean isActionLine(String message) {
        if (message == null) {
            return false;
        }
        String s = message.toLowerCase(Locale.ROOT);
        // Trigger announcements quote oracle text (e.g. "Whenever a player
        // casts a spell...") and are not repeated player actions; counting
        // them tripped loop detection on legitimate Forgotten Ancient triggers.
        if (s.contains("ability triggers:") || s.contains(" triggered ability")) {
            return false;
        }
        return s.contains(" casts ") || s.contains(" activates:")
                || s.contains(" puts ") && s.contains("onto the stack")
                || s.contains(" copies ")
                || s.contains(" plays ") && s.contains(" from exile");
    }

    /** Normalizes card ids like [1ab] and volatile numbers out of a log line. */
    public static String normalize(String message) {
        if (message == null) {
            return "";
        }
        String s = message.replace('\n', ' ').trim().toLowerCase(Locale.ROOT);
        s = s.replaceAll("\\[[0-9a-f]{3,}]", "[]");
        s = s.replaceAll("\\d+", "#");
        s = s.replaceAll("\\s+", " ");
        return s;
    }

    /**
     * Returns true once the same normalized action line repeats too often
     * inside the window. Non-action lines always return false.
     */
    public synchronized boolean observe(String message, long nowMs) {
        if (!isActionLine(message)) {
            return false;
        }
        String key = normalize(message);
        if (key.isEmpty()) {
            return false;
        }
        ArrayDeque<Long> times = seen.computeIfAbsent(key, k -> new ArrayDeque<>());
        times.addLast(nowMs);
        while (!times.isEmpty() && nowMs - times.peekFirst() > windowMs) {
            times.removeFirst();
        }
        return times.size() >= repeatLimit;
    }

    public synchronized void reset() {
        seen.clear();
    }
}
