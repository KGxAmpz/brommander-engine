package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mage.choices.ChoiceImpl;
import mage.game.events.PlayerQueryEvent;
import mage.util.MultiAmountMessage;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure contract tests for the query/state JSON shapes the Godot client and
 * rules harness depend on. No game/XMage server is required.
 *
 * <p>Run from {@code bridge/}:</p>
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.RulesContractTest
 * </pre>
 */
public final class RulesContractTest {

    private static int checks = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();

    private RulesContractTest() {
    }

    public static void main(String[] args) {
        System.out.println("== RULES CONTRACT TEST ==");
        testCleanAndOptions();
        testAskQuery();
        testSelectQueries();
        testManaAndAmountQueries();
        testChoiceAndModeQueries();
        testStackJsonHelpers();
        testViewerHandNormalization();
        testFaceDownPrivacy();
        testProliferateSelectionMode();
        testResolveProgressAndBridgeSettings();
        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        for (String f : failures) {
            System.out.println("  FAIL: " + f);
        }
        if (failed > 0) {
            System.out.println("RULES CONTRACT TEST FAILED");
            System.exit(1);
        }
        System.out.println("RULES CONTRACT TEST PASSED");
        System.exit(0);
    }

    private static void testCleanAndOptions() {
        System.out.println("[clean/options]");
        check("Bold\nline & more".equals(BridgeJson.clean("<b>Bold</b><br>line &amp; more")), "clean strips tags and entities");
        check("A\nB".equals(BridgeJson.clean("  A\t \n  B  ")), "clean collapses whitespace but keeps line structure");
        check("".equals(BridgeJson.clean(null)), "clean(null) is empty");
        Map<String, Serializable> opts = new LinkedHashMap<>();
        opts.put("a", "text");
        opts.put("n", 4);
        opts.put("flag", true);
        UUID id = UUID.randomUUID();
        opts.put("id", id);
        JsonObject json = BridgeJson.optionsToJson(opts);
        check("text".equals(RulesInvariants.str(json, "a")), "option string preserved");
        check(json.has("n") && json.get("n").getAsInt() == 4, "option int preserved");
        check(json.has("flag") && json.get("flag").getAsBoolean(), "option boolean preserved");
        check(id.toString().equals(RulesInvariants.str(json, "id")), "option UUID stringified");
        check(BridgeJson.optionsToJson(null).entrySet().isEmpty(), "null options -> empty object");
    }

    private static void testAskQuery() {
        System.out.println("[ASK]");
        UUID pid = UUID.randomUUID();
        Map<String, Serializable> opts = new LinkedHashMap<>();
        opts.put("UI.left.btn.text", "Mulligan");
        opts.put("UI.right.btn.text", "Keep");
        PlayerQueryEvent ev = PlayerQueryEvent.askEvent(pid, "<b>Mulligan</b> down to 6?", null, opts);
        JsonObject q = QueryMapper.query(ev, null, pid, "q7");
        check("query".equals(RulesInvariants.str(q, "type")), "ASK type=query");
        check("q7".equals(RulesInvariants.str(q, "id")), "ASK id preserved");
        check("ASK".equals(RulesInvariants.str(q, "queryType")), "ASK queryType");
        check(pid.toString().equals(RulesInvariants.str(q, "playerId")), "ASK playerId");
        check("Mulligan down to 6?".equals(RulesInvariants.str(q, "message")), "ASK message cleaned");
        check("boolean".equals(RulesInvariants.str(q, "responseType")), "ASK responseType boolean");
        check(q.has("required") && q.get("required").getAsBoolean(), "ASK required=true");
        check("Mulligan".equals(RulesInvariants.str(q, "leftButton")), "ASK leftButton from UI.left.btn.text");
        check("Keep".equals(RulesInvariants.str(q, "rightButton")), "ASK rightButton from UI.right.btn.text");
        check(q.has("options") && q.get("options").isJsonObject()
                && "Mulligan".equals(RulesInvariants.str(q.getAsJsonObject("options"), "UI.left.btn.text")),
                "ASK options preserved");
    }

