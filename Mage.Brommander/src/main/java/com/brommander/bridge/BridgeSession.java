package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mage.cards.decks.Deck;
import mage.cards.decks.DeckCardLists;
import mage.cards.decks.importer.DeckImporter;
import mage.constants.ManaType;
import mage.constants.MultiplayerAttackOption;
import mage.constants.PlayerAction;
import mage.constants.RangeOfInfluence;
import mage.game.CommanderDuel;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.events.Listener;
import mage.game.events.PlayerQueryEvent;
import mage.game.events.TableEvent;
import mage.game.stack.StackObject;
import mage.game.match.MatchOptions;
import mage.game.mulligan.MulliganType;
import mage.player.ai.ComputerPlayer7;
import mage.player.human.HumanPlayer;
import mage.players.Player;
import mage.util.ThreadUtils;
import org.apache.log4j.Logger;

import java.io.File;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One real XMage Commander duel: a HumanPlayer controlled over JSON messages
 * and a ComputerPlayer7 AI opponent. The game runs on its own GAME thread, the
 * same way XMage's server drives games, but without JBoss/Jetty.
 */
public final class BridgeSession {

    private static final Logger LOGGER = Logger.getLogger(BridgeSession.class);

    public interface Sender {
        void send(JsonObject message);
    }

    private final Sender sender;
    private final String humanDeckPath;
    private final String aiDeckPath;
    private final String humanDeckLabel;
    private final String aiDeckLabel;

    private volatile Game game;
    private volatile HumanPlayer human;
    private volatile ComputerPlayer7 ai;
    private volatile UUID humanId;
    private volatile UUID aiId;
    private volatile Thread gameThread;
    private volatile boolean started;
    private volatile boolean finished;
    private volatile String pendingQueryId;
    private volatile JsonObject pendingQueryMsg;
    private volatile long lastStateSentMs;
    /** True after Resolve All until a real query/final state arrives. */
    private volatile boolean fastResolving;
    private volatile long lastResolveProgressMs;
    private volatile boolean rollingBack;
    private final AtomicInteger querySeq = new AtomicInteger();
    /** Shared 4 s countdown for step-ending auto-passes (see PassClock). */
    private final PassClock passClock;

    // Always-on diagnostics + safety nets.
    private volatile GameRecorder recorder;
    private volatile String diagnosticsDir = "";
    private volatile long lastProgressMs = System.currentTimeMillis();
    private volatile String fatalErrorSummary = "";
    private volatile boolean fatalErrorSent;
    private final AtomicBoolean overSent = new AtomicBoolean();
    private final AtomicBoolean aborting = new AtomicBoolean();
    private final LogLoopGuard loopGuard = new LogLoopGuard(10, 12000L);
    private volatile boolean loopReported;
    private final PromptLoopGuard promptLoopGuard = new PromptLoopGuard(
            Integer.getInteger("brommander.promptLoopLimit", 150),
            Long.getLong("brommander.promptLoopWindowMs", 10000L));
    private volatile String lastPromptProgress = "";
    private ScheduledExecutorService watchdog;
    private static final long WATCHDOG_TIMEOUT_MS = Long.getLong("brommander.watchdogMs", 150_000L);

    public BridgeSession(Sender sender, String humanDeckPath, String aiDeckPath) {
        this.sender = sender;
        this.humanDeckPath = humanDeckPath;
        this.aiDeckPath = aiDeckPath;
        this.humanDeckLabel = deckLabel(humanDeckPath);
        this.aiDeckLabel = deckLabel(aiDeckPath);
        this.passClock = new PassClock(new PassClock.Hooks() {
            @Override
            public void broadcast(JsonObject msg) {
                if (humanId != null) {
                    msg.addProperty("playerId", humanId.toString());
                }
                sendOut(msg);
            }

            @Override
            public void deliverPass(int seat, String queryId) {
                deliverClockPass(queryId);
            }

            @Override
            public boolean hasQuery(int seat, String queryId) {
                String pending = pendingQueryId;
                return pending != null && pending.equals(queryId);
            }
        });
    }

    private void deliverClockPass(String queryId) {
        HumanPlayer h = human;
        String pending = pendingQueryId;
        if (h == null || pending == null || !pending.equals(queryId)) {
            return;
        }
        pendingQueryId = null;
        pendingQueryMsg = null;
        touchProgress();
        h.setResponseBoolean(false);
    }

