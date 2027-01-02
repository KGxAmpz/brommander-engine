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
import mage.game.CommanderDuelMatch;
import mage.game.CommanderFreeForAll;
import mage.game.CommanderFreeForAllMatch;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.events.Listener;
import mage.game.events.PlayerQueryEvent;
import mage.game.events.TableEvent;
import mage.game.match.MatchOptions;
import mage.game.mulligan.MulliganType;
import mage.player.human.HumanPlayer;
import mage.players.Player;
import mage.util.ThreadUtils;
import org.apache.log4j.Logger;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One real multiplayer XMage Commander pod: 2-4 HumanPlayers, each driven by
 * its own remote client over the encrypted pod protocol. Every seat only ever
 * receives game state built from its own XMage GameView (own hand, public
 * zones) and its own PlayerQueryEvents. The game runs on its own GAME thread
 * exactly like XMage's server without JBoss/Jetty.
 */
public final class PodSession {

    private static final Logger LOGGER = Logger.getLogger(PodSession.class);

    /** How the session talks to seats; implemented by PodServer. */
    public interface Transport {
        void toSeat(int seat, JsonObject message);

        void toAll(JsonObject message);

        /** True while a seat still has a live websocket connection. */
        default boolean isSeatConnected(int seat) {
            return true;
        }

        /** Sends to one connected spectator slot (0..MAX_SPECTATORS-1). */
        default void toSpectator(int idx, JsonObject message) {
        }

        /** Sends to every connected spectator. */
        default void toSpectators(JsonObject message) {
        }

        /** Called once on the game thread after every seat received game_over. */
        void finished();
    }

    /** A connected player at game start. */
    public static final class Spec {
        public final int seat;
        public final String name;
        public final String deckId;
        /** Display name for an imported deck; empty for the bundled decks. */
        public final String deckName;
        /** File for an imported deck (stored by the host's bridge); null for bundled decks. */
        public final String deckPath;

        public Spec(int seat, String name, String deckId) {
            this(seat, name, deckId, "", null);
        }

        public Spec(int seat, String name, String deckId, String deckName, String deckPath) {
            this.seat = seat;
            this.name = name;
            this.deckId = deckId;
            this.deckName = deckName == null ? "" : deckName;
            this.deckPath = deckPath;
        }
    }

    private static final class SeatState {
        final int seat;
        final String name;
        final String deckId;
        final String deckName;
        final String deckPath;
        HumanPlayer player;
        UUID playerId;

        SeatState(Spec spec) {
            this.seat = spec.seat;
            this.name = spec.name;
            this.deckId = spec.deckId;
            this.deckName = spec.deckName;
            this.deckPath = spec.deckPath;
        }
    }

    private final String dataDir;
    private final List<SeatState> seats = new ArrayList<>();
    private final Map<Integer, SeatState> bySeat = new HashMap<>();
    private final Map<UUID, SeatState> byPlayer = new HashMap<>();
    private final Transport transport;

    private volatile Game game;
    private volatile Thread gameThread;
    private volatile boolean started;
    private volatile boolean finished;
    private volatile long lastStateSentMs;
    /** Players currently auto-resolving a stack chain (Resolve All). */
    private final Set<UUID> fastResolvingPlayers = ConcurrentHashMap.newKeySet();
    private volatile boolean rollingBack;
    private volatile int startingSeat = -1;

    // Always-on diagnostics + loop guard for pod games.
    private volatile GameRecorder recorder;
    private volatile String diagnosticsDir = "";
    private volatile String fatalErrorSummary = "";
    private final LogLoopGuard loopGuard = new LogLoopGuard(10, 12000L);
    private volatile boolean loopReported;
    private final java.util.concurrent.atomic.AtomicBoolean fatalAbort = new java.util.concurrent.atomic.AtomicBoolean();