    private static void testSelectQueries() {
        System.out.println("[SELECT]");
        UUID pid = UUID.randomUUID();
        JsonObject priority = QueryMapper.query(PlayerQueryEvent.selectEvent(pid, "Play spells and abilities"),
                null, pid, "q1");
        check("SELECT".equals(RulesInvariants.str(priority, "queryType")), "SELECT queryType");
        check("priority".equals(RulesInvariants.str(priority, "responseType")), "plain SELECT -> priority response");
        check(priority.has("required") && !priority.get("required").getAsBoolean(), "priority SELECT required=false");

        UUID a1 = UUID.randomUUID();
        UUID a2 = UUID.randomUUID();
        Map<String, Serializable> atkOpts = new LinkedHashMap<>();
        atkOpts.put("possibleAttackers", new ArrayList<>(Arrays.asList(a1, a2)));
        atkOpts.put("specialButton", "All attack");
        JsonObject atk = QueryMapper.query(
                PlayerQueryEvent.selectEvent(pid, "Select attackers", atkOpts), null, pid, "q2");
        check("attackers".equals(RulesInvariants.str(atk, "responseType")), "attackers SELECT -> attackers response");
        check(atk.has("possibleAttackers") && atk.get("possibleAttackers").isJsonArray()
                && atk.getAsJsonArray("possibleAttackers").size() == 2, "possibleAttackers preserved");
        check("All attack".equals(RulesInvariants.str(atk, "specialButton")), "specialButton hint preserved");

        UUID b1 = UUID.randomUUID();
        Map<String, Serializable> blkOpts = new LinkedHashMap<>();
        blkOpts.put("possibleBlockers", new ArrayList<>(Arrays.asList(b1)));
        JsonObject blk = QueryMapper.query(
                PlayerQueryEvent.selectEvent(pid, "Select blockers", blkOpts), null, pid, "q3");
        check("blockers".equals(RulesInvariants.str(blk, "responseType")), "blockers SELECT -> blockers response");
        check(blk.has("possibleBlockers") && blk.getAsJsonArray("possibleBlockers").size() == 1,
                "possibleBlockers preserved");
    }

