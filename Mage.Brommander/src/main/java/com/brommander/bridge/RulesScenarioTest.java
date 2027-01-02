package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mage.cards.Card;
import mage.cards.decks.Deck;
import mage.cards.decks.DeckCardLists;
import mage.cards.decks.importer.DeckImporter;
import mage.cards.repository.CardScanner;
import mage.constants.PhaseStep;
import mage.players.Library;
import mage.util.RandomUtil;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic rules scenarios run against the real XMage engine.
 *
 * <p>Usage from {@code bridge/}:</p>
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.RulesScenarioTest
 * </pre>
 */
public final class RulesScenarioTest {

    private static int checks = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();
    private static boolean writeFixtures = false;
    private static final List<JsonObject> fixtureEntries = new ArrayList<>();

    private RulesScenarioTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== RULES SCENARIO TEST ==");
        for (String a : args) {
            if ("--write-fixtures".equals(a)) {
                writeFixtures = true;
            }
        }
        List<String> scanErrors = new ArrayList<>();
        CardScanner.scan(scanErrors);
        if (!scanErrors.isEmpty()) {
            System.out.println("card scan errors: " + scanErrors.size());
        }

        runScenario("shuffle_distribution_and_deck_integrity", RulesScenarioTest::shuffleDistribution);
        runScenario("bolt_resolution", RulesScenarioTest::boltResolution);
        runScenario("turn_structure_and_land_limit", RulesScenarioTest::turnStructureAndLandLimit);
        runScenario("instant_lifo_stack_order", RulesScenarioTest::instantLifoStackOrder);
        runScenario("shock_state_based_action", RulesScenarioTest::shockStateBasedAction);
        runScenario("combat_damage_blocked", RulesScenarioTest::combatDamageBlocked);
        runScenario("commander_tax_and_command_zone", RulesScenarioTest::commanderTaxAndCommandZone);
        runScenario("counterspell_counters_stack_spell", RulesScenarioTest::counterspellCountersStackSpell);
        runScenario("pod_ffa_three_seats", RulesScenarioTest::podFfaThreeSeats);
        runScenario("lethal_damage_ends_game", RulesScenarioTest::lethalDamageEndsGame);
        runScenario("commander_damage_lethal_21", RulesScenarioTest::commanderDamageLethal);
        runScenario("replacement_rest_in_peace", RulesScenarioTest::replacementRestInPeace);
        runScenario("prevention_fog_combat", RulesScenarioTest::preventionFogCombat);
        runScenario("activated_ability_prodigal_sorcerer", RulesScenarioTest::activatedAbilityProdigalSorcerer);
        runScenario("aura_attachment", RulesScenarioTest::auraAttachment);
        runScenario("equipment_attachment", RulesScenarioTest::equipmentAttachment);
        runScenario("tokens_create_and_cease", RulesScenarioTest::tokensCreateAndCease);
        runScenario("multi_target_agony_warp", RulesScenarioTest::multiTargetAgonyWarp);
        runScenario("planeswalker_bolt_loyalty", RulesScenarioTest::planeswalkerBoltLoyalty);
        runScenario("pod_ffa_four_seats", RulesScenarioTest::podFfaFourSeats);
        runScenario("discard_burning_inquiry", RulesScenarioTest::discardBurningInquiry);
        runScenario("sacrifice_carrion_feeder", RulesScenarioTest::sacrificeCarrionFeeder);
        runScenario("extraordinary_journey_zero_x", RulesScenarioTest::extraordinaryJourneyZeroX);
        runScenario("lifelink_deathtouch_block", RulesScenarioTest::lifelinkDeathtouchBlock);
        runScenario("double_strike_trample_rancor", RulesScenarioTest::doubleStrikeTrampleRancor);
        runScenario("lifegain_replacement_revitalize", RulesScenarioTest::lifegainReplacementRevitalize);
        runScenario("blink_cloudshift_etb_draw", RulesScenarioTest::blinkCloudshiftEtbDraw);
        runScenario("stifle_activated_ability", RulesScenarioTest::stifleActivatedAbility);
        runScenario("pod_ffa_elimination_continues", RulesScenarioTest::podFfaEliminationContinues);
        runScenario("trigger_ordering_soul_warden", RulesScenarioTest::triggerOrderingSoulWarden);
        runScenario("copy_spell_twincast", RulesScenarioTest::copySpellTwincast);
        runScenario("linked_ability_banisher_priest", RulesScenarioTest::linkedAbilityBanisherPriest);
        runScenario("cleanup_hand_size", RulesScenarioTest::cleanupHandSize);
        runScenario("cost_reduction_ruby_medallion", RulesScenarioTest::costReductionRubyMedallion);
        runScenario("apnap_trigger_order_pod", RulesScenarioTest::apnapTriggerOrderPod);
        runScenario("multi_blocker_trample_damage", RulesScenarioTest::multiBlockerTrampleDamage);
        runScenario("multiple_replacement_order", RulesScenarioTest::multipleReplacementOrder);
        runScenario("impulse_exile_play_chain", RulesScenarioTest::impulseExilePlayChain);
        runScenario("protection_from_red_pyroclasm", RulesScenarioTest::protectionFromRedPyroclasm);
        runScenario("legend_rule_state_based", RulesScenarioTest::legendRuleStateBased);
        runScenario("token_doubling_season", RulesScenarioTest::tokenDoublingSeason);
        runScenario("battle_siege_defeat", RulesScenarioTest::battleSiegeDefeat);
        runScenario("face_down_privacy_and_level_metadata", RulesScenarioTest::faceDownPrivacyAndLevelMetadata);
        runScenario("face_down_exile_look_permission", RulesScenarioTest::faceDownExileLookPermission);
        runScenario("staged_mana_payment_signets", RulesScenarioTest::stagedManaPaymentSignets);
        runScenario("staged_mana_payment_cancel_rolls_back", RulesScenarioTest::stagedManaPaymentCancelRollsBack);
        runScenario("resolve_all_persists_through_new_triggers", RulesScenarioTest::resolveAllPersistsThroughNewTriggers);

