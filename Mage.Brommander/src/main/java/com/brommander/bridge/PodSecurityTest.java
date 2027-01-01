package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Focused security/privacy checks for the online pod host:
 *   - bad room key rejected once and the socket cannot retry auth;
 *   - a captured (valid) auth frame cannot be replayed (client nonce cache);
 *   - replayed, tampered and plaintext post-auth frames close the connection;
 *   - an oversized WebSocket frame is cut off without killing the pod;
 *   - the open-connection cap sheds extra sockets and recovers afterwards;
 *   - GameRecorder pod protocol summaries never write hand cards/state contents.
 *
 * Run from the repo root:
 *   mvn -q -f engine/Mage.Brommander/pom.xml compile exec:java
 *       -Dexec.mainClass=com.brommander.bridge.PodSecurityTest
 */
public final class PodSecurityTest {

    private PodSecurityTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== POD SECURITY TEST ==");
        int checks = 0;
        int failed = 0;

        int port = BridgeServer.findFreePort();
        String dataDir = BridgeMain.defaultDataDir();
        PodServer server = new PodServer(port, "127.0.0.1", dataDir);
        server.start();
        if (!server.awaitStarted(10)) {
            System.out.println("  FAIL pod server did not start");
            System.exit(1);
        }
        URI uri = URI.create("ws://127.0.0.1:" + port + "/");
        try {
            // --- 1. Bad key: rejected once, no retry, socket closed by server.
            String wrongKey = PodCrypto.b64u(PodCrypto.randomBytes(PodCrypto.KEY_LEN));
            Raw bad = new Raw(uri);
            bad.connectBlocking(10, TimeUnit.SECONDS);
            bad.send(authJson(server, wrongKey, null, null, false, freshNonce()));
            JsonObject badOutcome = awaitAuthOutcome(bad, 10);
            checks++;
            boolean ok = badOutcome != null && "auth_error".equals(optString(badOutcome, "type"))
                    && "auth_failed".equals(optString(badOutcome, "code"));
            failed += check(ok, "wrong room key rejected with auth_failed");
            // Try a second auth frame with the correct key immediately: the rejected
            // connection must ignore it rather than letting an attacker retry/bruteforce.
            bad.send(authJson(server, server.getRoomKeyB64(), null, null, false, freshNonce()));
            boolean closedAfterError = bad.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = closedAfterError && bad.closeCode == 4001 && bad.count("auth_ok") == 0 && bad.count("auth_error") == 1;
            failed += check(ok, "rejected connection ignores retry and closes with 4001 (code=" + bad.closeCode + ")");
            bad.closeBlocking();
            waitNoConnections(server);

            // --- 2. Replay of a valid auth frame is refused; a fresh nonce works.
            byte[] nonce = freshNonce();
            String replayAuth = authJson(server, server.getRoomKeyB64(), null, null, true, nonce);
            Raw first = new Raw(uri);
            first.connectBlocking(10, TimeUnit.SECONDS);
            first.send(replayAuth);
            JsonObject firstOutcome = awaitAuthOutcome(first, 10);
            checks++;
            ok = firstOutcome != null && "auth_ok".equals(optString(firstOutcome, "type"));
            failed += check(ok, "valid spectator auth succeeds");
            Raw replay = new Raw(uri);
            replay.connectBlocking(10, TimeUnit.SECONDS);
            replay.send(replayAuth);
            JsonObject replayOutcome = awaitAuthOutcome(replay, 10);
            checks++;
            ok = replayOutcome != null && "auth_error".equals(optString(replayOutcome, "type"))
                    && "replayed_auth".equals(optString(replayOutcome, "code"));
            failed += check(ok, "captured auth frame cannot be replayed (got "
                    + (replayOutcome != null ? replayOutcome.toString() : "nothing") + ")");
            replay.closed.await(15, TimeUnit.SECONDS);
            Raw fresh = new Raw(uri);
            fresh.connectBlocking(10, TimeUnit.SECONDS);
            fresh.send(authJson(server, server.getRoomKeyB64(), null, null, true, freshNonce()));
            JsonObject freshOutcome = awaitAuthOutcome(fresh, 10);
            checks++;
            ok = freshOutcome != null && "auth_ok".equals(optString(freshOutcome, "type"));
            failed += check(ok, "fresh nonce still authenticates after a replay was rejected");
            fresh.closeBlocking();
            first.closeBlocking();
            waitNoConnections(server);

            // --- 3. Encrypted frame rules: sequence replay, tamper, plaintext.
            byte[] roomKey = PodCrypto.b64uDecode(server.getRoomKeyB64());
            Raw crypto = new Raw(uri);
            byte[] cnonce = PodCrypto.randomBytes(PodCrypto.NONCE_LEN);
            crypto.connectBlocking(10, TimeUnit.SECONDS);
            crypto.send(authJsonWithBytes(server, server.getRoomKeyB64(), null, null, true, cnonce));
            JsonObject cryptoAuth = awaitAuthOutcome(crypto, 10);
            byte[] snonce = cryptoAuth != null ? PodCrypto.b64uDecode(optString(cryptoAuth, "nonce", "")) : new byte[0];
            PodCrypto.SessionKeys keys = PodCrypto.deriveKeys(roomKey, cnonce, snonce);
            checks++;
            ok = cryptoAuth != null && "auth_ok".equals(optString(cryptoAuth, "type")) && snonce.length == PodCrypto.NONCE_LEN;
            failed += check(ok, "spectator completes auth for encrypted-frame checks");
            String ping = "{\"type\":\"ping\",\"time\":123}";
            String frame0 = PodCrypto.frame(PodCrypto.seal(keys.c2sEnc, keys.c2sMac, 0, PodCrypto.utf8(ping)));
            crypto.send(frame0);
            String pongPlain = awaitDecryptedType(crypto, keys, 0, "pong", 4);
            checks++;
            ok = pongPlain != null && pongPlain.contains("123");
            failed += check(ok, "first encrypted frame (seq 0) is accepted and answered");
            crypto.send(frame0);
            boolean replayedClosed = crypto.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = replayedClosed && crypto.closeCode == 4003 && pongs(crypto, keys) == 1;
            failed += check(ok, "replayed encrypted frame closes with 4003 (code=" + crypto.closeCode + ")");
            crypto.closeBlocking();
            waitNoConnections(server);

            Raw tamper = new Raw(uri);
            byte[] tnonce = PodCrypto.randomBytes(PodCrypto.NONCE_LEN);
            tamper.connectBlocking(10, TimeUnit.SECONDS);
            tamper.send(authJsonWithBytes(server, server.getRoomKeyB64(), null, null, true, tnonce));
            JsonObject tamperAuth = awaitAuthOutcome(tamper, 10);
            byte[] tsnonce = tamperAuth != null ? PodCrypto.b64uDecode(optString(tamperAuth, "nonce", "")) : new byte[0];
            PodCrypto.SessionKeys tkeys = PodCrypto.deriveKeys(roomKey, tnonce, tsnonce);
            byte[] env = PodCrypto.seal(tkeys.c2sEnc, tkeys.c2sMac, 0, PodCrypto.utf8(ping));
            env[env.length - 1] ^= 0x01;
            tamper.send(PodCrypto.frame(env));
            boolean tamperClosed = tamper.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = tamperClosed && tamper.closeCode == 4003;
            failed += check(ok, "tampered encrypted frame closes with 4003 (code=" + tamper.closeCode + ")");
            tamper.closeBlocking();
            waitNoConnections(server);

            Raw plaintext = new Raw(uri);
            plaintext.connectBlocking(10, TimeUnit.SECONDS);
            plaintext.send(authJson(server, server.getRoomKeyB64(), null, null, true, freshNonce()));
            JsonObject plainAuth = awaitAuthOutcome(plaintext, 10);
            plaintext.send("{\"type\":\"ping\",\"time\":1}");
            boolean plainClosed = plaintext.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = plainAuth != null && "auth_ok".equals(optString(plainAuth, "type")) && plainClosed && plaintext.closeCode == 4003;
            failed += check(ok, "plaintext frame after auth closes with 4003 (code=" + plaintext.closeCode + ")");
            plaintext.closeBlocking();
            waitNoConnections(server);

            // --- 4. Oversized frame is cut off; the pod keeps serving.
            Raw oversized = new Raw(uri);
            oversized.connectBlocking(10, TimeUnit.SECONDS);
            StringBuilder big = new StringBuilder(PodServer.MAX_TEXT_FRAME_BYTES + 1024);
            for (int i = 0; i < PodServer.MAX_TEXT_FRAME_BYTES + 1024; i++) {
                big.append('A');
            }
            try {
                oversized.send(big.toString());
            } catch (Throwable ignore) {
                // Some client builds refuse to queue an oversized frame locally;
                // either way the server must stay healthy.
            }
            boolean oversizedClosed = oversized.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = oversizedClosed || !oversized.isOpen();
            failed += check(ok, "oversized frame (> " + PodServer.MAX_TEXT_FRAME_BYTES + " bytes) drops the socket");
            oversized.closeBlocking();
            waitNoConnections(server);
            Raw afterBig = new Raw(uri);
            afterBig.connectBlocking(10, TimeUnit.SECONDS);
            afterBig.send(authJson(server, server.getRoomKeyB64(), null, null, true, freshNonce()));
            JsonObject afterBigOutcome = awaitAuthOutcome(afterBig, 10);
            checks++;
            ok = afterBigOutcome != null && "auth_ok".equals(optString(afterBigOutcome, "type"));
            failed += check(ok, "pod still authenticates a normal client after an oversized frame");
            afterBig.closeBlocking();
            waitNoConnections(server);

            // --- 5. Connection cap sheds excess sockets, then recovers.
            List<Raw> idle = new ArrayList<>();
            boolean allOpened = true;
            for (int i = 0; i < PodServer.MAX_OPEN_CONNECTIONS; i++) {
                Raw r = new Raw(uri);
                allOpened &= r.connectBlocking(10, TimeUnit.SECONDS);
                idle.add(r);
            }
            checks++;
            ok = allOpened && server.getConnections().size() >= PodServer.MAX_OPEN_CONNECTIONS;
            failed += check(ok, "pod accepts up to MAX_OPEN_CONNECTIONS idle sockets (" + PodServer.MAX_OPEN_CONNECTIONS + ")");
            Raw extra = new Raw(uri);
            boolean extraOpened = extra.connectBlocking(10, TimeUnit.SECONDS);
            boolean extraClosed = extraOpened && extra.closed.await(15, TimeUnit.SECONDS);
            checks++;
            ok = extraClosed && extra.closeCode == 1013 && extra.count("auth_ok") == 0;
            failed += check(ok, "connection over the cap is closed with 1013 pod busy (code=" + extra.closeCode + ")");
            for (Raw r : idle) {
                try {
                    r.closeBlocking();
                } catch (Throwable ignore) {
                }
            }
            waitNoConnections(server);
            Raw afterCap = new Raw(uri);
            afterCap.connectBlocking(10, TimeUnit.SECONDS);
            afterCap.send(authJson(server, server.getRoomKeyB64(), null, null, true, freshNonce()));
            JsonObject afterCapOutcome = awaitAuthOutcome(afterCap, 10);
            checks++;
            ok = afterCapOutcome != null && "auth_ok".equals(optString(afterCapOutcome, "type"));
            failed += check(ok, "normal joins work again once idle sockets close");
            afterCap.closeBlocking();
            waitNoConnections(server);
        } finally {
            server.shutdown();
        }

