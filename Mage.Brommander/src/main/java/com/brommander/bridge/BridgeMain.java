package com.brommander.bridge;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Starts the XMage bridge WebSocket server for the Godot client.
 *
 * <p>Two modes:</p>
 * <ul>
 *   <li><b>solo</b> (default): localhost-only 1v1 bridge (one Godot client, one
 *   human vs the XMage AI), used by "XMage Live Duel".</li>
 *   <li><b>pod</b> ({@code --pod}): the direct-IP online pod server. It binds
 *   {@code --bind} (default 0.0.0.0), accepts up to four remote clients with
 *   invite-code authentication and encrypted frames, and writes the host-only
 *   secrets (room key + host token) to {@code --host-info} for the host's
 *   Godot client. Never share the host-info file; share only the invite code
 *   the host client generates from the room id/key.</li>
 * </ul>
 *
 * <p>Usage (from the bridge/ directory):</p>
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeMain
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeMain -Dexec.args="--port 8765"
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.BridgeMain -Dexec.args="--pod --port 8765 --host-info C:\temp\pod_host.json"
 * </pre>
 */
public final class BridgeMain {

    private BridgeMain() {
    }

    public static void main(String[] args) throws Exception {
        int port = 8765;
        String dataDir = null;
        String readyFile = null;
        boolean pod = false;
        String bind = null;
        String hostInfo = null;
        String logDir = null;
        int maxSeats = PodServer.MAX_SEATS;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--port".equals(a) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--data-dir".equals(a) && i + 1 < args.length) {
                dataDir = args[++i];
            } else if ("--log-dir".equals(a) && i + 1 < args.length) {
                logDir = args[++i];
            } else if ("--ready-file".equals(a) && i + 1 < args.length) {
                readyFile = args[++i];
            } else if ("--pod".equals(a)) {
                pod = true;
            } else if ("--bind".equals(a) && i + 1 < args.length) {
                bind = args[++i];
            } else if ("--host-info".equals(a) && i + 1 < args.length) {
                hostInfo = args[++i];
            } else if ("--max-seats".equals(a) && i + 1 < args.length) {
                maxSeats = Integer.parseInt(args[++i]);
            } else if ("--help".equals(a) || "-h".equals(a)) {
                System.out.println("Options: --port <port> --data-dir <godot/data directory> --ready-file <file>"
                        + " [--log-dir <diagnostics directory>] [--pod] [--bind <address>] [--host-info <file>] [--max-seats 2..4]");
                return;
            } else {
                System.err.println("Unknown argument: " + a);
                System.exit(2);
            }
        }
        if (dataDir == null) {
            dataDir = defaultDataDir();
        }
        if (!new File(dataDir).isDirectory()) {
            System.err.println("Deck data directory not found: " + dataDir);
            System.exit(2);
        }
        if (logDir != null && !logDir.isBlank()) {
            System.setProperty("brommander.logDir", logDir);
        }
        Diagnostics.configureBridgeLogging();
        System.out.println("Bridge diagnostics dir: " + Diagnostics.logRoot().toAbsolutePath());
        System.out.println("Bridge deck data dir: " + new File(dataDir).getAbsolutePath());
        System.out.println("Scanning XMage card database (first run can take ~35s, cached ~15s)...");
        System.out.flush();
        if (pod) {
            runPod(port, bind == null ? "0.0.0.0" : bind, dataDir, readyFile, hostInfo, maxSeats);
        } else {
            runSolo(port, dataDir, readyFile);
        }
    }

    private static void runSolo(int port, String dataDir, String readyFile) throws Exception {
        BridgeServer server = new BridgeServer(port, dataDir);
        server.ensureCardDatabase();
        server.start();
        if (!server.awaitStarted(10)) {
            System.err.println("Bridge server failed to start on port " + port);
            System.exit(1);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
        System.out.println("Brommander bridge listening on ws://127.0.0.1:" + port);
        System.out.println("Waiting for the Godot client (Ctrl+C to stop)...");
        System.out.flush();
        if (readyFile != null) {
            try {
                Files.writeString(Path.of(readyFile), "ws://127.0.0.1:" + port + "\n");
            } catch (Exception e) {
                System.err.println("Could not write ready file: " + e);
            }
        }
        new CountDownLatch(1).await();
    }

    private static void runPod(int port, String bind, String dataDir, String readyFile, String hostInfo, int maxSeats) throws Exception {
        PodServer server = new PodServer(port, bind, dataDir, maxSeats);
        server.ensureCardDatabase();
        server.start();
        if (!server.awaitStarted(10)) {
            System.err.println("Pod server failed to start on " + bind + ":" + port);
            System.exit(1);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
        System.out.println("Brommander pod server listening on ws://" + bind + ":" + port);
        System.out.println("Room " + server.getRoomId() + " - waiting for players (Ctrl+C to stop)...");
        System.out.flush();
        if (readyFile != null) {
            try {
                Files.writeString(Path.of(readyFile), "ws://" + bind + ":" + port + "\n");
            } catch (Exception e) {
                System.err.println("Could not write ready file: " + e);
            }
        }
        if (hostInfo != null) {
            // Host-only secrets: room id, room key (the invite-code secret) and
            // the host token. The Godot host UI reads this once to build the
            // invite code and to authenticate as host; remote players never
            // receive this file's contents (only what the host puts in the
            // invite: room id + key, never the host token).
            String json = "{\n"
                    + "  \"v\": 1,\n"
                    + "  \"room\": \"" + server.getRoomId() + "\",\n"
                    + "  \"key\": \"" + server.getRoomKeyB64() + "\",\n"
                    + "  \"hostToken\": \"" + server.getHostToken() + "\",\n"
                    + "  \"port\": " + port + ",\n"
                    + "  \"bind\": \"" + server.getBindAddress() + "\"\n"
                    + "}\n";
            try {
                Files.writeString(Path.of(hostInfo), json, StandardCharsets.UTF_8);
            } catch (Exception e) {
                System.err.println("Could not write host info file: " + e);
            }
        }
        new CountDownLatch(1).await();
    }

    static String defaultDataDir() {
        String[] candidates = new String[]{"../godot/data", "godot/data", "data"};
        for (String c : candidates) {
            if (new File(c).isDirectory()) {
                return c;
            }
        }
        return "../godot/data";
    }
}
