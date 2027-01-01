package com.brommander.bridge;

import mage.cards.repository.CardRepository;
import mage.cards.repository.CardScanner;
import mage.cards.repository.ExpansionRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic cache test for the card database fast path / batch scan.
 *
 * <p>Uses a temporary DB directory via the {@code brommander.dbDir} system
 * property so it never touches the developer/player cache. Run from the repo
 * root:</p>
 * <pre>
 *   mvn -q -f engine/Mage.Brommander/pom.xml compile exec:java \
 *       -Dexec.mainClass=com.brommander.bridge.CardDbCacheTest
 * </pre>
 */
public final class CardDbCacheTest {

    private static int checks = 0;
    private static int failed = 0;

    private CardDbCacheTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== CARD DB CACHE TEST ==");
        Path dbDir = Path.of("engine", "Mage.Brommander", "target", "test-card-db");
        deleteTree(dbDir);
        Files.createDirectories(dbDir);
        System.setProperty("brommander.dbDir", dbDir.toAbsolutePath().toString());
        System.out.println("temp db dir: " + dbDir.toAbsolutePath());

        try {
            List<String> errors = new ArrayList<>();
            long t0 = System.nanoTime();
            CardScanner.scan(errors);
            double coldSec = (System.nanoTime() - t0) / 1e9;
            System.out.printf(Locale.ROOT, "cold scan: %.2fs (%d card errors)%n", coldSec, errors.size());
            check(errors.isEmpty(), "cold scan reports no card errors");
            check(!CardScanner.wasLastScanCacheHit(), "first scan is not a cache hit");
            check(CardRepository.instance.isCacheCurrent(), "card repository cache is current after scan");
            check(ExpansionRepository.instance.isCacheCurrent(), "expansion repository cache is current after scan");
            int cardKeyCount = CardRepository.instance.getExistingSetCardKeys().size();
            check(cardKeyCount > 1000, "scan populated card table (" + cardKeyCount + " keys)");

            // Warm repeat in the same process: clear the one-shot flag and verify
            // the fast path skips the set/card scan and returns quickly.
            CardScanner.scanned = false;
            long t1 = System.nanoTime();
            CardScanner.scan(errors);
            double warmSec = (System.nanoTime() - t1) / 1e9;
            System.out.printf(Locale.ROOT, "warm scan: %.2fs%n", warmSec);
            check(CardScanner.wasLastScanCacheHit(), "warm scan takes the cache-hit fast path");
            check(CardRepository.instance.getExistingSetCardKeys().size() == cardKeyCount,
                    "warm scan leaves card keys unchanged");
            check(warmSec < coldSec, "warm scan is faster than cold scan");

            // Simulate an incremental content-version bump on an existing table:
            // scan runs, finds all keys already present, and restores the current
            // content version (empty saveCards path).
            CardRepository.instance.setContentVersion(1);
            check(!CardRepository.instance.isCacheCurrent(), "stale content version invalidates card cache");
            CardScanner.scanned = false;
            CardScanner.scan(errors);
            check(!CardScanner.wasLastScanCacheHit(), "stale content version forces a scan");
            check(CardRepository.instance.isCacheCurrent(), "incremental scan restores current content version");
            check(CardRepository.instance.getExistingSetCardKeys().size() == cardKeyCount,
                    "incremental scan keeps existing card rows");
            CardScanner.scanned = false;
            CardScanner.scan(errors);
            check(CardScanner.wasLastScanCacheHit(), "cache hits again after version restore");

            // Same for the expansion metadata repository.
            ExpansionRepository.instance.setContentVersion(1);
            check(!ExpansionRepository.instance.isCacheCurrent(), "stale content version invalidates expansion cache");
            CardScanner.scanned = false;
            CardScanner.scan(errors);
            check(!CardScanner.wasLastScanCacheHit(), "stale expansion version forces a scan");
            check(ExpansionRepository.instance.isCacheCurrent(), "incremental scan restores expansion content version");
            CardScanner.scanned = false;
            CardScanner.scan(errors);
            check(CardScanner.wasLastScanCacheHit(), "cache hits again after expansion version restore");
        } finally {
            try {
                CardRepository.instance.closeDB(false);
            } catch (Throwable ignore) {
            }
            deleteTree(dbDir);
        }

        System.out.println("== RESULT: " + checks + " checks, " + failed + " failed ==");
        if (failed > 0) {
            System.out.println("CARD DB CACHE TEST FAILED");
            System.exit(1);
        }
        System.out.println("CARD DB CACHE TEST PASSED");
        System.exit(0);
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) {
            failed++;
            System.out.println("  FAIL " + label);
        } else {
            System.out.println("  ok   " + label);
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                }
            });
        } catch (Exception ignore) {
        }
    }
}