        // --- 6. Diagnostics redaction: pod protocol summaries never carry cards/hands.
        Path tempLog = Files.createTempDirectory("brommander_pod_security_logs_");
        String prevLogDir = System.getProperty("brommander.logDir");
        try {
            System.setProperty("brommander.logDir", tempLog.toString());
            GameRecorder rec = GameRecorder.forSession("pod", "redact-secret-game", Map.of("mode", "pod"));
            JsonObject handCard = new JsonObject();
            handCard.addProperty("id", "SECRET-HAND-CARD-ID");
            handCard.addProperty("name", "Secret Hand Card");
            JsonArray hand = new JsonArray();
            hand.add(handCard);
            JsonObject state = new JsonObject();
            state.addProperty("turn", 4);
            state.addProperty("step", "PRECOMBAT_MAIN");
            state.add("myHand", hand);
            JsonArray players = new JsonArray();
            JsonObject p = new JsonObject();
            p.addProperty("handCount", 7);
            p.add("hand", hand);
            players.add(p);
            state.add("players", players);
            JsonObject stateMsg = new JsonObject();
            stateMsg.addProperty("type", "state");
            stateMsg.add("state", state);
            rec.protocolSummary("out", "seat:0", stateMsg);

            JsonObject query = new JsonObject();
            query.addProperty("type", "query");
            query.addProperty("id", "q-1");
            query.addProperty("queryType", "ASK");
            query.addProperty("message", "Keep your hand?");
            query.add("state", state);
            rec.protocolSummary("out", "seat:0", query);

            JsonObject response = new JsonObject();
            response.addProperty("type", "response_boolean");
            response.addProperty("queryId", "q-1");
            response.addProperty("value", true);
            response.addProperty("cardName", "Secret Hand Card");
            rec.protocolSummary("in", "seat:0", response);
            rec.finish("finished");

            String proto = Files.readString(rec.directory().resolve("protocol.jsonl"), StandardCharsets.UTF_8);
            checks++;
            boolean ok = !proto.isEmpty() && proto.contains("stateSummary") && proto.contains("\"turn\":4") && proto.contains("q-1");
            failed += check(ok, "pod protocol summary keeps frame metadata and stateSummary");
            checks++;
            ok = !proto.contains("SECRET-HAND-CARD-ID") && !proto.contains("Secret Hand Card") && !proto.contains("myHand") && !proto.contains("cardName");
            failed += check(ok, "pod protocol summary never writes hand cards, hands or response card names");
            String meta = Files.readString(rec.directory().resolve("meta.json"), StandardCharsets.UTF_8);
            checks++;
            ok = meta.contains("redact-secret-game") && !meta.contains("SECRET-HAND-CARD-ID");
            failed += check(ok, "pod recorder meta.json stays free of hand data");
        } finally {
            if (prevLogDir == null) {
                System.clearProperty("brommander.logDir");
            } else {
                System.setProperty("brommander.logDir", prevLogDir);
            }
            deleteTree(tempLog);
        }

        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static int check(boolean cond, String label) {
        System.out.println((cond ? "  ok   " : "  FAIL ") + label);
        return cond ? 0 : 1;
    }

