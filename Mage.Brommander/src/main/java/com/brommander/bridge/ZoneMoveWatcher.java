package com.brommander.bridge;

import mage.MageObject;
import mage.abilities.Ability;
import mage.abilities.effects.Effect;
import mage.abilities.effects.ReplacementEffect;
import mage.cards.Card;
import mage.constants.WatcherScope;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.events.DamagedPermanentEvent;
import mage.game.events.GameEvent;
import mage.game.events.ZoneChangeEvent;
import mage.game.permanent.Permanent;
import mage.watchers.Watcher;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Remembers why a card last entered a public graveyard or exile zone so the
 * bridge can expose a small "Destroyed by Shock" / "Exiled by Rest in Peace"
 * tag next to the card.
 *
 * <p>Stored as a game Watcher so XMage copies it with turn snapshots: Undo
 * This Turn and Rewind Turn restore provenance automatically with the rest of
 * the game state.</p>
 */
public final class ZoneMoveWatcher extends Watcher {

    public static final class MoveInfo implements Serializable {
        private static final long serialVersionUID = 1L;
        public String kind = "";
        public String sourceId = "";
        public String sourceName = "";
        public String byPlayerId = "";
        public String detail = "";
        public String fromZone = "";
        public String toZone = "";
        public String summary = "";
        public int turn;
        public String step = "";
    }

    // Stored as nested HashMaps of Strings so XMage's reflective Watcher copy
    // (CardUtil.deepCopyObject) can snapshot/restore state without custom types.
    private HashMap<UUID, HashMap<String, String>> moves = new HashMap<>();
    private HashMap<UUID, HashMap<String, String>> lastDamage = new HashMap<>();
    // Sacrifice/destroy events fire right around the (deferred) zone-change
    // event, sometimes before the watcher sees the move itself.
    private HashMap<UUID, HashMap<String, String>> pendingActions = new HashMap<>();

    public ZoneMoveWatcher() {
        super(WatcherScope.GAME);
    }

    /** Installs a fresh provenance watcher on a game before it starts. */
    public static void install(Game game) {
        if (game != null && game.getState() != null) {
            game.getState().addWatcher(new ZoneMoveWatcher());
        }
    }

    public MoveInfo getMove(UUID cardId) {
        try {
            if (cardId == null || moves == null) {
                return null;
            }
            HashMap<String, String> raw = moves.get(cardId);
            if (raw == null) {
                return null;
            }
            MoveInfo info = new MoveInfo();
            info.kind = raw.getOrDefault("kind", "");
            info.sourceId = raw.getOrDefault("sourceId", "");
            info.sourceName = raw.getOrDefault("sourceName", "");
            info.byPlayerId = raw.getOrDefault("byPlayerId", "");
            info.detail = raw.getOrDefault("detail", "");
            info.fromZone = raw.getOrDefault("fromZone", "");
            info.toZone = raw.getOrDefault("toZone", "");
            info.summary = raw.getOrDefault("summary", "");
            info.step = raw.getOrDefault("step", "");
            try {
                info.turn = Integer.parseInt(raw.getOrDefault("turn", "0"));
            } catch (NumberFormatException ignore) {
            }
            return info;
        } catch (Throwable t) {
            return null;
        }
    }

    private static HashMap<String, String> moveMap(MoveInfo info) {
        HashMap<String, String> map = new HashMap<>();
        map.put("kind", nonNull(info.kind));
        map.put("sourceId", nonNull(info.sourceId));
        map.put("sourceName", nonNull(info.sourceName));
        map.put("byPlayerId", nonNull(info.byPlayerId));
        map.put("detail", nonNull(info.detail));
        map.put("fromZone", nonNull(info.fromZone));
        map.put("toZone", nonNull(info.toZone));
        map.put("summary", nonNull(info.summary));
        map.put("step", nonNull(info.step));
        map.put("turn", String.valueOf(info.turn));
        return map;
    }

