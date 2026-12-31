package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rules-level invariants for serialized bridge states.
 *
 * <p>This is the Java twin of {@code godot/tests/support/invariants.gd}'s
 * structural/hidden-information checks plus the semantic rules checks added for
 * the rules-quality harness. It runs on every state captured from a real XMage
 * rules scenario so a serialization or zone-tracking regression fails at the
 * exact query where it first appears.</p>
 */
public final class RulesInvariants {

    private static final Set<String> PUBLIC_ZONES = Set.of("battlefield", "graveyard", "exile", "command");
    private static final Set<String> PRIVATE_PLAYER_KEYS = Set.of("hand", "handCards", "library", "deck", "myHand");
    private static final Set<String> PRIVATE_ROOT_KEYS = Set.of("opponentHand", "opponentHands", "hands", "libraries", "decks");
    private static final Set<String> VALID_STEPS = Set.of(
            "UNTAP", "UPKEEP", "DRAW", "PRECOMBAT_MAIN", "BEGIN_COMBAT", "DECLARE_ATTACKERS",
            "DECLARE_BLOCKERS", "FIRST_COMBAT_DAMAGE", "COMBAT_DAMAGE", "END_COMBAT",
            "POSTCOMBAT_MAIN", "END_TURN", "CLEANUP");

    private RulesInvariants() {
    }

