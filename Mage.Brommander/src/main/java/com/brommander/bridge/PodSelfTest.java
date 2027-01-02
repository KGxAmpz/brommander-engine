package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * End-to-end self-test for the direct-IP online pod backend: starts a real
 * PodServer on a free loopback port, rejects a bad room key, connects a host
 * plus joiners through the encrypted invite-code handshake, runs the lobby
 * (deck pick + ready + host start), plays a full CommanderFreeForAll game with
 * every seat driven by a scripted human, checks hidden information, and
 * asserts a consistent game_over.
 *
 * Run from bridge/ (optionally pass the player count, 2-4):
 *   mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.PodSelfTest" "-Dexec.args=3"
 *
 * <p>The scripted seat is deliberately simple (play lands, cast what it can
 * pay for, attack with everything, keep opening hands). Its guards exist so a
 * single odd prompt can never spin the driver: answers to "Pass anyway?" are
 * always Yes, Multikicker extras are declined, a question that fails its mana
 * payment is declined when it returns, each playable object is tried at most
 * once per turn, the same question asked more than six times in one turn is
 * declined, and a client that exceeds 8000 queries aborts the run instead of
 * hanging. Add {@code -Dpodself.debug=true} to print the first ASK / PLAY_MANA
 * decisions.</p>
 */
public final class PodSelfTest {

    private static final Pattern BRACE_GROUP = Pattern.compile("\\{([^}]+)}");
    private static final String[] DECKS = {"Yuna_Liv", "Kiril_Scrappy", "Ranar_Rainbow", "Prosper_KG"};
    private static final String[] NAMES = {"HostKyle", "Liv", "Rains", "Rauss"};

    private PodSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== POD SELF TEST ==");
        int players = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        if (players < 2 || players > 4) {
            System.out.println("Player count must be 2-4");
            System.exit(2);
            return;
        }
        String dataDir = BridgeMain.defaultDataDir();
        int port = BridgeServer.findFreePort();
        long t0 = System.nanoTime();
        PodServer server = new PodServer(port, "127.0.0.1", dataDir);
        server.ensureCardDatabase();
        server.start();
        if (!server.awaitStarted(10)) {
            System.out.println("FAIL: pod server did not start");
            System.exit(1);
            return;
        }
        String uri = "ws://127.0.0.1:" + port + "/";
        System.out.println("Pod server: room=" + server.getRoomId() + " " + uri + " (simulating " + players + " players)");

        boolean pass = true;

        // --- 1. A wrong room key must be turned away before any game data flows.
        PodTestClient bad = new PodTestClient(URI.create(uri), server.getRoomId(),
                PodCrypto.b64u(PodCrypto.randomBytes(32)), null, null, "Intruder", DECKS[0], false);
        bad.connectBlocking(5, TimeUnit.SECONDS);
        bad.authDone.await(5, TimeUnit.SECONDS);
        pass &= check(bad.authError != null && "auth_failed".equals(optString(bad.authError, "code")),
                "client with a wrong room key is rejected (" + (bad.authError != null ? bad.authError.toString() : "no reply") + ")");
        pass &= check(!bad.authed && bad.seat == -1, "rejected client has no seat");
        try {
            bad.closeBlocking();
        } catch (Throwable ignore) {
        }

        // --- 2. Real clients: host (has hostToken from the local host-info) + joiners (invite code only).
        List<PodTestClient> clients = new ArrayList<>();
        PodTestClient host = new PodTestClient(URI.create(uri), server.getRoomId(), server.getRoomKeyB64(),
                null, server.getHostToken(), NAMES[0], DECKS[0], true);
        clients.add(host);
        for (int i = 1; i < players; i++) {
            clients.add(new PodTestClient(URI.create(uri), server.getRoomId(), server.getRoomKeyB64(),
                    null, null, NAMES[i], DECKS[i], false));
        }
        for (PodTestClient c : clients) {
            c.connectBlocking(5, TimeUnit.SECONDS);
        }
        boolean allAuthed = true;
        for (PodTestClient c : clients) {
            allAuthed &= c.authDone.await(8, TimeUnit.SECONDS) && c.authed;
        }
        pass &= check(allAuthed, "all " + players + " clients completed the encrypted auth handshake");
        if (!allAuthed) {
            for (PodTestClient c : clients) {
                System.out.println("  " + c.playerName + " authed=" + c.authed + " authError=" + c.authError + " errors=" + c.errors);
            }
            stop(clients, server, 1);
            return;
        }
        // Distinct seats and exactly one host (the one that presented hostToken).
        Set<Integer> seatIds = new HashSet<>();
        int hostCount = 0;
        for (PodTestClient c : clients) {
            seatIds.add(c.seat);
            if (c.isHost) {
                hostCount++;
            }
        }
        pass &= check(seatIds.size() == players, "each client got its own seat (" + seatIds + ")");
        pass &= check(hostCount == 1 && host.isHost, "only the client with the host token is host");