    private void putMove(UUID cardId, MoveInfo info) {
        moves.put(cardId, moveMap(info));
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private void putDamage(UUID target, String sourceId, String sourceName, boolean combat) {
        HashMap<String, String> map = new HashMap<>();
        map.put("sourceId", nonNull(sourceId));
        map.put("sourceName", nonNull(sourceName));
        map.put("combat", combat ? "true" : "false");
        lastDamage.put(target, map);
    }

    @Override
    public void watch(GameEvent event, Game game) {
        if (event == null || game == null || game.isSimulation()) {
            return;
        }
        // Provenance is optional telemetry: never let a watcher bug escape
        // into XMage's rules engine. Degrade to "no tag" and keep the game alive.
        try {
            // Test-only fault injection: -Dbrommander.fault=watcher proves the
            // optional provenance watcher can never crash the rules engine.
            if ("watcher".equals(System.getProperty("brommander.fault"))) {
                throw new IllegalStateException("Injected watcher failure (test)");
            }
            if (moves == null) {
                moves = new HashMap<>();
            }
            if (lastDamage == null) {
                lastDamage = new HashMap<>();
            }
            if (pendingActions == null) {
                pendingActions = new HashMap<>();
            }
            switch (event.getType()) {
                case DAMAGED_PERMANENT:
                    if (event instanceof DamagedPermanentEvent) {
                        DamagedPermanentEvent d = (DamagedPermanentEvent) event;
                        UUID target = d.getTargetId();
                        if (target != null) {
                            putDamage(target, d.getSourceId() != null ? d.getSourceId().toString() : "",
                                    resolveSourceName(game, d.getSourceId()), d.isCombatDamage());
                        }
                    }
                    break;
                case ZONE_CHANGE:
                    if (event instanceof ZoneChangeEvent) {
                        onZoneChange((ZoneChangeEvent) event, game);
                    }
                    break;
                case SACRIFICED_PERMANENT:
                case DESTROYED_PERMANENT:
                    onPostMoveEvent(event, game);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            org.apache.log4j.Logger.getLogger(ZoneMoveWatcher.class)
                    .warn("ZoneMoveWatcher ignored event " + event.getType() + ": " + t);
        }
    }

    private void onZoneChange(ZoneChangeEvent zce, Game game) {
        UUID cardId = zce.getTargetId();
        if (cardId == null) {
            return;
        }
        Zone from = zce.getFromZone();
        Zone to = zce.getToZone();
        if (to != Zone.GRAVEYARD && to != Zone.EXILED) {
            moves.remove(cardId);
            pendingActions.remove(cardId);
            if (from == Zone.BATTLEFIELD || to == Zone.BATTLEFIELD) {
                lastDamage.remove(cardId);
            }
            return;
        }
        if (from == Zone.STACK) {
            // A spell finishing the stack is not moved by a specific other card.
            lastDamage.remove(cardId);
        }
        Ability sourceAbility = zce.getSource();
        UUID sourceId = sourceAbility != null ? sourceAbility.getSourceId() : zce.getSourceId();
        String sourceName = resolveSourceName(game, sourceId);

        // Replacement effects: e.g. Rest in Peace turns graveyard into exile.
        Zone original = zce.getOriginalToZone();
        if (original != null && original != to) {
            String replacementName = resolveReplacementName(game, zce.getAppliedEffects());
            if (!replacementName.isEmpty()) {
                MoveInfo info = new MoveInfo();
                info.sourceName = replacementName;
                info.kind = to == Zone.EXILED ? "exiled" : "destroyed";
                info.summary = (to == Zone.EXILED ? "Exiled by " : "Destroyed by ") + replacementName;
                info.detail = original == Zone.GRAVEYARD ? "Instead of graveyard" : "";
                info.byPlayerId = zce.getPlayerId() != null ? zce.getPlayerId().toString() : "";
                info.fromZone = from != null ? from.name() : "";
                info.toZone = to.name();
                info.turn = game.getTurnNum();
                info.step = game.getTurnStepType() != null ? game.getTurnStepType().name() : "";
                putMove(cardId, info);
                lastDamage.remove(cardId);
                pendingActions.remove(cardId);
                return;
            }
        }

        MoveInfo info = new MoveInfo();
        info.fromZone = from != null ? from.name() : "";
        info.toZone = to.name();
        info.byPlayerId = zce.getPlayerId() != null ? zce.getPlayerId().toString() : "";
        info.turn = game.getTurnNum();
        info.step = game.getTurnStepType() != null ? game.getTurnStepType().name() : "";

        if (from == Zone.STACK) {
            // Countered spell: the stack spell is moved by a different card.
            if (!sourceName.isEmpty() && sourceId != null && !sourceId.equals(cardId)) {
                info.kind = "countered";
                info.sourceId = sourceId.toString();
                info.sourceName = sourceName;
                info.summary = "Countered by " + sourceName;
                putMove(cardId, info);
            } else {
                moves.remove(cardId);
            }
            return;
        }
        if (from == Zone.HAND) {
            if (!sourceName.isEmpty()) {
                info.kind = "discarded";
                info.sourceId = sourceId != null ? sourceId.toString() : "";
                info.sourceName = sourceName;
                info.summary = "Discarded by " + sourceName;
                putMove(cardId, info);
            } else {
                moves.remove(cardId);
            }
            return;
        }
        if (from == Zone.LIBRARY) {
            if (!sourceName.isEmpty()) {
                // Library -> exile is an exile effect (Gonti, Praetor's Grasp,
                // Prosper's end-step exile, impulse exiles); only the graveyard
                // destination is a mill.
                boolean exiled = to == Zone.EXILED;
                info.kind = exiled ? "exiled" : "milled";
                info.sourceId = sourceId != null ? sourceId.toString() : "";
                info.sourceName = sourceName;
                info.summary = (exiled ? "Exiled by " : "Milled by ") + sourceName;
                putMove(cardId, info);
            } else {
                moves.remove(cardId);
            }
            return;
        }
        if (from == Zone.BATTLEFIELD) {
            HashMap<String, String> dmg = lastDamage.get(cardId);
            String dmgSourceName = dmg != null ? dmg.getOrDefault("sourceName", "") : "";
            if (sourceName.isEmpty() && !dmgSourceName.isEmpty()) {
                sourceName = dmgSourceName;
                String sid = dmg.getOrDefault("sourceId", "");
                sourceId = sid.isEmpty() ? null : UUID.fromString(sid);
            }
            HashMap<String, String> pending = pendingActions.remove(cardId);
            String pendingKind = pending != null ? pending.getOrDefault("kind", "") : "";
            String pendingName = pending != null ? pending.getOrDefault("sourceName", "") : "";
            if (sourceName.isEmpty() && !pendingName.isEmpty()) {
                sourceName = pendingName;
                String sid = pending.getOrDefault("sourceId", "");
                sourceId = sid.isEmpty() ? null : UUID.fromString(sid);
            }
            if (!sourceName.isEmpty()) {
                info.sourceId = sourceId != null ? sourceId.toString() : "";
                info.sourceName = sourceName;
                if (to == Zone.EXILED) {
                    info.kind = "exiled";
                    info.summary = "Exiled by " + sourceName;
                } else if ("sacrificed".equals(pendingKind)) {
                    info.kind = "sacrificed";
                    info.summary = "Sacrificed to " + sourceName;
                } else {
                    info.kind = "destroyed";
                    info.summary = "Destroyed by " + sourceName;
                    boolean combat = dmg != null && "true".equals(dmg.get("combat"));
                    if (dmg != null) {
                        info.detail = combat ? "Combat damage" : "Lethal damage";
                    }
                }
                putMove(cardId, info);
            } else {
                moves.remove(cardId);
            }
            lastDamage.remove(cardId);
            return;
        }
        moves.remove(cardId);
        pendingActions.remove(cardId);
    }

    private void onPostMoveEvent(GameEvent event, Game game) {
        UUID cardId = event.getTargetId();
        if (cardId == null) {
            return;
        }
        String eventSourceName = resolveSourceName(game, event.getSourceId());
        MoveInfo info = getMove(cardId);
        if (info == null) {
            HashMap<String, String> pending = new HashMap<>();
            pending.put("kind", event.getType() == GameEvent.EventType.SACRIFICED_PERMANENT ? "sacrificed" : "destroyed");
            pending.put("sourceId", event.getSourceId() != null ? event.getSourceId().toString() : "");
            pending.put("sourceName", eventSourceName);
            pendingActions.put(cardId, pending);
            return;
        }
        String sourceName = eventSourceName;
        if (event.getType() == GameEvent.EventType.SACRIFICED_PERMANENT) {
            info.kind = "sacrificed";
            if (!sourceName.isEmpty()) {
                info.sourceId = event.getSourceId() != null ? event.getSourceId().toString() : info.sourceId;
                info.sourceName = sourceName;
            }
            String target = !sourceName.isEmpty() ? sourceName : info.sourceName;
            if (!target.isEmpty()) {
                info.summary = "Sacrificed to " + target;
            }
        } else if (event.getType() == GameEvent.EventType.DESTROYED_PERMANENT) {
            info.kind = "destroyed";
            if (!sourceName.isEmpty()) {
                info.sourceId = event.getSourceId() != null ? event.getSourceId().toString() : info.sourceId;
                info.sourceName = sourceName;
                info.summary = "Destroyed by " + sourceName;
            }
        }
        putMove(cardId, info);
    }

    private static String resolveSourceName(Game game, UUID sourceId) {
        if (game == null || sourceId == null) {
            return "";
        }
        try {
            MageObject obj = game.getObject(sourceId);
            if (obj != null && obj.getName() != null && !obj.getName().isEmpty()) {
                return obj.getName();
            }
            Card card = game.getCard(sourceId);
            if (card != null && card.getName() != null) {
                return card.getName();
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    /**
     * Maps an applied replacement-effect id back to the permanent/effect source
     * card (for example Rest in Peace's graveyard-to-exile replacement).
     */
    private static String resolveReplacementName(Game game, List<UUID> appliedEffects) {
        if (game == null || appliedEffects == null || appliedEffects.isEmpty()) {
            return "";
        }
        List<UUID> wanted = new ArrayList<>(appliedEffects);
        try {
            for (Permanent perm : game.getBattlefield().getAllPermanents()) {
                for (Ability ab : perm.getAbilities(game)) {
                    for (Effect ef : ab.getEffects()) {
                        if (ef instanceof ReplacementEffect && wanted.contains(ef.getId())) {
                            String n = perm.getName();
                            if (n != null && !n.isEmpty()) {
                                return n;
                            }
                        }
                    }
                }
            }
            // Replacement effects from non-permanent sources (e.g. resolved spells).
            for (ReplacementEffect re : game.getContinuousEffects().getReplacementEffects()) {
                if (wanted.contains(re.getId())) {
                    String n = resolveSourceName(game, re.getId());
                    if (!n.isEmpty()) {
                        return n;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return "";
    }
}
