package com.brommander.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.cards.repository.CardScanner;
import org.apache.log4j.Logger;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Local WebSocket endpoint for the Godot client. One client and one game at a
 * time. All game logic runs inside XMage in this same JVM.
 */
public final class BridgeServer extends WebSocketServer {

    private static final Logger LOGGER = Logger.getLogger(BridgeServer.class);
    private static final int PROTOCOL_VERSION = 1;

    private final String dataDir;
    private final Object sendLock = new Object();
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private volatile WebSocket client;
    private volatile BridgeSession session;
    private volatile boolean scanningStarted;

    public BridgeServer(int port, String dataDir) {
        super(new InetSocketAddress("127.0.0.1", port));
        this.dataDir = dataDir;
        setReuseAddr(true);
        setConnectionLostTimeout(0);
        setTcpNoDelay(true);
    }

    public static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Scans all XMage card sets into bridge/db once per JVM. */
    public synchronized void ensureCardDatabase() {
        if (scanningStarted) {
            return;
        }
        scanningStarted = true;
        long started = System.nanoTime();
        List<String> errors = new ArrayList<>();
        CardScanner.scan(errors);
        System.out.printf("XMage card database ready in %.1fs (%d scan errors)%n",
                (System.nanoTime() - started) / 1e9, errors.size());
    }

    public boolean awaitStarted(long timeoutSec) throws InterruptedException {
        return startedLatch.await(timeoutSec, TimeUnit.SECONDS);
    }

    public boolean hasClient() {
        WebSocket c = client;
        return c != null && c.isOpen();
    }

    public BridgeSession currentSession() {
        return session;
    }

