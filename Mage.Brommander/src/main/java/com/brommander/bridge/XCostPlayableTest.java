package com.brommander.bridge;

import mage.Mana;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbility;
import mage.abilities.SpellAbility;
import mage.abilities.costs.mana.ManaCosts;
import mage.abilities.costs.mana.ManaCostsImpl;
import mage.abilities.mana.ManaOptions;
import mage.cards.Card;
import mage.cards.CardSetInfo;
import mage.cards.f.Fireball;
import mage.cards.l.LightningBolt;
import mage.cards.w.WalkingBallista;
import mage.constants.ColoredManaSymbol;
import mage.constants.Rarity;

import java.util.UUID;

/**
 * Focused self-test for the X-cost "is this actually castable?" filter that
 * keeps Walking Ballista (and other {X} spells) out of the bridge's
 * playableObjects list when only X=0 is payable.
 *
 * <p>Runs without an XMage game: real card objects supply the spell abilities
 * and {@link BridgeJson#xCostAffordable} is checked against hand-built
 * available-mana options.</p>
 */
public final class XCostPlayableTest {

    private static int checks = 0;
    private static int failed = 0;

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
        }
        System.out.println((ok ? "  ok   " : "  FAIL ") + label);
    }

    private static SpellAbility spellOf(Card card) {
        for (Ability ab : card.getAbilities()) {
            if (ab instanceof SpellAbility) {
                return (SpellAbility) ab;
            }
        }
        throw new IllegalStateException("No spell ability on " + card.getName());
    }

    private static ManaCosts<?> costs(SpellAbility spell) {
        ManaCosts<?> c = spell.getManaCostsToPay();
        return c != null && c.containsX() ? c : spell.getManaCosts();
    }

    private static CardSetInfo info(String name) {
        return new CardSetInfo(name, "TST", "1", Rarity.COMMON);
    }

    /** One combined pool option (ManaOptions.addMana adds into each option). */
    private static ManaOptions options(Mana... list) {
        ManaOptions o = new ManaOptions();
        for (Mana m : list) {
            o.addMana(m);
        }
        return o;
    }

    /** Separate, non-combined options (as conditional mana can produce). */
    private static ManaOptions separate(Mana... list) {
        ManaOptions o = new ManaOptions();
        for (Mana m : list) {
            o.add(m);
        }
        return o;
    }

    public static void main(String[] args) {
        System.out.println("== XCostPlayableTest: X spells must be payable for X >= 1 ==");

        // --- Walking Ballista ({X}{X}) ----------------------------------------
        WalkingBallista ballista = new WalkingBallista(UUID.randomUUID(), info("Walking Ballista"));
        SpellAbility ballistaSpell = spellOf(ballista);
        ManaCosts<?> ballistaCosts = costs(ballistaSpell);
        check(ballistaCosts != null && ballistaCosts.containsX(), "Walking Ballista's spell cost contains X");
        check(ballistaCosts != null && ballistaCosts.getVariableCosts().size() == 1
                        && ((mage.abilities.costs.mana.VariableManaCost) ballistaCosts.getVariableCosts().get(0)).getXInstancesCount() == 2,
                "Walking Ballista costs {X}{X} (two mana per X)");
        check(!BridgeJson.xCostAffordable(ballistaCosts, null),
                "Ballista is not castable with no available mana (null options)");
        check(!BridgeJson.xCostAffordable(ballistaCosts, new ManaOptions()),
                "Ballista is not castable with an empty mana pool");
        check(!BridgeJson.xCostAffordable(ballistaCosts, options(new Mana(ColoredManaSymbol.R, 1))),
                "Ballista with one red mana cannot pay {X}{X} at X=1");
        check(!BridgeJson.xCostAffordable(ballistaCosts, separate(new Mana(ColoredManaSymbol.G, 1), new Mana(ColoredManaSymbol.W, 1))),
                "Ballista is not castable when no single option covers {2} (separate G and W options)");
        check(BridgeJson.xCostAffordable(ballistaCosts, options(new Mana(ColoredManaSymbol.G, 1), new Mana(ColoredManaSymbol.W, 1))),
                "Ballista is castable with a combined pool of G + W (two lands)");
        check(BridgeJson.xCostAffordable(ballistaCosts, options(new Mana(ColoredManaSymbol.R, 2))),
                "Ballista with two red mana is castable at X=1");
        Mana colorless2 = new Mana();
        colorless2.setColorless(2);
        check(BridgeJson.xCostAffordable(ballistaCosts, options(colorless2)),
                "Ballista with two colorless mana (Sol Ring) is castable at X=1");

        // --- Fireball ({X}{R}) ------------------------------------------------
        Fireball fireball = new Fireball(UUID.randomUUID(), info("Fireball"));
        ManaCosts<?> fireballCosts = costs(spellOf(fireball));
        check(fireballCosts != null && fireballCosts.containsX(), "Fireball's spell cost contains X");
        check(!BridgeJson.xCostAffordable(fireballCosts, null), "Fireball is not castable with no mana");
        check(!BridgeJson.xCostAffordable(fireballCosts, options(new Mana(ColoredManaSymbol.R, 1))),
                "Fireball with only {R} cannot pay {X}{R} at X=1");
        Mana redPlusColorless = new Mana(ColoredManaSymbol.R, 1);
        redPlusColorless.setColorless(1);
        check(BridgeJson.xCostAffordable(fireballCosts, options(redPlusColorless)),
                "Fireball with {R} + one more mana is castable at X=1");
        Mana greenPlusColorless = new Mana(ColoredManaSymbol.G, 1);
        greenPlusColorless.setColorless(1);
        check(!BridgeJson.xCostAffordable(fireballCosts, options(greenPlusColorless)),
                "Fireball with {G} + one colorless cannot pay the red pip");

        // --- Multi-color X card (Hydroid Krasis {X}{G}{U}) ---------------------
        CardSetInfo krasisInfo = info("Hydroid Krasis");
        mage.cards.h.HydroidKrasis krasis = new mage.cards.h.HydroidKrasis(UUID.randomUUID(), krasisInfo);
        ManaCosts<?> krasisCosts = costs(spellOf(krasis));
        check(krasisCosts != null && krasisCosts.containsX(), "Hydroid Krasis's spell cost contains X");
        check(!BridgeJson.xCostAffordable(krasisCosts, options(new Mana(ColoredManaSymbol.G, 1), new Mana(ColoredManaSymbol.U, 1))),
                "Hydroid Krasis with only {G}{U} cannot pay {X}{G}{U} at X=1");
        Mana gu = new Mana(ColoredManaSymbol.G, 1);
        gu.add(new Mana(ColoredManaSymbol.U, 1));
        gu.add(new Mana(ColoredManaSymbol.R, 1));
        check(BridgeJson.xCostAffordable(krasisCosts, options(gu)),
                "Hydroid Krasis with {G}{U} + one more mana is castable at X=1");

        // --- Non-X spells are untouched ----------------------------------------
        LightningBolt bolt = new LightningBolt(UUID.randomUUID(), info("Lightning Bolt"));
        ManaCosts<?> boltCosts = spellOf(bolt).getManaCosts();
        check(boltCosts != null && !boltCosts.containsX(), "Lightning Bolt's cost has no X");
        check(BridgeJson.xCostAffordable(boltCosts, null), "Non-X spells always pass the X-cost filter");

        // --- Generic {X}{3} style cost via ManaCostsImpl ------------------------
        ManaCostsImpl<?> xThree = new ManaCostsImpl<>("{X}{3}");
        check(xThree.containsX(), "ManaCostsImpl {X}{3} reports containsX");
        check(!BridgeJson.xCostAffordable(xThree, options(new Mana(ColoredManaSymbol.R, 3))),
                "{X}{3} is not castable at X=1 with only three mana");
        check(BridgeJson.xCostAffordable(xThree, options(new Mana(ColoredManaSymbol.R, 4))),
                "{X}{3} is castable at X=1 with four mana");

        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
