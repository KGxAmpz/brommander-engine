package com.brommander.bridge;

import org.apache.log4j.Appender;
import org.apache.log4j.FileAppender;
import org.apache.log4j.Logger;
import org.apache.log4j.PatternLayout;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Central location for always-on bridge diagnostics.
 *
 * <p>Production logs live under {@code %LOCALAPPDATA%/Brommander/logs} (or
 * {@code ~/.brommander/logs}); tests/scripts can redirect with the
 * {@code BROMMANDER_LOG_DIR} environment variable or the
 * {@code brommander.logDir} system property. Every game writes its own
 * {@code sessions/<timestamp>-<game>} folder containing meta.json,
 * protocol.jsonl, bridge.log, last_state.json and (on failure) failure.json.</p>
 */
public final class Diagnostics {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final int MAX_SESSION_DIRS = 40;
    private static final Object LOCK = new Object();
    private static boolean loggingConfigured;
    private static boolean handlerInstalled;

    private Diagnostics() {
    }

    public static Path logRoot() {
        String env = System.getenv("BROMMANDER_LOG_DIR");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim());
        }
        String prop = System.getProperty("brommander.logDir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim());
        }
        String local = System.getenv("LOCALAPPDATA");
        if (local != null && !local.isBlank()) {
            return Path.of(local, "Brommander", "logs");
        }
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".brommander", "logs");
    }

    public static Path sessionsRoot() {
        return logRoot().resolve("sessions");
    }

    static String stamp() {
        return LocalDateTime.now().format(STAMP);
    }

    static String shortId(String id) {
        if (id == null || id.isBlank()) {
            return "game";
        }
        String clean = id.replaceAll("[^A-Za-z0-9]", "");
        return clean.length() > 8 ? clean.substring(0, 8) : clean;
    }

    static String stackTrace(Throwable t) {
        if (t == null) {
            return "";
        }
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    /**
     * Routes XMage/Log4j error output to a stable bridge log file and installs
     * a JVM default uncaught exception handler so a crashing bridge leaves a
     * readable crash report. Safe to call multiple times.
     */
    public static void configureBridgeLogging() {
        synchronized (LOCK) {
            if (!loggingConfigured) {
                loggingConfigured = true;
                try {
                    Files.createDirectories(logRoot());
                    Path file = logRoot().resolve("bridge-xmage.log");
                    Logger root = Logger.getRootLogger();
                    boolean exists = false;
                    for (java.util.Enumeration<?> e = root.getAllAppenders(); e.hasMoreElements(); ) {
                        Appender a = (Appender) e.nextElement();
                        if (a instanceof FileAppender) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) {
                        FileAppender appender = new FileAppender(
                                new PatternLayout("%d{HH:mm:ss} %-5p %c{1} - %m%n"),
                                file.toString(), true);
                        appender.setThreshold(org.apache.log4j.Level.WARN);
                        root.addAppender(appender);
                    }
                } catch (Throwable ignore) {
                    // diagnostics must never prevent the bridge from starting
                }
            }
            if (!handlerInstalled) {
                handlerInstalled = true;
                try {
                    Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                        Path crash = logRoot().resolve("bridge-crash-" + stamp() + ".log");
                        String text = "time=" + LocalDateTime.now()
                                + "\nthread=" + (thread != null ? thread.getName() : "?")
                                + "\n" + stackTrace(error);
                        try {
                            Files.createDirectories(logRoot());
                            Files.writeString(crash, text, StandardCharsets.UTF_8);
                        } catch (Throwable ignore) {
                        }
                        System.err.println("Brommander bridge crashed; report saved to " + crash);
                        error.printStackTrace(System.err);
                    });
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** Path of the newest session folder for a game id, or "" if none exists yet. */
    public static String latestSessionForGame(String gameId) {
        if (gameId == null || gameId.isBlank()) {
            return "";
        }
        Path root = sessionsRoot();
        if (!Files.isDirectory(root)) {
            return "";
        }
        try (Stream<Path> stream = Files.list(root)) {
            List<Path> dirs = new ArrayList<>();
            stream.filter(Files::isDirectory).forEach(dirs::add);
            dirs.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
            for (Path dir : dirs) {
                Path meta = dir.resolve("meta.json");
                if (!Files.isRegularFile(meta)) {
                    continue;
                }
                try {
                    String text = Files.readString(meta, StandardCharsets.UTF_8);
                    if (text.contains("\"gameId\": \"" + gameId + "\"")
                            || text.contains("\"gameId\":\"" + gameId + "\"")) {
                        return dir.toAbsolutePath().toString();
                    }
                } catch (Throwable ignore) {
                }
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    public static Path latestSessionDir() {
        Path root = sessionsRoot();
        if (!Files.isDirectory(root)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(root)) {
            return stream.filter(Files::isDirectory)
                    .max(Comparator.comparing(p -> p.getFileName().toString()))
                    .orElse(null);
        } catch (Throwable ignore) {
            return null;
        }
    }

    static void pruneOldSessions() {
        Path root = sessionsRoot();
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> stream = Files.list(root)) {
            List<Path> dirs = new ArrayList<>();
            stream.filter(Files::isDirectory).forEach(dirs::add);
            if (dirs.size() <= MAX_SESSION_DIRS) {
                return;
            }
            dirs.sort(Comparator.comparing((Path p) -> p.getFileName().toString()));
            int remove = dirs.size() - MAX_SESSION_DIRS;
            for (int i = 0; i < remove; i++) {
                deleteTree(dirs.get(i));
            }
        } catch (Throwable ignore) {
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignore) {
                }
            });
        } catch (Throwable ignore) {
        }
    }
}