    private static void deleteTree(Path dir) {
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Throwable ignore) {
                }
            });
        } catch (Throwable ignore) {
        }
    }

    private static byte[] freshNonce() {
        return PodCrypto.randomBytes(PodCrypto.NONCE_LEN);
    }

    private static String authJson(PodServer server, String keyB64, String token, String hostToken, boolean spectate, byte[] cnonce) {
        return authJsonWithBytes(server, keyB64, token, hostToken, spectate, cnonce);
    }

    private static String authJsonWithBytes(PodServer server, String keyB64, String token, String hostToken,
                                            boolean spectate, byte[] cnonce) {
        byte[] key = PodCrypto.b64uDecode(keyB64);
        JsonObject a = new JsonObject();
        a.addProperty("type", "auth");
        a.addProperty("v", 1);
        a.addProperty("room", server.getRoomId());
        a.addProperty("name", "Tester");
        a.addProperty("nonce", PodCrypto.b64u(cnonce));
        a.addProperty("proof", PodCrypto.b64u(PodCrypto.clientProof(key, server.getRoomId(), cnonce)));
        if (token != null && !token.isEmpty()) {
            a.addProperty("token", token);
        }
        if (hostToken != null && !hostToken.isEmpty()) {
            a.addProperty("hostToken", hostToken);
        }
        if (spectate) {
            a.addProperty("spectate", true);
        }
        return BridgeJson.GSON.toJson(a);
    }

    private static JsonObject awaitAuthOutcome(Raw client, int timeoutSec) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            synchronized (client.messages) {
                for (String m : client.messages) {
                    try {
                        JsonObject o = JsonParser.parseString(m).getAsJsonObject();
                        String t = optString(o, "type", "");
                        if ("auth_ok".equals(t) || "auth_error".equals(t)) {
                            return o;
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
            Thread.sleep(25);
        }
        return null;
    }

    private static String awaitDecryptedType(Raw client, PodCrypto.SessionKeys keys, long seq, String wantedType, int timeoutSec)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            List<String> snapshot;
            synchronized (client.messages) {
                snapshot = new ArrayList<>(client.messages);
            }
            for (String m : snapshot) {
                if (!m.startsWith(PodCrypto.PREFIX)) {
                    continue;
                }
                String text = decryptAnySeq(m, keys);
                if (text == null) {
                    continue;
                }
                try {
                    JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                    if (wantedType.equals(optString(o, "type", ""))) {
                        return text;
                    }
                } catch (Throwable ignore) {
                }
            }
            Thread.sleep(25);
        }
        return null;
    }

    /** Tries the next few server send-sequence numbers; returns plaintext or null. */
    private static String decryptAnySeq(String frame, PodCrypto.SessionKeys keys) {
        try {
            byte[] env = PodCrypto.unframe(frame);
            for (long seq = 0; seq < 16; seq++) {
                try {
                    byte[] plain = PodCrypto.open(keys.s2cEnc, keys.s2cMac, seq, env);
                    return new String(plain, StandardCharsets.UTF_8);
                } catch (Throwable ignore) {
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private static int pongs(Raw client, PodCrypto.SessionKeys keys) {
        int count = 0;
        synchronized (client.messages) {
            for (String m : client.messages) {
                if (!m.startsWith(PodCrypto.PREFIX)) {
                    continue;
                }
                String text = decryptAnySeq(m, keys);
                if (text == null) {
                    continue;
                }
                try {
                    JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                    if ("pong".equals(optString(o, "type", ""))) {
                        count++;
                    }
                } catch (Throwable ignore) {
                }
            }
        }
        return count;
    }

    private static void waitNoConnections(PodServer server) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 4000L;
        while (System.currentTimeMillis() < deadline && !server.getConnections().isEmpty()) {
            Thread.sleep(25);
        }
        Thread.sleep(60);
    }

    private static String optString(JsonObject o, String key) {
        return optString(o, key, null);
    }

    private static String optString(JsonObject o, String key, String def) {
        JsonElement e = o == null ? null : o.get(key);
        return e != null && !e.isJsonNull() && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    private static final class Raw extends WebSocketClient {
        final List<String> messages = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch closed = new CountDownLatch(1);
        volatile int closeCode = 0;
        volatile String closeReason = "";

        Raw(URI uri) {
            super(uri);
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
        }

        @Override
        public void onMessage(String message) {
            messages.add(message);
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            closeCode = code;
            closeReason = reason == null ? "" : reason;
            closed.countDown();
        }

        @Override
        public void onError(Exception ex) {
        }

        int count(String needle) {
            int n = 0;
            synchronized (messages) {
                for (String m : messages) {
                    if (m.contains(needle)) {
                        n++;
                    }
                }
            }
            return n;
        }
    }
}