    public static List<String> check(JsonObject state, String viewerId) {
        List<String> out = new ArrayList<>();
        if (state == null || state.entrySet().isEmpty()) {
            out.add("state is empty");
            return out;
        }
        for (String errKey : new String[]{"phaseError", "battlefieldError", "combatError", "viewWarning"}) {
            if (state.has(errKey) && !state.get(errKey).getAsString().isEmpty()) {
                out.add("state reported " + errKey + ": " + state.get(errKey).getAsString());
            }
        }

        JsonArray players = array(state, "players");
        if (players == null || players.size() == 0) {
            out.add("players missing or empty");
            players = new JsonArray();
        }
        for (String key : new String[]{"myHand", "stack", "combat"}) {
            if (array(state, key) == null) {
                out.add("root key '" + key + "' is not an array");
            }
        }
        int turn = state.has("turn") && state.get("turn").isJsonPrimitive() ? state.get("turn").getAsInt() : -1;
        if (turn < 0) {
            out.add("turn is negative (" + turn + ")");
        }
        String step = str(state, "step");
        if (!step.isEmpty() && !VALID_STEPS.contains(step)) {
            out.add("unknown step '" + step + "'");
        }

        Map<String, JsonObject> playersById = new HashMap<>();
        Set<String> playerIds = new HashSet<>();
        for (JsonElement pe : players) {
            if (!pe.isJsonObject()) {
                out.add("player entry is not an object");
                continue;
            }
            JsonObject pl = pe.getAsJsonObject();
            String pid = str(pl, "id");
            if (pid.isEmpty()) {
                out.add("player has an empty id");
            } else if (!playerIds.add(pid)) {
                out.add("duplicate player id '" + pid + "'");
            } else {
                playersById.put(pid, pl);
            }
            for (String key : PRIVATE_PLAYER_KEYS) {
                if (pl.has(key)) {
                    out.add("player " + pid + " leaks private key '" + key + "'");
                }
            }
            for (String zk : PUBLIC_ZONES) {
                if (array(pl, zk) == null) {
                    out.add("player " + pid + " key '" + zk + "' is not an array");
                }
            }
            for (String countKey : new String[]{"libraryCount", "handCount"}) {
                if (pl.has(countKey) && pl.get(countKey).isJsonPrimitive()) {
                    if (pl.get(countKey).getAsInt() < 0) {
                        out.add("player " + pid + " " + countKey + " is negative");
                    }
                } else {
                    out.add("player " + pid + " missing " + countKey);
                }
            }
            if (pl.has("life") && pl.get("life").isJsonPrimitive()) {
                // life may be 0 or negative at the moment a game ends; just require an int.
            } else {
                out.add("player " + pid + " missing life total");
            }
            JsonObject pool = obj(pl, "manaPool");
            if (pool != null) {
                for (String color : new String[]{"white", "blue", "black", "red", "green", "colorless"}) {
                    if (pool.has(color) && pool.get(color).getAsInt() < 0) {
                        out.add("player " + pid + " manaPool." + color + " is negative");
                    }
                }
            }
        }
        if (viewerId != null && !viewerId.isEmpty() && !playerIds.contains(viewerId)) {
            out.add("viewer '" + viewerId + "' is not a player in state");
        }
        if (!playerIds.isEmpty()) {
            for (String key : new String[]{"activePlayerId", "priorityPlayerId", "choosingPlayerId"}) {
                String pid = str(state, key);
                if (!pid.isEmpty() && !playerIds.contains(pid)) {
                    out.add(key + " '" + pid + "' is not a player");
                }
            }
        }

        // --- Shared card identity map across all zones ---------------------
        Map<String, List<String>> idToZones = new HashMap<>();
        Map<String, String> battlefieldController = new HashMap<>();
        Map<String, JsonObject> battlefieldCards = new HashMap<>();
        for (Map.Entry<String, JsonObject> e : playersById.entrySet()) {
            String pid = e.getKey();
            JsonObject pl = e.getValue();
            for (String zk : PUBLIC_ZONES) {
                JsonArray zone = array(pl, zk);
                if (zone == null) {
                    continue;
                }
                for (JsonElement ce : zone) {
                    if (!ce.isJsonObject()) {
                        out.add("player " + pid + " " + zk + " has a non-object card");
                        continue;
                    }
                    JsonObject c = ce.getAsJsonObject();
                    String cid = str(c, "id");
                    String cname = str(c, "name");
                    if (cid.isEmpty()) {
                        out.add("player " + pid + " " + zk + " card without an id");
                    }
                    if (cname.isEmpty()) {
                        out.add("player " + pid + " " + zk + " card without a name");
                    }
                    if (!cid.isEmpty()) {
                        idToZones.computeIfAbsent(cid, k -> new ArrayList<>()).add(zk);
                    }
                    if (c.has("isToken") && c.get("isToken").getAsBoolean() && !"battlefield".equals(zk)) {
                        out.add("token card '" + cid + "' (" + cname + ") found in " + zk);
                    }
                    if (c.has("moveReason")) {
                        if (!"graveyard".equals(zk) && !"exile".equals(zk)) {
                            out.add("moveReason found on " + zk + " card '" + cid + "' (" + cname + ")");
                        } else if (!c.get("moveReason").isJsonObject()) {
                            out.add("card '" + cid + "' (" + cname + ") moveReason is not an object");
                        } else {
                            JsonObject mr = c.getAsJsonObject("moveReason");
                            if (str(mr, "kind").isEmpty()) {
                                out.add("card '" + cid + "' (" + cname + ") moveReason missing kind");
                            }
                            if (str(mr, "summary").isEmpty()) {
                                out.add("card '" + cid + "' (" + cname + ") moveReason missing summary");
                            }
                            if (mr.has("sourceName") && str(mr, "sourceName").isEmpty()) {
                                out.add("card '" + cid + "' (" + cname + ") moveReason has empty sourceName");
                            }
                            if (mr.has("turn") && mr.get("turn").getAsInt() < 0) {
                                out.add("card '" + cid + "' (" + cname + ") moveReason has negative turn");
                            }
                        }
                    }
                    if ("battlefield".equals(zk)) {
                        if (!"battlefield".equals(str(c, "zone"))) {
                            out.add("battlefield card '" + cid + "' (" + cname + ") has zone '" + str(c, "zone") + "'");
                        }
                        String ctrl = str(c, "controllerId");
                        if (!pid.equals(ctrl)) {
                            out.add("battlefield card '" + cid + "' (" + cname + ") listed under " + pid + " but controllerId '" + ctrl + "'");
                        }
                        if (!c.has("tapped") || !c.has("summoningSickness")) {
                            out.add("battlefield card '" + cid + "' (" + cname + ") missing tapped/summoningSickness");
                        }
                        if (c.has("damage") && c.get("damage").getAsInt() < 0) {
                            out.add("battlefield card '" + cid + "' (" + cname + ") has negative damage");
                        }
                        if (!cid.isEmpty() && !ctrl.isEmpty()) {
                            battlefieldController.put(cid, ctrl);
                        }
                        if (!cid.isEmpty()) {
                            battlefieldCards.put(cid, c);
                        }
                    } else if ("command".equals(zk)) {
                        if (!c.has("isCommander") || !c.get("isCommander").getAsBoolean()) {
                            out.add("command zone card '" + cid + "' (" + cname + ") missing isCommander");
                        }
                    }
                }
            }
        }
        // Attachment reciprocity and planeswalker loyalty sanity.
        for (Map.Entry<String, JsonObject> e : battlefieldCards.entrySet()) {
            String pid = e.getKey();
            JsonObject c = e.getValue();
            String cname = str(c, "name");
            if (c.has("attachments") && c.get("attachments").isJsonArray()) {
                for (JsonElement ae : c.getAsJsonArray("attachments")) {
                    if (!ae.isJsonPrimitive()) {
                        continue;
                    }
                    String attId = ae.getAsString();
                    if (!battlefieldController.containsKey(attId)) {
                        out.add("battlefield card '" + pid + "' (" + cname + ") attachment '" + attId
                                + "' is not on the battlefield");
                    }
                }
            }
            String attachedTo = str(c, "attachedTo");
            if (!attachedTo.isEmpty()) {
                boolean toPermanent = c.has("attachedToPermanent") && c.get("attachedToPermanent").getAsBoolean();
                if (toPermanent && !battlefieldController.containsKey(attachedTo)
                        && !idToZones.containsKey(attachedTo)) {
                    out.add("battlefield card '" + pid + "' (" + cname + ") attachedToPermanent '" + attachedTo
                            + "' is not on the battlefield or a known card");
                } else if (!toPermanent && !battlefieldController.containsKey(attachedTo)
                        && !playersById.containsKey(attachedTo) && !idToZones.containsKey(attachedTo)) {
                    out.add("battlefield card '" + pid + "' (" + cname + ") attachedTo '" + attachedTo
                            + "' is not on the battlefield, a player or a known card");
                }
            }
            if (c.has("isPlaneswalker") && c.get("isPlaneswalker").getAsBoolean()) {
                String loyalty = str(c, "loyalty");
                if (!loyalty.isEmpty()) {
                    try {
                        if (Integer.parseInt(loyalty) < 0) {
                            out.add("planeswalker '" + pid + "' (" + cname + ") has negative loyalty " + loyalty);
                        }
                    } catch (NumberFormatException ignore) {
                        // Some views expose non-numeric loyalty placeholders; ignore those.
                    }
                }
            }
        }
        JsonArray myHand = array(state, "myHand");
        if (myHand != null) {
            for (JsonElement ce : myHand) {
                if (!ce.isJsonObject()) {
                    out.add("myHand has a non-object card");
                    continue;
                }
                JsonObject c = ce.getAsJsonObject();
                String cid = str(c, "id");
                if (cid.isEmpty()) {
                    out.add("myHand card without an id");
                } else {
                    idToZones.computeIfAbsent(cid, k -> new ArrayList<>()).add("hand");
                }
                if (str(c, "name").isEmpty()) {
                    out.add("myHand card without a name");
                }
                if (!"hand".equals(str(c, "zone"))) {
                    out.add("myHand card '" + cid + "' has zone '" + str(c, "zone") + "'");
                }
                if (c.has("isToken") && c.get("isToken").getAsBoolean()) {
                    out.add("token card '" + cid + "' found in myHand");
                }
            }
        }
        JsonArray stack = array(state, "stack");
        if (stack != null) {
            int topCount = 0;
            Set<String> stackIds = new HashSet<>();
            for (int i = 0; i < stack.size(); i++) {
                JsonElement se = stack.get(i);
                if (!se.isJsonObject()) {
                    continue;
                }
                JsonObject so = se.getAsJsonObject();
                boolean isAbility = so.has("isStackAbility") && so.get("isStackAbility").getAsBoolean();
                String name = str(so, "name");
                if (name.isEmpty() && !isAbility) {
                    out.add("stack object without a name");
                }
                String cid = str(so, "id");
                String stackId = str(so, "stackId");
                if (!stackId.isEmpty()) {
                    stackIds.add(stackId);
                }
                if (!cid.isEmpty()) {
                    stackIds.add(cid);
                    if (!isAbility) {
                        idToZones.computeIfAbsent(cid, k -> new ArrayList<>()).add("stack");
                    }
                }
                String ctrl = str(so, "controllerId");
                if (!ctrl.isEmpty() && !playerIds.contains(ctrl)) {
                    out.add("stack object '" + name + "' controllerId '" + ctrl + "' is not a player");
                }
                if (so.has("isTop") && so.get("isTop").getAsBoolean()) {
                    topCount++;
                }
            }
            if (stack.size() > 0) {
                if (topCount != 1) {
                    out.add("stack has " + topCount + " top objects (want 1)");
                }
                JsonElement last = stack.get(stack.size() - 1);
                if (last.isJsonObject() && !(last.getAsJsonObject().has("isTop") && last.getAsJsonObject().get("isTop").getAsBoolean())) {
                    out.add("last stack object is not marked isTop");
                }
            }
            for (JsonElement se : stack) {
                if (!se.isJsonObject()) {
                    continue;
                }
                JsonObject so = se.getAsJsonObject();
                if (!so.has("targets") || !so.get("targets").isJsonArray()) {
                    continue;
                }
                for (JsonElement te : so.getAsJsonArray("targets")) {
                    if (!te.isJsonPrimitive()) {
                        continue;
                    }
                    String tid = te.getAsString();
                    if (!playerIds.contains(tid) && !battlefieldController.containsKey(tid) && !stackIds.contains(tid)) {
                        out.add("stack object '" + str(so, "name") + "' target '" + tid
                                + "' is not a player, battlefield permanent or stack object");
                    }
                }
            }
        }
        for (Map.Entry<String, List<String>> e : idToZones.entrySet()) {
            if (e.getValue().size() > 1) {
                out.add("card '" + e.getKey() + "' appears in multiple zones: " + e.getValue());
            }
        }

        // --- Hand privacy / count invariants --------------------------------
        String humanId = str(state, "humanPlayerId");
        if (viewerId != null && !viewerId.isEmpty() && !humanId.isEmpty() && !humanId.equals(viewerId)) {
            out.add("humanPlayerId '" + humanId + "' != viewer '" + viewerId + "'");
        }
        for (String key : PRIVATE_ROOT_KEYS) {
            if (state.has(key)) {
                out.add("root leaks private key '" + key + "'");
            }
        }
        JsonObject viewer = viewerId != null ? playersById.get(viewerId) : null;
        if (viewer != null && myHand != null) {
            if (myHand.size() != viewer.get("handCount").getAsInt()) {
                out.add("myHand size " + myHand.size() + " != viewer handCount " + viewer.get("handCount").getAsInt());
            }
        }

        // --- Combat invariants ---------------------------------------------
        JsonArray combat = array(state, "combat");
        if (combat != null) {
            String activeId = str(state, "activePlayerId");
            Set<String> seenAttackers = new HashSet<>();
            for (JsonElement ce : combat) {
                if (!ce.isJsonObject()) {
                    continue;
                }
                JsonObject cg = ce.getAsJsonObject();
                String defenderId = str(cg, "defenderId");
                if (!defenderId.isEmpty() && !playerIds.contains(defenderId) && !battlefieldController.containsKey(defenderId)) {
                    out.add("combat defenderId '" + defenderId + "' is not a player or battlefield permanent");
                }
                JsonArray attackers = array(cg, "attackers");
                JsonArray blockers = array(cg, "blockers");
                if (attackers == null) {
                    out.add("combat group attackers is not an array");
                    attackers = new JsonArray();
                }
                if (blockers == null) {
                    out.add("combat group blockers is not an array");
                    blockers = new JsonArray();
                }
                if (attackers.size() == 0) {
                    // XMage keeps the combat group in GameView for the rest of
                    // the combat phase after its attackers died to state-based
                    // actions; an empty group carries no rule information.
                    continue;
                }
                for (JsonElement ae : attackers) {
                    if (!ae.isJsonObject()) {
                        continue;
                    }
                    String aid = str(ae.getAsJsonObject(), "id");
                    if (!aid.isEmpty() && !seenAttackers.add(aid)) {
                        out.add("attacker '" + aid + "' appears in multiple combat groups");
                    }
                    if (!battlefieldController.containsKey(aid)) {
                        out.add("attacker '" + aid + "' (" + str(ae.getAsJsonObject(), "name") + ") is not on the battlefield");
                    } else if (!activeId.isEmpty() && !activeId.equals(battlefieldController.get(aid))) {
                        out.add("attacker '" + aid + "' is not controlled by active player " + activeId);
                    }
                }
                for (JsonElement be : blockers) {
                    if (!be.isJsonObject()) {
                        continue;
                    }
                    String bid = str(be.getAsJsonObject(), "id");
                    if (!battlefieldController.containsKey(bid)) {
                        out.add("blocker '" + bid + "' (" + str(be.getAsJsonObject(), "name") + ") is not on the battlefield");
                    }
                }
                boolean blocked = cg.has("blocked") && cg.get("blocked").getAsBoolean();
                // A blocked attacker stays blocked even when its blocker dies
                // or leaves before the regular combat damage step (first strike,
                // deathtouch), so blocked=true with an empty blockers array is
                // legal. A listed blocker must always mean the group is blocked.
                if (!blocked && blockers.size() > 0) {
                    out.add("combat group has blockers but is not marked blocked");
                }
            }
        }

        // --- playableObjects contract --------------------------------------
        JsonObject playable = obj(state, "playableObjects");
        if (playable != null) {
            for (Map.Entry<String, JsonElement> e : playable.entrySet()) {
                String cid = e.getKey();
                if (!e.getValue().isJsonObject()) {
                    out.add("playableObject '" + cid + "' is not an object");
                    continue;
                }
                JsonObject po = e.getValue().getAsJsonObject();
                String zone = str(po, "zone");
                String kind = str(po, "kind");
                if (zone.isEmpty() || "unknown".equals(zone)) {
                    out.add("playableObject '" + cid + "' has unknown zone");
                }
                if (kind.isEmpty()) {
                    out.add("playableObject '" + cid + "' missing kind");
                }
                if (!po.has("abilityNames") || !po.get("abilityNames").isJsonArray()) {
                    out.add("playableObject '" + cid + "' missing abilityNames");
                }
                if (!po.has("abilityIds") || !po.get("abilityIds").isJsonArray()) {
                    out.add("playableObject '" + cid + "' missing abilityIds");
                }
                String zoneOwnerId = str(po, "zoneOwnerId");
                if ("exile".equals(zone) || "graveyard".equals(zone)) {
                    if (zoneOwnerId.isEmpty()) {
                        out.add("playableObject '" + cid + "' in " + zone + " missing zoneOwnerId");
                    } else {
                        JsonObject owner = playersById.get(zoneOwnerId);
                        if (owner == null) {
                            out.add("playableObject '" + cid + "' zoneOwnerId '" + zoneOwnerId + "' is not a player");
                        } else if (!zoneContains(array(owner, zone), cid)) {
                            out.add("playableObject '" + cid + "' in " + zone + " not found in owner '" + zoneOwnerId + "' " + zone);
                        }
                    }
                } else if ("hand".equals(zone)) {
                    if (!zoneContains(myHand, cid)) {
                        out.add("playableObject '" + cid + "' in hand not found in viewer myHand");
                    }
                    if (!zoneOwnerId.isEmpty() && viewerId != null && !zoneOwnerId.equals(viewerId)) {
                        out.add("playableObject '" + cid + "' hand owner '" + zoneOwnerId + "' != viewer '" + viewerId + "'");
                    }
                } else if ("battlefield".equals(zone)) {
                    if (!battlefieldController.containsKey(cid)) {
                        out.add("playableObject '" + cid + "' marked battlefield but not on any battlefield");
                    } else if (viewerId != null && !viewerId.equals(battlefieldController.get(cid))) {
                        out.add("playableObject '" + cid + "' battlefield permanent not controlled by viewer");
                    }
                } else if ("stack".equals(zone)) {
                    if (stack == null || !stackContains(stack, cid)) {
                        out.add("playableObject '" + cid + "' marked stack but not on the stack");
                    }
                } else if ("command".equals(zone)) {
                    JsonObject owner = playersById.get(zoneOwnerId);
                    if (owner == null || !zoneContains(array(owner, "command"), cid)) {
                        out.add("playableObject '" + cid + "' marked command but not in owner command zone");
                    }
                }
            }
        }

        // --- face-down privacy ----------------------------------------------
        boolean spectatorView = (state.has("spectatorView") && state.get("spectatorView").isJsonPrimitive()
                && state.get("spectatorView").getAsBoolean());
        for (Map.Entry<String, JsonObject> e : playersById.entrySet()) {
            String pid = e.getKey();
            JsonObject pl = e.getValue();
            for (String zk : PUBLIC_ZONES) {
                JsonArray zone = array(pl, zk);
                if (zone == null) {
                    continue;
                }
                for (JsonElement ce : zone) {
                    if (ce.isJsonObject()) {
                        checkFaceDown(ce.getAsJsonObject(), viewerId, spectatorView, out,
                                pid + "/" + zk);
                    }
                }
            }
        }
        JsonArray stackForFd = array(state, "stack");
        if (stackForFd != null) {
            for (JsonElement se : stackForFd) {
                if (!se.isJsonObject()) {
                    continue;
                }
                JsonObject so = se.getAsJsonObject();
                checkFaceDown(so, viewerId, spectatorView, out, "stack");
                JsonObject sc = obj(so, "sourceCard");
                if (sc != null) {
                    checkFaceDown(sc, viewerId, spectatorView, out, "stack.sourceCard");
                }
            }
        }
        JsonArray combatForFd = array(state, "combat");
        if (combatForFd != null) {
            for (JsonElement cge : combatForFd) {
                if (!cge.isJsonObject()) {
                    continue;
                }
                JsonObject cg = cge.getAsJsonObject();
                for (String key : new String[]{"attackers", "blockers"}) {
                    JsonArray arr = array(cg, key);
                    if (arr == null) {
                        continue;
                    }
                    for (JsonElement ce : arr) {
                        if (ce.isJsonObject()) {
                            checkFaceDown(ce.getAsJsonObject(), viewerId, spectatorView, out, "combat." + key);
                        }
                    }
                }
            }
        }

        // --- manaSources contract ------------------------------------------
        if (state.has("manaSources")) {
            if (array(state, "manaSources") == null) {
                out.add("manaSources is not an array");
            } else {
                for (JsonElement se : array(state, "manaSources")) {
                    if (!se.isJsonObject()) {
                        out.add("manaSources entry is not an object");
                        continue;
                    }
                    JsonObject src = se.getAsJsonObject();
                    String sid = str(src, "id");
                    if (sid.isEmpty()) {
                        out.add("manaSources entry missing id");
                    } else if (!battlefieldController.containsKey(sid)) {
                        out.add("manaSource '" + sid + "' is not on the battlefield");
                    }
                    if (!src.has("abilities") || !src.get("abilities").isJsonArray()) {
                        out.add("manaSource '" + sid + "' missing abilities array");
                    }
                    if (src.has("manaError")) {
                        out.add("manaSource '" + sid + "' reported manaError: " + str(src, "manaError"));
                    }
                }
            }
        }
        return out;
    }

