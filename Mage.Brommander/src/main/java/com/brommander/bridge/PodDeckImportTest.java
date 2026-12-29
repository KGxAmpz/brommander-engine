package com.brommander.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.cards.decks.DeckCardLists;
import mage.cards.decks.importer.DeckImporter;
import mage.cards.repository.CardScanner;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests for the lobby deck import (PodDeckImport): pasted decklists in several
 * styles, the no-section commander heuristic, Moxfield's JSON shape (canned,
 * so no network needed), every validation rule (including partner commander
 * pairs and the Commander ban list checked by XMage's own validator), and that
 * a valid deck is written in a shape XMage's own importer reads back as
 * 99 + 1 or 98 + 2 cards.
 *
 * <p>Run from bridge/: {@code mvn -q compile exec:java -Dexec.mainClass=com.brommander.bridge.PodDeckImportTest}
 * Add {@code -Dexec.args=live} to also fetch a real public Moxfield deck.</p>
 */
public final class PodDeckImportTest {

    private static int checks = 0;
    private static int fails = 0;

    private static void check(boolean cond, String label) {
        checks++;
        if (cond) {
            System.out.println("  ok   " + label);
        } else {
            fails++;
            System.out.println("  FAIL " + label);
        }
    }

    private static void expectFail(PodDeckImport.Result r, String part, String label) {
        boolean ok = !r.ok && r.error != null && r.error.toLowerCase().contains(part.toLowerCase());
        check(ok, label + (ok ? "" : "  [ok=" + r.ok + " error=" + r.error + "]"));
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== POD DECK IMPORT TEST ==");
        String dataDir = BridgeMain.defaultDataDir();
        List<String> scanErrors = new ArrayList<>();
        long t0 = System.nanoTime();
        CardScanner.scan(scanErrors);
        System.out.printf("  card database ready in %.1fs (%d scan errors)%n", (System.nanoTime() - t0) / 1e9, scanErrors.size());
        File tmp = Files.createTempDirectory("brommander_deck_import_test").toFile();

        // --- 1. A full valid pasted list (Moxfield export style) built from a bundled deck ---
        String oloroText = bundledDeckAsText(new File(dataDir, "Oloro_Raussie.json"));
        File f1 = new File(tmp, "paste_oloro.json");
        PodDeckImport.Result r = PodDeckImport.fromInput(oloroText, f1);
        check(r.ok, "pasted 100-card Oloro list imports" + (r.ok ? "" : " [" + r.error + "]"));
        if (r.ok) {
            check("Oloro, Ageless Ascetic".equals(r.commander), "commander resolves to Oloro, Ageless Ascetic");
            check("WUB".equals(r.colors), "commander color identity is WUB (got " + r.colors + ")");
            check(r.total == 100 && r.mainCount == 99, "100 cards: 99 deck cards + 1 commander");
            check(r.lands + r.creatures + r.other == 100, "stats add up (" + r.lands + " lands, " + r.creatures + " creatures, " + r.other + " other)");
            check("Pasted list".equals(r.source), "source is Pasted list");
            check("Oloro, Ageless Ascetic".equals(r.title), "display title falls back to the commander");
            check(f1.isFile(), "checked deck is written on the host");
            check(PodDeckImport.verifyDeckFile(f1) == null, "XMage re-imports the written file as 99 + 1 with no messages");
            String json = new String(Files.readAllBytes(f1.toPath()), StandardCharsets.UTF_8);
            JsonObject data = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("data");
            check(data != null && data.getAsJsonArray("commander").size() == 1
                    && data.getAsJsonArray("mainBoard").size() > 0, "written JSON has data.commander + data.mainBoard");
            // Direct XMage import, independent of verifyDeckFile.
            StringBuilder msgs = new StringBuilder();
            DeckCardLists dl = DeckImporter.importDeckFromFile(f1.getAbsolutePath(), msgs, false);
            check(dl != null && dl.getCards().size() == 99 && dl.getSideboard().size() == 1 && msgs.length() == 0,
                    "DeckImporter reads 99 mainboard + 1 sideboard (commander), 0 messages");
        }

        // --- 2. No-section heuristic: only one card can be the commander ---
        File f2 = new File(tmp, "heuristic.json");
        r = PodDeckImport.fromInput("1 Krenko, Mob Boss\n99 Mountain", f2);
        check(r.ok, "plain list without a Commander section imports via the unique-commander heuristic" + (r.ok ? "" : " [" + r.error + "]"));
        if (r.ok) {
            check("Krenko, Mob Boss".equals(r.commander), "Krenko, Mob Boss became the commander");
            check("R".equals(r.colors), "Krenko's color identity is R (got " + r.colors + ")");
            check(r.lands == 99 && r.creatures == 1, "99 Mountain + Krenko (lands 99, creatures 1)");
        }

        // --- 3. Text format variants: "Commander:" prefix, 1x, set codes/numbers, foil marks, lowercase, curly apostrophe ---
        String variants = "Commander: Krenko, Mob Boss\n"
                + "Deck\n"
                + "1x sol ring (C13) 273\n"
                + "1 Arcane Signet (C21) 234 *F*\n"
                + "1 Krenko\u2019s Command (M13) 141\n"
                + "96 Mountain (M21) 277\n";
        File f3 = new File(tmp, "variants.json");
        r = PodDeckImport.fromInput(variants, f3);
        check(r.ok, "Moxfield/MTGO-style variants import (Commander: line, 1x, (SET) num, *F*, lowercase, curly apostrophe)" + (r.ok ? "" : " [" + r.error + "]"));
        if (r.ok) {
            check("Krenko, Mob Boss".equals(r.commander) && r.total == 100, "variants deck is 100 cards with Krenko (main " + r.mainCount + ")");
        }

        // --- 4. "Any number of cards named ..." exception (Relentless Rats) ---
        File f4 = new File(tmp, "rats.json");
        r = PodDeckImport.fromInput("1 Marrow-Gnawer\n99 Relentless Rats", f4);
        check(r.ok && "Marrow-Gnawer".equals(r.commander), "99 Relentless Rats are allowed by their unlimited-copies rule" + (r.ok ? "" : " [" + r.error + "]"));

        // --- 5. Validation failures (clear messages for the player) ---
        File bad = new File(tmp, "bad.json");
        expectFail(PodDeckImport.fromInput("", bad), "Paste a Moxfield link", "empty input asks for a link or a decklist");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n1 Totally Fake Card\n98 Mountain", bad),
                "Totally Fake Card", "unknown card is named in the error");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n1 Counterspell\n98 Mountain", bad),
                "Counterspell", "off-color card is named in the error");
        PodDeckImport.Result offColor = PodDeckImport.fromInput("1 Krenko, Mob Boss\n1 Counterspell\n98 Mountain", bad);
        check(!offColor.ok && offColor.error.contains("color identity"), "off-color error explains color identity");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n97 Mountain", bad), "100", "wrong card count reports the 100-card requirement");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n2 Sol Ring\n97 Mountain", bad), "2x Sol Ring", "duplicate non-basic is rejected");
        expectFail(PodDeckImport.fromInput("Commander\n1 Krenko, Mob Boss\nDeck\n1 Krenko, Mob Boss\n98 Mountain", bad),
                "can't also be in the 99", "commander repeated in the 99 is rejected");
        expectFail(PodDeckImport.fromInput("Commander\n1 Grizzly Bears\nDeck\n99 Forest", bad), "can't be your commander", "non-legendary commander is rejected");
        expectFail(PodDeckImport.fromInput("99 Mountain\n1 Forest", bad), "No commander found", "no legal commander is reported");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n1 Zurgo Bellstriker\n98 Mountain", bad),
                "several cards", "ambiguous commander without a section asks for one");
        expectFail(PodDeckImport.fromInput("Commander\n1 Krenko, Mob Boss\n1 Zurgo Bellstriker\n\nDeck\n98 Mountain", bad),
                "partners", "two non-partner commanders are rejected with a partner note");
        expectFail(PodDeckImport.fromInput("1 Krenko, Mob Boss\n1 Black Lotus\n98 Mountain", bad),
                "Banned in Commander", "a Commander-banned card in the 99 is rejected by XMage's ban list");
        expectFail(PodDeckImport.fromInput("Commander\n1 Rofellos, Llanowar Emissary\nDeck\n99 Forest", bad),
                "Banned in Commander", "a Commander-banned card as the commander is rejected by the ban list");
        expectFail(PodDeckImport.fromInput("Commander\n1 Tana, the Bloodsower\n1 Zurgo Bellstriker\nDeck\n98 Forest", bad),
                "partners", "a legendary creature without Partner cannot be paired with a partner");
        expectFail(PodDeckImport.fromInput("Commander\n1 Tana, the Bloodsower\n1 Sidar Kondo of Jamuraa\nDeck\n1 Counterspell\n97 Forest", bad),
                "color identity", "partner decks combine both commanders' color identities");
        expectFail(PodDeckImport.fromInput("Commander\n1 Tana, the Bloodsower\n1 Sidar Kondo of Jamuraa\nDeck\n1 Tana, the Bloodsower\n97 Forest", bad),
                "can't also be in the 99", "a partner repeated in the 99 is rejected");
        expectFail(PodDeckImport.fromInput("Commander\n1 Tana, the Bloodsower\n1 Sidar Kondo of Jamuraa\nDeck\n99 Forest", bad),
                "100", "a partner deck with 99 deck cards is rejected as too many");
        expectFail(PodDeckImport.fromInput("Commander\n1 Tana, the Bloodsower\n1 Sidar Kondo of Jamuraa\n1 Krenko, Mob Boss\nDeck\n97 Forest", bad),
                "At most two commanders", "three commanders are rejected");

        // --- 5b. Partner commanders: a legal pair imports as 98 deck cards + 2 commanders ---
        File partnerFile = new File(tmp, "partners.json");
        PodDeckImport.Result pr = PodDeckImport.fromInput(
                "Commander\n1 Tana, the Bloodsower\n1 Sidar Kondo of Jamuraa\n\nDeck\n98 Forest\n", partnerFile);
        check(pr.ok, "legal partner pair imports" + (pr.ok ? "" : " [" + pr.error + "]"));
        if (pr.ok) {
            check("Tana, the Bloodsower + Sidar Kondo of Jamuraa".equals(pr.commander),
                    "partner commander label names both commanders (got " + pr.commander + ")");
            check(pr.total == 100 && pr.mainCount == 98, "partner deck: 98 deck cards + 2 commanders = 100");
            check(pr.lands == 98 && pr.creatures == 2, "partner stats count both commanders (lands " + pr.lands + ", creatures " + pr.creatures + ")");
            check(pr.colors.contains("G") && pr.colors.contains("R") && pr.colors.contains("W"),
                    "partner color identity is the union of both commanders (got " + pr.colors + ")");
            check(partnerFile.isFile() && PodDeckImport.verifyDeckFile(partnerFile) == null,
                    "XMage re-imports the partner deck as 98 + 2 with no messages");
            String pjson = new String(Files.readAllBytes(partnerFile.toPath()), StandardCharsets.UTF_8);
            JsonObject pdata = JsonParser.parseString(pjson).getAsJsonObject().getAsJsonObject("data");
            check(pdata != null && pdata.getAsJsonArray("commander").size() == 2
                    && pdata.getAsJsonArray("mainBoard").size() > 0, "partner JSON carries both commanders in data.commander");
            StringBuilder pmsgs = new StringBuilder();
            DeckCardLists pdl = DeckImporter.importDeckFromFile(partnerFile.getAbsolutePath(), pmsgs, false);
            check(pdl != null && pdl.getCards().size() == 98 && pdl.getSideboard().size() == 2 && pmsgs.length() == 0,
                    "DeckImporter reads 98 mainboard + 2 sideboard (partners), 0 messages");
        }
        File partnerMoxFile = new File(tmp, "partners_mox.json");
        String partnerMox = "{\"name\":\"Partner Test\",\"commanders\":{\"c1\":{\"quantity\":1,\"card\":{\"name\":\"Tana, the Bloodsower\"}}},"
                + "\"partners\":{\"p1\":{\"quantity\":1,\"card\":{\"name\":\"Sidar Kondo of Jamuraa\"}}},"
                + "\"mainboard\":{\"m1\":{\"quantity\":98,\"card\":{\"name\":\"Forest\"}}}}";
        PodDeckImport.Result pmr = PodDeckImport.fromMoxfieldJson(partnerMox, partnerMoxFile);
        check(pmr.ok && "Tana, the Bloodsower + Sidar Kondo of Jamuraa".equals(pmr.commander) && pmr.mainCount == 98,
                "Moxfield partners board imports as a two-commander deck" + (pmr.ok ? "" : " [" + pmr.error + "]"));
        check(pmr.ok && PodDeckImport.verifyDeckFile(partnerMoxFile) == null, "Moxfield partner deck re-imports cleanly");
        expectFail(PodDeckImport.fromInput("hello, this is not a decklist at all", bad), "doesn't have", "gibberish text fails cleanly");
        expectFail(PodDeckImport.fromInput("Commander\nDeck\n\n", bad), "No cards found", "text without card lines reports no cards");
        check(!bad.exists(), "failed imports leave no file on the host");

        // --- 6. Moxfield JSON shape (canned payload, no network) ---
        String mox = "{\"name\":\"Krenko Test Deck\",\"commanders\":{\"c1\":{\"quantity\":1,\"card\":{\"name\":\"Krenko, Mob Boss\"}}},"
                + "\"mainboard\":{\"m1\":{\"quantity\":1,\"card\":{\"name\":\"Sol Ring\"}},"
                + "\"m2\":{\"quantity\":98,\"card\":{\"name\":\"Mountain\"}}},"
                + "\"sideboard\":{},\"maybeboard\":{\"x\":{\"quantity\":1,\"card\":{\"name\":\"Counterspell\"}}}}";
        File f6 = new File(tmp, "mox.json");
        r = PodDeckImport.fromMoxfieldJson(mox, f6);
        check(r.ok, "canned Moxfield payload imports" + (r.ok ? "" : " [" + r.error + "]"));
        if (r.ok) {
            check("Krenko Test Deck".equals(r.title), "Moxfield deck name is the display title");
            check("Krenko, Mob Boss".equals(r.commander) && r.total == 100, "Moxfield commanders + mainboard = 100 cards");
            check("Moxfield".equals(r.source), "source is Moxfield");
            check(r.lands == 98 && r.creatures == 1 && r.other == 1, "Moxfield stats (98 lands, 1 creature, 1 other)");
            check(PodDeckImport.verifyDeckFile(f6) == null, "Moxfield-written deck re-imports cleanly through XMage");
        }
        expectFail(PodDeckImport.fromMoxfieldJson("{\"name\":\"No Commander\",\"commanders\":{},\"mainboard\":{\"m\":{\"quantity\":99,\"card\":{\"name\":\"Mountain\"}}}}", bad),
                "doesn't list a commander", "Moxfield deck without a commander is rejected");
        expectFail(PodDeckImport.fromMoxfieldJson("not json", bad), "not a deck", "non-JSON Moxfield payload is rejected");

        // --- 7. Optional live fetch (network) ---
        if (args.length > 0 && "live".equalsIgnoreCase(args[0])) {
            File live = new File(tmp, "moxfield_live.json");
            long t1 = System.nanoTime();
            PodDeckImport.Result lr = PodDeckImport.fromInput("https://moxfield.com/decks/LZ5rvG7iEE6M8h6IyqLizg", live);
            System.out.printf("  live Moxfield fetch took %.1fs%n", (System.nanoTime() - t1) / 1e9);
            check(lr.ok, "live Moxfield link imports" + (lr.ok ? "" : " [" + lr.error + "]"));
            if (lr.ok) {
                check("Yuna, Grand Summoner".equals(lr.commander) && lr.total == 100, "live deck: " + lr.title + " (" + lr.commander + ", " + lr.total + " cards)");
                check(lr.title != null && !lr.title.isEmpty() && !lr.title.equals(lr.commander), "live deck uses the Moxfield deck name as its title (" + lr.title + ")");
                check("Moxfield".equals(lr.source) && lr.sourceUrl.startsWith("https://moxfield.com/decks/"), "live deck is marked as Moxfield with its source URL");
                check(PodDeckImport.verifyDeckFile(live) == null, "live deck re-imports cleanly through XMage");
            }
            // A public Moxfield deck that is one card short must be rejected with the count, not imported.
            File shortDeck = new File(tmp, "moxfield_short.json");
            PodDeckImport.Result sr = PodDeckImport.fromInput("https://moxfield.com/decks/v8B5x_7U50Gdxtbu6TyJ3w", shortDeck);
            check(!sr.ok && sr.error.contains("1 short") && !shortDeck.exists(), "a 99-card Moxfield deck is rejected as 1 short (and writes no file)");
        } else {
            System.out.println("  (live Moxfield fetch skipped; pass -Dexec.args=live to include it)");
        }

        File[] left = tmp.listFiles();
        if (left != null) {
            for (File f : left) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        System.out.println("== RESULT: " + checks + " checks, " + fails + " failed ==");
        System.exit(fails == 0 ? 0 : 1);
    }

    /** Exports a bundled deck JSON as a Moxfield-style plain-text list (Commander + Deck sections). */
    private static String bundledDeckAsText(File jsonFile) throws Exception {
        String raw = new String(Files.readAllBytes(jsonFile.toPath()), StandardCharsets.UTF_8);
        JsonObject data = JsonParser.parseString(raw).getAsJsonObject().getAsJsonObject("data");
        StringBuilder sb = new StringBuilder("Commander\n");
        for (JsonElement e : data.getAsJsonArray("commander")) {
            JsonObject c = e.getAsJsonObject();
            sb.append(c.get("count").getAsInt()).append(' ').append(c.get("name").getAsString()).append('\n');
        }
        sb.append("\nDeck\n");
        for (JsonElement e : data.getAsJsonArray("mainBoard")) {
            JsonObject c = e.getAsJsonObject();
            sb.append(c.get("count").getAsInt()).append(' ').append(c.get("name").getAsString()).append('\n');
        }
        return sb.toString();
    }
}
