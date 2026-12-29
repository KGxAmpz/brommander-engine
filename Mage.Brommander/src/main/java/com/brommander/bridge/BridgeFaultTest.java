package com.brommander.bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Diagnostics + resilience checks:
 * - LogLoopGuard catches repeated cast/activate lines but ignores ordinary
 *   repeated lines (draws, turn headers) and expires old occurrences;
 * - GameRecorder writes meta/protocol/bridge.log/last_state/failure.json;
 * - ZoneMoveWatcher swallows an injected watcher fault (optional telemetry can
 *   never crash XMage);
 * - a real BridgeSession with -Dbrommander.fault=query answers the client with
 *   query_error + a stopped game_over, saves failure.json, and never hangs.
 */
public final class BridgeFaultTest {

    private static int checks;
    private static int failed;

    private BridgeFaultTest() {
    }

    private static void check(boolean cond, String label) {
        checks++;
        if (cond) {
            System.out.println("  ok   " + label);
        } else {
            failed++;
            System.out.println("  FAIL " + label);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== BRIDGE FAULT / DIAGNOSTICS TEST ==");
        Path temp = Files.createTempDirectory("brommander-fault-test-");
        int[] result = runChecks(null, 0, temp);
        deleteTree(temp);
        System.out.println("== RESULT: " + result[0] + " checks, " + result[1] + " failed ==");
        if (result[1] > 0) {
            System.out.println("BRIDGE FAULT TEST FAILED");
            System.exit(1);
        }
        System.out.println("BRIDGE FAULT TEST PASSED");
        System.exit(0);
    }

    /**
     * Runs all diagnostics/fault checks; reuses a shared BridgeServer/port when
     * provided (BridgeAiMatrixTest embeds these checks in the same JVM/card scan).
     * Returns {checks, failed} delta.
     */
    public static int[] runChecks(BridgeServer sharedServer, int sharedPort, Path temp) throws Exception {
        int c0 = checks;
        int f0 = failed;
        String oldLogDir = System.getProperty("brommander.logDir");
        System.setProperty("brommander.logDir", temp.toString());
        try {
            testLoopGuard();
            testAutoClientHeuristics();
            testRecorder(temp);
            testWatcherFaultSwallowed();
            testQueryFaultEndsGameCleanly(sharedServer, sharedPort);
        } finally {
            System.clearProperty("brommander.fault");
            if (oldLogDir == null) {
                System.clearProperty("brommander.logDir");
            } else {
                System.setProperty("brommander.logDir", oldLogDir);
            }
        }
        return new int[]{checks - c0, failed - f0};
    }

    private static void testLoopGuard() {
        LogLoopGuard guard = new LogLoopGuard(4, 10000);
        boolean hit = false;
        for (int i = 0; i < 4; i++) {
            hit = guard.observe("Opponent casts Saw It Coming [12ab] from exile", 1000 + i * 100L);
        }
        check(hit, "LogLoopGuard flags the same cast repeated inside the window");
        guard.reset();
        boolean actionHit = false;
        for (int i = 0; i < 5; i++) {
            actionHit = guard.observe("You draws a card", 1000 + i * 100L);
        }
        check(!actionHit, "LogLoopGuard ignores repeated draws");
        guard.reset();
        actionHit = false;
        for (int i = 0; i < 12; i++) {
            actionHit = guard.observe("HostKyle - Ability triggers: Forgotten Ancient [bda] - Whenever a player casts a spell, you may put a +1/+1 counter on Forgotten Ancient [bda].", 1000 + i * 100L);
        }
        check(!actionHit, "LogLoopGuard ignores trigger announcement text that quotes casts");
        guard.reset();
        actionHit = false;
        for (int i = 0; i < 8; i++) {
            actionHit = guard.observe("TURN " + i + " for Opponent (40 - 40)", 1000 + i * 100L);
        }
        check(!actionHit, "LogLoopGuard ignores turn headers (numbers normalized)");
        guard.reset();
        for (int i = 0; i < 3; i++) {
            guard.observe("Opponent casts Counterspell [9c] from hand", 1000 + i * 100L);
        }
        boolean lateHit = false;
        for (int i = 0; i < 4; i++) {
            lateHit = guard.observe("Opponent casts Counterspell [9c] from hand", 20000 + i * 100L);
        }
        check(lateHit, "LogLoopGuard only counts repeats inside the time window");
        PromptLoopGuard prompts = new PromptLoopGuard(4, 10000);
        boolean tripped = false;
        for (int i = 0; i < 4; i++) {
            prompts.observe("SELECT|Play spells and abilities", 1000 + i * 10L);
            tripped = prompts.tripped("ASK|Pass anyway?", 1000 + i * 10L);
        }
        check(tripped, "PromptLoopGuard catches alternating prompts in a loop");
        boolean expired = prompts.tripped("SELECT|Play spells and abilities", 30000);
        check(!expired, "PromptLoopGuard forgets prompts outside the window");
    }

    private static void testAutoClientHeuristics() {
        check(!BridgeAutoClient.skipPickTarget(true, "Select a permanent"),
                "auto client never skips a required target prompt");
        check(!BridgeAutoClient.skipPickTarget(false, "Select a permanent"),
                "auto client picks single mandatory spell targets even when required=false (Chaos Warp/Mortify regression)");
        check(BridgeAutoClient.skipPickTarget(false, "Select up to one creature"),
                "auto client skips optional 'Select up to one' single targets");
        check(!BridgeAutoClient.skipPickTarget(false, "Select a creature (selected 0 of 2, min 2)"),
                "auto client keeps choosing multi-target prompts below min");
        check(BridgeAutoClient.skipPickTarget(false, "Select a creature (selected 2 of 2, min 2)"),
                "auto client finishes multi-target prompts at min");

        JsonObject a = JsonParser.parseString("{\"turn\":1,\"gameCycle\":10,\"playableObjects\":"
                + "{\"card\":{\"zone\":\"hand\",\"kind\":\"spell\",\"abilityIds\":[\"id-a\"]}}}").getAsJsonObject();
        JsonObject b = JsonParser.parseString("{\"turn\":1,\"gameCycle\":11,\"playableObjects\":"
                + "{\"card\":{\"zone\":\"hand\",\"kind\":\"spell\",\"abilityIds\":[\"id-b\"]}}}").getAsJsonObject();
        JsonObject c = JsonParser.parseString("{\"turn\":1,\"gameCycle\":11,\"playableObjects\":"
                + "{\"card\":{\"zone\":\"command\",\"kind\":\"spell\",\"abilityIds\":[\"id-b\"]}}}").getAsJsonObject();
        check(BridgeAutoClient.stateSig(a).equals(BridgeAutoClient.stateSig(b)),
                "auto client state signature ignores gameCycle and ephemeral abilityIds");
        check(!BridgeAutoClient.stateSig(a).equals(BridgeAutoClient.stateSig(c)),
                "auto client state signature still changes when a playable zone changes");

        PromptLoopGuard prompts = new PromptLoopGuard(3, 10000);
        prompts.observe("SELECT|Play instants and activated abilities", 1000);
        prompts.observe("SELECT|Play instants and activated abilities", 1001);
        prompts.observe("SELECT|Play instants and activated abilities", 1002);
        prompts.reset();
        prompts.observe("SELECT|Play instants and activated abilities", 1003);
        check(!prompts.tripped("SELECT|Play instants and activated abilities", 1004),
                "PromptLoopGuard.reset clears accumulated counts after game progress");
    }

    private static void testRecorder(Path temp) throws Exception {
        GameRecorder rec = GameRecorder.forSession("test", "game-12345678",
                Map.of("humanDeck", "Yuna_Liv", "aiDeck", "Ranar_Rainbow"));
        JsonObject state = JsonParser.parseString("{\"turn\":2,\"step\":\"UPKEEP\",\"players\":[]}").getAsJsonObject();
        JsonObject out = new JsonObject();
        out.addProperty("type", "state");
        out.add("state", state);
        rec.protocol("out", out);
        JsonObject in = new JsonObject();
        in.addProperty("type", "response_boolean");
        in.addProperty("queryId", "q1");
        rec.protocol("in", in);
        rec.state(state);
        rec.log("info", "test log line");
        rec.failure("unit_stage", "unit failure message", new IllegalStateException("boom"),
                Map.of("k", "v"));
        rec.failure("second_stage", "must not overwrite", null, Map.of());
        Path dir = rec.directory();
        rec.finish("test done");
        check(Files.isRegularFile(dir.resolve("meta.json")), "recorder writes meta.json");
        check(Files.isRegularFile(dir.resolve("protocol.jsonl")), "recorder writes protocol.jsonl");
        check(Files.isRegularFile(dir.resolve("last_state.json")), "recorder writes last_state.json");
        check(Files.isRegularFile(dir.resolve("failure.json")), "recorder writes failure.json");
        String meta = Files.readString(dir.resolve("meta.json"), StandardCharsets.UTF_8);
        JsonObject metaJson = JsonParser.parseString(meta).getAsJsonObject();
        check("game-12345678".equals(metaJson.get("gameId").getAsString())
                        && "Ranar_Rainbow".equals(metaJson.get("aiDeck").getAsString()),
                "meta.json contains game id and decks");
        String protocol = Files.readString(dir.resolve("protocol.jsonl"), StandardCharsets.UTF_8);
        boolean sawOut = false;
        boolean sawIn = false;
        for (String line : protocol.split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            JsonObject lineRec = JsonParser.parseString(line).getAsJsonObject();
            String d = lineRec.has("dir") ? lineRec.get("dir").getAsString() : "";
            if ("out".equals(d)) {
                sawOut = true;
            }
            if ("in".equals(d)) {
                sawIn = true;
            }
        }
        check(sawOut && sawIn, "protocol.jsonl records both directions");
        String log = Files.readString(dir.resolve("bridge.log"), StandardCharsets.UTF_8);
        check(log.contains("test log line") && log.contains("unit failure message"), "bridge.log records events and failure");
        String failure = Files.readString(dir.resolve("failure.json"), StandardCharsets.UTF_8);
        check(failure.contains("unit_stage") && failure.contains("java.lang.IllegalStateException: boom")
                && !failure.contains("second_stage"), "failure.json keeps the first failure and stack trace");
        String session = Diagnostics.latestSessionForGame("game-12345678");
        check(!session.isEmpty() && session.equals(dir.toAbsolutePath().toString()),
                "Diagnostics.latestSessionForGame locates the session folder");
    }

    private static void testWatcherFaultSwallowed() {
        String oldFault = System.getProperty("brommander.fault");
        System.setProperty("brommander.fault", "watcher");
        try {
            ZoneMoveWatcher watcher = new ZoneMoveWatcher();
            Object game = Proxy.newProxyInstance(
                    BridgeFaultTest.class.getClassLoader(),
                    new Class<?>[]{mage.game.Game.class},
                    (proxy, method, args) -> {
                        if ("isSimulation".equals(method.getName())) {
                            return false;
                        }
                        Class<?> rt = method.getReturnType();
                        if (rt == boolean.class) {
                            return false;
                        }
                        if (rt == int.class) {
                            return 0;
                        }
                        return null;
                    });
            java.util.UUID id = java.util.UUID.randomUUID();
            mage.game.events.GameEvent event = new mage.game.events.GameEvent(
                    mage.game.events.GameEvent.EventType.DESTROYED_PERMANENT, id, null, id);
            boolean escaped = false;
            try {
                watcher.watch(event, (mage.game.Game) game);
            } catch (Throwable t) {
                escaped = true;
            }
            check(!escaped, "ZoneMoveWatcher swallows an injected watcher fault");
        } finally {
            if (oldFault == null) {
                System.clearProperty("brommander.fault");
            } else {
                System.setProperty("brommander.fault", oldFault);
            }
        }
    }

    private static void testQueryFaultEndsGameCleanly(BridgeServer sharedServer, int sharedPort) throws Exception {
        boolean ownServer = sharedServer == null;
        BridgeServer server;
        int port;
        if (ownServer) {
            String dataDir = BridgeMain.defaultDataDir();
            port = BridgeServer.findFreePort();
            server = new BridgeServer(port, dataDir);
            server.ensureCardDatabase();
            server.start();
            if (!server.awaitStarted(10)) {
                check(false, "bridge server started for query-fault test");
                return;
            }
        } else {
            server = sharedServer;
            port = sharedPort;
        }
        BridgeAutoClient client = null;
        String oldFault = System.getProperty("brommander.fault");
        System.setProperty("brommander.fault", "query");
        try {
            client = new BridgeAutoClient(new URI("ws://127.0.0.1:" + port + "/"));
            check(client.connectBlocking(10, TimeUnit.SECONDS), "fault-test client connected");
            JsonObject start = new JsonObject();
            start.addProperty("type", "start_game");
            start.addProperty("humanDeck", "Yuna_Liv");
            start.addProperty("aiDeck", "Prosper_KG");
            client.send(BridgeJson.GSON.toJson(start));
            check(client.gameStarted.await(30, TimeUnit.SECONDS), "query-fault game started");
            boolean over = client.gameOver.await(30, TimeUnit.SECONDS);
            check(over, "injected query failure ends the game instead of hanging");
            JsonObject overMsg = client.gameOverMsg;
            String errMsg = overMsg != null && overMsg.has("error") ? overMsg.get("error").getAsString() : "";
            check(overMsg != null && overMsg.has("stopped") && overMsg.get("stopped").getAsBoolean(),
                    "game_over is marked stopped");
            check(overMsg != null && overMsg.has("errorCode")
                    && "query_error".equals(overMsg.get("errorCode").getAsString()),
                    "game_over carries errorCode=query_error");
            check(errMsg.contains("Injected query mapping failure"), "game_over explains the injected failure");
            int errorCount;
            synchronized (client.statsLock) {
                errorCount = client.errors.size();
            }
            check(errorCount >= 1 && client.errors.get(0).contains("query_error"),
                    "client received a query_error frame");
            String diagnosticsDir = overMsg != null && overMsg.has("diagnosticsDir")
                    ? overMsg.get("diagnosticsDir").getAsString() : "";
            check(!diagnosticsDir.isEmpty() && Files.isDirectory(Path.of(diagnosticsDir)),
                    "game_over carries the diagnostics directory");
            Path dir = diagnosticsDir.isEmpty() ? null : Path.of(diagnosticsDir);
            check(dir != null && Files.isRegularFile(dir.resolve("failure.json")), "failure.json saved for query failure");
            if (dir != null && Files.isRegularFile(dir.resolve("failure.json"))) {
                String failure = Files.readString(dir.resolve("failure.json"), StandardCharsets.UTF_8);
                check(failure.contains("query_mapping") && failure.contains("Injected query mapping failure"),
                        "failure.json records query_mapping stage + message");
            }
            check(dir != null && Files.isRegularFile(dir.resolve("protocol.jsonl"))
                    && Files.readString(dir.resolve("protocol.jsonl"), StandardCharsets.UTF_8).contains("query_error"),
                    "protocol.jsonl records the query_error frame");
            long deadline = System.currentTimeMillis() + 5000;
            BridgeSession active = server.currentSession();
            while (active != null && !active.isFinished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
                active = server.currentSession();
            }
            check(active == null || active.isFinished(), "session is marked finished after the failure");
            // A fresh session can start after a failed one (no stuck game_running state).
            client.closeBlocking();
            Thread.sleep(200);
            BridgeAutoClient client2 = new BridgeAutoClient(new URI("ws://127.0.0.1:" + port + "/"));
            try {
                if (client2.connectBlocking(10, TimeUnit.SECONDS)) {
                    System.clearProperty("brommander.fault");
                    JsonObject start2 = new JsonObject();
                    start2.addProperty("type", "start_game");
                    start2.addProperty("humanDeck", "Yuna_Liv");
                    start2.addProperty("aiDeck", "Prosper_KG");
                    client2.send(BridgeJson.GSON.toJson(start2));
                    boolean started2 = client2.gameStarted.await(15, TimeUnit.SECONDS);
                    check(started2, "a fresh game can start after a failed session");
                    if (started2) {
                        // End it immediately so the bridge thread is idle for shutdown.
                        JsonObject stop = new JsonObject();
                        stop.addProperty("type", "stop_game");
                        client2.send(BridgeJson.GSON.toJson(stop));
                        client2.gameOver.await(5, TimeUnit.SECONDS);
                    }
                }
            } finally {
                try {
                    client2.closeBlocking();
                } catch (Throwable ignore) {
                }
            }
            // Let the aborted fresh session finish before another test uses the server.
            long settle = System.currentTimeMillis() + 8000;
            BridgeSession active2 = server.currentSession();
            while (active2 != null && !active2.isFinished() && System.currentTimeMillis() < settle) {
                Thread.sleep(50);
                active2 = server.currentSession();
            }
            Thread.sleep(150);
        } finally {
            if (oldFault == null) {
                System.clearProperty("brommander.fault");
            } else {
                System.setProperty("brommander.fault", oldFault);
            }
            if (client != null) {
                try {
                    client.closeBlocking();
                } catch (Throwable ignore) {
                }
            }
            if (ownServer) {
                server.shutdown();
            }
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                }
            });
        } catch (Exception ignore) {
        }
    }
}