    @Override
    public void onStart() {
        System.out.println("BRIDGE_READY ws://127.0.0.1:" + getPort());
        System.out.flush();
        startedLatch.countDown();
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        WebSocket existing = client;
        if (existing != null && existing.isOpen() && existing != conn) {
            JsonObject busy = new JsonObject();
            busy.addProperty("type", "error");
            busy.addProperty("code", "client_busy");
            busy.addProperty("message", "Another client is already connected");
            conn.send(BridgeJson.GSON.toJson(busy));
            conn.close(4001, "busy");
            return;
        }
        client = conn;
        System.out.println("Bridge client connected: " + conn.getRemoteSocketAddress());
        JsonObject hello = new JsonObject();
        hello.addProperty("type", "hello");
        hello.addProperty("protocol", PROTOCOL_VERSION);
        hello.addProperty("name", "brommander-bridge");
        hello.addProperty("status", session != null && !session.isFinished() ? "in_game" : "idle");
        hello.addProperty("passClock", true);
        hello.addProperty("resolveProgress", true);
        if (session != null) {
            hello.addProperty("gameId", session.getGameId());
        }
        send(hello);
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        if (conn == client) {
            client = null;
            BridgeSession s = session;
            if (s != null && !s.isFinished()) {
                System.out.println("Bridge client disconnected; aborting active game session");
                s.abort();
            }
        }
        System.out.println("Bridge client closed: code=" + code + " reason=" + BridgeJson.s(reason) + " remote=" + remote);
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        if (conn != client) {
            return;
        }
        try {
            JsonObject msg = JsonParser.parseString(message).getAsJsonObject();
            String type = optString(msg, "type");
            if (type == null || type.isEmpty()) {
                sendError("bad_request", "Missing message type");
                return;
            }
            BridgeSession active = session;
            if (active != null && !"start_game".equals(type)) {
                active.recordInbound(msg);
            }
            switch (type) {
                case "ping": {
                    JsonObject pong = new JsonObject();
                    pong.addProperty("type", "pong");
                    if (msg.has("time")) {
                        pong.add("time", msg.get("time"));
                    }
                    send(pong);
                    break;
                }
                case "start_game":
                    handleStartGame(msg);
                    break;
                case "response_uuid": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.respondUuid(optString(msg, "queryId"), optString(msg, "value", "uuid"));
                    }
                    break;
                }
                case "response_boolean": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        JsonElement v = msg.has("value") ? msg.get("value") : msg.get("boolean");
                        s.respondBoolean(optString(msg, "queryId"), v != null && v.getAsBoolean());
                    }
                    break;
                }
                case "response_string": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.respondString(optString(msg, "queryId"), optString(msg, "value", "string"));
                    }
                    break;
                }
                case "response_integer": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        JsonElement v = msg.has("value") ? msg.get("value") : msg.get("integer");
                        if (v == null) {
                            sendError("bad_integer", "Missing integer value");
                        } else {
                            s.respondInteger(optString(msg, "queryId"), v.getAsInt());
                        }
                    }
                    break;
                }
                case "response_mana": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.respondManaType(optString(msg, "queryId"), optString(msg, "value", "manaType"));
                    }
                    break;
                }
                case "player_action": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.sendPlayerAction(optString(msg, "action"));
                    }
                    break;
                }
                case "pass_intent": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.passIntent(optString(msg, "queryId"));
                    }
                    break;
                }
                case "pass_hold": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.passHold(optString(msg, "queryId"));
                    }
                    break;
                }
                case "request_resync": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.requestResync();
                    }
                    break;
                }
                case "rewind_turn": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        JsonElement tv = msg.get("turns");
                        int turns = tv != null && tv.isJsonPrimitive() ? tv.getAsInt() : 1;
                        s.rewindTurn(turns);
                    }
                    break;
                }
                case "concede": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.concede();
                    }
                    break;
                }
                case "request_zone": {
                    BridgeSession s = requireSession();
                    if (s != null) {
                        s.sendOwnLibrary(optString(msg, "requestId"), optString(msg, "zone"));
                    }
                    break;
                }
                case "stop_game": {
                    BridgeSession s = session;
                    if (s != null && !s.isFinished()) {
                        s.abort();
                    }
                    sendOk("stop_game");
                    break;
                }
                default:
                    sendError("unknown_type", "Unknown message type: " + type);
                    break;
            }
        } catch (Exception e) {
            LOGGER.warn("Bad bridge message: " + message, e);
            sendError("bad_request", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void handleStartGame(JsonObject msg) {
        BridgeSession current = session;
        if (current != null && !current.isFinished()) {
            sendError("game_running", "A game is already running");
            return;
        }
        String humanRef = optString(msg, "humanDeck");
        String aiRef = optString(msg, "aiDeck");
        if (humanRef == null || humanRef.isEmpty()) {
            humanRef = "Yuna_Liv";
        }
        if (aiRef == null || aiRef.isEmpty()) {
            aiRef = "Prosper_KG";
        }
        String humanPath = resolveDeckPath(humanRef);
        String aiPath = resolveDeckPath(aiRef);
        if (humanPath == null || aiPath == null) {
            sendError("deck_not_found", "Could not resolve deck(s): " + humanRef + " / " + aiRef + " (data dir " + dataDir + ")");
            return;
        }
        try {
            ensureCardDatabase();
            BridgeSession s = new BridgeSession(this::send, humanPath, aiPath);
            session = s;
            s.start();
            s.recordInbound(msg);
            System.out.println("Started bridge game " + s.getGameId() + " [" + humanRef + " vs " + aiRef + "]");
        } catch (Throwable t) {
            LOGGER.error("Could not start game", t);
            sendError("start_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private BridgeSession requireSession() {
        BridgeSession s = session;
        if (s == null || !s.isStarted()) {
            sendError("not_started", "No game is running; send start_game first");
            return null;
        }
        return s;
    }

    private String resolveDeckPath(String ref) {
        if (ref == null || ref.isEmpty()) {
            return null;
        }
        File direct = new File(ref);
        if (direct.isFile()) {
            return direct.getAbsolutePath();
        }
        String withJson = ref.toLowerCase().endsWith(".json") ? ref : ref + ".json";
        File inData = new File(dataDir, withJson);
        if (inData.isFile()) {
            return inData.getAbsolutePath();
        }
        File cwdData = new File("godot/data", withJson);
        if (cwdData.isFile()) {
            return cwdData.getAbsolutePath();
        }
        return null;
    }

    private static String optString(JsonObject o, String... keys) {
        for (String key : keys) {
            JsonElement e = o.get(key);
            if (e != null && !e.isJsonNull()) {
                return e.getAsString();
            }
        }
        return null;
    }

    private void sendOk(String what) {
        JsonObject ok = new JsonObject();
        ok.addProperty("type", "ok");
        ok.addProperty("for", what);
        send(ok);
    }

    private void sendError(String code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("type", "error");
        err.addProperty("code", code);
        err.addProperty("message", BridgeJson.s(message));
        send(err);
    }

    public void send(JsonObject message) {
        WebSocket c = client;
        if (c == null || !c.isOpen()) {
            return;
        }
        String text = BridgeJson.GSON.toJson(message);
        synchronized (sendLock) {
            try {
                c.send(text);
            } catch (Throwable t) {
                LOGGER.warn("Failed to send message to client: " + t);
            }
        }
    }

    public void shutdown() {
        BridgeSession s = session;
        if (s != null) {
            s.abort();
        }
        WebSocket c = client;
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
        try {
            stop(1000);
        } catch (Throwable ignore) {
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        if (conn == null) {
            LOGGER.warn("Bridge server error: " + ex);
            System.err.println("Bridge server error: " + ex);
        } else {
            LOGGER.warn("Bridge client error: " + ex);
        }
    }
}
