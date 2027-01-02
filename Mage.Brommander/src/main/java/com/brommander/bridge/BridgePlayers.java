package com.brommander.bridge;

import mage.players.net.SkipPrioritySteps;
import mage.players.net.UserData;
import mage.players.net.UserSkipPrioritySteps;

/**
 * Shared per-player XMage settings for the bridge's human seats.
 *
 * XMage's default human "skip priority steps" config silently bypasses steps
 * such as Upkeep, Draw, Begin Combat, End of Combat and End Step before the
 * game ever asks the player. For competitive play those windows matter (for
 * example casting an instant at the opponent's End Step or acting at Begin
 * Combat). The bridge enables every priority step so the Godot client's
 * auto-pass modes (SMART / STRICT / OFF) are the single place that decides
 * which windows to skip.
 */
final class BridgePlayers {

    private BridgePlayers() {
    }

    static UserData userData() {
        UserData userData = UserData.getDefaultUserDataView();
        // Brommander's Resolve All is intentionally persistent: one action
        // keeps passing priority until the stack is truly empty, including
        // triggers created while earlier spells/abilities resolve. Real
        // choices (targets, modes, optional triggers, trigger order) still
        // prompt normally.
        userData.setAutoOrderTrigger(true);
        try {
            UserSkipPrioritySteps userSteps = userData.getUserSkipPrioritySteps();
            if (userSteps != null) {
                userSteps.setStopOnStackNewObjects(false);
                for (SkipPrioritySteps steps : new SkipPrioritySteps[]{userSteps.getYourTurn(), userSteps.getOpponentTurn()}) {
                    if (steps == null) {
                        continue;
                    }
                    steps.setUpkeep(true);
                    steps.setDraw(true);
                    steps.setMain1(true);
                    steps.setBeforeCombat(true);
                    steps.setEndOfCombat(true);
                    steps.setMain2(true);
                    steps.setEndOfTurn(true);
                }
            }
        } catch (Throwable ignore) {
        }
        return userData;
    }
}
