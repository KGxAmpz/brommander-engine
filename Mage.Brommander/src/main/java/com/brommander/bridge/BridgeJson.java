package com.brommander.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import mage.MageObject;
import mage.Mana;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbility;
import mage.abilities.SpellAbility;
import mage.abilities.common.SagaAbility;
import mage.abilities.costs.mana.ManaCost;
import mage.abilities.costs.mana.ManaCosts;
import mage.abilities.keyword.DeathtouchAbility;
import mage.abilities.keyword.DoubleStrikeAbility;
import mage.abilities.keyword.FirstStrikeAbility;
import mage.abilities.keyword.FlashAbility;
import mage.abilities.keyword.FlyingAbility;
import mage.abilities.keyword.HasteAbility;
import mage.abilities.keyword.HexproofAbility;
import mage.abilities.keyword.IndestructibleAbility;
import mage.abilities.keyword.LifelinkAbility;
import mage.abilities.keyword.MenaceAbility;
import mage.abilities.keyword.ReachAbility;
import mage.abilities.keyword.ShroudAbility;
import mage.abilities.keyword.TrampleAbility;
import mage.abilities.keyword.VigilanceAbility;
import mage.abilities.mana.ManaAbility;
import mage.abilities.mana.ManaOptions;
import mage.cards.Card;
import mage.constants.AsThoughEffectType;
import mage.constants.ManaType;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.permanent.Permanent;
import mage.game.stack.StackObject;
import mage.players.ManaPool;
import mage.players.PlayableObjectStats;
import mage.players.PlayableObjectsList;
import mage.players.Player;
import mage.util.CardUtil;
import mage.view.CardView;
import mage.view.CardsView;
import mage.view.CombatGroupView;
import mage.view.CommandObjectView;
import mage.view.CounterView;
import mage.view.GameView;
import mage.view.ManaPoolView;
import mage.view.PermanentView;
import mage.view.PlayerView;
import mage.view.SimpleCardView;
import mage.view.StackAbilityView;
import mage.watchers.common.CommanderPlaysCountWatcher;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Converts XMage game state into a compact, stable JSON shape for the Godot
 * client and the bridge self-test. The mapper runs on the XMage game thread.
 */
public final class BridgeJson {

    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private BridgeJson() {
    }

    /** UTF-8 bytes of a string; used when sealing pod frames. */
    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // Generic helpers
    // ------------------------------------------------------------------

