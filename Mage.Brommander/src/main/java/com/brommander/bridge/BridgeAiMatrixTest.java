package com.brommander.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mage.util.RandomUtil;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Runs real bridge games (scripted human client vs the real XMage ComputerPlayer7
 * AI) across deck pairs and seeds. Used by the regression battery as a short
 * deterministic check and manually as a longer Ranar/all-deck matrix.
 *
 * <p>Usage (from bridge/):</p>
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeAiMatrixTest
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeAiMatrixTest \
 *       -Dexec.args="--seeds 3 --seed0 11 --pairs Yuna_Liv:Ranar_Rainbow,Ranar_Rainbow:Ranar_Rainbow --timeout 180"
 * </pre>
 */
public final class BridgeAiMatrixTest {

    private static final String[] DEFAULT_PAIRS = new String[]{
            "Yuna_Liv:Prosper_KG",
            "Yuna_Liv:Ranar_Rainbow",
            "Ranar_Rainbow:Oloro_Raussie",
            "Kiril_Scrappy:Ranar_Rainbow",
            "Ranar_Rainbow:Kiril_Scrappy"
    };

    private BridgeAiMatrixTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== BRIDGE AI MATRIX TEST ==");
        int seeds = 1;
        long seed0 = 101;
        int timeoutSec = 150;
        List<String> pairs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--seeds".equals(a) && i + 1 < args.length) {
                seeds = Math.max(1, Integer.parseInt(args[++i]));
            } else if ("--seed0".equals(a) && i + 1 < args.length) {
                seed0 = Long.parseLong(args[++i]);
            } else if ("--timeout".equals(a) && i + 1 < args.length) {
                timeoutSec = Math.max(10, Integer.parseInt(args[++i]));
            } else if ("--pairs".equals(a) && i + 1 < args.length) {
                for (String part : args[++i].split(",")) {
                    String p = part.trim();
                    if (!p.isEmpty()) {
                        pairs.add(p);
                    }
                }
            } else if ("--help".equals(a) || "-h".equals(a)) {
                System.out.println("Options: --seeds N --seed0 S --timeout SEC --pairs Human:Ai,Human:Ai");
                return;
            } else {
                System.err.println("Unknown argument: " + a);
                System.exit(2);
            }
        }
        if (pairs.isEmpty()) {
            for (String p : DEFAULT_PAIRS) {
                pairs.add(p);
            }
        }
        // Matrix runs cap AI simulation time and turn count so deterministic
        // real-AI games finish quickly; the real AI skill/decision code is unchanged.
        if (System.getProperty("brommander.aiThinkSecs") == null) {
            System.setProperty("brommander.aiThinkSecs", "3");
        }
        if (System.getProperty("brommander.maxTurns") == null) {
            System.setProperty("brommander.maxTurns", "25");
        }
        String dataDir = BridgeMain.defaultDataDir();
        List<String[]> runs = new ArrayList<>();
        for (String pair : pairs) {
            String[] parts = pair.split(":");
            if (parts.length != 2) {
                System.err.println("Bad pair (expected Human:Ai): " + pair);
                System.exit(2);
            }
            String humanPath = resolve(parts[0].trim(), dataDir);
            String aiPath = resolve(parts[1].trim(), dataDir);
            if (humanPath == null || aiPath == null) {
                System.err.println("Deck not found for pair: " + pair);
                System.exit(2);
            }
            for (int s = 0; s < seeds; s++) {
                runs.add(new String[]{parts[0].trim(), parts[1].trim(), humanPath, aiPath, String.valueOf(seed0 + s)});
            }
        }

        int port = BridgeServer.findFreePort();
        BridgeServer server = new BridgeServer(port, dataDir);
        server.ensureCardDatabase();
        server.start();
        if (!server.awaitStarted(10)) {
            System.out.println("FAIL: server did not start");
            System.exit(1);
        }
        int checks = 0;
        int failed = 0;
        List<String> failures = new ArrayList<>();
        try {
            // Embedded diagnostics/fault checks reuse this server + card scan so
            // the Java regression step pays for the XMage startup only once.
            System.out.println("--- embedded diagnostics/fault checks ---");
            java.nio.file.Path tempDiag = java.nio.file.Files.createTempDirectory("brommander-matrix-fault-");
            try {
                int[] faultResult = BridgeFaultTest.runChecks(server, port, tempDiag);
                checks += faultResult[0];
                failed += faultResult[1];
                if (faultResult[1] > 0) {
                    failures.add("embedded diagnostics/fault checks: " + faultResult[1] + " failed");
                }
            } finally {
                try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(tempDiag)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try {
                            java.nio.file.Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
                } catch (Exception ignore) {
                    // best-effort temp cleanup
                }
            }
            for (String[] run : runs) {
                String humanDeck = run[0];
                String aiDeck = run[1];
                long seed = Long.parseLong(run[4]);
                String label = humanDeck + " vs " + aiDeck + " (seed " + seed + ")";
                System.out.println("--- " + label + " ---");
                long t0 = System.nanoTime();
                RandomUtil.setSeed(seed);
                BridgeAutoClient client = new BridgeAutoClient(new URI("ws://127.0.0.1:" + port + "/"));
                String failure = null;
                boolean over = false;
                JsonObject overMsg = null;
                Map<String, Integer> counts = new TreeMap<>();
                int logCount = 0;
                List<String> errors = new ArrayList<>();
                List<String> recentLogs = new ArrayList<>();
                List<String> allLogs = new ArrayList<>();
                String gameId = "";
                try {
                    if (!client.connectBlocking(10, TimeUnit.SECONDS)) {
                        failure = "could not connect to bridge";
                    } else {
                        JsonObject start = new JsonObject();
                        start.addProperty("type", "start_game");
                        start.addProperty("humanDeck", run[2]);
                        start.addProperty("aiDeck", run[3]);
                        client.send(BridgeJson.GSON.toJson(start));
                        if (!client.gameStarted.await(30, TimeUnit.SECONDS)) {
                            failure = "no game_started";
                        } else {
                            gameId = client.gameId;
                            over = client.gameOver.await(timeoutSec, TimeUnit.SECONDS);
                            if (!over) {
                                failure = "game did not finish within " + timeoutSec + "s";
                            }
                        }
                        overMsg = client.gameOverMsg;
                        synchronized (client.statsLock) {
                            counts.putAll(client.queryCounts);
                            logCount = client.logCount;
                            errors.addAll(client.errors);
                            recentLogs.addAll(client.recentLogs);
                            allLogs.addAll(client.allLogs);
                        }
                    }
                } finally {
                    try {
                        client.closeBlocking();
                    } catch (Throwable ignore) {
                    }
                }
                double secs = (System.nanoTime() - t0) / 1e9;
                // Wait for the closed client's session/game thread to settle so
                // the next start_game is accepted instead of seeing game_running.
                long settleDeadline = System.currentTimeMillis() + 15000;
                BridgeSession active = server.currentSession();
                if (active != null && !active.isFinished()) {
                    active.abort();
                }
                while (System.currentTimeMillis() < settleDeadline) {
                    active = server.currentSession();
                    if (active == null || active.isFinished()) {
                        break;
                    }
                    Thread.sleep(50);
                }
                Thread.sleep(120);
                boolean checksForGame = true;
                if (failure == null && overMsg == null) {
                    failure = "game_over message missing";
                }
                if (failure == null) {
                    boolean endedFlag = overMsg.has("ended") && overMsg.get("ended").getAsBoolean();
                    int stopTurn = Integer.getInteger("brommander.maxTurns", 80);
                    int turnsSeen = overMsg.has("turns") ? overMsg.get("turns").getAsInt() : 0;
                    // Hitting the configured safety turn cap is a clean stop, not a failure.
                    boolean hitTurnCap = turnsSeen >= stopTurn;
                    if (!endedFlag && !hitTurnCap) {
                        failure = "game did not report ended=true";
                    }
                }
                if (errors.isEmpty()) {
                    checks++;
                } else {
                    failed++;
                    checksForGame = false;
                    if (failure == null) {
                        failure = "protocol errors: " + errors;
                    }
                }
                String repeat = repeatedLogLine(allLogs);
                if (repeat == null) {
                    checks++;
                } else {
                    failed++;
                    checksForGame = false;
                    if (failure == null) {
                        failure = "runaway repeated log line: " + repeat;
                    }
                }
                if (failure == null && overMsg != null && overMsg.has("error")) {
                    failed++;
                    checksForGame = false;
                    failure = "game_over carried error: " + overMsg.get("error");
                }
                if (failure == null) {
                    checks++;
                } else {
                    if (checksForGame) {
                        failed++;
                    }
                    failures.add(label + " [" + gameId + "]: " + failure);
                }
                String summary = overMsg == null ? "no game_over"
                        : "ended=" + overMsg.get("ended") + " turns=" + overMsg.get("turns")
                        + " winner=" + BridgeJson.s(String.valueOf(overMsg.get("winnerName")))
                        + " result=" + BridgeJson.s(String.valueOf(overMsg.get("resultText")));
                System.out.printf(Locale.ROOT, "  %s  %.1fs  %s%n", failure == null ? "PASS" : "FAIL", secs, summary);
                System.out.println("  queries=" + counts + " logLines=" + logCount + " errors=" + errors.size());
                if (failure != null) {
                    System.out.println("  reason: " + failure);
                    if (overMsg != null && overMsg.has("error")) {
                        System.out.println("  game_over.error: " + overMsg.get("error"));
                    }
                    int from = Math.max(0, recentLogs.size() - 20);
                    System.out.println("  recent log:");
                    for (int i = from; i < recentLogs.size(); i++) {
                        System.out.println("    " + recentLogs.get(i));
                    }
                    System.out.println("  session log: " + com.brommander.bridge.Diagnostics.latestSessionForGame(gameId));
                }
                Thread.sleep(150);
            }
        } finally {
            server.shutdown();
        }
        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        if (failed > 0) {
            for (String f : failures) {
                System.out.println("  FAILED: " + f);
            }
            System.out.println("BRIDGE AI MATRIX TEST FAILED");
            System.exit(1);
        }
        System.out.println("BRIDGE AI MATRIX TEST PASSED");
        System.exit(0);
    }

    /** Finds a normalized log line repeated 8+ times in one game (runaway loop heuristic). */
    static String repeatedLogLine(List<String> logs) {
        if (logs == null || logs.isEmpty()) {
            return null;
        }
        LogLoopGuard guard = new LogLoopGuard(12, Long.MAX_VALUE / 4);
        long t = 0L;
        for (String line : logs) {
            if (guard.observe(line, ++t)) {
                return line;
            }
        }
        return null;
    }

    private static String resolve(String ref, String dataDir) {
        java.io.File direct = new java.io.File(ref);
        if (direct.isFile()) {
            return direct.getAbsolutePath();
        }
        String withJson = ref.toLowerCase(Locale.ROOT).endsWith(".json") ? ref : ref + ".json";
        java.io.File inData = new java.io.File(dataDir, withJson);
        return inData.isFile() ? inData.getAbsolutePath() : null;
    }
}