        // Joiners pick decks + ready up automatically from lobby broadcasts; wait for it.
        long lobbyDeadline = System.currentTimeMillis() + 10000;
        boolean lobbyReady = false;
        while (System.currentTimeMillis() < lobbyDeadline) {
            JsonObject lobby = host.lastLobby;
            if (lobby != null) {
                int connected = 0;
                int ready = 0;
                for (JsonElement e : lobby.getAsJsonArray("seats")) {
                    JsonObject s = e.getAsJsonObject();
                    if (optBool(s, "connected")) {
                        connected++;
                        if (optBool(s, "ready") || optBool(s, "isHost")) {
                            ready++;
                        }
                    }
                }
                if (connected == players && ready == players) {
                    lobbyReady = true;
                    break;
                }
            }
            Thread.sleep(50);
        }
        pass &= check(lobbyReady, "all seats picked a deck and ready-upped in the lobby");
        for (PodTestClient c : clients) {
            pass &= check(!c.deckId.isEmpty(), c.playerName + " is seated with deck " + c.deckId);
        }

        // A joiner may not start the pod; the host can.
        PodTestClient joiner = clients.get(1);
        joiner.sendEncrypted(msg("start_game"));
        Thread.sleep(300);
        boolean joinerRejected = false;
        for (String e : joiner.errors) {
            if (e.contains("not_host")) {
                joinerRejected = true;
            }
        }
        pass &= check(joinerRejected, "non-host start_game is rejected with not_host");