    /** Client asks to hold its step-ending auto-pass behind the shared countdown. */
    public void passIntent(String queryId) {
        if (human == null || finished) {
            sendError("not_started", "No game is running");
            return;
        }
        if (!passClock.arm(0, queryId)) {
            sendError("stale_query", "Ignored pass_intent for " + BridgeJson.s(queryId) + " (stale or already answered)");
        }
    }

    /** Any seat may hold the running countdown (solo: the human seat). */
    public void passHold(String queryId) {
        passClock.hold(0);
    }

    public boolean isStarted() {
        return started;
    }

    public boolean isFinished() {
        return finished;
    }

    public String getGameId() {
        return game != null ? game.getId().toString() : "";
    }

    public String getHumanId() {
        return humanId != null ? humanId.toString() : "";
    }

    public String getAiId() {
        return aiId != null ? aiId.toString() : "";
    }

    public String getPendingQueryId() {
        return pendingQueryId;
    }

    /**
     * Replays the current table, the pending query and the pass clock to the
     * solo client (the Resync button's server side).
     */
    public void requestResync() {
        Game g = game;
        UUID hid = humanId;
        if (g == null || hid == null || finished) {
            return;
        }
        try {
            fastResolving = false;
            JsonObject st = new JsonObject();
            st.addProperty("type", "state");
            st.add("state", BridgeJson.state(g, hid, false, false));
            sendOut(st);
            JsonObject pending = pendingQueryMsg;
            if (pending != null && pendingQueryId != null) {
                sendOut(pending);
            }
            if (human != null && pendingQueryId != null) {
                JsonObject clock = passClock.snapshot();
                if (clock != null) {
                    sendOut(clock);
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Solo resync failed", t);
        }
    }

    private static String deckLabel(String path) {
        if (path == null) {
            return "";
        }
        String name = new File(path).getName();
        if (name.toLowerCase().endsWith(".json")) {
            name = name.substring(0, name.length() - 5);
        }
        return name;
    }

    /**
     * Loads decks, seats the players and starts the game on its GAME thread.
     * The card database must already be scanned (see BridgeServer/BridgeMain).
     */
    public synchronized void start() throws Exception {
        if (started) {
            throw new IllegalStateException("Session already started");
        }
        Deck humanDeck = loadDeck(humanDeckPath, "human");
        Deck aiDeck = loadDeck(aiDeckPath, "ai");

        CommanderDuel newGame = new CommanderDuel(
                MultiplayerAttackOption.LEFT,
                RangeOfInfluence.ONE,
                new BridgeLondonMulligan(1),
                40,
                7
        );
        HumanPlayer newHuman = new HumanPlayer("You", RangeOfInfluence.ONE, 0);
        ComputerPlayer7 newAi = new ComputerPlayer7("Opponent", RangeOfInfluence.ONE, 6);
        // Optional test/diagnostics override to bound AI simulation time.
        Integer thinkSecs = Integer.getInteger("brommander.aiThinkSecs");
        if (thinkSecs != null && thinkSecs > 0) {
            try {
                newAi.setMaxThinkTimeSecs(thinkSecs);
            } catch (Throwable ignore) {
            }
        }

        MatchOptions matchOptions = new MatchOptions("Brommander", "Commander Two Player Duel", false);
        matchOptions.setRollbackTurnsAllowed(true);
        matchOptions.setWinsNeeded(1);
        matchOptions.setRange(RangeOfInfluence.ONE);
        matchOptions.setAttackOption(MultiplayerAttackOption.LEFT);
        mage.game.CommanderDuelMatch match = new mage.game.CommanderDuelMatch(matchOptions);
        match.addPlayer(newHuman, humanDeck);
        match.addPlayer(newAi, aiDeck);

        seat(newGame, newHuman, humanDeck);
        seat(newGame, newAi, aiDeck);

        // Let the Godot client decide which priority windows to skip (SMART /
        // STRICT / OFF). XMage's default skip steps would hide End Step,
        // Begin Combat and Upkeep windows even when the player can act there.
        newHuman.setUserData(BridgePlayers.userData());
        newHuman.setStagedManaPayment(true);

        GameOptions options = new GameOptions();
        options.testMode = false;
        options.skipInitShuffling = false; // fresh shuffled library for every game/rematch
        options.stopOnTurn = Integer.getInteger("brommander.maxTurns", 80); // safety valve so a broken client can never hang forever
        options.rollbackTurnsAllowed = true; // XMage turn-boundary snapshots for Rewind Turn
        newGame.setGameOptions(options);
        newGame.setStartMessage("Brommander XMage duel");
        ZoneMoveWatcher.install(newGame);

        this.game = newGame;
        this.human = newHuman;
        this.ai = newAi;
        this.humanId = newHuman.getId();
        this.aiId = newAi.getId();
        this.started = true;
        this.finished = false;

        newGame.addTableEventListener((Listener<TableEvent>) this::onTableEvent);
        newGame.addPlayerQueryEventListener((Listener<PlayerQueryEvent>) this::onQuery);

        Map<String, String> meta = new HashMap<>();
        meta.put("mode", "solo");
        meta.put("humanDeck", humanDeckLabel);
        meta.put("aiDeck", aiDeckLabel);
        meta.put("humanDeckPath", new File(humanDeckPath).getAbsolutePath());
        meta.put("aiDeckPath", new File(aiDeckPath).getAbsolutePath());
        meta.put("humanPlayerId", humanId.toString());
        meta.put("aiPlayerId", aiId.toString());
        meta.put("bridgeLog", Diagnostics.logRoot().resolve("bridge-xmage.log").toString());
        GameRecorder rec = GameRecorder.forSession("solo", newGame.getId().toString(), meta);
        this.recorder = rec;
        this.diagnosticsDir = rec.directory().toAbsolutePath().toString();

        JsonObject startedMsg = new JsonObject();
        startedMsg.addProperty("type", "game_started");
        startedMsg.addProperty("protocol", 1);
        startedMsg.addProperty("gameId", newGame.getId().toString());
        startedMsg.addProperty("humanPlayerId", humanId.toString());
        startedMsg.addProperty("aiPlayerId", aiId.toString());
        startedMsg.addProperty("humanDeck", humanDeckLabel);
        startedMsg.addProperty("aiDeck", aiDeckLabel);
        startedMsg.addProperty("humanDeckPath", new File(humanDeckPath).getAbsolutePath());
        startedMsg.addProperty("aiDeckPath", new File(aiDeckPath).getAbsolutePath());
        startedMsg.addProperty("diagnosticsDir", diagnosticsDir);
        sendOut(startedMsg);

        gameThread = new Thread(this::runGame, ThreadUtils.THREAD_PREFIX_GAME + " " + newGame.getId());
        gameThread.setDaemon(true);
        startWatchdog();
        gameThread.start();
    }

    private static void seat(CommanderDuel game, Player player, Deck deck) {
        player.init(game);
        game.loadCards(deck.getCards(), player.getId());
        game.loadCards(deck.getSideboard(), player.getId());
        game.addPlayer(player, deck);
    }

    private static Deck loadDeck(String path, String who) throws Exception {
        StringBuilder messages = new StringBuilder();
        DeckCardLists list = DeckImporter.importDeckFromFile(path, messages, false);
        if (list == null || list.getCards() == null || list.getCards().isEmpty()) {
            throw new IllegalArgumentException("Could not import " + who + " deck from " + path
                    + (messages.length() > 0 ? " (" + messages + ")" : ""));
        }
        Deck deck = Deck.load(list, false, false);
        if (messages.length() > 0) {
            LOGGER.info("Deck import notes for " + who + ": " + messages.toString().trim().replace('\n', ' '));
        }
        return deck;
    }

    private void touchProgress() {
        lastProgressMs = System.currentTimeMillis();
    }

    private int safeTurn() {
        try {
            return game != null ? game.getTurnNum() : 0;
        } catch (Throwable ignore) {
            return 0;
        }
    }

    /** Sends a protocol frame to the client and records it in the session folder. */
    private void sendOut(JsonObject message) {
        if (message == null) {
            return;
        }
        touchProgress();
        GameRecorder rec = recorder;
        if (rec != null) {
            try {
                rec.protocol("out", message);
                String type = message.has("type") ? message.get("type").getAsString() : "";
                if ("state".equals(type)) {
                    if (message.has("state") && message.get("state").isJsonObject()) {
                        rec.state(message.getAsJsonObject("state"));
                    }
                } else if ("query".equals(type)) {
                    if (message.has("state") && message.get("state").isJsonObject()) {
                        rec.state(message.getAsJsonObject("state"));
                    }
                    rec.log("info", "query " + BridgeJson.s(message.has("id") ? message.get("id").getAsString() : "")
                            + " " + BridgeJson.s(message.has("queryType") ? message.get("queryType").getAsString() : "")
                            + " - " + BridgeJson.s(message.has("message") ? message.get("message").getAsString() : ""));
                } else if ("log".equals(type)) {
                    rec.log(message.has("level") ? message.get("level").getAsString() : "info",
                            message.has("message") ? message.get("message").getAsString() : "");
                } else if ("game_started".equals(type) || "game_over".equals(type)) {
                    rec.log("info", "sent " + type
                            + (message.has("error") ? " error=" + BridgeJson.s(message.get("error").getAsString()) : ""));
                } else if ("error".equals(type)) {
                    rec.log("error", "sent error " + BridgeJson.s(message.has("code") ? message.get("code").getAsString() : "")
                            + ": " + BridgeJson.s(message.has("message") ? message.get("message").getAsString() : ""));
                }
            } catch (Throwable ignore) {
            }
        }
        sender.send(message);
    }

    /** Records a client frame (called by BridgeServer before dispatching). */
    public void recordInbound(JsonObject message) {
        touchProgress();
        GameRecorder rec = recorder;
        if (rec != null && message != null) {
            try {
                rec.protocol("in", message);
            } catch (Throwable ignore) {
            }
        }
    }

    private void startWatchdog() {
        stopWatchdog();
        long timeout = WATCHDOG_TIMEOUT_MS;
        if (timeout <= 0) {
            return;
        }
        watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bridge-watchdog");
            t.setDaemon(true);
            return t;
        });
        watchdog.scheduleAtFixedRate(() -> {
            try {
                if (finished || aborting.get()) {
                    return;
                }
                long now = System.currentTimeMillis();
                // A visible prompt means the human is deciding; not a stall.
                if (pendingQueryId != null) {
                    lastProgressMs = now;
                    return;
                }
                Thread gt = gameThread;
                if (gt != null && gt.isAlive() && now - lastProgressMs > timeout) {
                    abortWithError("watchdog_timeout", "game_timeout",
                            "The game engine stopped making progress for "
                                    + ((now - lastProgressMs) / 1000) + " seconds and was stopped.",
                            null, Map.of("pendingQuery", "", "turns", String.valueOf(safeTurn())));
                }
            } catch (Throwable ignore) {
            }
        }, 1000, 1000, TimeUnit.MILLISECONDS);
    }