    private static void testManaAndAmountQueries() {
        System.out.println("[mana/amount]");
        UUID pid = UUID.randomUUID();
        JsonObject mana = QueryMapper.query(PlayerQueryEvent.playManaEvent(pid, "Pay {1}{R}", null),
                null, pid, "q1");
        check("PLAY_MANA".equals(RulesInvariants.str(mana, "queryType")), "PLAY_MANA queryType");
        check("uuid|boolean|string|mana".equals(RulesInvariants.str(mana, "responseType")),
                "PLAY_MANA responseType contract");
        check(mana.has("required") && mana.get("required").getAsBoolean(), "PLAY_MANA required");
        Map<String, Serializable> stagedOpts = new LinkedHashMap<>();
        stagedOpts.put("manaPaymentStaged", true);
        stagedOpts.put("manaPaymentReady", true);
        JsonObject stagedMana = QueryMapper.query(PlayerQueryEvent.playManaEvent(pid, "Pay {1}{R}", stagedOpts),
                null, pid, "q1s");
        check(stagedMana.has("manaPaymentStaged") && stagedMana.get("manaPaymentStaged").getAsBoolean(),
                "PLAY_MANA staged flag serialized");
        check(stagedMana.has("manaPaymentReady") && stagedMana.get("manaPaymentReady").getAsBoolean(),
                "PLAY_MANA ready flag serialized");
        Map<String, Serializable> notReadyOpts = new LinkedHashMap<>();
        notReadyOpts.put("manaPaymentStaged", true);
        notReadyOpts.put("manaPaymentReady", false);
        JsonObject notReadyMana = QueryMapper.query(PlayerQueryEvent.playManaEvent(pid, "Pay {1}{R}", notReadyOpts),
                null, pid, "q1n");
        check(notReadyMana.has("manaPaymentReady") && !notReadyMana.get("manaPaymentReady").getAsBoolean(),
                "PLAY_MANA ready=false serialized when the pool cannot pay");

        JsonObject xmana = QueryMapper.query(PlayerQueryEvent.playXManaEvent(pid, "Choose X"), null, pid, "q2");
        check("boolean".equals(RulesInvariants.str(xmana, "responseType")), "PLAY_X_MANA responseType boolean");

        JsonObject amount = QueryMapper.query(PlayerQueryEvent.amountEvent(pid, "Choose a number", 2, 5), null, pid, "q3");
        check("integer".equals(RulesInvariants.str(amount, "responseType")), "AMOUNT responseType integer");
        check(amount.has("min") && amount.get("min").getAsInt() == 2, "AMOUNT min");
        check(amount.has("max") && amount.get("max").getAsInt() == 5, "AMOUNT max");

        List<MultiAmountMessage> msgs = new ArrayList<>();
        msgs.add(new MultiAmountMessage("First", 0, 2, 1));
        msgs.add(new MultiAmountMessage("Second", 1, 3, 1));
        JsonObject multi = QueryMapper.query(
                PlayerQueryEvent.multiAmountEvent(pid, msgs, 2, 4, null), null, pid, "q4");
        check("MULTI_AMOUNT".equals(RulesInvariants.str(multi, "queryType")), "MULTI_AMOUNT queryType");
        check("string".equals(RulesInvariants.str(multi, "responseType")), "MULTI_AMOUNT responseType string");
        check(multi.has("messages") && multi.getAsJsonArray("messages").size() == 2, "MULTI_AMOUNT messages serialized");
        check(multi.has("defaults") && multi.getAsJsonArray("defaults").size() == 2, "MULTI_AMOUNT defaults serialized");
        String defaultAnswer = RulesInvariants.str(multi, "defaultAnswer");
        check(!defaultAnswer.isEmpty() && defaultAnswer.split(" ").length == 2,
                "MULTI_AMOUNT defaultAnswer has one number per entry (" + defaultAnswer + ")");

        JsonObject personal = QueryMapper.query(PlayerQueryEvent.informPersonal(pid, "Secret"), null, pid, "q5");
        check("PERSONAL_MESSAGE".equals(RulesInvariants.str(personal, "queryType")), "PERSONAL_MESSAGE queryType");
        check("none".equals(RulesInvariants.str(personal, "responseType")), "PERSONAL_MESSAGE responseType none");
    }

    private static void testViewerHandNormalization() {
        System.out.println("[state hand consistency]");
        UUID viewer = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        JsonObject root = new JsonObject();
        JsonArray players = new JsonArray();
        JsonObject v = new JsonObject();
        v.addProperty("id", viewer.toString());
        v.addProperty("handCount", 8);
        players.add(v);
        JsonObject o = new JsonObject();
        o.addProperty("id", other.toString());
        o.addProperty("handCount", 5);
        players.add(o);
        root.add("players", players);
        JsonArray hand = new JsonArray();
        for (int i = 0; i < 7; i++) {
            JsonObject c = new JsonObject();
            c.addProperty("id", "c" + i);
            hand.add(c);
        }
        root.add("myHand", hand);
        BridgeJson.normalizeViewerHandCount(root, viewer);
        check(v.get("handCount").getAsInt() == 7, "viewer handCount normalized to myHand size");
        check(o.get("handCount").getAsInt() == 5, "other player's handCount left unchanged");
        BridgeJson.normalizeViewerHandCount(null, viewer);
        BridgeJson.normalizeViewerHandCount(root, null);
        check(true, "null normalization arguments are ignored safely");
    }

