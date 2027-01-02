package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbility;
import mage.abilities.effects.common.InfoEffect;
import mage.cards.Card;
import mage.cards.Cards;
import mage.cards.decks.Deck;
import mage.cards.repository.CardInfo;
import mage.cards.repository.CardRepository;
import mage.constants.MultiplayerAttackOption;
import mage.constants.PhaseStep;
import mage.constants.PlayerAction;
import mage.constants.RangeOfInfluence;
import mage.constants.Zone;
import mage.game.CommanderDuel;
import mage.game.ExileZone;
import mage.game.CommanderDuelMatch;
import mage.game.CommanderFreeForAll;
import mage.game.CommanderFreeForAllMatch;
import mage.game.Game;
import mage.game.GameOptions;
import mage.game.PutToBattlefieldInfo;
import mage.game.match.MatchOptions;
import mage.game.events.Listener;
import mage.game.events.PlayerQueryEvent;
import mage.game.mulligan.MulliganType;
import mage.game.permanent.Permanent;
import mage.game.stack.StackObject;
import mage.player.human.HumanPlayer;
import mage.players.Player;
import mage.util.MultiAmountMessage;
import mage.util.ThreadUtils;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/**
 * Deterministic rules-scenario harness.
 *
 * <p>Runs a real XMage Commander game (duel or free-for-all) with scripted
 * HumanPlayer seats driven directly through XMage's PlayerQueryEvent pipeline,
 * the same way the production bridge drives them, but without WebSockets or
 * deck files. Scenario setup cheats exact cards into exact zones, and every
 * query produces a real serialized {@link BridgeJson} snapshot that is checked
 * by {@link RulesInvariants}.</p>
 */
public final class RulesHarness implements AutoCloseable {

    public interface Condition {
        boolean test(Window w);
    }

    /** Read-only window facts available while deciding whether a scripted action fires. */
    public static final class Window {
        private final int turn;
        private final PhaseStep step;
        private final String activePlayer;
        private final String priorityPlayer;
        private final List<String> stackNames;
        private final int ownLife;
        private final int opponentLife;

        Window(int turn, PhaseStep step, String activePlayer, String priorityPlayer,
               List<String> stackNames, int ownLife, int opponentLife) {
            this.turn = turn;
            this.step = step;
            this.activePlayer = activePlayer;
            this.priorityPlayer = priorityPlayer;
            this.stackNames = stackNames;
            this.ownLife = ownLife;
            this.opponentLife = opponentLife;
        }

        public int turn() {
            return turn;
        }

        public PhaseStep step() {
            return step;
        }

        public String activePlayer() {
            return activePlayer;
        }

        public String priorityPlayer() {
            return priorityPlayer;
        }

        public boolean stackEmpty() {
            return stackNames.isEmpty();
        }

        public boolean stackContains(String cardName) {
            for (String n : stackNames) {
                if (n.equalsIgnoreCase(cardName)) {
                    return true;
                }
            }
            return false;
        }

        public int stackSize() {
            return stackNames.size();
        }

        public String stackTop() {
            return stackNames.isEmpty() ? "" : stackNames.get(stackNames.size() - 1);
        }

        public int ownLife() {
            return ownLife;
        }

        public int opponentLife() {
            return opponentLife;
        }
    }

    /** One scripted priority action: play a land, cast a card, or activate a permanent. */
    public final class ScriptAction {
        final String spec;
        final String kind;
        final String cardName;
        Condition condition = w -> true;
        boolean fired;

        ScriptAction(String spec, String kind, String cardName) {
            this.spec = spec;
            this.kind = kind;
            this.cardName = cardName;
        }

        public ScriptAction when(Condition c) {
            this.condition = c;
            return this;
        }
    }

    /** Fluent per-seat setup. */
    public final class Seat {
        final String name;
        int life = 0; // 0 = game default (40)
        final List<String> hand = new ArrayList<>();
        final List<String> battlefield = new ArrayList<>();
        final List<String> battlefieldTapped = new ArrayList<>();
        final List<String> graveyard = new ArrayList<>();
        final List<String> exile = new ArrayList<>();
        final List<String> command = new ArrayList<>();
        final List<String> library = new ArrayList<>();
        final List<ScriptAction> actions = new ArrayList<>();
        final List<String> targetQueue = new ArrayList<>();
        final Map<Integer, List<String>> attackScript = new LinkedHashMap<>();
        final Map<Integer, List<String>> blockScript = new LinkedHashMap<>();
        final Map<String, String> blockAssignments = new HashMap<>();
        final Map<String, Boolean> askOverrides = new LinkedHashMap<>();
        final List<String> choiceQueue = new ArrayList<>();
        final Map<String, String> choiceOverrides = new LinkedHashMap<>();
        Integer amountOverride = null;
        int cancelStagedManaAfter = -1;

        Seat(String name) {
            this.name = name;
        }

        public Seat life(int value) {
            this.life = value;
            return this;
        }

        public Seat hand(String... cards) {
            Collections.addAll(this.hand, cards);
            return this;
        }

        public Seat battlefield(String... cards) {
            Collections.addAll(this.battlefield, cards);
            return this;
        }

        public Seat battlefieldTapped(String... cards) {
            Collections.addAll(this.battlefieldTapped, cards);
            return this;
        }

        public Seat graveyard(String... cards) {
            Collections.addAll(this.graveyard, cards);
            return this;
        }

        public Seat exile(String... cards) {
            Collections.addAll(this.exile, cards);
            return this;
        }

        public Seat command(String... cards) {
            Collections.addAll(this.command, cards);
            return this;
        }

        public Seat library(String... cards) {
            Collections.addAll(this.library, cards);
            return this;
        }

        public ScriptAction play(String cardName) {
            ScriptAction a = new ScriptAction("play:" + cardName, "play", cardName);
            actions.add(a);
            return a;
        }

        public ScriptAction cast(String cardName) {
            ScriptAction a = new ScriptAction("cast:" + cardName, "cast", cardName);
            actions.add(a);
            return a;
        }

        public ScriptAction activate(String cardName) {
            ScriptAction a = new ScriptAction("activate:" + cardName, "activate", cardName);
            actions.add(a);
            return a;
        }

        /** Activate Resolve All at the next priority window (optionally conditioned). */
        public ScriptAction resolveAll() {
            ScriptAction a = new ScriptAction("resolve_all", "resolve_all", "");
            actions.add(a);
            return a;
        }

        /** Play a land or cast a spell from exile (e.g. Act on Impulse / Light Up the Stage). */
        public ScriptAction playFromExile(String cardName) {
            ScriptAction a = new ScriptAction("play_exile:" + cardName, "play_exile", cardName);
            actions.add(a);
            return a;
        }

        /** Cast a nonland card from exile (e.g. an impulse-exiled spell). */
        public ScriptAction castFromExile(String cardName) {
            ScriptAction a = new ScriptAction("cast_exile:" + cardName, "cast_exile", cardName);
            actions.add(a);
            return a;
        }