    private final AtomicInteger querySeq = new AtomicInteger();
    private final Object queryLock = new Object();
    /** queryId -> owning player. Removed as soon as the answer is accepted. */
    private final Map<String, UUID> queryOwner = new HashMap<>();
    /** playerId -> the one query that player is currently expected to answer. */
    private final Map<UUID, String> pendingByPlayer = new HashMap<>();
    /** playerId -> last pending query message (replayed on reconnect). */
    private final Map<UUID, JsonObject> pendingQuery = new HashMap<>();
    /** Shared 4 s countdown for step-ending auto-passes (see PassClock). */
    private final PassClock passClock;
    /** Unanimous rewind-to-previous-turn vote (XMage rollbackTurns). */
    private final Object rewindLock = new Object();
    private String rewindId = "";
    private int rewindTurns = 1;
    private final Set<Integer> rewindYes = new HashSet<>();
    private ScheduledFuture<?> rewindTimeout;
    /** Seats removed from the game (conceded / conceded by host while disconnected). */
    private final Set<Integer> removedSeats = ConcurrentHashMap.newKeySet();
    /** Last per-seat game_over message for replay when a seat reconnects after the game ended. */
    private final Map<Integer, JsonObject> lastGameOverBySeat = new ConcurrentHashMap<>();
    /** Current rewind request message for replay to a reconnecting seat. */
    private volatile JsonObject lastRewindRequest = null;
    private final ScheduledExecutorService rewindExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "brommander-pod-rewind");
        t.setDaemon(true);
        return t;
    });

    /**
     * Wraps the transport so every outbound frame is saved in the host's
     * diagnostics session folder. Pod frames are recorded as redacted
     * summaries to keep other seats' private cards out of the host's logs.
     */
    private final class RecorderTransport implements Transport {
        private final Transport inner;

        RecorderTransport(Transport inner) {
            this.inner = inner;
        }

        @Override
        public void toSeat(int seat, JsonObject message) {
            recordOut("seat:" + seat, message);
            inner.toSeat(seat, message);
        }

        @Override
        public void toAll(JsonObject message) {
            recordOut("all", message);
            inner.toAll(message);
        }

        @Override
        public boolean isSeatConnected(int seat) {
            return inner.isSeatConnected(seat);
        }

        @Override
        public void toSpectator(int idx, JsonObject message) {
            recordOut("spectator:" + idx, message);
            inner.toSpectator(idx, message);
        }

        @Override
        public void toSpectators(JsonObject message) {
            recordOut("spectators", message);
            inner.toSpectators(message);
        }

        @Override
        public void finished() {
            inner.finished();
        }
    }

    public PodSession(String dataDir, List<Spec> specs, Transport rawTransport) {
        this.dataDir = dataDir;
        this.transport = new RecorderTransport(rawTransport);
        for (Spec spec : specs) {
            SeatState s = new SeatState(spec);
            seats.add(s);
            bySeat.put(spec.seat, s);
        }
        this.passClock = new PassClock(new PassClock.Hooks() {
            @Override
            public void broadcast(JsonObject msg) {
                int st = msg.has("seat") ? msg.get("seat").getAsInt() : -1;
                SeatState ss = bySeat.get(st);
                if (ss != null && ss.playerId != null) {
                    msg.addProperty("playerId", ss.playerId.toString());
                }
                transport.toAll(msg);
            }

            @Override
            public void deliverPass(int seat, String queryId) {
                deliverClockPass(seat, queryId);
            }

            @Override
            public boolean hasQuery(int seat, String queryId) {
                SeatState s = bySeat.get(seat);
                if (s == null || s.playerId == null) {
                    return false;
                }
                synchronized (queryLock) {
                    String pending = pendingByPlayer.get(s.playerId);
                    return pending != null && pending.equals(queryId);
                }
            }
        });
    }

    private void deliverClockPass(int seat, String queryId) {
        SeatState s = bySeat.get(seat);
        if (s == null || s.player == null || s.playerId == null || queryId == null) {
            return;
        }
        if (!transport.isSeatConnected(seat) || !waitingFor().isEmpty()) {
            passClock.cancel("seat_disconnected");
            return;
        }
        synchronized (queryLock) {
            String pending = pendingByPlayer.get(s.playerId);
            if (pending == null || !pending.equals(queryId)) {
                return;
            }
            queryOwner.remove(queryId);
            pendingByPlayer.remove(s.playerId);
            pendingQuery.remove(s.playerId);
        }
        System.out.println("Pod pass clock fired for seat " + seat + " query " + queryId);
        s.player.setResponseBoolean(false);
    }

    /** Seat asks to hold its step-ending auto-pass behind the shared countdown. */
    public void passIntent(int fromSeat, String queryId) {
        if (blockWhileWaiting(fromSeat)) {
            return;
        }
        SeatState s = bySeat.get(fromSeat);
        if (s == null || s.playerId == null || !started || finished) {
            transport.toSeat(fromSeat, errorMessage("not_in_game", "No pod game is running for this seat"));
            return;
        }
        if (!passClock.arm(fromSeat, queryId)) {
            transport.toSeat(fromSeat, errorMessage("stale_query", "Ignored pass_intent for " + BridgeJson.s(queryId) + " (stale or already answered)"));
        }
    }

    /** Any seat may hold the running countdown so the held seat can still act. */
    public void passHold(int fromSeat, String queryId) {
        if (blockWhileWaiting(fromSeat)) {
            return;
        }
        SeatState s = bySeat.get(fromSeat);
        if (s == null || s.playerId == null) {
            return;
        }
        passClock.hold(fromSeat);
    }

    // ------------------------------------------------------------------
    // Unanimous rewind to the start of the previous turn (XMage rollbackTurns)
    // ------------------------------------------------------------------

    /** Seat asks every connected player to agree to undo this turn (0) or rewind the previous turn (1). */
    public void requestRewind(int fromSeat, int turns) {
        if (blockWhileWaiting(fromSeat)) {
            return;
        }
        Game g = game;
        SeatState s = bySeat.get(fromSeat);
        if (g == null || s == null || s.playerId == null || !started || finished) {
            transport.toSeat(fromSeat, errorMessage("not_in_game", "No pod game is running for this seat"));
            return;
        }
        if (turns < 0 || turns > 1) {
            transport.toSeat(fromSeat, errorMessage("bad_rewind", "Unsupported rewind amount: " + turns));
            return;
        }
        boolean can;
        synchronized (g) {
            can = g.canRollbackTurns(turns);
        }
        if (!can) {
            transport.toSeat(fromSeat, errorMessage("rewind_unavailable", turns == 0
                    ? "There is no snapshot of the current turn to undo to yet."
                    : "There is no earlier turn to rewind to yet."));
            return;
        }
        int connected = 0;
        for (SeatState x : seats) {
            if (x.playerId != null && transport.isSeatConnected(x.seat)) {
                connected++;
            }
        }
        if (connected < 2) {
            transport.toSeat(fromSeat, errorMessage("rewind_unavailable", "No one else is connected to approve a rewind."));
            return;
        }
        String rid = "rw" + System.nanoTime();
        JsonObject req = new JsonObject();
        req.addProperty("type", "rewind_request");
        req.addProperty("requestId", rid);
        req.addProperty("turns", turns);
        req.addProperty("mode", turns == 0 ? "current" : "previous");
        req.addProperty("requesterSeat", fromSeat);
        req.addProperty("requesterName", s.name);
        req.addProperty("message", s.name + (turns == 0
                ? " wants to undo the current turn (return to its start). Everyone must agree."
                : " wants to rewind to the start of the previous turn. Everyone must agree."));
        synchronized (rewindLock) {
            if (!rewindId.isEmpty()) {
                transport.toSeat(fromSeat, errorMessage("rewind_pending", "A rewind vote is already in progress."));
                return;
            }
            rewindId = rid;
            rewindTurns = turns;
            rewindYes.clear();
            rewindYes.add(fromSeat);
            lastRewindRequest = req;
            try {
                rewindTimeout = rewindExec.schedule(() -> rewindTimeout(rid), 45, TimeUnit.SECONDS);
            } catch (Throwable ignore) {
            }
        }
        toSeats(req);
    }

    private void toSeats(JsonObject msg) {
        for (SeatState x : seats) {
            if (x.playerId != null && transport.isSeatConnected(x.seat)) {
                transport.toSeat(x.seat, msg);
            }
        }
    }

    /** One seat's vote on an open rewind request. Executes when all connected seats approve. */
    public void rewindVote(int fromSeat, String requestId, boolean approve) {
        if (blockWhileWaiting(fromSeat)) {
            return;
        }
        SeatState s = bySeat.get(fromSeat);
        if (s == null || s.playerId == null) {
            return;
        }
        boolean execute = false;
        int turns = 1;
        JsonObject result = null;
        JsonObject stale = null;
        synchronized (rewindLock) {
            if (rewindId.isEmpty() || requestId == null || !requestId.equals(rewindId)) {
                stale = errorMessage("stale_rewind", "That rewind request is no longer active.");
            } else if (!approve) {
                String rid = rewindId;
                rewindId = "";
                lastRewindRequest = null;
                clearRewindTimeoutLocked();
                result = new JsonObject();
                result.addProperty("type", "rewind_result");
                result.addProperty("requestId", rid);
                result.addProperty("approved", false);
                result.addProperty("reason", "declined");
                result.addProperty("declinedBySeat", fromSeat);
                result.addProperty("declinedByName", s.name);
            } else {
                rewindYes.add(fromSeat);
                boolean all = rewindYes.size() >= 2;
                int connected = 0;
                for (SeatState x : seats) {
                    if (x.playerId == null || !transport.isSeatConnected(x.seat)) {
                        continue;
                    }
                    connected++;
                    if (!rewindYes.contains(x.seat)) {
                        all = false;
                    }
                }
                if (connected < 2) {
                    all = false;
                }
                if (all) {
                    String rid = rewindId;
                    turns = rewindTurns;
                    rewindId = "";
                    lastRewindRequest = null;
                    clearRewindTimeoutLocked();
                    execute = true;
                    result = new JsonObject();
                    result.addProperty("type", "rewind_result");
                    result.addProperty("requestId", rid);
                    result.addProperty("approved", true);
                    result.addProperty("reason", "approved");
                    result.addProperty("turns", turns);
                }
            }
        }
        if (stale != null) {
            transport.toSeat(fromSeat, stale);
            return;
        }
        if (result != null) {
            toSeats(result);
        }
        if (execute) {
            executeRewind(turns);
        }
    }

    private void rewindTimeout(String rid) {
        JsonObject result = null;
        synchronized (rewindLock) {
            if (!rid.equals(rewindId)) {
                return;
            }
            rewindId = "";
            lastRewindRequest = null;
            rewindTimeout = null;
            result = new JsonObject();
            result.addProperty("type", "rewind_result");
            result.addProperty("requestId", rid);
            result.addProperty("approved", false);
            result.addProperty("reason", "timeout");
        }
        if (result != null) {
            toSeats(result);
        }
    }

    private void clearRewindTimeoutLocked() {
        if (rewindTimeout != null) {
            rewindTimeout.cancel(false);
            rewindTimeout = null;
        }
    }

    private void clearRewindVote() {
        synchronized (rewindLock) {
            rewindId = "";
            lastRewindRequest = null;
            rewindYes.clear();
            clearRewindTimeoutLocked();
        }
    }

    private void executeRewind(int turns) {
        Game g = game;
        if (g == null || finished) {
            return;
        }
        boolean can;
        synchronized (g) {
            can = g.canRollbackTurns(turns);
        }
        if (!can) {
            toSeats(errorMessage("rewind_unavailable", turns == 0
                    ? "XMage can no longer undo this turn."
                    : "XMage can no longer rewind that turn."));
            return;
        }
        try {
            passClock.cancel("rewind");
            fastResolvingPlayers.clear();
            synchronized (queryLock) {
                queryOwner.clear();
                pendingByPlayer.clear();
                pendingQuery.clear();
            }
            System.out.println("Pod game: unanimous rewind of " + turns + " turn(s)" + (turns == 0 ? " (undo current turn)" : ""));
            rollingBack = true;
            try {
                g.rollbackTurns(turns);
            } finally {
                rollingBack = false;
            }
        } catch (Throwable t) {
            LOGGER.warn("Pod rewind failed", t);
            toSeats(errorMessage("rewind_failed", "XMage could not rewind the turn."));
        }
    }

    public boolean isStarted() {
        return started;
    }

    public boolean isFinished() {
        return finished;
    }

    public String getGameId() {
        Game g = game;
        return g != null ? g.getId().toString() : "";
    }

    /** Resolves a deck id (e.g. Yuna_Liv) to its JSON file, or null. */
    public static String resolveDeck(String dataDir, String deckId) {
        if (deckId == null || !deckId.matches("[A-Za-z0-9_]{1,48}")) {
            return null;
        }
        File f = new File(dataDir, deckId + ".json");
        return f.isFile() ? f.getAbsolutePath() : null;
    }

    /**
     * Loads all decks, seats every player in the shared XMage game
     * (CommanderFreeForAll, 40 life, Commander range/attack rules and normal
     * mulligans), tells each seat its player id and role, then starts the GAME
     * thread. Throws if any deck cannot be imported; nothing is sent then.
     */
    public synchronized void start() throws Exception {
        if (started) {
            throw new IllegalStateException("Session already started");
        }
        if (seats.size() < 2 || seats.size() > PodServer.MAX_SEATS) {
            throw new IllegalArgumentException("A pod needs 2 to " + PodServer.MAX_SEATS + " players");
        }
        List<Deck> decks = new ArrayList<>();
        for (SeatState s : seats) {
            String path = s.deckPath != null ? s.deckPath : resolveDeck(dataDir, s.deckId);
            if (path == null) {
                throw new IllegalArgumentException("Deck not found for seat " + s.seat + ": " + s.deckId);
            }
            decks.add(loadDeck(path, s.name));
        }

        CommanderFreeForAll newGame = new CommanderFreeForAll(
                MultiplayerAttackOption.MULTIPLE,
                RangeOfInfluence.ONE,
                new BridgeLondonMulligan(1),
                40,
                7
        );
        newGame.setNumPlayers(seats.size());

        MatchOptions matchOptions = new MatchOptions("Brommander Pod", "Commander Free For All", true);
        matchOptions.setRollbackTurnsAllowed(true);
        matchOptions.setWinsNeeded(1);
        matchOptions.setRange(RangeOfInfluence.ONE);
        matchOptions.setAttackOption(MultiplayerAttackOption.MULTIPLE);
        CommanderFreeForAllMatch match = new CommanderFreeForAllMatch(matchOptions);

        for (int i = 0; i < seats.size(); i++) {
            SeatState s = seats.get(i);
            HumanPlayer p = new HumanPlayer(s.name, RangeOfInfluence.ONE, s.seat);
            p.setUserData(BridgePlayers.userData());
            p.setStagedManaPayment(true);
            match.addPlayer(p, decks.get(i));
            s.player = p;
            s.playerId = p.getId();
            byPlayer.put(p.getId(), s);
        }
        // Seat order = lobby seat order; the starting player is random, so turn
        // order follows seat order from there (Commander Free For All rules).
        for (int i = 0; i < seats.size(); i++) {
            seat(newGame, seats.get(i).player, decks.get(i));
        }

        int startIdx = ThreadLocalRandom.current().nextInt(seats.size());
        this.startingSeat = seats.get(startIdx).seat;
        newGame.setStartingPlayerId(seats.get(startIdx).playerId);

        GameOptions options = new GameOptions();
        options.testMode = false;
        options.skipInitShuffling = false; // fresh shuffled library for every pod game/restart
        options.stopOnTurn = 80; // safety valve so a stalled pod cannot hang forever
        options.rollbackTurnsAllowed = true; // XMage turn-boundary snapshots for unanimous rewind
        newGame.setGameOptions(options);
        newGame.setStartMessage("Brommander online pod - " + seats.size() + " players");
        ZoneMoveWatcher.install(newGame);

        this.game = newGame;
        this.started = true;
        this.finished = false;

        Map<String, String> meta = new HashMap<>();
        meta.put("mode", "pod");
        meta.put("seatCount", String.valueOf(seats.size()));
        meta.put("startingSeat", String.valueOf(startingSeat));
        StringBuilder seatInfo = new StringBuilder();
        for (SeatState s : seats) {
            meta.put("seat" + s.seat + "Name", s.name);
            meta.put("seat" + s.seat + "Deck", s.deckId);
            meta.put("seat" + s.seat + "DeckName", s.deckName);
            meta.put("seat" + s.seat + "PlayerId", s.playerId != null ? s.playerId.toString() : "");
            if (seatInfo.length() > 0) {
                seatInfo.append(", ");
            }
            seatInfo.append(s.seat).append(':').append(s.name).append('/').append(s.deckId);
        }
        meta.put("seats", seatInfo.toString());
        meta.put("bridgeLog", Diagnostics.logRoot().resolve("bridge-xmage.log").toString());
        GameRecorder rec = GameRecorder.forSession("pod", newGame.getId().toString(), meta);
        this.recorder = rec;
        this.diagnosticsDir = rec.directory().toAbsolutePath().toString();

        newGame.addTableEventListener((Listener<TableEvent>) this::onTableEvent);
        newGame.addPlayerQueryEventListener((Listener<PlayerQueryEvent>) this::onQuery);

        for (SeatState s : seats) {
            transport.toSeat(s.seat, gameStartedMessage(s.seat));
        }
        // Spectators get the same game info with no seat, then public state updates.
        transport.toSpectators(spectatorGameStarted());
        try {
            transport.toSpectators(publicStateMessage(newGame));
        } catch (Throwable t) {
            LOGGER.warn("Initial spectator state failed", t);
        }
        // Broadcast the shuffled opening hands shortly after startup for each seat.
        gameThread = new Thread(this::runGame, ThreadUtils.THREAD_PREFIX_GAME + " " + newGame.getId());
        gameThread.setDaemon(true);
        gameThread.start();
    }

    private static void seat(CommanderFreeForAll game, Player player, Deck deck) {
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
            LOGGER.warn("Deck import notes for " + who + ": " + messages.toString().trim().replace('\n', ' '));
        }
        return deck;
    }

    private JsonArray seatsArray() {
        JsonArray arr = new JsonArray();
        for (SeatState x : seats) {
            JsonObject o = new JsonObject();
            o.addProperty("seat", x.seat);
            o.addProperty("name", x.name);
            o.addProperty("deckId", x.deckId);
            o.addProperty("deckName", x.deckName);
            o.addProperty("playerId", x.playerId != null ? x.playerId.toString() : "");
            arr.add(o);
        }
        return arr;
    }

    private JsonObject gameStartedMessage(int seat) {
        SeatState s = bySeat.get(seat);
        JsonObject m = new JsonObject();
        m.addProperty("type", "game_started");
        m.addProperty("gameId", game.getId().toString());
        m.addProperty("yourSeat", seat);
        m.addProperty("yourPlayerId", s.playerId.toString());
        m.addProperty("yourName", s.name);
        m.addProperty("yourDeck", s.deckId);
        m.addProperty("yourDeckName", s.deckName);
        m.add("seats", seatsArray());
        if (!diagnosticsDir.isEmpty()) {
            m.addProperty("diagnosticsDir", diagnosticsDir);
        }
        return m;
    }

    /** game_started for a spectator: no seat, no hand, same seat list. */
    private JsonObject spectatorGameStarted() {
        JsonObject m = new JsonObject();
        m.addProperty("type", "game_started");
        m.addProperty("gameId", game.getId().toString());
        m.addProperty("spectator", true);
        m.addProperty("yourSeat", -1);
        m.addProperty("yourPlayerId", "");
        m.addProperty("yourName", "Spectator");
        m.addProperty("yourDeck", "");
        m.addProperty("yourDeckName", "");
        m.add("seats", seatsArray());
        if (!diagnosticsDir.isEmpty()) {
            m.addProperty("diagnosticsDir", diagnosticsDir);
        }
        return m;
    }

    /**
     * Public game state for spectators: built from a seat's view (so XMage's
     * own visibility rules apply) with every hand emptied and no playable /
     * mana-source hints. Hand counts stay visible, hand cards never are.
     */
    private JsonObject publicState(Game g) {
        UUID viewer = null;
        for (SeatState s : seats) {
            if (s.playerId != null) {
                viewer = s.playerId;
                break;
            }
        }
        if (viewer == null) {
            viewer = g.getState().getActivePlayerId();
        }
        JsonObject st = BridgeJson.state(g, viewer, false, false);
        st.add("myHand", new JsonArray());
        st.addProperty("humanPlayerId", "");
        st.addProperty("spectatorView", true);
        // Spectators never see any face-down identity, even from the seat whose
        // view was used to build the public snapshot.
        BridgeJson.redactAllFaceDown(st);
        return st;
    }

    private JsonObject publicStateMessage(Game g) {
        JsonObject m = new JsonObject();
        m.addProperty("type", "state");
        m.add("state", publicState(g));
        return m;
    }

    /** Sends a spectator that just connected (mid-game) the game info and current public state. */
    public void sendSpectatorSnapshot(int spectatorIndex) {
        Game g = game;
        if (g == null || finished) {
            return;
        }
        try {
            transport.toSpectator(spectatorIndex, spectatorGameStarted());
            transport.toSpectator(spectatorIndex, publicStateMessage(g));
        } catch (Throwable t) {
            LOGGER.warn("Spectator snapshot failed for spectator " + spectatorIndex, t);
        }
    }

    private void recordOut(String audience, JsonObject message) {
        GameRecorder rec = recorder;
        if (rec == null || message == null) {
            return;
        }
        try {
            rec.protocolSummary("out", audience, message);
            String type = message.has("type") ? message.get("type").getAsString() : "";
            if ("log".equals(type)) {
                rec.log(message.has("level") ? message.get("level").getAsString() : "info",
                        message.has("message") ? message.get("message").getAsString() : "");
            } else if ("query".equals(type)) {
                rec.log("info", "query " + BridgeJson.s(message.has("id") ? message.get("id").getAsString() : "")
                        + " " + BridgeJson.s(message.has("queryType") ? message.get("queryType").getAsString() : "")
                        + " -> " + (audience != null ? audience : "")
                        + " - " + BridgeJson.s(message.has("message") ? message.get("message").getAsString() : ""));
            } else if ("game_started".equals(type) || "game_over".equals(type)) {
                rec.log("info", "sent " + type + " to " + (audience != null ? audience : "")
                        + (message.has("error") ? " error=" + BridgeJson.s(message.get("error").getAsString()) : ""));
            } else if ("error".equals(type)) {
                rec.log("error", "sent error to " + (audience != null ? audience : "") + " "
                        + BridgeJson.s(message.has("code") ? message.get("code").getAsString() : "")
                        + ": " + BridgeJson.s(message.has("message") ? message.get("message").getAsString() : ""));
            }
        } catch (Throwable ignore) {
        }
    }

    /** Records a redacted client frame for the pod session diagnostics. */
    public void recordInboundFromSeat(int seat, String type, JsonObject message) {
        GameRecorder rec = recorder;
        if (rec == null || message == null) {
            return;
        }
        try {
            rec.protocolSummary("in", "seat:" + seat, message);
        } catch (Throwable ignore) {
        }
    }

    private JsonObject errorWithDiagnostics(String code, String message) {
        JsonObject err = errorMessage(code, message);
        if (!diagnosticsDir.isEmpty()) {
            err.addProperty("diagnosticsDir", diagnosticsDir);
        }
        return err;
    }

    /** Fatal error path: record it, tell every seat, and end the game thread cleanly. */
    private void abortPodWithError(String stage, String code, String summary, Throwable t, Map<String, String> extra) {
        if (!fatalAbort.compareAndSet(false, true)) {
            return;
        }
        fatalErrorSummary = summary;
        GameRecorder rec = recorder;
        if (rec != null) {
            try {
                Map<String, String> ex = new HashMap<>();
                if (extra != null) {
                    ex.putAll(extra);
                }
                ex.put("gameId", game != null ? game.getId().toString() : "");
                rec.failure(stage, summary, t, ex);
            } catch (Throwable ignore) {
            }
        }
        LOGGER.error("Stopping pod game after " + stage + ": " + summary, t);
        try {
            transport.toAll(errorWithDiagnostics(code, summary));
        } catch (Throwable ignore) {
        }
        try {
            Game g = game;
            if (g != null) {
                for (SeatState s : seats) {
                    if (s.playerId != null) {
                        g.setConcedingPlayer(s.playerId);
                    }
                }
                for (SeatState s : seats) {
                    if (s.player != null) {
                        s.player.signalPlayerConcede(true);
                    }
                }
                if ("loop_detected".equals(code)) {
                    g.end();
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private void runGame() {
        Throwable failure = null;
        try {
            ThreadUtils.setGameThreadStatus(game.getId(), "");
            game.start(null);
        } catch (Throwable t) {
            failure = t;
            LOGGER.error("Pod game thread failed", t);
        } finally {
            try {
                ThreadUtils.setGameThreadIdle(game.getId());
            } catch (Throwable ignore) {
            }
        }
        finished = true;
        passClock.shutdown();
        fastResolvingPlayers.clear();
        clearRewindVote();
        try {
            rewindExec.shutdownNow();
        } catch (Throwable ignore) {
        }
        synchronized (queryLock) {
            queryOwner.clear();
            pendingByPlayer.clear();
            pendingQuery.clear();
        }
        String errorSummary = failure != null
                ? failure.getClass().getSimpleName() + ": " + failure.getMessage()
                : fatalErrorSummary;
        GameRecorder rec = recorder;
        if (failure != null) {
            if (rec != null && !rec.hasFailure()) {
                rec.failure("game_thread", errorSummary, failure, Map.of("turns", String.valueOf(game.getTurnNum())));
            }
            JsonObject err = new JsonObject();
            err.addProperty("type", "error");
            err.addProperty("code", "game_error");
            err.addProperty("message", errorSummary);
            if (!diagnosticsDir.isEmpty()) {
                err.addProperty("diagnosticsDir", diagnosticsDir);
            }
            transport.toAll(err);
        }
        String winnerId = "";
        String winnerName = "";
        int winnerSeat = -1;
        try {
            for (Player p : game.getPlayers().values()) {
                if (p.hasWon()) {
                    winnerId = p.getId().toString();
                    winnerName = p.getName();
                    SeatState ws = byPlayer.get(p.getId());
                    if (ws != null) {
                        winnerSeat = ws.seat;
                    }
                    break;
                }
            }
        } catch (Throwable ignore) {
        }
        for (SeatState s : seats) {
            JsonObject over = new JsonObject();
            over.addProperty("type", "game_over");
            over.addProperty("ended", game.hasEnded());
            over.addProperty("turns", game.getTurnNum());
            over.addProperty("yourSeat", s.seat);
            over.addProperty("yourPlayerId", s.playerId.toString());
            over.addProperty("winnerPlayerId", winnerId);
            over.addProperty("winnerName", BridgeJson.clean(winnerName));
            over.addProperty("winnerSeat", winnerSeat);
            over.addProperty("youWon", !winnerId.isEmpty() && winnerId.equals(s.playerId.toString()));
            over.addProperty("resultText", BridgeJson.s(game.getWinner()));
            if (errorSummary != null && !errorSummary.isEmpty()) {
                over.addProperty("error", errorSummary);
            }
            if (!diagnosticsDir.isEmpty()) {
                over.addProperty("diagnosticsDir", diagnosticsDir);
            }
            try {
                over.add("state", BridgeJson.state(game, s.playerId, false, false));
            } catch (Throwable t) {
                LOGGER.warn("Could not capture final state for seat " + s.seat, t);
            }
            lastGameOverBySeat.put(s.seat, over);
            transport.toSeat(s.seat, over);
        }
        // Spectators get one game_over message with the public final state.
        try {
            JsonObject over = new JsonObject();
            over.addProperty("type", "game_over");
            over.addProperty("ended", game.hasEnded());
            over.addProperty("turns", game.getTurnNum());
            over.addProperty("spectator", true);
            over.addProperty("yourSeat", -1);
            over.addProperty("yourPlayerId", "");
            over.addProperty("winnerPlayerId", winnerId);
            over.addProperty("winnerName", BridgeJson.clean(winnerName));
            over.addProperty("winnerSeat", winnerSeat);
            over.addProperty("youWon", false);
            over.addProperty("resultText", BridgeJson.s(game.getWinner()));
            if (errorSummary != null && !errorSummary.isEmpty()) {
                over.addProperty("error", errorSummary);
            }
            if (!diagnosticsDir.isEmpty()) {
                over.addProperty("diagnosticsDir", diagnosticsDir);
            }
            try {
                over.add("state", publicState(game));
            } catch (Throwable t) {
                LOGGER.warn("Could not capture final public state for spectators", t);
            }
            transport.toSpectators(over);
        } catch (Throwable t) {
            LOGGER.warn("Spectator game_over failed", t);
        }
        if (rec != null) {
            try {
                rec.finish((failure != null || (errorSummary != null && !errorSummary.isEmpty())) ? "error" : "finished");
            } catch (Throwable ignore) {
            }
        }
        try {
            transport.finished();
        } catch (Throwable t) {
            LOGGER.warn("finished callback failed", t);
        }
    }

    /**
     * Replays the live table, the still-pending query and the pass clock to
     * one seat without restarting the screen (used by the client's Resync
     * button when a frame was missed or an answer appeared to hang).
     */
    public void requestResync(int seat) {
        Game g = game;
        SeatState s = bySeat.get(seat);
        if (g == null || s == null || s.playerId == null || finished) {
            return;
        }
        try {
            JsonObject st = new JsonObject();
            st.addProperty("type", "state");
            st.add("state", BridgeJson.state(g, s.playerId, false, false));
            transport.toSeat(seat, st);
            JsonObject pending;
            synchronized (queryLock) {
                pending = pendingQuery.get(s.playerId);
            }
            if (pending != null && !finished) {
                transport.toSeat(seat, pending);
            }
            JsonObject clock = passClock.snapshot();
            if (clock != null && !finished) {
                transport.toSeat(seat, clock);
            }
        } catch (Throwable t) {
            LOGGER.warn("Resync failed for seat " + seat, t);
        }
    }

    /** True when this session still has a live SeatState for the seat. */
    public boolean hasSeat(int seat) {
        SeatState s = bySeat.get(seat);
        return s != null && s.playerId != null;
    }

    /** True when a seated player was removed (conceded / host conceded the disconnected seat). */
    public boolean isSeatRemoved(int seat) {
        return removedSeats.contains(seat);
    }

    /** Active seats still expected in the game. */
    private List<SeatState> activeSeats() {
        List<SeatState> out = new ArrayList<>();
        for (SeatState s : seats) {
            if (s.playerId != null && !removedSeats.contains(s.seat)) {
                out.add(s);
            }
        }
        return out;
    }

    /** Name of the first active seat that is currently disconnected, or "". */
    public String waitingFor() {
        for (SeatState s : activeSeats()) {
            if (!transport.isSeatConnected(s.seat)) {
                return s.name;
            }
        }
        return "";
    }

    /**
     * Called when a seat socket drops mid-game. Cancel the shared pass clock so
     * a disconnected player is never auto-passed and cancel any open rewind vote;
     * gameplay answers from the remaining seats are then held until the seat
     * reconnects or the host concedes/ends the game.
     */
    public void onSeatDisconnected(int seat) {
        String nm = "";
        SeatState s = bySeat.get(seat);
        if (s != null) {
            nm = s.name;
        }
        LOGGER.info("Pod seat " + seat + " (" + nm + ") disconnected; holding table");
        passClock.cancel("seat_disconnected");
        JsonObject result = null;
        synchronized (rewindLock) {
            if (!rewindId.isEmpty()) {
                String rid = rewindId;
                rewindId = "";
                clearRewindTimeoutLocked();
                lastRewindRequest = null;
                result = new JsonObject();
                result.addProperty("type", "rewind_result");
                result.addProperty("requestId", rid);
                result.addProperty("approved", false);
                result.addProperty("reason", "disconnected");
            }
        }
        if (result != null) {
            toConnectedSeats(result);
        }
    }

    /** True when an active seat is offline; sends an actionable error to fromSeat. */
    private boolean blockWhileWaiting(int fromSeat) {
        String waiting = waitingFor();
        if (waiting.isEmpty()) {
            return false;
        }
        transport.toSeat(fromSeat, errorMessage("table_waiting",
                "Waiting for " + waiting + " to reconnect. The game is paused until they rejoin."));
        return true;
    }

    private void toConnectedSeats(JsonObject msg) {
        for (SeatState x : activeSeats()) {
            if (transport.isSeatConnected(x.seat)) {
                transport.toSeat(x.seat, msg);
            }
        }
    }

    /** Re-sends the seat's game_started, current state and still-pending query. */
    public boolean sendReconnect(int seat) {
        Game g = game;
        SeatState s = bySeat.get(seat);
        if (g == null || s == null || s.playerId == null || finished || isSeatRemoved(seat)) {
            return false;
        }
        try {
            transport.toSeat(seat, gameStartedMessage(seat));
            JsonObject st = new JsonObject();
            st.addProperty("type", "state");
            st.add("state", BridgeJson.state(g, s.playerId, false, false));
            transport.toSeat(seat, st);
            JsonObject pending;
            synchronized (queryLock) {
                pending = pendingQuery.get(s.playerId);
            }
            if (pending != null && !finished) {
                transport.toSeat(seat, pending);
            }
            JsonObject clock = passClock.snapshot();
            if (clock != null && !finished) {
                transport.toSeat(seat, clock);
            }
            // Tell the reconnecting seat who else is connected right now.
            for (SeatState x : seats) {
                JsonObject ev = new JsonObject();
                ev.addProperty("type", "seat_status");
                ev.addProperty("seat", x.seat);
                ev.addProperty("name", x.name);
                ev.addProperty("connected", x.playerId != null && !isSeatRemoved(x.seat)
                        && transport.isSeatConnected(x.seat));
                transport.toSeat(seat, ev);
            }
            JsonObject req;
            synchronized (rewindLock) {
                req = rewindId.isEmpty() ? null : lastRewindRequest;
            }
            if (req != null) {
                transport.toSeat(seat, req);
            }
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Reconnect snapshot failed for seat " + seat, t);
            return false;
        }
    }

    /** Replays the final game_over result when a seat reconnects after the game ended. */
    public boolean sendGameOverReplay(int seat) {
        JsonObject over = lastGameOverBySeat.get(seat);
        if (over == null) {
            return false;
        }
        try {
            transport.toSeat(seat, over);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Game over replay failed for seat " + seat, t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // XMage events (always on the GAME thread)
    // ------------------------------------------------------------------

    private void onQuery(PlayerQueryEvent event) {
        Game g = game;
        if (event == null || g == null || event.getPlayerId() == null) {
            return;
        }
        SeatState s = byPlayer.get(event.getPlayerId());
        if (s == null) {
            return; // not a pod seat (should not happen; there are no AI seats)
        }
        try {
            if (event.getQueryType() == PlayerQueryEvent.QueryType.PERSONAL_MESSAGE) {
                JsonObject log = new JsonObject();
                log.addProperty("type", "log");
                log.addProperty("level", "personal");
                log.addProperty("message", BridgeJson.clean(event.getMessage()));
                transport.toSeat(s.seat, log);
                return;
            }
            fastResolvingPlayers.remove(event.getPlayerId());
            JsonObject state;
            if (event.getQueryType() == PlayerQueryEvent.QueryType.SELECT) {
                Map<String, java.io.Serializable> opts = event.getOptions();
                boolean isAttackers = opts != null && opts.containsKey("possibleAttackers");
                boolean isBlockers = opts != null && opts.containsKey("possibleBlockers");
                boolean isPriority = !isAttackers && !isBlockers;
                state = BridgeJson.state(g, s.playerId, isPriority, false);
            } else if (event.getQueryType() == PlayerQueryEvent.QueryType.PLAY_MANA) {
                state = BridgeJson.state(g, s.playerId, false, true);
            } else {
                state = BridgeJson.state(g, s.playerId, false, false);
            }
            String qid = "q" + querySeq.incrementAndGet();
            passClock.cancel("new_query");
            JsonObject q = QueryMapper.query(event, g, s.playerId, qid);
            if (q.has("unsupported") && q.get("unsupported").getAsBoolean()) {
                throw new IllegalStateException("Unsupported query type: " + event.getQueryType());
            }
            q.add("state", state);
            synchronized (queryLock) {
                pendingByPlayer.put(s.playerId, qid);
                queryOwner.put(qid, s.playerId);
                pendingQuery.put(s.playerId, q);
            }
            transport.toSeat(s.seat, q);
        } catch (Throwable t) {
            LOGGER.error("Failed to map query " + event.getQueryType() + " for seat " + s.seat, t);
            Map<String, String> extra = new HashMap<>();
            extra.put("seat", String.valueOf(s.seat));
            extra.put("seatName", s.name);
            extra.put("queryType", String.valueOf(event.getQueryType()));
            extra.put("queryMessage", BridgeJson.s(event.getMessage()));
            abortPodWithError("query_mapping", "query_error",
                    "The game engine asked " + s.name + " for a prompt the host could not prepare ("
                            + event.getQueryType() + "): " + t.getClass().getSimpleName()
                            + ": " + BridgeJson.s(t.getMessage()), t, extra);
        }
    }

    private void onTableEvent(TableEvent event) {
        Game g = game;
        if (event == null || g == null) {
            return;
        }
        try {
            switch (event.getEventType()) {
                case UPDATE: {
                    if (rollingBack) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    boolean anyFinalState = false;
                    for (SeatState s : seats) {
                        if (s.playerId == null || !fastResolvingPlayers.contains(s.playerId)) {
                            continue;
                        }
                        boolean stillSkipping = s.player != null
                                && s.player.getPassedUntilStackResolved()
                                && g.getStack() != null && !g.getStack().isEmpty();
                        if (!stillSkipping) {
                            fastResolvingPlayers.remove(s.playerId);
                            anyFinalState = true;
                        }
                    }
                    if (!anyFinalState && now - lastStateSentMs < 110) {
                        return;
                    }
                    lastStateSentMs = now;
                    for (SeatState s : seats) {
                        if (s.playerId == null) {
                            continue;
                        }
                        if (fastResolvingPlayers.contains(s.playerId)) {
                            // Fast Resolve All path: send tiny public progress
                            // instead of serializing the full token board for
                            // every intermediate trigger.
                            transport.toSeat(s.seat, BridgeJson.resolveProgress(g, s.playerId));
                            continue;
                        }
                        JsonObject m = new JsonObject();
                        m.addProperty("type", "state");
                        try {
                            m.add("state", BridgeJson.state(g, s.playerId, false, false));
                        } catch (Throwable t) {
                            continue;
                        }
                        transport.toSeat(s.seat, m);
                    }
                    try {
                        transport.toSpectators(publicStateMessage(g));
                    } catch (Throwable t) {
                        LOGGER.warn("Spectator state update failed", t);
                    }
                    break;
                }
                case INFO:
                case STATUS: {
                    String cleanMsg = BridgeJson.clean(event.getMessage());
                    JsonObject m = new JsonObject();
                    m.addProperty("type", "log");
                    m.addProperty("level", event.getEventType() == TableEvent.EventType.STATUS ? "status" : "info");
                    m.addProperty("message", cleanMsg);
                    transport.toAll(m);
                    if (!loopReported && loopGuard.observe(cleanMsg, System.currentTimeMillis())) {
                        loopReported = true;
                        abortPodWithError("loop_detected", "loop_detected",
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
                    transport.toAll(errorWithDiagnostics("game_error", sb.toString()));
                    GameRecorder rec = recorder;
                    if (rec != null) {
                        rec.failure("engine_error_event", sb.toString(), event.getException(),
                                Map.of("turns", String.valueOf(game.getTurnNum())));
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            LOGGER.warn("Pod table event handling failed for " + event.getEventType(), t);
        }
    }

    private static JsonObject errorMessage(String code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "error");
        o.addProperty("code", code);
        o.addProperty("message", BridgeJson.s(message));
        return o;
    }

    // ------------------------------------------------------------------
    // Responses from seats (WebSocket threads)
    // ------------------------------------------------------------------

    /**
     * Validates that qid is the outstanding query for this seat and consumes
     * it. Returns the seat state, or null after sending an error to the seat.
     */
    private SeatState takeQuery(int fromSeat, String qid, String kind) {
        if (blockWhileWaiting(fromSeat)) {
            return null;
        }
        SeatState s = bySeat.get(fromSeat);
        if (s == null || s.player == null || !started || finished) {
            transport.toSeat(fromSeat, errorMessage("not_in_game", "No pod game is running for this seat"));
            return null;
        }
        String errCode = null;
        String errMsg = null;
        synchronized (queryLock) {
            UUID owner = qid != null ? queryOwner.get(qid) : null;
            if (owner == null || !qid.equals(pendingByPlayer.get(owner))) {
                errCode = "stale_query";
                errMsg = "Ignored " + kind + " response for " + qid + " (stale or already answered)";
            } else if (!owner.equals(s.playerId)) {
                errCode = "not_your_query";
                errMsg = "That question is for another seat";
            } else {
                queryOwner.remove(qid);
                pendingByPlayer.remove(owner);
                pendingQuery.remove(owner);
            }
        }
        if (errCode != null) {
            transport.toSeat(fromSeat, errorMessage(errCode, errMsg));
            return null;
        }
        // Acquire the clock monitor only after queryLock is released: PassClock
        // calls hooks.hasQuery/deliverPass without holding its monitor, so the
        // two lock orders can never deadlock each other.
        passClock.cancel("answered");
        return s;
    }

    public void respondUuid(int fromSeat, String qid, String uuidText) {
        SeatState s = takeQuery(fromSeat, qid, "uuid");
        if (s == null) {
            return;
        }
        try {
            UUID id = UUID.fromString(uuidText.trim());
            s.player.setResponseUUID(id);
        } catch (Exception e) {
            transport.toSeat(fromSeat, errorMessage("bad_uuid", "Invalid UUID: " + uuidText));
        }
    }

    public void respondBoolean(int fromSeat, String qid, boolean value) {
        SeatState s = takeQuery(fromSeat, qid, "boolean");
        if (s != null) {
            s.player.setResponseBoolean(value);
        }
    }

    public void respondString(int fromSeat, String qid, String value) {
        SeatState s = takeQuery(fromSeat, qid, "string");
        if (s == null) {
            return;
        }
        if (value == null) {
            transport.toSeat(fromSeat, errorMessage("bad_string", "String response cannot be null"));
            return;
        }
        s.player.setResponseString(value);
    }

    public void respondInteger(int fromSeat, String qid, int value) {
        SeatState s = takeQuery(fromSeat, qid, "integer");
        if (s != null) {
            s.player.setResponseInteger(value);
        }
    }

    public void respondMana(int fromSeat, String qid, String manaType) {
        SeatState s = takeQuery(fromSeat, qid, "mana");
        if (s == null) {
            return;
        }
        try {
            ManaType mt = ManaType.valueOf(manaType.trim().toUpperCase());
            s.player.setResponseManaType(s.playerId, mt);
        } catch (Exception e) {
            transport.toSeat(fromSeat, errorMessage("bad_mana_type", "Unknown mana type: " + manaType));
        }
    }

    public void playerAction(int fromSeat, String actionName) {
        if (blockWhileWaiting(fromSeat)) {
            return;
        }
        SeatState s = bySeat.get(fromSeat);
        Game g = this.game;
        if (s == null || s.playerId == null || g == null || finished) {
            transport.toSeat(fromSeat, errorMessage("not_in_game", "No pod game is running for this seat"));
            return;
        }
        try {
            PlayerAction action = PlayerAction.valueOf(actionName.trim().toUpperCase());
            fastResolvingPlayers.remove(s.playerId);
            passClock.cancel("action");
            g.sendPlayerAction(action, s.playerId, null);
            if (action == PlayerAction.PASS_PRIORITY_UNTIL_STACK_RESOLVED
                    && g.getStack() != null && !g.getStack().isEmpty()
                    && s.player != null && s.player.getPassedUntilStackResolved()) {
                fastResolvingPlayers.add(s.playerId);
            }
        } catch (Exception e) {
            fastResolvingPlayers.remove(s.playerId);
            transport.toSeat(fromSeat, errorMessage("bad_action", "Unknown player action: " + actionName));
        }
    }

    /**
     * Own-library snapshot for a seat's zone inspector. Rejects spectators
     * (checked in PodServer), other zones, and non-seats. The cards are sorted
     * by name so library order stays hidden. Sent only to that seat.
     */
    public void sendOwnLibrary(int fromSeat, String requestId, String zone) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "zone_snapshot");
        msg.addProperty("requestId", requestId != null ? requestId : "");
        msg.addProperty("zone", zone != null ? zone : "");
        SeatState s = bySeat.get(fromSeat);
        Game g = game;
        if (s == null || s.playerId == null || g == null || finished || !"library".equals(zone)) {
            msg.addProperty("ok", false);
            msg.addProperty("error", "Library is not available right now.");
            transport.toSeat(fromSeat, msg);
            return;
        }
        try {
            JsonArray cards = BridgeJson.ownLibrary(g, s.playerId);
            if (cards == null) {
                msg.addProperty("ok", false);
                msg.addProperty("error", "Could not read your library right now - try again.");
            } else {
                msg.add("cards", cards);
                msg.addProperty("playerId", s.playerId.toString());
                msg.addProperty("ok", true);
            }
        } catch (Throwable t) {
            msg.addProperty("ok", false);
            msg.addProperty("error", "Could not read your library (" + t.getClass().getSimpleName() + ")");
        }
        transport.toSeat(fromSeat, msg);
    }

    public void concede(int fromSeat) {
        SeatState s = bySeat.get(fromSeat);
        Game g = this.game;
        if (s == null || s.playerId == null || g == null || finished) {
            return;
        }
        try {
            removedSeats.add(fromSeat);
            passClock.cancel("conceded");
            g.setConcedingPlayer(s.playerId);
            // setConcedingPlayer only notifies the current priority/choosing
            // player when that player is the one conceding. When the host
            // concedes a disconnected seat from a WebSocket thread, wake the
            // parked human response so the GAME thread runs checkConcede()
            // right away (HumanPlayer sees asyncWantConcede and calls it).
            UUID prio = null;
            try {
                prio = g.getState().getPriorityPlayerId();
                if (prio == null) {
                    prio = g.getState().getChoosingPlayerId();
                }
            } catch (Throwable ignore) {
            }
            if (prio != null) {
                SeatState ps = byPlayer.get(prio);
                if (ps != null && ps.player != null) {
                    ps.player.signalPlayerConcede(true);
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Concede failed for seat " + fromSeat, t);
        }
    }

    /** Host-initiated abort: wakes every human seat so the GAME thread ends. */
    public void abort() {
        fastResolvingPlayers.clear();
        passClock.shutdown();
        try {
            for (SeatState s : seats) {
                if (s.player != null) {
                    try {
                        s.player.abort();
                    } catch (Throwable ignore) {
                    }
                }
            }
            Thread t = gameThread;
            if (t != null && t.isAlive()) {
                t.interrupt();
            }
        } catch (Throwable ignore) {
        }
    }
}
