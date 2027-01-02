package com.brommander.bridge;

import com.google.gson.JsonObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Always-on per-game recorder. Writes a self-contained folder under
 * {@code <logRoot>/sessions/<timestamp>-<kind>-<gameId8>}/} so a failed game
 * can be inspected or replayed without a debugger:
 *
 * <ul>
 *   <li>{@code meta.json} - kind, game id, decks, timestamps, versions</li>
 *   <li>{@code protocol.jsonl} - every bridge protocol frame (in/out) with timestamps</li>
 *   <li>{@code bridge.log} - human-readable bridge events, errors and stack traces</li>
 *   <li>{@code last_state.json} - the most recent state snapshot sent to the client</li>
 *   <li>{@code failure.json} - first fatal failure (stage, message, stack trace, details)</li>
 * </ul>
 */
public final class GameRecorder {

    private final Path dir;
    private final Path protocolPath;
    private final Path logPath;
    private final Path statePath;
    private final Path metaPath;
    private final Object lock = new Object();
    private final Map<String, Object> meta = new LinkedHashMap<>();
    private final ArrayDeque<String> recentLogs = new ArrayDeque<>();
    private final AtomicLong protocolSeq = new AtomicLong();
    private BufferedWriter protocolWriter;
    private BufferedWriter logWriter;
    private volatile String lastStateJson = "";
    private volatile long lastStateWriteMs;
    private volatile long lastProtocolFlushMs;
    private volatile long lastLogFlushMs;
    private volatile boolean failureWritten;
    private volatile boolean closed;

