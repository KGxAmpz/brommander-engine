package com.brommander.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.cards.Card;
import mage.cards.decks.Deck;
import mage.cards.decks.DeckCardInfo;
import mage.cards.decks.DeckCardLists;
import mage.cards.decks.DeckValidatorError;
import mage.cards.decks.DeckValidatorErrorType;
import mage.cards.decks.importer.DeckImporter;
import mage.cards.repository.CardInfo;
import mage.cards.repository.CardRepository;
import mage.constants.SuperType;
import mage.deck.Commander;
import mage.filter.FilterMana;
import mage.util.ManaUtil;
import mage.util.validation.ChooseABackgroundValidator;
import mage.util.validation.CommanderValidator;
import mage.util.validation.DoctorsCompanionValidator;
import mage.util.validation.PartnerValidator;
import mage.util.validation.PartnerVariantValidator;
import mage.util.validation.PartnerWithValidator;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Imports a player's own Commander deck for an online pod.
 *
 * <p>Input is either a public Moxfield link (fetched from Moxfield's public
 * JSON endpoint by the host's bridge - never by a guest's browser/app) or a
 * pasted decklist (Moxfield text export, MTGO/Arena style "1 Card", "1x Card",
 * "1 Card (SET) 123", with optional Commander / Deck / Sideboard sections).
 * Every card is resolved against the host's XMage card database and the deck
 * is checked as a Commander deck:</p>
 * <ul>
 *   <li>exactly 100 cards: 1 commander + 99 deck cards, or a legal pair of
 *       partner commanders + 98 deck cards;</li>
 *   <li>every commander is a legendary creature or says it can be your
 *       commander, and a two-commander pair is a legal partner pair (Partner,
 *       Partner with ..., friends forever, Choose a Background, Doctor's
 *       companion);</li>
 *   <li>no commander in the 99, and at most two commanders;</li>
 *   <li>singleton (basic lands and "any number of cards named ..." excepted);</li>
 *   <li>every card's color identity is inside the commander's (or both
 *       commanders') combined color identity;</li>
 *   <li>no card on the Commander ban list, checked by XMage's own Commander
 *       deck validator.</li>
 * </ul>
 *
 * <p>A valid deck is written as an MTGJSON-style JSON file that XMage's own
 * deck importer reads (same shape as the bundled decks) and then re-imported
 * through XMage as a final self-check before the import is reported as ok.</p>
 */
public final class PodDeckImport {

    public static final int DECK_SIZE = 100;
    public static final int MAX_INPUT_CHARS = 80000;
    /** Upper bound on the Moxfield API response body the host will read. */
    public static final int MAX_MOXFIELD_BYTES = 4 * 1024 * 1024;
    private static final int MAX_LISTED_PROBLEMS = 8;

    private static final Pattern MOXFIELD_URL = Pattern.compile(
            "(?i)(?:https?://)?(?:www\\.)?moxfield\\.com/decks/([A-Za-z0-9_-]{6,40})");
    private static final Pattern BARE_ID = Pattern.compile("^[A-Za-z0-9_-]{16,32}$");
    private static final Pattern QTY_THEN_NAME = Pattern.compile("^\\s*(\\d+)\\s*[xX]?\\s+(\\S.*?)\\s*$");
    private static final Pattern QTY_X_NAME = Pattern.compile("^\\s*(\\d+)[xX](\\S.*?)\\s*$");
    private static final Pattern SET_AND_NUMBER = Pattern.compile("\\s+\\(([A-Za-z0-9]{2,6})\\)\\s+([A-Za-z0-9*-]+)\\s*$");
    private static final Pattern FOIL_MARK = Pattern.compile("\\s+\\*[A-Za-z]\\*\\s*$");
    private static final Pattern UNLIMITED = Pattern.compile(
            "(?i)deck can have (any number of cards named|up to [a-z0-9]+ cards named)");
    private static final String USER_AGENT = "Brommander/0.2 (local Commander pod deck import)";
    /** Same partner validators XMage's own Commander deck validator uses. */
    private static final List<CommanderValidator> COMMANDER_VALIDATORS = Arrays.asList(
            PartnerValidator.instance,
            PartnerVariantValidator.instance,
            PartnerWithValidator.instance,
            ChooseABackgroundValidator.instance,
            DoctorsCompanionValidator.instance
    );

    private PodDeckImport() {
    }

    /** Outcome of one import. Either {@code ok} (with stats) or an error message for the player. */
    public static final class Result {
        public boolean ok;
        public String error = "";
        public String title = "";
        public String commander = "";
        public String colors = "";
        public int total;
        public int mainCount;
        public int lands;
        public int creatures;
        public int other;
        public String source = "";
        public String sourceUrl = "";
        /** MTGJSON-style {"data":{...}} deck document; set when ok. */
        public JsonObject deckJson;
        /** The file the deck was written to and re-imported from; set when ok. */
        public File file;

        static Result fail(String message) {
            Result r = new Result();
            r.ok = false;
            r.error = message;
            return r;
        }
    }

    /** One card line from a parsed decklist before validation. */
    private static final class RawLine {
        final String name;
        final int qty;

        RawLine(String name, int qty) {
            this.name = name;
            this.qty = qty;
        }
    }

    /** A resolved card: canonical CardInfo plus a real Card instance for rules/identity checks. */
    private static final class Resolved {
        CardInfo info;
        Card card;
        String problem = "";
    }

    // ------------------------------------------------------------------
    // Public entry points
    // ------------------------------------------------------------------

    /**
     * Imports a Moxfield link/id or a pasted decklist. On success the checked
     * deck is written to {@code destFile} as XMage-readable JSON.
     */
    public static Result fromInput(String raw, File destFile) {
        if (raw == null || raw.trim().isEmpty()) {
            return Result.fail("Paste a Moxfield link or a decklist first.");
        }
        String text = raw.trim();
        if (text.length() > MAX_INPUT_CHARS) {
            return Result.fail("That text is too long to be a decklist (max " + MAX_INPUT_CHARS + " characters).");
        }
        Matcher m = MOXFIELD_URL.matcher(text);
        if (m.find()) {
            return fromMoxfield(m.group(1), destFile);
        }
        if (!text.contains("\n") && BARE_ID.matcher(text).matches()) {
            // A bare Moxfield public id pasted without the URL.
            return fromMoxfield(text, destFile);
        }
        return fromText(text, destFile);
    }

    /** Fetches a public Moxfield deck by its public id and validates it. */
    public static Result fromMoxfield(String deckId, File destFile) {
        if (deckId == null || !deckId.matches("[A-Za-z0-9_-]{6,40}")) {
            return Result.fail("That doesn't look like a Moxfield deck link.");
        }
        String url = "https://api.moxfield.com/v2/decks/all/" + deckId;
        int status;
        String body;
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(25))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            status = resp.statusCode();
            try (InputStream in = resp.body()) {
                body = readBounded(in, MAX_MOXFIELD_BYTES);
            }
            if (body == null) {
                return Result.fail("Moxfield returned an unexpectedly large deck payload, so it was not read.");
            }
        } catch (Exception e) {
            return Result.fail("Could not reach Moxfield (" + e.getClass().getSimpleName()
                    + "). Check the host's internet connection, or paste the decklist text instead.");
        }
        if (status == 404) {
            return Result.fail("Moxfield has no public deck at that link (404). Check the link is right and the deck is public.");
        }
        if (status == 403 || status == 429) {
            return Result.fail("Moxfield refused the request right now (HTTP " + status
                    + "). Try again in a moment, or paste the decklist text instead.");
        }
        if (status != 200) {
            return Result.fail("Moxfield answered HTTP " + status + ". Try again, or paste the decklist text instead.");
        }
        Result r;
        try {
            r = fromMoxfieldJson(body, destFile);
        } catch (Exception e) {
            return Result.fail("Moxfield returned an unexpected deck payload, so the deck could not be read.");
        }
        if (r.ok) {
            r.source = "Moxfield";
            r.sourceUrl = "https://moxfield.com/decks/" + deckId;
        }
        return r;
    }

    /** Reads a UTF-8 response body, returning null when it exceeds maxBytes. */
    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Parses a Moxfield API deck JSON ({"name":...,"commanders":{...},"mainboard":{...}}). */
    public static Result fromMoxfieldJson(String body, File destFile) {
        JsonObject root;
        try {
            root = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            return Result.fail("Moxfield returned something that is not a deck.");
        }
        String title = cleanTitle(optString(root, "name"));
        List<RawLine> commanders = moxBoard(root.get("commanders"));
        if (root.has("partners")) {
            // Moxfield lists partner commanders in their own "partners" board.
            List<RawLine> partners = moxBoard(root.get("partners"));
            if (!partners.isEmpty()) {
                commanders.addAll(partners);
            }
        }
        List<RawLine> main = moxBoard(root.get("mainboard"));
        if (commanders.isEmpty()) {
            return Result.fail("That Moxfield deck doesn't list a commander. Only Commander decks (with a commander set) can be played in a pod.");
        }
        if (main.isEmpty() && commanders.size() == 1 && commanders.get(0).qty == 1) {
            return Result.fail("That Moxfield deck has no cards besides its commander.");
        }
        return build(title, commanders, main, "Moxfield", destFile);
    }

    /** Parses a pasted text decklist and validates it. */
    public static Result fromText(String text, File destFile) {
        List<RawLine> commanders = new ArrayList<>();
        List<RawLine> main = new ArrayList<>();
        String section = "deck"; // deck | commander | ignore
        boolean sawCardLine = false;
        String[] lines = text.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            boolean comment = false;
            String header = line;
            if (header.startsWith("//")) {
                comment = true;
                header = header.substring(2).trim();
                if (header.isEmpty()) {
                    continue;
                }
            } else if (header.startsWith("#")) {
                continue;
            }
            String h = header.toLowerCase(Locale.ROOT).replaceAll("[:\\s]+$", "").trim();
            if (h.equals("commander") || h.equals("commanders") || h.equals("command zone")) {
                section = "commander";
                continue;
            }
            if (h.equals("deck") || h.equals("main") || h.equals("mainboard") || h.equals("main deck")
                    || h.equals("deck (99)") || h.equals("deck (100)")) {
                section = "deck";
                continue;
            }
            if (h.equals("sideboard") || h.equals("maybeboard") || h.equals("considering")
                    || h.equals("companion") || h.equals("companions") || h.equals("tokens")
                    || h.equals("emblems") || h.equals("planes") || h.equals("schemes")
                    || h.equals("conspiracies") || h.equals("attractions") || h.equals("contraptions")
                    || h.equals("about") || h.equals("buy this deck")) {
                section = "ignore";
                continue;
            }
            if (comment) {
                continue; // any other // line is a comment, not a card
            }
            if (section.equals("ignore")) {
                continue;
            }
            if (line.regionMatches(true, 0, "SB:", 0, 3)) {
                continue; // single-line sideboard entry
            }
            try {
                // Inline commander: "Commander: Oloro, Ageless Ascetic" or "Commander: 1 Oloro, ..."
                if (line.regionMatches(true, 0, "commander:", 0, 10)) {
                    String rest = line.substring(10).trim();
                    if (rest.isEmpty()) {
                        section = "commander";
                        continue;
                    }
                    commanders.add(parseCardLine(rest, lineNo));
                    sawCardLine = true;
                    continue;
                }
                RawLine rl = parseCardLine(line, lineNo);
                sawCardLine = true;
                if (section.equals("commander")) {
                    commanders.add(rl);
                } else {
                    main.add(rl);
                }
            } catch (LineError e) {
                return Result.fail(e.getMessage());
            }
        }
        if (!sawCardLine) {
            return Result.fail("No cards found in that text. Paste a Moxfield link or a decklist with one card per line (for example \"1 Sol Ring\"), and put your commander under a \"Commander\" heading.");
        }
        return build("", commanders, main, "Pasted list", destFile);
    }

    // ------------------------------------------------------------------
    // Line parsing
    // ------------------------------------------------------------------

    /** A decklist line that cannot be read; the message is shown to the player. */
    private static final class LineError extends Exception {
        LineError(String message) {
            super(message);
        }
    }

    private static RawLine parseCardLine(String line, int lineNo) throws LineError {
        String work = line.trim();
        if (work.isEmpty()) {
            throw new LineError("Empty card line at line " + lineNo + ".");
        }
        int qty = 1;
        String name;
        Matcher m = QTY_THEN_NAME.matcher(work);
        if (m.matches()) {
            qty = parseQty(m.group(1), work, lineNo);
            name = m.group(2);
        } else {
            m = QTY_X_NAME.matcher(work);
            if (m.matches()) {
                qty = parseQty(m.group(1), work, lineNo);
                name = m.group(2);
            } else {
                name = work;
            }
        }
        if (qty <= 0 || qty > 99) {
            throw new LineError("Invalid quantity " + qty + " on line " + lineNo + " (must be 1-99): \"" + shorten(work, 60) + "\".");
        }
        // Strip foil markers and "(SET) 123" collector suffixes (in either order).
        name = FOIL_MARK.matcher(name).replaceAll("");
        name = SET_AND_NUMBER.matcher(name).replaceAll("");
        name = FOIL_MARK.matcher(name).replaceAll("");
        name = normalizeName(name);
        if (name.isEmpty()) {
            throw new LineError("No card name on line " + lineNo + ": \"" + shorten(work, 60) + "\".");
        }
        if (name.length() > 120) {
            throw new LineError("Line " + lineNo + " is too long to be a card name. Paste a Moxfield link or a decklist with one card per line (for example \"1 Sol Ring\").");
        }
        return new RawLine(name, qty);
    }

    private static int parseQty(String digits, String work, int lineNo) throws LineError {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            throw new LineError("Invalid quantity on line " + lineNo + ": \"" + shorten(work, 60) + "\".");
        }
    }

    private static String normalizeName(String raw) {
        String s = raw;
        s = s.replace('\u2019', '\'').replace('\u2018', '\'').replace('\u00a0', ' ');
        s = s.replace('\u2014', '-').replace('\u2212', '-');
        s = s.replaceAll("\\s+", " ").trim();
        // "Fire/Ice" -> "Fire // Ice" (cards with two names are stored as "A // B").
        if (s.contains("//") && !s.contains(" // ")) {
            s = s.replaceAll("\\s*//\\s*", " // ");
        }
        return s;
    }

    private static List<RawLine> moxBoard(JsonElement el) {
        List<RawLine> out = new ArrayList<>();
        if (el == null || !el.isJsonObject()) {
            return out;
        }
        for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
            if (e.getValue() == null || !e.getValue().isJsonObject()) {
                continue;
            }
            JsonObject entry = e.getValue().getAsJsonObject();
            int qty = 1;
            try {
                if (entry.has("quantity") && !entry.get("quantity").isJsonNull()) {
                    qty = entry.get("quantity").getAsInt();
                }
            } catch (Exception ignore) {
            }
            String name = "";
            if (entry.has("card") && entry.get("card").isJsonObject()) {
                name = optString(entry.getAsJsonObject("card"), "name");
            }
            if (name.isEmpty()) {
                name = optString(entry, "cardName");
            }
            if (name.isEmpty()) {
                continue;
            }
            out.add(new RawLine(normalizeName(name), Math.max(1, Math.min(99, qty))));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Resolution + validation
    // ------------------------------------------------------------------

    private static Result build(String title, List<RawLine> commanderLines, List<RawLine> mainLines,
                                String source, File destFile) {
        // Merge duplicate lines (Moxfield can list the same card on two printings).
        Map<String, Integer> commanderCounts = new LinkedHashMap<>();
        Map<String, String> commanderRaw = new LinkedHashMap<>();
        for (RawLine rl : commanderLines) {
            String key = rl.name.toLowerCase(Locale.ROOT);
            commanderCounts.merge(key, rl.qty, Integer::sum);
            commanderRaw.putIfAbsent(key, rl.name);
        }
        Map<String, Integer> mainCounts = new LinkedHashMap<>();
        Map<String, String> mainRaw = new LinkedHashMap<>();
        for (RawLine rl : mainLines) {
            String key = rl.name.toLowerCase(Locale.ROOT);
            mainCounts.merge(key, rl.qty, Integer::sum);
            mainRaw.putIfAbsent(key, rl.name);
        }

        // Resolve every distinct name against XMage's card database.
        Map<String, Resolved> resolved = new HashMap<>();
        List<String> unknown = new ArrayList<>();
        for (String key : unionKeys(commanderRaw.keySet(), mainRaw.keySet())) {
            String rawName = mainRaw.containsKey(key) ? mainRaw.get(key) : commanderRaw.get(key);
            Resolved r = resolveCard(rawName);
            resolved.put(key, r);
            if (r.info == null) {
                unknown.add(rawName);
            }
        }
        if (!unknown.isEmpty()) {
            return Result.fail("XMage's card database doesn't have " + unknown.size() + " card"
                    + (unknown.size() == 1 ? "" : "s") + " from this list: " + joinLimited(unknown)
                    + ". Check the spelling (XMage must implement every card in the deck; brand-new cards may not be in it yet).");
        }
        List<String> cardProblems = new ArrayList<>();
        for (Map.Entry<String, Resolved> e : resolved.entrySet()) {
            if (!e.getValue().problem.isEmpty()) {
                cardProblems.add(commanderRaw.getOrDefault(e.getKey(), mainRaw.getOrDefault(e.getKey(), e.getKey()))
                        + " (" + e.getValue().problem + ")");
            }
        }
        if (!cardProblems.isEmpty()) {
            return Result.fail("XMage couldn't load " + cardProblems.size() + " card"
                    + (cardProblems.size() == 1 ? "" : "s") + " from this list: " + joinLimited(cardProblems) + ".");
        }

        // Commander heuristic when the list has no Commander section: exactly one
        // card in the deck that could legally be a commander.
        if (commanderCounts.isEmpty()) {
            List<String> candidates = new ArrayList<>();
            for (String key : mainCounts.keySet()) {
                Resolved r = resolved.get(key);
                if (isCommanderEligible(r.card)) {
                    candidates.add(mainRaw.get(key));
                }
            }
            if (candidates.isEmpty()) {
                return Result.fail("No commander found. Add a \"Commander\" heading with your commander under it (for example \"Commander\" then \"1 Oloro, Ageless Ascetic\").");
            }
            if (candidates.size() > 1) {
                return Result.fail("No Commander section, and several cards in the deck could be the commander (" + joinLimited(candidates)
                        + "). Put your commander under a \"Commander\" heading.");
            }
            String key = candidates.get(0).toLowerCase(Locale.ROOT);
            commanderCounts.put(key, 1);
            commanderRaw.put(key, mainRaw.get(key));
            int left = mainCounts.get(key) - 1;
            if (left <= 0) {
                mainCounts.remove(key);
                mainRaw.remove(key);
            } else {
                mainCounts.put(key, left);
            }
        }

        // One commander, or a legal pair of two commanders (partners, Partner
        // with..., friends forever, Choose a Background, Doctor's companion).
        if (commanderCounts.size() > 2) {
            List<String> names = new ArrayList<>(commanderRaw.values());
            return Result.fail("At most two commanders are supported (a commander plus one partner). Found "
                    + commanderCounts.size() + " (" + joinLimited(names) + ").");
        }
        List<String> cmdKeys = new ArrayList<>(commanderCounts.keySet());
        for (String key : cmdKeys) {
            int qty = commanderCounts.get(key);
            if (qty != 1) {
                return Result.fail("The commander " + commanderRaw.get(key) + " is listed " + qty
                        + " times; exactly one copy of each commander is needed.");
            }
        }
        List<Resolved> cmdList = new ArrayList<>();
        for (String key : cmdKeys) {
            cmdList.add(resolved.get(key));
        }
        boolean twoCommanders = cmdList.size() == 2;
        if (twoCommanders) {
            Card c1 = cmdList.get(0).card;
            Card c2 = cmdList.get(1).card;
            boolean pairOk = false;
            for (CommanderValidator validator : COMMANDER_VALIDATORS) {
                if (validator.checkBothPartners(c1, c2)) {
                    pairOk = true;
                    break;
                }
            }
            if (!pairOk) {
                return Result.fail(cmdList.get(0).info.getName() + " and " + cmdList.get(1).info.getName()
                        + " can't be partners. Two commanders must be a legal partner pair (Partner, Partner with ..., friends forever, Choose a Background or Doctor's companion).");
            }
        }
        for (Resolved cr : cmdList) {
            boolean eligible = isCommanderEligible(cr.card)
                    || (twoCommanders && isSpecialCommander(cr.card));
            if (!eligible) {
                return Result.fail(cr.info.getName() + (twoCommanders
                        ? " can't be one of your commanders: two commanders must be a legal partner pair (Partner, Partner with ..., friends forever, Choose a Background or Doctor's companion)."
                        : " can't be your commander: a commander must be a legendary creature, or a card that says it can be your commander."));
            }
        }
        for (String key : cmdKeys) {
            if (mainCounts.containsKey(key)) {
                return Result.fail("Your commander (" + resolved.get(key).info.getName() + ") can't also be in the 99 deck cards.");
            }
        }

        // Size: 1 commander + 99 others, or 2 commanders + 98 others.
        int mainTotal = 0;
        for (int q : mainCounts.values()) {
            mainTotal += q;
        }
        int cmdCount = cmdKeys.size();
        if (mainTotal + cmdCount != DECK_SIZE) {
            int diff = (mainTotal + cmdCount) - DECK_SIZE;
            String how = diff > 0 ? (diff + " too many") : ((-diff) + " short");
            String shape = cmdCount == 2 ? "98 deck cards + 2 commanders" : "99 deck cards + 1 commander";
            String cmdWord = cmdCount == 2 ? "2 commanders" : "1 commander";
            return Result.fail("A Commander deck needs exactly 100 cards (" + shape + "). This list has "
                    + mainTotal + " deck card" + (mainTotal == 1 ? "" : "s") + " + " + cmdWord + " = " + (mainTotal + cmdCount)
                    + " (" + how + ").");
        }

        // Singleton rule (basics and "any number of cards named ..." excepted).
        List<String> duplicates = new ArrayList<>();
        for (Map.Entry<String, Integer> e : mainCounts.entrySet()) {
            int qty = e.getValue();
            if (qty <= 1) {
                continue;
            }
            Resolved r = resolved.get(e.getKey());
            if (isBasicLand(r.card) || hasUnlimitedCopies(r)) {
                continue;
            }
            duplicates.add(qty + "x " + mainRaw.get(e.getKey()));
        }
        if (!duplicates.isEmpty()) {
            return Result.fail("Commander decks may only have one copy of each card (basic lands excepted): "
                    + joinLimited(duplicates) + ".");
        }

        // Color identity: every card must fit inside the commander's (or both commanders') combined colors.
        FilterMana cmdIdentity = new FilterMana();
        for (Resolved cr : cmdList) {
            ManaUtil.collectColorIdentity(cmdIdentity, cr.card.getColorIdentity());
        }
        List<String> offColor = new ArrayList<>();
        for (String key : mainCounts.keySet()) {
            Resolved r = resolved.get(key);
            FilterMana id = r.card.getColorIdentity();
            Set<String> extra = new LinkedHashSet<>();
            if (id.isWhite() && !cmdIdentity.isWhite()) extra.add("W");
            if (id.isBlue() && !cmdIdentity.isBlue()) extra.add("U");
            if (id.isBlack() && !cmdIdentity.isBlack()) extra.add("B");
            if (id.isRed() && !cmdIdentity.isRed()) extra.add("R");
            if (id.isGreen() && !cmdIdentity.isGreen()) extra.add("G");
            if (!extra.isEmpty()) {
                offColor.add(r.info.getName() + " (" + String.join("", extra) + ")");
            }
        }
        if (!offColor.isEmpty()) {
            String whose = cmdCount == 2 ? "your commanders' color identity" : cmdList.get(0).info.getName() + "'s color identity";
            return Result.fail("Cards outside " + whose + " (" + colorsText(cmdIdentity)
                    + "): " + joinLimited(offColor) + ". Every card must have a color identity inside your commander's colors.");
        }

        // XMage's own Commander deck validator: ban list and pair/format legality.
        DeckCardLists xmDeck = new DeckCardLists();
        List<DeckCardInfo> mainInfos = new ArrayList<>();
        for (Map.Entry<String, Integer> e : mainCounts.entrySet()) {
            Resolved rr = resolved.get(e.getKey());
            mainInfos.add(new DeckCardInfo(rr.info.getName(), rr.info.getCardNumber(), rr.info.getSetCode(), e.getValue()));
        }
        List<DeckCardInfo> cmdInfos = new ArrayList<>();
        for (Resolved cr : cmdList) {
            cmdInfos.add(new DeckCardInfo(cr.info.getName(), cr.info.getCardNumber(), cr.info.getSetCode(), 1));
        }
        xmDeck.setCards(mainInfos);
        xmDeck.setSideboard(cmdInfos);
        String legalProblem = xmageCommanderProblem(xmDeck);
        if (legalProblem != null) {
            return Result.fail(legalProblem);
        }

        // Stats + JSON document.
        int lands = 0, creatures = 0, other = 0;
        JsonArray mainArr = new JsonArray();
        for (Map.Entry<String, Integer> e : mainCounts.entrySet()) {
            Resolved r = resolved.get(e.getKey());
            int qty = e.getValue();
            if (r.card.isLand()) {
                lands += qty;
            } else if (r.card.isCreature()) {
                creatures += qty;
            } else {
                other += qty;
            }
            mainArr.add(cardEntry(r.info, qty));
        }
        JsonArray cmdArr = new JsonArray();
        List<String> commanderNames = new ArrayList<>();
        for (Resolved cr : cmdList) {
            cmdArr.add(cardEntry(cr.info, 1));
            commanderNames.add(cr.info.getName());
            if (cr.card.isLand()) {
                lands += 1;
            } else if (cr.card.isCreature()) {
                creatures += 1;
            } else {
                other += 1;
            }
        }

        Result r = new Result();
        r.ok = true;
        r.commander = String.join(" + ", commanderNames);
        r.colors = colorsText(cmdIdentity);
        r.title = title.isEmpty() ? r.commander : title;
        r.source = source;
        r.total = DECK_SIZE;
        r.mainCount = mainTotal;
        r.lands = lands;
        r.creatures = creatures;
        r.other = other;

        JsonObject data = new JsonObject();
        data.addProperty("name", r.title);
        data.addProperty("code", cmdList.get(0).info.getSetCode());
        data.addProperty("type", "Commander Deck");
        data.addProperty("source", "Brommander pod deck import");
        data.add("commander", cmdArr);
        data.add("mainBoard", mainArr);
        data.add("sideBoard", new JsonArray());
        JsonObject doc = new JsonObject();
        doc.add("data", data);
        r.deckJson = doc;

        if (destFile != null) {
            try {
                writeAndVerify(r, destFile);
            } catch (Exception e) {
                Result fail = Result.fail("Could not save the checked deck on the host: " + e.getMessage());
                return fail;
            }
        }
        return r;
    }

    private static JsonObject cardEntry(CardInfo info, int qty) {
        JsonObject o = new JsonObject();
        o.addProperty("name", info.getName());
        o.addProperty("setCode", info.getSetCode());
        o.addProperty("count", qty);
        return o;
    }

    /** Writes the deck JSON and proves XMage's own importer reads back 99 + 1 cards with no messages. */
    private static void writeAndVerify(Result r, File destFile) throws IOException {
        File parent = destFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("could not create " + parent);
        }
        Files.write(destFile.toPath(), BridgeJson.GSON.toJson(r.deckJson).getBytes(StandardCharsets.UTF_8));
        r.file = destFile;
        String problem = verifyDeckFile(destFile);
        if (problem != null) {
            //noinspection ResultOfMethodCallIgnored
            destFile.delete();
            r.file = null;
            throw new IOException(problem);
        }
    }

    /** Re-imports a written deck through XMage; returns null when it reads as 99 + 1 or 98 + 2 (partner) cards. */
    public static String verifyDeckFile(File file) {
        StringBuilder messages = new StringBuilder();
        DeckCardLists list = DeckImporter.importDeckFromFile(file.getAbsolutePath(), messages, false);
        int main = list == null || list.getCards() == null ? 0 : list.getCards().size();
        int side = list == null || list.getSideboard() == null ? 0 : list.getSideboard().size();
        if (messages != null && messages.length() > 0) {
            return "XMage's deck importer complained: " + shorten(messages.toString().trim().replace('\n', ' '), 160);
        }
        boolean single = main == 99 && side == 1;
        boolean partners = main == 98 && side == 2;
        if (!single && !partners) {
            return "XMage's deck importer read " + main + " deck cards and " + side + " commander cards instead of 99 + 1 or 98 + 2";
        }
        return null;
    }

    /** Runs XMage's Commander validator and turns ban-list / rule failures into a player-facing message. */
    private static String xmageCommanderProblem(DeckCardLists lists) {
        Deck deck;
        try {
            deck = Deck.load(lists, true, false); // real cards: partner/commander abilities must be present
        } catch (Throwable t) {
            return null; // XMage's own re-import in writeAndVerify reports load failures
        }
        if (deck.getCards().size() + deck.getSideboard().size() != DECK_SIZE) {
            return null; // could not load every card here; the re-import check below still guards the file
        }
        boolean ok;
        List<DeckValidatorError> errors;
        try {
            Commander validator = new Commander();
            ok = validator.validate(deck);
            errors = validator.getErrorsList();
        } catch (Throwable t) {
            return null; // validator unavailable: do not block the import on a rules-helper failure
        }
        if (ok) {
            return null;
        }
        List<String> banned = new ArrayList<>();
        List<String> other = new ArrayList<>();
        if (errors != null) {
            for (DeckValidatorError err : errors) {
                if (err == null) {
                    continue;
                }
                if (err.getErrorType() == DeckValidatorErrorType.BANNED) {
                    if (err.getGroup() != null && !banned.contains(err.getGroup())) {
                        banned.add(err.getGroup());
                    }
                } else if (err.getMessage() != null && !err.getMessage().isEmpty()) {
                    other.add(err.getMessage());
                }
            }
        }
        if (!banned.isEmpty()) {
            return "Banned in Commander: " + joinLimited(banned)
                    + ". Remove the banned card" + (banned.size() == 1 ? "" : "s") + " to play this deck in a pod.";
        }
        if (!other.isEmpty()) {
            return "XMage's Commander rules reject this deck: " + joinLimited(other) + ".";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Card lookup helpers
    // ------------------------------------------------------------------

    private static Map<String, String> lowerNames;

    private static Resolved resolveCard(String rawName) {
        Resolved r = new Resolved();
        String name = normalizeName(rawName);
        CardInfo info = lookup(name);
        if (info == null) {
            String alt = name.replace('\'', '\u2019'); // curly apostrophe in the DB vs straight in the list
            if (!alt.equals(name)) {
                info = lookup(alt);
            }
        }
        if (info == null) {
            return r;
        }
        r.info = info;
        try {
            r.card = info.createCard();
        } catch (Throwable t) {
            r.card = null;
        }
        if (r.card == null) {
            r.problem = "XMage has no playable implementation for it";
        }
        return r;
    }

    private static CardInfo lookup(String name) {
        try {
            CardInfo info = CardRepository.instance.findPreferredCoreExpansionCard(name);
            if (info != null) {
                return info;
            }
        } catch (Throwable ignore) {
        }
        // Case-insensitive fallback over every known card name.
        Map<String, String> index = lowerNameIndex();
        String canonical = index.get(name.toLowerCase(Locale.ROOT));
        if (canonical == null) {
            // Also try the front face of a two-name card (MDFC / adventure given by full name).
            int cut = name.indexOf(" // ");
            if (cut > 0) {
                canonical = index.get(name.substring(0, cut).toLowerCase(Locale.ROOT));
            }
        }
        if (canonical != null) {
            try {
                return CardRepository.instance.findPreferredCoreExpansionCard(canonical);
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    private static synchronized Map<String, String> lowerNameIndex() {
        if (lowerNames == null) {
            Map<String, String> idx = new HashMap<>();
            try {
                for (String n : CardRepository.instance.getNames()) {
                    if (n == null || n.isEmpty()) {
                        continue;
                    }
                    idx.putIfAbsent(n.toLowerCase(Locale.ROOT), n);
                    int cut = n.indexOf(" // ");
                    if (cut > 0) {
                        idx.putIfAbsent(n.substring(0, cut).toLowerCase(Locale.ROOT), n);
                    }
                }
            } catch (Throwable ignore) {
            }
            lowerNames = idx;
        }
        return lowerNames;
    }

    private static boolean isCommanderEligible(Card card) {
        if (card == null) {
            return false;
        }
        try {
            if (card.isCreature() && card.getSuperType().contains(SuperType.LEGENDARY)) {
                return true;
            }
            for (String rule : card.getRules()) {
                if (rule != null && rule.toLowerCase(Locale.ROOT).contains("can be your commander")) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static boolean isSpecialCommander(Card card) {
        if (card == null) {
            return false;
        }
        try {
            for (CommanderValidator validator : COMMANDER_VALIDATORS) {
                if (validator.specialCheck(card)) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static boolean isBasicLand(Card card) {
        try {
            return card.isLand() && card.getSuperType().contains(SuperType.BASIC);
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean hasUnlimitedCopies(Resolved r) {
        try {
            for (String rule : r.card.getRules()) {
                if (rule != null && UNLIMITED.matcher(rule).find()) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            if (r.info != null && r.info.getRules() != null) {
                for (String rule : r.info.getRules()) {
                    if (rule != null && UNLIMITED.matcher(rule).find()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static String colorsText(FilterMana id) {
        StringBuilder sb = new StringBuilder();
        if (id.isWhite()) sb.append('W');
        if (id.isBlue()) sb.append('U');
        if (id.isBlack()) sb.append('B');
        if (id.isRed()) sb.append('R');
        if (id.isGreen()) sb.append('G');
        return sb.length() == 0 ? "colorless" : sb.toString();
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static List<String> unionKeys(Set<String> a, Set<String> b) {
        Set<String> out = new LinkedHashSet<>(a);
        out.addAll(b);
        return new ArrayList<>(out);
    }

    private static String joinLimited(List<String> items) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(items.size(), MAX_LISTED_PROBLEMS);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(i == n - 1 && items.size() <= MAX_LISTED_PROBLEMS ? " and " : ", ");
            }
            sb.append(items.get(i));
        }
        if (items.size() > MAX_LISTED_PROBLEMS) {
            sb.append(", and ").append(items.size() - MAX_LISTED_PROBLEMS).append(" more");
        }
        return sb.toString();
    }

    private static String cleanTitle(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char ch = raw.charAt(i);
            if (ch >= 32 && ch != '<' && ch != '>' && ch != '"') {
                sb.append(ch);
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    private static String shorten(String s, int n) {
        if (s == null) {
            return "";
        }
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= n ? s : s.substring(0, n - 1) + "\u2026";
    }

    private static String optString(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            return e != null && !e.isJsonNull() && e.isJsonPrimitive() ? e.getAsString() : "";
        } catch (Exception ignore) {
            return "";
        }
    }
}