    private static void testChoiceAndModeQueries() {
        System.out.println("[choice/mode]");
        UUID pid = UUID.randomUUID();
        ChoiceImpl key = new ChoiceImpl(true);
        key.setMessage("Choose a color");
        Map<String, String> keyChoices = new LinkedHashMap<>();
        keyChoices.put("W", "White");
        keyChoices.put("U", "Blue");
        key.setKeyChoices(keyChoices);
        key.setSpecial(true, false, "Pay 2 life", "Special hint");
        JsonObject keyJson = QueryMapper.query(PlayerQueryEvent.chooseChoiceEvent(pid, key), null, pid, "q1");
        check("CHOOSE_CHOICE".equals(RulesInvariants.str(keyJson, "queryType")), "CHOOSE_CHOICE queryType");
        check("string".equals(RulesInvariants.str(keyJson, "responseType")), "CHOOSE_CHOICE responseType string");
        check("Choose a color".equals(RulesInvariants.str(keyJson, "message")), "CHOOSE_CHOICE message");
        check(keyJson.has("choiceKeys") && keyJson.getAsJsonArray("choiceKeys").size() == 2, "choiceKeys serialized");
        check(keyJson.has("choiceLabels") && keyJson.getAsJsonArray("choiceLabels").size() == 2, "choiceLabels serialized");
        check(keyJson.has("keyChoice") && keyJson.get("keyChoice").getAsBoolean(), "keyChoice flag true");
        check(keyJson.has("required") && keyJson.get("required").getAsBoolean(), "required flag true");
        check(keyJson.has("specialEnabled") && keyJson.get("specialEnabled").getAsBoolean(), "specialEnabled flag");
        check("Pay 2 life".equals(RulesInvariants.str(keyJson, "specialText")), "specialText serialized");

        ChoiceImpl normal = new ChoiceImpl(false);
        normal.setMessage("Pick a card");
        Set<String> choices = new LinkedHashSet<>(Arrays.asList("Lightning Bolt", "Counterspell"));
        normal.setChoices(choices);
        JsonObject normalJson = QueryMapper.query(PlayerQueryEvent.chooseChoiceEvent(pid, normal), null, pid, "q2");
        check(normalJson.has("keyChoice") && !normalJson.get("keyChoice").getAsBoolean(), "non-key choice keyChoice=false");
        check(normalJson.has("required") && !normalJson.get("required").getAsBoolean(), "non-required choice required=false");
        check(normalJson.getAsJsonArray("choiceKeys").size() == 2, "non-key choices serialized as keys");

        Map<UUID, String> modes = new LinkedHashMap<>();
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();
        modes.put(m1, "Deal 3 damage");
        modes.put(m2, "Destroy target artifact");
        JsonObject modeJson = QueryMapper.query(
                PlayerQueryEvent.chooseModeEvent(pid, "Choose a mode", modes), null, pid, "q3");
        check("CHOOSE_MODE".equals(RulesInvariants.str(modeJson, "queryType")), "CHOOSE_MODE queryType");
        check("uuid".equals(RulesInvariants.str(modeJson, "responseType")), "CHOOSE_MODE responseType uuid");
        JsonArray modeArr = modeJson.getAsJsonArray("modes");
        check(modeArr.size() == 2, "modes array size");
        check(m1.toString().equals(RulesInvariants.str(modeArr.get(0).getAsJsonObject(), "id")), "mode id serialized");
        check("Deal 3 damage".equals(RulesInvariants.str(modeArr.get(0).getAsJsonObject(), "label")), "mode label serialized");
    }

    private static void testStackJsonHelpers() {
        System.out.println("[stack/json helpers]");
        UUID viewTop = UUID.randomUUID();
        UUID viewBottom = UUID.randomUUID();
        Map<UUID, String> topFirst = new LinkedHashMap<>();
        topFirst.put(viewTop, "Top spell");
        topFirst.put(viewBottom, "Bottom spell");
        List<Map.Entry<UUID, String>> ordered = BridgeJson.stackEntriesBottomToTop(topFirst);
        check(ordered.size() == 2, "stack helper keeps both entries");
        check(ordered.get(0).getKey().equals(viewBottom), "stack helper puts GameView-last entry first (bottom)");
        check(ordered.get(1).getKey().equals(viewTop), "stack helper leaves GameView-first entry last (top)");

        // The bridge contract is bottom -> top with the last entry marked isTop.
        // BridgeJson serializes that shape; verify the rule invariant that enforces it.
        JsonObject badOrder = new JsonObject();
        badOrder.addProperty("turn", 1);
        JsonArray players = new JsonArray();
        JsonObject p1 = new JsonObject();
        p1.addProperty("id", "p1");
        p1.addProperty("name", "P1");
        p1.addProperty("libraryCount", 10);
        p1.addProperty("handCount", 0);
        p1.addProperty("life", 40);
        for (String z : new String[]{"battlefield", "graveyard", "exile", "command"}) {
            p1.add(z, new JsonArray());
        }
        players.add(p1);
        badOrder.add("players", players);
        badOrder.add("myHand", new JsonArray());
        badOrder.add("combat", new JsonArray());
        JsonObject top = new JsonObject();
        top.addProperty("id", "s1");
        top.addProperty("name", "Spell");
        top.addProperty("isTop", true);
        JsonObject bottom = new JsonObject();
        bottom.addProperty("id", "s2");
        bottom.addProperty("name", "Spell 2");
        bottom.addProperty("isTop", false);
        JsonArray stack = new JsonArray();
        stack.add(top);
        stack.add(bottom);
        badOrder.add("stack", stack);
        List<String> issues = RulesInvariants.check(badOrder, "p1");
        boolean flagged = false;
        for (String i : issues) {
            if (i.contains("last stack object is not marked isTop")) {
                flagged = true;
            }
        }
        check(flagged, "invariant flags a stack whose last object is not isTop");
    }