    public GameRecorder(String kind, String gameId, Map<String, String> initialMeta) {
        Diagnostics.configureBridgeLogging();
        Diagnostics.pruneOldSessions();
        String name = Diagnostics.stamp() + "-" + sanitize(kind) + "-" + Diagnostics.shortId(gameId);
        this.dir = Diagnostics.sessionsRoot().resolve(name);
        this.protocolPath = dir.resolve("protocol.jsonl");
        this.logPath = dir.resolve("bridge.log");
        this.statePath = dir.resolve("last_state.json");
        this.metaPath = dir.resolve("meta.json");
        meta.put("kind", kind);
        meta.put("gameId", gameId == null ? "" : gameId);
        meta.put("sessionDir", dir.toAbsolutePath().toString());
        meta.put("startedAt", Instant.now().toString());
        meta.put("bridgeVersion", "0.1.0");
        meta.put("javaVersion", System.getProperty("java.version", ""));
        if (initialMeta != null) {
            meta.putAll(initialMeta);
        }
        try {
            Files.createDirectories(dir);
            protocolWriter = Files.newBufferedWriter(protocolPath, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            logWriter = Files.newBufferedWriter(logPath, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writeMetaLocked();
        } catch (IOException e) {
            System.err.println("Could not create diagnostics session folder " + dir + ": " + e);
        }
        log("info", "session started (" + kind + " game " + gameId + ")");
    }

    public static GameRecorder forSession(String kind, String gameId, Map<String, String> initialMeta) {
        return new GameRecorder(kind, gameId, initialMeta);
    }

    public Path directory() {
        return dir;
    }

    public void setMeta(String key, Object value) {
        synchronized (lock) {
            meta.put(key, value);
            writeMetaLocked();
        }
    }

    public void protocol(String direction, JsonObject message) {
        if (message == null || closed) {
            return;
        }
        synchronized (lock) {
            if (closed || protocolWriter == null) {
                return;
            }
            try {
                JsonObject line = new JsonObject();
                line.addProperty("ts", System.currentTimeMillis());
                long seq = protocolSeq.incrementAndGet();
                line.addProperty("seq", seq);
                line.addProperty("dir", direction);
                line.add("msg", message);
                protocolWriter.write(BridgeJson.GSON.toJson(line));
                protocolWriter.newLine();
                String type = message.has("type") && message.get("type").isJsonPrimitive()
                        ? message.get("type").getAsString() : "";
                boolean important = "query".equals(type) || "game_over".equals(type)
                        || "game_started".equals(type) || "error".equals(type)
                        || (!"out".equals(direction) && type.startsWith("response"));
                if (important || seq % 25 == 0) {
                    protocolWriter.flush();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * Privacy-safe protocol record for pod sessions: keeps frame metadata and
     * public log/system text but never copies another seat's private state,
     * hands, card lists or target lists into the host's session folder.
     */
    public void protocolSummary(String direction, String audience, JsonObject message) {
        if (message == null || closed) {
            return;
        }
        synchronized (lock) {
            if (closed || protocolWriter == null) {
                return;
            }
            try {
                JsonObject line = new JsonObject();
                line.addProperty("ts", System.currentTimeMillis());
                line.addProperty("seq", protocolSeq.incrementAndGet());
                line.addProperty("dir", direction);
                line.addProperty("audience", audience == null ? "" : audience);
                JsonObject summary = new JsonObject();
                for (String key : new String[]{"type", "id", "queryType", "queryId", "responseType", "level", "code", "message", "seat", "yourSeat", "ended", "turns", "winnerName", "resultText", "error"}) {
                    if (message.has(key) && message.get(key).isJsonPrimitive()) {
                        summary.add(key, message.get(key));
                    }
                }
                if (message.has("state") && message.get("state").isJsonObject()) {
                    JsonObject st = message.getAsJsonObject("state");
                    JsonObject ss = new JsonObject();
                    for (String key : new String[]{"turn", "step", "phase", "gameOver", "activePlayerId", "priorityPlayerId"}) {
                        if (st.has(key) && st.get(key).isJsonPrimitive()) {
                            ss.add(key, st.get(key));
                        }
                    }
                    summary.add("stateSummary", ss);
                }
                line.add("msg", summary);
                protocolWriter.write(BridgeJson.GSON.toJson(line));
                protocolWriter.newLine();
                // Batch host fan-out diagnostics writes; flush periodically or on
                // finish/failure instead of paying a flush for every seat update.
                long now = System.currentTimeMillis();
                String mtype = message.has("type") && message.get("type").isJsonPrimitive()
                        ? message.get("type").getAsString() : "";
                if ("game_over".equals(mtype) || "error".equals(mtype)
                        || now - lastProtocolFlushMs >= 500L) {
                    protocolWriter.flush();
                    lastProtocolFlushMs = now;
                }
            } catch (Throwable ignore) {
            }
        }
    }

    public void log(String level, String message) {
        String time = Instant.now().toString();
        String clean = message == null ? "" : message.replace("\r\n", "\n").replace('\r', '\n');
        synchronized (lock) {
            String flat = clean.replace('\n', ' ');
            recentLogs.addLast(time + " [" + level + "] " + flat);
            while (recentLogs.size() > 250) {
                recentLogs.removeFirst();
            }
            if (closed || logWriter == null) {
                return;
            }
            try {
                logWriter.write(time + " [" + level + "] " + clean);
                logWriter.newLine();
                long now = System.currentTimeMillis();
                if ("error".equals(level) || now - lastLogFlushMs >= 500L) {
                    logWriter.flush();
                    lastLogFlushMs = now;
                }
            } catch (Throwable ignore) {
            }
        }
    }

    public void state(JsonObject state) {
        if (state == null || closed) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastStateWriteMs < 1000L && !lastStateJson.isEmpty()
                && Files.exists(statePath)) {
            return;
        }
        // Only serialize the snapshot when it is actually going to be written;
        // the previous code re-serialized the whole token board on every state
        // frame and threw the string away inside the throttle window.
        String json = BridgeJson.GSON.toJson(state);
        lastStateJson = json;
        synchronized (lock) {
            if (closed) {
                return;
            }
            try {
                Files.writeString(statePath, json, StandardCharsets.UTF_8);
                lastStateWriteMs = now;
            } catch (Throwable ignore) {
            }
        }
    }

    private void writeLastStateLocked() {
        String json = lastStateJson;
        if (json == null || json.isEmpty()) {
            return;
        }
        try {
            Files.writeString(statePath, json, StandardCharsets.UTF_8);
            lastStateWriteMs = System.currentTimeMillis();
        } catch (Throwable ignore) {
        }
    }

    public void failure(String stage, String message, Throwable error, Map<String, String> extra) {
        if (failureWritten || closed) {
            return;
        }
        failureWritten = true;
        synchronized (lock) {
            JsonObject obj = new JsonObject();
            obj.addProperty("ts", Instant.now().toString());
            obj.addProperty("stage", stage);
            obj.addProperty("message", message == null ? "" : message);
            if (error != null) {
                obj.addProperty("errorType", error.getClass().getName());
                obj.addProperty("stackTrace", Diagnostics.stackTrace(error));
            }
            if (extra != null && !extra.isEmpty()) {
                JsonObject ex = new JsonObject();
                for (Map.Entry<String, String> e : extra.entrySet()) {
                    ex.addProperty(e.getKey(), e.getValue());
                }
                obj.add("extra", ex);
            }
            List<String> recent = new ArrayList<>(recentLogs);
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (String l : recent) {
                arr.add(l);
            }
            obj.add("recentLogs", arr);
            try {
                if (protocolWriter != null) {
                    protocolWriter.flush();
                }
                if (logWriter != null) {
                    logWriter.flush();
                }
                writeLastStateLocked();
                Files.writeString(dir.resolve("failure.json"), BridgeJson.GSON.toJson(obj), StandardCharsets.UTF_8);
            } catch (Throwable ignore) {
            }
            log("error", "FAILURE [" + stage + "] " + (message == null ? "" : message)
                    + (error != null ? "\n" + Diagnostics.stackTrace(error) : ""));
        }
    }

    public boolean hasFailure() {
        return failureWritten;
    }

    public Path directoryOrNull() {
        return dir;
    }

    public void finish(String reason) {
        if (closed) {
            return;
        }
        synchronized (lock) {
            meta.put("finishedAt", Instant.now().toString());
            meta.put("finishReason", reason == null ? "" : reason);
            writeMetaLocked();
            log("info", "session finished: " + reason);
            writeLastStateLocked();
            try {
                if (protocolWriter != null) {
                    protocolWriter.flush();
                    protocolWriter.close();
                }
                if (logWriter != null) {
                    logWriter.flush();
                    logWriter.close();
                }
            } catch (Throwable ignore) {
            }
            protocolWriter = null;
            logWriter = null;
            closed = true;
        }
    }

    private void writeMetaLocked() {
        try {
            Files.createDirectories(dir);
            Files.writeString(metaPath, BridgeJson.GSON.toJson(meta), StandardCharsets.UTF_8);
        } catch (Throwable ignore) {
        }
    }

    private static String sanitize(String s) {
        if (s == null || s.isBlank()) {
            return "session";
        }
        return s.replaceAll("[^A-Za-z0-9_-]", "").toLowerCase();
    }
}
