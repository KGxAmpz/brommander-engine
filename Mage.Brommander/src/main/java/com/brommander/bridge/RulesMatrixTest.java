package com.brommander.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import mage.cards.repository.CardScanner;
import mage.constants.PhaseStep;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Seeded deterministic rules matrix: each game derives its parameters from a
 * fixed seed, runs a real XMage scenario through {@link RulesHarness}, checks
 * rules outcomes plus the same invariants as RulesScenarioTest, and reports
 * one summary line per game so failures are reproducible by seed.
 *
 * <p>Usage from {@code bridge/}:</p>
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.RulesMatrixTest
 *   mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.RulesMatrixTest -Dexec.args="--seed=42 --games=20"
 * </pre>
 */
public final class RulesMatrixTest {

    private static int checks = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();

    private RulesMatrixTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== RULES MATRIX TEST ==");
        long seed = 20261227L;
        int games = 12;
        for (String a : args) {
            if (a.startsWith("--seed=")) {
                seed = Long.parseLong(a.substring("--seed=".length()));
            } else if (a.startsWith("--games=")) {
                games = Integer.parseInt(a.substring("--games=".length()));
            }
        }
        System.out.println("matrix seed=" + seed + " games=" + games);
        CardScanner.scan(new ArrayList<>());

        long started = System.nanoTime();
        int gameFailuresBefore = failed;
        for (int i = 0; i < games; i++) {
            long gameSeed = mixSeed(seed, i);
            Random rnd = new Random(gameSeed);
            int kind = rnd.nextInt(4);
            boolean aStarts = rnd.nextBoolean();
            int life = 10 + rnd.nextInt(31); // 10..40
            int beforeChecks = checks;
            int beforeFailed = failed;
            String kindName;
            try {
                switch (kind) {
                    case 0:
                        kindName = "bolt_duel";
                        gameBoltDuel(gameSeed, aStarts, life);
                        break;
                    case 1:
                        kindName = "shock_sba";
                        gameShockSba(gameSeed, aStarts, life);
                        break;
                    case 2:
                        kindName = "lethal_bolt";
                        lethalBolt(gameSeed, aStarts, 1 + rnd.nextInt(3));
                        break;
                    default:
                        kindName = "commander_cast";
                        gameCommanderCast(gameSeed, aStarts, life);
                        break;
                }
            } catch (Throwable t) {
                kindName = "kind" + kind;
                check(false, "game " + i + " seed=" + gameSeed + " threw " + t);
                t.printStackTrace(System.out);
            }
            boolean ok = failed == beforeFailed;
            System.out.println("  " + (ok ? "ok  " : "FAIL") + " game=" + i + " seed=" + gameSeed
                    + " kind=" + kindName + " checks=" + (checks - beforeChecks));
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        System.out.println("matrix wall=" + elapsedMs + "ms failures=" + (failed - gameFailuresBefore));
        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        for (String f : failures) {
            System.out.println("  FAIL: " + f);
        }
        if (failed > 0) {
            System.out.println("RULES MATRIX TEST FAILED");
            System.exit(1);
        }
        System.out.println("RULES MATRIX TEST PASSED");
        System.exit(0);
    }