    private static void testFaceDownPrivacy() {
        System.out.println("[face-down privacy]");
        JsonObject raw = new JsonObject();
        raw.addProperty("id", "fd-1");
        raw.addProperty("name", "Secret Creature");
        raw.addProperty("displayName", "Secret Creature");
        raw.addProperty("manaCost", "{2}{U}");
        raw.addProperty("manaValue", 3);
        raw.addProperty("typeLine", "Creature - Merfolk Wizard");
        raw.addProperty("colorText", "Blue");
        raw.addProperty("power", "2");
        raw.addProperty("toughness", "2");
        raw.addProperty("isCreature", true);
        raw.addProperty("isLand", false);
        raw.addProperty("isArtifact", false);
        raw.addProperty("isEnchantment", false);
        raw.addProperty("isInstant", false);
        raw.addProperty("isSorcery", false);
        raw.addProperty("isPlaneswalker", false);
        raw.addProperty("isBattle", false);
        raw.addProperty("isToken", false);
        raw.addProperty("isTransformed", false);
        raw.addProperty("isFaceDown", true);
        raw.addProperty("setCode", "TST");
        raw.addProperty("cardNumber", "42");
        raw.addProperty("rulesText", "Flying");
        JsonArray rules = new JsonArray();
        rules.add("Flying");
        raw.add("rules", rules);
        raw.addProperty("classLevel", 2);
        raw.addProperty("sagaChapters", 3);
        JsonArray targets = new JsonArray();
        targets.add("t1");
        raw.add("targets", targets);

        UUID controller = UUID.randomUUID();
        UUID viewer = UUID.randomUUID();
        JsonObject own = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(own, true, controller.toString(), controller, viewer, false);
        check("Secret Creature".equals(RulesInvariants.str(own, "name")), "controller keeps face-down real name");
        check(own.has("faceDownHidden") && !own.get("faceDownHidden").getAsBoolean(),
                "controller faceDownHidden=false");
        check("Flying".equals(RulesInvariants.str(own, "rulesText")), "controller keeps rules text");

        JsonObject hidden = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(hidden, true, viewer.toString(), controller, viewer, false);
        check(BridgeJson.FACE_DOWN_CREATURE_NAME.equals(RulesInvariants.str(hidden, "name")),
                "non-controller sees generic face-down creature name");
        check(BridgeJson.FACE_DOWN_CREATURE_NAME.equals(RulesInvariants.str(hidden, "displayName")),
                "non-controller displayName is generic");
        check(hidden.has("faceDownHidden") && hidden.get("faceDownHidden").getAsBoolean(),
                "non-controller faceDownHidden=true");
        check("".equals(RulesInvariants.str(hidden, "manaCost")) && hidden.get("manaValue").getAsInt() == 0,
                "non-controller mana cost hidden");
        check("Creature".equals(RulesInvariants.str(hidden, "typeLine")),
                "non-controller type line is only Creature");
        check("Colorless".equals(RulesInvariants.str(hidden, "colorText")), "non-controller color is Colorless");
        check("2".equals(RulesInvariants.str(hidden, "power")) && "2".equals(RulesInvariants.str(hidden, "toughness")),
                "non-controller keeps public 2/2 face-down P/T");
        check("".equals(RulesInvariants.str(hidden, "setCode"))
                        && "".equals(RulesInvariants.str(hidden, "cardNumber")),
                "non-controller set/number hidden");
        check(!hidden.has("rules") && !hidden.has("rulesText"), "non-controller rules removed");
        check(!hidden.has("classLevel") && !hidden.has("sagaChapters"), "non-controller level metadata removed");
        check(!hidden.has("targets"), "non-controller targets removed");
        String hiddenJson = hidden.toString();
        check(!hiddenJson.contains("Secret") && !hiddenJson.contains("Merfolk") && !hiddenJson.contains("Flying"),
                "redacted face-down JSON contains no identity strings");

        JsonObject spectator = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(spectator, true, "", controller, viewer, false);
        check(boolTrue(spectator, "faceDownHidden"), "spectator (no viewer) is redacted");
        JsonObject forced = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(forced, true, controller.toString(), controller, viewer, true);
        check(boolTrue(forced, "faceDownHidden"), "forceHidden redacts even for the controller");

        // Hidden-zone cards (exile): the owner sees them, and a player with a
        // "you may look at it" effect (Gonti, Praetor's Grasp) sees them too;
        // every other seat, spectators and forceHidden stay redacted.
        UUID ownerId = UUID.randomUUID();
        UUID exiler = UUID.randomUUID();
        JsonObject ownerView = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(ownerView, true, ownerId.toString(), null, ownerId, false, false);
        check("Secret Creature".equals(RulesInvariants.str(ownerView, "name"))
                        && !boolTrue(ownerView, "faceDownHidden"),
                "owner sees own face-down card in a hidden zone");
        JsonObject looked = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(looked, true, exiler.toString(), null, ownerId, false, true);
        check("Secret Creature".equals(RulesInvariants.str(looked, "name"))
                        && !boolTrue(looked, "faceDownHidden"),
                "exiler with look permission keeps the face-down card's real face");
        JsonObject noLook = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(noLook, true, exiler.toString(), null, ownerId, false, false);
        check(BridgeJson.FACE_DOWN_CREATURE_NAME.equals(RulesInvariants.str(noLook, "name"))
                        && boolTrue(noLook, "faceDownHidden"),
                "non-owner without look permission is redacted");
        JsonObject lookedForced = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(lookedForced, true, exiler.toString(), null, ownerId, true, true);
        check(boolTrue(lookedForced, "faceDownHidden"), "forceHidden redacts even with look permission");
        JsonObject stackLook = raw.deepCopy();
        BridgeJson.applyFaceDownPrivacy(stackLook, true, exiler.toString(), controller, ownerId, false, true);
        check(BridgeJson.FACE_DOWN_CREATURE_NAME.equals(RulesInvariants.str(stackLook, "name"))
                        && boolTrue(stackLook, "faceDownHidden"),
                "controller-owned zone stays controller-only even with look permission");

        JsonObject nonCreature = raw.deepCopy();
        nonCreature.addProperty("isCreature", false);
        BridgeJson.redactFaceDown(nonCreature);
        check(BridgeJson.FACE_DOWN_CARD_NAME.equals(RulesInvariants.str(nonCreature, "name")),
                "non-creature face-down card gets card name");
        check("".equals(RulesInvariants.str(nonCreature, "power"))
                        && "".equals(RulesInvariants.str(nonCreature, "toughness")),
                "non-creature face-down P/T cleared");

        // Nested spectator snapshot: every face-down object and sourceName is redacted.
        JsonObject state = new JsonObject();
        JsonArray players = new JsonArray();
        JsonObject p = new JsonObject();
        JsonArray bf = new JsonArray();
        JsonObject nested = raw.deepCopy();
        nested.addProperty("faceDownHidden", false);
        bf.add(nested);
        p.add("battlefield", bf);
        players.add(p);
        state.add("players", players);
        JsonArray stack = new JsonArray();
        JsonObject top = new JsonObject();
        top.addProperty("isFaceDown", true);
        top.addProperty("name", "Secret Spell");
        JsonObject src = new JsonObject();
        src.addProperty("isFaceDown", true);
        src.addProperty("name", "Secret Source");
        top.add("sourceCard", src);
        top.addProperty("sourceName", "Secret Source");
        stack.add(top);
        state.add("stack", stack);
        BridgeJson.redactAllFaceDown(state);
        String nestedJson = state.toString();
        check(!nestedJson.contains("Secret") && !nestedJson.contains("Merfolk"),
                "recursive spectator redaction removes all face-down identity");
        check(boolTrue(nested, "faceDownHidden") && boolTrue(src, "faceDownHidden"),
                "recursive spectator redaction marks nested face-down objects");
        check(!top.has("sourceName") || !RulesInvariants.str(top, "sourceName").contains("Secret"),
                "recursive spectator redaction cleans stack sourceName");
        BridgeJson.redactAllFaceDown(null);
        BridgeJson.redactFaceDown(null);
        check(true, "null redaction inputs are ignored safely");
    }

