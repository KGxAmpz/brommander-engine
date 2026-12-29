package com.brommander.bridge;

import mage.cards.CardsImpl;
import mage.constants.Outcome;
import mage.filter.FilterCard;
import mage.game.Game;
import mage.game.mulligan.LondonMulligan;
import mage.players.Player;
import mage.target.Target;
import mage.target.common.TargetCardInHand;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * London mulligan with one free mulligan (Commander default), identical in
 * rules to XMage's LondonMulligan except opening hands keep their draw order.
 *
 * <p>XMage's stock {@code Mulligan.drawHand} sorts every new hand (lands first,
 * then spells by mana value/name), which makes every opening hand present in
 * the same rigid shape and hides the shuffled draw order. Players should see
 * the seven cards in the order they were drawn, like a physical opening hand;
 * hand interactions are order-independent.</p>
 */
public final class BridgeLondonMulligan extends LondonMulligan {

    private final Map<UUID, Integer> openingHandSizes = new HashMap<>();
    private final Map<UUID, Integer> startingHandSizes = new HashMap<>();

    public BridgeLondonMulligan(int freeMulligans) {
        super(freeMulligans);
    }

    @Override
    public void executeMulliganPhase(Game game, int startingHandSize) {
        for (UUID playerId : game.getState().getPlayerList(game.getStartingPlayerId())) {
            openingHandSizes.put(playerId, startingHandSize);
            startingHandSizes.put(playerId, startingHandSize);
        }
        super.executeMulliganPhase(game, startingHandSize);
    }

    @Override
    public void drawHand(int numCards, Player player, Game game) {
        // Draw in shuffled order; do NOT sort like XMage's Mulligan.drawHand.
        player.drawCards(numCards, null, game);
    }

    @Override
    public int mulliganDownTo(Game game, UUID playerId) {
        int deduction = 1;
        if (freeMulligans > 0) {
            if (usedFreeMulligans.containsKey(playerId)) {
                int used = usedFreeMulligans.get(playerId);
                if (used < freeMulligans) {
                    deduction = 0;
                }
            } else {
                deduction = 0;
            }
        }
        Integer base = openingHandSizes.get(playerId);
        return (base == null ? 0 : base) - deduction;
    }

    @Override
    public boolean canTakeMulligan(Game game, Player player) {
        Integer size = openingHandSizes.get(player.getId());
        return super.canTakeMulligan(game, player) && size != null && size > 0;
    }

    @Override
    public void mulligan(Game game, UUID playerId) {
        Player player = game.getPlayer(playerId);
        int numCards = startingHandSizes.get(playerId);
        // Return the whole hand to the shuffled library before drawing a fresh hand.
        player.getLibrary().addAll(player.getHand().getCards(game), game);
        player.getHand().clear();
        player.shuffleLibrary(null, game);
        int deduction = 1;
        if (freeMulligans > 0) {
            if (usedFreeMulligans.containsKey(playerId)) {
                int used = usedFreeMulligans.get(playerId);
                if (used < freeMulligans) {
                    deduction = 0;
                    usedFreeMulligans.put(playerId, used + 1);
                }
            } else {
                deduction = 0;
                usedFreeMulligans.put(playerId, 1);
            }
        }
        int current = openingHandSizes.get(playerId);
        openingHandSizes.put(playerId, current - deduction);
        int newHandSize = openingHandSizes.get(playerId);
        if (deduction == 0) {
            game.informPlayers(player.getLogName() + " mulligans for free.");
        } else {
            game.informPlayers(player.getLogName() + " mulligans down to " + newHandSize
                    + (newHandSize == 1 ? " card" : " cards"));
        }
        drawHand(numCards, player, game);
    }

    @Override
    public void endMulligan(Game game, UUID playerId) {
        Player player = game.getPlayer(playerId);
        int owed = startingHandSizes.get(playerId) - openingHandSizes.get(playerId);
        while (owed > 0 && player.canRespond() && !player.getHand().isEmpty()) {
            Target target = new TargetCardInHand(new FilterCard("card (" + owed
                    + " more) to put on the bottom of your library"));
            player.chooseTarget(Outcome.Discard, target, null, game);
            player.putCardsOnBottomOfLibrary(new CardsImpl(target.getTargets()), game, null, true);
            owed--;
        }
    }

    @Override
    public BridgeLondonMulligan copy() {
        // Mulligan state is only used during the opening mulligan phase; turn
        // snapshots/rollbacks copy the mulligan object after that phase.
        return new BridgeLondonMulligan(freeMulligans);
    }
}