        /** Preferred target names consumed in order by PICK_TARGET queries. */
        public Seat targets(String... names) {
            Collections.addAll(this.targetQueue, names);
            return this;
        }

        /** Declare these creatures as attackers on the given global turn. */
        public Seat attackOn(int turn, String... cardNames) {
            this.attackScript.computeIfAbsent(turn, k -> new ArrayList<>());
            Collections.addAll(this.attackScript.get(turn), cardNames);
            return this;
        }

        /** Declare this blocker on the given global turn (optionally assigning it to an attacker). */
        public Seat blockOn(int turn, String blockerName, String attackerName) {
            this.blockScript.computeIfAbsent(turn, k -> new ArrayList<>()).add(blockerName);
            if (attackerName != null && !attackerName.isEmpty()) {
                this.blockAssignments.put(blockerName, attackerName);
            }
            return this;
        }

        /** Override the automatic ASK answer for prompts whose message contains {@code messagePart}. */
        public Seat ask(String messagePart, boolean answer) {
            this.askOverrides.put(messagePart.toLowerCase(Locale.ROOT), answer);
            return this;
        }

        /**
         * Choose the first CHOOSE_CHOICE option whose key or label contains
         * {@code labelPart}; consumed when a matching choice is offered.
         */
        public Seat choose(String labelPart) {
            this.choiceQueue.add(labelPart);
            return this;
        }

        /** Choose {@code labelPart} for CHOOSE_CHOICE prompts whose message contains {@code messagePart}. */
        public Seat chooseWhen(String messagePart, String labelPart) {
            this.choiceOverrides.put(messagePart.toLowerCase(Locale.ROOT), labelPart);
            return this;
        }

        /** Choose this value for AMOUNT/X prompts (defaults to the minimum). */
        public Seat amount(int value) {
            this.amountOverride = value;
            return this;
        }

        /** In staged mana payment, answer Cancel Payment (false) after this many taps. */
        public Seat cancelStagedManaAfter(int taps) {
            this.cancelStagedManaAfter = taps;
            return this;
        }
    }

    /** One observed query-time state snapshot. */
    public static final class Snapshot {
        public final String viewerId;
        public final String viewerName;
        public final String queryType;
        public final String message;
        public final JsonObject state;

        Snapshot(String viewerId, String viewerName, String queryType, String message, JsonObject state) {
            this.viewerId = viewerId;
            this.viewerName = viewerName;
            this.queryType = queryType;
            this.message = message;
            this.state = state;
        }
    }

    private static final class SetupCard {
        final String name;
        final Card card;
        final Zone zone;
        final boolean tapped;

        SetupCard(String name, Card card, Zone zone, boolean tapped) {
            this.name = name;
            this.card = card;
            this.zone = zone;
            this.tapped = tapped;
        }
    }

    private final String format; // "duel" or "ffa"
    private final LinkedHashMap<String, Seat> seats = new LinkedHashMap<>();
    private final LinkedHashMap<String, HumanPlayer> players = new LinkedHashMap<>();
    private final LinkedHashMap<String, UUID> ids = new LinkedHashMap<>();
    private final LinkedHashMap<String, List<SetupCard>> setupCards = new LinkedHashMap<>();
    private volatile Game game;
    private String startingPlayerName;
    private boolean stagedManaPayment;
    private int stopOnTurn = 4;
    private PhaseStep stopAtStep = PhaseStep.UNTAP;

    private final List<Snapshot> snapshots = new ArrayList<>();
    private final List<String> invariantIssues = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final Map<String, Integer> queryCounts = new LinkedHashMap<>();
    private final Map<String, Set<String>> declaredAttackers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> declaredBlockers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> triedManaSources = new ConcurrentHashMap<>();
    private final Map<String, Integer> stagedManaTaps = new ConcurrentHashMap<>();
    private final Map<String, Integer> consecutiveAsks = new ConcurrentHashMap<>();
    private final Map<String, String> pendingBlockTarget = new ConcurrentHashMap<>();
    private final ExecutorService responder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rules-responder");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger querySeq = new AtomicInteger();

    private volatile String failure;
    private volatile Throwable failureThrowable;
    private volatile Thread gameThread;
    private volatile boolean completed;
    private volatile boolean pausedAtStop;
    private volatile boolean endedNaturally;
    private volatile int actionRetryWarnings;
    private boolean ran;

    private RulesHarness(String format, String[] names) {
        this.format = format;
        if (names.length < 2) {
            throw new IllegalArgumentException("At least two seats are required");
        }
        for (String n : names) {
            if (n == null || n.trim().isEmpty()) {
                throw new IllegalArgumentException("Player names must be non-empty");
            }
            if (seats.containsKey(n)) {
                throw new IllegalArgumentException("Duplicate player name: " + n);
            }
            seats.put(n, new Seat(n));
            ids.put(n, UUID.randomUUID());
        }
        this.startingPlayerName = names[0];
    }

    public static RulesHarness commanderDuel(String... playerNames) {
        return new RulesHarness("duel", playerNames);
    }

    public static RulesHarness commanderFreeForAll(String... playerNames) {
        return new RulesHarness("ffa", playerNames);
    }

    public Seat player(String name) {
        Seat s = seats.get(name);
        if (s == null) {
            throw new IllegalArgumentException("Unknown player: " + name);
        }
        return s;
    }

    public RulesHarness startingPlayer(String name) {
        if (!seats.containsKey(name)) {
            throw new IllegalArgumentException("Unknown player: " + name);
        }
        this.startingPlayerName = name;
        return this;
    }

    /** Enable Brommander staged mana payment (tap and float, then confirm) for all seats. */
    public RulesHarness stagedManaPayment(boolean enabled) {
        this.stagedManaPayment = enabled;
        return this;
    }

    /** Pause the game when {@code turn} reaches {@code step} (game thread returns). */
    public RulesHarness stopOn(int turn, PhaseStep step) {
        this.stopOnTurn = turn;
        this.stopAtStep = step;
        return this;
    }