    private static void testProliferateSelectionMode() {
        System.out.println("[proliferate selection mode]");
        UUID pid = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        Set<UUID> targets = new LinkedHashSet<>();
        targets.add(target);
        Map<String, Serializable> opts = new LinkedHashMap<>();
        opts.put("UI.right.btn.text", "Done");
        opts.put("ui.selectionMode", "proliferate");
        PlayerQueryEvent ev = PlayerQueryEvent.targetEvent(
                pid, "Choose any number of permanents and/or players (selected 1)", targets, false, opts);
        JsonObject q = QueryMapper.query(ev, null, pid, "q-prolif");
        check("PICK_TARGET".equals(RulesInvariants.str(q, "queryType")), "proliferate PICK_TARGET queryType");
        check("Done".equals(RulesInvariants.str(q, "rightButton")), "proliferate Done hint preserved");
        check("proliferate".equals(RulesInvariants.str(q, "selectionMode")),
                "proliferate selectionMode metadata exposed");
        check(q.has("multiSelect") && q.get("multiSelect").getAsBoolean(),
                "multiSelect flagged when message reports selected targets");
        check(q.has("options") && q.get("options").isJsonObject()
                        && "proliferate".equals(RulesInvariants.str(q.getAsJsonObject("options"), "ui.selectionMode")),
                "selectionMode option preserved in options JSON");

        PlayerQueryEvent plainEv = PlayerQueryEvent.targetEvent(
                pid, "Choose target creature", targets, true, new LinkedHashMap<>());
        JsonObject plain = QueryMapper.query(plainEv, null, pid, "q-plain");
        check(!plain.has("selectionMode"), "plain target query has no selectionMode");
        check(!plain.has("multiSelect"), "plain target query has no multiSelect flag");
    }

    private static void testResolveProgressAndBridgeSettings() {
        System.out.println("[resolve progress / bridge settings]");
        JsonObject prog = BridgeJson.resolveProgress(null, null);
        check("resolve_progress".equals(RulesInvariants.str(prog, "type")), "resolveProgress type contract");
        check(prog.has("stackCount") && prog.get("stackCount").getAsInt() == 0,
                "resolveProgress carries stackCount (0 for null game)");
        check(!prog.has("players") && !prog.has("myHand") && !prog.has("stack"),
                "resolveProgress never carries board/hand/stack card data");
        mage.players.net.UserData ud = BridgePlayers.userData();
        check(ud.isAutoOrderTrigger(), "bridge human auto-orders identical triggers");
        check(ud.getUserSkipPrioritySteps() != null
                        && !ud.getUserSkipPrioritySteps().isStopOnStackNewObjects(),
                "bridge Resolve All persists through newly created stack objects");
        check(ud.getUserSkipPrioritySteps().getYourTurn().isUpkeep()
                        && ud.getUserSkipPrioritySteps().getYourTurn().isEndOfTurn(),
                "bridge still enables every priority step for client auto-pass");
    }

    private static boolean boolTrue(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
            failures.add(label);
        }
    }
}
