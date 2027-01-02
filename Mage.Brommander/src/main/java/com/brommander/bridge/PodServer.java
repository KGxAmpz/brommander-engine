package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.cards.repository.CardScanner;
import org.apache.log4j.Logger;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Direct-IP online pod server ("host a pod").
 *
 * <p>Unlike BridgeServer (localhost, one client, one human vs AI), this server
 * is meant to be reachable by friends: it binds the chosen interface (all
 * interfaces by default), accepts up to four clients, authenticates each one
 * with the room key from the invite code, encrypts every frame after the
 * handshake (PodCrypto), runs a lobby, and hosts a real multiplayer
 * CommanderFreeForAll game through PodSession. Each seat only ever receives
 * its own view of the game.</p>
 *
 * <p>Frames before auth_ok are plain JSON. The client's first frame must be
 * {"type":"auth","room":...,"nonce":...,"proof":...,"name":...,"token":...,
 * "hostToken":...}. After the server answers {"type":"auth_ok",...}, all
 * frames both ways are "brm1." + base64url(envelope) wrapping JSON.</p>
 */
public final class PodServer extends WebSocketServer {

    public static final int MAX_SEATS = 4;
    /** People watching the pod without a seat (hands are never sent to them). */
    public static final int MAX_SPECTATORS = 4;
    /**
     * Hard cap on simultaneous WebSocket connections (seats + spectators + a
     * small margin for reconnects). Unauthenticated sockets count too, so a
     * port scanner or connection flood cannot grow memory or threads without
     * bound.
     */
    public static final int MAX_OPEN_CONNECTIONS = MAX_SEATS + MAX_SPECTATORS + 8;
    /** Largest accepted WebSocket text frame (2 MB); state frames and the
     * 80k-char deck upload stay well under this, while a hostile frame is cut
     * off by the WebSocket layer before it is buffered in full. */
    public static final int MAX_TEXT_FRAME_BYTES = 2 * 1024 * 1024;
    /** Bounded replay cache of accepted client auth nonces (one per join). */
    private static final int MAX_SEEN_CLIENT_NONCES = 4096;
    private static final long AUTH_CLOSE_DELAY_MS = 250L;
    private static final Logger LOGGER = Logger.getLogger(PodServer.class);
    private static final int PROTOCOL_VERSION = 1;

    private final String dataDir;
    private final String bindAddress;
    private final int maxSeats;
    private final String roomId;
    private final byte[] roomKey;
    private final String roomKeyB64;
    private final String hostToken;
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private volatile boolean scanningStarted;