    private static void checkFaceDown(JsonObject c, String viewerId, boolean spectator, List<String> out,
                                      String where) {
        if (c == null || !(c.has("isFaceDown") && c.get("isFaceDown").isJsonPrimitive()
                && c.get("isFaceDown").getAsBoolean())) {
            return;
        }
        String cid = str(c, "id");
        String ctrl = str(c, "controllerId");
        boolean hidden = c.has("faceDownHidden") && c.get("faceDownHidden").isJsonPrimitive()
                && c.get("faceDownHidden").getAsBoolean();
        String viewer = viewerId == null ? "" : viewerId;
        boolean known = !spectator && !viewer.isEmpty() && (ctrl.isEmpty() || ctrl.equals(viewer));
        if (known) {
            return;
        }
        if (!hidden) {
            out.add("face-down card '" + cid + "' (" + where + ") is not redacted for viewer '" + viewer + "'");
        }
        String name = str(c, "name");
        if (!"Face-down creature".equals(name) && !"Face-down card".equals(name)) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks name '" + name + "'");
        }
        String typeLine = str(c, "typeLine");
        if (!"Creature".equals(typeLine) && !"Card".equals(typeLine)) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks typeLine '" + typeLine + "'");
        }
        if (!str(c, "manaCost").isEmpty()
                || (c.has("manaValue") && c.get("manaValue").isJsonPrimitive() && c.get("manaValue").getAsInt() != 0)) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks mana cost");
        }
        String colorText = str(c, "colorText");
        if (!"Colorless".equals(colorText)) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks color '" + colorText + "'");
        }
        if (!str(c, "setCode").isEmpty() || !str(c, "cardNumber").isEmpty()) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks set/number");
        }
        JsonArray rules = array(c, "rules");
        if (!str(c, "rulesText").isEmpty() || (rules != null && rules.size() > 0)) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks rules text");
        }
        if (c.has("classLevel") || c.has("sagaChapters")) {
            out.add("face-down card '" + cid + "' (" + where + ") leaks level metadata");
        }
        for (String flag : new String[]{"isLand", "isArtifact", "isEnchantment", "isInstant", "isSorcery",
                "isPlaneswalker", "isBattle"}) {
            if (c.has(flag) && c.get(flag).isJsonPrimitive() && c.get(flag).getAsBoolean()) {
                out.add("face-down card '" + cid + "' (" + where + ") leaks " + flag);
            }
        }
    }

    private static JsonArray array(JsonObject o, String key) {
        if (o == null) {
            return null;
        }
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
    }

    private static JsonObject obj(JsonObject o, String key) {
        if (o == null) {
            return null;
        }
        JsonElement e = o.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    public static String str(JsonObject o, String key) {
        if (o == null) {
            return "";
        }
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) {
            return "";
        }
        return e.getAsString();
    }

    private static boolean zoneContains(JsonArray zone, String id) {
        if (zone == null || id == null) {
            return false;
        }
        for (JsonElement e : zone) {
            if (e.isJsonObject() && id.equals(str(e.getAsJsonObject(), "id"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean stackContains(JsonArray stack, String id) {
        if (stack == null || id == null) {
            return false;
        }
        for (JsonElement e : stack) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject so = e.getAsJsonObject();
            if (id.equals(str(so, "id")) || id.equals(str(so, "stackId"))) {
                return true;
            }
        }
        return false;
    }
}