        if (writeFixtures) {
            writeFixtureFile();
        }

        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        for (String f : failures) {
            System.out.println("  FAIL: " + f);
        }
        if (failed > 0) {
            System.out.println("RULES SCENARIO TEST FAILED");
            System.exit(1);
        }
        System.out.println("RULES SCENARIO TEST PASSED");
        System.exit(0);
    }

    /**
     * Production shuffle audit: loads a real Commander deck through the same
     * importer and verifies XMage's Library.shuffle() preserves all 99 cards
     * while producing varied, well-distributed opening hands over 500 deals.
     */
    @SuppressWarnings("unchecked")
    private static void shuffleDistribution() {
        File deckFile = new File("../godot/data/Yuna_Liv.json");
        if (!deckFile.isFile()) {
            deckFile = new File("godot/data/Yuna_Liv.json");
        }
        check(deckFile.isFile(), "deck file resolves for shuffle test: " + deckFile.getAbsolutePath());
        if (!deckFile.isFile()) {
            return;
        }
        try {
            DeckCardLists list = DeckImporter.importDeckFromFile(deckFile.getAbsolutePath(), new StringBuilder(), false);
            Deck deck = Deck.load(list, false, false);
            List<Card> main = new ArrayList<>(deck.getMaindeckCards());
            check(main.size() == 99, "Commander deck mainboard loads 99 cards (got " + main.size() + ")");
            check(deck.getSideboard().size() >= 1, "commander is preserved in sideboard/command zone");
            Set<String> landIds = new HashSet<>();
            for (Card c : main) {
                if (c.isLand()) {
                    landIds.add(c.getId().toString());
                }
            }
            int landCount = landIds.size();
            check(landCount >= 30 && landCount <= 45, "deck has a Commander-sized land count (got " + landCount + ")");

            Field libField = Library.class.getDeclaredField("library");
            libField.setAccessible(true);
            RandomUtil.setSeed(20261227L);
            int deals = 500;
            Set<String> firstCards = new HashSet<>();
            Set<String> handSignatures = new HashSet<>();
            Set<Integer> landTotals = new HashSet<>();
            double landSum = 0;
            boolean integrityOk = true;
            for (int i = 0; i < deals; i++) {
                Library library = new Library(java.util.UUID.randomUUID());
                Deque<java.util.UUID> dq = (Deque<java.util.UUID>) libField.get(library);
                dq.clear();
                for (Card c : main) {
                    dq.add(c.getId());
                }
                library.shuffle();
                List<java.util.UUID> order = library.getCardList();
                if (order.size() != 99 || new HashSet<>(order).size() != 99) {
                    integrityOk = false;
                    break;
                }
                List<String> hand = new ArrayList<>();
                int lands = 0;
                for (int j = 0; j < 7; j++) {
                    String id = order.get(j).toString();
                    hand.add(id);
                    if (landIds.contains(id)) {
                        lands++;
                    }
                }
                hand.sort(String::compareTo);
                firstCards.add(order.get(0).toString());
                handSignatures.add(String.join(",", hand));
                landTotals.add(lands);
                landSum += lands;
            }
            check(integrityOk, "shuffle preserves all 99 unique cards every deal");
            check(firstCards.size() >= 65, "top card varies across 500 deals (distinct " + firstCards.size() + ")");
            check(handSignatures.size() >= 470, "opening 7-card hands vary across 500 deals (distinct "
                    + handSignatures.size() + ")");
            double expectedLands = 7.0 * landCount / 99.0;
            double meanLands = landSum / deals;
            check(Math.abs(meanLands - expectedLands) <= 0.5, "mean land count "
                    + String.format(java.util.Locale.ROOT, "%.2f", meanLands) + " tracks expectation "
                    + String.format(java.util.Locale.ROOT, "%.2f", expectedLands));
            check(landTotals.size() >= 5, "land counts span a realistic range across hands: " + landTotals);
            check(new BridgeLondonMulligan(1) != null && new BridgeLondonMulligan(1).copy() != null,
                    "BridgeLondonMulligan constructs and copies for rollback snapshots");
        } catch (Throwable t) {
            check(false, "shuffle distribution test threw " + t);
            t.printStackTrace(System.out);
        }
    }

    private static void boltResolution() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "no invariant issues: " + h.invariantIssues());
            check(h.errors().isEmpty(), "no harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "all scripted actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "all targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(intVal(st, "turn") == 1, "turn is 1 (got " + intVal(st, "turn") + ")");
            check(life(st, "A") == 40, "A life 40 (got " + life(st, "A") + ")");
            check(life(st, "B") == 37, "B life 37 after Bolt (got " + life(st, "B") + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "Bolt in A graveyard");
            check(moveReason(st, "A", "graveyard", "Lightning Bolt") == null, "resolved Bolt has no moveReason tag");
            check(stackNames(st).isEmpty(), "stack empty after resolution");
            check(h.queryCounts().getOrDefault("PLAY_MANA", 0) >= 1, "mana payment happened: " + h.queryCounts());
            captureFixtureIfWriting("bolt_resolution", h);
        }
    }

    /**
     * Turn 1: A has two Mountains in hand and scripts one land drop. The engine
     * must apply the one-land-per-turn rule: the second Mountain stays in hand
     * and is never offered as playable, while priority still passes to B.
     */
    private static void turnStructureAndLandLimit() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").hand("Mountain", "Mountain");
            h.player("A").play("Mountain");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(intVal(st, "turn") == 1, "still turn 1");
            check(nameEquals(RulesInvariants.str(st, "activePlayerId"), h.id("A").toString()), "A is active");
            check(RulesInvariants.str(st, "phase") != null && !RulesInvariants.str(st, "phase").isEmpty(), "phase present");
            JsonObject a = player(st, "A");
            check(zoneCardNames(st, "A", "battlefield").stream().filter("Mountain"::equals).count() == 1,
                    "exactly one Mountain on battlefield: " + zoneCardNames(st, "A", "battlefield"));
            List<String> hand = handCardNames(st);
            check(hand.size() == 1 && hand.get(0).equals("Mountain"), "second Mountain stays in hand: " + hand);
            check(RulesInvariants.str(a, "id").equals(h.id("A").toString()), "player A id matches");
            check(life(st, "A") == 40 && life(st, "B") == 40, "both players at 40 life");

            // The second Mountain was never advertised as playable once the land drop was used.
            boolean sawUnplayableRemainingMountain = false;
            boolean sawOpponentPriority = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                JsonObject ss = s.state;
                String priority = RulesInvariants.str(ss, "priorityPlayerId");
                if (h.id("B").toString().equals(priority)
                        && "PRECOMBAT_MAIN".equals(RulesInvariants.str(ss, "step"))) {
                    sawOpponentPriority = true;
                }
                if ("A".equals(s.viewerName) && "PRECOMBAT_MAIN".equals(RulesInvariants.str(ss, "step"))
                        && h.id("A").toString().equals(priority)) {
                    JsonObject sa = player(ss, "A");
                    if (sa != null && sa.has("battlefield") && sa.getAsJsonArray("battlefield").size() == 1) {
                        JsonArray mh = ss.has("myHand") ? ss.getAsJsonArray("myHand") : new JsonArray();
                        Set<String> playable = playableKeys(ss);
                        for (JsonElement ce : mh) {
                            if (ce.isJsonObject() && "Mountain".equals(RulesInvariants.str(ce.getAsJsonObject(), "name"))) {
                                String id = RulesInvariants.str(ce.getAsJsonObject(), "id");
                                if (!id.isEmpty() && !playable.contains(id)) {
                                    sawUnplayableRemainingMountain = true;
                                }
                            }
                        }
                    }
                }
            }
            check(sawUnplayableRemainingMountain, "second Mountain in hand was not playable after land drop");
            check(sawOpponentPriority, "opponent received priority in A's precombat main");
            check(RulesInvariants.check(h.finalState("A"), h.id("A").toString()).isEmpty(), "final state invariants (A)");
            check(RulesInvariants.check(h.finalState("B"), h.id("B").toString()).isEmpty(), "final state invariants (B)");
            captureFixtureIfWriting("turn_structure_and_land_limit", h);
        }
    }

    /**
     * Classic instant stack order: A Bolts B, B responds with Bolt on A. B's
     * Bolt (top of stack) resolves first, dropping A to 37 while B is still at
     * 40; then A's Bolt resolves for the same result on B.
     */
    private static void instantLifoStackOrder() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("B").battlefield("Mountain").hand("Lightning Bolt").targets("A");
            h.player("A").cast("Lightning Bolt");
            h.player("B").cast("Lightning Bolt").when(w -> w.stackContains("Lightning Bolt"));
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 37, "A took 3 damage (got " + life(st, "A") + ")");
            check(life(st, "B") == 37, "B took 3 damage (got " + life(st, "B") + ")");
            check(stackNames(st).isEmpty(), "stack empty after both resolve");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "A Bolt in A graveyard");
            check(zoneCardNames(st, "B", "graveyard").contains("Lightning Bolt"), "B Bolt in B graveyard");

            boolean sawTwoOnStackWithBTop = false;
            boolean sawAAt37WhileBAt40 = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                JsonArray stack = s.state.has("stack") ? s.state.getAsJsonArray("stack") : new JsonArray();
                if (stack.size() == 2) {
                    JsonObject bottom = stack.get(0).getAsJsonObject();
                    JsonObject top = stack.get(1).getAsJsonObject();
                    if (RulesInvariants.str(bottom, "name").equals("Lightning Bolt")
                            && RulesInvariants.str(top, "name").equals("Lightning Bolt")
                            && top.has("isTop") && top.get("isTop").getAsBoolean()
                            && h.id("B").toString().equals(RulesInvariants.str(top, "controllerId"))
                            && h.id("A").toString().equals(RulesInvariants.str(bottom, "controllerId"))) {
                        sawTwoOnStackWithBTop = true;
                    }
                }
                if (life(s.state, "A") == 37 && life(s.state, "B") == 40) {
                    sawAAt37WhileBAt40 = true;
                }
            }
            check(sawTwoOnStackWithBTop, "stack held A's Bolt below B's Bolt (LIFO)");
            check(sawAAt37WhileBAt40, "B's response resolved before A's original Bolt");
            check(RulesInvariants.check(h.finalState("B"), h.id("B").toString()).isEmpty(), "final state invariants (B)");
            captureFixtureIfWriting("instant_lifo_stack_order", h);
        }
    }

    /** Shock deals lethal damage to a 2/2; state-based actions move it to the graveyard without touching life totals. */
    private static void shockStateBasedAction() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Shock").targets("Grizzly Bears");
            h.player("B").battlefield("Grizzly Bears");
            h.player("A").cast("Shock");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "B", "battlefield").isEmpty(), "B battlefield empty after lethal Shock: "
                    + zoneCardNames(st, "B", "battlefield"));
            check(zoneCardNames(st, "B", "graveyard").contains("Grizzly Bears"), "dead Bears in B graveyard");
            check(zoneCardNames(st, "A", "graveyard").contains("Shock"), "Shock in A graveyard");
            JsonObject bearsReason = moveReason(st, "B", "graveyard", "Grizzly Bears");
            check(bearsReason != null
                            && "Destroyed by Shock".equals(RulesInvariants.str(bearsReason, "summary"))
                            && "destroyed".equals(RulesInvariants.str(bearsReason, "kind")),
                    "dead Bears tagged Destroyed by Shock (got " + bearsReason + ")");
            check(moveReason(st, "A", "graveyard", "Shock") == null, "resolved Shock has no moveReason tag");
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals untouched by creature damage");
            boolean sawBearsAliveThenDead = false;
            boolean sawBearsOnBattlefield = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (zoneCardNames(s.state, "B", "battlefield").contains("Grizzly Bears")) {
                    sawBearsOnBattlefield = true;
                }
                if (sawBearsOnBattlefield && zoneCardNames(s.state, "B", "graveyard").contains("Grizzly Bears")) {
                    sawBearsAliveThenDead = true;
                }
            }
            check(sawBearsAliveThenDead, "Bears observed alive before lethal damage, then in graveyard");
            captureFixtureIfWriting("shock_state_based_action", h);
        }
    }

    /** A 2/2 attacking into a 2/2 blocker: combat damage kills both via state-based actions. */
    private static void combatDamageBlocked() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Grizzly Bears");
            h.player("B").battlefield("Grizzly Bears");
            h.player("A").attackOn(1, "Grizzly Bears");
            h.player("B").blockOn(1, "Grizzly Bears", null);
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "graveyard").contains("Grizzly Bears"), "attacker died: "
                    + zoneCardNames(st, "A", "graveyard"));
            check(zoneCardNames(st, "B", "graveyard").contains("Grizzly Bears"), "blocker died: "
                    + zoneCardNames(st, "B", "graveyard"));
            JsonObject atkReason = moveReason(st, "A", "graveyard", "Grizzly Bears");
            JsonObject blkReason = moveReason(st, "B", "graveyard", "Grizzly Bears");
            check(atkReason != null && "Destroyed by Grizzly Bears".equals(RulesInvariants.str(atkReason, "summary"))
                            && "Combat damage".equals(RulesInvariants.str(atkReason, "detail")),
                    "attacker tagged destroyed in combat (got " + atkReason + ")");
            check(blkReason != null && "Destroyed by Grizzly Bears".equals(RulesInvariants.str(blkReason, "summary")),
                    "blocker tagged destroyed in combat (got " + blkReason + ")");
            check(zoneCardNames(st, "A", "battlefield").isEmpty() || !zoneCardNames(st, "A", "battlefield").contains("Grizzly Bears"),
                    "attacker left battlefield");
            check(zoneCardNames(st, "B", "battlefield").isEmpty() || !zoneCardNames(st, "B", "battlefield").contains("Grizzly Bears"),
                    "blocker left battlefield");
            check(life(st, "A") == 40 && life(st, "B") == 40, "no player damage from blocked 2/2s");
            boolean sawCombatPair = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (!s.state.has("combat") || s.state.getAsJsonArray("combat").size() == 0) {
                    continue;
                }
                for (JsonElement ce : s.state.getAsJsonArray("combat")) {
                    JsonObject cg = ce.getAsJsonObject();
                    if (cg.has("attackers") && cg.has("blockers")
                            && cg.getAsJsonArray("attackers").size() == 1
                            && cg.getAsJsonArray("blockers").size() == 1
                            && cg.get("blocked").getAsBoolean()) {
                        sawCombatPair = true;
                    }
                }
            }
            check(sawCombatPair, "combat snapshot showed attacker+blocker pair");
            captureFixtureIfWriting("combat_damage_blocked", h);
        }
    }

    /**
     * Commander rules: cast a commander from the command zone ({W}), kill it,
     * watch it return to the command zone instead of the graveyard, then recast
     * it through the {2} commander tax ({2}{W}). Exactly five lands (2 Plains +
     * 3 Mountains) are available, so the recast proves the taxed cost was paid:
     * an untaxed {W} recast would leave two Mountains untapped.
     */
    private static void commanderTaxAndCommandZone() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").command("Isamaru, Hound of Konda")
                    .battlefield("Plains", "Plains", "Mountain", "Mountain", "Mountain")
                    .hand("Shock")
                    .targets("Isamaru, Hound of Konda");
            h.player("A").cast("Isamaru, Hound of Konda");
            h.player("A").cast("Shock").when(w -> w.stackEmpty());
            h.player("A").cast("Isamaru, Hound of Konda");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "all three casts fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "Shock target consumed: " + h.unusedTargets());

            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Isamaru, Hound of Konda"),
                    "commander recast onto battlefield: " + zoneCardNames(st, "A", "battlefield"));
            check(zoneCardNames(st, "A", "command").isEmpty(), "command zone empty after recast");
            check(zoneCardNames(st, "A", "graveyard").contains("Shock"), "Shock in graveyard");
            check(!zoneCardNames(st, "A", "graveyard").contains("Isamaru, Hound of Konda"),
                    "commander never stayed in graveyard");
            check(life(st, "A") == 40 && life(st, "B") == 40, "both at 40 life");
            JsonObject sa = player(st, "A");
            int tapped = 0;
            for (JsonElement ce : sa.getAsJsonArray("battlefield")) {
                JsonObject c = ce.getAsJsonObject();
                if (c.has("tapped") && c.get("tapped").getAsBoolean()) {
                    tapped++;
                }
            }
            check(tapped == 5, "all five lands tapped to pay first cast, Shock and {2}{W} taxed recast (got " + tapped + ")");

            boolean sawInCommandAtStart = false;
            boolean sawReturnedToCommandAfterShock = false;
            boolean sawRecastOnBattlefield = false;
            int startTax = -1;
            int startCount = -1;
            int returnTax = -1;
            int returnCount = -1;
            int finalTax = -1;
            int finalCount = -1;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                boolean inCommand = zoneCardNames(s.state, "A", "command").contains("Isamaru, Hound of Konda");
                boolean onField = zoneCardNames(s.state, "A", "battlefield").contains("Isamaru, Hound of Konda");
                if (inCommand && !onField) {
                    sawInCommandAtStart = true;
                    JsonObject cc = findCard(s.state, "A", "command", "Isamaru, Hound of Konda");
                    if (cc != null && !zoneCardNames(s.state, "A", "graveyard").contains("Shock")) {
                        startTax = intVal(cc, "commanderTax");
                        startCount = intVal(cc, "commanderCastCount");
                    }
                    if (cc != null && zoneCardNames(s.state, "A", "graveyard").contains("Shock")) {
                        returnTax = intVal(cc, "commanderTax");
                        returnCount = intVal(cc, "commanderCastCount");
                    }
                }
                if (inCommand && zoneCardNames(s.state, "A", "graveyard").contains("Shock")) {
                    sawReturnedToCommandAfterShock = true;
                }
                if (onField && s.state.has("stack") && s.state.getAsJsonArray("stack").size() == 0) {
                    // Final recast: commander on battlefield with all five lands tapped and Shock in graveyard.
                    JsonObject a = player(s.state, "A");
                    int t = 0;
                    for (JsonElement ce : a.getAsJsonArray("battlefield")) {
                        JsonObject c = ce.getAsJsonObject();
                        if (c.has("tapped") && c.get("tapped").getAsBoolean()) {
                            t++;
                        }
                    }
                    if (t == 5 && zoneCardNames(s.state, "A", "graveyard").contains("Shock")) {
                        sawRecastOnBattlefield = true;
                        JsonObject cc = findCard(s.state, "A", "battlefield", "Isamaru, Hound of Konda");
                        if (cc != null) {
                            finalTax = intVal(cc, "commanderTax");
                            finalCount = intVal(cc, "commanderCastCount");
                        }
                    }
                }
            }
            check(sawInCommandAtStart, "commander started in command zone");
            check(sawReturnedToCommandAfterShock, "commander returned to command zone after dying");
            check(sawRecastOnBattlefield, "commander recast for taxed cost with all five lands tapped");
            check(startTax == 0 && startCount == 0,
                    "commander tax starts at 0 (got tax=" + startTax + " count=" + startCount + ")");
            check(returnTax == 2 && returnCount == 1,
                    "commander tax after first return is +2 for 1 cast (got tax=" + returnTax + " count=" + returnCount + ")");
            check(finalTax == 4 && finalCount == 2,
                    "battlefield commander tracks the recast count/tax for the next return (got tax=" + finalTax + " count=" + finalCount + ")");
            check(h.queryCounts().getOrDefault("PLAY_MANA", 0) >= 5,
                    "mana payment steps observed: " + h.queryCounts());
            captureFixtureIfWriting("commander_tax_and_command_zone", h);
        }
    }

    /** Counterspell targets the spell on the stack and countering removes it before resolution. */
    private static void counterspellCountersStackSpell() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("B").battlefield("Island", "Island").hand("Counterspell");
            h.player("A").cast("Lightning Bolt");
            h.player("B").cast("Counterspell").when(w -> w.stackContains("Lightning Bolt"));
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            // Counterspell's only legal target is the Solitary Bolt on the stack, so
            // XMage auto-targets it without a PICK_TARGET query.
            check(h.queryCounts().getOrDefault("PLAY_MANA", 0) >= 3,
                    "Counterspell paid with two Islands plus Bolt's Mountain: " + h.queryCounts());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 40 && life(st, "B") == 40, "Bolt was countered, life totals unchanged");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "countered Bolt in graveyard");
            check(zoneCardNames(st, "B", "graveyard").contains("Counterspell"), "Counterspell in graveyard");
            JsonObject counteredReason = moveReason(st, "A", "graveyard", "Lightning Bolt");
            check(counteredReason != null
                            && "Countered by Counterspell".equals(RulesInvariants.str(counteredReason, "summary"))
                            && "countered".equals(RulesInvariants.str(counteredReason, "kind")),
                    "countered Bolt tagged Countered by Counterspell (got " + counteredReason + ")");
            check(moveReason(st, "B", "graveyard", "Counterspell") == null, "resolved Counterspell has no tag");
            check(stackNames(st).isEmpty(), "stack empty after counter war");
            boolean sawCounterOnTop = false;
            boolean sawBoltStillOnStack = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                JsonArray stack = s.state.has("stack") ? s.state.getAsJsonArray("stack") : new JsonArray();
                if (stack.size() == 2) {
                    JsonObject top = stack.get(1).getAsJsonObject();
                    if ("Counterspell".equals(RulesInvariants.str(top, "name"))
                            && top.has("isTop") && top.get("isTop").getAsBoolean()) {
                        sawCounterOnTop = true;
                    }
                    JsonObject bottom = stack.get(0).getAsJsonObject();
                    if ("Lightning Bolt".equals(RulesInvariants.str(bottom, "name"))) {
                        sawBoltStillOnStack = true;
                    }
                }
            }
            check(sawCounterOnTop && sawBoltStillOnStack, "Counterspell sat on top of the Bolt on the stack");
            captureFixtureIfWriting("counterspell_counters_stack_spell", h);
        }
    }

    /**
     * Pod (Commander Free For All) rules through the real engine: three seats,
     * priority round A -> B -> C around the stack, and a spell aimed at the
     * non-adjacent-looking third seat C still resolves under range-of-influence
     * 1 in a three-player pod.
     */
    private static void podFfaThreeSeats() {
        try (RulesHarness h = RulesHarness.commanderFreeForAll("A", "B", "C")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("C");
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(st.getAsJsonArray("players").size() == 3, "three seats in pod state");
            check(life(st, "A") == 40, "A at 40");
            check(life(st, "B") == 40, "B untouched at 40 (got " + life(st, "B") + ")");
            check(life(st, "C") == 37, "C took 3 from Bolt (got " + life(st, "C") + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "Bolt in A graveyard");
            boolean sawB = false;
            boolean sawC = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                String pr = RulesInvariants.str(s.state, "priorityPlayerId");
                if (h.id("B").toString().equals(pr)) {
                    sawB = true;
                }
                if (h.id("C").toString().equals(pr)) {
                    sawC = true;
                }
            }
            check(sawB && sawC, "both other pod seats received priority around the stack");
            for (String viewer : new String[]{"A", "B", "C"}) {
                JsonObject v = h.finalState(viewer);
                check(RulesInvariants.check(v, h.id(viewer).toString()).isEmpty(),
                        "final pod state invariants for " + viewer + ": " + RulesInvariants.check(v, h.id(viewer).toString()));
            }
            captureFixtureIfWriting("pod_ffa_three_seats", h);
        }
    }

    /** Lethal non-combat damage ends the game with A as the winner. */
    private static void lethalDamageEndsGame() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(3, PhaseStep.UNTAP)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("B").life(3);
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.endedNaturally(), "game ended naturally after lethal damage");
            check(h.game().hasEnded(), "engine reports game over");
            check(h.game().getPlayer(h.id("A")).hasWon(), "A is the winner");
            check(h.game().getPlayer(h.id("B")).hasLost(), "B has lost");
            JsonObject st = h.finalState("A");
            check(st.has("gameOver") && st.get("gameOver").getAsBoolean(), "final state gameOver=true");
            check(life(st, "B") <= 0, "B life is zero or less (got " + life(st, "B") + ")");
            check(RulesInvariants.check(st, h.id("A").toString()).isEmpty(), "final game-over state invariants");
            captureFixtureIfWriting("lethal_damage_ends_game", h);
        }
    }

    /**
     * Commander damage is tracked separately from life: Yargle and Multani
     * (18/6, {3}{B}{B}{G}) + Giant Growth (+3/+3) attacks unblocked for 21
     * commander damage on turn 3. B is still above 0 life (19) but loses
     * because 21 commander damage is lethal.
     */
    private static void commanderDamageLethal() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(4, PhaseStep.UNTAP)) {
            h.player("A").command("Yargle and Multani")
                    .battlefield("Swamp", "Swamp", "Forest", "Forest", "Forest", "Forest")
                    .hand("Giant Growth");
            h.player("A").cast("Yargle and Multani");
            h.player("A").cast("Giant Growth").when(w -> w.turn() == 3 && w.stackEmpty());
            h.player("A").attackOn(3, "Yargle and Multani");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.endedNaturally(), "21 commander damage ends the game");
            check(h.game().hasEnded(), "engine reports game over");
            check(h.game().getPlayer(h.id("A")).hasWon(), "A wins via commander damage");
            check(h.game().getPlayer(h.id("B")).hasLost(), "B loses via commander damage");
            JsonObject st = h.finalState("A");
            check(life(st, "B") == 19, "B life is 19 (40 - 21), not zero (got " + life(st, "B") + ")");
            check(life(st, "A") == 40, "A still at 40");
            check(zoneCardNames(st, "A", "graveyard").contains("Giant Growth"), "Giant Growth in A graveyard");
            check(findCard(st, "A", "battlefield", "Yargle and Multani") != null,
                    "Yargle and Multani still on A's battlefield");
            check(st.has("gameOver") && st.get("gameOver").getAsBoolean(), "final state gameOver=true");
            captureFixtureIfWriting("commander_damage_lethal_21", h);
        }
    }

    /**
     * Replacement effects: Rest in Peace sends cards that would die to exile
     * instead of the graveyard. B's Grizzly Bears is destroyed by Shock and
     * both the creature and the resolving Shock itself are exiled.
     */
    private static void replacementRestInPeace() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Mountain")
                    .hand("Rest in Peace", "Shock")
                    .targets("Grizzly Bears");
            h.player("B").battlefield("Grizzly Bears");
            h.player("A").cast("Rest in Peace");
            h.player("A").cast("Shock").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Rest in Peace"), "Rest in Peace on battlefield");
            check(zoneCardNames(st, "B", "exile").contains("Grizzly Bears"), "dead Bears exiled by replacement: "
                    + zoneCardNames(st, "B", "exile"));
            check(zoneCardNames(st, "A", "exile").contains("Shock"), "resolved Shock exiled by replacement: "
                    + zoneCardNames(st, "A", "exile"));
            JsonObject exiledBears = moveReason(st, "B", "exile", "Grizzly Bears");
            JsonObject exiledShock = moveReason(st, "A", "exile", "Shock");
            check(exiledBears != null
                            && "Exiled by Rest in Peace".equals(RulesInvariants.str(exiledBears, "summary"))
                            && "exiled".equals(RulesInvariants.str(exiledBears, "kind")),
                    "Bears tagged Exiled by Rest in Peace (got " + exiledBears + ")");
            check(exiledShock != null
                            && "Exiled by Rest in Peace".equals(RulesInvariants.str(exiledShock, "summary")),
                    "Shock tagged Exiled by Rest in Peace (got " + exiledShock + ")");
            check(zoneCardNames(st, "B", "graveyard").isEmpty(), "B graveyard empty under Rest in Peace");
            check(zoneCardNames(st, "A", "graveyard").isEmpty(), "A graveyard empty under Rest in Peace");
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals unchanged");
            captureFixtureIfWriting("replacement_rest_in_peace", h);
        }
    }

    /**
     * Damage prevention: B casts Fog during A's combat, so the unblocked
     * Grizzly Bears deals no damage and B stays at 40.
     */
    private static void preventionFogCombat() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Grizzly Bears");
            h.player("A").attackOn(1, "Grizzly Bears");
            h.player("B").battlefield("Forest").hand("Fog");
            h.player("B").cast("Fog").when(w -> "A".equals(w.activePlayer()) && w.turn() == 1
                    && (w.step() == PhaseStep.BEGIN_COMBAT || w.step() == PhaseStep.DECLARE_BLOCKERS));
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Fog fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 40 && life(st, "B") == 40, "Fog prevented all combat damage");
            check(zoneCardNames(st, "A", "battlefield").contains("Grizzly Bears"), "attacker survived");
            check(zoneCardNames(st, "B", "graveyard").contains("Fog"), "Fog resolved to graveyard");
            boolean sawFogOnStack = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (stackNames(s.state).contains("Fog")) {
                    sawFogOnStack = true;
                }
            }
            check(sawFogOnStack, "Fog observed on the stack during combat");
            captureFixtureIfWriting("prevention_fog_combat", h);
        }
    }

    /** Activated ability with a target and a tap cost: Prodigal Sorcerer pings B for 1. */
    private static void activatedAbilityProdigalSorcerer() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Prodigal Sorcerer").targets("B");
            h.player("A").activate("Prodigal Sorcerer");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "activation fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "target consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(life(st, "B") == 39, "Prodigal Sorcerer dealt 1 damage to B (got " + life(st, "B") + ")");
            check(life(st, "A") == 40, "A untouched");
            JsonObject sorcerer = findCard(st, "A", "battlefield", "Prodigal Sorcerer");
            check(sorcerer != null && boolVal(sorcerer, "tapped"), "Prodigal Sorcerer is tapped after its {T} ability");
            check(zoneCardNames(st, "A", "graveyard").isEmpty(), "no permanent went to the graveyard");
            captureFixtureIfWriting("activated_ability_prodigal_sorcerer", h);
        }
    }

    /** Aura attachment: Holy Strength attaches to Grizzly Bears and boosts it. */
    private static void auraAttachment() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Grizzly Bears")
                    .hand("Holy Strength");
            h.player("A").cast("Holy Strength");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Holy Strength fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            JsonObject bears = findCard(st, "A", "battlefield", "Grizzly Bears");
            JsonObject aura = findCard(st, "A", "battlefield", "Holy Strength");
            check(bears != null && aura != null, "Bears and Holy Strength on A's battlefield");
            if (bears != null && aura != null) {
                String bearsId = RulesInvariants.str(bears, "id");
                String auraId = RulesInvariants.str(aura, "id");
                check(RulesInvariants.str(aura, "attachedTo").equals(bearsId), "Aura attachedTo Bears id");
                check(boolVal(aura, "attachedToPermanent"), "Aura attachedToPermanent=true");
                check(stringList(bears, "attachments").contains(auraId), "Bears attachments contains Aura id");
                check("3".equals(RulesInvariants.str(bears, "power")), "Bears power boosted to 3 (got "
                        + RulesInvariants.str(bears, "power") + ")");
                check("4".equals(RulesInvariants.str(bears, "toughness")), "Bears toughness boosted to 4 (got "
                        + RulesInvariants.str(bears, "toughness") + ")");
            }
            captureFixtureIfWriting("aura_attachment", h);
        }
    }

    /** Equipment attachment: Bonesplitter cast and equipped to Grizzly Bears. */
    private static void equipmentAttachment() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Mountain", "Grizzly Bears")
                    .hand("Bonesplitter");
            h.player("A").cast("Bonesplitter");
            h.player("A").activate("Bonesplitter").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Bonesplitter cast+equip fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            JsonObject bears = findCard(st, "A", "battlefield", "Grizzly Bears");
            JsonObject bones = findCard(st, "A", "battlefield", "Bonesplitter");
            check(bears != null && bones != null, "Bears and Bonesplitter on A's battlefield");
            if (bears != null && bones != null) {
                String bearsId = RulesInvariants.str(bears, "id");
                String bonesId = RulesInvariants.str(bones, "id");
                check(RulesInvariants.str(bones, "attachedTo").equals(bearsId), "Equipment attachedTo Bears id");
                check(boolVal(bones, "attachedToPermanent"), "Equipment attachedToPermanent=true");
                check(stringList(bears, "attachments").contains(bonesId), "Bears attachments contains Equipment id");
                check("4".equals(RulesInvariants.str(bears, "power")), "Bears power boosted to 4 (+2/+0) (got "
                        + RulesInvariants.str(bears, "power") + ")");
            }
            captureFixtureIfWriting("equipment_attachment", h);
        }
    }

    /** Tokens: Raise the Alarm makes two 1/1 Soldiers; Shock kills one, which ceases to exist. */
    private static void tokensCreateAndCease() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Mountain")
                    .hand("Raise the Alarm", "Shock")
                    .targets("Soldier");
            h.player("A").cast("Raise the Alarm");
            h.player("A").cast("Shock").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "target consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            int tokensOnField = 0;
            for (JsonElement ce : player(st, "A").getAsJsonArray("battlefield")) {
                if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isToken")) {
                    tokensOnField++;
                }
            }
            check(tokensOnField == 1, "one Soldier token survives (got " + tokensOnField + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Shock"), "Shock in A graveyard");
            check(zoneCardNames(st, "A", "graveyard").contains("Raise the Alarm"), "Raise the Alarm in A graveyard");
            check(!zoneCardNames(st, "A", "graveyard").contains("Soldier"), "dead token did not go to graveyard: "
                    + zoneCardNames(st, "A", "graveyard"));
            check(zoneCardNames(st, "A", "graveyard").size() == 2, "only spells in graveyard (no tokens)");
            check(zoneCardNames(st, "A", "exile").isEmpty(), "dead token was not exiled");
            boolean sawTwoTokens = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                int count = 0;
                JsonObject sa = player(s.state, "A");
                if (sa != null && sa.has("battlefield")) {
                    for (JsonElement ce : sa.getAsJsonArray("battlefield")) {
                        if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isToken")) {
                            count++;
                        }
                    }
                }
                if (count == 2) {
                    sawTwoTokens = true;
                }
            }
            check(sawTwoTokens, "two Soldier tokens existed before Shock killed one");
            captureFixtureIfWriting("tokens_create_and_cease", h);
        }
    }

    /** Multi-target spell: Agony Warp (-3/-0 and -0/-3) kills one of two Bears. */
    private static void multiTargetAgonyWarp() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Island", "Swamp")
                    .hand("Agony Warp")
                    .targets("Grizzly Bears", "Grizzly Bears");
            h.player("B").battlefield("Grizzly Bears", "Grizzly Bears");
            h.player("A").cast("Agony Warp");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Agony Warp fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "both targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "B", "battlefield").stream().filter("Grizzly Bears"::equals).count() == 1,
                    "one Bear survives -3/-0: " + zoneCardNames(st, "B", "battlefield"));
            check(zoneCardNames(st, "B", "graveyard").stream().filter("Grizzly Bears"::equals).count() == 1,
                    "one Bear dies to -0/-3: " + zoneCardNames(st, "B", "graveyard"));
            check(h.queryCounts().getOrDefault("PICK_TARGET", 0) >= 2,
                    "two sequential target selections queried: " + h.queryCounts());
            captureFixtureIfWriting("multi_target_agony_warp", h);
        }
    }

    /**
     * Planeswalker target: Lightning Bolt (3 damage) removes the last loyalty
     * from Jace Beleren, and state-based actions put Jace in the graveyard.
     */
    private static void planeswalkerBoltLoyalty() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("Jace Beleren");
            h.player("B").battlefield("Jace Beleren");
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Bolt fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "planeswalker target consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "B", "graveyard").contains("Jace Beleren"),
                    "Jace Beleren died to Bolt loyalty damage: " + zoneCardNames(st, "B", "graveyard"));
            check(findCard(st, "B", "battlefield", "Jace Beleren") == null, "Jace left the battlefield");
            check(life(st, "A") == 40 && life(st, "B") == 40, "player life totals unchanged");
            boolean sawJace = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (findCard(s.state, "B", "battlefield", "Jace Beleren") != null) {
                    sawJace = true;
                }
            }
            check(sawJace, "Jace Beleren observed on the battlefield before dying");
            captureFixtureIfWriting("planeswalker_bolt_loyalty", h);
        }
    }

    /**
     * Four-seat pod: priority rotation reaches all three other seats, range of
     * influence 1 still lets A target the adjacent wrap-around seat D, and
     * every seat's snapshot passes hidden-info and rules invariants.
     */
    private static void podFfaFourSeats() {
        try (RulesHarness h = RulesHarness.commanderFreeForAll("A", "B", "C", "D")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("D");
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "target consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(st.getAsJsonArray("players").size() == 4, "four seats in pod state");
            check(life(st, "A") == 40 && life(st, "B") == 40 && life(st, "C") == 40, "A/B/C at 40");
            check(life(st, "D") == 37, "seat D took 3 (got " + life(st, "D") + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "Bolt in A graveyard");
            boolean sawB = false;
            boolean sawC = false;
            boolean sawD = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                String pr = RulesInvariants.str(s.state, "priorityPlayerId");
                if (h.id("B").toString().equals(pr)) {
                    sawB = true;
                }
                if (h.id("C").toString().equals(pr)) {
                    sawC = true;
                }
                if (h.id("D").toString().equals(pr)) {
                    sawD = true;
                }
            }
            check(sawB && sawC && sawD, "all other seats B/C/D received priority around the stack");
            for (String viewer : new String[]{"A", "B", "C", "D"}) {
                JsonObject v = h.finalState(viewer);
                check(RulesInvariants.check(v, h.id(viewer).toString()).isEmpty(),
                        "final four-seat state invariants for " + viewer);
            }
            captureFixtureIfWriting("pod_ffa_four_seats", h);
        }
    }

    /** Discard provenance: Burning Inquiry's random discards are tagged with the spell. */
    private static void discardBurningInquiry() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Burning Inquiry");
            h.player("A").cast("Burning Inquiry");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            int tagged = 0;
            int untagged = 0;
            for (String who : new String[]{"A", "B"}) {
                JsonObject pl = player(st, who);
                if (pl == null || !pl.has("graveyard")) {
                    continue;
                }
                for (JsonElement ce : pl.getAsJsonArray("graveyard")) {
                    if (!ce.isJsonObject()) {
                        continue;
                    }
                    JsonObject c = ce.getAsJsonObject();
                    JsonObject mr = c.has("moveReason") && c.get("moveReason").isJsonObject()
                            ? c.getAsJsonObject("moveReason") : null;
                    if ("Burning Inquiry".equals(RulesInvariants.str(c, "name"))) {
                        if (mr != null) {
                            check(false, "resolving Burning Inquiry should not be tagged");
                        }
                        continue;
                    }
                    if (mr != null && "Discarded by Burning Inquiry".equals(RulesInvariants.str(mr, "summary"))
                            && "discarded".equals(RulesInvariants.str(mr, "kind"))) {
                        tagged++;
                    } else if (mr == null) {
                        untagged++;
                    } else {
                        check(false, "unexpected discard reason: " + mr);
                    }
                }
            }
            check(tagged == 6, "three cards discarded by each player are tagged (got " + tagged + ")");
            check(untagged == 0, "no discarded card lacks a reason tag");
            captureFixtureIfWriting("discard_burning_inquiry", h);
        }
    }

    /** Sacrifice provenance: Carrion Feeder's activated cost tags the sacrificed creature. */
    private static void sacrificeCarrionFeeder() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Carrion Feeder", "Grizzly Bears");
            h.player("A").targets("Grizzly Bears");
            h.player("A").activate("Carrion Feeder");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "activation fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            JsonObject bears = findCard(st, "A", "graveyard", "Grizzly Bears");
            check(bears != null, "sacrificed Grizzly Bears is in graveyard");
            if (bears != null) {
                JsonObject mr = bears.has("moveReason") && bears.get("moveReason").isJsonObject()
                        ? bears.getAsJsonObject("moveReason") : null;
                check(mr != null && "sacrificed".equals(RulesInvariants.str(mr, "kind"))
                                && "Sacrificed to Carrion Feeder".equals(RulesInvariants.str(mr, "summary")),
                        "sacrifice tagged as Sacrificed to Carrion Feeder (got " + mr + ")");
            }
            captureFixtureIfWriting("sacrifice_carrion_feeder", h);
        }
    }

    /**
     * Ranar's Extraordinary Journey triggered the real "infinite recast" failure:
     * X=0 left its ETB trigger with an empty target list and exiling a token put
     * it in a zone the playable-exile mover rejected, throwing inside resolution.
     * The engine retried the turn forever / drew the game. Both paths must resolve
     * cleanly without errors.
     */
    private static void extraordinaryJourneyZeroX() {
        // X = 0: no targets selected; the ETB trigger must not index an empty list.
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Island", "Island", "Island", "Island")
                    .hand("Extraordinary Journey").amount(0);
            h.player("A").cast("Extraordinary Journey");
            h.run();
            check(h.invariantIssues().isEmpty(), "X=0 invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "X=0 harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "X=0 cast fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Extraordinary Journey"),
                    "Extraordinary Journey resolves with X=0");
        }
        // Exiling a token must not throw when setting up the playable-from-exile zone.
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Island", "Island", "Island", "Island",
                            "Island", "Island", "Island", "Island", "Grizzly Bears")
                    .hand("Rapid Hybridization", "Extraordinary Journey")
                    .targets("Grizzly Bears", "Frog Lizard Token")
                    .amount(1);
            h.player("A").cast("Rapid Hybridization");
            h.player("A").cast("Extraordinary Journey");
            h.run();
            check(h.invariantIssues().isEmpty(), "token exile invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "token exile harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "token exile casts fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Extraordinary Journey"),
                    "Extraordinary Journey resolves after exiling a token");
            check(!zoneCardNames(st, "A", "battlefield").contains("Frog Lizard Token"),
                    "exiled token ceases to exist instead of lingering");
        }
    }

    /**
     * Keywords in combat: Vampire Nighthawk (2/3 flying, deathtouch, lifelink)
     * is blocked by Wind Drake (2/2 flying). Nighthawk's 2 damage is lethal
     * via deathtouch and gains A 2 life; the Drake's 2 damage leaves Nighthawk
     * alive with 2 marked damage.
     */
    private static void lifelinkDeathtouchBlock() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Vampire Nighthawk");
            h.player("B").battlefield("Wind Drake");
            h.player("A").attackOn(1, "Vampire Nighthawk");
            h.player("B").blockOn(1, "Wind Drake", "Vampire Nighthawk");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 42, "lifelink gained 2 life (A at " + life(st, "A") + ")");
            check(life(st, "B") == 40, "blocked attacker dealt no player damage (B at " + life(st, "B") + ")");
            check(zoneCardNames(st, "B", "graveyard").contains("Wind Drake"),
                    "deathtouch damage destroyed Wind Drake: " + zoneCardNames(st, "B", "graveyard"));
            JsonObject nighthawk = findCard(st, "A", "battlefield", "Vampire Nighthawk");
            check(nighthawk != null, "Vampire Nighthawk survived combat");
            if (nighthawk != null) {
                check(intVal(nighthawk, "damage") == 2, "Nighthawk carries 2 marked damage (got "
                        + intVal(nighthawk, "damage") + ")");
                String kws = String.valueOf(nighthawk.get("keywords"));
                check(kws.contains("flying") && kws.contains("deathtouch") && kws.contains("lifelink"),
                        "Nighthawk exposes current keywords from state: " + kws);
            }
            JsonObject drake = findCard(st, "B", "graveyard", "Wind Drake");
            check(drake == null || !drake.has("keywords"), "graveyard cards do not carry battlefield keywords");
            captureFixtureIfWriting("lifelink_deathtouch_block", h);
        }
    }

    /**
     * Double strike + trample + aura: Fencing Ace (1/1 double strike) with
     * Rancor (+2/+0, trample) is a 3/1. Blocked by Grizzly Bears (2/2), the
     * first-strike hit assigns 2 lethal to the Bear and 1 to B; after the Bear
     * dies the regular damage step sends all 3 to B (total 4). The Ace takes
     * no damage because the Bear never reaches the regular damage step.
     */
    private static void doubleStrikeTrampleRancor() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Forest", "Fencing Ace")
                    .hand("Rancor").targets("Fencing Ace");
            h.player("A").cast("Rancor");
            h.player("B").battlefield("Grizzly Bears");
            h.player("A").attackOn(1, "Fencing Ace");
            h.player("B").blockOn(1, "Grizzly Bears", "Fencing Ace");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Fencing Ace"),
                    "double-striking attacker survived the first-strike exchange");
            check(zoneCardNames(st, "B", "graveyard").contains("Grizzly Bears"),
                    "2/2 blocker died to first strike: " + zoneCardNames(st, "B", "graveyard"));
            int bLife = life(st, "B");
            check(bLife <= 36, "trample double strike dealt at least 4 to B (B at " + bLife + ")");
            JsonObject ace = findCard(st, "A", "battlefield", "Fencing Ace");
            JsonObject rancor = findCard(st, "A", "battlefield", "Rancor");
            check(ace != null && rancor != null, "Ace and Rancor remain on the battlefield");
            if (ace != null && rancor != null) {
                check(intVal(ace, "damage") == 0, "Ace took no damage (got " + intVal(ace, "damage") + ")");
                check(RulesInvariants.str(rancor, "attachedTo").equals(RulesInvariants.str(ace, "id")),
                        "Rancor stays attached to the Ace");
            }
            captureFixtureIfWriting("double_strike_trample_rancor", h);
        }
    }

    /**
     * Lifegain replacement: Rhox Faithmender doubles life gain. Revitalize
     * ("You gain 3 life. Draw a card.") therefore gains 6 (A 40 -> 46) and
     * draws the top card of A's library.
     */
    private static void lifegainReplacementRevitalize() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Rhox Faithmender")
                    .hand("Revitalize")
                    .library("Island", "Mountain");
            h.player("A").cast("Revitalize");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 46, "Rhox Faithmender doubled Revitalize's 3 life to 6 (A at "
                    + life(st, "A") + ")");
            check(life(st, "B") == 40, "B untouched");
            List<String> hand = handCardNames(st);
            check(hand.size() == 1, "Revitalize drew one card (hand size " + hand.size() + ": " + hand + ")");
            check(hand.isEmpty() || hand.get(0).equals("Island") || hand.get(0).equals("Mountain"),
                    "drawn card came from A's library: " + hand);
            check(zoneCardNames(st, "A", "graveyard").contains("Revitalize"), "Revitalize in graveyard");
            check(findCard(st, "A", "battlefield", "Rhox Faithmender") != null, "Rhox stays on battlefield");
            captureFixtureIfWriting("lifegain_replacement_revitalize", h);
        }
    }

    /**
     * Blink/flicker zone change + ETB trigger: Cloudshift exiles Mulldrifter
     * and returns it under its owner's control. The new object is a fresh
     * permanent, so its "draw two cards" ETB triggers again and A ends with
     * two cards drawn from a three-card library.
     */
    private static void blinkCloudshiftEtbDraw() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Mulldrifter")
                    .hand("Cloudshift")
                    .library("Island", "Mountain", "Forest")
                    .targets("Mulldrifter");
            h.player("A").cast("Cloudshift");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            List<String> hand = handCardNames(st);
            check(hand.size() == 2, "blinked Mulldrifter drew two cards (hand: " + hand + ")");
            check(zoneCardNames(st, "A", "battlefield").contains("Mulldrifter"),
                    "Mulldrifter returned to the battlefield");
            check(zoneCardNames(st, "A", "graveyard").contains("Cloudshift"), "Cloudshift in graveyard");
            JsonObject sa = player(st, "A");
            check(sa != null && intVal(sa, "libraryCount") == 1,
                    "two cards drawn from three-card library (libraryCount "
                            + (sa == null ? "?" : intVal(sa, "libraryCount")) + ")");
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals unchanged");
            captureFixtureIfWriting("blink_cloudshift_etb_draw", h);
        }
    }

    /**
     * Counterspell on an activated ability: Prodigal Sorcerer's ping is
     * activated (cost: tap), then Stifle counters that activated ability.
     * The Sorcerer stays tapped, no damage is dealt, and Stifle goes to the
     * graveyard.
     */
    private static void stifleActivatedAbility() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Prodigal Sorcerer").targets("B");
            h.player("A").activate("Prodigal Sorcerer");
            h.player("B").battlefield("Island").hand("Stifle");
            h.player("B").cast("Stifle").when(w -> !w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(life(st, "B") == 40, "Stifle prevented the ping damage (B at " + life(st, "B") + ")");
            check(life(st, "A") == 40, "A untouched");
            JsonObject sorcerer = findCard(st, "A", "battlefield", "Prodigal Sorcerer");
            check(sorcerer != null && boolVal(sorcerer, "tapped"),
                    "Sorcerer stays tapped after its ability was countered");
            check(zoneCardNames(st, "B", "graveyard").contains("Stifle"), "Stifle in B graveyard");
            check(stackNames(st).isEmpty(), "stack empty after Stifle resolves");
            check(h.queryCounts().getOrDefault("PLAY_MANA", 0) >= 1,
                    "Stifle's Island was paid through the mana prompt: " + h.queryCounts());
            captureFixtureIfWriting("stifle_activated_ability", h);
        }
    }

    /**
     * Three-seat pod elimination: A Bolts B (at 3 life) out of the game. The
     * game must not end while A and C remain; turns continue and both live
     * seats keep clean state.
     */
    private static void podFfaEliminationContinues() {
        try (RulesHarness h = RulesHarness.commanderFreeForAll("A", "B", "C")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("B").life(3);
            h.player("A").cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            check(!h.game().hasEnded(), "pod game continues with two living seats");
            check(!h.game().getPlayer(h.id("A")).hasLost(), "A is still alive");
            check(!h.game().getPlayer(h.id("C")).hasLost(), "C is still alive");
            check(h.game().getPlayer(h.id("B")).hasLost(), "B was eliminated");
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 40 && life(st, "C") == 40, "living seats remain at 40 life");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"), "Bolt in A graveyard");
            check(st.has("gameOver") && !st.get("gameOver").getAsBoolean(),
                    "state gameOver stays false after one seat is eliminated");
            for (String viewer : new String[]{"A", "C"}) {
                JsonObject v = h.finalState(viewer);
                check(RulesInvariants.check(v, h.id(viewer).toString()).isEmpty(),
                        "elimination state invariants for " + viewer + ": "
                                + RulesInvariants.check(v, h.id(viewer).toString()));
            }
            captureFixtureIfWriting("pod_ffa_elimination_continues", h);
        }
    }

    /**
     * Simultaneous ETB triggers and a trigger chain: Raise the Alarm makes two
     * Soldier tokens at once, so Soul Warden triggers twice (gain 1 life each)
     * and each gain fires Ajani's Pridemate (+1/+1 counter each). A ends at 42
     * life with two Soldiers and a 4/4 Pridemate.
     */
    private static void triggerOrderingSoulWarden() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Soul Warden", "Ajani's Pridemate")
                    .hand("Raise the Alarm")
                    .ask("soul warden", true)
                    .ask("gain", true)
                    .ask("life", true);
            h.player("A").cast("Raise the Alarm");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 42, "two Soul Warden triggers gained 2 life (A at " + life(st, "A") + ")");
            check(life(st, "B") == 40, "B untouched");
            int soldierTokens = 0;
            List<String> tokenNames = new ArrayList<>();
            JsonObject sa = player(st, "A");
            if (sa != null && sa.has("battlefield")) {
                for (JsonElement ce : sa.getAsJsonArray("battlefield")) {
                    if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isToken")) {
                        String nm = RulesInvariants.str(ce.getAsJsonObject(), "name");
                        tokenNames.add(nm);
                        if (nm.toLowerCase(java.util.Locale.ROOT).contains("soldier")) {
                            soldierTokens++;
                        }
                    }
                }
            }
            check(soldierTokens == 2, "Raise the Alarm left two Soldier tokens (got " + soldierTokens
                    + ", tokens=" + tokenNames + ")");
            JsonObject pridemate = findCard(st, "A", "battlefield", "Ajani's Pridemate");
            check(pridemate != null, "Ajani's Pridemate is on the battlefield");
            if (pridemate != null) {
                check("4".equals(RulesInvariants.str(pridemate, "power"))
                                && "4".equals(RulesInvariants.str(pridemate, "toughness")),
                        "Pridemate got two +1/+1 counters (is "
                                + RulesInvariants.str(pridemate, "power") + "/"
                                + RulesInvariants.str(pridemate, "toughness") + ")");
            }
            check(zoneCardNames(st, "A", "graveyard").contains("Raise the Alarm"),
                    "Raise the Alarm in graveyard");
            captureFixtureIfWriting("trigger_ordering_soul_warden", h);
        }
    }

    /**
     * Copy effect: B copies A's Lightning Bolt with Twincast, choosing A as
     * the copy's new target. The copy resolves first (A takes 3), then the
     * original Bolt resolves (B takes 3). Copy source leaves the stack clean.
     */
    private static void copySpellTwincast() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain").hand("Lightning Bolt").targets("B");
            h.player("B").battlefield("Island", "Island").hand("Twincast").targets("A");
            h.player("A").cast("Lightning Bolt");
            h.player("B").cast("Twincast").when(w -> w.stackContains("Lightning Bolt"));
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 37, "copied Bolt hit A for 3 (A at " + life(st, "A") + ")");
            check(life(st, "B") == 37, "original Bolt hit B for 3 (B at " + life(st, "B") + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Lightning Bolt"),
                    "original Lightning Bolt is in A graveyard");
            check(zoneCardNames(st, "B", "graveyard").contains("Twincast"),
                    "Twincast is in B graveyard");
            check(stackNames(st).isEmpty(), "stack empty after copy and original resolve");
            boolean sawTwoBolts = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                long boltCount = stackNames(s.state).stream().filter("Lightning Bolt"::equals).count();
                if (boltCount >= 2) {
                    sawTwoBolts = true;
                }
            }
            check(sawTwoBolts, "snapshots observed both original and copied Bolt on the stack");
            captureFixtureIfWriting("copy_spell_twincast", h);
        }
    }

    /**
     * Linked ability: Banisher Priest exiles B's Grizzly Bears on ETB; Wrath of
     * God kills the Priest and the linked leave trigger returns the exiled
     * Bears (not a different card) under B's control.
     */
    private static void linkedAbilityBanisherPriest() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Plains", "Plains", "Plains", "Plains", "Plains")
                    .hand("Banisher Priest", "Wrath of God").targets("Grizzly Bears");
            h.player("B").battlefield("Grizzly Bears");
            h.player("A").cast("Banisher Priest");
            h.player("A").cast("Wrath of God").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "graveyard").contains("Banisher Priest"),
                    "Banisher Priest died to Wrath of God");
            check(zoneCardNames(st, "A", "graveyard").contains("Wrath of God"),
                    "Wrath of God resolved to A graveyard");
            check(zoneCardNames(st, "B", "battlefield").contains("Grizzly Bears"),
                    "linked leave trigger returned Grizzly Bears to B battlefield");
            check(!zoneCardNames(st, "B", "exile").contains("Grizzly Bears"),
                    "exiled Grizzly Bears left exile");
            check(stackNames(st).isEmpty(), "stack empty after linked trigger resolves");
            boolean sawBearsExiled = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (zoneCardNames(s.state, "B", "exile").contains("Grizzly Bears")) {
                    sawBearsExiled = true;
                }
            }
            check(sawBearsExiled, "Grizzly Bears was exiled while Banisher Priest was on the battlefield");
            captureFixtureIfWriting("linked_ability_banisher_priest", h);
        }
    }

    /**
     * Cleanup hand size: A ends turn with 9 cards in hand, discards down to 7 at
     * cleanup, and the two discarded cards remain in the graveyard on B's next
     * turn (the normal hand limit is enforced by the engine).
     */
    private static void cleanupHandSize() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(2, PhaseStep.UPKEEP)) {
            h.player("A").hand("Grizzly Bears", "Grizzly Bears", "Grizzly Bears", "Grizzly Bears",
                    "Grizzly Bears", "Grizzly Bears", "Grizzly Bears", "Grizzly Bears", "Grizzly Bears");
            h.player("A").ask("discard", true);
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            JsonObject st = h.finalState("A");
            JsonObject pa = player(st, "A");
            check(pa != null && intVal(pa, "handCount") == 7,
                    "A discarded down to 7 cards at cleanup (handCount="
                            + (pa != null ? intVal(pa, "handCount") : -1) + ")");
            check(zoneCardNames(st, "A", "graveyard").size() == 2,
                    "two cards are in A's graveyard after cleanup (got "
                            + zoneCardNames(st, "A", "graveyard") + ")");
            check(intVal(st, "turn") == 2, "reached turn 2 after cleanup (got " + intVal(st, "turn") + ")");
            captureFixtureIfWriting("cleanup_hand_size", h);
        }
    }

    /**
     * Cost reduction beyond commander tax: Ruby Medallion reduces red spells by {1}.
     * Goblin Piker ({1}{R}) is cast with only one Mountain, so
     * the PLAY_MANA prompt asks for {R} rather than {1}{R}.
     */
    private static void costReductionRubyMedallion() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Ruby Medallion").hand("Goblin Piker");
            h.player("A").cast("Goblin Piker");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Goblin Piker"),
                    "Goblin Piker resolved onto the battlefield");
            JsonObject mountain = findCard(st, "A", "battlefield", "Mountain");
            check(mountain != null && boolVal(mountain, "tapped"),
                    "only one Mountain tapped for the reduced {R} cost");
            boolean sawReducedManaPrompt = false;
            boolean sawFullManaPrompt = false;
            for (RulesHarness.Snapshot s : h.snapshots()) {
                if (!"PLAY_MANA".equals(s.queryType)) {
                    continue;
                }
                String msg = s.message;
                if (msg.contains("{R}") && !msg.contains("{1}{R}")) {
                    sawReducedManaPrompt = true;
                }
                if (msg.contains("{1}{R}")) {
                    sawFullManaPrompt = true;
                }
            }
            check(sawReducedManaPrompt, "PLAY_MANA prompted the reduced {R} cost");
            check(!sawFullManaPrompt, "PLAY_MANA never prompted the unreduced {1}{R} cost");
            captureFixtureIfWriting("cost_reduction_ruby_medallion", h);
        }
    }


    /**
     * Multi-seat APNAP trigger ordering: on A's turn, A (at 1 life) and B both
     * control Blood Artist. A's Shock kills A's own Grizzly Bears, so both
     * Blood Artists trigger. A's trigger is put on the stack first (active
     * player), then B's is put on top and resolves first, draining A's last
     * life; B wins before A's trigger can resolve.
     */
    private static void apnapTriggerOrderPod() {
        try (RulesHarness h = RulesHarness.commanderFreeForAll("A", "B", "C")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").life(1).battlefield("Mountain", "Grizzly Bears", "Blood Artist")
                    .hand("Shock").targets("Grizzly Bears", "B");
            h.player("B").battlefield("Blood Artist").targets("A");
            h.player("A").cast("Shock");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("B");
            check(h.game().getPlayer(h.id("A")).hasLost(), "A loses at 0 life before winning the trigger race");
            check(!h.game().getPlayer(h.id("B")).hasLost() && !h.game().getPlayer(h.id("C")).hasLost(),
                    "B and C remain alive in the three-seat pod");
            check(!h.endedNaturally() && !h.game().hasEnded(),
                    "three-seat pod continues after one seat is eliminated");
            check(life(st, "A") <= 0, "A life is zero or less (got " + life(st, "A") + ")");
            check(life(st, "B") >= 41, "B gained life from its Blood Artist trigger (B at " + life(st, "B") + ")");
            check(life(st, "C") == 40, "C untouched at 40");
            check(st.has("gameOver") && !st.get("gameOver").getAsBoolean(),
                    "state gameOver stays false with two seats alive");
            RulesHarness.Snapshot deadBears = firstSnapshot(h, s ->
                    zoneCardNames(s.state, "A", "graveyard").contains("Grizzly Bears")
                            && zoneCardNames(s.state, "A", "graveyard").contains("Shock"));
            check(deadBears != null, "snapshot recorded Shock and Grizzly Bears in A's graveyard before leave cleanup");
            RulesHarness.Snapshot stacked = firstSnapshot(h, s -> s.state.has("stack")
                    && s.state.getAsJsonArray("stack").size() == 2);
            check(stacked != null, "both Blood Artist triggers were on the stack together");
            check(h.queryCounts().getOrDefault("PICK_TARGET", 0) >= 3,
                    "Shock plus both Blood Artist triggers asked for targets: " + h.queryCounts());
            captureFixtureIfWriting("apnap_trigger_order_pod", h);
        }
    }

    /**
     * Multi-blocker combat + trample damage assignment: Craw Wurm with Rancor
     * (8/4 trample) attacks into two 1/1 Elves. Default damage assignment deals
     * lethal (1) to each blocker and tramples 6 to B; both Elves die and the
     * Wurm survives with 2 damage.
     */
    private static void multiBlockerTrampleDamage() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Forest", "Craw Wurm").hand("Rancor").targets("Craw Wurm");
            h.player("B").battlefield("Llanowar Elves", "Fyndhorn Elves");
            h.player("A").cast("Rancor");
            h.player("A").attackOn(1, "Craw Wurm");
            h.player("B").blockOn(1, "Llanowar Elves", "Craw Wurm");
            h.player("B").blockOn(1, "Fyndhorn Elves", "Craw Wurm");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "B", "graveyard").contains("Llanowar Elves"),
                    "Llanowar Elves blocked and died");
            check(zoneCardNames(st, "B", "graveyard").contains("Fyndhorn Elves"),
                    "Fyndhorn Elves blocked and died");
            JsonObject wurm = findCard(st, "A", "battlefield", "Craw Wurm");
            check(wurm != null, "Craw Wurm survived the double block");
            check(wurm != null && intVal(wurm, "damage") == 2,
                    "Craw Wurm took 2 from the two 1/1 blockers (got "
                            + (wurm == null ? "?" : intVal(wurm, "damage")) + ")");
            check(life(st, "B") == 34, "6 trample damage went through (B at " + life(st, "B") + ")");
            check(life(st, "A") == 40, "A untouched at 40");
            check(h.queryCounts().getOrDefault("MULTI_AMOUNT", 0) >= 1,
                    "combat damage assignment used a MULTI_AMOUNT prompt: " + h.queryCounts());
            RulesHarness.Snapshot combat = firstSnapshot(h, s -> s.state.has("combat")
                    && !s.state.getAsJsonArray("combat").isEmpty()
                    && s.state.getAsJsonArray("combat").get(0).getAsJsonObject()
                    .getAsJsonArray("blockers").size() == 2);
            check(combat != null, "combat snapshot showed two blockers on the attacker");
            captureFixtureIfWriting("multi_blocker_trample_damage", h);
        }
    }

    /**
     * Multiple replacement effects (CR 616): Battlegrowth puts one +1/+1
     * counter on Grizzly Bears with both Doubling Season and Hardened Scales
     * out. A chooses Hardened Scales first (1 -> 2), then Doubling Season
     * doubles to 4 counters (Bears becomes 6/6).
     */
    private static void multipleReplacementOrder() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Forest", "Doubling Season", "Hardened Scales", "Grizzly Bears")
                    .hand("Battlegrowth")
                    .choose("Hardened Scales");
            h.player("A").cast("Battlegrowth");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedChoices().isEmpty(), "choices consumed: " + h.unusedChoices());
            JsonObject st = h.finalState("A");
            JsonObject bears = findCard(st, "A", "battlefield", "Grizzly Bears");
            check(bears != null, "Grizzly Bears on battlefield");
            check(bears != null && "6".equals(RulesInvariants.str(bears, "power"))
                            && "6".equals(RulesInvariants.str(bears, "toughness")),
                    "Hardened Scales then Doubling Season yielded four +1/+1 counters (P/T "
                            + (bears == null ? "?" : RulesInvariants.str(bears, "power") + "/"
                            + RulesInvariants.str(bears, "toughness")) + ")");
            check(counterCount(bears, "+1/+1") == 4,
                    "four +1/+1 counters on Bears (got " + counterCount(bears, "+1/+1") + ")");
            check(zoneCardNames(st, "A", "graveyard").contains("Battlegrowth"),
                    "Battlegrowth in graveyard");
            check(h.queryCounts().getOrDefault("CHOOSE_CHOICE", 0) >= 1,
                    "replacement order asked through CHOOSE_CHOICE: " + h.queryCounts());
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals unchanged");
            captureFixtureIfWriting("multiple_replacement_order", h);
        }
    }

    /**
     * Impulse-exile play chain: Act on Impulse exiles the top three Mountains.
     * A plays one of those Mountains from exile (using the turn's land drop),
     * leaving two in exile and four cards in the library after the draw-less
     * turn start state.
     */
    private static void impulseExilePlayChain() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Mountain", "Mountain", "Mountain")
                    .hand("Act on Impulse")
                    .library("Mountain", "Mountain", "Mountain", "Mountain");
            h.player("A").cast("Act on Impulse");
            h.player("A").playFromExile("Mountain").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "graveyard").contains("Act on Impulse"),
                    "Act on Impulse in graveyard");
            check(countOf(zoneCardNames(st, "A", "battlefield"), "Mountain") == 5,
                    "battlefield grew from 4 to 5 Mountains (got "
                            + countOf(zoneCardNames(st, "A", "battlefield"), "Mountain") + ")");
            check(countOf(zoneCardNames(st, "A", "exile"), "Mountain") == 2,
                    "two exiled Mountains remain after playing one (exile: "
                            + zoneCardNames(st, "A", "exile") + ")");
            JsonObject pa = player(st, "A");
            check(pa != null && intVal(pa, "libraryCount") == 1,
                    "one card left in library after exiling three and drawing/playing none (got "
                            + (pa == null ? "?" : intVal(pa, "libraryCount")) + ")");
            check(handCardNames(st).isEmpty(), "hand empty after playing the exiled land");
            RulesHarness.Snapshot exiled3 = firstSnapshot(h, s -> countOf(zoneCardNames(s.state, "A", "exile"),
                    "Mountain") == 3);
            check(exiled3 != null, "snapshot observed Act on Impulse exiling three cards before the land play");
            check(h.queryCounts().getOrDefault("PLAY_MANA", 0) >= 3,
                    "Act on Impulse cost {2}{R} paid through mana prompts: " + h.queryCounts());
            captureFixtureIfWriting("impulse_exile_play_chain", h);
        }
    }

    /**
     * Protection from red: Pyroclasm deals 2 damage to each creature. Silver
     * Knight (2/2 protection from red) takes no damage and survives, while
     * Grizzly Bears (2/2) dies.
     */
    private static void protectionFromRedPyroclasm() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Mountain").hand("Pyroclasm");
            h.player("B").battlefield("Silver Knight", "Grizzly Bears");
            h.player("A").cast("Pyroclasm");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "B", "graveyard").contains("Grizzly Bears"),
                    "Grizzly Bears died to Pyroclasm");
            check(zoneCardNames(st, "B", "battlefield").contains("Silver Knight"),
                    "Silver Knight survived due to protection from red");
            JsonObject knight = findCard(st, "B", "battlefield", "Silver Knight");
            check(knight != null && intVal(knight, "damage") == 0,
                    "Silver Knight took no damage (got "
                            + (knight == null ? "?" : intVal(knight, "damage")) + ")");
            check(!zoneCardNames(st, "B", "graveyard").contains("Silver Knight"),
                    "Silver Knight is not in the graveyard");
            check(zoneCardNames(st, "A", "graveyard").contains("Pyroclasm"),
                    "Pyroclasm in A graveyard");
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals unchanged");
            captureFixtureIfWriting("protection_from_red_pyroclasm", h);
        }
    }

    /**
     * Legend rule state-based action: A controls two copies of legendary
     * Isamaru, Hound of Konda; the engine asks which to keep and puts the
     * other into the graveyard before the first main phase.
     */
    private static void legendRuleStateBased() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.PRECOMBAT_MAIN)) {
            h.player("A").battlefield("Isamaru, Hound of Konda", "Isamaru, Hound of Konda");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(countOf(zoneCardNames(st, "A", "battlefield"), "Isamaru, Hound of Konda") == 1,
                    "exactly one Isamaru remains on the battlefield");
            check(countOf(zoneCardNames(st, "A", "graveyard"), "Isamaru, Hound of Konda") == 1,
                    "the other Isamaru was put into the graveyard by the legend rule");
            check(zoneCardNames(st, "A", "graveyard").size() == 1,
                    "only the legendary duplicate is in the graveyard");
            JsonObject isamaru = findCard(st, "A", "battlefield", "Isamaru, Hound of Konda");
            check(isamaru != null && "2".equals(RulesInvariants.str(isamaru, "power"))
                            && "2".equals(RulesInvariants.str(isamaru, "toughness")),
                    "kept Isamaru is a 2/2");
            check(h.queryCounts().getOrDefault("PICK_TARGET", 0) >= 1,
                    "legend rule prompted a keep choice: " + h.queryCounts());
            captureFixtureIfWriting("legend_rule_state_based", h);
        }
    }

    /**
     * Token creation replacement: Doubling Season doubles Raise the Alarm's
     * two 1/1 Soldier tokens to four.
     */
    private static void tokenDoublingSeason() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Doubling Season").hand("Raise the Alarm");
            h.player("A").cast("Raise the Alarm");
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            int soldiers = 0;
            JsonObject pa = player(st, "A");
            if (pa != null && pa.has("battlefield")) {
                for (JsonElement ce : pa.getAsJsonArray("battlefield")) {
                    if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isToken")) {
                        String nm = RulesInvariants.str(ce.getAsJsonObject(), "name");
                        if (nm.toLowerCase(java.util.Locale.ROOT).contains("soldier")) {
                            soldiers++;
                        }
                    }
                }
            }
            check(soldiers == 4, "Doubling Season created four Soldier tokens (got " + soldiers + ")");
            check(zoneCardNames(st, "A", "battlefield").contains("Doubling Season"),
                    "Doubling Season remains on the battlefield");
            check(zoneCardNames(st, "A", "graveyard").contains("Raise the Alarm"),
                    "Raise the Alarm in graveyard");
            check(life(st, "A") == 40 && life(st, "B") == 40, "life totals unchanged");
            captureFixtureIfWriting("token_doubling_season", h);
        }
    }

    /**
     * Battle / Siege: Invasion of Dominaria enters with five defense counters
     * (B protects it in a duel) and gains 4 life / draws a card on ETB. Two
     * Lightning Bolts deal 6 total damage, removing the last defense counter;
     * the defeated trigger exiles it and casts Serra Faithkeeper transformed
     * (4/4 flying vigilance).
     */
    private static void battleSiegeDefeat() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Mountain", "Mountain", "Mountain")
                    .hand("Invasion of Dominaria", "Lightning Bolt", "Lightning Bolt")
                    .targets("Invasion of Dominaria", "Invasion of Dominaria");
            h.player("A").cast("Invasion of Dominaria");
            h.player("A").cast("Lightning Bolt").when(w -> w.stackEmpty());
            h.player("A").cast("Lightning Bolt").when(w -> w.stackEmpty());
            h.run();
            check(h.invariantIssues().isEmpty(), "invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "actions fired: " + h.unfiredActions());
            check(h.unusedTargets().isEmpty(), "targets consumed: " + h.unusedTargets());
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "battlefield").contains("Serra Faithkeeper"),
                    "defeated Invasion returned transformed as Serra Faithkeeper: "
                            + zoneCardNames(st, "A", "battlefield"));
            check(!zoneCardNames(st, "A", "battlefield").contains("Invasion of Dominaria"),
                    "front face is no longer on the battlefield");
            JsonObject serra = findCard(st, "A", "battlefield", "Serra Faithkeeper");
            check(serra != null && boolVal(serra, "isCreature"),
                    "Serra Faithkeeper is a creature permanent");
            check(serra != null && "4".equals(RulesInvariants.str(serra, "power"))
                            && "4".equals(RulesInvariants.str(serra, "toughness")),
                    "Serra Faithkeeper is 4/4");
            check(life(st, "A") == 44, "Invasion's ETB gained 4 life (A at " + life(st, "A") + ")");
            check(life(st, "B") == 40, "B untouched at 40");
            check(handCardNames(st).contains("Mountain"),
                    "Invasion's ETB drew a card (hand: " + handCardNames(st) + ")");
            JsonObject pa = player(st, "A");
            check(pa != null && intVal(pa, "libraryCount") == 29,
                    "one card drawn from the 30-card library (got "
                            + (pa == null ? "?" : intVal(pa, "libraryCount")) + ")");
            check(countOf(zoneCardNames(st, "A", "graveyard"), "Lightning Bolt") == 2,
                    "both Lightning Bolts in A graveyard");
            check(zoneCardNames(st, "A", "exile").isEmpty(),
                    "no cards left in A's exile after the transformed cast");
            RulesHarness.Snapshot battle = firstSnapshot(h,
                    s -> findCard(s.state, "A", "battlefield", "Invasion of Dominaria") != null);
            check(battle != null, "snapshot observed Invasion of Dominaria on the battlefield before defeat");
            captureFixtureIfWriting("battle_siege_defeat", h);
        }
    }

    // ------------------------------------------------------------------
    // Replay fixture export (real engine states consumed by Godot tests)
    // ------------------------------------------------------------------

    private static void captureFixtureIfWriting(String scenario, RulesHarness h) {
        if (!writeFixtures) {
            return;
        }
        switch (scenario) {
            case "bolt_resolution": {
                addFixture(scenario, "bolt_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "turn_structure_and_land_limit": {
                addFixture(scenario, "land_drop_used", h, h.finalState("A"), "A");
                break;
            }
            case "instant_lifo_stack_order": {
                RulesHarness.Snapshot two = firstSnapshot(h, s -> s.state.has("stack")
                        && s.state.getAsJsonArray("stack").size() == 2);
                if (two != null) {
                    addFixture(scenario, "lifo_two_spells_on_stack", h, two.state, two.viewerName);
                }
                addFixture(scenario, "lifo_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "shock_state_based_action": {
                addFixture(scenario, "shock_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "combat_damage_blocked": {
                RulesHarness.Snapshot combat = firstSnapshot(h, s -> s.state.has("combat")
                        && !s.state.getAsJsonArray("combat").isEmpty()
                        && s.state.getAsJsonArray("combat").get(0).getAsJsonObject()
                        .getAsJsonArray("attackers").size() == 1
                        && s.state.getAsJsonArray("combat").get(0).getAsJsonObject()
                        .getAsJsonArray("blockers").size() == 1);
                if (combat != null) {
                    addFixture(scenario, "combat_attacker_and_blocker", h, combat.state, combat.viewerName);
                }
                addFixture(scenario, "combat_dead_after_sba", h, h.finalState("A"), "A");
                break;
            }
            case "commander_tax_and_command_zone": {
                RulesHarness.Snapshot back = firstSnapshot(h, s ->
                        zoneCardNames(s.state, "A", "command").contains("Isamaru, Hound of Konda")
                                && zoneCardNames(s.state, "A", "graveyard").contains("Shock"));
                if (back != null) {
                    addFixture(scenario, "commander_returned_to_command_zone", h, back.state, back.viewerName);
                }
                addFixture(scenario, "commander_tax_recast", h, h.finalState("A"), "A");
                break;
            }
            case "counterspell_counters_stack_spell": {
                RulesHarness.Snapshot stack2 = firstSnapshot(h, s -> s.state.has("stack")
                        && s.state.getAsJsonArray("stack").size() == 2);
                if (stack2 != null) {
                    addFixture(scenario, "counterspell_on_stack", h, stack2.state, stack2.viewerName);
                }
                addFixture(scenario, "counterspell_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "pod_ffa_three_seats": {
                RulesHarness.Snapshot stack = firstSnapshot(h, s -> s.state.has("stack")
                        && s.state.getAsJsonArray("stack").size() == 1);
                if (stack != null) {
                    addFixture(scenario, "pod_three_seats_bolt_on_stack", h, stack.state, stack.viewerName);
                }
                addFixture(scenario, "pod_three_seats_final_seat_b", h, h.finalState("B"), "B");
                addFixture(scenario, "pod_three_seats_final_seat_c", h, h.finalState("C"), "C");
                break;
            }
            case "lethal_damage_ends_game": {
                addFixture(scenario, "game_over_after_lethal_bolt", h, h.finalState("A"), "A");
                break;
            }
            case "commander_damage_lethal_21": {
                addFixture(scenario, "commander_damage_game_over", h, h.finalState("A"), "A");
                break;
            }
            case "replacement_rest_in_peace": {
                addFixture(scenario, "replacement_exile", h, h.finalState("A"), "A");
                break;
            }
            case "prevention_fog_combat": {
                addFixture(scenario, "fog_prevented", h, h.finalState("A"), "A");
                break;
            }
            case "activated_ability_prodigal_sorcerer": {
                addFixture(scenario, "activated_ability_ping", h, h.finalState("A"), "A");
                break;
            }
            case "aura_attachment": {
                addFixture(scenario, "aura_attached", h, h.finalState("A"), "A");
                break;
            }
            case "equipment_attachment": {
                addFixture(scenario, "equipment_equipped", h, h.finalState("A"), "A");
                break;
            }
            case "tokens_create_and_cease": {
                addFixture(scenario, "tokens_after_shock", h, h.finalState("A"), "A");
                break;
            }
            case "multi_target_agony_warp": {
                addFixture(scenario, "multi_target_result", h, h.finalState("A"), "A");
                break;
            }
            case "planeswalker_bolt_loyalty": {
                addFixture(scenario, "planeswalker_dead", h, h.finalState("A"), "A");
                break;
            }
            case "pod_ffa_four_seats": {
                RulesHarness.Snapshot stack = firstSnapshot(h, s -> s.state.has("stack")
                        && s.state.getAsJsonArray("stack").size() == 1);
                if (stack != null) {
                    addFixture(scenario, "pod_four_seats_bolt_on_stack", h, stack.state, stack.viewerName);
                }
                addFixture(scenario, "pod_four_seats_final_seat_d", h, h.finalState("D"), "D");
                break;
            }
            case "discard_burning_inquiry": {
                addFixture(scenario, "discarded_by_burning_inquiry", h, h.finalState("A"), "A");
                break;
            }
            case "sacrifice_carrion_feeder": {
                addFixture(scenario, "sacrificed_to_carrion_feeder", h, h.finalState("A"), "A");
                break;
            }
            case "lifelink_deathtouch_block": {
                addFixture(scenario, "lifelink_deathtouch_after_combat", h, h.finalState("A"), "A");
                break;
            }
            case "double_strike_trample_rancor": {
                addFixture(scenario, "double_strike_trample_after_combat", h, h.finalState("A"), "A");
                break;
            }
            case "lifegain_replacement_revitalize": {
                addFixture(scenario, "lifegain_doubled", h, h.finalState("A"), "A");
                break;
            }
            case "blink_cloudshift_etb_draw": {
                addFixture(scenario, "cloudshift_reentered", h, h.finalState("A"), "A");
                break;
            }
            case "stifle_activated_ability": {
                addFixture(scenario, "ability_stifled", h, h.finalState("A"), "A");
                break;
            }
            case "pod_ffa_elimination_continues": {
                addFixture(scenario, "pod_after_one_elimination_a", h, h.finalState("A"), "A");
                addFixture(scenario, "pod_after_one_elimination_c", h, h.finalState("C"), "C");
                break;
            }
            case "trigger_ordering_soul_warden": {
                addFixture(scenario, "soul_warden_triggers_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "copy_spell_twincast": {
                addFixture(scenario, "copy_spell_twincast_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "linked_ability_banisher_priest": {
                addFixture(scenario, "linked_ability_banisher_priest_resolved", h, h.finalState("A"), "A");
                break;
            }
            case "cleanup_hand_size": {
                addFixture(scenario, "cleanup_hand_size_after_discard", h, h.finalState("A"), "A");
                break;
            }
            case "cost_reduction_ruby_medallion": {
                addFixture(scenario, "cost_reduction_ruby_medallion_cast", h, h.finalState("A"), "A");
                break;
            }
            case "apnap_trigger_order_pod": {
                addFixture(scenario, "apnap_trigger_order_a_lost", h, h.finalState("B"), "B");
                break;
            }
            case "multi_blocker_trample_damage": {
                RulesHarness.Snapshot combat = firstSnapshot(h, s -> s.state.has("combat")
                        && !s.state.getAsJsonArray("combat").isEmpty()
                        && s.state.getAsJsonArray("combat").get(0).getAsJsonObject()
                        .getAsJsonArray("blockers").size() == 2);
                if (combat != null) {
                    addFixture(scenario, "multi_blocker_combat", h, combat.state, combat.viewerName);
                }
                addFixture(scenario, "multi_blocker_trample_after_combat", h, h.finalState("A"), "A");
                break;
            }
            case "multiple_replacement_order": {
                addFixture(scenario, "multiple_replacement_counters", h, h.finalState("A"), "A");
                break;
            }
            case "impulse_exile_play_chain": {
                addFixture(scenario, "impulse_exile_after_play", h, h.finalState("A"), "A");
                break;
            }
            case "protection_from_red_pyroclasm": {
                addFixture(scenario, "protection_from_red_after_pyroclasm", h, h.finalState("A"), "A");
                break;
            }
            case "legend_rule_state_based": {
                addFixture(scenario, "legend_rule_one_kept", h, h.finalState("A"), "A");
                break;
            }
            case "token_doubling_season": {
                addFixture(scenario, "token_doubling_four_soldiers", h, h.finalState("A"), "A");
                break;
            }
            case "battle_siege_defeat": {
                RulesHarness.Snapshot handPlayable = firstSnapshot(h, s -> {
                    String id = handCardId(s.state, "Invasion of Dominaria");
                    return id != null && s.state.has("playableObjects")
                            && s.state.get("playableObjects").isJsonObject()
                            && s.state.getAsJsonObject("playableObjects").has(id);
                });
                if (handPlayable != null) {
                    addFixture(scenario, "battle_in_hand_playable", h, handPlayable.state, handPlayable.viewerName);
                }
                RulesHarness.Snapshot battle = firstSnapshot(h,
                        s -> findCard(s.state, "A", "battlefield", "Invasion of Dominaria") != null);
                if (battle != null) {
                    addFixture(scenario, "battle_siege_before_damage", h, battle.state, battle.viewerName);
                }
                addFixture(scenario, "battle_transform_after_defeat", h, h.finalState("A"), "A");
                break;
            }
            case "face_down_privacy_and_level_metadata": {
                if (findFaceDownCard(h.finalState("A"), "A") != null) {
                    addFixture(scenario, "face_down_controller", h, h.finalState("A"), "A");
                    addFixture(scenario, "face_down_opponent", h, h.finalState("B"), "B");
                } else if (findCard(h.finalState("A"), "A", "battlefield", "Warlock Class") != null) {
                    addFixture(scenario, "saga_class_metadata", h, h.finalState("A"), "A");
                }
                break;
            }
            case "face_down_exile_look_permission": {
                addFixture(scenario, "face_down_exile_exiler", h, h.finalState("A"), "A");
                addFixture(scenario, "face_down_exile_owner", h, h.finalState("C"), "C");
                addFixture(scenario, "face_down_exile_third_seat", h, h.finalState("B"), "B");
                break;
            }
            default:
                break;
        }
    }

    private static RulesHarness.Snapshot firstSnapshot(RulesHarness h,
                                                       java.util.function.Predicate<RulesHarness.Snapshot> pred) {
        for (RulesHarness.Snapshot s : h.snapshots()) {
            if (pred.test(s)) {
                return s;
            }
        }
        return null;
    }

    private static void addFixture(String scenario, String label, RulesHarness h, JsonObject state, String viewerName) {
        JsonObject entry = new JsonObject();
        entry.addProperty("scenario", scenario);
        entry.addProperty("label", label);
        entry.addProperty("viewer", viewerName);
        entry.addProperty("viewerId", h.id(viewerName).toString());
        entry.add("state", state);
        fixtureEntries.add(entry);
    }

    private static void writeFixtureFile() {
        try {
            // Tests run from the main repo root (Mage.Brommander lives in the
            // engine fork clone); keep a fallback for legacy bridge/ checkouts.
            java.nio.file.Path dir = java.nio.file.Files.isDirectory(java.nio.file.Paths.get("godot", "tests"))
                    ? java.nio.file.Paths.get("godot", "tests", "fixtures", "rules")
                    : java.nio.file.Paths.get("..", "godot", "tests", "fixtures", "rules");
            java.nio.file.Files.createDirectories(dir);
            JsonObject root = new JsonObject();
            root.addProperty("format", 1);
            root.addProperty("generatedBy", "bridge RulesScenarioTest --write-fixtures (real XMage games)");
            JsonArray arr = new JsonArray();
            for (JsonObject e : fixtureEntries) {
                arr.add(e);
            }
            root.add("scenarios", arr);
            String pretty = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root);
            java.nio.file.Path file = dir.resolve("recorded_rules_states.json");
            java.nio.file.Files.writeString(file, pretty + "\n", java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("wrote " + fixtureEntries.size() + " fixture states to " + file.toAbsolutePath());
        } catch (Exception e) {
            check(false, "write fixtures failed: " + e);
        }
    }

    /**
     * Face-down privacy + enchantment progress metadata:
     *  - Soul Summons manifests a Grizzly Bears. The controller's own state keeps
     *    the identity, while the opponent's state exposes only the public
     *    face-down creature (no name/subtype/rules/art ids leak).
     *  - Warlock Class exposes classLevel; Urza's Saga exposes sagaChapters and
     *    its lore counter survives.
     */
    private static void faceDownPrivacyAndLevelMetadata() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains")
                    .library("Grizzly Bears")
                    .hand("Soul Summons");
            h.player("A").cast("Soul Summons");
            h.run();
            check(h.invariantIssues().isEmpty(), "face-down invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "face-down harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Soul Summons fired: " + h.unfiredActions());
            JsonObject own = h.finalState("A");
            JsonObject opp = h.finalState("B");
            JsonObject ownFd = findFaceDownCard(own, "A");
            JsonObject oppFd = findFaceDownCard(opp, "A");
            check(ownFd != null && oppFd != null, "manifested permanent visible to both seats");
            if (ownFd != null && oppFd != null) {
                check(RulesInvariants.str(ownFd, "name").contains("Grizzly Bears"),
                        "controller can identify own face-down card (got "
                                + RulesInvariants.str(ownFd, "name") + ")");
                check(!boolVal(ownFd, "faceDownHidden"), "controller faceDownHidden=false");
                check("Face-down creature".equals(RulesInvariants.str(oppFd, "name")),
                        "opponent sees generic face-down name (got "
                                + RulesInvariants.str(oppFd, "name") + ")");
                check(boolVal(oppFd, "faceDownHidden"), "opponent faceDownHidden=true");
                check("Creature".equals(RulesInvariants.str(oppFd, "typeLine")),
                        "opponent type line hides creature subtype (got "
                                + RulesInvariants.str(oppFd, "typeLine") + ")");
                check(RulesInvariants.str(oppFd, "rulesText").isEmpty(),
                        "opponent sees no rules text");
                check("2".equals(RulesInvariants.str(oppFd, "power"))
                                && "2".equals(RulesInvariants.str(oppFd, "toughness")),
                        "opponent sees public 2/2 face-down creature");
                check("".equals(RulesInvariants.str(oppFd, "setCode"))
                                && "".equals(RulesInvariants.str(oppFd, "cardNumber")),
                        "opponent sees no set/number info");
                String oppJson = oppFd.toString();
                check(!oppJson.contains("Grizzly") && !oppJson.contains("Bear"),
                        "opponent face-down JSON has no identity leak: " + oppJson);
            }
            captureFixtureIfWriting("face_down_privacy_and_level_metadata", h);
        }
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Warlock Class").hand("Urza's Saga");
            h.player("A").play("Urza's Saga");
            h.run();
            check(h.invariantIssues().isEmpty(), "class/saga invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "class/saga harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Urza's Saga played: " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            JsonObject klass = findCard(st, "A", "battlefield", "Warlock Class");
            JsonObject saga = findCard(st, "A", "battlefield", "Urza's Saga");
            check(klass != null && klass.has("classLevel") && klass.get("classLevel").getAsInt() == 1,
                    "Class enchantment exposes classLevel=1 (got "
                            + (klass != null && klass.has("classLevel") ? klass.get("classLevel") : "missing") + ")");
            check(saga != null && saga.has("sagaChapters") && saga.get("sagaChapters").getAsInt() == 3,
                    "Saga exposes sagaChapters=3 (got "
                            + (saga != null && saga.has("sagaChapters") ? saga.get("sagaChapters") : "missing") + ")");
            check(saga != null && counterCount(saga, "lore") == 1,
                    "Saga carries its public lore counter");
            check(klass != null && !klass.has("sagaChapters"), "Class is not tagged as a Saga");
            check(saga != null && !saga.has("classLevel"), "Saga is not tagged as a Class");
            captureFixtureIfWriting("face_down_privacy_and_level_metadata", h);
        }
    }

    private static JsonObject findFaceDownCard(JsonObject state, String playerName) {
        JsonObject p = player(state, playerName);
        if (p == null || !p.has("battlefield") || !p.get("battlefield").isJsonArray()) {
            return null;
        }
        for (JsonElement ce : p.getAsJsonArray("battlefield")) {
            if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isFaceDown")) {
                return ce.getAsJsonObject();
            }
        }
        return null;
    }

    /**
     * Gonti, Lord of Luxury exiles an opponent's card face down and lets the
     * exiler look at and play it. The exiler (A) and owner (C) both see the real
     * card face (faceDownHidden=false); the third seat (B) and a public spectator
     * snapshot stay redacted; A's priority state lists the card as playable from
     * C's exile.
     */
    private static void faceDownExileLookPermission() {
        try (RulesHarness h = RulesHarness.commanderFreeForAll("A", "B", "C")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Swamp", "Swamp", "Swamp", "Swamp", "Mountain")
                    .hand("Gonti, Lord of Luxury")
                    .targets("C", "Lightning Bolt");
            h.player("C").library("Lightning Bolt", "Lightning Bolt", "Lightning Bolt", "Lightning Bolt",
                    "Lightning Bolt", "Lightning Bolt");
            h.player("A").cast("Gonti, Lord of Luxury");
            h.run();
            check(h.invariantIssues().isEmpty(), "face-down exile invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "face-down exile harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "Gonti cast fired: " + h.unfiredActions());
            JsonObject aState = h.finalState("A");
            JsonObject bState = h.finalState("B");
            JsonObject cState = h.finalState("C");
            JsonObject aExileCard = findFaceDownCardInZone(aState, "C", "exile");
            JsonObject bExileCard = findFaceDownCardInZone(bState, "C", "exile");
            JsonObject cExileCard = findFaceDownCardInZone(cState, "C", "exile");
            check(aExileCard != null && bExileCard != null && cExileCard != null,
                    "all three seats see C's face-down exiled card entry (A=" + aExileCard
                            + " B=" + bExileCard + " C=" + cExileCard + ")");
            if (aExileCard != null && bExileCard != null && cExileCard != null) {
                check("Lightning Bolt".equals(RulesInvariants.str(aExileCard, "name"))
                                && !boolVal(aExileCard, "faceDownHidden")
                                && boolVal(aExileCard, "isFaceDown")
                                && "Instant".equals(RulesInvariants.str(aExileCard, "typeLine")),
                        "exiler (A) sees Gonti's exiled card face: " + aExileCard);
                check("Lightning Bolt".equals(RulesInvariants.str(cExileCard, "name"))
                                && !boolVal(cExileCard, "faceDownHidden"),
                        "owner (C) sees own face-down exiled card: " + cExileCard);
                check("Face-down card".equals(RulesInvariants.str(bExileCard, "name"))
                                && "Card".equals(RulesInvariants.str(bExileCard, "typeLine"))
                                && RulesInvariants.str(bExileCard, "rulesText").isEmpty()
                                && boolVal(bExileCard, "faceDownHidden"),
                        "third seat (B) sees only a hidden face-down card: " + bExileCard);
                String bJson = bExileCard.toString();
                check(!bJson.contains("Lightning") && !bJson.contains("Bolt") && !bJson.contains("Mountain"),
                        "third seat JSON leaks no identity: " + bJson);
                JsonObject mr = aExileCard.has("moveReason") && aExileCard.get("moveReason").isJsonObject()
                        ? aExileCard.getAsJsonObject("moveReason") : null;
                check(mr != null && "exiled".equals(RulesInvariants.str(mr, "kind")),
                        "library -> exile move is tagged exiled, not milled: " + mr);
                check(mr != null && "Exiled by Gonti, Lord of Luxury".equals(RulesInvariants.str(mr, "summary")),
                        "library -> exile move summary names the exiling effect: " + mr);
            }
            JsonObject pub = aState.deepCopy();
            BridgeJson.redactAllFaceDown(pub);
            JsonObject pubCard = findFaceDownCardInZone(pub, "C", "exile");
            check(pubCard != null && "Face-down card".equals(RulesInvariants.str(pubCard, "name"))
                            && boolVal(pubCard, "faceDownHidden")
                            && !pubCard.toString().contains("Lightning"),
                    "public spectator snapshot redacts the exiled face-down card: " + pubCard);
            String cId = h.id("C").toString();
            boolean sawExilePlayable = false;
            for (RulesHarness.Snapshot s : h.snapshotsFor("A")) {
                if (!s.state.has("playableObjects") || !s.state.get("playableObjects").isJsonObject()) {
                    continue;
                }
                JsonObject po = s.state.getAsJsonObject("playableObjects");
                for (Map.Entry<String, JsonElement> e : po.entrySet()) {
                    if (e.getValue() == null || !e.getValue().isJsonObject()) {
                        continue;
                    }
                    JsonObject entry = e.getValue().getAsJsonObject();
                    if ("exile".equals(RulesInvariants.str(entry, "zone"))
                            && cId.equals(RulesInvariants.str(entry, "zoneOwnerId"))) {
                        sawExilePlayable = true;
                        break;
                    }
                }
                if (sawExilePlayable) {
                    break;
                }
            }
            check(sawExilePlayable, "exiler's priority state lists Gonti's exiled card as playable from C's exile");
            captureFixtureIfWriting("face_down_exile_look_permission", h);
        }
    }

    /**
     * Staged mana payment (Brommander): two signets + one land pay a 3-cost
     * spell without auto-spending the land's mana before the signets can use it.
     * Tap land (float 1) -> tap signet A (activation {1} auto-paid from pool,
     * +1 net) -> tap signet B (+1 net) -> pool 3, spell still uncast -> confirm
     * pay. No nested "Pay {1}" prompt may appear.
     */
    private static void stagedManaPaymentSignets() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .stagedManaPayment(true)
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Boros Signet", "Dimir Signet").hand("Divination");
            h.player("A").cast("Divination");
            h.run();
            check(h.invariantIssues().isEmpty(), "staged payment invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "staged payment harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "staged payment action fired: " + h.unfiredActions());
            List<RulesHarness.Snapshot> manaSnaps = new ArrayList<>();
            for (RulesHarness.Snapshot s : h.snapshotsFor("A")) {
                if ("PLAY_MANA".equals(s.queryType)) {
                    manaSnaps.add(s);
                }
            }
            List<Integer> poolTotals = new ArrayList<>();
            boolean onlyOuterCost = true;
            List<String> messages = new ArrayList<>();
            for (RulesHarness.Snapshot s : manaSnaps) {
                poolTotals.add(poolTotal(s.state, "A"));
                messages.add(s.message);
                if (!s.message.contains("{2}{U}") || s.message.matches("^Pay \\{1\\}.*")) {
                    onlyOuterCost = false;
                }
            }
            check(manaSnaps.size() == 4, "staged payment asked PLAY_MANA for 3 taps + 1 confirm (got "
                    + manaSnaps.size() + ", pool " + poolTotals + ")");
            check(poolTotals.size() >= 4 && poolTotals.get(0) == 0 && poolTotals.get(1) == 1
                            && poolTotals.get(2) == 2 && poolTotals.get(3) == 3,
                    "floating pool grows 0 -> 1 -> 2 -> 3 before confirm (got " + poolTotals + ")");
            check(onlyOuterCost, "no nested signet activation prompt stole the outer PLAY_MANA query: " + messages);
            if (!manaSnaps.isEmpty()) {
                JsonObject firstSignet = manaSource(manaSnaps.get(0).state, "Boros Signet");
                check(firstSignet != null && firstSignet.has("affordableNow")
                                && !firstSignet.get("affordableNow").getAsBoolean(),
                        "Signet reports unaffordable with an empty pool: " + firstSignet);
                if (firstSignet != null && firstSignet.has("abilities")
                        && firstSignet.getAsJsonArray("abilities").size() > 0) {
                    JsonObject ab = firstSignet.getAsJsonArray("abilities").get(0).getAsJsonObject();
                    check("{1}".equals(RulesInvariants.str(ab, "manaCost")) && boolVal(ab, "needsMana"),
                            "Signet ability reports its {1} activation cost: " + ab);
                }
            }
            if (manaSnaps.size() > 1) {
                JsonObject afterLand = manaSource(manaSnaps.get(1).state, "Boros Signet");
                check(afterLand != null && boolVal(afterLand, "affordableNow"),
                        "Signet becomes affordable after one mana is floating: " + afterLand);
            }
            if (!manaSnaps.isEmpty()) {
                RulesHarness.Snapshot last = manaSnaps.get(manaSnaps.size() - 1);
                check(poolTotal(last.state, "A") == 3,
                        "pool still holds the full 3 floating mana on the confirm prompt before spending (got "
                                + poolTotal(last.state, "A") + ")");
            }
            JsonObject st = h.finalState("A");
            check(zoneCardNames(st, "A", "graveyard").contains("Divination"),
                    "Divination was cast and resolved after confirm (graveyard="
                            + zoneCardNames(st, "A", "graveyard") + ")");
            check(poolTotal(st, "A") == 0, "confirm spent the floating pool (left=" + poolTotal(st, "A") + ")");
            for (String nm : new String[]{"Mountain", "Boros Signet", "Dimir Signet"}) {
                JsonObject card = findCard(st, "A", "battlefield", nm);
                check(card != null && boolVal(card, "tapped"), nm + " was tapped for mana");
            }
        }
    }

    /**
     * Staged payment cancel: tap the land and one Signet (floating 2), then
     * Cancel Payment. The cast is aborted and all taps/floating mana roll back.
     */
    private static void stagedManaPaymentCancelRollsBack() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .stagedManaPayment(true)
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Mountain", "Boros Signet", "Dimir Signet").hand("Divination");
            h.player("A").cancelStagedManaAfter(2).cast("Divination");
            h.run();
            check(h.invariantIssues().isEmpty(), "staged cancel invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "staged cancel harness errors: " + h.errors());
            int manaPrompts = 0;
            boolean sawUnaffordable = false;
            boolean nestedSignetPrompt = false;
            for (RulesHarness.Snapshot s : h.snapshotsFor("A")) {
                if (!"PLAY_MANA".equals(s.queryType)) {
                    continue;
                }
                manaPrompts++;
                if (s.message.matches("^Pay \\{1\\}.*")) {
                    nestedSignetPrompt = true;
                }
                JsonObject signet = manaSource(s.state, "Boros Signet");
                if (signet != null && signet.has("affordableNow") && !boolVal(signet, "affordableNow")) {
                    sawUnaffordable = true;
                }
            }
            check(manaPrompts == 3, "two taps + cancel produced 3 outer PLAY_MANA prompts (got " + manaPrompts + ")");
            check(!nestedSignetPrompt, "cancel flow never showed a nested Pay {1} signet prompt");
            check(sawUnaffordable, "Signets are marked unaffordable with no floating mana");
            JsonObject st = h.finalState("A");
            check(handCardNames(st).contains("Divination"), "cancelled payment leaves Divination in hand");
            check(!zoneCardNames(st, "A", "graveyard").contains("Divination"),
                    "cancelled payment did not put Divination in the graveyard");
            check(poolTotal(st, "A") == 0, "cancelled payment restores an empty pool (left="
                    + poolTotal(st, "A") + ")");
            for (String nm : new String[]{"Mountain", "Boros Signet", "Dimir Signet"}) {
                JsonObject card = findCard(st, "A", "battlefield", nm);
                check(card != null && !boolVal(card, "tapped"), nm + " stays untapped after cancel");
            }
        }
    }

    /**
     * Resolve All (b15+): using PASS_PRIORITY_UNTIL_STACK_RESOLVED while Raise
     * the Alarm is on the stack must carry through the spell resolving, the
     * new ETB triggers created by the Soldier tokens, and the resulting
     * lifegain/Pridemate triggers without returning to A's priority while the
     * stack is still non-empty. A final priority window arrives once empty.
     */
    private static void resolveAllPersistsThroughNewTriggers() {
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer("A")
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").battlefield("Plains", "Plains", "Soul Warden", "Ajani's Pridemate")
                    .hand("Raise the Alarm")
                    .ask("soul warden", true)
                    .ask("gain", true)
                    .ask("life", true);
            h.player("A").cast("Raise the Alarm");
            h.player("A").resolveAll().when(w -> w.stackContains("Raise the Alarm"));
            h.run();
            check(h.invariantIssues().isEmpty(), "resolve all invariants: " + h.invariantIssues());
            check(h.errors().isEmpty(), "resolve all harness errors: " + h.errors());
            check(h.unfiredActions().isEmpty(), "resolve all action fired: " + h.unfiredActions());
            int stackPriorityPromptsForA = 0;
            for (RulesHarness.Snapshot s : h.snapshotsFor("A")) {
                if (!"SELECT".equals(s.queryType)) {
                    continue;
                }
                if (s.state.has("stack") && s.state.get("stack").isJsonArray()
                        && s.state.getAsJsonArray("stack").size() > 0) {
                    stackPriorityPromptsForA++;
                }
            }
            check(stackPriorityPromptsForA == 1,
                    "one Resolve All skipped every later non-empty-stack priority prompt for A (got "
                            + stackPriorityPromptsForA + ")");
            JsonObject st = h.finalState("A");
            check(life(st, "A") == 42, "two Soul Warden triggers still resolved (A at " + life(st, "A") + ")");
            int soldierTokens = 0;
            JsonObject sa = player(st, "A");
            if (sa != null && sa.has("battlefield")) {
                for (JsonElement ce : sa.getAsJsonArray("battlefield")) {
                    if (ce.isJsonObject() && boolVal(ce.getAsJsonObject(), "isToken")
                            && RulesInvariants.str(ce.getAsJsonObject(), "name").toLowerCase(java.util.Locale.ROOT).contains("soldier")) {
                        soldierTokens++;
                    }
                }
            }
            check(soldierTokens == 2, "two Soldier tokens were created (got " + soldierTokens + ")");
            JsonObject pridemate = findCard(st, "A", "battlefield", "Ajani's Pridemate");
            check(pridemate != null
                            && "4".equals(RulesInvariants.str(pridemate, "power"))
                            && "4".equals(RulesInvariants.str(pridemate, "toughness")),
                    "Pridemate still received both +1/+1 counters"
                            + (pridemate != null ? " (is " + RulesInvariants.str(pridemate, "power") + "/"
                            + RulesInvariants.str(pridemate, "toughness") + ")" : ""));
            JsonObject stackAfter = st.has("stack") && st.get("stack").isJsonArray()
                    ? new JsonObject() : new JsonObject();
            check(st.has("stack") && st.get("stack").isJsonArray() && st.getAsJsonArray("stack").size() == 0,
                    "stack is empty at the final state");
        }
    }

    private static int poolTotal(JsonObject state, String playerName) {
        JsonObject p = player(state, playerName);
        if (p == null || !p.has("manaPool") || !p.get("manaPool").isJsonObject()) {
            return -1;
        }
        JsonObject pool = p.getAsJsonObject("manaPool");
        int total = 0;
        for (String key : new String[]{"white", "blue", "black", "red", "green", "colorless"}) {
            total += pool.has(key) ? pool.get(key).getAsInt() : 0;
        }
        return total;
    }

    private static JsonObject manaSource(JsonObject state, String name) {
        if (state == null || !state.has("manaSources") || !state.get("manaSources").isJsonArray()) {
            return null;
        }
        for (JsonElement e : state.getAsJsonArray("manaSources")) {
            if (e.isJsonObject() && nameEquals(RulesInvariants.str(e.getAsJsonObject(), "name"), name)) {
                return e.getAsJsonObject();
            }
        }
        return null;
    }

    private static JsonObject findFaceDownCardInZone(JsonObject state, String playerName, String zone) {
        JsonObject p = player(state, playerName);
        if (p == null || !p.has(zone) || !p.get(zone).isJsonArray()) {
            return null;
        }
        for (JsonElement ce : p.getAsJsonArray(zone)) {
            if (ce.isJsonObject()) {
                JsonObject c = ce.getAsJsonObject();
                if (boolVal(c, "isFaceDown")) {
                    return c;
                }
            }
        }
        return null;
    }

    private static boolean nameEquals(String a, String b) {
        return a != null && b != null && a.equals(b);
    }

    private static Set<String> playableKeys(JsonObject state) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (state != null && state.has("playableObjects") && state.get("playableObjects").isJsonObject()) {
            out.addAll(state.getAsJsonObject("playableObjects").keySet());
        }
        return out;
    }

    private static List<String> handCardNames(JsonObject state) {
        List<String> out = new ArrayList<>();
        if (state == null || !state.has("myHand") || !state.get("myHand").isJsonArray()) {
            return out;
        }
        for (JsonElement ce : state.getAsJsonArray("myHand")) {
            if (ce.isJsonObject()) {
                out.add(RulesInvariants.str(ce.getAsJsonObject(), "name"));
            }
        }
        return out;
    }

    private static String handCardId(JsonObject state, String name) {
        if (state == null || !state.has("myHand") || !state.get("myHand").isJsonArray()) {
            return null;
        }
        for (JsonElement ce : state.getAsJsonArray("myHand")) {
            if (ce.isJsonObject()) {
                JsonObject c = ce.getAsJsonObject();
                if (name.equals(RulesInvariants.str(c, "name"))) {
                    return RulesInvariants.str(c, "id");
                }
            }
        }
        return null;
    }

    private static void runScenario(String name, Runnable body) {
        System.out.println("[scenario] " + name);
        int beforeChecks = checks;
        int beforeFailed = failed;
        try {
            body.run();
        } catch (Throwable t) {
            check(false, name + " threw " + t);
            t.printStackTrace(System.out);
        }
        System.out.println("  " + (checks - beforeChecks) + " checks, " + (failed - beforeFailed) + " failed");
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
            failures.add(label);
        }
    }

    private static int countOf(List<String> list, String value) {
        int n = 0;
        for (String s : list) {
            if (value.equals(s)) {
                n++;
            }
        }
        return n;
    }

    private static int counterCount(JsonObject card, String namePart) {
        if (card == null || !card.has("counters") || !card.get("counters").isJsonArray()) {
            return 0;
        }
        int total = 0;
        for (JsonElement ce : card.getAsJsonArray("counters")) {
            if (!ce.isJsonObject()) {
                continue;
            }
            JsonObject co = ce.getAsJsonObject();
            String nm = RulesInvariants.str(co, "name");
            if (nm != null && nm.contains(namePart)) {
                total += Math.max(0, intVal(co, "count"));
            }
        }
        return total;
    }

    // ------------------------------------------------------------------
    // JSON helpers
    // ------------------------------------------------------------------

    private static int intVal(JsonObject o, String key) {
        return o != null && o.has(key) ? o.get(key).getAsInt() : Integer.MIN_VALUE;
    }

    private static JsonObject player(JsonObject state, String name) {
        if (state == null || !state.has("players")) {
            return null;
        }
        for (JsonElement pe : state.getAsJsonArray("players")) {
            if (!pe.isJsonObject()) {
                continue;
            }
            JsonObject p = pe.getAsJsonObject();
            if (name.equals(RulesInvariants.str(p, "name"))) {
                return p;
            }
        }
        return null;
    }

    private static int life(JsonObject state, String name) {
        JsonObject p = player(state, name);
        return p != null && p.has("life") ? p.get("life").getAsInt() : Integer.MIN_VALUE;
    }

    private static boolean boolVal(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
    }

    private static List<String> stringList(JsonObject o, String key) {
        List<String> out = new ArrayList<>();
        if (o == null || !o.has(key) || !o.get(key).isJsonArray()) {
            return out;
        }
        for (JsonElement e : o.getAsJsonArray(key)) {
            if (e.isJsonPrimitive()) {
                out.add(e.getAsString());
            }
        }
        return out;
    }

    private static JsonObject findCard(JsonObject state, String playerName, String zone, String cardName) {
        JsonObject p = player(state, playerName);
        if (p == null || !p.has(zone) || !p.get(zone).isJsonArray()) {
            return null;
        }
        for (JsonElement ce : p.getAsJsonArray(zone)) {
            if (ce.isJsonObject() && cardName.equals(RulesInvariants.str(ce.getAsJsonObject(), "name"))) {
                return ce.getAsJsonObject();
            }
        }
        return null;
    }

    private static JsonObject moveReason(JsonObject state, String playerName, String zone, String cardName) {
        JsonObject c = findCard(state, playerName, zone, cardName);
        if (c == null || !c.has("moveReason") || !c.get("moveReason").isJsonObject()) {
            return null;
        }
        return c.getAsJsonObject("moveReason");
    }

    private static List<String> zoneCardNames(JsonObject state, String playerName, String zone) {
        List<String> out = new ArrayList<>();
        JsonObject p = player(state, playerName);
        if (p == null || !p.has(zone) || !p.get(zone).isJsonArray()) {
            return out;
        }
        for (JsonElement ce : p.getAsJsonArray(zone)) {
            if (ce.isJsonObject()) {
                out.add(RulesInvariants.str(ce.getAsJsonObject(), "name"));
            }
        }
        return out;
    }

    private static List<String> stackNames(JsonObject state) {
        List<String> out = new ArrayList<>();
        if (state == null || !state.has("stack") || !state.get("stack").isJsonArray()) {
            return out;
        }
        for (JsonElement se : state.getAsJsonArray("stack")) {
            if (se.isJsonObject()) {
                out.add(RulesInvariants.str(se.getAsJsonObject(), "name"));
            }
        }
        return out;
    }
}
