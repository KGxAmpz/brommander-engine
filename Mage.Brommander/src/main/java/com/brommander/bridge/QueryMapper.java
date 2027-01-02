package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import mage.MageObject;
import mage.abilities.Ability;
import mage.abilities.ActivatedAbility;
import mage.abilities.TriggeredAbility;
import mage.cards.Card;
import mage.choices.Choice;
import mage.constants.MultiAmountType;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;
import mage.game.permanent.Permanent;
import mage.players.Player;
import mage.util.MultiAmountMessage;
import mage.view.PermanentView;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Converts a XMage PlayerQueryEvent into the bridge's JSON query message.
 */
public final class QueryMapper {

    private QueryMapper() {
    }

    public static JsonObject query(PlayerQueryEvent ev, Game game, UUID humanId, String queryId) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "query");
        o.addProperty("id", queryId);
        o.addProperty("queryType", ev.getQueryType().name());
        o.addProperty("playerId", ev.getPlayerId() != null ? ev.getPlayerId().toString() : "");
        String msg = BridgeJson.clean(ev.getMessage());
        o.addProperty("message", msg);

        Map<String, Serializable> options = ev.getOptions();
        JsonObject optJson = BridgeJson.optionsToJson(options);
        o.add("options", optJson);
        addButtonHints(o, options);
        if (options != null && options.get("ui.selectionMode") != null) {
            o.addProperty("selectionMode", String.valueOf(options.get("ui.selectionMode")));
        }
        if (msg.contains("(selected ")) {
            o.addProperty("multiSelect", true);
        }

        switch (ev.getQueryType()) {
            case ASK:
                o.addProperty("responseType", "boolean");
                o.addProperty("required", true);
                break;

            case SELECT: {
                boolean attackers = false;
                boolean blockers = false;
                if (options != null) {
                    attackers = options.containsKey("possibleAttackers");
                    blockers = options.containsKey("possibleBlockers");
                }
                if ("Select attackers".equals(msg) || attackers) {
                    o.addProperty("responseType", "attackers");
                    o.add("possibleAttackers", optJson.get("possibleAttackers"));
                } else if ("Select blockers".equals(msg) || blockers) {
                    o.addProperty("responseType", "blockers");
                    o.add("possibleBlockers", optJson.get("possibleBlockers"));
                } else {
                    o.addProperty("responseType", "priority");
                }
                o.addProperty("required", false);
                break;
            }

            case PICK_TARGET: {
                o.addProperty("responseType", "uuid");
                o.addProperty("required", ev.isRequired());
                JsonArray targets = new JsonArray();
                Set<String> targetIds = new TreeSet<>();
                if (ev.getTargets() != null) {
                    for (UUID id : ev.getTargets()) {
                        targetIds.add(id.toString());
                    }
                }
                if (options != null) {
                    Object pt = options.get("possibleTargets");
                    if (pt instanceof Collection<?>) {
                        for (Object item : (Collection<?>) pt) {
                            if (item instanceof UUID) {
                                targetIds.add(item.toString());
                            }
                        }
                    }
                }
                for (String id : targetIds) {
                    targets.add(id);
                }
                o.add("targets", targets);
                if (options != null) {
                    o.add("possibleTargets", BridgeJson.value(options.get("possibleTargets")));
                    o.add("chosenTargets", BridgeJson.value(options.get("chosenTargets")));
                }
                if (ev.getCards() != null) {
                    Collection<Card> cards = ev.getCards().getCards(game);
                    o.add("cards", BridgeJson.cards(game, cards, humanId));
                }
                if (ev.getPerms() != null) {
                    JsonArray perms = new JsonArray();
                    for (Permanent perm : ev.getPerms()) {
                        PermanentView pv = new PermanentView(perm, game.getCard(perm.getId()), humanId, game);
                        boolean commander = false;
                        try {
                            Player ctrl = game.getPlayer(perm.getControllerId());
                            commander = ctrl != null && ctrl.getCommandersIds().contains(perm.getId());
                        } catch (Throwable ignore) {
                        }
                        JsonObject permJson = BridgeJson.permanent(pv, perm.getControllerId() != null ? perm.getControllerId().toString() : "", commander);
                        BridgeJson.applyFaceDownPrivacy(permJson, pv.isFaceDown(), humanId != null ? humanId.toString() : "", perm.getControllerId(), perm.getOwnerId(), false);
                        perms.add(permJson);
                    }
                    o.add("perms", perms);
                }
                JsonArray info = new JsonArray();
                for (String id : targetIds) {
                    try {
                        info.add(BridgeJson.describeTarget(game, UUID.fromString(id), humanId));
                    } catch (Throwable ignore) {
                    }
                }
                o.add("targetInfo", info);
                break;
            }

            case PICK_ABILITY: {
                o.addProperty("responseType", "uuid");
                o.addProperty("required", ev.isRequired());
                o.add("abilities", abilities(game, ev.getAbilities(), null));
                break;
            }

            case CHOOSE_ABILITY: {
                o.addProperty("responseType", "uuid");
                o.addProperty("required", true);
                String objectName = null;
                if (ev.getChoices() != null && !ev.getChoices().isEmpty()) {
                    objectName = ev.getChoices().iterator().next();
                }
                o.addProperty("objectName", BridgeJson.s(objectName));
                o.add("abilities", abilities(game, ev.getAbilities(), objectName));
                break;
            }

            case CHOOSE_MODE: {
                o.addProperty("responseType", "uuid");
                o.addProperty("required", true);
                JsonArray modes = new JsonArray();
                if (ev.getModes() != null) {
                    for (Map.Entry<UUID, String> e : ev.getModes().entrySet()) {
                        JsonObject m = new JsonObject();
                        m.addProperty("id", e.getKey().toString());
                        m.addProperty("label", BridgeJson.clean(e.getValue()));
                        modes.add(m);
                    }
                }
                o.add("modes", modes);
                break;
            }

            case CHOOSE_PILE: {
                o.addProperty("responseType", "boolean");
                o.addProperty("required", true);
                o.add("pile1", BridgeJson.cards(game, ev.getPile1(), humanId));
                o.add("pile2", BridgeJson.cards(game, ev.getPile2(), humanId));
                break;
            }

            case CHOOSE_CHOICE: {
                o.addProperty("responseType", "string");
                Choice choice = ev.getChoice();
                if (choice == null) {
                    o.addProperty("required", false);
                    break;
                }
                o.addProperty("message", BridgeJson.clean(choice.getMessage()));
                o.addProperty("subMessage", BridgeJson.clean(choice.getSubMessage()));
                o.addProperty("required", choice.isRequired());
                o.addProperty("keyChoice", choice.isKeyChoice());
                o.addProperty("manaColorChoice", choice.isManaColorChoice());
                o.addProperty("specialEnabled", choice.isSpecialEnabled());
                o.addProperty("specialCanBeEmpty", choice.isSpecialCanBeEmpty());
                o.addProperty("specialText", BridgeJson.clean(choice.getSpecialText()));
                o.addProperty("specialHint", BridgeJson.clean(choice.getSpecialHint()));
                if (choice.getHintType() != null) {
                    o.addProperty("hintType", choice.getHintType().name());
                }
                JsonArray keys = new JsonArray();
                JsonArray labels = new JsonArray();
                if (choice.isKeyChoice()) {
                    Map<String, String> keyChoices = choice.getKeyChoices();
                    if (keyChoices != null) {
                        for (Map.Entry<String, String> e : keyChoices.entrySet()) {
                            keys.add(e.getKey());
                            labels.add(BridgeJson.clean(e.getValue()));
                        }
                    }
                } else {
                    Set<String> choices = choice.getChoices();
                    if (choices != null) {
                        for (String c : choices) {
                            keys.add(c);
                            labels.add(BridgeJson.clean(c));
                        }
                    }
                }
                o.add("choiceKeys", keys);
                o.add("choiceLabels", labels);
                if (choice.getSortData() != null) {
                    o.add("sortData", BridgeJson.value(choice.getSortData()));
                }
                if (choice.getHintData() != null) {
                    o.add("hintData", BridgeJson.value(choice.getHintData()));
                }
                break;
            }

            case PLAY_MANA:
                o.addProperty("responseType", "uuid|boolean|string|mana");
                o.addProperty("required", true);
                if (options != null) {
                    if (options.containsKey("manaPaymentStaged")) {
                        o.addProperty("manaPaymentStaged", Boolean.TRUE.equals(options.get("manaPaymentStaged")));
                    }
                    if (options.containsKey("manaPaymentReady")) {
                        o.addProperty("manaPaymentReady", Boolean.TRUE.equals(options.get("manaPaymentReady")));
                    }
                }
                break;

            case PLAY_X_MANA:
                o.addProperty("responseType", "boolean");
                o.addProperty("required", true);
                break;

            case AMOUNT:
                o.addProperty("responseType", "integer");
                o.addProperty("required", true);
                o.addProperty("min", ev.getMin());
                o.addProperty("max", ev.getMax());
                break;

            case MULTI_AMOUNT: {
                o.addProperty("responseType", "string");
                o.addProperty("required", true);
                o.addProperty("min", ev.getMin());
                o.addProperty("max", ev.getMax());
                JsonArray msgs = new JsonArray();
                if (ev.getMessages() != null) {
                    for (MultiAmountMessage m : ev.getMessages()) {
                        JsonObject mo = new JsonObject();
                        mo.addProperty("message", BridgeJson.clean(m.message));
                        mo.addProperty("min", m.min);
                        mo.addProperty("max", m.max);
                        mo.addProperty("defaultValue", m.defaultValue);
                        msgs.add(mo);
                    }
                    List<Integer> defaults = MultiAmountType.prepareDefaultValues(ev.getMessages(), ev.getMin(), ev.getMax());
                    JsonArray da = new JsonArray();
                    StringBuilder encoded = new StringBuilder();
                    for (int i = 0; i < defaults.size(); i++) {
                        da.add(defaults.get(i));
                        if (i > 0) {
                            encoded.append(' ');
                        }
                        encoded.append(defaults.get(i));
                    }
                    o.add("messages", msgs);
                    o.add("defaults", da);
                    o.addProperty("defaultAnswer", encoded.toString());
                } else {
                    o.add("messages", msgs);
                }
                break;
            }

            case PERSONAL_MESSAGE:
                o.addProperty("responseType", "none");
                break;

            default:
                o.addProperty("responseType", "unsupported");
                o.addProperty("unsupported", true);
                break;
        }
        return o;
    }

    private static void addButtonHints(JsonObject o, Map<String, Serializable> options) {
        if (options == null) {
            return;
        }
        if (options.get("UI.left.btn.text") != null) {
            o.addProperty("leftButton", BridgeJson.clean(String.valueOf(options.get("UI.left.btn.text"))));
        }
        if (options.get("UI.right.btn.text") != null) {
            o.addProperty("rightButton", BridgeJson.clean(String.valueOf(options.get("UI.right.btn.text"))));
        }
        if (options.get("specialButton") != null) {
            o.addProperty("specialButton", BridgeJson.clean(String.valueOf(options.get("specialButton"))));
        }
        if (options.get("secondMessage") != null) {
            o.addProperty("secondMessage", BridgeJson.clean(String.valueOf(options.get("secondMessage"))));
        }
        if (options.get("hintText") != null) {
            o.addProperty("hintText", BridgeJson.clean(String.valueOf(options.get("hintText"))));
        }
    }

    private static JsonArray abilities(Game game, List<? extends Ability> abilities, String objectName) {
        JsonArray arr = new JsonArray();
        if (abilities == null) {
            return arr;
        }
        for (Ability ab : abilities) {
            JsonObject ao = new JsonObject();
            try {
                ao.addProperty("id", ab.getId() != null ? ab.getId().toString() : "");
                ao.addProperty("originalId", ab.getOriginalId() != null ? ab.getOriginalId().toString() : "");
                UUID sourceId = ab.getSourceId();
                ao.addProperty("sourceId", sourceId != null ? sourceId.toString() : "");
                MageObject src = sourceId != null ? game.getObject(sourceId) : null;
                String srcName = src != null ? BridgeJson.clean(src.getName()) : "";
                ao.addProperty("sourceName", srcName);
                String ruleSource = objectName != null && !objectName.isEmpty()
                        ? objectName
                        : (ab instanceof TriggeredAbility && src != null ? src.getName() : null);
                String rule = BridgeJson.clean(ab.getRule(ruleSource));
                ao.addProperty("rule", rule);
                ao.addProperty("name", !srcName.isEmpty() ? srcName : rule);
                if (ab.getZone() != null) {
                    ao.addProperty("zone", ab.getZone().name());
                }
                if (ab.getAbilityType() != null) {
                    ao.addProperty("abilityType", ab.getAbilityType().name());
                }
                ao.addProperty("isManaAbility", ab.isManaAbility());
                ao.addProperty("isManaActivatedAbility", ab.isManaActivatedAbility());
            } catch (Throwable t) {
                ao.addProperty("mapError", t.getClass().getSimpleName() + ": " + BridgeJson.s(t.getMessage()));
            }
            arr.add(ao);
        }
        return arr;
    }
}