    private void stopWatchdog() {
        ScheduledExecutorService w = watchdog;
        watchdog = null;
        if (w != null) {
            try {
                w.shutdownNow();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * Records a fatal failure, tells the client why, ends the game cleanly and
     * keeps a diagnostics session folder. Never leaves the client or XMage
     * waiting on a prompt that will never arrive.
     */
    private void abortWithError(String stage, String code, String userMessage, Throwable t, Map<String, String> extra) {
        if (!aborting.compareAndSet(false, true)) {
            return;
        }
        String summary = userMessage == null ? "The game stopped due to an error."
                : userMessage;
        fatalErrorSummary = summary;
        GameRecorder rec = recorder;
        if (rec != null) {
            try {
                Map<String, String> ex = new HashMap<>();
                if (extra != null) {
                    ex.putAll(extra);
                }
                ex.put("gameId", game != null ? game.getId().toString() : "");
                ex.put("humanId", humanId != null ? humanId.toString() : "");
                ex.put("aiId", aiId != null ? aiId.toString() : "");
                ex.put("turns", String.valueOf(safeTurn()));
                rec.failure(stage, summary, t, ex);
            } catch (Throwable ignore) {
            }
        }
        LOGGER.error("Stopping game after " + stage + ": " + summary, t);
        sendError(code, summary);
        // End the game on the engine side (async concede wakes a waiting response).
        try {
            Game g = game;
            HumanPlayer h = human;
            if (g != null && humanId != null) {
                g.setConcedingPlayer(humanId);
            }
            if (h != null) {
                h.signalPlayerConcede(true);
            }
            if ("game_timeout".equals(code) || "loop_detected".equals(code)) {
                if (g != null && aiId != null) {
                    g.setConcedingPlayer(aiId);
                }
            }
        } catch (Throwable ignore) {
        }
        // Always give the UI an immediate, recoverable game_over for fatal
        // failures so it can never hang behind a missing result.
        emitStoppedGameOver(code, summary);
        if ("game_timeout".equals(code) || "loop_detected".equals(code)) {
            try {
                HumanPlayer h = human;
                if (h != null) {
                    h.abort();
                }
                Thread gt = gameThread;
                if (gt != null && gt != Thread.currentThread()) {
                    gt.interrupt();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private void emitStoppedGameOver(String code, String message) {
        finished = true;
        fastResolving = false;
        pendingQueryId = null;
        pendingQueryMsg = null;
        passClock.shutdown();
        stopWatchdog();
        if (!overSent.compareAndSet(false, true)) {
            return;
        }
        JsonObject over = new JsonObject();
        over.addProperty("type", "game_over");
        boolean ended = false;
        int turns = 0;
        try {
            ended = game != null && game.hasEnded();
            turns = game != null ? game.getTurnNum() : 0;
        } catch (Throwable ignore) {
        }
        over.addProperty("ended", ended);
        over.addProperty("stopped", true);
        over.addProperty("errorCode", code);
        over.addProperty("turns", turns);
        over.addProperty("resultText", "Game stopped");
        over.addProperty("winnerPlayerId", "");
        over.addProperty("winnerName", "");
        over.addProperty("humanWon", false);
        over.addProperty("error", message);
        if (!diagnosticsDir.isEmpty()) {
            over.addProperty("diagnosticsDir", diagnosticsDir);
        }
        try {
            if (game != null && humanId != null) {
                over.add("state", BridgeJson.state(game, humanId));
            }
        } catch (Throwable ignore) {
        }
        sendOut(over);
    }

    private void runGame() {
        Throwable failure = null;
        JsonObject finalState = null;
        try {
            ThreadUtils.setGameThreadStatus(game.getId(), "");
            touchProgress();
            // Let the AI pick the starting player: this keeps the human out of
            // an extra pre-game dialog while still using XMage's real turn order.
            game.start(aiId);
            try {
                finalState = BridgeJson.state(game, humanId);
            } catch (Throwable t) {
                LOGGER.warn("Could not capture final state", t);
            }
        } catch (Throwable t) {
            failure = t;
            LOGGER.error("Game thread failed", t);
        } finally {
            try {
                ThreadUtils.setGameThreadIdle(game.getId());
            } catch (Throwable ignore) {
            }
        }
        finished = true;
        pendingQueryId = null;
        pendingQueryMsg = null;
        passClock.shutdown();
        stopWatchdog();

        GameRecorder rec = recorder;
        String errorSummary = failure != null
                ? failure.getClass().getSimpleName() + ": " + BridgeJson.s(failure.getMessage())
                : fatalErrorSummary;
        if (failure != null) {
            if (rec != null && !rec.hasFailure()) {
                rec.failure("game_thread", errorSummary, failure, Map.of("turns", String.valueOf(safeTurn())));
            }
            sendError("game_error", errorSummary);
        }
        if (overSent.compareAndSet(false, true)) {
            JsonObject over = new JsonObject();
            over.addProperty("type", "game_over");
            over.addProperty("ended", game.hasEnded());
            over.addProperty("turns", game.getTurnNum());
            over.addProperty("resultText", BridgeJson.s(game.getWinner()));
            String winnerId = "";
            String winnerName = "";
            try {
                for (Player p : game.getPlayers().values()) {
                    if (p.hasWon()) {
                        winnerId = p.getId().toString();
                        winnerName = p.getName();
                        break;
                    }
                }
            } catch (Throwable ignore) {
            }
            over.addProperty("winnerPlayerId", winnerId);
            over.addProperty("winnerName", BridgeJson.clean(winnerName));
            over.addProperty("humanWon", !winnerId.isEmpty() && winnerId.equals(humanId != null ? humanId.toString() : ""));
            if (errorSummary != null && !errorSummary.isEmpty()) {
                over.addProperty("error", errorSummary);
            }
            if (!diagnosticsDir.isEmpty()) {
                over.addProperty("diagnosticsDir", diagnosticsDir);
            }
            if (finalState != null) {
                over.add("state", finalState);
            }
            sendOut(over);
        }
        if (rec != null) {
            try {
                rec.finish((failure != null || (errorSummary != null && !errorSummary.isEmpty())) ? "error" : "finished");
            } catch (Throwable ignore) {
            }
        }
    }

    private void resetPromptLoopOnProgress() {
        String key = promptProgressKey();
        if (!key.equals(lastPromptProgress)) {
            lastPromptProgress = key;
            promptLoopGuard.reset();
        }
    }

    private String promptProgressKey() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append(game.getTurnNum()).append('|').append(game.getTurnStepType())
                    .append('|').append(game.getState().getActivePlayerId())
                    .append('|').append(game.getState().getPriorityPlayerId())
                    .append('|').append(game.getStack().size());
            for (StackObject so : game.getStack()) {
                if (so != null) {
                    sb.append(':').append(so.getId());
                }
            }
            for (Player p : game.getState().getPlayers().values()) {
                if (p == null) {
                    continue;
                }
                sb.append('|').append(p.getId())
                        .append('=').append(p.getLife())
                        .append('/').append(p.getHand() != null ? p.getHand().size() : 0)
                        .append('/').append(p.getLibrary() != null ? p.getLibrary().size() : 0)
                        .append('/').append(p.getGraveyard() != null ? p.getGraveyard().size() : 0);
            }
            sb.append('|').append(game.getBattlefield().getAllPermanents().size());
        } catch (Throwable ignore) {
        }
        return sb.toString();
    }

    private void onQuery(PlayerQueryEvent event) {
        if (event == null || game == null || humanId == null) {
            return;
        }
        if (!humanId.equals(event.getPlayerId())) {
            return;
        }
        fastResolving = false;
        touchProgress();
        try {
            // Test-only fault injection: -Dbrommander.fault=query proves a
            // mapping failure answers/logs and ends the game instead of hanging.
            if ("query".equals(System.getProperty("brommander.fault"))) {
                throw new IllegalStateException("Injected query mapping failure (test)");
            }
            // Guard against a runaway prompt loop (same prompt repeated hundreds
            // of times by a confused engine/client) before it floods the table.
            // Reset the counters whenever the game made meaningful progress
            // (turn/step/stack/life/zone counts). The AI matrix advances many
            // turns in <10 s; identical prompt text across different steps is
            // normal fast play, not a loop.
            resetPromptLoopOnProgress();
            String loopKey = event.getQueryType() + "|" + BridgeJson.clean(event.getMessage());
            if (promptLoopGuard.tripped(loopKey, System.currentTimeMillis())) {
                abortWithError("prompt_loop", "loop_detected",
                        "The game engine repeated the same prompt too many times in a row and was stopped: "
                                + BridgeJson.s(event.getMessage()),
                        null, Map.of("queryType", String.valueOf(event.getQueryType())));
                return;
            }
            JsonObject state;
            if (event.getQueryType() == PlayerQueryEvent.QueryType.PERSONAL_MESSAGE) {
                state = null;
            } else if (event.getQueryType() == PlayerQueryEvent.QueryType.SELECT) {
                Map<String, Serializable> opts = event.getOptions();
                boolean isAttackers = opts != null && opts.containsKey("possibleAttackers");
                boolean isBlockers = opts != null && opts.containsKey("possibleBlockers");
                boolean isPriority = !isAttackers && !isBlockers;
                state = BridgeJson.state(game, humanId, isPriority, false);
            } else if (event.getQueryType() == PlayerQueryEvent.QueryType.PLAY_MANA) {
                state = BridgeJson.state(game, humanId, false, true);
            } else {
                state = BridgeJson.state(game, humanId, false, false);
            }
            if (state == null) {
                JsonObject log = new JsonObject();
                log.addProperty("type", "log");
                log.addProperty("level", "personal");
                log.addProperty("message", BridgeJson.clean(event.getMessage()));
                sendOut(log);
                return;
            }
            String qid = "q" + querySeq.incrementAndGet();
            passClock.cancel("new_query");
            JsonObject q = QueryMapper.query(event, game, humanId, qid);
            if (q.has("unsupported") && q.get("unsupported").getAsBoolean()) {
                throw new IllegalStateException("Unsupported query type: " + event.getQueryType());
            }
            q.add("state", state);
            pendingQueryMsg = q;
            pendingQueryId = qid;
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Query " + qid + " " + event.getQueryType() + " " + BridgeJson.clean(event.getMessage()));
            }
            sendOut(q);
        } catch (Throwable t) {
            LOGGER.error("Failed to map query " + event.getQueryType(), t);
            Map<String, String> extra = new HashMap<>();
            extra.put("queryType", String.valueOf(event.getQueryType()));
            extra.put("queryMessage", BridgeJson.s(event.getMessage()));
            abortWithError("query_mapping", "query_error",
                    "The game engine asked for a prompt this client could not prepare ("
                            + event.getQueryType() + "): " + t.getClass().getSimpleName()
                            + ": " + BridgeJson.s(t.getMessage()), t, extra);
        }
    }

    private void onTableEvent(TableEvent event) {
        if (event == null || game == null || humanId == null) {
            return;
        }
        touchProgress();
        try {
            switch (event.getEventType()) {
                case UPDATE: {
                    // Coalesce updates: every query carries a fresh state too.
                    // Do not broadcast intermediate snapshots while XMage is
                    // restoring a rollback turn; the next query carries the
                    // settled state.
                    if (rollingBack) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    if (fastResolving) {
                        HumanPlayer h = human;
                        boolean stillSkipping = h != null && h.getPassedUntilStackResolved()
                                && game != null && !game.getStack().isEmpty();
                        if (stillSkipping) {
                            if (now - lastResolveProgressMs < 100) {
                                return;
                            }
                            lastResolveProgressMs = now;
                            sendOut(BridgeJson.resolveProgress(game, humanId));
                            break;
                        }
                        // Stack finished or engine cleared the skip: deliver
                        // the final full table state immediately.
                        fastResolving = false;
                        lastStateSentMs = 0;
                    }
                    if (now - lastStateSentMs < 90) {
                        return;
                    }
                    lastStateSentMs = now;
                    JsonObject m = new JsonObject();
                    m.addProperty("type", "state");
                    m.add("state", BridgeJson.state(game, humanId, false, false));
                    sendOut(m);
                    break;
                }
                case INFO:
                case STATUS: {
                    String cleanMsg = BridgeJson.clean(event.getMessage());
                    JsonObject m = new JsonObject();
                    m.addProperty("type", "log");
                    m.addProperty("level", event.getEventType() == TableEvent.EventType.STATUS ? "status" : "info");
                    m.addProperty("message", cleanMsg);
                    sendOut(m);
                    if (!loopReported && loopGuard.observe(cleanMsg, System.currentTimeMillis())) {
                        loopReported = true;
                        try {
                            if (game != null) {
                                game.end();
                            }
                        } catch (Throwable ignore) {
                        }
                        abortWithError("loop_detected", "loop_detected",
                                "The game engine detected a repeating action (possible infinite loop): " + cleanMsg,
                                null, Map.of("repeatedLine", cleanMsg));
                    }
                    break;
                }
                case ERROR: {
                    StringBuilder sb = new StringBuilder(BridgeJson.clean(event.getMessage()));
                    if (event.getException() != null) {
                        sb.append(" (").append(event.getException().getClass().getSimpleName()).append(')');
                    }
                    sendError("game_error", sb.toString());
                    GameRecorder rec = recorder;
                    if (rec != null) {
                        rec.failure("engine_error_event", sb.toString(), event.getException(),
                                Map.of("turns", String.valueOf(safeTurn())));
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            LOGGER.warn("Table event handling failed for " + event.getEventType(), t);
            GameRecorder rec = recorder;
            if (rec != null) {
                rec.log("warn", "Table event handling failed for " + event.getEventType() + "\n" + Diagnostics.stackTrace(t));
            }
        }
    }

    private void sendError(String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "error");
        o.addProperty("code", code);
        o.addProperty("message", BridgeJson.s(message));
        if (!diagnosticsDir.isEmpty()) {
            o.addProperty("diagnosticsDir", diagnosticsDir);
        }
        sendOut(o);
    }

    // ------------------------------------------------------------------
    // Client responses
    // ------------------------------------------------------------------

    private boolean acceptResponse(String queryId, String kind) {
        String pending = pendingQueryId;
        if (pending == null) {
            sendError("no_pending_query", "No query is waiting for a " + kind + " response");
            return false;
        }
        if (queryId != null && !queryId.isEmpty() && !queryId.equals(pending)) {
            sendError("stale_query", "Ignored " + kind + " response for " + queryId + " (waiting for " + pending + ")");
            return false;
        }
        // Clear first so duplicate answers for the same query are rejected.
        pendingQueryId = null;
        pendingQueryMsg = null;
        passClock.cancel("answered");
        return true;
    }

    public void respondUuid(String queryId, String uuidText) {
        if (human == null || !acceptResponse(queryId, "uuid")) {
            return;
        }
        try {
            UUID id = UUID.fromString(uuidText.trim());
            human.setResponseUUID(id);
        } catch (Exception e) {
            sendError("bad_uuid", "Invalid UUID: " + uuidText);
        }
    }

    public void respondBoolean(String queryId, boolean value) {
        if (human == null || !acceptResponse(queryId, "boolean")) {
            return;
        }
        human.setResponseBoolean(value);
    }

    public void respondString(String queryId, String value) {
        if (human == null || !acceptResponse(queryId, "string")) {
            return;
        }
        if (value == null) {
            sendError("bad_string", "String response cannot be null");
            return;
        }
        human.setResponseString(value);
    }

    public void respondInteger(String queryId, int value) {
        if (human == null || !acceptResponse(queryId, "integer")) {
            return;
        }
        human.setResponseInteger(value);
    }

    public void respondManaType(String queryId, String manaType) {
        if (human == null || !acceptResponse(queryId, "mana")) {
            return;
        }
        try {
            ManaType mt = ManaType.valueOf(manaType.trim().toUpperCase());
            human.setResponseManaType(humanId, mt);
        } catch (Exception e) {
            sendError("bad_mana_type", "Unknown mana type: " + manaType);
        }
    }

    /**
     * Solo rewind: aborts the current prompt and restores an XMage turn-boundary
     * snapshot. turns=0 returns to the start of the current turn (Undo This
     * Turn); turns=1 returns to the start of the previous player's turn.
     */
    public void rewindTurn(int turns) {
        Game g = game;
        HumanPlayer h = human;
        if (g == null || h == null || finished) {
            sendError("not_started", "No game is running");
            return;
        }
        if (turns < 0 || turns > 1) {
            sendError("bad_rewind", "Unsupported rewind amount: " + turns);
            return;
        }
        boolean can;
        synchronized (g) {
            can = g.canRollbackTurns(turns);
        }
        if (!can) {
            sendError("rewind_unavailable", turns == 0
                    ? "There is no snapshot of the current turn to undo to yet."
                    : "There is no earlier turn to rewind to yet.");
            return;
        }
        try {
            pendingQueryId = null;
            pendingQueryMsg = null;
            passClock.cancel("rewind");
            System.out.println(turns == 0
                    ? "Solo game: undoing the current turn"
                    : "Solo game: rewinding to the start of the previous turn");
            rollingBack = true;
            try {
                g.rollbackTurns(turns);
            } finally {
                rollingBack = false;
            }
        } catch (Throwable t) {
            LOGGER.warn("Solo rewind failed", t);
            sendError("rewind_failed", "XMage could not rewind the turn.");
        }
    }

    public void sendPlayerAction(String actionName) {
        if (game == null || humanId == null) {
            sendError("not_started", "No game is running");
            return;
        }
        try {
            PlayerAction action = PlayerAction.valueOf(actionName.trim().toUpperCase());
            fastResolving = false;
            passClock.cancel("action");
            game.sendPlayerAction(action, humanId, null);
            if (action == PlayerAction.PASS_PRIORITY_UNTIL_STACK_RESOLVED
                    && game.getStack() != null && !game.getStack().isEmpty()
                    && human != null && human.getPassedUntilStackResolved()) {
                fastResolving = true;
                lastResolveProgressMs = 0;
            }
        } catch (Exception e) {
            fastResolving = false;
            sendError("bad_action", "Unknown player action: " + actionName);
        }
    }

    /**
     * Answers a request_zone for the sole human's own zone. Only the library
     * is exposed; card lists are sorted by name (library order hidden).
     */
    public void sendOwnLibrary(String requestId, String zone) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "zone_snapshot");
        msg.addProperty("requestId", requestId != null ? requestId : "");
        msg.addProperty("zone", zone != null ? zone : "");
        Game g = game;
        UUID hid = humanId;
        if (!"library".equals(zone) || g == null || hid == null || !started || finished) {
            msg.addProperty("ok", false);
            msg.addProperty("error", "Library is not available right now.");
            sendOut(msg);
            return;
        }
        try {
            JsonArray cards = BridgeJson.ownLibrary(g, hid);
            if (cards == null) {
                msg.addProperty("ok", false);
                msg.addProperty("error", "Could not read your library right now - try again.");
            } else {
                msg.add("cards", cards);
                msg.addProperty("playerId", hid.toString());
                msg.addProperty("ok", true);
            }
        } catch (Throwable t) {
            msg.addProperty("ok", false);
            msg.addProperty("error", "Could not read your library (" + t.getClass().getSimpleName() + ")");
        }
        sendOut(msg);
    }

    public void concede() {
        if (game == null || humanId == null) {
            sendError("not_started", "No game is running");
            return;
        }
        try {
            passClock.cancel("conceded");
            game.setConcedingPlayer(humanId);
        } catch (Throwable t) {
            LOGGER.warn("Concede failed", t);
        }
    }

    public void abort() {
        fastResolving = false;
        stopWatchdog();
        passClock.shutdown();
        GameRecorder rec = recorder;
        if (rec != null) {
            rec.log("warn", "session abort requested");
        }
        try {
            HumanPlayer h = human;
            if (h != null) {
                h.abort();
            }
            Thread t = gameThread;
            if (t != null && t.isAlive()) {
                t.interrupt();
            }
        } catch (Throwable ignore) {
        }
    }
}