    private final Seat[] seats = new Seat[MAX_SEATS];
    /** Connected spectators by slot (guarded by stateLock). */
    private final Conn[] spectators = new Conn[MAX_SPECTATORS];
    private final Map<WebSocket, Conn> conns = new ConcurrentHashMap<>();
    private final Object stateLock = new Object();
    private volatile String phase = "lobby"; // lobby | playing | finished
    private volatile PodSession session;
    /** Seat of the host that asked for an immediate same-decks restart, or -1 (guarded by stateLock). */
    private int restartHostSeat = -1;
    /** Imported decks for this pod: deckId -> upload. Guarded by stateLock for changes. */
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final AtomicInteger uploadSeq = new AtomicInteger();
    /** Accepted client auth nonces (LRU-bounded) so a captured auth frame cannot be replayed. */
    private final Map<String, Boolean> seenClientNonces = new LinkedHashMap<>();
    private volatile File uploadDir;
    /**
     * Application-level heartbeat. The relay and NAT paths drop idle sockets
     * silently and WebSocket connection-lost timeouts are disabled below, so
     * both sides send encrypted pings and close dead connections themselves.
     */
    private final long heartbeatMs = configLong("brommander.pod.heartbeatMs", "BROMMANDER_POD_HEARTBEAT_MS", 4000L);
    private final long deadAfterMs = configLong("brommander.pod.deadMs", "BROMMANDER_POD_DEAD_MS", 16000L);
    private final ScheduledExecutorService heartbeatExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "brommander-pod-heartbeat");
        t.setDaemon(true);
        return t;
    });
    /** Shared timer for delayed closes after auth errors (never one thread per failure). */
    private final ScheduledExecutorService authCloseExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "brommander-pod-auth-close");
        t.setDaemon(true);
        return t;
    });
    /** Per-connection ordered outbound serialization/encryption/send workers. */
    private final ExecutorService sendExec = Executors.newFixedThreadPool(Math.max(4, MAX_SEATS + MAX_SPECTATORS), r -> {
        Thread t = new Thread(r, "brommander-pod-send");
        t.setDaemon(true);
        return t;
    });
    private static final int MAX_OUT_QUEUE = 1024;
    private ScheduledFuture<?> heartbeatTask;

    private static long configLong(String prop, String env, long fallback) {
        String raw = System.getProperty(prop);
        if (raw == null || raw.trim().isEmpty()) {
            raw = System.getenv(env);
        }
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                long v = Long.parseLong(raw.trim());
                if (v >= 200L && v <= 120000L) {
                    return v;
                }
            } catch (Exception ignore) {
            }
        }
        return fallback;
    }

    private static final class Upload {
        final int seat;
        final String deckId;
        final String title;
        final String commander;
        final File file;

        Upload(int seat, String deckId, String title, String commander, File file) {
            this.seat = seat;
            this.deckId = deckId;
            this.title = title;
            this.commander = commander;
            this.file = file;
        }
    }

    private static final class Conn {
        final WebSocket ws;
        boolean authed;
        int seat = -1;
        boolean spectator;
        int spectateIndex = -1;
        byte[] c2sEnc;
        byte[] c2sMac;
        byte[] s2cEnc;
        byte[] s2cMac;
        long sendSeq;
        long recvSeq;
        final Object outLock = new Object();
        final ArrayDeque<JsonObject> outQueue = new ArrayDeque<>();
        boolean drainingOut;
        volatile long lastSeenMs = System.currentTimeMillis();
        /** Set once an auth error was sent: ignore anything else until the close lands. */
        volatile boolean rejected;

        Conn(WebSocket ws) {
            this.ws = ws;
        }
    }

    private static final class Seat {
        final int index;
        String token = "";
        boolean everJoined;
        boolean host;
        boolean connected;
        String name = "";
        String deckId = "";
        String deckTitle = "";
        boolean ready;
        Conn conn;

        Seat(int index) {
            this.index = index;
        }

        void clear() {
            token = "";
            everJoined = false;
            host = false;
            connected = false;
            name = "";
            deckId = "";
            deckTitle = "";
            ready = false;
            conn = null;
        }
    }

    public PodServer(int port, String bindAddress, String dataDir) {
        this(port, bindAddress, dataDir, MAX_SEATS);
    }

    public PodServer(int port, String bindAddress, String dataDir, int maxSeats) {
        super(new InetSocketAddress(bindAddress, port),
                Collections.singletonList(new Draft_6455(Collections.emptyList(), MAX_TEXT_FRAME_BYTES)));
        this.dataDir = dataDir;
        this.bindAddress = bindAddress;
        this.maxSeats = Math.max(2, Math.min(MAX_SEATS, maxSeats));
        this.roomId = PodCrypto.randomHex(8);
        this.roomKey = PodCrypto.randomBytes(PodCrypto.KEY_LEN);
        this.roomKeyB64 = PodCrypto.b64u(roomKey);
        this.hostToken = PodCrypto.b64u(PodCrypto.randomBytes(24));
        for (int i = 0; i < MAX_SEATS; i++) {
            seats[i] = new Seat(i);
        }
        setReuseAddr(true);
        setConnectionLostTimeout(0);
        setTcpNoDelay(true);
        setMaxPendingConnections(MAX_OPEN_CONNECTIONS);
    }

    public String getRoomId() {
        return roomId;
    }

    public String getRoomKeyB64() {
        return roomKeyB64;
    }

    public String getHostToken() {
        return hostToken;
    }

    public String getBindAddress() {
        return bindAddress;
    }

    /** Scans all XMage card sets into the local db once per JVM. */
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

    /** Stops the WebSocket server, closes every connection and removes imported deck files. */
    public void shutdown() {
        try {
            stop(1000);
        } catch (Throwable ignore) {
        }
        try {
            authCloseExec.shutdownNow();
        } catch (Throwable ignore) {
        }
        try {
            heartbeatExec.shutdownNow();
        } catch (Throwable ignore) {
        }
        try {
            sendExec.shutdownNow();
        } catch (Throwable ignore) {
        }
        deleteUploads();
    }

    private synchronized File uploadDir() {
        if (uploadDir == null) {
            File tmp = new File(System.getProperty("java.io.tmpdir"));
            File dir = new File(tmp, "brommander_pod_decks_" + roomId);
            if (!dir.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            uploadDir = dir;
            sweepStaleUploadDirs(tmp, dir);
        }
        return uploadDir;
    }

    /**
     * Removes leftover imported-deck folders from much older pods (for example a
     * bridge that was force-killed before its shutdown hook could clean up).
     */
    private static void sweepStaleUploadDirs(File tmp, File keep) {
        try {
            File[] old = tmp.listFiles();
            if (old == null) {
                return;
            }
            long cutoff = System.currentTimeMillis() - 12L * 3600L * 1000L;
            for (File f : old) {
                String nm = f.getName();
                if (f.isDirectory() && nm.startsWith("brommander_pod_decks_") && !f.equals(keep)
                        && f.lastModified() < cutoff) {
                    File[] inner = f.listFiles();
                    if (inner != null) {
                        for (File g : inner) {
                            //noinspection ResultOfMethodCallIgnored
                            g.delete();
                        }
                    }
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Throwable ignore) {
        }
    }

    /** Deletes every imported deck file (called on shutdown; pod decks live only as long as the pod). */
    private void deleteUploads() {
        uploads.clear();
        File dir = uploadDir;
        if (dir != null && dir.isDirectory()) {
            File[] left = dir.listFiles();
            if (left != null) {
                for (File f : left) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    /** Drops a seat's imported decks (called with stateLock held). */
    private void dropUploadsForSeat(int seat) {
        for (Iterator<Map.Entry<String, Upload>> it = uploads.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Upload> e = it.next();
            if (e.getValue().seat == seat) {
                it.remove();
                try {
                    //noinspection ResultOfMethodCallIgnored
                    e.getValue().file.delete();
                } catch (Throwable ignore) {
                }
            }
        }
    }
    @Override
    public void onStart() {
        System.out.println("BRIDGE_READY ws://" + bindAddress + ":" + getPort());
        System.out.println("Brommander pod room " + roomId + " listening on " + getAddress());
        System.out.flush();
        startHeartbeat();
        startedLatch.countDown();
    }

    private void startHeartbeat() {
        if (heartbeatTask != null && !heartbeatTask.isCancelled()) {
            return;
        }
        heartbeatTask = heartbeatExec.scheduleAtFixedRate(() -> {
            long now = System.currentTimeMillis();
            for (Conn c : conns.values()) {
                try {
                    if (c.ws == null) {
                        continue;
                    }
                    if (!c.ws.isOpen()) {
                        continue;
                    }
                    if (now - c.lastSeenMs > deadAfterMs) {
                        LOGGER.info("Pod connection heartbeat timeout (seat=" + c.seat
                                + ", authed=" + c.authed + ", silentMs=" + (now - c.lastSeenMs) + ")");
                        try {
                            c.ws.close(4008, "heartbeat timeout");
                        } catch (Throwable ignore) {
                        }
                        continue;
                    }
                    if (c.authed) {
                        JsonObject ping = new JsonObject();
                        ping.addProperty("type", "ping");
                        ping.addProperty("time", now);
                        sendEncrypted(c, ping);
                    }
                } catch (Throwable t) {
                    LOGGER.warn("Pod heartbeat tick failed", t);
                }
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // Connection lifecycle
    // ------------------------------------------------------------------

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        if (conns.size() >= MAX_OPEN_CONNECTIONS) {
            LOGGER.warn("Pod connection refused from " + conn.getRemoteSocketAddress()
                    + ": " + MAX_OPEN_CONNECTIONS + " open connections");
            // Delay the close until onOpen returns: closing a socket while the
            // WebSocket impl is still transitioning to OPEN can drop the close
            // frame, leaving the peer with a generic 1006/0 instead of 1013.
            try {
                authCloseExec.schedule(() -> {
                    try {
                        conn.close(1013, "pod busy");
                    } catch (Throwable ignore) {
                    }
                }, 20L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignore) {
            }
            return;
        }
        Conn c = new Conn(conn);
        c.lastSeenMs = System.currentTimeMillis();
        conns.put(conn, c);
        LOGGER.info("Pod connection opened from " + conn.getRemoteSocketAddress());
        broadcastLog("info", "A player is connecting...");
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        Conn c = conns.remove(conn);
        if (c == null || !c.authed) {
            return;
        }
        if (c.spectator) {
            synchronized (stateLock) {
                if (c.spectateIndex >= 0 && c.spectateIndex < MAX_SPECTATORS && spectators[c.spectateIndex] == c) {
                    spectators[c.spectateIndex] = null;
                }
            }
            System.out.println("Pod spectator " + c.spectateIndex + " disconnected during " + phase);
            return;
        }
        String leftName = "";
        boolean changed = false;
        boolean wasPlaying;
        synchronized (stateLock) {
            wasPlaying = "playing".equals(phase);
            Seat s = seats[c.seat];
            if (s.conn == c) {
                s.conn = null;
                s.connected = false;
                leftName = s.name;
                if ("lobby".equals(phase) && !s.host) {
                    dropUploadsForSeat(s.index);
                    s.clear();
                }
                changed = true;
            }
        }
        System.out.println("Pod seat " + c.seat + " (" + leftName + ") disconnected during " + phase);
        if (changed) {
            if (wasPlaying) {
                // Cancel any armed pass clock / open vote before telling everyone
                // the seat is waiting to reconnect.
                PodSession active = session;
                if (active != null && !active.isFinished()) {
                    active.onSeatDisconnected(c.seat);
                }
                JsonObject ev = new JsonObject();
                ev.addProperty("type", "seat_status");
                ev.addProperty("seat", c.seat);
                ev.addProperty("name", leftName);
                ev.addProperty("connected", false);
                transportToAll(ev);
                broadcastLog("system", leftName + " disconnected - waiting for them to rejoin");
            } else {
                broadcastLobby();
            }
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        LOGGER.warn("Pod socket error" + (conn != null ? " (" + conn.getRemoteSocketAddress() + ")" : ""), ex);
    }

    /** Allows tests to shorten the heartbeat; production reads the config above. */
    long heartbeatIntervalMs() {
        return heartbeatMs;
    }

    long deadAfterMs() {
        return deadAfterMs;
    }

    // ------------------------------------------------------------------
    // Incoming frames
    // ------------------------------------------------------------------

    @Override
    public void onMessage(WebSocket ws, String message) {
        Conn c = conns.get(ws);
        if (c == null || c.rejected) {
            return;
        }
        c.lastSeenMs = System.currentTimeMillis();
        try {
            if (!c.authed) {
                JsonObject m;
                try {
                    m = JsonParser.parseString(message).getAsJsonObject();
                } catch (Exception e) {
                    authError(c, "bad_request", "Expected an auth message");
                    return;
                }
                if (!"auth".equals(optString(m, "type"))) {
                    authError(c, "expected_auth", "First message must be auth");
                    return;
                }
                handleAuth(c, m);
                return;
            }
            String plain = decodeFrame(c, message);
            if (plain == null) {
                return;
            }
            JsonObject m;
            try {
                m = JsonParser.parseString(plain).getAsJsonObject();
            } catch (Exception e) {
                sendError(c, "bad_request", "Malformed JSON");
                return;
            }
            handleEncrypted(c, m);
        } catch (Throwable t) {
            LOGGER.warn("Pod message handling failed", t);
            try {
                // Do not echo exception classes/messages back to a remote peer.
                sendError(c, "server_error", "The host could not process that message.");
            } catch (Throwable ignore) {
            }
        }
    }

    /** Opens one encrypted frame, enforcing ordering. Returns null and closes on failure. */
    private String decodeFrame(Conn c, String frame) {
        if (!frame.startsWith(PodCrypto.PREFIX)) {
            sendError(c, "plaintext_rejected", "Encrypted frames only after auth");
            try {
                c.ws.close(4003, "bad_frame");
            } catch (Throwable ignore) {
            }
            return null;
        }
        try {
            byte[] env = PodCrypto.unframe(frame);
            byte[] pt;
            synchronized (c) {
                pt = PodCrypto.open(c.c2sEnc, c.c2sMac, c.recvSeq, env);
                if (pt.length >= 0) {
                    c.recvSeq++;
                }
            }
            return new String(pt, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            LOGGER.warn("Bad pod frame from seat " + c.seat + ": " + e.getMessage());
            try {
                c.ws.close(4003, "bad_frame");
            } catch (Throwable ignore) {
            }
            return null;
        }
    }

    private void handleAuth(Conn c, JsonObject m) {
        String room = optString(m, "room");
        String cnonceB64 = optString(m, "nonce");
        String proofB64 = optString(m, "proof");
        if (!roomId.equals(room)) {
            authError(c, "bad_room", "This pod is not accepting that room");
            return;
        }
        byte[] cnonce;
        byte[] proof;
        try {
            cnonce = PodCrypto.b64uDecode(cnonceB64 == null ? "" : cnonceB64);
            proof = PodCrypto.b64uDecode(proofB64 == null ? "" : proofB64);
        } catch (Exception e) {
            authError(c, "bad_auth", "Malformed auth");
            return;
        }
        if (cnonce.length != PodCrypto.NONCE_LEN) {
            authError(c, "bad_auth", "Bad nonce length");
            return;
        }
        byte[] expected = PodCrypto.clientProof(roomKey, roomId, cnonce);
        if (!MessageDigest.isEqual(expected, proof)) {
            authError(c, "auth_failed", "The invite is not valid for this pod");
            return;
        }
        // A valid auth frame proves knowledge of the room key, but it must not
        // be replayable: an eavesdropper on a plaintext direct-LAN connection
        // could otherwise replay the captured frame to resume the host/seat.
        // Every real join/reconnect uses a fresh random client nonce.
        String nonceKey = PodCrypto.b64u(cnonce);
        synchronized (seenClientNonces) {
            if (seenClientNonces.containsKey(nonceKey)) {
                authError(c, "replayed_auth", "That join request was already used. Reconnect to start a fresh handshake.");
                return;
            }
            seenClientNonces.put(nonceKey, Boolean.TRUE);
            while (seenClientNonces.size() > MAX_SEEN_CLIENT_NONCES) {
                Iterator<Map.Entry<String, Boolean>> it = seenClientNonces.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
        }
        boolean hostClaim = false;
        String givenHost = optString(m, "hostToken");
        if (givenHost != null && !givenHost.isEmpty()) {
            hostClaim = MessageDigest.isEqual(
                    PodCrypto.utf8(givenHost), PodCrypto.utf8(hostToken));
        }
        String name = sanitizeName(optString(m, "name"));
        if (name.isEmpty()) {
            name = "Player";
        }
        String token = optString(m, "token");
        if (token == null) {
            token = "";
        }

        byte[] snonce = PodCrypto.randomBytes(PodCrypto.NONCE_LEN);
        PodCrypto.SessionKeys keys = PodCrypto.deriveKeys(roomKey, cnonce, snonce);
        if (optBool(m, "spectate")) {
            // A spectator uses the invite's room key like a guest, but takes no
            // seat and never receives hand cards or queries.
            String sname = sanitizeName(optString(m, "name"));
            if (sname.isEmpty()) {
                sname = "Spectator";
            }
            int idx = -1;
            synchronized (stateLock) {
                for (int i = 0; i < MAX_SPECTATORS; i++) {
                    if (spectators[i] == null) {
                        idx = i;
                        break;
                    }
                }
                if (idx >= 0) {
                    c.authed = true;
                    c.spectator = true;
                    c.spectateIndex = idx;
                    c.seat = -1;
                    c.c2sEnc = keys.c2sEnc;
                    c.c2sMac = keys.c2sMac;
                    c.s2cEnc = keys.s2cEnc;
                    c.s2cMac = keys.s2cMac;
                    c.sendSeq = 0;
                    c.recvSeq = 0;
                    spectators[idx] = c;
                }
            }
            if (idx < 0) {
                authError(c, "spectators_full", "This pod already has " + MAX_SPECTATORS + " spectators watching");
                return;
            }
            JsonObject ok = new JsonObject();
            ok.addProperty("type", "auth_ok");
            ok.addProperty("v", PROTOCOL_VERSION);
            ok.addProperty("passClock", true);
            ok.addProperty("resolveProgress", true);
            ok.addProperty("seat", -1);
            ok.addProperty("isHost", false);
            ok.addProperty("spectator", true);
            ok.addProperty("name", sname);
            ok.addProperty("token", "");
            ok.addProperty("nonce", PodCrypto.b64u(snonce));
            ok.addProperty("proof", PodCrypto.b64u(PodCrypto.serverProof(roomKey, roomId, cnonce, snonce)));
            c.ws.send(BridgeJson.GSON.toJson(ok));
            System.out.println("Pod spectator " + idx + " (" + sname + ") authenticated, remote=" + c.ws.getRemoteSocketAddress() + ", phase=" + phase);
            broadcastLobby();
            if ("playing".equals(phase)) {
                PodSession s = session;
                if (s != null) {
                    s.sendSpectatorSnapshot(idx);
                }
            }
            broadcastLog("system", sname + " is watching the pod");
            return;
        }
        Seat seat;
        boolean rejoining;
        boolean tokenRejoin;
        Conn replaced = null;
        synchronized (stateLock) {
            Seat found = null;
            rejoining = false;
            tokenRejoin = false;
            if (!token.isEmpty()) {
                for (int i = 0; i < maxSeats; i++) {
                    Seat s = seats[i];
                    if (s.everJoined && s.token.equals(token)) {
                        found = s;
                        rejoining = true;
                        tokenRejoin = true;
                        break;
                    }
                }
                if (found == null) {
                    authError(c, "bad_token", "Unknown seat token");
                    return;
                }
            } else if (hostClaim) {
                // Host reclaiming its reserved seat after a reconnect or app restart.
                // Even a half-open old connection is taken over (and closed via replaced).
                for (int i = 0; i < maxSeats; i++) {
                    Seat s = seats[i];
                    if (s.everJoined && s.host) {
                        found = s;
                        rejoining = true;
                        tokenRejoin = true;
                        break;
                    }
                }
            }
            if (found == null) {
                if ("playing".equals(phase)) {
                    authError(c, "in_game", "This pod is mid-game; rejoin with your seat token");
                    return;
                }
                for (int i = 0; i < maxSeats; i++) {
                    if (!seats[i].everJoined) {
                        found = seats[i];
                        break;
                    }
                }
                if (found == null) {
                    // Finished pod: a new player may take over a vacated non-host seat.
                    for (int i = 0; i < maxSeats; i++) {
                        Seat s = seats[i];
                        if (s.everJoined && !s.connected && !s.host) {
                            found = s;
                            rejoining = true;
                            break;
                        }
                    }
                }
                if (found == null) {
                    authError(c, "room_full", "This pod is full (" + maxSeats + " players)");
                    return;
                }
            }
            seat = found;
            if (seat.conn != null && seat.conn != c) {
                replaced = seat.conn;
            }
            if (!rejoining) {
                seat.everJoined = true;
                seat.token = PodCrypto.b64u(PodCrypto.randomBytes(24));
                seat.host = hostClaim;
                seat.name = name;
                seat.deckId = "";
                seat.deckTitle = "";
                seat.ready = false;
            } else {
                if (hostClaim) {
                    seat.host = true;
                }
                if (name.length() > 0 && !name.equals("Player") && (seat.name.isEmpty() || seat.token.isEmpty() || !seat.everJoined)) {
                    seat.name = name;
                }
            }
            seat.connected = true;
            seat.conn = c;
            c.authed = true;
            c.seat = seat.index;
            c.c2sEnc = keys.c2sEnc;
            c.c2sMac = keys.c2sMac;
            c.s2cEnc = keys.s2cEnc;
            c.s2cMac = keys.s2cMac;
            c.sendSeq = 0;
            c.recvSeq = 0;
        }
        if (replaced != null) {
            try {
                replaced.ws.close(4001, "seat resumed elsewhere");
            } catch (Throwable ignore) {
            }
        }
        JsonObject ok = new JsonObject();
        ok.addProperty("type", "auth_ok");
        ok.addProperty("v", PROTOCOL_VERSION);
        ok.addProperty("passClock", true);
        ok.addProperty("resolveProgress", true);
        ok.addProperty("seat", seat.index);
        ok.addProperty("isHost", seat.host);
        ok.addProperty("name", seat.name);
        ok.addProperty("token", seat.token);
        ok.addProperty("nonce", PodCrypto.b64u(snonce));
        ok.addProperty("proof", PodCrypto.b64u(PodCrypto.serverProof(roomKey, roomId, cnonce, snonce)));
        c.ws.send(BridgeJson.GSON.toJson(ok));
        System.out.println("Pod seat " + seat.index + " authenticated (" + (rejoining ? "rejoin" : "new")
                + ", host=" + seat.host + "), remote=" + c.ws.getRemoteSocketAddress());
        boolean sentRejoinData = false;
        if (tokenRejoin) {
            PodSession s = session;
            if ("playing".equals(phase)) {
                // Tell every connected table the seat is back (clears the host's
                // "waiting for X" and Concede X controls).
                JsonObject ev = new JsonObject();
                ev.addProperty("type", "seat_status");
                ev.addProperty("seat", seat.index);
                ev.addProperty("name", seat.name);
                ev.addProperty("connected", true);
                transportToAll(ev);
                if (s != null && !s.isFinished() && s.hasSeat(seat.index) && !s.isSeatRemoved(seat.index)) {
                    sentRejoinData = s.sendReconnect(seat.index);
                }
                if (!sentRejoinData) {
                    sendSessionEnded(c, s != null && s.isSeatRemoved(seat.index) ? "seat_removed" : "seat_not_in_game",
                            s != null && s.isSeatRemoved(seat.index)
                                    ? "Your seat was conceded while you were away. Ask the host for a fresh invite to join the next game."
                                    : "This seat is no longer part of the running game. Ask the host for a fresh invite.");
                }
            } else if ("finished".equals(phase)) {
                if (s != null && s.hasSeat(seat.index)) {
                    sentRejoinData = s.sendGameOverReplay(seat.index);
                }
                if (!sentRejoinData) {
                    sendSessionEnded(c, "game_ended",
                            "This pod game has ended. You can return to the main menu or join with a fresh invite.");
                }
            }
        }
        broadcastLobby();
        broadcastLog("system", seat.name + (rejoining ? " reconnected" : " joined the pod"));
    }

    /** Tells a reconnecting client that its saved game can no longer be resumed. */
    private void sendSessionEnded(Conn c, String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "session_ended");
        o.addProperty("code", code);
        o.addProperty("message", message);
        o.addProperty("phase", phase);
        send(c, o);
    }

    private void handleEncrypted(Conn c, JsonObject m) {
        String type = optString(m, "type");
        if (type == null || type.isEmpty()) {
            sendError(c, "bad_request", "Missing message type");
            return;
        }
        if (c.spectator && !"ping".equals(type) && !"leave".equals(type)) {
            sendError(c, "spectator_readonly", "Spectators can only watch the pod");
            return;
        }
        int seat = c.seat;
        if (!c.spectator && !"ping".equals(type) && !"start_game".equals(type)) {
            PodSession active = session;
            if (active != null && "playing".equals(phase)) {
                active.recordInboundFromSeat(seat, type, m);
            }
        }
        switch (type) {
            case "ping": {
                JsonObject pong = new JsonObject();
                pong.addProperty("type", "pong");
                if (m.has("time")) {
                    pong.add("time", m.get("time"));
                }
                send(c, pong);
                return;
            }
            case "pong": {
                // Client answered our heartbeat; lastSeenMs was already refreshed.
                return;
            }
            case "set_profile": {
                handleSetProfile(c, seat, m);
                return;
            }
            case "set_ready": {
                boolean ready = optBool(m, "ready");
                boolean ok = true;
                String errCode = null;
                String errMsg = null;
                synchronized (stateLock) {
                    Seat s = seats[seat];
                    if ("playing".equals(phase)) {
                        ok = false;
                        errCode = "in_game";
                        errMsg = "Ready cannot change during a game";
                    } else if (ready && s.deckId.isEmpty()) {
                        ok = false;
                        errCode = "deck_missing";
                        errMsg = "Pick a deck before readying up";
                    } else {
                        s.ready = ready;
                    }
                }
                if (!ok) {
                    sendError(c, errCode, errMsg);
                }
                broadcastLobby();
                return;
            }
            case "upload_deck": {
                handleUploadDeck(c, seat, m);
                return;
            }
            case "start_game": {
                handleStart(c, seat);
                return;
            }
            case "back_to_lobby": {
                boolean host;
                synchronized (stateLock) {
                    host = seats[seat].host;
                }
                if (!host) {
                    sendError(c, "not_host", "Only the host can return the pod to the lobby");
                    return;
                }
                boolean ok = true;
                synchronized (stateLock) {
                    if ("playing".equals(phase)) {
                        ok = false;
                    } else {
                        phase = "lobby";
                        for (Seat s : seats) {
                            if (s.everJoined) {
                                s.ready = false;
                            }
                        }
                    }
                }
                if (!ok) {
                    sendError(c, "in_game", "A game is still in progress");
                    return;
                }
                broadcastLobby();
                return;
            }
            case "leave": {
                try {
                    c.ws.close(1000, "left");
                } catch (Throwable ignore) {
                }
                return;
            }
            case "response_uuid": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.respondUuid(seat, optString(m, "queryId"), optString(m, "value", ""));
                }
                return;
            }
            case "response_boolean": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.respondBoolean(seat, optString(m, "queryId"), optBool(m, "value"));
                }
                return;
            }
            case "response_string": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.respondString(seat, optString(m, "queryId"), optString(m, "value", ""));
                }
                return;
            }
            case "response_integer": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.respondInteger(seat, optString(m, "queryId"), optInt(m, "value"));
                }
                return;
            }
            case "response_mana": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.respondMana(seat, optString(m, "queryId"), optString(m, "value", ""));
                }
                return;
            }
            case "request_zone": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.sendOwnLibrary(seat, optString(m, "requestId"), optString(m, "zone"));
                }
                return;
            }
            case "player_action": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.playerAction(seat, optString(m, "action", ""));
                }
                return;
            }
            case "pass_intent": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.passIntent(seat, optString(m, "queryId", ""));
                }
                return;
            }
            case "pass_hold": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.passHold(seat, optString(m, "queryId", ""));
                }
                return;
            }
            case "request_resync": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.requestResync(seat);
                }
                return;
            }
            case "request_rewind": {
                PodSession s = activeSession(c);
                if (s != null) {
                    int turns = m.has("turns") ? optInt(m, "turns") : 1;
                    s.requestRewind(seat, turns);
                }
                return;
            }
            case "rewind_vote": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.rewindVote(seat, optString(m, "requestId", ""), optBool(m, "approve"));
                }
                return;
            }
            case "concede": {
                PodSession s = activeSession(c);
                if (s != null) {
                    s.concede(seat);
                }
                return;
            }
            case "abort_game": {
                boolean host;
                synchronized (stateLock) {
                    host = seats[seat].host;
                }
                if (!host) {
                    sendError(c, "not_host", "Only the host can end the pod game");
                    return;
                }
                PodSession s = session;
                if (s != null && !s.isFinished()) {
                    broadcastLog("system", "The host ended the game");
                    s.abort();
                }
                return;
            }
            case "restart_game": {
                boolean host;
                boolean playing;
                synchronized (stateLock) {
                    host = seats[seat].host;
                    playing = "playing".equals(phase) && session != null && !session.isFinished();
                    if (host && playing && restartHostSeat < 0) {
                        restartHostSeat = seat;
                    } else if (host && playing) {
                        return; // a restart is already queued
                    }
                }
                if (!host) {
                    sendError(c, "not_host", "Only the host can restart the pod match");
                    return;
                }
                if (!playing) {
                    sendError(c, "not_in_game", "No pod game is in progress to restart");
                    return;
                }
                broadcastLog("system", "Host is restarting the match with the same decks");
                PodSession s = session;
                if (s != null && !s.isFinished()) {
                    s.abort();
                }
                return;
            }
            case "concede_seat": {
                boolean host;
                synchronized (stateLock) {
                    host = seats[seat].host;
                }
                if (!host) {
                    sendError(c, "not_host", "Only the host can concede another seat");
                    return;
                }
                PodSession s = activeSession(c);
                if (s == null) {
                    return;
                }
                int target = m.has("seat") ? optInt(m, "seat") : -1;
                if (target < 0 || target >= maxSeats) {
                    sendError(c, "bad_seat", "Unknown seat");
                    return;
                }
                boolean connected;
                String targetName;
                synchronized (stateLock) {
                    connected = seats[target].connected;
                    targetName = seats[target].name;
                }
                if (connected) {
                    sendError(c, "seat_connected", (targetName.isEmpty() ? "That seat" : targetName) + " is still connected");
                    return;
                }
                broadcastLog("system", (targetName.isEmpty() ? "Disconnected seat " + target : targetName)
                        + " was conceded by the host");
                s.concede(target);
                return;
            }
            default:
                sendError(c, "bad_request", "Unknown message type: " + type);
        }
    }

    private PodSession activeSession(Conn c) {
        PodSession s = session;
        if (s == null || "playing".equals(phase) == false) {
            sendError(c, "not_in_game", "No pod game is in progress");
            return null;
        }
        return s;
    }

    private void handleSetProfile(Conn c, int seat, JsonObject m) {
        String newName = m.has("name") ? sanitizeName(optString(m, "name")) : null;
        boolean hasDeck = m.has("deckId");
        String deckId = hasDeck ? optString(m, "deckId", "") : null;
        boolean ok = true;
        String errCode = null;
        String errMsg = null;
        synchronized (stateLock) {
            Seat s = seats[seat];
            if ("playing".equals(phase)) {
                ok = false;
                errCode = "in_game";
                errMsg = "Profile is locked during a game";
            } else {
                if (newName != null && !newName.isEmpty()) {
                    s.name = newName;
                }
                if (hasDeck) {
                    if (deckId == null || deckId.isEmpty()) {
                        s.deckId = "";
                        s.deckTitle = "";
                        s.ready = false;
                    } else {
                        Upload up = uploads.get(deckId);
                        if (up != null && up.seat == seat) {
                            // Imported deck: only the seat that uploaded it may select it.
                            if (!deckId.equals(s.deckId)) {
                                s.deckId = deckId;
                                s.deckTitle = up.title;
                                s.ready = false;
                            }
                        } else if (PodSession.resolveDeck(dataDir, deckId) != null) {
                            if (!deckId.equals(s.deckId)) {
                                s.deckId = deckId;
                                s.deckTitle = "";
                                s.ready = false;
                            }
                        } else {
                            ok = false;
                            errCode = "bad_deck";
                            errMsg = "Unknown deck: " + deckId;
                        }
                    }
                }
            }
        }
        if (!ok) {
            sendError(c, errCode, errMsg);
            return;
        }
        broadcastLobby();
    }

    /** File for a seat's imported deck, or null when the seat picked a bundled deck (called with stateLock held). */
    private String uploadPathFor(Seat s) {
        Upload up = uploads.get(s.deckId);
        if (up == null || up.seat != s.index) {
            return null;
        }
        return up.file.getAbsolutePath();
    }

    /**
     * Imports a player's own Commander deck in the lobby: a public Moxfield
     * link or a pasted decklist. The host's XMage card database resolves and
     * checks every card (100 cards, one commander, singleton, color identity)
     * and XMage re-imports the written deck file before the client is told the
     * deck is ready to select. Only the uploading seat can select the result.
     */
    private void handleUploadDeck(Conn c, int seat, JsonObject m) {
        String reqId = optString(m, "requestId", "");
        String text = optString(m, "text", "");
        if (!"lobby".equals(phase)) {
            sendUploadResult(c, reqId, false, "Deck import only works in the pod lobby. Wait until the current game ends.", null, null);
            return;
        }
        int n = uploadSeq.incrementAndGet();
        File dest = new File(uploadDir(), "imported_" + seat + "_" + n + ".json");
        PodDeckImport.Result r;
        try {
            r = PodDeckImport.fromInput(text, dest);
        } catch (Throwable t) {
            LOGGER.warn("Pod deck import failed", t);
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            sendUploadResult(c, reqId, false, "Deck import failed (" + t.getClass().getSimpleName() + "). Try again or paste the decklist as text.", null, null);
            return;
        }
        if (!r.ok) {
            sendUploadResult(c, reqId, false, r.error, null, null);
            return;
        }
        String deckId = "imported_" + seat + "_" + n;
        boolean aborted = false;
        synchronized (stateLock) {
            if (!"lobby".equals(phase)) {
                aborted = true;
            } else {
                // Keep only the seat's latest imported deck.
                dropUploadsForSeat(seat);
                uploads.put(deckId, new Upload(seat, deckId, r.title, r.commander, dest));
                System.out.println("Pod seat " + seat + " imported deck \"" + r.title + "\" (" + r.commander
                        + ", " + r.source + ", " + r.total + " cards) as " + deckId);
            }
        }
        if (aborted) {
            // The host started a game while this import was being checked.
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            sendUploadResult(c, reqId, false, "Deck import only works in the pod lobby. Wait until the current game ends.", null, null);
            return;
        }
        sendUploadResult(c, reqId, true, "", deckId, r);
    }

    private void sendUploadResult(Conn c, String reqId, boolean ok, String message, String deckId, PodDeckImport.Result r) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "deck_upload_result");
        o.addProperty("requestId", reqId == null ? "" : reqId);
        o.addProperty("ok", ok);
        o.addProperty("message", message == null ? "" : message);
        if (ok && r != null) {
            o.addProperty("deckId", deckId == null ? "" : deckId);
            o.addProperty("name", r.title);
            o.addProperty("commander", r.commander);
            o.addProperty("colors", r.colors);
            o.addProperty("source", r.source);
            o.addProperty("sourceUrl", r.sourceUrl);
            o.addProperty("total", r.total);
            o.addProperty("lands", r.lands);
            o.addProperty("creatures", r.creatures);
            o.addProperty("other", r.other);
        }
        send(c, o);
    }

    private void handleStart(Conn c, int seat) {
        List<PodSession.Spec> specs = new ArrayList<>();
        String errorCode = null;
        String errorMsg = null;
        synchronized (stateLock) {
            Seat me = seats[seat];
            if (!me.host) {
                errorCode = "not_host";
                errorMsg = "Only the host can start the pod";
            } else if ("playing".equals(phase)) {
                errorCode = "already_playing";
                errorMsg = "A game is already in progress";
            } else {
                // A finished pod can be started again as a rematch by the host:
                // the seats that are still connected are sitting on the result
                // overlay ("waiting for the host to start a rematch"), not in a
                // lobby, so they do not have to ready up again. Only a fresh
                // lobby requires every connected non-host seat to be ready.
                boolean rematch = "finished".equals(phase);
                for (int i = 0; i < maxSeats; i++) {
                    Seat s = seats[i];
                    if (!s.everJoined || !s.connected) {
                        continue;
                    }
                    if (s.deckId.isEmpty()) {
                        errorCode = "deck_missing";
                        errorMsg = s.name + " has not picked a deck yet";
                        break;
                    }
                    if (!s.host && !s.ready && !rematch) {
                        errorCode = "not_ready";
                        errorMsg = s.name + " is not ready yet";
                        break;
                    }
                    specs.add(new PodSession.Spec(s.index, s.name, s.deckId, s.deckTitle, uploadPathFor(s)));
                }
                if (errorCode == null && specs.size() < 2) {
                    errorCode = "need_players";
                    errorMsg = "At least two players are needed to start a pod";
                }
                if (errorCode == null) {
                    phase = "playing";
                    restartHostSeat = -1;
                }
            }
        }
        if (errorCode != null) {
            sendError(c, errorCode, errorMsg);
            return;
        }
        PodSession ns = new PodSession(dataDir, specs, transport);
        try {
            ns.start();
            session = ns;
        } catch (Exception e) {
            LOGGER.error("Could not start pod game", e);
            session = null;
            synchronized (stateLock) {
                phase = "lobby";
            }
            JsonObject err = new JsonObject();
            err.addProperty("type", "error");
            err.addProperty("code", "game_start_failed");
            err.addProperty("message", e.getClass().getSimpleName() + ": " + e.getMessage());
            transportToAll(err);
            broadcastLobby();
        }
    }

    // ------------------------------------------------------------------
    // Outgoing frames
    // ------------------------------------------------------------------

    private final PodSession.Transport transport = new PodSession.Transport() {
        @Override
        public void toSeat(int seat, JsonObject message) {
            if (seat < 0 || seat >= MAX_SEATS) {
                return;
            }
            Conn c;
            synchronized (stateLock) {
                c = seats[seat].conn;
            }
            sendEncrypted(c, message);
        }

        @Override
        public void toAll(JsonObject message) {
            transportToAll(message);
        }

        @Override
        public boolean isSeatConnected(int seat) {
            if (seat < 0 || seat >= maxSeats) {
                return false;
            }
            synchronized (stateLock) {
                return seats[seat].connected;
            }
        }

        @Override
        public void toSpectator(int idx, JsonObject message) {
            if (idx < 0 || idx >= MAX_SPECTATORS) {
                return;
            }
            Conn c;
            synchronized (stateLock) {
                c = spectators[idx];
            }
            sendEncrypted(c, message);
        }

        @Override
        public void toSpectators(JsonObject message) {
            for (int i = 0; i < MAX_SPECTATORS; i++) {
                Conn c;
                synchronized (stateLock) {
                    c = spectators[i];
                }
                sendEncrypted(c, message);
            }
        }

        @Override
        public void finished() {
            onSessionFinished();
        }
    };

    /** Sends a message to every seated seat and every spectator (logs, system notices, game errors). */
    private void transportToAll(JsonObject message) {
        for (int i = 0; i < maxSeats; i++) {
            Conn c;
            synchronized (stateLock) {
                c = seats[i].conn;
            }
            sendEncrypted(c, message);
        }
        for (int i = 0; i < MAX_SPECTATORS; i++) {
            Conn c;
            synchronized (stateLock) {
                c = spectators[i];
            }
            sendEncrypted(c, message);
        }
    }

    private void onSessionFinished() {
        int restartSeat = -1;
        Conn restartConn = null;
        synchronized (stateLock) {
            phase = "finished";
            for (Seat s : seats) {
                if (s.everJoined) {
                    s.ready = false;
                }
            }
            if (restartHostSeat >= 0 && restartHostSeat < maxSeats) {
                Seat hs = seats[restartHostSeat];
                if (hs != null && hs.host && hs.connected && hs.conn != null && hs.conn.authed) {
                    restartSeat = restartHostSeat;
                    restartConn = hs.conn;
                }
            }
            restartHostSeat = -1;
        }
        if (restartSeat >= 0) {
            // Direct same-decks restart: the old game is gone, start a fresh one
            // from the seats that are still connected, then only fall back to a
            // lobby update when the restart could not start.
            handleStart(restartConn, restartSeat);
            boolean playing;
            synchronized (stateLock) {
                playing = "playing".equals(phase);
            }
            if (playing) {
                return;
            }
        }
        broadcastLobby();
    }

    private static boolean isCoalescibleType(String t) {
        return "state".equals(t) || "resolve_progress".equals(t);
    }

    /**
     * Queues an encrypted frame for the per-connection sender worker. The game
     * thread only does a cheap enqueue: JSON serialization, AES/HMAC and the
     * possibly-blocking WebSocket send all happen off-thread. Consecutive state
     * (or resolve-progress) frames replace the previous queued frame of the
     * same type so a slow seat never builds an unbounded stale backlog.
     */
    private void sendEncrypted(Conn c, JsonObject message) {
        if (c == null || message == null || !c.authed || c.ws == null || !c.ws.isOpen()) {
            return;
        }
        String mtype = message.has("type") && message.get("type").isJsonPrimitive()
                ? message.get("type").getAsString() : "";
        boolean startWorker = false;
        synchronized (c.outLock) {
            if (isCoalescibleType(mtype) && !c.outQueue.isEmpty()) {
                JsonObject tail = c.outQueue.peekLast();
                String ttype = tail != null && tail.has("type") && tail.get("type").isJsonPrimitive()
                        ? tail.get("type").getAsString() : "";
                if (mtype.equals(ttype)) {
                    c.outQueue.removeLast();
                }
            }
            while (c.outQueue.size() >= MAX_OUT_QUEUE) {
                c.outQueue.pollFirst();
            }
            c.outQueue.addLast(message);
            if (!c.drainingOut) {
                c.drainingOut = true;
                startWorker = true;
            }
        }
        if (startWorker) {
            try {
                sendExec.execute(() -> drainOut(c));
            } catch (Throwable t) {
                synchronized (c.outLock) {
                    c.drainingOut = false;
                }
            }
        }
    }

    private void drainOut(Conn c) {
        while (true) {
            JsonObject msg;
            synchronized (c.outLock) {
                msg = c.outQueue.pollFirst();
                if (msg == null) {
                    c.drainingOut = false;
                    return;
                }
            }
            sendEncryptedNow(c, msg);
        }
    }

    private void sendEncryptedNow(Conn c, JsonObject message) {
        if (c == null || message == null || !c.authed || c.ws == null || !c.ws.isOpen()) {
            return;
        }
        // Hold the per-connection lock across seal + send so frame sequence
        // numbers always reach the wire in order.
        synchronized (c) {
            if (!c.authed || !c.ws.isOpen()) {
                return;
            }
            byte[] plain = BridgeJson.utf8(BridgeJson.GSON.toJson(message));
            byte[] env = PodCrypto.seal(c.s2cEnc, c.s2cMac, c.sendSeq & 0xFFFFFFFFL, plain);
            c.sendSeq++;
            try {
                c.ws.send(PodCrypto.frame(env));
            } catch (Throwable t) {
                LOGGER.warn("Pod send failed for seat " + c.seat, t);
            }
        }
    }

    private void send(Conn c, JsonObject message) {
        sendEncrypted(c, message);
    }

    private void sendError(Conn c, String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "error");
        o.addProperty("code", code);
        o.addProperty("message", BridgeJson.s(message));
        sendEncrypted(c, o);
    }

    private void authError(Conn c, String code, String message) {
        if (c.rejected) {
            return;
        }
        c.rejected = true;
        JsonObject o = new JsonObject();
        o.addProperty("type", "auth_error");
        o.addProperty("code", code);
        o.addProperty("message", BridgeJson.s(message));
        try {
            c.ws.send(BridgeJson.GSON.toJson(o));
        } catch (Throwable ignore) {
        }
        // Give the error frame a moment to flush before closing, so the peer
        // can show the real reason instead of a generic disconnect. Runs on a
        // shared timer (one daemon thread), never one thread per failed join.
        final Conn closed = c;
        try {
            authCloseExec.schedule(() -> {
                try {
                    closed.ws.close(4001, code);
                } catch (Throwable ignore2) {
                }
            }, AUTH_CLOSE_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignore) {
        }
    }

    private void broadcastLog(String level, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "log");
        o.addProperty("level", level);
        o.addProperty("message", text);
        transportToAll(o);
    }

    /** Sends the current lobby (per-seat view) to every authenticated, connected seat and spectator. */
    private void broadcastLobby() {
        synchronized (stateLock) {
            for (int i = 0; i < maxSeats; i++) {
                Seat s = seats[i];
                if (!s.everJoined || !s.connected || s.conn == null || !s.conn.authed) {
                    continue;
                }
                JsonObject lobby = lobbyMessage(i);
                sendEncrypted(s.conn, lobby);
            }
            int watching = 0;
            for (int i = 0; i < MAX_SPECTATORS; i++) {
                if (spectators[i] != null && spectators[i].authed) {
                    watching++;
                }
            }
            if (watching > 0) {
                JsonObject lobby = lobbyMessage(-1);
                lobby.addProperty("spectators", watching);
                for (int i = 0; i < MAX_SPECTATORS; i++) {
                    Conn c = spectators[i];
                    if (c != null && c.authed) {
                        sendEncrypted(c, lobby);
                    }
                }
            }
        }
    }

    private JsonObject lobbyMessage(int forSeat) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "lobby");
        o.addProperty("room", roomId);
        o.addProperty("phase", phase);
        o.addProperty("maxSeats", maxSeats);
        o.addProperty("yourSeat", forSeat);
        JsonArray arr = new JsonArray();
        for (int i = 0; i < maxSeats; i++) {
            Seat s = seats[i];
            if (!s.everJoined) {
                continue;
            }
            JsonObject so = new JsonObject();
            so.addProperty("seat", s.index);
            so.addProperty("name", s.name);
            so.addProperty("deckId", s.deckId);
            so.addProperty("deckName", s.deckTitle);
            so.addProperty("ready", s.ready);
            so.addProperty("connected", s.connected);
            so.addProperty("isHost", s.host);
            arr.add(so);
        }
        o.add("seats", arr);
        return o;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 20; i++) {
            char ch = raw.charAt(i);
            if (ch >= 32 && ch != '<' && ch != '>' && ch != '&' && ch != '"' && ch != '\'' && ch != '\\') {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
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

    private static int optInt(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() ? e.getAsInt() : 0;
    }
}