        joiner.errors.clear();
        host.errors.clear();
        for (PodTestClient c : clients) {
            c.gameOver.await(1, TimeUnit.MILLISECONDS);
        }
        host.sendEncrypted(msg("start_game"));
        boolean started = true;
        for (PodTestClient c : clients) {
            started &= c.gameStarted.await(15, TimeUnit.SECONDS);
        }
        pass &= check(started, "host start_game produced game_started for every seat");
        if (!started) {
            stop(clients, server, 1);
            return;
        }
        long gStart = System.nanoTime();
        long waitDeadline = System.currentTimeMillis() + 240_000;
        long lastProgress = 0;
        while (System.currentTimeMillis() < waitDeadline) {
            boolean allOver = true;
            for (PodTestClient c : clients) {
                if (c.gameOverMsg == null) {
                    allOver = false;
                    break;
                }
            }
            if (allOver) {
                break;
            }
            // A scripted driver that keeps answering the same prompt would otherwise
            // spin until the deadline; fail fast and say who got stuck on what.
            PodTestClient runaway = null;
            for (PodTestClient c : clients) {
                if (c.queryCount > 8000) {
                    runaway = c;
                    break;
                }
            }
            if (runaway != null) {
                System.out.println("    runaway scripted client " + runaway.playerName + " (" + runaway.queryCount
                        + " queries, last=" + runaway.lastQueryType + ", turn=" + runaway.lastTurn + ") - aborting");
                break;
            }

            if (System.currentTimeMillis() - lastProgress > 15000) {
                lastProgress = System.currentTimeMillis();
                StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, "    ... %.0fs ", (System.nanoTime() - gStart) / 1e9));
                for (PodTestClient c : clients) {
                    sb.append(c.playerName).append('=').append(c.queryCount).append("q last=")
                            .append(c.lastQueryType).append(" turn=").append(c.lastTurn).append(" errors=").append(c.errors.size()).append(' ');
                }
                System.out.println(sb);
            }
            Thread.sleep(200);
        }
        boolean over = true;
        for (PodTestClient c : clients) {
            over &= c.gameOverMsg != null;
        }
        pass &= check(over, String.format(Locale.ROOT, "game reached game_over for every seat (%.1fs)", (System.nanoTime() - gStart) / 1e9));

        // --- 3. Inspect results.
        String winnerName = null;
        String winnerPlayerId = null;
        int winners = 0;
        for (PodTestClient c : clients) {
            JsonObject go = c.gameOverMsg;
            if (go == null) {
                pass &= check(false, c.playerName + " received no game_over");
                continue;
            }
            pass &= check(optBool(go, "ended"), c.playerName + " game_over ended=true");
            if (optBool(go, "youWon")) {
                winners++;
            }
            winnerName = optString(go, "winnerName");
            winnerPlayerId = optString(go, "winnerPlayerId");
        }
        pass &= check(winners == 1, "exactly one seat reports youWon=true (got " + winners + ")");
        pass &= check(winnerPlayerId != null && !winnerPlayerId.isEmpty(), "game_over names a winner: " + winnerName);
        for (PodTestClient c : clients) {
            if (c.gameOverMsg != null) {
                pass &= check(winnerPlayerId != null && (winnerPlayerId.equals(optString(c.gameOverMsg, "yourPlayerId")) == optBool(c.gameOverMsg, "youWon")),
                        c.playerName + " youWon matches winnerPlayerId");
            }
        }
        // No protocol errors anywhere, and everyone actually played.
        for (PodTestClient c : clients) {
            pass &= check(c.errors.isEmpty(), c.playerName + " had no protocol errors " + (c.errors.isEmpty() ? "" : c.errors.toString()));
            pass &= check(c.queryCount > 20, c.playerName + " answered real queries (" + c.queryCount + ": " + c.queryCounts + ")");
        }
        pass &= check(host.queryCounts.containsKey("PLAY_MANA") || clients.get(1).queryCounts.containsKey("PLAY_MANA")
                || clients.get(1).queryCounts.containsKey("SELECT"), "game exercised play mana / priority prompts");

        // --- 4. Hidden information: no client's first state may contain another seat's hand card ids.
        int leaks = 0;
        for (PodTestClient a : clients) {
            if (a.firstStateText == null) {
                pass &= check(false, a.playerName + " recorded no initial state");
                continue;
            }
            for (PodTestClient b : clients) {
                if (a == b) {
                    continue;
                }
                for (String id : b.firstHandIds) {
                    if (a.firstStateText.contains(id)) {
                        leaks++;
                    }
                }
            }
            int handCount = -1;
            for (JsonElement pe : a.firstState.getAsJsonArray("players")) {
                JsonObject p = pe.getAsJsonObject();
                if (optString(p, "id", "").equals(a.playerId)) {
                    handCount = p.get("handCount").getAsInt();
                }
            }
            pass &= check(a.firstHandIds.size() == 7 && handCount == 7,
                    a.playerName + " sees own 7-card hand (myHand=" + a.firstHandIds.size() + ", handCount=" + handCount + ")");
        }
        pass &= check(leaks == 0, "no seat's state leaked another seat's opening-hand card ids (leaks=" + leaks + ")");

        // --- 5. Rematch after the game: host can start again from the finished lobby.
        boolean finishedLobby = false;
        long relDeadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < relDeadline) {
            JsonObject lobby = host.lastLobby;
            if (lobby != null && "finished".equals(optString(lobby, "phase"))) {
                finishedLobby = true;
                break;
            }
            Thread.sleep(50);
        }
        pass &= check(finishedLobby, "pod server returns to a finished lobby after game over");

        // --- 6. Rematch right from the finished lobby: the seats are still
        // connected on the result overlay (no Ready button there), so the host's
        // start_game must start a fresh game for both without readying up again.
        int hostStartsBefore = host.gameStartCount;
        int guestStartsBefore = clients.get(1).gameStartCount;
        int errorsBefore = host.errors.size() + clients.get(1).errors.size();
        host.sendEncrypted(msg("start_game"));
        boolean rematchStarted = false;
        long rematchDeadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < rematchDeadline) {
            if (host.gameStartCount > hostStartsBefore && clients.get(1).gameStartCount > guestStartsBefore) {
                rematchStarted = true;
                break;
            }
            Thread.sleep(50);
        }
        pass &= check(rematchStarted, "rematch: host start_game after the finished game starts a new game for every connected seat without re-readying");
        pass &= check(host.errors.size() + clients.get(1).errors.size() == errorsBefore,
                "rematch start raised no protocol errors " + (host.errors.size() + clients.get(1).errors.size() == errorsBefore ? "" : host.errors + " / " + clients.get(1).errors));

        System.out.println("== RESULT: " + (pass ? "POD SELF TEST PASSED" : "POD SELF TEST FAILED")
                + String.format(Locale.ROOT, " (%.1fs) ==", (System.nanoTime() - t0) / 1e9));
        stop(clients, server, pass ? 0 : 1);
    }

    private static void stop(List<PodTestClient> clients, PodServer server, int code) {
        for (PodTestClient c : clients) {
            try {
                c.closeBlocking();
            } catch (Throwable ignore) {
            }
        }
        try {
            server.shutdown();
        } catch (Throwable ignore) {
        }
        System.exit(code);
    }

    private static boolean check(boolean cond, String label) {
        System.out.println((cond ? "  ok   " : "  FAIL ") + label);
        return cond;
    }

    private static JsonObject msg(String type) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        return o;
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

    /**
     * Scripted pod seat: authenticates with the invite-code room key, speaks
     * the encrypted frame protocol, auto-picks a deck + readies up, and answers
     * every XMage prompt with simple deterministic heuristics.
     */
    private static final class PodTestClient extends WebSocketClient {
        final String playerName;
        final String roomId;
        final byte[] roomKey;
        final String token;
        final String hostToken;
        final String deckToPick;
        final boolean autoReady;
        final CountDownLatch authDone = new CountDownLatch(1);
        final CountDownLatch gameStarted = new CountDownLatch(1);
        final CountDownLatch gameOver = new CountDownLatch(1);

        boolean authed;
        JsonObject authError;
        int seat = -1;
        boolean isHost;
        String seatToken = "";
        String playerId = "";
        String deckId = "";
        String name = "";
        byte[] cnonce;
        byte[] c2sEnc, c2sMac, s2cEnc, s2cMac;
        long sendSeq = 0;
        long recvSeq = 0;

        volatile JsonObject lastLobby;
        volatile JsonObject lastState;
        volatile JsonObject firstState;
        volatile String firstStateText;
        final List<String> firstHandIds = new ArrayList<>();
        volatile JsonObject firstQuery;
        volatile String lastQueryType = "";
        volatile int lastTurn = 0;
        int queryCount = 0;
        int askSeen = 0;
        final Map<String, Integer> queryCounts = new LinkedHashMap<>();
        final List<String> errors = new ArrayList<>();
        final List<String> recentLogs = new ArrayList<>();
        volatile JsonObject gameOverMsg;
        volatile int gameStartCount;

        // Driver state
        private final Set<String> attemptedThisTurn = new HashSet<>();
        private final Set<String> abandonedThisTurn = new HashSet<>();
        private int turnQueryCount = 0;
        private boolean conceded;
        private int dbgManaPrints = 0;
        private String lastPriorityPick = "";
        private int driverTurn = -1;
        private final Set<String> triedManaSources = new HashSet<>();
        private final List<String> pendingManaNeeds = new ArrayList<>();
        /** Upper bound on mana sources tried for one cast/payment, so a weird source can never loop. */
        private static final int MAX_MANA_TAPS_PER_PAYMENT = 30;
        private int consecutiveAsks = 0;
        private boolean lastAskAnswer = false;
        private String lastAskKey = "";
        private final Set<String> failedAskKeys = new HashSet<>();
        private final Map<String, Integer> askCountThisTurn = new HashMap<>();
        private int dbgAskPrints = 0;
        private boolean attackersSpecialUsed;
        private String gameDeckRequested = "";
        private boolean readySent;

        PodTestClient(URI uri, String roomId, String roomKeyB64, String token, String hostToken,
                      String name, String deckToPick, boolean isHostToken) {
            super(uri);
            this.playerName = name;
            this.roomId = roomId;
            this.roomKey = PodCrypto.b64uDecode(roomKeyB64);
            this.token = token;
            this.hostToken = hostToken;
            this.deckToPick = deckToPick;
            this.autoReady = !isHostToken;
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            try {
                cnonce = PodCrypto.randomBytes(PodCrypto.NONCE_LEN);
                JsonObject a = new JsonObject();
                a.addProperty("type", "auth");
                a.addProperty("v", 1);
                a.addProperty("room", roomId);
                a.addProperty("name", playerName);
                a.addProperty("nonce", PodCrypto.b64u(cnonce));
                a.addProperty("proof", PodCrypto.b64u(PodCrypto.clientProof(roomKey, roomId, cnonce)));
                if (token != null && !token.isEmpty()) {
                    a.addProperty("token", token);
                }
                if (hostToken != null && !hostToken.isEmpty()) {
                    a.addProperty("hostToken", hostToken);
                }
                send(BridgeJson.GSON.toJson(a));
            } catch (Throwable t) {
                errors.add("onOpen: " + t);
            }
        }

        @Override
        public void onMessage(String message) {
            try {
                if (!authed) {
                    JsonObject m = JsonParser.parseString(message).getAsJsonObject();
                    String t = optString(m, "type", "");
                    if ("auth_error".equals(t)) {
                        authError = m;
                        authDone.countDown();
                        return;
                    }
                    if (!"auth_ok".equals(t)) {
                        errors.add("unexpected pre-auth message: " + t);
                        authDone.countDown();
                        return;
                    }
                    byte[] snonce = PodCrypto.b64uDecode(optString(m, "nonce", ""));
                    byte[] expected = PodCrypto.serverProof(roomKey, roomId, cnonce, snonce);
                    byte[] got = PodCrypto.b64uDecode(optString(m, "proof", ""));
                    if (!MessageDigest.isEqual(expected, got)) {
                        errors.add("server proof mismatch");
                        authDone.countDown();
                        return;
                    }
                    PodCrypto.SessionKeys k = PodCrypto.deriveKeys(roomKey, cnonce, snonce);
                    c2sEnc = k.c2sEnc;
                    c2sMac = k.c2sMac;
                    s2cEnc = k.s2cEnc;
                    s2cMac = k.s2cMac;
                    seat = m.get("seat").getAsInt();
                    isHost = optBool(m, "isHost");
                    seatToken = optString(m, "token", "");
                    authed = true;
                    authDone.countDown();
                    return;
                }
                byte[] env = PodCrypto.unframe(message);
                byte[] plain;
                synchronized (this) {
                    plain = PodCrypto.open(s2cEnc, s2cMac, recvSeq, env);
                    recvSeq++;
                }
                if (plain == null) {
                    errors.add("bad encrypted frame");
                    return;
                }
                JsonObject m = JsonParser.parseString(new String(plain, StandardCharsets.UTF_8)).getAsJsonObject();
                handle(m);
            } catch (Throwable t) {
                errors.add("onMessage: " + t);
            }
        }

        private void handle(JsonObject m) {
            String t = optString(m, "type", "");
            switch (t) {
                case "lobby":
                    lastLobby = m;
                    handleLobby(m);
                    break;
                case "game_started":
                    gameStartCount++;
                    playerId = optString(m, "yourPlayerId", "");
                    attackersSpecialUsed = false;
                    attemptedThisTurn.clear();
                    triedManaSources.clear();
                    consecutiveAsks = 0;
                    lastAskAnswer = false;
                    lastAskKey = "";
                    failedAskKeys.clear();
                    askCountThisTurn.clear();
                    turnQueryCount = 0;
                    conceded = false;
                    gameStarted.countDown();
                    break;
                case "state":
                    if (m.has("state") && m.get("state").isJsonObject()) {
                        noteState(m.getAsJsonObject("state"), false);
                    }
                    break;
                case "query":
                    queryCount++;
                    JsonObject qs = m.has("state") ? m.getAsJsonObject("state") : null;
                    if (qs != null) {
                        noteState(qs, true);
                    }
                    firstQuery = firstQuery == null ? m : firstQuery;
                    // Safety valve for a prompt loop the scripted driver cannot
                    // break (repeated Pass anyway? / priority questions in one
                    // turn). Concede cleanly so the self-test still reaches a
                    // real game_over and rematch instead of spinning to 8000.
                    turnQueryCount++;
                    if (!conceded && turnQueryCount > 1200) {
                        conceded = true;
                        System.out.println("    [" + playerName + "] query guard: " + turnQueryCount
                                + " queries in turn " + lastTurn + " - conceding to end a prompt loop");
                        JsonObject c = msg("concede");
                        sendEncrypted(c);
                    }
                    handleQuery(m);
                    break;
                case "log":
                    recentLogs.add(optString(m, "message", ""));
                    if (recentLogs.size() > 60) {
                        recentLogs.remove(0);
                    }
                    break;
                case "game_over":
                    gameOverMsg = m;
                    gameOver.countDown();
                    break;
                case "error":
                    String errLine = optString(m, "code", "?") + ": " + optString(m, "message", "");
                    errors.add(errLine);
                    System.out.println("  [" + playerName + " seat " + seat + "] server error: " + errLine);
                    break;
                case "ping": {
                    JsonObject pong = msg("pong");
                    if (m.has("time")) {
                        pong.add("time", m.get("time"));
                    }
                    sendEncrypted(pong);
                    break;
                }
                case "seat_status":
                case "pong":
                case "pass_timer":
                case "session_ended":
                    break;
                default:
                    errors.add("unknown server message: " + t);
            }
        }

        private void noteState(JsonObject st, boolean fromQuery) {
            lastState = st;
            if (firstState == null && st.has("myHand") && st.get("myHand").isJsonArray()) {
                JsonArray hand = st.getAsJsonArray("myHand");
                if (hand.size() > 0) {
                    firstState = st.deepCopy();
                    firstStateText = st.toString();
                    for (JsonElement ce : hand) {
                        firstHandIds.add(optString(ce.getAsJsonObject(), "id", ""));
                    }
                }
            }
        }

        private void handleLobby(JsonObject lobby) {
            JsonArray seats = lobby.getAsJsonArray("seats");
            for (JsonElement e : seats) {
                JsonObject s = e.getAsJsonObject();
                if (s.get("seat").getAsInt() == seat) {
                    if (optString(s, "name", "").length() > 0) {
                        name = optString(s, "name");
                    }
                    String curDeck = optString(s, "deckId", "");
                    boolean ready = optBool(s, "ready");
                    if (curDeck.isEmpty() && !deckToPick.equals(gameDeckRequested)
                            && "lobby".equals(optString(lobby, "phase", "lobby"))) {
                        gameDeckRequested = deckToPick;
                        JsonObject m = msg("set_profile");
                        m.addProperty("deckId", deckToPick);
                        sendEncrypted(m);
                    } else if (!curDeck.isEmpty()) {
                        deckId = curDeck;
                    }
                    if (autoReady && !deckId.isEmpty() && !ready && !readySent
                            && "lobby".equals(optString(lobby, "phase", "lobby"))) {
                        readySent = true;
                        JsonObject m = msg("set_ready");
                        m.addProperty("ready", true);
                        sendEncrypted(m);
                    }
                    break;
                }
            }
        }

        synchronized void sendEncrypted(JsonObject m) {
            if (!authed) {
                return;
            }
            try {
                byte[] plain = BridgeJson.utf8(BridgeJson.GSON.toJson(m));
                byte[] env = PodCrypto.seal(c2sEnc, c2sMac, sendSeq & 0xFFFFFFFFL, plain);
                sendSeq++;
                send(PodCrypto.frame(env));
            } catch (Throwable t) {
                errors.add("send: " + t);
            }
        }

        private void replyUuid(String qid, String value) {
            JsonObject r = msg("response_uuid");
            r.addProperty("queryId", qid);
            r.addProperty("value", value);
            sendEncrypted(r);
        }

        private void replyBool(String qid, boolean value) {
            JsonObject r = msg("response_boolean");
            r.addProperty("queryId", qid);
            r.addProperty("value", value);
            sendEncrypted(r);
        }

        private void replyString(String qid, String value) {
            JsonObject r = msg("response_string");
            r.addProperty("queryId", qid);
            r.addProperty("value", value);
            sendEncrypted(r);
        }

        private void replyInt(String qid, int value) {
            JsonObject r = msg("response_integer");
            r.addProperty("queryId", qid);
            r.addProperty("value", value);
            sendEncrypted(r);
        }

        private void handleQuery(JsonObject q) {
            String qid = optString(q, "id", "");
            String qt = optString(q, "queryType", "");
            String rt = optString(q, "responseType", "");
            lastQueryType = qt + (rt.isEmpty() ? "" : "/" + rt);
            if ("ASK".equals(qt)) {
                synchronized (this) {
                    askSeen++;
                    if (askSeen <= 2) {
                        System.out.println("    [" + playerName + "] ASK#" + askSeen + " " + qid + " msg=[" + optString(q, "message", "") + "] L=[" + optString(q, "leftButton", "") + "] R=[" + optString(q, "rightButton", "") + "] second=[" + optString(q, "secondMessage", "") + "] turn=" + lastTurn);
                    }
                }
            }
            if (q.has("state") && q.get("state").isJsonObject()) {
                JsonElement te = q.getAsJsonObject("state").get("turn");
                if (te != null) {
                    lastTurn = te.getAsInt();
                }
            }
            if (lastTurn > 0 && lastTurn != driverTurn) {
                driverTurn = lastTurn;
                turnQueryCount = 0;
                attemptedThisTurn.clear();
                abandonedThisTurn.clear();
                failedAskKeys.clear();
                askCountThisTurn.clear();
                attackersSpecialUsed = false; // "All attack" once per turn, not once per game
            }
            synchronized (queryCounts) {
                queryCounts.merge(qt, 1, Integer::sum);
            }
            if (!"ASK".equals(qt)) {
                consecutiveAsks = 0;
            }
            switch (qt) {
                case "ASK": {
                    String message = optString(q, "message", "");
                    String left = optString(q, "leftButton");
                    String right = optString(q, "rightButton");
                    boolean value;
                    String key = message + "|" + (left == null ? "" : left) + "|" + (right == null ? "" : right)
                            + "|" + optString(q, "secondMessage", "");
                    lastAskKey = key;
                    boolean realChoice = right != null && !right.isEmpty();
                    String lowMsg = message.toLowerCase(Locale.ROOT);
                    int seenThisTurn = askCountThisTurn.merge(key, 1, Integer::sum);
                    if (lowMsg.contains("mulligan")) {
                        value = false; // keep
                    } else if (lowMsg.contains("pass anyway")) {
                        value = true; // No would only ask the same question again
                    } else if (lowMsg.contains("multikicker")) {
                        value = false; // don't pay extra kicker costs (keeps every cast payable)
                    } else if (left != null && !left.isEmpty()) {
                        value = true; // left = Yes/OK
                    } else {
                        value = false;
                    }
                    if (realChoice && failedAskKeys.contains(key)) {
                        value = false; // an earlier Yes led to a payment we could not make
                    }
                    if (realChoice && seenThisTurn > 6 && !lowMsg.contains("pass anyway")) {
                        // The same optional question keeps coming back this turn (a
                        // trigger chain that retriggers itself): decline from now on.
                        if (seenThisTurn == 7) {
                            System.out.println("    [" + playerName + "] ASK guard: same question " + seenThisTurn
                                    + "x this turn - answering No: [" + message + "]");
                        }
                        value = false;
                    }
                    // Guard against a question loop: many ASK prompts in a row with
                    // no other decision in between means one of the answers is
                    // bringing the same prompt back (e.g. confirming a kicker
                    // payment that cannot be paid, or a prompt that re-asks after
                    // No). Alternate the answer from then on so one direction
                    // breaks the loop.
                    consecutiveAsks++;
                    if (consecutiveAsks > 12 && realChoice) {
                        value = !lastAskAnswer;
                        if (consecutiveAsks == 13 || consecutiveAsks == 14) {
                            System.out.println("    [" + playerName + "] ASK guard: " + consecutiveAsks
                                    + " ASK prompts in a row, answering " + (value ? "Yes" : "No") + ": [" + message + "]");
                        }
                    }
                    lastAskAnswer = value;
                    if (Boolean.getBoolean("podself.debug") && dbgAskPrints < 40 && queryCount >= 300) {
                        dbgAskPrints++;
                        System.out.println("    [DBG-ASK " + playerName + "] q=" + queryCount + " -> " + value + " msg=["
                                + message + "] L=[" + left + "] R=[" + right + "] second=[" + optString(q, "secondMessage", "") + "]");
                    }
                    replyBool(qid, value);
                    break;
                }
                case "PICK_TARGET": {
                    boolean required = optBool(q, "required");
                    if (!required) {
                        replyBool(qid, false);
                        break;
                    }
                    Set<String> chosen = new HashSet<>(stringList(q.get("chosenTargets")));
                    List<String> targets = stringList(q.get("targets"));
                    String pick = null;
                    for (String t : targets) {
                        if (!chosen.contains(t)) {
                            pick = t;
                            break;
                        }
                    }
                    if (pick == null && q.has("permIds")) {
                        for (String t : stringList(q.get("permIds"))) {
                            if (!chosen.contains(t)) {
                                pick = t;
                                break;
                            }
                        }
                    }
                    if (pick != null) {
                        replyUuid(qid, pick);
                    } else {
                        replyBool(qid, false);
                    }
                    break;
                }
                case "PICK_ABILITY":
                case "CHOOSE_ABILITY": {
                    String pick = firstAbilityId(q);
                    if (pick != null) {
                        replyUuid(qid, pick);
                    } else {
                        replyBool(qid, false);
                    }
                    break;
                }
                case "CHOOSE_MODE": {
                    String pick = null;
                    if (q.has("modes")) {
                        for (JsonElement me : q.getAsJsonArray("modes")) {
                            JsonObject mo = me.getAsJsonObject();
                            String label = optString(mo, "label", "").toLowerCase(Locale.ROOT);
                            if (!label.equals("cancel") && !label.equals("done") && !label.startsWith("cancel")) {
                                pick = optString(mo, "id");
                                break;
                            }
                        }
                    }
                    if (pick != null) {
                        replyUuid(qid, pick);
                    } else {
                        replyBool(qid, false);
                    }
                    break;
                }
                case "CHOOSE_PILE":
                    replyBool(qid, true);
                    break;
                case "CHOOSE_CHOICE": {
                    List<String> keys = stringList(q.get("choiceKeys"));
                    List<String> labels = stringList(q.get("choiceLabels"));
                    if (keys.isEmpty()) {
                        replyString(qid, "");
                        break;
                    }
                    int pick = -1;
                    for (int i = 0; i < labels.size(); i++) {
                        String low = labels.get(i).trim().toLowerCase(Locale.ROOT);
                        if (!low.equals("cancel") && !low.equals("done") && !low.startsWith("cancel")) {
                            pick = i;
                            break;
                        }
                    }
                    if (pick < 0 || pick >= keys.size()) {
                        pick = 0;
                    }
                    String value = keys.get(pick);
                    if (optBool(q, "keyChoice") && q.has("choiceLabels") && pick < labels.size()) {
                        value = keys.get(pick);
                    }
                    replyString(qid, value);
                    break;
                }
                case "SELECT": {
                    if ("attackers".equals(rt)) {
                        List<String> possible = stringList(q.get("possibleAttackers"));
                        String special = optString(q, "specialButton");
                        if (!possible.isEmpty() && special != null && !attackersSpecialUsed) {
                            attackersSpecialUsed = true;
                            replyString(qid, "special");
                        } else {
                            replyBool(qid, true);
                        }
                    } else if ("blockers".equals(rt)) {
                        replyBool(qid, false);
                    } else {
                        handlePriority(qid, q);
                    }
                    break;
                }
                case "PLAY_MANA":
                    handlePlayMana(qid, q);
                    break;
                case "PLAY_X_MANA":
                    replyBool(qid, true);
                    break;
                case "AMOUNT": {
                    int min = q.has("min") ? q.get("min").getAsInt() : 0;
                    replyInt(qid, min);
                    break;
                }
                case "MULTI_AMOUNT": {
                    String answer = optString(q, "defaultAnswer", "");
                    if (answer.isEmpty() && q.has("messages")) {
                        List<String> vals = new ArrayList<>();
                        for (JsonElement me : q.getAsJsonArray("messages")) {
                            JsonObject mo = me.getAsJsonObject();
                            vals.add(String.valueOf(mo.has("defaultValue") ? mo.get("defaultValue").getAsInt() : 0));
                        }
                        answer = String.join(" ", vals);
                    }
                    replyString(qid, answer);
                    break;
                }
                case "PERSONAL_MESSAGE":
                    break;
                default:
                    errors.add("unhandled query type " + qt);
                    System.out.println("  [" + playerName + "] UNHANDLED QUERY " + qt + ": " + q.toString().substring(0, Math.min(500, q.toString().length())));
            }
        }

        private String firstAbilityId(JsonObject q) {
            if (!q.has("abilities")) {
                return null;
            }
            for (JsonElement ae : q.getAsJsonArray("abilities")) {
                String id = optString(ae.getAsJsonObject(), "id");
                if (id != null && !id.isEmpty()) {
                    return id;
                }
            }
            return null;
        }

        private void handlePriority(String qid, JsonObject q) {
            JsonObject st = q.has("state") ? q.getAsJsonObject("state") : lastState;
            if (st == null) {
                replyBool(qid, false);
                return;
            }
            JsonObject playable = st.has("playableObjects") && st.get("playableObjects").isJsonObject()
                    ? st.getAsJsonObject("playableObjects") : new JsonObject();
            String pick = null;
            for (int pass = 0; pass < 3 && pick == null; pass++) {
                for (Map.Entry<String, JsonElement> e : playable.entrySet()) {
                    String id = e.getKey();
                    if (attemptedThisTurn.contains(id) || abandonedThisTurn.contains(id)) {
                        continue;
                    }
                    JsonObject po = e.getValue().getAsJsonObject();
                    String zone = optString(po, "zone", "");
                    String kind = optString(po, "kind", "");
                    boolean candidate;
                    if (pass == 0) {
                        candidate = "hand".equals(zone) && "land".equals(kind);
                    } else if (pass == 1) {
                        candidate = "hand".equals(zone) && "spell".equals(kind);
                    } else {
                        candidate = "command".equals(zone) && "spell".equals(kind);
                    }
                    if (candidate) {
                        pick = id;
                        break;
                    }
                }
            }
            if (pick != null) {
                attemptedThisTurn.add(pick);
                // A new cast/activation starts a new payment: try every mana source afresh.
                triedManaSources.clear();
                lastPriorityPick = pick;
                replyUuid(qid, pick);
            } else {
                lastPriorityPick = "";
                replyBool(qid, false);
            }
        }

        private List<String> parseCostNeeds(String message) {
            List<String> needs = new ArrayList<>();
            if (message == null) {
                return needs;
            }
            Matcher m = BRACE_GROUP.matcher(message);
            while (m.find()) {
                String token = m.group(1).toUpperCase(Locale.ROOT);
                for (char c : token.toCharArray()) {
                    if (c == 'W' || c == 'U' || c == 'B' || c == 'R' || c == 'G' || c == 'C') {
                        needs.add(String.valueOf(c));
                    }
                }
            }
            return needs;
        }

        private void handlePlayMana(String qid, JsonObject q) {
            String message = optString(q, "message", "");
            JsonObject st = q.has("state") ? q.getAsJsonObject("state") : lastState;
            if (st == null) {
                replyBool(qid, false);
                return;
            }
            pendingManaNeeds.clear();
            pendingManaNeeds.addAll(parseCostNeeds(message));
            boolean staged = optBool(q, "manaPaymentStaged");
            if (staged && optBool(q, "manaPaymentReady")) {
                if (Boolean.getBoolean("podself.debug")) {
                    System.out.println("    [DBG " + playerName + "] -> CONFIRM payment from floating pool");
                }
                replyBool(qid, true);
                return;
            }
            JsonArray sources = st.has("manaSources") && st.get("manaSources").isJsonArray()
                    ? st.getAsJsonArray("manaSources") : new JsonArray();
            // Tried sources are kept for the whole payment and only cleared when a
            // new cast/activation starts (handlePriority). State signatures must
            // not reset them: every tap changes the state, which used to make the
            // driver retry the same source forever when a prompt kept coming back.
            if (Boolean.getBoolean("podself.debug") && dbgManaPrints < 60) {
                dbgManaPrints++;
                StringBuilder sb = new StringBuilder();
                sb.append("    [DBG ").append(playerName).append("] turn=").append(lastTurn).append(" q=").append(queryCount)
                        .append(" tried=").append(triedManaSources.size())
                        .append(" needs=").append(pendingManaNeeds).append(" lastPick=").append(lastPriorityPick)
                        .append(" msg=[").append(message.replace('\n', ' ')).append("] sources=[");
                for (JsonElement se : sources) {
                    JsonObject src = se.getAsJsonObject();
                    sb.append(optString(src, "name", "?")).append(src.has("tapped") && src.get("tapped").getAsBoolean() ? "(tapped)" : "")
                            .append(" ab=").append(src.has("abilities") ? src.getAsJsonArray("abilities").size() : 0).append("; ");
                }
                sb.append(']');
                System.out.println(sb);
            }

            String bestId = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (JsonElement se : sources) {
                JsonObject src = se.getAsJsonObject();
                String id = optString(src, "id", "");
                if (id.isEmpty() || triedManaSources.contains(id) || !src.has("abilities")
                        || src.getAsJsonArray("abilities").size() == 0) {
                    continue;
                }
                if (staged && src.has("affordableNow") && !optBool(src, "affordableNow")) {
                    continue;
                }
                Set<String> colors = new HashSet<>();
                boolean anyColor = false;
                for (JsonElement ae : src.getAsJsonArray("abilities")) {
                    JsonObject ab = ae.getAsJsonObject();
                    if (ab.has("manaTypes")) {
                        for (String mt : stringList(ab.get("manaTypes"))) {
                            String u = mt.toUpperCase(Locale.ROOT);
                            if (u.equals("WHITE")) colors.add("W");
                            if (u.equals("BLUE")) colors.add("U");
                            if (u.equals("BLACK")) colors.add("B");
                            if (u.equals("RED")) colors.add("R");
                            if (u.equals("GREEN")) colors.add("G");
                            if (u.equals("COLORLESS")) colors.add("C");
                        }
                    }
                    if (ab.has("mana")) {
                        for (JsonElement me : ab.getAsJsonArray("mana")) {
                            JsonObject mv = me.getAsJsonObject();
                            if (mv.has("white") && mv.get("white").getAsInt() > 0) colors.add("W");
                            if (mv.has("blue") && mv.get("blue").getAsInt() > 0) colors.add("U");
                            if (mv.has("black") && mv.get("black").getAsInt() > 0) colors.add("B");
                            if (mv.has("red") && mv.get("red").getAsInt() > 0) colors.add("R");
                            if (mv.has("green") && mv.get("green").getAsInt() > 0) colors.add("G");
                            if (mv.has("colorless") && mv.get("colorless").getAsInt() > 0) colors.add("C");
                            if (mv.has("any") && mv.get("any").getAsInt() > 0) anyColor = true;
                            if (mv.has("generic") && mv.get("generic").getAsInt() > 0) anyColor = true;
                        }
                    }
                }
                if (colors.contains("W") && colors.contains("U") && colors.contains("B")
                        && colors.contains("R") && colors.contains("G")) {
                    anyColor = true;
                }
                double score = 0.0;
                int matching = 0;
                for (String need : pendingManaNeeds) {
                    if (colors.contains(need)) {
                        matching++;
                    }
                }
                if (!pendingManaNeeds.isEmpty()) {
                    if (matching > 0) {
                        score += 100.0 + matching * 10.0;
                    } else if (anyColor) {
                        score += 60.0;
                    } else if (colors.contains("C") || !colors.isEmpty()) {
                        score += 15.0;
                    }
                } else {
                    score += 10.0;
                }
                if (optBool(src, "isLand")) {
                    score += 1.0;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestId = id;
                }
            }
            if (bestId != null && triedManaSources.size() < MAX_MANA_TAPS_PER_PAYMENT) {
                triedManaSources.add(bestId);
                if (Boolean.getBoolean("podself.debug")) {
                    System.out.println("    [DBG " + playerName + "] -> tap " + bestId + " score=" + bestScore);
                }
                replyUuid(qid, bestId);
            } else {
                if (Boolean.getBoolean("podself.debug")) {
                    System.out.println("    [DBG " + playerName + "] -> CANCEL ("
                            + (bestId == null ? "no source left" : "tap cap reached") + ")");
                }
                // Payment cancelled: do not retry this spell/ability again this turn,
                // and decline the question that led here (if it comes back) instead of
                // re-entering the same unpayable payment.
                if (!lastPriorityPick.isEmpty()) {
                    abandonedThisTurn.add(lastPriorityPick);
                    lastPriorityPick = "";
                }
                if (!lastAskKey.isEmpty()) {
                    failedAskKeys.add(lastAskKey);
                }
                replyBool(qid, false);
            }
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            // Nothing: the test reports state explicitly.
        }

        @Override
        public void onError(Exception ex) {
            errors.add("socket: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }
}