    /** Run the scenario to completion/pause. Throws AssertionError when the harness itself failed. */
    public RulesHarness run() {
        if (ran) {
            throw new IllegalStateException("Scenario already ran");
        }
        ran = true;
        buildGame();
        gameThread = new Thread(this::runGameThread, "rules-game-" + format);
        gameThread.setDaemon(true);
        gameThread.start();
        try {
            gameThread.join(30_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (gameThread.isAlive()) {
            failure = "game thread did not finish within 30s";
            abort();
            try {
                gameThread.join(2_000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        responder.shutdownNow();
        if (failureThrowable != null) {
            throw new AssertionError(failure, failureThrowable);
        }
        if (failure != null) {
            throw new AssertionError(failure);
        }
        if (!completed) {
            throw new AssertionError("game thread ended without completion marker");
        }
        return this;
    }

    private void runGameThread() {
        try {
            ThreadUtils.setGameThreadStatus(game.getId(), "");
            game.start(ids.get(startingPlayerName));
            pausedAtStop = game.isPaused();
            endedNaturally = game.hasEnded() || game.getState().isGameOver();
            completed = true;
        } catch (Throwable t) {
            failureThrowable = t;
            failure = "game thread failed: " + t;
        } finally {
            try {
                ThreadUtils.setGameThreadIdle(game.getId());
            } catch (Throwable ignore) {
            }
        }
    }

    private void buildGame() {
        Game newGame;
        if ("duel".equals(format)) {
            newGame = new CommanderDuel(
                    MultiplayerAttackOption.LEFT,
                    RangeOfInfluence.ONE,
                    MulliganType.LONDON.getMulligan(1),
                    40,
                    7
            );
        } else {
            CommanderFreeForAll ffa = new CommanderFreeForAll(
                    MultiplayerAttackOption.MULTIPLE,
                    RangeOfInfluence.ONE,
                    MulliganType.LONDON.getMulligan(1),
                    40,
                    7
            );
            ffa.setNumPlayers(seats.size());
            newGame = ffa;
        }
        this.game = newGame;

        MatchOptions matchOptions = new MatchOptions("Brommander Rules Scenario",
                "duel".equals(format) ? "Commander Two Player Duel" : "Commander Free For All",
                "ffa".equals(format));
        matchOptions.setWinsNeeded(1);
        matchOptions.setRollbackTurnsAllowed(false);
        mage.game.match.MatchImpl match = "duel".equals(format)
                ? new CommanderDuelMatch(matchOptions)
                : new CommanderFreeForAllMatch(matchOptions);

        for (Map.Entry<String, Seat> e : seats.entrySet()) {
            String name = e.getKey();
            Seat seat = e.getValue();
            HumanPlayer p = new HumanPlayer(name, RangeOfInfluence.ONE, players.size());
            p.setUserData(BridgePlayers.userData());
            p.setStagedManaPayment(stagedManaPayment);
            Deck emptyDeck = new Deck();
            p.init(newGame);
            players.put(name, p);
            // HumanPlayer generates its own id in init? BridgeSession uses newHuman.getId() after construction.
            ids.put(name, p.getId());
            match.addPlayer(p, emptyDeck);
            newGame.loadCards(emptyDeck.getCards(), p.getId());
            newGame.addPlayer(p, emptyDeck);
            List<SetupCard> cards = new ArrayList<>();
            for (String n : seat.library) {
                cards.add(createCard(n, Zone.LIBRARY, false));
            }
            if (seat.library.isEmpty()) {
                // Keep decks from decking during bounded scenarios; library contents are hidden.
                for (int i = 0; i < 30; i++) {
                    cards.add(createCard("Mountain", Zone.LIBRARY, false));
                }
            }
            for (String n : seat.hand) {
                cards.add(createCard(n, Zone.HAND, false));
            }
            for (String n : seat.battlefield) {
                cards.add(createCard(n, Zone.BATTLEFIELD, false));
            }
            for (String n : seat.battlefieldTapped) {
                cards.add(createCard(n, Zone.BATTLEFIELD, true));
            }
            for (String n : seat.graveyard) {
                cards.add(createCard(n, Zone.GRAVEYARD, false));
            }
            for (String n : seat.exile) {
                cards.add(createCard(n, Zone.EXILED, false));
            }
            for (String n : seat.command) {
                cards.add(createCard(n, Zone.COMMAND, false));
            }
            setupCards.put(name, cards);
        }

        GameOptions options = new GameOptions();
        options.testMode = true;
        options.skipInitShuffling = true;
        options.stopOnTurn = stopOnTurn;
        options.stopAtStep = stopAtStep;
        options.rollbackTurnsAllowed = false;
        newGame.setGameOptions(options);
        newGame.setStartingPlayerId(ids.get(startingPlayerName));

        // Cheat exact cards/zones before init/start (same pattern as XMage's own test framework).
        for (Map.Entry<String, Seat> e : seats.entrySet()) {
            String name = e.getKey();
            Seat seat = e.getValue();
            UUID pid = ids.get(name);
            if (seat.life > 0) {
                Map<Zone, String> cmd = new HashMap<>();
                cmd.put(Zone.OUTSIDE, "life:" + seat.life);
                newGame.cheat(pid, cmd);
            }
            List<Card> library = new ArrayList<>();
            List<Card> hand = new ArrayList<>();
            List<PutToBattlefieldInfo> battlefield = new ArrayList<>();
            List<Card> graveyard = new ArrayList<>();
            List<Card> command = new ArrayList<>();
            List<Card> exiled = new ArrayList<>();
            for (SetupCard sc : setupCards.get(name)) {
                switch (sc.zone) {
                    case LIBRARY:
                        library.add(sc.card);
                        break;
                    case HAND:
                        hand.add(sc.card);
                        break;
                    case BATTLEFIELD:
                        battlefield.add(new PutToBattlefieldInfo(sc.card, sc.tapped));
                        break;
                    case GRAVEYARD:
                        graveyard.add(sc.card);
                        break;
                    case COMMAND:
                        command.add(sc.card);
                        break;
                    case EXILED:
                        exiled.add(sc.card);
                        break;
                    default:
                        break;
                }
            }
            Map<Zone, String> clear = new HashMap<>();
            clear.put(Zone.HAND, "clear");
            clear.put(Zone.LIBRARY, "clear");
            newGame.cheat(pid, clear);
            newGame.cheat(pid, library, hand, battlefield, graveyard, command, exiled);
        }

        newGame.addPlayerQueryEventListener((Listener<PlayerQueryEvent>) this::onQuery);
        ZoneMoveWatcher.install(newGame);
    }

    private SetupCard createCard(String name, Zone zone, boolean tapped) {
        String cleanName = name.trim();
        CardInfo info = CardRepository.instance.findCard(cleanName, true);
        if (info == null) {
            info = CardRepository.instance.findCard(cleanName);
        }
        if (info == null) {
            throw new IllegalArgumentException("Unknown XMage card: " + cleanName);
        }
        Card card = info.createCard();
        // Battlefield/stack zones require the real side card for double-faced
        // cards (XMage throws if the main card is put there directly).
        mage.util.CardUtil.getDefaultCardSideForBattlefield(game, card).setZone(zone, game);
        return new SetupCard(cleanName, card, zone, tapped);
    }

    private void onQuery(PlayerQueryEvent ev) {
        if (ev == null || ev.getQueryType() == null) {
            return;
        }
        String queryType = ev.getQueryType().name();
        UUID pid = ev.getPlayerId();
        String pname = nameOf(pid);
        queryCounts.merge(queryType, 1, Integer::sum);
        if (ev.getQueryType() == PlayerQueryEvent.QueryType.PERSONAL_MESSAGE) {
            return;
        }
        if (!players.containsKey(pname)) {
            errors.add("query for unknown player " + pid + " (" + queryType + ")");
            return;
        }
        try {
            QueryTask task = new QueryTask();
            task.qid = "q" + querySeq.incrementAndGet();
            task.queryType = ev.getQueryType();
            task.playerId = pid;
            task.playerName = pname;
            task.message = ev.getMessage() == null ? "" : ev.getMessage();
            task.required = ev.isRequired();
            task.min = ev.getMin();
            task.max = ev.getMax();
            task.options = ev.getOptions() == null ? new HashMap<>() : new HashMap<>(ev.getOptions());

            boolean prioritySelect = ev.getQueryType() == PlayerQueryEvent.QueryType.SELECT
                    && !task.options.containsKey("possibleAttackers")
                    && !task.options.containsKey("possibleBlockers");
            boolean includePlayable = prioritySelect;
            boolean includeManaSources = ev.getQueryType() == PlayerQueryEvent.QueryType.PLAY_MANA;

            JsonObject state = BridgeJson.state(game, pid, includePlayable, includeManaSources);
            snapshots.add(new Snapshot(pid.toString(), pname, queryType, task.message, state));
            List<String> issues = RulesInvariants.check(state, pid.toString());
            if (!issues.isEmpty()) {
                String tag = pname + " " + queryType + " '" + clip(task.message) + "' t=" + RulesInvariants.str(state, "turn")
                        + " " + RulesInvariants.str(state, "step");
                for (String issue : issues) {
                    String line = tag + ": " + issue;
                    if (invariantIssues.size() < 50) {
                        invariantIssues.add(line);
                    }
                }
            }

            // Build response context on the game thread from stable game state.
            switch (ev.getQueryType()) {
                case SELECT:
                    if (task.options.containsKey("possibleAttackers")) {
                        task.candidates = idList(task.options.get("possibleAttackers"));
                        task.idNames = namesForIds(task.candidates);
                    } else if (task.options.containsKey("possibleBlockers")) {
                        task.candidates = idList(task.options.get("possibleBlockers"));
                        task.idNames = namesForIds(task.candidates);
                    } else {
                        task.playableIds = new LinkedHashSet<>();
                        JsonObject playable = state.has("playableObjects") && state.get("playableObjects").isJsonObject()
                                ? state.getAsJsonObject("playableObjects") : new JsonObject();
                        for (Map.Entry<String, JsonElement> pe : playable.entrySet()) {
                            task.playableIds.add(pe.getKey());
                        }
                        task.window = makeWindow(pname, state);
                    }
                    break;
                case PLAY_MANA: {
                    task.manaNeeds = parseManaNeeds(task.message);
                    task.manaSourceIds = new ArrayList<>();
                    boolean staged = Boolean.TRUE.equals(task.options.get("manaPaymentStaged"));
                    JsonArray sources = state.has("manaSources") && state.get("manaSources").isJsonArray()
                            ? state.getAsJsonArray("manaSources") : new JsonArray();
                    for (JsonElement se : sources) {
                        if (!se.isJsonObject()) {
                            continue;
                        }
                        JsonObject src = se.getAsJsonObject();
                        String id = RulesInvariants.str(src, "id");
                        boolean tapped = src.has("tapped") && src.get("tapped").getAsBoolean();
                        boolean hasAbilities = src.has("abilities") && src.get("abilities").isJsonArray()
                                && src.getAsJsonArray("abilities").size() > 0;
                        if (staged && src.has("affordableNow") && !src.get("affordableNow").getAsBoolean()) {
                            continue;
                        }
                        if (!id.isEmpty() && hasAbilities && !tapped) {
                            task.manaSourceIds.add(id);
                            task.manaSourceColors.put(id, manaColorsOf(src));
                        }
                    }
                    break;
                }
                case PICK_TARGET: {
                    LinkedHashSet<UUID> cand = new LinkedHashSet<>();
                    if (ev.getTargets() != null) {
                        cand.addAll(ev.getTargets());
                    }
                    Object possible = task.options.get("possibleTargets");
                    if (possible instanceof Collection<?>) {
                        for (Object o : (Collection<?>) possible) {
                            if (o instanceof UUID) {
                                cand.add((UUID) o);
                            }
                        }
                    }
                    if (ev.getCards() != null) {
                        Collection<Card> cards = ev.getCards().getCards(game);
                        if (cards != null) {
                            for (Card c : cards) {
                                cand.add(c.getId());
                            }
                        }
                    }
                    if (ev.getPerms() != null) {
                        for (Permanent p : ev.getPerms()) {
                            cand.add(p.getId());
                        }
                    }
                    task.candidates = new ArrayList<>();
                    for (UUID cid : cand) {
                        task.candidates.add(cid.toString());
                    }
                    task.generic = ev.getTargets() == null || ev.getTargets().isEmpty();
                    task.idNames = namesForIds(task.candidates);
                    Object chosen = task.options.get("chosenTargets");
                    task.chosenIds = new HashSet<>();
                    if (chosen instanceof Collection<?>) {
                        for (Object o : (Collection<?>) chosen) {
                            if (o instanceof UUID) {
                                task.chosenIds.add(o.toString());
                            }
                        }
                    }
                    if (ev.getPlayerId() != null) {
                        task.opponentId = opponentOf(pname);
                    }
                    task.targetPlayerIds = new HashSet<>();
                    for (String cid : task.candidates) {
                        if (nameOf(UUID.fromString(cid)) != null) {
                            task.targetPlayerIds.add(cid);
                        }
                    }
                    break;
                }
                case CHOOSE_CHOICE: {
                    task.choices = new ArrayList<>();
                    task.choiceLabels = new LinkedHashMap<>();
                    if (ev.getChoice() != null) {
                        if (ev.getChoice().getMessage() != null && task.message.isEmpty()) {
                            task.message = ev.getChoice().getMessage();
                        }
                        if (ev.getChoice().isKeyChoice() && ev.getChoice().getKeyChoices() != null) {
                            for (Map.Entry<String, String> ce : ev.getChoice().getKeyChoices().entrySet()) {
                                task.choices.add(ce.getKey());
                                task.choiceLabels.put(ce.getKey(), ce.getValue() == null ? "" : ce.getValue());
                            }
                        } else if (ev.getChoice().getChoices() != null) {
                            for (String c : ev.getChoice().getChoices()) {
                                task.choices.add(c);
                                task.choiceLabels.put(c, c == null ? "" : c);
                            }
                        }
                    }
                    break;
                }
                case CHOOSE_ABILITY:
                case PICK_ABILITY: {
                    task.abilityIds = new ArrayList<>();
                    if (ev.getAbilities() != null) {
                        for (Ability a : ev.getAbilities()) {
                            if (a != null && a.getId() != null) {
                                task.abilityIds.add(a.getId().toString());
                            }
                        }
                    }
                    break;
                }
                case CHOOSE_MODE: {
                    task.modes = new ArrayList<>();
                    if (ev.getModes() != null) {
                        for (Map.Entry<UUID, String> me : ev.getModes().entrySet()) {
                            task.modes.add(new String[]{me.getKey().toString(), me.getValue()});
                        }
                    }
                    break;
                }
                case MULTI_AMOUNT: {
                    task.multiDefault = defaultMultiAmount(ev.getMessages(), ev.getMin(), ev.getMax());
                    break;
                }
                default:
                    break;
            }
            responder.execute(() -> answer(task));
        } catch (Throwable t) {
            errors.add("onQuery failed for " + queryType + ": " + t);
            t.printStackTrace(System.err);
            // Best-effort unblock so the game thread cannot hang forever.
            try {
                players.get(pname).setResponseBoolean(false);
            } catch (Throwable ignore) {
            }
        }
    }

    private Window makeWindow(String pname, JsonObject state) {
        List<String> stackNames = new ArrayList<>();
        if (state.has("stack") && state.get("stack").isJsonArray()) {
            for (JsonElement se : state.getAsJsonArray("stack")) {
                if (se.isJsonObject()) {
                    String n = RulesInvariants.str(se.getAsJsonObject(), "name");
                    if (n.isEmpty()) {
                        n = RulesInvariants.str(se.getAsJsonObject(), "sourceName");
                    }
                    stackNames.add(n);
                }
            }
        }
        int ownLife = 0;
        int oppLife = 0;
        if (state.has("players") && state.get("players").isJsonArray()) {
            String me = ids.get(pname).toString();
            for (JsonElement pe : state.getAsJsonArray("players")) {
                if (!pe.isJsonObject()) {
                    continue;
                }
                JsonObject p = pe.getAsJsonObject();
                String pid = RulesInvariants.str(p, "id");
                int life = p.has("life") ? p.get("life").getAsInt() : 0;
                if (pid.equals(me)) {
                    ownLife = life;
                } else {
                    oppLife = life;
                }
            }
        }
        String activeId = RulesInvariants.str(state, "activePlayerId");
        String priorityId = RulesInvariants.str(state, "priorityPlayerId");
        PhaseStep step = null;
        try {
            step = game.getTurnStepType();
        } catch (Throwable ignore) {
        }
        return new Window(game.getTurnNum(), step, nameOfNullable(activeId), nameOfNullable(priorityId),
                stackNames, ownLife, oppLife);
    }

    private static final class QueryTask {
        String qid;
        PlayerQueryEvent.QueryType queryType;
        UUID playerId;
        String playerName;
        String message;
        boolean required;
        int min;
        int max;
        Map<String, Serializable> options;
        LinkedHashSet<String> playableIds = new LinkedHashSet<>();
        List<String> candidates = new ArrayList<>();
        Map<String, String> idNames = new HashMap<>();
        Set<String> chosenIds = new HashSet<>();
        Set<String> targetPlayerIds = new HashSet<>();
        String opponentId = "";
        boolean generic;
        List<String> manaSourceIds = new ArrayList<>();
        Map<String, Set<String>> manaSourceColors = new HashMap<>();
        List<String> manaNeeds = new ArrayList<>();
        List<String> choices = new ArrayList<>();
        Map<String, String> choiceLabels = new LinkedHashMap<>();
        List<String> abilityIds = new ArrayList<>();
        List<String[]> modes = new ArrayList<>();
        String multiDefault = "";
        Window window;
    }

    private void answer(QueryTask t) {
        // Give the game thread a moment to enter waitForResponse without hitting the 100 ms poll loop.
        LockSupport.parkNanos(300_000);
        HumanPlayer h = players.get(t.playerName);
        if (h == null) {
            return;
        }
        try {
            switch (t.queryType) {
                case ASK:
                    h.setResponseBoolean(answerAsk(t));
                    break;
                case CHOOSE_CHOICE:
                    h.setResponseString(pickChoice(t));
                    break;
                case CHOOSE_ABILITY:
                case PICK_ABILITY:
                    if (!t.abilityIds.isEmpty()) {
                        h.setResponseUUID(UUID.fromString(t.abilityIds.get(0)));
                    } else {
                        h.setResponseBoolean(false);
                    }
                    break;
                case CHOOSE_MODE: {
                    String pick = null;
                    for (String[] m : t.modes) {
                        String low = m[1] == null ? "" : m[1].trim().toLowerCase(Locale.ROOT);
                        if (!low.equals("cancel") && !low.equals("done") && !low.startsWith("cancel")) {
                            pick = m[0];
                            break;
                        }
                    }
                    if (pick == null && !t.modes.isEmpty()) {
                        pick = t.modes.get(0)[0];
                    }
                    if (pick != null) {
                        h.setResponseUUID(UUID.fromString(pick));
                    } else {
                        h.setResponseBoolean(false);
                    }
                    break;
                }
                case CHOOSE_PILE:
                    h.setResponseBoolean(true);
                    break;
                case PICK_TARGET:
                    answerPickTarget(t, h);
                    break;
                case SELECT:
                    if (t.options.containsKey("possibleAttackers")) {
                        answerAttackers(t, h);
                    } else if (t.options.containsKey("possibleBlockers")) {
                        answerBlockers(t, h);
                    } else {
                        answerPriority(t, h);
                    }
                    break;
                case PLAY_MANA:
                    answerPlayMana(t, h);
                    break;
                case PLAY_X_MANA:
                    h.setResponseBoolean(true);
                    break;
                case AMOUNT: {
                    Seat amountSeat = seats.get(t.playerName);
                    int chosen = t.min;
                    if (amountSeat != null && amountSeat.amountOverride != null) {
                        chosen = Math.max(t.min, Math.min(t.max, amountSeat.amountOverride));
                    }
                    h.setResponseInteger(chosen);
                    break;
                }
                case MULTI_AMOUNT:
                    h.setResponseString(t.multiDefault);
                    break;
                case PERSONAL_MESSAGE:
                    break;
                default:
                    errors.add("unhandled query type " + t.queryType);
                    h.setResponseBoolean(false);
                    break;
            }
        } catch (Throwable e) {
            failure = "responder failed (" + t.queryType + " for " + t.playerName + "): " + e;
            failureThrowable = e;
            errors.add(failure);
            try {
                h.setResponseBoolean(false);
            } catch (Throwable ignore) {
            }
        }
    }

    private boolean answerAsk(QueryTask t) {
        Seat seat = seats.get(t.playerName);
        String low = t.message.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Boolean> e : seat.askOverrides.entrySet()) {
            if (low.contains(e.getKey())) {
                return e.getValue();
            }
        }
        if (low.contains("mulligan")) {
            return false; // keep
        }
        if (low.contains("pass anyway")) {
            return true;
        }
        int count = consecutiveAsks.merge(t.playerName, 1, Integer::sum);
        if (count > 40) {
            errors.add("ASK loop suspected for " + t.playerName + ": " + clip(t.message));
            consecutiveAsks.put(t.playerName, 0);
            return false;
        }
        Object left = t.options.get("UI.left.btn.text");
        if (left != null && !String.valueOf(left).isEmpty()) {
            return true;
        }
        return false;
    }

    private String pickChoice(QueryTask t) {
        if (t.choices.isEmpty()) {
            return "";
        }
        Seat seat = seats.get(t.playerName);
        if (seat != null) {
            String lowMsg = t.message == null ? "" : t.message.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, String> e : seat.choiceOverrides.entrySet()) {
                if (lowMsg.contains(e.getKey())) {
                    String key = findChoiceKey(t, e.getValue());
                    if (key != null) {
                        return key;
                    }
                    errors.add("scripted choice not offered for " + t.playerName + ": " + e.getValue()
                            + " (message: " + clip(t.message) + ", choices: " + t.choices + ")");
                    break;
                }
            }
            if (!seat.choiceQueue.isEmpty()) {
                String key = findChoiceKey(t, seat.choiceQueue.get(0));
                if (key != null) {
                    seat.choiceQueue.remove(0);
                    return key;
                }
            }
        }
        for (String c : t.choices) {
            String low = c == null ? "" : c.trim().toLowerCase(Locale.ROOT);
            if (!low.equals("cancel") && !low.equals("done") && !low.startsWith("cancel")) {
                return c;
            }
        }
        return t.choices.get(0);
    }

    private String findChoiceKey(QueryTask t, String labelPart) {
        String want = labelPart == null ? "" : labelPart.trim().toLowerCase(Locale.ROOT);
        if (want.isEmpty()) {
            return null;
        }
        for (String key : t.choices) {
            String label = t.choiceLabels.getOrDefault(key, key == null ? "" : key);
            if ((key != null && key.toLowerCase(Locale.ROOT).contains(want))
                    || label.toLowerCase(Locale.ROOT).contains(want)) {
                return key;
            }
        }
        return null;
    }

    private void answerPickTarget(QueryTask t, HumanPlayer h) {
        // Reset ASK guard whenever non-ASK activity is answered.
        consecutiveAsks.put(t.playerName, 0);
        Seat seat = seats.get(t.playerName);
        String lowMsg = t.message.toLowerCase(Locale.ROOT);
        String desired = null;
        if ((lowMsg.contains("block") || lowMsg.contains("attacker")) && pendingBlockTarget.containsKey(t.playerName)) {
            desired = pendingBlockTarget.remove(t.playerName);
        } else if (!seat.targetQueue.isEmpty()) {
            desired = seat.targetQueue.get(0);
        }
        String pick = null;
        if (desired != null) {
            pick = findCandidateByName(t, desired, true);
            if (pick != null && !seat.targetQueue.isEmpty() && desired.equals(seat.targetQueue.get(0))) {
                seat.targetQueue.remove(0);
            }
        }
        if (pick == null) {
            pick = defaultTarget(t);
        }
        if (pick != null) {
            h.setResponseUUID(UUID.fromString(pick));
        } else {
            h.setResponseBoolean(false);
        }
    }

    private String defaultTarget(QueryTask t) {
        Set<String> unseen = new LinkedHashSet<>();
        for (String cid : t.candidates) {
            if (!t.chosenIds.contains(cid)) {
                unseen.add(cid);
            }
        }
        if (unseen.isEmpty()) {
            return null;
        }
        // Prefer the opponent for player/"any target" choices when nothing was scripted.
        if (!t.opponentId.isEmpty() && unseen.contains(t.opponentId)
                && (t.message.toLowerCase(Locale.ROOT).contains("target player")
                || t.message.toLowerCase(Locale.ROOT).contains("any target"))) {
            return t.opponentId;
        }
        for (String cid : unseen) {
            if (t.targetPlayerIds.contains(cid) && !cid.equals(t.playerId.toString())) {
                return cid;
            }
        }
        for (String cid : unseen) {
            if (!t.targetPlayerIds.contains(cid)) {
                return cid;
            }
        }
        return unseen.iterator().next();
    }

    private String findCandidateByName(QueryTask t, String name, boolean popIfFound) {
        String wanted = name.trim();
        String pick = null;
        for (String cid : t.candidates) {
            if (t.chosenIds.contains(cid)) {
                continue;
            }
            String n = t.idNames.get(cid);
            if (n != null && n.equalsIgnoreCase(wanted)) {
                pick = cid;
                break;
            }
        }
        if (pick == null) {
            for (String cid : t.candidates) {
                if (t.chosenIds.contains(cid)) {
                    continue;
                }
                String n = t.idNames.get(cid);
                if (n != null && n.toLowerCase(Locale.ROOT).contains(wanted.toLowerCase(Locale.ROOT))) {
                    pick = cid;
                    break;
                }
            }
        }
        if (pick == null && popIfFound) {
            // Target no longer present: drop it so later queries are not stuck on stale names.
            Seat seat = seats.get(t.playerName);
            if (!seat.targetQueue.isEmpty() && wanted.equals(seat.targetQueue.get(0))) {
                seat.targetQueue.remove(0);
            }
        }
        return pick;
    }

    private void answerPriority(QueryTask t, HumanPlayer h) {
        consecutiveAsks.put(t.playerName, 0);
        triedManaSources.put(t.playerName, new HashSet<>());
        stagedManaTaps.remove(t.playerName);
        pendingBlockTarget.remove(t.playerName);
        Seat seat = seats.get(t.playerName);
        // Scripts run strictly in order: the next unfired action waits until it is
        // both conditioned and playable, so a later instant can never jump ahead of
        // an earlier sorcery that is simply waiting for its main phase.
        ScriptAction next = null;
        for (ScriptAction a : seat.actions) {
            if (!a.fired) {
                next = a;
                break;
            }
        }
        if (next != null) {
            boolean condOk = next.condition == null || t.window == null || next.condition.test(t.window);
            if (condOk && "resolve_all".equals(next.kind)) {
                next.fired = true;
                h.sendPlayerAction(PlayerAction.PASS_PRIORITY_UNTIL_STACK_RESOLVED, game, null);
                return;
            }
            if (condOk) {
                String sourceId = findScriptedSource(t, next);
                if (sourceId != null) {
                    next.fired = true;
                    triedManaSources.put(t.playerName, new HashSet<>());
                    h.setResponseUUID(UUID.fromString(sourceId));
                    return;
                }
            }
        }
        h.setResponseBoolean(false);
    }

    private String findScriptedSource(QueryTask t, ScriptAction action) {
        HumanPlayer p = players.get(t.playerName);
        if (p == null || t.playableIds == null) {
            return null;
        }
        String wanted = action.cardName;
        if ("activate".equals(action.kind)) {
            for (Permanent perm : game.getBattlefield().getAllPermanents()) {
                if (perm == null || !p.getId().equals(perm.getControllerId())) {
                    continue;
                }
                if (nameEquals(perm.getName(), wanted) && t.playableIds.contains(perm.getId().toString())) {
                    return perm.getId().toString();
                }
            }
            return null;
        }
        if ("play_exile".equals(action.kind) || "cast_exile".equals(action.kind)) {
            for (ExileZone ez : game.getExile().getExileZones()) {
                for (Card c : ez.getCards(game)) {
                    if (c == null || !nameEquals(c.getName(), wanted)) {
                        continue;
                    }
                    if ("cast_exile".equals(action.kind) && c.isLand()) {
                        continue;
                    }
                    if (t.playableIds.contains(c.getId().toString())) {
                        return c.getId().toString();
                    }
                }
            }
            return null;
        }
        // Hand and command zone cards can be played/cast by clicking their card id.
        for (Card c : p.getHand().getCards(game)) {
            if (c == null || !nameEquals(c.getName(), wanted)) {
                continue;
            }
            if ("play".equals(action.kind) && !c.isLand()) {
                continue;
            }
            if ("cast".equals(action.kind) && c.isLand()) {
                continue;
            }
            if (t.playableIds.contains(c.getId().toString())) {
                return c.getId().toString();
            }
        }
        for (UUID cid : p.getCommandersIds()) {
            Card c = game.getCard(cid);
            if (c == null || !nameEquals(c.getName(), wanted)) {
                continue;
            }
            if ("cast".equals(action.kind) && t.playableIds.contains(cid.toString())) {
                return cid.toString();
            }
        }
        return null;
    }

    private void answerPlayMana(QueryTask t, HumanPlayer h) {
        consecutiveAsks.put(t.playerName, 0);
        boolean staged = Boolean.TRUE.equals(t.options.get("manaPaymentStaged"));
        Seat cancelSeat = seats.get(t.playerName);
        int tapsSoFar = stagedManaTaps.getOrDefault(t.playerName, 0);
        if (staged && cancelSeat != null && cancelSeat.cancelStagedManaAfter >= 0
                && tapsSoFar >= cancelSeat.cancelStagedManaAfter) {
            h.setResponseBoolean(false);
            return;
        }
        if (staged && Boolean.TRUE.equals(t.options.get("manaPaymentReady"))) {
            h.setResponseBoolean(true);
            return;
        }
        Set<String> tried = triedManaSources.computeIfAbsent(t.playerName, k -> new HashSet<>());
        String chosen = null;
        // Pay colored symbols with matching lands first so e.g. a Plains is never
        // tapped for {R} while a Mountain sits untapped.
        for (String need : t.manaNeeds) {
            for (String id : t.manaSourceIds) {
                if (tried.contains(id)) {
                    continue;
                }
                Set<String> colors = t.manaSourceColors.getOrDefault(id, Collections.emptySet());
                if (colors.contains(need) || colors.contains("ANY")) {
                    chosen = id;
                    break;
                }
            }
            if (chosen != null) {
                break;
            }
        }
        if (chosen == null) {
            for (String id : t.manaSourceIds) {
                if (!tried.contains(id)) {
                    chosen = id;
                    break;
                }
            }
        }
        if (chosen != null) {
            tried.add(chosen);
            if (staged) {
                stagedManaTaps.merge(t.playerName, 1, Integer::sum);
            }
            h.setResponseUUID(UUID.fromString(chosen));
            return;
        }
        if (staged) {
            // Staged flow: no affordable source and the pool cannot cover the
            // cost yet -> cancel (client Cancel Payment). Expected in tests that
            // verify rollback / unaffordable Signets.
            h.setResponseBoolean(false);
            return;
        }
        errors.add("mana payment stuck for " + t.playerName + ": " + clip(t.message));
        h.setResponseBoolean(false);
    }

    private static List<String> parseManaNeeds(String message) {
        List<String> needs = new ArrayList<>();
        if (message == null || message.isEmpty()) {
            return needs;
        }
        int start = message.indexOf('{');
        while (start >= 0) {
            int end = message.indexOf('}', start + 1);
            if (end < 0) {
                break;
            }
            String token = message.substring(start + 1, end).toUpperCase(Locale.ROOT);
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (c == 'W' || c == 'U' || c == 'B' || c == 'R' || c == 'G' || c == 'C') {
                    needs.add(String.valueOf(c));
                }
            }
            start = message.indexOf('{', end + 1);
        }
        return needs;
    }

    private static Set<String> manaColorsOf(JsonObject src) {
        Set<String> out = new HashSet<>();
        if (src.has("manaTypes") && src.get("manaTypes").isJsonArray()) {
            for (JsonElement mt : src.getAsJsonArray("manaTypes")) {
                String t = mt.isJsonPrimitive() ? mt.getAsString().toUpperCase(Locale.ROOT) : "";
                switch (t) {
                    case "WHITE":
                        out.add("W");
                        break;
                    case "BLUE":
                        out.add("U");
                        break;
                    case "BLACK":
                        out.add("B");
                        break;
                    case "RED":
                        out.add("R");
                        break;
                    case "GREEN":
                        out.add("G");
                        break;
                    case "COLORLESS":
                        out.add("C");
                        break;
                    default:
                        break;
                }
            }
        }
        if (src.has("abilities") && src.get("abilities").isJsonArray()) {
            for (JsonElement ae : src.getAsJsonArray("abilities")) {
                if (!ae.isJsonObject()) {
                    continue;
                }
                JsonObject ab = ae.getAsJsonObject();
                if (!ab.has("mana") || !ab.get("mana").isJsonArray()) {
                    continue;
                }
                for (JsonElement me : ab.getAsJsonArray("mana")) {
                    if (!me.isJsonObject()) {
                        continue;
                    }
                    JsonObject mv = me.getAsJsonObject();
                    if (mv.has("white") && mv.get("white").getAsInt() > 0) {
                        out.add("W");
                    }
                    if (mv.has("blue") && mv.get("blue").getAsInt() > 0) {
                        out.add("U");
                    }
                    if (mv.has("black") && mv.get("black").getAsInt() > 0) {
                        out.add("B");
                    }
                    if (mv.has("red") && mv.get("red").getAsInt() > 0) {
                        out.add("R");
                    }
                    if (mv.has("green") && mv.get("green").getAsInt() > 0) {
                        out.add("G");
                    }
                    if (mv.has("colorless") && mv.get("colorless").getAsInt() > 0) {
                        out.add("C");
                    }
                    if (mv.has("any") && mv.get("any").getAsInt() > 0) {
                        out.add("ANY");
                    }
                    if (mv.has("generic") && mv.get("generic").getAsInt() > 0) {
                        out.add("ANY");
                    }
                }
            }
        }
        return out;
    }

    private void answerAttackers(QueryTask t, HumanPlayer h) {
        Seat seat = seats.get(t.playerName);
        int turn = game.getTurnNum();
        List<String> script = seat.attackScript.get(turn);
        Set<String> declared = declaredAttackers.computeIfAbsent(t.playerName + "#" + turn, k -> new HashSet<>());
        if (script != null) {
            for (String cardName : script) {
                if (declared.contains(cardName)) {
                    continue;
                }
                for (String cid : t.candidates) {
                    if (declared.contains(cid)) {
                        continue;
                    }
                    String n = t.idNames.get(cid);
                    String pname = permanentName(cid);
                    if ((n != null && nameEquals(n, cardName)) || nameEquals(pname, cardName)) {
                        // Ensure the candidate still exists on the battlefield for this controller.
                        Permanent perm = game.getPermanent(UUID.fromString(cid));
                        if (perm == null || !t.playerId.equals(perm.getControllerId())) {
                            continue;
                        }
                        declared.add(cardName);
                        declared.add(cid);
                        h.setResponseUUID(UUID.fromString(cid));
                        return;
                    }
                }
            }
        }
        h.setResponseBoolean(true); // done declaring attackers
    }

    private void answerBlockers(QueryTask t, HumanPlayer h) {
        Seat seat = seats.get(t.playerName);
        int turn = game.getTurnNum();
        List<String> script = seat.blockScript.get(turn);
        Set<String> declared = declaredBlockers.computeIfAbsent(t.playerName + "#" + turn, k -> new HashSet<>());
        if (script != null) {
            for (String blockerName : script) {
                if (declared.contains(blockerName)) {
                    continue;
                }
                for (String cid : t.candidates) {
                    if (declared.contains(cid)) {
                        continue;
                    }
                    String pname = permanentName(cid);
                    String n = t.idNames.get(cid);
                    if (nameEquals(pname, blockerName) || (n != null && nameEquals(n, blockerName))) {
                        Permanent perm = game.getPermanent(UUID.fromString(cid));
                        if (perm == null || !t.playerId.equals(perm.getControllerId())) {
                            continue;
                        }
                        declared.add(blockerName);
                        declared.add(cid);
                        String assigned = seat.blockAssignments.get(blockerName);
                        if (assigned != null && !assigned.isEmpty()) {
                            pendingBlockTarget.put(t.playerName, assigned);
                        }
                        h.setResponseUUID(UUID.fromString(cid));
                        return;
                    }
                }
            }
        }
        pendingBlockTarget.remove(t.playerName);
        h.setResponseBoolean(true); // done blocking
    }

    private static String defaultMultiAmount(List<? extends MultiAmountMessage> messages, int totalMin, int totalMax) {
        if (messages == null || messages.isEmpty()) {
            return String.valueOf(totalMin);
        }
        List<Integer> values = new ArrayList<>();
        int remaining = totalMin;
        for (MultiAmountMessage m : messages) {
            int v = m.defaultValue;
            if (m.min <= v && v <= m.max && v >= 0) {
                values.add(v);
            } else {
                values.add(m.min);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(values.get(i));
        }
        return sb.toString();
    }

    private Map<String, String> namesForIds(List<String> candidateIds) {
        Map<String, String> out = new HashMap<>();
        for (String cid : candidateIds) {
            String name = "";
            try {
                UUID id = UUID.fromString(cid);
                Player p = game.getPlayer(id);
                if (p != null) {
                    name = p.getName();
                }
                if (name.isEmpty()) {
                    Permanent perm = game.getPermanent(id);
                    if (perm != null) {
                        name = perm.getName();
                    }
                }
                if (name.isEmpty()) {
                    Card card = game.getCard(id);
                    if (card != null) {
                        name = card.getName();
                    }
                }
                if (name.isEmpty()) {
                    StackObject so = game.getStack().getStackObject(id);
                    if (so != null) {
                        name = so.getName();
                    }
                }
            } catch (Throwable ignore) {
            }
            out.put(cid, name);
        }
        return out;
    }

    private List<String> idList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection<?>) {
            for (Object o : (Collection<?>) value) {
                if (o instanceof UUID) {
                    out.add(o.toString());
                } else if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }

    private String permanentName(String id) {
        try {
            Permanent p = game.getPermanent(UUID.fromString(id));
            return p != null ? p.getName() : "";
        } catch (Throwable ignore) {
            return "";
        }
    }

    private String opponentOf(String pname) {
        for (String n : seats.keySet()) {
            if (!n.equals(pname)) {
                return ids.get(n).toString();
            }
        }
        return "";
    }

    private String nameOf(UUID id) {
        if (id == null) {
            return null;
        }
        for (Map.Entry<String, UUID> e : ids.entrySet()) {
            if (id.equals(e.getValue())) {
                return e.getKey();
            }
        }
        return null;
    }

    private String nameOfNullable(String idText) {
        if (idText == null || idText.isEmpty()) {
            return "";
        }
        String n = nameOf(UUID.fromString(idText));
        return n == null ? "" : n;
    }

    private static boolean nameEquals(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').trim();
        return one.length() <= 100 ? one : one.substring(0, 100) + "...";
    }

    // ------------------------------------------------------------------
    // Result accessors / diagnostics
    // ------------------------------------------------------------------

    public Game game() {
        return game;
    }

    public UUID id(String name) {
        return ids.get(name);
    }

    public HumanPlayer human(String name) {
        return players.get(name);
    }

    public List<Snapshot> snapshots() {
        return Collections.unmodifiableList(snapshots);
    }

    public List<Snapshot> snapshotsFor(String viewerName) {
        List<Snapshot> out = new ArrayList<>();
        for (Snapshot s : snapshots) {
            if (viewerName.equals(s.viewerName)) {
                out.add(s);
            }
        }
        return out;
    }

    public List<String> invariantIssues() {
        return Collections.unmodifiableList(invariantIssues);
    }

    public List<String> errors() {
        return Collections.unmodifiableList(errors);
    }

    public Map<String, Integer> queryCounts() {
        return Collections.unmodifiableMap(queryCounts);
    }

    public boolean pausedAtStop() {
        return pausedAtStop;
    }

    public boolean endedNaturally() {
        return endedNaturally;
    }

    public JsonObject finalState(String viewerName) {
        return BridgeJson.state(game, ids.get(viewerName), true, false);
    }

    /** Seats whose scripted actions never fired (a scenario-authoring bug). */
    public List<String> unfiredActions() {
        List<String> out = new ArrayList<>();
        for (Seat s : seats.values()) {
            for (ScriptAction a : s.actions) {
                if (!a.fired) {
                    out.add(s.name + ":" + a.spec);
                }
            }
        }
        return out;
    }

    /** Pending scripted target names that were never consumed. */
    public List<String> unusedTargets() {
        List<String> out = new ArrayList<>();
        for (Seat s : seats.values()) {
            for (String t : s.targetQueue) {
                out.add(s.name + ":" + t);
            }
        }
        return out;
    }

    /** Pending scripted CHOOSE_CHOICE labels that were never consumed. */
    public List<String> unusedChoices() {
        List<String> out = new ArrayList<>();
        for (Seat s : seats.values()) {
            for (String c : s.choiceQueue) {
                out.add(s.name + ":" + c);
            }
        }
        return out;
    }

    public void abort() {
        try {
            for (HumanPlayer p : players.values()) {
                p.abort();
            }
        } catch (Throwable ignore) {
        }
        Thread t = gameThread;
        if (t != null && t.isAlive()) {
            t.interrupt();
        }
    }

    @Override
    public void close() {
        responder.shutdownNow();
    }
}