    private static void gameBoltDuel(long gameSeed, boolean aStarts, int life) {
        String caster = aStarts ? "A" : "B";
        String target = aStarts ? "B" : "A";
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer(caster)
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").life(life);
            h.player("B").life(life);
            h.player(caster).battlefield("Mountain").hand("Lightning Bolt").targets(target);
            h.player(caster).cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), gameSeed + ": invariants " + h.invariantIssues());
            check(h.errors().isEmpty(), gameSeed + ": errors " + h.errors());
            check(h.unfiredActions().isEmpty(), gameSeed + ": unfired " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(lifeOf(st, target) == life - 3, gameSeed + ": target life " + (life - 3) + " got " + lifeOf(st, target));
            check(lifeOf(st, caster) == life, gameSeed + ": caster life unchanged");
            check(zoneNames(st, caster, "graveyard").contains("Lightning Bolt"), gameSeed + ": Bolt in graveyard");
        }
    }

    private static void gameShockSba(long gameSeed, boolean aStarts, int life) {
        String caster = aStarts ? "A" : "B";
        String target = aStarts ? "B" : "A";
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer(caster)
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").life(life);
            h.player("B").life(life);
            h.player(caster).battlefield("Mountain").hand("Shock").targets("Grizzly Bears");
            h.player(target).battlefield("Grizzly Bears");
            h.player(caster).cast("Shock");
            h.run();
            check(h.invariantIssues().isEmpty(), gameSeed + ": invariants " + h.invariantIssues());
            check(h.errors().isEmpty(), gameSeed + ": errors " + h.errors());
            check(h.unfiredActions().isEmpty(), gameSeed + ": unfired " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneNames(st, target, "graveyard").contains("Grizzly Bears"), gameSeed + ": Bears died to Shock");
            check(lifeOf(st, caster) == life && lifeOf(st, target) == life, gameSeed + ": life totals unchanged");
        }
    }

    private static void lethalBolt(long gameSeed, boolean aStarts, int targetLife) {
        String caster = aStarts ? "A" : "B";
        String target = aStarts ? "B" : "A";
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer(caster)
                .stopOn(3, PhaseStep.UNTAP)) {
            h.player(target).life(targetLife);
            h.player(caster).battlefield("Mountain").hand("Lightning Bolt").targets(target);
            h.player(caster).cast("Lightning Bolt");
            h.run();
            check(h.invariantIssues().isEmpty(), gameSeed + ": invariants " + h.invariantIssues());
            check(h.errors().isEmpty(), gameSeed + ": errors " + h.errors());
            check(h.endedNaturally(), gameSeed + ": game ended naturally");
            check(h.game().getPlayer(h.id(caster)).hasWon(), gameSeed + ": caster won");
            check(h.game().getPlayer(h.id(target)).hasLost(), gameSeed + ": target lost");
            JsonObject st = h.finalState("A");
            check(st.has("gameOver") && st.get("gameOver").getAsBoolean(), gameSeed + ": gameOver=true");
        }
    }

    private static void gameCommanderCast(long gameSeed, boolean aStarts, int life) {
        String caster = aStarts ? "A" : "B";
        try (RulesHarness h = RulesHarness.commanderDuel("A", "B")
                .startingPlayer(caster)
                .stopOn(1, PhaseStep.POSTCOMBAT_MAIN)) {
            h.player("A").life(life);
            h.player("B").life(life);
            h.player(caster).command("Isamaru, Hound of Konda").battlefield("Plains");
            h.player(caster).cast("Isamaru, Hound of Konda");
            h.run();
            check(h.invariantIssues().isEmpty(), gameSeed + ": invariants " + h.invariantIssues());
            check(h.errors().isEmpty(), gameSeed + ": errors " + h.errors());
            check(h.unfiredActions().isEmpty(), gameSeed + ": unfired " + h.unfiredActions());
            JsonObject st = h.finalState("A");
            check(zoneNames(st, caster, "battlefield").contains("Isamaru, Hound of Konda"),
                    gameSeed + ": commander cast onto battlefield");
            check(zoneNames(st, caster, "command").isEmpty(), gameSeed + ": command zone empty");
            JsonObject perm = findCard(st, caster, "battlefield", "Isamaru, Hound of Konda");
            check(perm != null && perm.has("isCommander") && perm.get("isCommander").getAsBoolean(),
                    gameSeed + ": commander flag set");
        }
    }

    /** SplitMix64-derived per-game seed so consecutive game indices vary all parameters. */
    static long mixSeed(long base, int index) {
        long z = base + 0x9E3779B97F4A7C15L * (index + 1L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
            failures.add(label);
        }
    }

    private static JsonObject player(JsonObject state, String name) {
        if (state == null || !state.has("players")) {
            return null;
        }
        for (JsonElement pe : state.getAsJsonArray("players")) {
            if (pe.isJsonObject() && name.equals(RulesInvariants.str(pe.getAsJsonObject(), "name"))) {
                return pe.getAsJsonObject();
            }
        }
        return null;
    }

    private static int lifeOf(JsonObject state, String name) {
        JsonObject p = player(state, name);
        return p != null && p.has("life") ? p.get("life").getAsInt() : Integer.MIN_VALUE;
    }

    private static List<String> zoneNames(JsonObject state, String playerName, String zone) {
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
}
