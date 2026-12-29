package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * End-to-end bridge self-test: starts the real WebSocket server, connects a
 * scripted human client, plays an entire Commander duel against the XMage AI
 * through the JSON protocol, and checks that the game finishes.
 *
 * Run from bridge/:
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeSelfTest
 */
public final class BridgeSelfTest {

    private static final Pattern BRACE_GROUP = Pattern.compile("\\{([^}]+)}");

    private BridgeSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== BRIDGE SELF TEST ==");
        String humanDeck = args.length > 0 ? args[0] : "Yuna_Liv";
        String aiDeck = args.length > 1 ? args[1] : "Prosper_KG";
        String dataDir = BridgeMain.defaultDataDir();
        String humanPath = resolve(humanDeck, dataDir);
        String aiPath = resolve(aiDeck, dataDir);
        if (humanPath == null || aiPath == null) {
            System.out.println("Deck not found: " + humanDeck + " / " + aiDeck + " (data dir " + dataDir + ")");
            System.exit(2);
            return;
        }

        long t0 = System.nanoTime();
        int port = BridgeServer.findFreePort();
        BridgeServer server = new BridgeServer(port, dataDir);
        server.ensureCardDatabase();
        server.start();
        if (!server.awaitStarted(10)) {
            System.out.println("FAIL: server did not start");
            System.exit(1);
        }
        System.out.println("Self-test connecting to ws://127.0.0.1:" + port + "/ ...");

        BridgeAutoClient client = new BridgeAutoClient(new URI("ws://127.0.0.1:" + port + "/"));
        if (!client.connectBlocking(10, TimeUnit.SECONDS)) {
            System.out.println("FAIL: could not connect");
            server.shutdown();
            System.exit(1);
            return;
        }

        JsonObject start = new JsonObject();
        start.addProperty("type", "start_game");
        start.addProperty("humanDeck", humanPath);
        start.addProperty("aiDeck", aiPath);
        client.send(BridgeJson.GSON.toJson(start));

        boolean started = client.gameStarted.await(30, TimeUnit.SECONDS);
        if (!started) {
            System.out.println("FAIL: no game_started (errors=" + client.errors + ")");
            finish(client, server, 1);
            return;
        }
        System.out.println("Game started: gameId=" + client.gameId + " human=" + client.humanId + " ai=" + client.aiId);
        boolean over = client.gameOver.await(300, TimeUnit.SECONDS);

        Map<String, Integer> countsSnapshot;
        int logCount;
        List<String> errorsSnapshot;
        synchronized (client.statsLock) {
            countsSnapshot = new TreeMap<>(client.queryCounts);
            logCount = client.logCount;
            errorsSnapshot = new ArrayList<>(client.errors);
        }
        JsonObject overMsg = client.gameOverMsg;
        System.out.println("----- SELF TEST SUMMARY -----");
        System.out.println("wall time: " + String.format(Locale.ROOT, "%.1fs", (System.nanoTime() - t0) / 1e9));
        System.out.println("game over received: " + over);
        System.out.println("query counts: " + countsSnapshot);
        System.out.println("log lines received: " + logCount);
        System.out.println("protocol errors: " + errorsSnapshot.size());
        for (String e : errorsSnapshot) {
            System.out.println("  error: " + e);
        }
        if (overMsg != null) {
            System.out.println("ended=" + overMsg.get("ended")
                    + " turns=" + overMsg.get("turns")
                    + " winner=" + overMsg.get("winnerName")
                    + " humanWon=" + overMsg.get("humanWon")
                    + " result=" + overMsg.get("resultText"));
        }
        if (client.lastState != null) {
            JsonObject st = client.lastState;
            System.out.println("last state: turn=" + st.get("turn") + " step=" + st.get("step")
                    + " gameOver=" + st.get("gameOver"));
        }
        List<String> recent = new ArrayList<>(client.recentLogs);
        int from = Math.max(0, recent.size() - 12);
        if (!recent.isEmpty()) {
            System.out.println("recent log:");
            for (int i = from; i < recent.size(); i++) {
                System.out.println("  " + recent.get(i));
            }
        }

        boolean pass = over && overMsg != null
                && overMsg.has("ended") && overMsg.get("ended").getAsBoolean()
                && errorsSnapshot.isEmpty()
                && !countsSnapshot.isEmpty();
        System.out.println(pass ? "BRIDGE SELF TEST PASSED" : "BRIDGE SELF TEST FAILED");
        finish(client, server, pass ? 0 : 1);
    }

    private static void finish(BridgeAutoClient client, BridgeServer server, int code) {
        try {
            client.closeBlocking();
        } catch (Throwable ignore) {
        }
        try {
            server.shutdown();
        } catch (Throwable ignore) {
        }
        System.exit(code);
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

    private static String optString(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() ? e.getAsString() : null;
    }

    private static String optString(JsonObject o, String key, String def) {
        String s = optString(o, key);
        return s == null ? def : s;
    }

    private static boolean optBool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() && e.getAsBoolean();
    }

    private static List<String> stringList(JsonElement e) {
        List<String> out = new ArrayList<>();
        if (e != null && e.isJsonArray()) {
            for (JsonElement item : e.getAsJsonArray()) {
                if (item != null && !item.isJsonNull()) {
                    out.add(item.getAsString());
                }
            }
        }
        return out;
    }

    private static String colorLetter(String text) {
        if (text == null) {
            return null;
        }
        String u = text.trim().toUpperCase(Locale.ROOT);
        if (u.equals("W") || u.equals("WHITE")) {
            return "W";
        }
        if (u.equals("U") || u.equals("BLUE")) {
            return "U";
        }
        if (u.equals("B") || u.equals("BLACK")) {
            return "B";
        }
        if (u.equals("R") || u.equals("RED")) {
            return "R";
        }
        if (u.equals("G") || u.equals("GREEN")) {
            return "G";
        }
        if (u.equals("C") || u.equals("COLORLESS")) {
            return "C";
        }
        return null;
    }

}