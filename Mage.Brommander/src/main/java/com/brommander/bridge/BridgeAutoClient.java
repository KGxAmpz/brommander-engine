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
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class BridgeAutoClient extends WebSocketClient {
    final CountDownLatch gameStarted = new CountDownLatch(1);
    final CountDownLatch gameOver = new CountDownLatch(1);
    final Object statsLock = new Object();
    final Map<String, Integer> queryCounts = new LinkedHashMap<>();
    final List<String> errors = new ArrayList<>();
    final List<String> recentLogs = new ArrayList<>();
    final List<String> allLogs = new ArrayList<>();
    int logCount;

    volatile String gameId = "";
    volatile String humanId = "";
    volatile String aiId = "";
    volatile JsonObject lastState;
    volatile JsonObject gameOverMsg;
    final boolean verbose = Boolean.getBoolean("bridge.selftest.verbose");

    // policy state (all callbacks arrive on this client's single socket thread)
    int lastTurn = -1;
    String lastStep = "";
    String lastActive = "";
    boolean attackersSpecialUsed;
    String lastSelectPrioritySig = "";
    final Set<String> triedPlayableThisPriority = new HashSet<>();
    final Set<String> abandonedThisTurn = new HashSet<>();
    final Set<String> triedManaSources = new HashSet<>();
    final List<String> pendingManaNeeds = new ArrayList<>();
    String lastPriorityPick = "";
    String lastQueryId = "";
    int totalQueries = 0;
    int consecutiveAsks = 0;
    String loopKey = "";
    int loopCount = 0;
    boolean lastAskAnswer = false;
    String lastAskKey = "";
    final Set<String> failedAskKeys = new HashSet<>();
    final Map<String, Integer> askCountThisTurn = new LinkedHashMap<>();
    static final int MAX_MANA_TAPS_PER_PAYMENT = 30;
    static final int MAX_QUERIES = 8000;

    BridgeAutoClient(URI uri) {
        super(uri);
    }

    private static final Pattern BRACE_GROUP = Pattern.compile("\\{([^}]+)}");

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
        if (u.equals("W") || u.equals("WHITE")) return "W";
        if (u.equals("U") || u.equals("BLUE")) return "U";
        if (u.equals("B") || u.equals("BLACK")) return "B";
        if (u.equals("R") || u.equals("RED")) return "R";
        if (u.equals("G") || u.equals("GREEN")) return "G";
        if (u.equals("C") || u.equals("COLORLESS")) return "C";
        return null;
    }

    @Override
    public void onOpen(ServerHandshake handshake) {
        if (verbose) {
            System.out.println("client connected");
        }
    }

    @Override
    public void onMessage(String message) {
        try {
            JsonObject msg = JsonParser.parseString(message).getAsJsonObject();
            String type = optString(msg, "type", "");
            switch (type) {
                case "hello":
                    if (verbose) {
                        System.out.println("hello: " + msg);
                    }
                    break;
                case "game_started":
                    gameId = optString(msg, "gameId", "");
                    humanId = optString(msg, "humanPlayerId", "");
                    aiId = optString(msg, "aiPlayerId", "");
                    gameStarted.countDown();
                    break;
                case "state":
                    if (msg.has("state")) {
                        lastState = msg.getAsJsonObject("state");
                        noteState(lastState);
                    }
                    break;
                case "log": {
                    String text = optString(msg, "message", "");
                    synchronized (statsLock) {
                        logCount++;
                        if (text != null && !text.isEmpty()) {
                            String flat = text.replace('\n', ' ');
                            recentLogs.add(flat);
                            while (recentLogs.size() > 40) {
                                recentLogs.remove(0);
                            }
                            if (allLogs.size() < 5000) {
                                allLogs.add(flat);
                            }
                        }
                    }
                    if (verbose) {
                        System.out.println("  log[" + optString(msg, "level", "") + "] " + text);
                    }
                    break;
                }
                case "query":
                    handleQuery(msg);
                    break;
                case "game_over":
                    gameOverMsg = msg;
                    if (msg.has("state")) {
                        lastState = msg.getAsJsonObject("state");
                    }
                    gameOver.countDown();
                    break;
                case "error": {
                    String err = optString(msg, "code", "?") + ": " + optString(msg, "message", "");
                    synchronized (statsLock) {
                        errors.add(err);
                    }
                    System.out.println("  [server error] " + err);
                    break;
                }
                default:
                    if (verbose) {
                        System.out.println("unhandled message type: " + type);
                    }
                    break;
            }
        } catch (Throwable t) {
            synchronized (statsLock) {
                errors.add("client exception: " + t);
            }
            System.out.println("  [client exception] " + t);
            t.printStackTrace(System.out);
        }
    }

    private void noteState(JsonObject st) {
        if (st == null) {
            return;
        }
        lastState = st;
        int turn = st.has("turn") ? st.get("turn").getAsInt() : -1;
        String step = optString(st, "step", "");
        String active = optString(st, "activePlayerId", "");
        if (turn != lastTurn || !step.equals(lastStep) || !active.equals(lastActive)) {
            attackersSpecialUsed = false;
            lastSelectPrioritySig = "";
            triedPlayableThisPriority.clear();
            if (turn != lastTurn) {
                abandonedThisTurn.clear();
                failedAskKeys.clear();
                askCountThisTurn.clear();
                consecutiveAsks = 0;
                int l0 = -1;
                int l1 = -1;
                if (st.has("players")) {
                    for (JsonElement pe : st.getAsJsonArray("players")) {
                        JsonObject p = pe.getAsJsonObject();
                        if (p.has("controlled") && p.get("controlled").getAsBoolean()) {
                            l0 = p.get("life").getAsInt();
                        } else {
                            l1 = p.get("life").getAsInt();
                        }
                    }
                }
                if (!verbose) {
                    System.out.println("  turn " + turn + " [" + step + "] life " + l0 + " vs " + l1);
                }
            }
            lastTurn = turn;
            lastStep = step;
            lastActive = active;
        }
    }

    private void sendUuid(String qid, String uuid) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "response_uuid");
        r.addProperty("queryId", qid);
        r.addProperty("value", uuid);
        send(BridgeJson.GSON.toJson(r));
    }

    private void sendBool(String qid, boolean value) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "response_boolean");
        r.addProperty("queryId", qid);
        r.addProperty("value", value);
        send(BridgeJson.GSON.toJson(r));
    }

    private void sendString(String qid, String value) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "response_string");
        r.addProperty("queryId", qid);
        r.addProperty("value", value == null ? "" : value);
        send(BridgeJson.GSON.toJson(r));
    }

    private void sendInt(String qid, int value) {
        JsonObject r = new JsonObject();
        r.addProperty("type", "response_integer");
        r.addProperty("queryId", qid);
        r.addProperty("value", value);
        send(BridgeJson.GSON.toJson(r));
    }

    private void handleQuery(JsonObject q) {
        String qid = optString(q, "id", "");
        String queryType = optString(q, "queryType", "");
        lastQueryId = qid;
        totalQueries++;
        String promptKey = queryType + "|" + optString(q, "message", "");
        if (promptKey.equals(loopKey)) {
            loopCount++;
        } else {
            loopKey = promptKey;
            loopCount = 1;
        }
        if (loopCount > 400 || totalQueries > MAX_QUERIES) {
            synchronized (statsLock) {
                errors.add(loopCount > 400
                        ? "prompt loop (" + loopCount + "x " + promptKey + ")"
                        : "query limit exceeded (" + totalQueries + ")");
            }
            gameOver.countDown();
            return;
        }
        if (q.has("state")) {
            noteState(q.getAsJsonObject("state"));
        }
        synchronized (statsLock) {
            queryCounts.merge(queryType, 1, Integer::sum);
        }
        if (!"ASK".equals(queryType)) {
            consecutiveAsks = 0;
        }
        if (verbose) {
            System.out.println("  <- " + qid + " " + queryType + " [" + optString(q, "responseType", "") + "] "
                    + optString(q, "message", "") + (q.has("leftButton") ? " L=" + q.get("leftButton").getAsString() : "")
                    + (q.has("rightButton") ? " R=" + q.get("rightButton").getAsString() : ""));
        }
        switch (queryType) {
            case "ASK": {
                String message = optString(q, "message", "");
                String left = optString(q, "leftButton");
                String right = optString(q, "rightButton");
                String lowMsg = message.toLowerCase(Locale.ROOT);
                String key = message + "|" + (left == null ? "" : left) + "|" + (right == null ? "" : right)
                        + "|" + optString(q, "secondMessage", "");
                lastAskKey = key;
                boolean realChoice = right != null && !right.isEmpty();
                boolean passAnyway = lowMsg.contains("pass anyway");
                int seenThisTurn = askCountThisTurn.merge(key, 1, Integer::sum);
                boolean value;
                if (lowMsg.contains("mulligan")) {
                    value = false; // keep hand (right button)
                } else if (passAnyway) {
                    value = true; // always allow passing with floating mana
                } else if (lowMsg.contains("multikicker")) {
                    value = false; // decline optional extra kicker costs
                } else if (left != null && !left.isEmpty()) {
                    value = true; // left button (usually Yes / OK)
                } else {
                    value = false;
                }
                if (realChoice && !passAnyway && failedAskKeys.contains(key)) {
                    value = false;
                }
                if (realChoice && !passAnyway && seenThisTurn > 6) {
                    value = false;
                }
                consecutiveAsks++;
                if (consecutiveAsks > 12 && realChoice && !passAnyway) {
                    value = !lastAskAnswer;
                }
                lastAskAnswer = value;
                sendBool(qid, value);
                break;
            }
            case "CHOOSE_CHOICE":
                handleChooseChoice(qid, q);
                break;
            case "CHOOSE_ABILITY": {
                String id = firstAbilityId(q);
                if (id != null) {
                    sendUuid(qid, id);
                } else {
                    sendBool(qid, false);
                }
                break;
            }
            case "PICK_ABILITY": {
                String id = firstAbilityId(q);
                if (id != null) {
                    sendUuid(qid, id);
                } else {
                    sendBool(qid, false);
                }
                break;
            }
            case "CHOOSE_MODE": {
                String pick = null;
                if (q.has("modes")) {
                    for (JsonElement me : q.getAsJsonArray("modes")) {
                        JsonObject m = me.getAsJsonObject();
                        String label = optString(m, "label", "");
                        String low = label.toLowerCase(Locale.ROOT);
                        if (!low.equals("cancel") && !low.equals("done") && !low.startsWith("cancel")) {
                            pick = optString(m, "id");
                            break;
                        }
                    }
                    if (pick == null && q.getAsJsonArray("modes").size() > 0) {
                        pick = optString(q.getAsJsonArray("modes").get(0).getAsJsonObject(), "id");
                    }
                }
                if (pick != null) {
                    sendUuid(qid, pick);
                } else {
                    sendBool(qid, false);
                }
                break;
            }
            case "CHOOSE_PILE":
                sendBool(qid, true); // take pile 1
                break;
            case "PICK_TARGET":
                handlePickTarget(qid, q);
                break;
            case "SELECT": {
                String rt = optString(q, "responseType", "");
                if ("attackers".equals(rt)) {
                    List<String> possible = stringList(q.get("possibleAttackers"));
                    String special = optString(q, "specialButton");
                    if (!possible.isEmpty() && special != null && !attackersSpecialUsed) {
                        attackersSpecialUsed = true;
                        sendString(qid, "special");
                    } else {
                        sendBool(qid, true);
                    }
                } else if ("blockers".equals(rt)) {
                    sendBool(qid, false); // no blocks for the scripted human
                } else {
                    handlePrioritySelect(qid, q);
                }
                break;
            }
            case "PLAY_MANA":
                handlePlayMana(qid, q);
                break;
            case "PLAY_X_MANA":
                sendBool(qid, true);
                break;
            case "AMOUNT": {
                int min = q.has("min") ? q.get("min").getAsInt() : 0;
                sendInt(qid, min);
                break;
            }
            case "MULTI_AMOUNT": {
                String answer = optString(q, "defaultAnswer", "");
                if (answer == null || answer.isEmpty()) {
                    List<String> vals = new ArrayList<>();
                    if (q.has("messages")) {
                        for (JsonElement me : q.getAsJsonArray("messages")) {
                            JsonObject m = me.getAsJsonObject();
                            vals.add(String.valueOf(m.has("defaultValue") ? m.get("defaultValue").getAsInt()
                                    : (m.has("min") ? m.get("min").getAsInt() : 0)));
                        }
                    }
                    answer = String.join(" ", vals);
                }
                sendString(qid, answer);
                break;
            }
            case "PERSONAL_MESSAGE":
                break;
            default: {
                synchronized (statsLock) {
                    errors.add("unhandled query type " + queryType);
                }
                break;
            }
        }
    }

    private String firstAbilityId(JsonObject q) {
        if (!q.has("abilities")) {
            return null;
        }
        JsonArray abilities = q.getAsJsonArray("abilities");
        for (JsonElement ae : abilities) {
            String id = optString(ae.getAsJsonObject(), "id");
            if (id != null && !id.isEmpty()) {
                return id;
            }
        }
        return null;
    }

    private void handleChooseChoice(String qid, JsonObject q) {
        List<String> keys = stringList(q.get("choiceKeys"));
        List<String> labels = stringList(q.get("choiceLabels"));
        if (keys.isEmpty()) {
            sendString(qid, "");
            return;
        }
        boolean keyChoice = optBool(q, "keyChoice");
        boolean manaChoice = optBool(q, "manaColorChoice");
        int pick = -1;
        if (manaChoice) {
            // Prefer a color still needed by the cost being paid right now.
            outer:
            for (String need : new ArrayList<>(pendingManaNeeds)) {
                for (int i = 0; i < keys.size(); i++) {
                    String letter = colorLetter(labels.size() > i ? labels.get(i) : keys.get(i));
                    if (need.equals(letter)) {
                        pick = i;
                        pendingManaNeeds.remove(need);
                        break outer;
                    }
                }
            }
            if (pick < 0) {
                for (int i = 0; i < keys.size(); i++) {
                    String letter = colorLetter(labels.size() > i ? labels.get(i) : keys.get(i));
                    if (letter != null && !"C".equals(letter) || "C".equals(letter)) {
                        pick = i;
                        break;
                    }
                }
            }
        } else {
            for (int i = 0; i < labels.size(); i++) {
                String low = labels.get(i).trim().toLowerCase(Locale.ROOT);
                if (!low.equals("cancel") && !low.equals("done") && !low.startsWith("cancel")) {
                    pick = i;
                    break;
                }
            }
        }
        if (pick < 0) {
            pick = 0;
        }
        String value = keys.size() > pick ? keys.get(pick) : labels.get(pick);
        if (!keyChoice && labels.size() > pick && labels.get(pick) != null) {
            // Non-key choices send the exact original choice string.
            value = keys.get(pick);
        }
        sendString(qid, value);
    }

    /**
     * Decides whether a PICK_TARGET prompt should be skipped (false response)
     * instead of choosing a target. XMage sets required=false both for genuine
     * optional targets (single optional targets are formatted "Select up to
     * one ...") and for mandatory spell/ability targets, because the player may
     * cancel the cast/activation before confirming. Treating every
     * required=false single target as optional made the auto client cancel
     * Chaos Warp, Mortify, Momentary Blink, etc. forever.
     */
    static boolean skipPickTarget(boolean required, String message) {
        if (required) {
            return false;
        }
        String msg = message == null ? "" : message;
        Matcher m = Pattern.compile("selected\\s+(\\d+)\\s+of\\s+(\\d+)(?:,\\s*min\\s+(\\d+))?").matcher(msg);
        if (m.find()) {
            int selectedSoFar = Integer.parseInt(m.group(1));
            int minTargets = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
            return minTargets <= 0 || selectedSoFar >= minTargets;
        }
        if (msg.toLowerCase(Locale.ROOT).contains(" up to ")) {
            return true; // "Select up to one ..." optional single target
        }
        return false; // "Select a permanent" etc: mandatory target, choose one
    }

    private void handlePickTarget(String qid, JsonObject q) {
        boolean required = optBool(q, "required");
        String msg = optString(q, "message", "");
        if (skipPickTarget(required, msg)) {
            sendBool(qid, false);
            return;
        }
        Set<String> chosen = new HashSet<>(stringList(q.get("chosenTargets")));
        if (chosen.isEmpty() && q.has("options") && q.get("options").isJsonObject()) {
            chosen.addAll(stringList(q.getAsJsonObject("options").get("chosenTargets")));
        }
        List<String> targets = stringList(q.get("targets"));
        String pick = null;
        for (String t : targets) {
            if (!chosen.contains(t)) {
                pick = t;
                break;
            }
        }
        if (pick == null) {
            // Card/permanent choice events may only list candidates in cards/perms.
            if (q.has("cards")) {
                for (JsonElement ce : q.getAsJsonArray("cards")) {
                    String id = optString(ce.getAsJsonObject(), "id");
                    if (id != null && !chosen.contains(id)) {
                        pick = id;
                        break;
                    }
                }
            }
        }
        if (pick == null && q.has("perms")) {
            for (JsonElement pe : q.getAsJsonArray("perms")) {
                String id = optString(pe.getAsJsonObject(), "id");
                if (id != null && !chosen.contains(id)) {
                    pick = id;
                    break;
                }
            }
        }
        if (pick != null) {
            sendUuid(qid, pick);
        } else {
            sendBool(qid, false);
        }
    }

    static String stateSig(JsonObject st) {
        if (st == null) {
            return "";
        }
        // gameCycle changes on every priority pass even when nothing else
        // moved; keep it out of the "did my action change anything" hash.
        JsonObject copy = st.deepCopy();
        copy.remove("gameCycle");
        // playableObjects abilityIds are fresh UUIDs on every state snapshot
        // even when the game state is identical; keeping them cleared the
        // tried-this-priority set and caused infinite retry loops after a
        // cancelled cast.
        if (copy.has("playableObjects") && copy.get("playableObjects").isJsonObject()) {
            JsonObject playable = copy.getAsJsonObject("playableObjects");
            for (String key : new ArrayList<>(playable.keySet())) {
                if (playable.has(key) && playable.get(key).isJsonObject()) {
                    playable.getAsJsonObject(key).remove("abilityIds");
                }
            }
        }
        return String.valueOf(copy.toString().hashCode());
    }

    private void handlePrioritySelect(String qid, JsonObject q) {
        JsonObject st = q.has("state") ? q.getAsJsonObject("state") : lastState;
        if (st == null) {
            sendBool(qid, false);
            return;
        }
        String sig = stateSig(st);
        if (!sig.equals(lastSelectPrioritySig)) {
            lastSelectPrioritySig = sig;
            triedPlayableThisPriority.clear();
        }
        JsonObject playable = st.has("playableObjects") && st.get("playableObjects").isJsonObject()
                ? st.getAsJsonObject("playableObjects") : new JsonObject();
        // Priority order: play a land from hand, then cast a spell from hand, then command zone.
        String pick = null;
        for (int pass = 0; pass < 3 && pick == null; pass++) {
            for (Map.Entry<String, JsonElement> e : playable.entrySet()) {
                String id = e.getKey();
                if (triedPlayableThisPriority.contains(id) || abandonedThisTurn.contains(id)) {
                    continue;
                }
                JsonObject po = e.getValue().getAsJsonObject();
                String zone = optString(po, "zone", "");
                String kind = optString(po, "kind", "");
                boolean candidate = false;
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
            triedPlayableThisPriority.add(pick);
            triedManaSources.clear();
            lastPriorityPick = pick;
            if (verbose) {
                System.out.println("    priority: play " + pick + " (" + playable.get(pick).getAsJsonObject().get("zone").getAsString() + ")");
            }
            sendUuid(qid, pick);
        } else {
            lastPriorityPick = "";
            sendBool(qid, false); // pass priority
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
            sendBool(qid, false);
            return;
        }
        synchronized (pendingManaNeeds) {
            pendingManaNeeds.clear();
            pendingManaNeeds.addAll(parseCostNeeds(message));
        }
        boolean staged = optBool(q, "manaPaymentStaged");
        if (staged && optBool(q, "manaPaymentReady")) {
            if (verbose) {
                System.out.println("    pay mana: floating pool covers cost, confirm");
            }
            sendBool(qid, true);
            return;
        }
        // Keep tried sources for the whole payment; state signatures change on
        // every tap and must not let the driver retry the same source forever.
        JsonArray sources = st.has("manaSources") && st.get("manaSources").isJsonArray()
                ? st.getAsJsonArray("manaSources") : new JsonArray();
        String bestId = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (JsonElement se : sources) {
            JsonObject src = se.getAsJsonObject();
            String id = optString(src, "id", "");
            if (id.isEmpty() || triedManaSources.contains(id)) {
                continue;
            }
            if (staged && src.has("affordableNow") && !optBool(src, "affordableNow")) {
                continue;
            }
            if (!src.has("abilities") || src.getAsJsonArray("abilities").size() == 0) {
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
            boolean allColors = colors.contains("W") && colors.contains("U") && colors.contains("B")
                    && colors.contains("R") && colors.contains("G");
            if (allColors) {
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
                    score += 15.0; // may still pay generic parts
                }
            } else {
                score += 10.0;
            }
            // Prefer simple lands slightly; never prefer a source with no colors.
            if (src.has("isLand") && src.get("isLand").getAsBoolean()) {
                score += 1.0;
            }
            if (score > bestScore) {
                bestScore = score;
                bestId = id;
            }
        }
        if (bestId != null && triedManaSources.size() < MAX_MANA_TAPS_PER_PAYMENT) {
            triedManaSources.add(bestId);
            if (verbose) {
                System.out.println("    pay mana: tap " + bestId + " for " + pendingManaNeeds);
            }
            sendUuid(qid, bestId);
        } else {
            if (verbose) {
                System.out.println("    pay mana: no usable source left, cancel");
            }
            if (!lastPriorityPick.isEmpty()) {
                abandonedThisTurn.add(lastPriorityPick);
                lastPriorityPick = "";
            }
            if (!lastAskKey.isEmpty()) {
                failedAskKeys.add(lastAskKey);
            }
            sendBool(qid, false);
        }
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        if (verbose) {
            System.out.println("client closed: " + code + " " + reason);
        }
    }

    @Override
    public void onError(Exception ex) {
        synchronized (statsLock) {
            errors.add("socket error: " + ex);
        }
        if (verbose) {
            ex.printStackTrace(System.out);
        }
    }
}