    public static String s(String value) {
        return value == null ? "" : value;
    }

    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String out = raw;
        out = out.replaceAll("(?i)<br\\s*/?>", "\n");
        out = out.replaceAll("(?i)</(p|div|li|tr|h[1-6])>", "\n");
        out = out.replaceAll("<[^>]+>", "");
        out = out.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'");
        // collapse excessive whitespace while keeping line breaks
        out = out.replaceAll("[ \\t\\x0B\\f\\r]+", " ");
        out = out.replaceAll(" *\\n *", "\n");
        out = out.replaceAll("\\n{3,}", "\n\n");
        return out.trim();
    }

    public static JsonElement value(Object v) {
        if (v == null) {
            return JsonNull.INSTANCE;
        }
        if (v instanceof JsonElement) {
            return (JsonElement) v;
        }
        if (v instanceof String) {
            return new JsonPrimitive((String) v);
        }
        if (v instanceof Number) {
            return new JsonPrimitive((Number) v);
        }
        if (v instanceof Boolean) {
            return new JsonPrimitive((Boolean) v);
        }
        if (v instanceof UUID) {
            return new JsonPrimitive(v.toString());
        }
        if (v instanceof Enum<?>) {
            return new JsonPrimitive(((Enum<?>) v).name());
        }
        if (v instanceof Map<?, ?>) {
            JsonObject o = new JsonObject();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                o.add(String.valueOf(e.getKey()), value(e.getValue()));
            }
            return o;
        }
        if (v instanceof Iterable<?>) {
            JsonArray a = new JsonArray();
            for (Object item : (Iterable<?>) v) {
                a.add(value(item));
            }
            return a;
        }
        if (v.getClass().isArray()) {
            JsonArray a = new JsonArray();
            int n = java.lang.reflect.Array.getLength(v);
            for (int i = 0; i < n; i++) {
                a.add(value(java.lang.reflect.Array.get(v, i)));
            }
            return a;
        }
        return new JsonPrimitive(String.valueOf(v));
    }

    public static JsonObject optionsToJson(Map<String, java.io.Serializable> options) {
        JsonObject out = new JsonObject();
        if (options == null) {
            return out;
        }
        for (Map.Entry<String, java.io.Serializable> e : options.entrySet()) {
            out.add(e.getKey(), value(e.getValue()));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Cards / permanents
    // ------------------------------------------------------------------

    public static JsonObject card(CardView c) {
        JsonObject o = new JsonObject();
        if (c == null) {
            return o;
        }
        try {
            o.addProperty("id", c.getId() != null ? c.getId().toString() : "");
            o.addProperty("name", clean(c.getName()));
            if (c.getDisplayName() != null && !c.getDisplayName().equals(c.getName())) {
                o.addProperty("displayName", clean(c.getDisplayName()));
            }
            o.addProperty("manaCost", clean(c.getManaCostStr()));
            o.addProperty("manaValue", c.getManaValue());
            o.addProperty("typeLine", clean(c.getTypeText()));
            o.addProperty("colorText", clean(c.getColorText()));
            o.addProperty("power", clean(c.getPower()));
            o.addProperty("toughness", clean(c.getToughness()));
            o.addProperty("loyalty", clean(c.getLoyalty()));
            o.addProperty("defense", clean(c.getDefense()));
            o.addProperty("setCode", clean(c.getExpansionSetCode()));
            o.addProperty("cardNumber", clean(c.getCardNumber()));
            o.addProperty("isToken", c.isToken());
            o.addProperty("isCreature", c.isCreature());
            o.addProperty("isLand", c.isLand());
            o.addProperty("isArtifact", c.isArtifact());
            o.addProperty("isEnchantment", c.isEnchantment());
            o.addProperty("isInstant", c.isInstant());
            o.addProperty("isSorcery", c.isSorcery());
            o.addProperty("isPlaneswalker", c.isPlaneswalker());
            o.addProperty("isBattle", c.isBattle());
            o.addProperty("isAbility", c.isAbility());
            o.addProperty("isPaid", c.isPaid());
            o.addProperty("isFaceDown", c.isFaceDown());
            o.addProperty("isTransformed", c.isTransformed());
            if (c.getZone() != null) {
                o.addProperty("zone", c.getZone().name());
            }
            List<String> rules = c.getRules();
            if (rules != null) {
                JsonArray arr = new JsonArray();
                StringBuilder joined = new StringBuilder();
                for (String r : rules) {
                    String line = clean(r);
                    arr.add(line);
                    if (joined.length() > 0) {
                        joined.append('\n');
                    }
                    joined.append(line);
                }
                o.add("rules", arr);
                o.addProperty("rulesText", joined.toString());
            }
            List<CounterView> counters = c.getCounters();
            if (counters != null && !counters.isEmpty()) {
                JsonArray arr = new JsonArray();
                for (CounterView cv : counters) {
                    JsonObject co = new JsonObject();
                    co.addProperty("name", cv.getName());
                    co.addProperty("count", cv.getCount());
                    arr.add(co);
                }
                o.add("counters", arr);
            }
            List<UUID> targets = c.getTargets();
            if (targets != null && !targets.isEmpty()) {
                JsonArray arr = new JsonArray();
                for (UUID t : targets) {
                    arr.add(t.toString());
                }
                o.add("targets", arr);
            }
            if (c.isAbility() && c.getAbility() != null) {
                // StackAbilityView / ability cards: keep the source card name only.
                o.addProperty("abilityRule", clean(c.getAbility().getName()));
            }
        } catch (Throwable t) {
            o.addProperty("mapError", t.getClass().getSimpleName() + ": " + s(t.getMessage()));
        }
        return o;
    }

    public static JsonObject card(CardView c, String zone) {
        JsonObject o = card(c);
        if (zone != null) {
            o.addProperty("zone", zone);
        }
        return o;
    }

    /** Applies viewer privacy for a face-down card. The controller keeps their face;
     *  everyone else (including spectators and at game over) receives only public
     *  face-down information. When there is no controller (cards in hidden zones
     *  such as face-down exile), the owner may see it, plus any player with a
     *  "you may look at it" effect (AsThoughEffectType.LOOK_AT_FACE_DOWN). */
    public static void applyFaceDownPrivacy(JsonObject cardJson, boolean isFaceDown, String viewerId,
                                            UUID controllerId, UUID ownerId, boolean forceHidden) {
        applyFaceDownPrivacy(cardJson, isFaceDown, viewerId, controllerId, ownerId, forceHidden, false);
    }

    /** Same as the 6-arg overload, with explicit look permission for a non-owner in
     *  a hidden zone (e.g. Gonti, Lord of Luxury; Praetor's Grasp). */
    public static void applyFaceDownPrivacy(JsonObject cardJson, boolean isFaceDown, String viewerId,
                                            UUID controllerId, UUID ownerId, boolean forceHidden,
                                            boolean lookAllowed) {
        if (cardJson == null || !isFaceDown) {
            return;
        }
        String viewer = viewerId == null ? "" : viewerId;
        boolean visible;
        if (controllerId != null) {
            visible = !forceHidden && !viewer.isEmpty() && viewer.equals(controllerId.toString());
        } else {
            boolean owner = ownerId != null && !viewer.isEmpty() && viewer.equals(ownerId.toString());
            visible = !forceHidden && !viewer.isEmpty() && (owner || lookAllowed);
        }
        if (visible) {
            cardJson.addProperty("faceDownHidden", false);
        } else {
            redactFaceDown(cardJson);
        }
    }

    /** True when the engine grants the viewer permission to look at this face-down
     *  card (AsThoughEffectType.LOOK_AT_FACE_DOWN effects: Gonti, Praetor's Grasp,
     *  Foretell, Hideaway, ...). */
    public static boolean canLookAtFaceDown(UUID cardId, Game game, UUID viewerId) {
        if (cardId == null || game == null || viewerId == null) {
            return false;
        }
        try {
            return !game.getContinuousEffects().asThough(cardId, AsThoughEffectType.LOOK_AT_FACE_DOWN,
                    null, viewerId, game).isEmpty();
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** Whether a face-down card's real face is visible to the viewer. Battlefield /
     *  stack face-down objects are controller-only; other zones are visible to the
     *  owner and to any player with look permission. */
    public static boolean faceDownVisibleTo(Card card, Game game, UUID viewerId) {
        if (card == null || viewerId == null) {
            return false;
        }
        String viewer = viewerId.toString();
        if (game != null) {
            Permanent p = game.getPermanent(card.getId());
            if (p != null) {
                return p.getControllerId() != null && viewer.equals(p.getControllerId().toString());
            }
            try {
                StackObject so = game.getStack().getStackObject(card.getId());
                if (so != null) {
                    return so.getControllerId() != null && viewer.equals(so.getControllerId().toString());
                }
            } catch (Throwable ignore) {
            }
        }
        if (card.getOwnerId() != null && viewer.equals(card.getOwnerId().toString())) {
            return true;
        }
        return canLookAtFaceDown(card.getId(), game, viewerId);
    }

    /** Convenience overload that resolves controller/owner from the game by card id. */
    public static void applyFaceDownPrivacyForCard(JsonObject cardJson, boolean isFaceDown, String viewerId,
                                                   UUID cardId, Game game, boolean forceHidden) {
        if (cardJson == null || !isFaceDown) {
            return;
        }
        UUID controller = null;
        UUID owner = null;
        boolean lookAllowed = false;
        if (game != null && cardId != null) {
            Permanent p = game.getPermanent(cardId);
            if (p != null) {
                controller = p.getControllerId();
                owner = p.getOwnerId();
            } else {
                StackObject so = null;
                try {
                    so = game.getStack().getStackObject(cardId);
                } catch (Throwable ignore) {
                }
                Card c = game.getCard(cardId);
                if (c != null) {
                    owner = c.getOwnerId();
                }
                if (so != null) {
                    controller = so.getControllerId();
                } else if (!forceHidden && viewerId != null && !viewerId.isEmpty()) {
                    try {
                        lookAllowed = canLookAtFaceDown(cardId, game, UUID.fromString(viewerId));
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
        applyFaceDownPrivacy(cardJson, true, viewerId, controller, owner, forceHidden, lookAllowed);
    }

    /** Full-face JSON for a face-down card the viewer is allowed to see (owner or
     *  look permission) in a hidden zone. Built from the raw game card so a hidden
     *  viewer-side CardView cannot strip its identity; keeps isFaceDown=true. */
    static JsonObject visibleFaceDownCardJson(Card raw, Game game, String viewerId, String zone,
                                              JsonObject hiddenFallback) {
        JsonObject cjo = hiddenFallback;
        if (raw == null || game == null || viewerId == null || viewerId.isEmpty()) {
            return cjo;
        }
        try {
            if (!raw.isFaceDown(game)) {
                return cjo;
            }
            UUID vid = UUID.fromString(viewerId);
            if (faceDownVisibleTo(raw, game, vid)) {
                cjo = card(new CardView(raw), zone);
                cjo.addProperty("isFaceDown", true);
                cjo.addProperty("faceDownHidden", false);
            }
        } catch (Throwable ignore) {
        }
        return cjo;
    }

    static final String FACE_DOWN_CREATURE_NAME = "Face-down creature";
    static final String FACE_DOWN_CARD_NAME = "Face-down card";

    /** Replaces every identifying field of a face-down card with public information. */
    public static void redactFaceDown(JsonObject o) {
        if (o == null) {
            return;
        }
        boolean creature = false;
        try {
            creature = o.has("isCreature") && o.get("isCreature").isJsonPrimitive()
                    && o.get("isCreature").getAsBoolean();
        } catch (Throwable ignore) {
        }
        String generic = creature ? FACE_DOWN_CREATURE_NAME : FACE_DOWN_CARD_NAME;
        o.addProperty("name", generic);
        o.addProperty("displayName", generic);
        o.addProperty("faceDownHidden", true);
        o.addProperty("isFaceDown", true);
        o.addProperty("manaCost", "");
        o.addProperty("manaValue", 0);
        o.addProperty("typeLine", creature ? "Creature" : "Card");
        o.addProperty("colorText", "Colorless");
        o.addProperty("loyalty", "");
        o.addProperty("defense", "");
        o.addProperty("setCode", "");
        o.addProperty("cardNumber", "");
        o.addProperty("isLand", false);
        o.addProperty("isArtifact", false);
        o.addProperty("isEnchantment", false);
        o.addProperty("isInstant", false);
        o.addProperty("isSorcery", false);
        o.addProperty("isPlaneswalker", false);
        o.addProperty("isBattle", false);
        o.addProperty("isToken", false);
        o.addProperty("isTransformed", false);
        o.addProperty("isAbility", false);
        o.addProperty("isCopy", false);
        if (!creature) {
            o.addProperty("power", "");
            o.addProperty("toughness", "");
        } else {
            // Face-down creatures are public 2/2 (or their current public P/T).
            if (!o.has("power") || s(o.get("power").isJsonPrimitive() ? o.get("power").getAsString() : "").isEmpty()) {
                o.addProperty("power", "2");
            }
            if (!o.has("toughness") || s(o.get("toughness").isJsonPrimitive() ? o.get("toughness").getAsString() : "").isEmpty()) {
                o.addProperty("toughness", "2");
            }
        }
        o.remove("rules");
        o.remove("rulesText");
        o.remove("abilityRule");
        o.remove("displayFullName");
        o.remove("alternateName");
        o.remove("classLevel");
        o.remove("sagaChapters");
        o.remove("sourceName");
        o.remove("targets");
    }

    /** Redacts every nested face-down card; used for spectator/public snapshots. */
    public static void redactAllFaceDown(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                redactAllFaceDown(item);
            }
            return;
        }
        if (!element.isJsonObject()) {
            return;
        }
        JsonObject obj = element.getAsJsonObject();
        boolean isFaceDown = obj.has("isFaceDown") && obj.get("isFaceDown").isJsonPrimitive()
                && obj.get("isFaceDown").getAsBoolean();
        if (isFaceDown) {
            redactFaceDown(obj);
        }
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            keys.add(e.getKey());
        }
        for (String key : keys) {
            JsonElement child = obj.get(key);
            if (child != null && (child.isJsonObject() || child.isJsonArray())) {
                redactAllFaceDown(child);
            }
        }
        if (obj.has("sourceCard") && obj.get("sourceCard").isJsonObject()) {
            JsonObject sc = obj.getAsJsonObject("sourceCard");
            if (sc.has("isFaceDown") && sc.get("isFaceDown").isJsonPrimitive()
                    && sc.get("isFaceDown").getAsBoolean()) {
                obj.addProperty("sourceName", sc.has("name") ? s(sc.get("name").getAsString()) : FACE_DOWN_CARD_NAME);
            }
        }
    }

    private static void addPermanentMetadata(JsonObject o, Permanent perm, PermanentView pv, Game game) {
        if (o == null || perm == null) {
            return;
        }
        try {
            String type = pv != null ? s(pv.getTypeText()) : "";
            String lower = type.toLowerCase(Locale.ROOT);
            if (lower.contains("class")) {
                o.addProperty("classLevel", perm.getClassLevel());
            }
            if (lower.contains("saga")) {
                int chapters = SagaAbility.getMaxChapter(perm, game);
                if (chapters > 0) {
                    o.addProperty("sagaChapters", chapters);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    public static JsonObject permanent(PermanentView p, String controllerId, boolean isCommander) {
        JsonObject o = card(p);
        if (p == null) {
            return o;
        }
        try {
            o.addProperty("zone", "battlefield");
            o.addProperty("controllerId", controllerId);
            o.addProperty("tapped", p.isTapped());
            o.addProperty("damage", p.getDamage());
            o.addProperty("summoningSickness", p.hasSummoningSickness());
            o.addProperty("flipped", p.isFlipped());
            o.addProperty("phasedIn", p.isPhasedIn());
            o.addProperty("isCopy", p.isCopy());
            o.addProperty("isCommander", isCommander);
            List<UUID> att = p.getAttachments();
            if (att != null && !att.isEmpty()) {
                JsonArray arr = new JsonArray();
                for (UUID a : att) {
                    arr.add(a.toString());
                }
                o.add("attachments", arr);
            }
            UUID attachedTo = p.getAttachedTo();
            if (attachedTo != null) {
                o.addProperty("attachedTo", attachedTo.toString());
                o.addProperty("attachedToPermanent", p.isAttachedToPermanent());
            }
        } catch (Throwable t) {
            o.addProperty("mapError", t.getClass().getSimpleName() + ": " + s(t.getMessage()));
        }
        return o;
    }

    /** Writes the permanent's current (continuous-effect-aware) keyword set. */
    private static void addPermanentKeywords(JsonObject o, Permanent perm, Game game) {
        try {
            java.util.Set<String> kws = new java.util.LinkedHashSet<>();
            if (perm != null && game != null) {
                for (Ability ab : perm.getAbilities(game)) {
                    if (ab instanceof FlyingAbility) kws.add("flying");
                    else if (ab instanceof ReachAbility) kws.add("reach");
                    else if (ab instanceof HasteAbility) kws.add("haste");
                    else if (ab instanceof FirstStrikeAbility) kws.add("first_strike");
                    else if (ab instanceof DoubleStrikeAbility) kws.add("double_strike");
                    else if (ab instanceof TrampleAbility) kws.add("trample");
                    else if (ab instanceof DeathtouchAbility) kws.add("deathtouch");
                    else if (ab instanceof LifelinkAbility) kws.add("lifelink");
                    else if (ab instanceof VigilanceAbility) kws.add("vigilance");
                    else if (ab instanceof MenaceAbility) kws.add("menace");
                    else if (ab instanceof HexproofAbility) kws.add("hexproof");
                    else if (ab instanceof ShroudAbility) kws.add("shroud");
                    else if (ab instanceof IndestructibleAbility) kws.add("indestructible");
                    else if (ab instanceof FlashAbility) kws.add("flash");
                }
            }
            JsonArray arr = new JsonArray();
            for (String kw : kws) {
                arr.add(kw);
            }
            o.add("keywords", arr);
        } catch (Throwable ignore) {
        }
    }

    /** Adds commander cast count and the resulting +{2}/cast tax (0 when not a commander). */
    private static void addCommanderTax(JsonObject o, UUID cardId, Game game) {
        try {
            UUID mainId = CardUtil.getMainCardId(game, cardId);
            CommanderPlaysCountWatcher watcher = game.getState().getWatcher(CommanderPlaysCountWatcher.class);
            int count = watcher != null && mainId != null ? watcher.getPlaysCount(mainId) : 0;
            o.addProperty("commanderCastCount", count);
            o.addProperty("commanderTax", count * 2);
        } catch (Throwable ignore) {
        }
    }

    public static JsonObject cardFromGame(Card card, Game game, String zone) {
        CardView cv = new CardView(card, game);
        JsonObject o = card(cv, zone);
        o.addProperty("ownerId", card.getOwnerId() != null ? card.getOwnerId().toString() : "");
        return o;
    }

    // ------------------------------------------------------------------
    // Game state snapshot
    // ------------------------------------------------------------------

    /**
     * Converts XMage's top-first GameView.stack view into the bridge's
     * bottom-to-top contract (the last returned entry is the stack top).
     */
    static <V> List<Map.Entry<UUID, V>> stackEntriesBottomToTop(Map<UUID, V> topFirst) {
        List<Map.Entry<UUID, V>> entries = new ArrayList<>(topFirst.entrySet());
        java.util.Collections.reverse(entries);
        return entries;
    }

    public static JsonObject state(Game game, UUID humanId) {
        return state(game, humanId, false, false);
    }

    /**
     * Tiny frame sent while a seat is auto-resolving a stack chain (Resolve
     * All). It carries only public phase/stack progress so the bridge never
     * serializes full token boards for every intermediate trigger. A real
     * decision or the final state always sends a normal full state message.
     */
    public static JsonObject resolveProgress(Game game, UUID humanId) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "resolve_progress");
        if (game == null) {
            o.addProperty("stackCount", 0);
            return o;
        }
        try {
            o.addProperty("gameId", game.getId().toString());
        } catch (Throwable ignore) {
        }
        try {
            o.addProperty("stackCount", game.getStack().size());
        } catch (Throwable ignore) {
            o.addProperty("stackCount", 0);
        }
        try {
            o.addProperty("turn", game.getTurnNum());
        } catch (Throwable ignore) {
        }
        try {
            if (game.getTurnPhaseType() != null) {
                o.addProperty("phase", game.getTurnPhaseType().name());
            }
            if (game.getTurnStepType() != null) {
                o.addProperty("step", game.getTurnStepType().name());
            }
        } catch (Throwable ignore) {
        }
        try {
            UUID activeId = game.getState().getActivePlayerId();
            UUID priorityId = game.getState().getPriorityPlayerId();
            o.addProperty("activePlayerId", activeId != null ? activeId.toString() : "");
            o.addProperty("priorityPlayerId", priorityId != null ? priorityId.toString() : "");
        } catch (Throwable ignore) {
        }
        try {
            o.addProperty("gameOver", game.hasEnded() || game.getState().isGameOver());
        } catch (Throwable ignore) {
        }
        return o;
    }

    public static JsonObject state(Game game, UUID humanId, boolean includePlayable, boolean includeManaSources) {
        JsonObject root = new JsonObject();
        String viewerId = humanId != null ? humanId.toString() : "";
        root.addProperty("gameId", game.getId().toString());
        root.addProperty("humanPlayerId", humanId != null ? humanId.toString() : "");
        root.addProperty("gameOver", game.hasEnded() || game.getState().isGameOver());
        root.addProperty("turn", game.getTurnNum());
        try {
            if (game.getTurnPhaseType() != null) {
                root.addProperty("phase", game.getTurnPhaseType().name());
            }
            if (game.getTurnStepType() != null) {
                root.addProperty("step", game.getTurnStepType().name());
            }
        } catch (Throwable t) {
            root.addProperty("phaseError", s(t.getMessage()));
        }
        UUID activeId = game.getState().getActivePlayerId();
        UUID priorityId = game.getState().getPriorityPlayerId();
        UUID choosingId = game.getState().getChoosingPlayerId();
        root.addProperty("activePlayerId", activeId != null ? activeId.toString() : "");
        root.addProperty("priorityPlayerId", priorityId != null ? priorityId.toString() : "");
        root.addProperty("choosingPlayerId", choosingId != null ? choosingId.toString() : "");

        GameView view = new GameView(game.getState(), game, humanId, null);
        if (activeId != null) {
            Player ap = game.getPlayer(activeId);
            root.addProperty("activePlayerName", ap != null ? ap.getName() : "");
        }
        if (priorityId != null) {
            Player pp = game.getPlayer(priorityId);
            root.addProperty("priorityPlayerName", pp != null ? pp.getName() : "");
        }
        root.addProperty("special", view.getSpecial());
        root.addProperty("gameCycle", view.getGameCycle());

        // Visibility map: PlayerView.battlefield contains every permanent the
        // viewer can see, so build one id -> PermanentView map and then attach
        // each permanent to its actual controller from game state.
        Map<UUID, PermanentView> visiblePerms = new LinkedHashMap<>();
        for (PlayerView pv : view.getPlayers()) {
            if (pv.getBattlefield() != null) {
                visiblePerms.putAll(pv.getBattlefield());
            }
        }
        Map<UUID, List<JsonObject>> permsByController = new HashMap<>();
        Map<UUID, List<PermanentView>> viewsByController = new HashMap<>();
        try {
            for (Permanent perm : game.getBattlefield().getAllPermanents()) {
                PermanentView pv = visiblePerms.get(perm.getId());
                if (pv == null) {
                    continue;
                }
                UUID cid = perm.getControllerId();
                if (cid == null) {
                    continue;
                }
                Player ctrl = game.getPlayer(cid);
                boolean isCommander = false;
                try {
                    isCommander = ctrl != null && ctrl.getCommandersIds().contains(perm.getId());
                } catch (Throwable ignore) {
                }
                JsonObject permJson = permanent(pv, cid.toString(), isCommander);
                addPermanentMetadata(permJson, perm, pv, game);
                applyFaceDownPrivacyForCard(permJson, pv.isFaceDown(), viewerId, pv.getId(), game, false);
                addPermanentKeywords(permJson, perm, game);
                if (isCommander) {
                    addCommanderTax(permJson, perm.getId(), game);
                }
                permsByController.computeIfAbsent(cid, k -> new ArrayList<>()).add(permJson);
                viewsByController.computeIfAbsent(cid, k -> new ArrayList<>()).add(pv);
            }
        } catch (Throwable t) {
            root.addProperty("battlefieldError", t.getClass().getSimpleName() + ": " + s(t.getMessage()));
        }

        JsonArray players = new JsonArray();
        for (PlayerView pv : view.getPlayers()) {
            players.add(player(pv, permsByController, viewsByController, game, viewerId));
        }
        root.add("players", players);

        // My hand.
        JsonArray hand = new JsonArray();
        if (view.getMyHand() != null) {
            for (CardView cv : view.getMyHand().values()) {
                hand.add(card(cv, "hand"));
            }
        }
        root.add("myHand", hand);

        // Stack (bottom -> top order as held by GameView).
        JsonArray stack = new JsonArray();
        Map<UUID, StackObject> stackById = new HashMap<>();
        try {
            for (StackObject so : game.getState().getStack()) {
                stackById.put(so.getId(), so);
            }
        } catch (Throwable ignore) {
        }
        // XMage's GameView.stack keeps SpellStack's ArrayDeque iteration order,
        // which is TOP -> BOTTOM (spells are added with push()/addFirst). The
        // bridge contract is BOTTOM -> TOP with the final entry marked isTop,
        // so serialize the view entries in reverse.
        if (view.getStack() != null) {
            List<Map.Entry<UUID, CardView>> entries = stackEntriesBottomToTop(view.getStack());
            for (int i = 0; i < entries.size(); i++) {
                Map.Entry<UUID, CardView> e = entries.get(i);
                JsonObject so = card(e.getValue(), "stack");
                so.addProperty("stackId", e.getKey().toString());
                StackObject raw = stackById.get(e.getKey());
                UUID rawController = raw != null ? raw.getControllerId() : null;
                if (raw != null) {
                    so.addProperty("controllerId", rawController != null ? rawController.toString() : "");
                }
                applyFaceDownPrivacy(so, e.getValue().isFaceDown(), viewerId, rawController, null, false);
                if (e.getValue() instanceof StackAbilityView) {
                    StackAbilityView sav = (StackAbilityView) e.getValue();
                    so.addProperty("isStackAbility", true);
                    try {
                        if (sav.getAbilityType() != null) {
                            so.addProperty("abilityType", sav.getAbilityType().name());
                        }
                        // XMage names every ability stack object "Ability"; the
                        // source card view carries the actual card on the stack
                        // (and its art/rules) for the client's stack hover.
                        CardView src = sav.getSourceCard();
                        if (src != null) {
                            JsonObject srcJson = card(src, src.getZone() != null ? src.getZone().name() : "battlefield");
                            applyFaceDownPrivacy(srcJson, src.isFaceDown(), viewerId, rawController, null, false);
                            so.add("sourceCard", srcJson);
                            boolean srcHidden = srcJson.has("faceDownHidden")
                                    && srcJson.get("faceDownHidden").isJsonPrimitive()
                                    && srcJson.get("faceDownHidden").getAsBoolean();
                            so.addProperty("sourceName", srcHidden ? FACE_DOWN_CARD_NAME : clean(src.getName()));
                        }
                    } catch (Throwable ignore) {
                    }
                }
                so.addProperty("isTop", i == entries.size() - 1);
                stack.add(so);
            }
        }
        root.add("stack", stack);

        // Combat.
        JsonArray combat = new JsonArray();
        try {
            for (CombatGroupView cg : view.getCombat()) {
                JsonObject co = new JsonObject();
                co.addProperty("defenderId", cg.getDefenderId() != null ? cg.getDefenderId().toString() : "");
                co.addProperty("defenderName", clean(cg.getDefenderName()));
                co.addProperty("blocked", cg.isBlocked());
                JsonArray atk = new JsonArray();
                if (cg.getAttackers() != null) {
                    for (CardView ap : cg.getAttackers().values()) {
                        JsonObject ao = card(ap, "battlefield");
                        ao.addProperty("isAttacker", true);
                        applyFaceDownPrivacyForCard(ao, ap.isFaceDown(), viewerId, ap.getId(), game, false);
                        atk.add(ao);
                    }
                }
                JsonArray blk = new JsonArray();
                if (cg.getBlockers() != null) {
                    for (CardView bp : cg.getBlockers().values()) {
                        JsonObject bo = card(bp, "battlefield");
                        bo.addProperty("isBlocker", true);
                        applyFaceDownPrivacyForCard(bo, bp.isFaceDown(), viewerId, bp.getId(), game, false);
                        blk.add(bo);
                    }
                }
                co.add("attackers", atk);
                co.add("blockers", blk);
                combat.add(co);
            }
        } catch (Throwable t) {
            root.addProperty("combatError", s(t.getMessage()));
        }
        root.add("combat", combat);

        // Playable objects for the human priority player (computed only for
        // priority decisions; the playable calculation runs simulations).
        if (includePlayable) {
            root.add("playableObjects", playableObjects(view, game, humanId));
        } else {
            root.add("playableObjects", new JsonObject());
        }

        // Mana sources for the human player (needed for PLAY_MANA prompts).
        if (includeManaSources) {
            root.add("manaSources", manaSources(game, humanId));
        } else {
            root.add("manaSources", new JsonArray());
        }

        applyZoneZones(root);
        normalizeViewerHandCount(root, humanId);
        return root;
    }

    /**
     * Keep the viewer's own player handCount equal to the serialized myHand
     * list. During rollback/zone transitions XMage's PlayerView snapshot and
     * the CardsView hand can briefly disagree; the viewer's visible hand is
     * authoritative for their own count, and other players' counts are left
     * untouched.
     */
    static void normalizeViewerHandCount(JsonObject root, UUID viewerId) {
        if (root == null || viewerId == null) {
            return;
        }
        JsonArray hand = root.getAsJsonArray("myHand");
        int count = hand != null ? hand.size() : 0;
        JsonArray players = root.getAsJsonArray("players");
        if (players == null) {
            return;
        }
        String vid = viewerId.toString();
        for (JsonElement el : players) {
            if (el == null || !el.isJsonObject()) {
                continue;
            }
            JsonObject pl = el.getAsJsonObject();
            JsonElement pidEl = pl.get("id");
            if (pidEl != null && pidEl.isJsonPrimitive() && vid.equals(pidEl.getAsString())) {
                pl.addProperty("handCount", count);
            }
        }
    }

    private static JsonObject player(PlayerView pv,
                                     Map<UUID, List<JsonObject>> permsByController,
                                     Map<UUID, List<PermanentView>> viewsByController,
                                     Game game,
                                     String viewerId) {
        JsonObject o = new JsonObject();
        UUID pid = pv.getPlayerId();
        o.addProperty("id", pid != null ? pid.toString() : "");
        o.addProperty("name", clean(pv.getName()));
        o.addProperty("controlled", pv.getControlled());
        o.addProperty("isHuman", pv.isHuman());
        o.addProperty("life", pv.getLife());
        o.addProperty("wins", pv.getWins());
        o.addProperty("winsNeeded", pv.getWinsNeeded());
        o.addProperty("libraryCount", pv.getLibraryCount());
        o.addProperty("handCount", pv.getHandCount());
        o.addProperty("isActive", pv.isActive());
        o.addProperty("hasPriority", pv.hasPriority());
        o.addProperty("hasLeft", pv.hasLeft());
        // Pass state of the current priority round: lets a client tell when
        // its own pass would end the step (every other active seat has passed
        // and the stack is empty) so it can hand the pass to the 2.5 s clock.
        try {
            Player rawPlayer = game.getPlayer(pid);
            o.addProperty("passed", rawPlayer != null && rawPlayer.isPassed());
        } catch (Throwable ignore) {
            o.addProperty("passed", false);
        }
        o.addProperty("isMonarch", pv.isMonarch());
        o.addProperty("isInitiative", pv.isInitiative());
        o.addProperty("passedTurn", pv.isPassedTurn());
        o.addProperty("passedUntilEndOfTurn", pv.isPassedUntilEndOfTurn());
        o.addProperty("passedUntilNextMain", pv.isPassedUntilNextMain());
        o.addProperty("passedUntilStackResolved", pv.isPassedUntilStackResolved());
        o.addProperty("passedAllTurns", pv.isPassedAllTurns());

        ManaPoolView mp = pv.getManaPool();
        if (mp != null) {
            JsonObject pool = new JsonObject();
            pool.addProperty("white", mp.getWhite());
            pool.addProperty("blue", mp.getBlue());
            pool.addProperty("black", mp.getBlack());
            pool.addProperty("red", mp.getRed());
            pool.addProperty("green", mp.getGreen());
            pool.addProperty("colorless", mp.getColorless());
            o.add("manaPool", pool);
        }
        List<CounterView> counters = pv.getCounters();
        if (counters != null && !counters.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (CounterView cv : counters) {
                JsonObject co = new JsonObject();
                co.addProperty("name", cv.getName());
                co.addProperty("count", cv.getCount());
                arr.add(co);
            }
            o.add("counters", arr);
        }

        // Battlefield (controller-specific).
        JsonArray battlefield = new JsonArray();
        List<JsonObject> mine = permsByController.get(pid);
        if (mine != null) {
            for (JsonObject po : mine) {
                battlefield.add(po);
            }
        }
        o.add("battlefield", battlefield);

        // Graveyard / exile (with optional provenance tags: "Destroyed by Shock").
        JsonArray graveyard = new JsonArray();
        if (pv.getGraveyard() != null) {
            for (CardView cv : pv.getGraveyard().values()) {
                Card raw = game != null ? game.getCard(cv.getId()) : null;
                JsonObject cjo = visibleFaceDownCardJson(raw, game, viewerId, "graveyard", card(cv, "graveyard"));
                applyFaceDownPrivacyForCard(cjo, cv.isFaceDown(), viewerId, cv.getId(), game, false);
                addMoveReason(cjo, game, cv.getId(), Zone.GRAVEYARD);
                graveyard.add(cjo);
            }
        }
        o.add("graveyard", graveyard);
        JsonArray exile = new JsonArray();
        if (pv.getExile() != null) {
            for (CardView cv : pv.getExile().values()) {
                Card raw = game != null ? game.getCard(cv.getId()) : null;
                JsonObject cjo = visibleFaceDownCardJson(raw, game, viewerId, "exile", card(cv, "exile"));
                applyFaceDownPrivacyForCard(cjo, cv.isFaceDown(), viewerId, cv.getId(), game, false);
                addMoveReason(cjo, game, cv.getId(), Zone.EXILED);
                exile.add(cjo);
            }
        }
        o.add("exile", exile);

        // Command zone objects.
        JsonArray command = new JsonArray();
        if (pv.getCommandObjectList() != null) {
            for (CommandObjectView co : pv.getCommandObjectList()) {
                if (co instanceof CardView) {
                    CardView cv = (CardView) co;
                    Card raw = game != null ? game.getCard(cv.getId()) : null;
                    JsonObject cjo = visibleFaceDownCardJson(raw, game, viewerId, "command", card(cv, "command"));
                    cjo.addProperty("isCommander", true);
                    addCommanderTax(cjo, cv.getId(), game);
                    applyFaceDownPrivacyForCard(cjo, cv.isFaceDown(), viewerId, cv.getId(), game, false);
                    command.add(cjo);
                } else {
                    JsonObject cjo = new JsonObject();
                    cjo.addProperty("id", co.getId() != null ? co.getId().toString() : "");
                    cjo.addProperty("name", clean(co.getName()));
                    cjo.addProperty("zone", "command");
                    if (co.getRules() != null) {
                        JsonArray rules = new JsonArray();
                        for (String r : co.getRules()) {
                            rules.add(clean(r));
                        }
                        cjo.add("rules", rules);
                    }
                    command.add(cjo);
                }
            }
        }
        o.add("command", command);
        return o;
    }

    /**
     * Attaches compact graveyard/exile provenance recorded by ZoneMoveWatcher.
     * Only emitted when a specific card caused the move (or a replacement card
     * changed the destination); resolved spells and cleanup discards get no tag.
     */
    private static void addMoveReason(JsonObject cardJson, Game game, UUID cardId, Zone expectedZone) {
        if (game == null || cardId == null || cardJson == null) {
            return;
        }
        try {
            ZoneMoveWatcher watcher = game.getState().getWatcher(ZoneMoveWatcher.class);
            if (watcher == null) {
                return;
            }
            ZoneMoveWatcher.MoveInfo mv = watcher.getMove(cardId);
            if (mv == null || mv.summary == null || mv.summary.isEmpty()) {
                return;
            }
            if (mv.toZone == null || !mv.toZone.equals(expectedZone.name())) {
                return;
            }
            JsonObject r = new JsonObject();
            r.addProperty("kind", clean(mv.kind));
            r.addProperty("summary", clean(mv.summary));
            if (mv.sourceId != null && !mv.sourceId.isEmpty()) {
                r.addProperty("sourceId", mv.sourceId);
            }
            if (mv.sourceName != null && !mv.sourceName.isEmpty()) {
                r.addProperty("sourceName", clean(mv.sourceName));
            }
            if (mv.byPlayerId != null && !mv.byPlayerId.isEmpty()) {
                r.addProperty("byPlayerId", mv.byPlayerId);
            }
            if (mv.detail != null && !mv.detail.isEmpty()) {
                r.addProperty("detail", clean(mv.detail));
            }
            r.addProperty("turn", mv.turn);
            if (mv.step != null && !mv.step.isEmpty()) {
                r.addProperty("step", mv.step);
            }
            cardJson.add("moveReason", r);
        } catch (Throwable ignore) {
        }
    }

    private static void applyZoneZones(JsonObject root) {
        // Hand and stack already carry explicit zones. Command objects were
        // built with zone=command. Nothing else to post-process right now.
    }

    /**
     * Own library contents for the zone inspector, sorted by card name so the
     * physical library order is never revealed. Only ever sent to the seat
     * that owns the library (never broadcast, never to spectators).
     */
    public static JsonArray ownLibrary(Game game, UUID humanId) {
        JsonArray out = new JsonArray();
        if (game == null || humanId == null) {
            return out;
        }
        Player p = game.getPlayer(humanId);
        if (p == null) {
            return out;
        }
        List<Card> snapshot = new ArrayList<>();
        boolean ok = false;
        for (int attempt = 0; attempt < 4 && !ok; attempt++) {
            try {
                snapshot.clear();
                int expected = p.getLibrary().size();
                List<Card> cards = p.getLibrary().getCards(game);
                if (cards != null) {
                    snapshot.addAll(cards);
                }
                if (snapshot.size() == expected) {
                    ok = true;
                }
            } catch (Throwable ignore) {
            }
            if (!ok) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!ok) {
            return null; // caller reports a retryable failure
        }
        try {
            snapshot.sort((a, b) -> {
                String an = a != null ? s(a.getName()) : "";
                String bn = b != null ? s(b.getName()) : "";
                int c = an.compareToIgnoreCase(bn);
                if (c != 0) {
                    return c;
                }
                String aid = a != null && a.getId() != null ? a.getId().toString() : "";
                String bid = b != null && b.getId() != null ? b.getId().toString() : "";
                return aid.compareTo(bid);
            });
        } catch (Throwable ignore) {
        }
        for (Card c : snapshot) {
            try {
                out.add(cardFromGame(c, game, "library"));
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    private static String zoneOfCardView(CardView cv, GameView view) {
        try {
            if (cv.getZone() != null) {
                return cv.getZone().name().toLowerCase();
            }
        } catch (Throwable ignore) {
        }
        return "unknown";
    }

    private static JsonObject playableObjects(GameView view, Game game, UUID humanId) {
        JsonObject out = new JsonObject();
        Player human = humanId != null ? game.getPlayer(humanId) : null;
        UUID priorityPlayerId = game.getPriorityPlayerId();
        Player priorityPlayer = priorityPlayerId != null ? game.getPlayer(priorityPlayerId) : null;
        if (human == null || priorityPlayer == null) {
            return out;
        }
        Player controllingPlayer = game.getPlayer(priorityPlayer.getTurnControlledBy());
        if (controllingPlayer == null || !human.getId().equals(controllingPlayer.getId())) {
            return out;
        }
        Map<UUID, String> zoneByCard = new HashMap<>();
        // Which player's zone list holds the card. A card owned by an opponent
        // can still be playable by the human (Dire Fleet Daredevil, Etali,
        // Gonti, ...): the client needs the zone owner to attribute the
        // playable count and resolve the card face in the right exile/graveyard.
        Map<UUID, String> zoneOwnerByCard = new HashMap<>();
        String handOwner = humanId != null ? humanId.toString() : "";
        if (view.getMyHand() != null) {
            for (UUID id : view.getMyHand().keySet()) {
                zoneByCard.put(id, "hand");
                zoneOwnerByCard.put(id, handOwner);
            }
        }
        if (view.getStack() != null) {
            for (UUID id : view.getStack().keySet()) {
                zoneByCard.put(id, "stack");
                zoneOwnerByCard.put(id, "");
            }
        }
        Map<UUID, CardView> cardById = new HashMap<>();
        for (PlayerView pv : view.getPlayers()) {
            String ownerId = pv.getPlayerId() != null ? pv.getPlayerId().toString() : "";
            if (pv.getBattlefield() != null) {
                for (PermanentView p : pv.getBattlefield().values()) {
                    zoneByCard.put(p.getId(), "battlefield");
                    zoneOwnerByCard.put(p.getId(), ownerId);
                    cardById.put(p.getId(), p);
                }
            }
            if (pv.getGraveyard() != null) {
                for (CardView c : pv.getGraveyard().values()) {
                    zoneByCard.put(c.getId(), "graveyard");
                    zoneOwnerByCard.put(c.getId(), ownerId);
                    cardById.put(c.getId(), c);
                }
            }
            if (pv.getExile() != null) {
                for (CardView c : pv.getExile().values()) {
                    zoneByCard.put(c.getId(), "exile");
                    zoneOwnerByCard.put(c.getId(), ownerId);
                    cardById.put(c.getId(), c);
                }
            }
            if (pv.getCommandObjectList() != null) {
                for (CommandObjectView co : pv.getCommandObjectList()) {
                    zoneByCard.put(co.getId(), "command");
                    zoneOwnerByCard.put(co.getId(), ownerId);
                    if (co instanceof CardView) {
                        cardById.put(co.getId(), (CardView) co);
                    }
                }
            }
        }
        if (view.getMyHand() != null) {
            for (CardView c : view.getMyHand().values()) {
                cardById.put(c.getId(), c);
            }
        }
        try {
            // Actionable priority plays only. XMage's playable list also
            // contains mana abilities (tapping lands / mana rocks); those are
            // not priority actions - costs are paid through the mana payment
            // flow. Including them here made every untapped land look like
            // "something you can play" at every step (auto-pass never fired
            // and prompts offered "Activate <land> - {T}: Add ...").
            List<ActivatedAbility> playable = priorityPlayer.getPlayable(game, true);
            Map<String, JsonObject> byObject = new LinkedHashMap<>();
            Map<String, List<String>> namesByObject = new HashMap<>();
            Map<String, List<String>> idsByObject = new HashMap<>();
            for (ActivatedAbility ability : playable) {
                if (ability == null || ability.getSourceId() == null) {
                    continue;
                }
                if (ability instanceof ManaAbility) {
                    continue;
                }
                // X-only spells like Walking Ballista are "playable" at X=0 even
                // with zero mana, which makes the UI label them CAST when the
                // player cannot actually pay for a meaningful X. Require X>=1
                // to be affordable before exposing a spell as playable.
                if (ability instanceof SpellAbility && !canPayWithPositiveX(ability, priorityPlayer, game)) {
                    continue;
                }
                // Double-faced cards (battles, transforming creatures, MDFCs)
                // expose abilities keyed by a side-card id while the zones and
                // hand view are keyed by the main card id. Normalize to the main
                // card so the client can map the playable to its zone and so
                // clicking it sends the id XMage's priority handler expects.
                UUID oid = playableObjectId(game, ability.getSourceId());
                String key = oid.toString();
                JsonObject po = byObject.get(key);
                if (po == null) {
                    String zone = zoneByCard.getOrDefault(oid, "unknown");
                    CardView cv = cardById.get(oid);
                    String kind = "ability";
                    if ("hand".equals(zone)) {
                        kind = cv != null && cv.isLand() ? "land" : "spell";
                    } else if ("command".equals(zone)) {
                        kind = "spell";
                    } else if ("battlefield".equals(zone)) {
                        kind = "ability";
                    } else if ("stack".equals(zone)) {
                        kind = "stack";
                    } else if ("exile".equals(zone) || "graveyard".equals(zone)) {
                        kind = "play";
                    }
                    po = new JsonObject();
                    po.addProperty("zone", zone);
                    po.addProperty("kind", kind);
                    po.addProperty("zoneOwnerId", zoneOwnerByCard.getOrDefault(oid, ""));
                    byObject.put(key, po);
                    namesByObject.put(key, new ArrayList<>());
                    idsByObject.put(key, new ArrayList<>());
                }
                namesByObject.get(key).add(clean(ability.toString()));
                if (ability.getId() != null) {
                    idsByObject.get(key).add(ability.getId().toString());
                }
            }
            for (Map.Entry<String, JsonObject> e : byObject.entrySet()) {
                String key = e.getKey();
                JsonObject po = e.getValue();
                List<String> names = namesByObject.get(key);
                List<String> ids = idsByObject.get(key);
                po.addProperty("count", names.size());
                po.addProperty("importantCount", names.size());
                JsonArray nameArr = new JsonArray();
                for (String n : names) {
                    nameArr.add(n);
                }
                JsonArray idArr = new JsonArray();
                for (String id : ids) {
                    idArr.add(id);
                }
                po.add("abilityNames", nameArr);
                po.add("abilityIds", idArr);
                out.add(key, po);
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    /** Resolves a playable ability's source id to the main card id for double-faced cards. */
    static UUID playableObjectId(Game game, UUID sourceId) {
        if (sourceId == null) {
            return null;
        }
        if (game == null) {
            return sourceId;
        }
        try {
            Card c = game.getCard(sourceId);
            if (c == null) {
                mage.MageObject obj = game.getObject(sourceId);
                if (obj instanceof Card) {
                    c = (Card) obj;
                }
            }
            if (c != null) {
                Card main = c.getMainCard();
                if (main != null && main.getId() != null) {
                    return main.getId();
                }
            }
        } catch (Throwable ignore) {
        }
        return sourceId;
    }

    /**
     * True unless the spell has an X cost that is only affordable at X=0.
     * Non-X spells return true immediately. For X spells the fixed part of the
     * cost plus one X (e.g. {X}{X} -> {2}) must be payable from the player's
     * available mana, so Walking Ballista at X=0 with an empty pool is not
     * advertised as castable.
     */
    private static boolean canPayWithPositiveX(ActivatedAbility ability, Player player, Game game) {
        try {
            ManaCosts<?> costs = ability.getManaCostsToPay();
            if (costs == null || !costs.containsX()) {
                costs = ability.getManaCosts();
            }
            if (costs == null || !costs.containsX()) {
                return true;
            }
            ManaOptions available = player.getManaAvailable(game);
            return xCostAffordable(costs, available);
        } catch (Throwable ignore) {
            return true;
        }
    }

    /**
     * Package-private, game-free half of {@link #canPayWithPositiveX}: checks
     * whether the fixed cost plus one X is covered by any single mana option.
     * A null options list means "no mana at all" and only succeeds when X
     * costs nothing.
     */
    static boolean xCostAffordable(ManaCosts<?> costs, ManaOptions available) {
        if (costs == null || !costs.containsX()) {
            return true;
        }
        // Count the mana each X adds (e.g. {X}{X} adds 2 per X).
        int xInstances = 0;
        for (mage.abilities.costs.VariableCost vc : costs.getVariableCosts()) {
            if (vc instanceof mage.abilities.costs.mana.VariableManaCost) {
                xInstances += Math.max(1, ((mage.abilities.costs.mana.VariableManaCost) vc).getXInstancesCount());
            } else {
                xInstances += 1;
            }
        }
        if (xInstances <= 0) {
            return true;
        }
        Mana required = null;
        try {
            Mana fixed = costs.getMana();
            if (fixed != null) {
                required = fixed.copy();
            }
        } catch (Throwable ignore) {
        }
        if (required == null) {
            required = new Mana();
        }
        required.setGeneric(required.getGeneric() + xInstances);
        if (available == null) {
            return false;
        }
        for (Mana av : available) {
            // XMage semantics: receiver is the cost, argument is the pool.
            if (required.enough(av)) {
                return true;
            }
        }
        return false;
    }

    private static JsonObject manaVector(Mana m) {
        JsonObject o = new JsonObject();
        o.addProperty("white", m.getWhite());
        o.addProperty("blue", m.getBlue());
        o.addProperty("black", m.getBlack());
        o.addProperty("red", m.getRed());
        o.addProperty("green", m.getGreen());
        o.addProperty("colorless", m.getColorless());
        o.addProperty("generic", m.getGeneric());
        o.addProperty("any", m.getAny());
        return o;
    }

    /**
     * Human-controlled permanents with their usable mana abilities and the
     * concrete mana each ability can produce. This is what the payment UI
     * needs to let a player choose which lands/artifacts get tapped.
     */
    public static JsonArray manaSources(Game game, UUID humanId) {
        JsonArray out = new JsonArray();
        if (humanId == null) {
            return out;
        }
        Player human = game.getPlayer(humanId);
        if (human == null) {
            return out;
        }
        Set<UUID> commanders = new HashSet<>();
        try {
            commanders.addAll(human.getCommandersIds());
        } catch (Throwable ignore) {
        }
        try {
            for (Permanent p : game.getBattlefield().getAllPermanents()) {
                if (!humanId.equals(p.getControllerId())) {
                    continue;
                }
                JsonArray abilities = new JsonArray();
                boolean sourceAffordable = false;
                for (Ability ab : p.getAbilities(game)) {
                    if (!(ab instanceof ManaAbility) || !(ab instanceof ActivatedAbility)) {
                        continue;
                    }
                    ActivatedAbility act = (ActivatedAbility) ab;
                    boolean usable = true;
                    try {
                        usable = act.canActivate(humanId, game).canActivate();
                    } catch (Throwable t) {
                        usable = false;
                    }
                    if (!usable) {
                        continue;
                    }
                    JsonObject ao = new JsonObject();
                    ao.addProperty("id", act.getId() != null ? act.getId().toString() : "");
                    ao.addProperty("rule", clean(act.getRule()));
                    ao.addProperty("manaAbility", ab.isManaAbility());
                    JsonArray net = new JsonArray();
                    try {
                        List<Mana> list = ((ManaAbility) ab).getNetMana(game);
                        if (list != null) {
                            for (Mana m : list) {
                                net.add(manaVector(m));
                            }
                        }
                    } catch (Throwable t) {
                        ao.addProperty("manaError", t.getClass().getSimpleName());
                    }
                    ao.add("mana", net);
                    JsonArray types = new JsonArray();
                    try {
                        Set<ManaType> pts = ((ManaAbility) ab).getProducableManaTypes(game);
                        if (pts != null) {
                            for (ManaType mt : pts) {
                                types.add(mt.name());
                            }
                        }
                    } catch (Throwable ignore) {
                    }
                    ao.add("manaTypes", types);
                    // Staged payment metadata: the activation cost (e.g. Signet
                    // "{1}") and whether the current floating pool can pay it.
                    String manaCostText = "";
                    boolean needsMana = false;
                    boolean abilityAffordable = true;
                    try {
                        ManaCosts<?> activationCost = act.getManaCostsToPay();
                        if (activationCost != null && !activationCost.isEmpty()) {
                            needsMana = true;
                            manaCostText = clean(activationCost.getText());
                            abilityAffordable = canPoolCoverManaCost(activationCost, human.getManaPool());
                        }
                    } catch (Throwable ignore) {
                    }
                    ao.addProperty("manaCost", manaCostText);
                    ao.addProperty("needsMana", needsMana);
                    ao.addProperty("affordable", abilityAffordable);
                    if (abilityAffordable) {
                        sourceAffordable = true;
                    }
                    abilities.add(ao);
                }
                if (abilities.size() == 0) {
                    continue;
                }
                JsonObject so = new JsonObject();
                so.addProperty("id", p.getId().toString());
                so.addProperty("name", clean(p.getName()));
                so.addProperty("tapped", p.isTapped());
                so.addProperty("isLand", p.isLand(game));
                so.addProperty("isArtifact", p.isArtifact(game));
                so.addProperty("isCreature", p.isCreature(game));
                so.addProperty("isEnchantment", p.isEnchantment(game));
                so.addProperty("isToken", p instanceof mage.game.permanent.PermanentToken);
                so.addProperty("isCommander", commanders.contains(p.getId()));
                so.addProperty("affordableNow", sourceAffordable);
                so.add("abilities", abilities);
                out.add(so);
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    /** Pure check: can the floating pool cover this (unpaid) mana cost? */
    private static boolean canPoolCoverManaCost(ManaCost cost, ManaPool pool) {
        if (cost == null || pool == null) {
            return false;
        }
        try {
            Mana available = pool.getMana();
            for (Mana option : cost.getOptions()) {
                if (option != null && option.enough(available)) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** Small description of any UUID that may show up as a target. */
    public static JsonObject describeTarget(Game game, UUID id) {
        return describeTarget(game, id, null);
    }

    public static JsonObject describeTarget(Game game, UUID id, UUID viewerId) {
        String viewer = viewerId != null ? viewerId.toString() : "";
        JsonObject o = new JsonObject();
        if (id == null) {
            return o;
        }
        o.addProperty("id", id.toString());
        try {
            Player pl = game.getPlayer(id);
            if (pl != null) {
                o.addProperty("kind", "player");
                o.addProperty("name", clean(pl.getName()));
                o.addProperty("life", pl.getLife());
                return o;
            }
            Permanent perm = game.getPermanent(id);
            if (perm != null) {
                o.addProperty("kind", "permanent");
                o.addProperty("name", clean(perm.getName()));
                o.addProperty("controllerId", perm.getControllerId() != null ? perm.getControllerId().toString() : "");
                o.addProperty("tapped", perm.isTapped());
                try {
                    Card pc = game.getCard(perm.getId());
                    if (pc != null) {
                        addCardFace(o, pc, game, viewerId);
                    }
                } catch (Throwable ignore) {
                }
                applyFaceDownPrivacyForCard(o, perm.isFaceDown(game), viewer, perm.getId(), game, false);
                return o;
            }
            Zone zone = game.getState().getZone(id);
            if (zone != null) {
                o.addProperty("zone", zone.name());
            }
            Card card = game.getCard(id);
            if (card != null) {
                o.addProperty("kind", zone == Zone.STACK ? "stack" : "card");
                // Full card face (cost, type, rules, art lookup ids) so the
                // client's card chooser can show real cards for hidden-zone
                // targets (scry, surveil, search, discard, exile...). Target ids
                // are only ever sent to the player making the choice.
                addCardFace(o, card, game, viewerId);
                if (!o.has("name")) {
                    o.addProperty("name", clean(card.getName()));
                }
                applyFaceDownPrivacyForCard(o, card.isFaceDown(game), viewer, card.getId(), game, false);
                return o;
            }
            MageObject obj = game.getObject(id);
            if (obj != null) {
                o.addProperty("kind", "object");
                o.addProperty("name", clean(obj.getName()));
                return o;
            }
        } catch (Throwable t) {
            o.addProperty("describeError", t.getClass().getSimpleName());
        }
        o.addProperty("kind", "unknown");
        o.addProperty("name", "");
        return o;
    }

    /** Adds full card-face fields (cost, type, rules, art lookup ids) to a target description. */
    private static void addCardFace(JsonObject o, Card card, Game game, UUID viewerId) {
        try {
            boolean show = false;
            boolean faceDown = false;
            if (viewerId != null && card != null) {
                try {
                    faceDown = card.isFaceDown(game);
                    show = faceDown ? faceDownVisibleTo(card, game, viewerId)
                            : CardUtil.canShowAsControlled(card, viewerId);
                } catch (Throwable ignore) {
                }
            }
            JsonObject face = null;
            if (faceDown && show) {
                face = visibleFaceDownCardJson(card, game, viewerId != null ? viewerId.toString() : "", null, null);
            }
            if (face == null) {
                face = card(new CardView(card, game, show));
            }
            for (Map.Entry<String, JsonElement> e : face.entrySet()) {
                if (!o.has(e.getKey())) {
                    o.add(e.getKey(), e.getValue());
                }
            }
            if (!o.has("name")) {
                o.addProperty("name", clean(card.getName()));
            }
        } catch (Throwable ignore) {
        }
    }

    /** Convert a collection of Card objects to JSON card arrays (query piles/cards). */
    public static JsonArray cards(Game game, Collection<? extends Card> list, UUID createdForPlayerId) {
        JsonArray arr = new JsonArray();
        if (list == null) {
            return arr;
        }
        String viewerId = createdForPlayerId != null ? createdForPlayerId.toString() : "";
        for (Card card : list) {
            if (card == null) {
                continue;
            }
            try {
                boolean faceDown = card.isFaceDown(game);
                boolean show = createdForPlayerId != null
                        && (faceDown ? faceDownVisibleTo(card, game, createdForPlayerId)
                                : CardUtil.canShowAsControlled(card, createdForPlayerId));
                JsonObject cjo = null;
                if (faceDown && show) {
                    cjo = visibleFaceDownCardJson(card, game, viewerId, null, null);
                }
                if (cjo == null) {
                    cjo = card(new CardView(card, game, show));
                }
                applyFaceDownPrivacyForCard(cjo, card.isFaceDown(game), viewerId, card.getId(), game, false);
                arr.add(cjo);
            } catch (Throwable t) {
                JsonObject o = new JsonObject();
                o.addProperty("id", card.getId().toString());
                o.addProperty("name", clean(card.getName()));
                applyFaceDownPrivacyForCard(o, card.isFaceDown(game), viewerId, card.getId(), game, false);
                arr.add(o);
            }
        }
        return arr;
    }
}
