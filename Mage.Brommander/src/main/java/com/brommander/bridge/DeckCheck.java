package com.brommander.bridge;

import mage.cards.decks.DeckCardLists;
import mage.cards.decks.importer.DeckImporter;
import mage.cards.repository.CardScanner;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Fast deck-import check: scans XMage's card database and imports each named
 * deck (deck ids like Yuna_Liv or Ranar_Rainbow, or JSON paths) with
 * the same importer the game uses, reporting the card counts and any cards
 * XMage could not resolve. Exits 0 when every deck has 99 mainboard cards plus
 * exactly one commander in the sideboard and no import messages.
 *
 * Run from bridge/:
 *   mvn -q compile exec:java "-Dexec.mainClass=com.brommander.bridge.DeckCheck" "-Dexec.args=Ranar_Rainbow Oloro_Raussie"
 */
public final class DeckCheck {

    private DeckCheck() {
    }

    public static void main(String[] args) throws Exception {
        String dataDir = BridgeMain.defaultDataDir();
        List<String> errors = new ArrayList<>();
        long t0 = System.nanoTime();
        CardScanner.scan(errors);
        System.out.printf(Locale.ROOT, "Card database ready in %.1fs (%d scan errors)%n", (System.nanoTime() - t0) / 1e9, errors.size());
        if (args.length == 0) {
            System.out.println("Usage: DeckCheck <deckId|deck.json> ...");
            System.exit(2);
            return;
        }
        boolean allOk = true;
        for (String ref : args) {
            String path = resolve(ref, dataDir);
            if (path == null) {
                System.out.println(ref + ": FAIL - file not found (data dir " + dataDir + ")");
                allOk = false;
                continue;
            }
            StringBuilder messages = new StringBuilder();
            DeckCardLists list = DeckImporter.importDeckFromFile(path, messages, false);
            int main = list == null || list.getCards() == null ? 0 : list.getCards().size();
            int side = list == null || list.getSideboard() == null ? 0 : list.getSideboard().size();
            boolean ok = main == 99 && side == 1 && messages.length() == 0;
            allOk &= ok;
            System.out.println(ref + ": " + (ok ? "PASS" : "FAIL") + " - mainboard=" + main + " sideboard(commander)=" + side);
            if (messages.length() > 0) {
                System.out.println("  import messages: " + messages.toString().trim().replace('\n', ' '));
            }
        }
        System.out.println(allOk ? "DECK CHECK PASSED" : "DECK CHECK FAILED");
        System.exit(allOk ? 0 : 1);
    }

    private static String resolve(String ref, String dataDir) {
        File direct = new File(ref);
        if (direct.isFile()) {
            return direct.getAbsolutePath();
        }
        String withJson = ref.toLowerCase(Locale.ROOT).endsWith(".json") ? ref : ref + ".json";
        File inData = new File(dataDir, withJson);
        return inData.isFile() ? inData.getAbsolutePath() : null;
    }
}
