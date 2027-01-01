package mage.cards.repository;

import mage.cards.*;
import org.apache.log4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * @author North
 */
public final class CardScanner {

    public static boolean scanned = false;
    private static boolean lastScanUsedCache = false;

    private static final Logger logger = Logger.getLogger(CardScanner.class);

    public static void scan() {
        scan(null);
    }

    /** True when the most recent scan found both repositories current and skipped work. */
    public static boolean wasLastScanCacheHit() {
        return lastScanUsedCache;
    }

    public static void scan(List<String> errorsList) {
        if (scanned) {
            return;
        }
        scanned = true;
        long scanStart = System.nanoTime();

        // Fast path: schema + content versions match and both tables have rows.
        // Avoid loading every set class and avoid per-card existence queries.
        if (CardRepository.instance.isCacheCurrent() && ExpansionRepository.instance.isCacheCurrent()) {
            lastScanUsedCache = true;
            logger.info(String.format(Locale.ROOT,
                    "Card database cache hit (cards content %d, sets content %d); skipped scan in %.2fs",
                    CardRepository.instance.getContentVersionConstant(),
                    ExpansionRepository.instance.getContentVersionConstant(),
                    (System.nanoTime() - scanStart) / 1e9));
            return;
        }
        lastScanUsedCache = false;
        logger.info("Card database cache miss; scanning sets and cards...");

        List<CardInfo> cardsToAdd = new ArrayList<>();
        List<ExpansionInfo> setsToAdd = new ArrayList<>();
        List<ExpansionInfo> setsToUpdate = new ArrayList<>();

        long setsStart = System.nanoTime();
        Collection<ExpansionSet> sets = Sets.getInstance().values();
        logger.info(String.format(Locale.ROOT, "Loaded %d expansion sets in %.2fs",
                sets.size(), (System.nanoTime() - setsStart) / 1e9));

        // check sets against one in-memory snapshot instead of one DB query per set
        long setCheckStart = System.nanoTime();
        Map<String, ExpansionInfo> existingSets = new HashMap<>();
        for (ExpansionInfo info : ExpansionRepository.instance.getAll()) {
            if (info.code != null) {
                existingSets.put(info.code, info);
            }
        }
        for (ExpansionSet set : sets) {
            ExpansionInfo expansionInfo = existingSets.get(set.getCode());
            if (expansionInfo == null) {
                // need add
                setsToAdd.add(new ExpansionInfo(set));
            } else if (!expansionInfo.name.equals(set.getName())
                    || !expansionInfo.code.equals(set.getCode())
                    || !(Objects.equals(expansionInfo.blockName, set.getBlockName()))
                    || !expansionInfo.releaseDate.equals(set.getReleaseDate())
                    || expansionInfo.type != set.getSetType()
                    || expansionInfo.boosters != set.hasBoosters()
                    || expansionInfo.basicLands != set.hasBasicLands()) {
                // need update
                setsToUpdate.add(new ExpansionInfo(set));
            }
        }
        ExpansionRepository.instance.saveSets(setsToAdd, setsToUpdate, ExpansionRepository.instance.getContentVersionConstant());
        logger.info(String.format(Locale.ROOT, "Sets checked in %.2fs: %d added, %d updated",
                (System.nanoTime() - setCheckStart) / 1e9, setsToAdd.size(), setsToUpdate.size()));

        // check cards (only add mode, without updates) using one snapshot of keys
        long cardCheckStart = System.nanoTime();
        Set<String> existingCards = CardRepository.instance.getExistingSetCardKeys();
        for (ExpansionSet set : sets) {
            for (ExpansionSet.SetCardInfo setInfo : set.getSetCardInfo()) {
                String key = CardRepository.cardKey(set.getCode(), setInfo.getCardNumber());
                if (!existingCards.contains(key)) {
                    // found new card
                    Card card = CardImpl.createCard(
                            setInfo.getCardClass(),
                            new CardSetInfo(setInfo.getName(), set.getCode(), setInfo.getCardNumber(), setInfo.getRarity(), setInfo.getGraphicInfo()),
                            errorsList);
                    if (card != null) {
                        // Adds only main card, except night cards.

                        // TODO: remove night cards from sets and db someday
                        // Possible reasons for night cards in sets and db someday:
                        // - direct put night card to battlefield by name in tests;
                        // - images download;
                        // - in old days xmage client was able to works without card classes, e.g.
                        //   downloads unknown cards from the server as texts (images, hints and all works fine without it)

                        cardsToAdd.add(new CardInfo(card));
                        if (card instanceof SplitCard) {
                            SplitCard splitCard = (SplitCard) card;
                            cardsToAdd.add(new CardInfo(splitCard.getLeftHalfCard()));
                            cardsToAdd.add(new CardInfo(splitCard.getRightHalfCard()));
                        }
                    }
                }
            }
        }
        logger.info(String.format(Locale.ROOT, "Cards checked in %.2fs: %d to add",
                (System.nanoTime() - cardCheckStart) / 1e9, cardsToAdd.size()));

        long saveStart = System.nanoTime();
        CardRepository.instance.saveCards(cardsToAdd, CardRepository.instance.getContentVersionConstant());
        logger.info(String.format(Locale.ROOT,
                "Card database scan complete in %.2fs (saved %d new card rows in %.2fs)",
                (System.nanoTime() - scanStart) / 1e9, cardsToAdd.size(),
                (System.nanoTime() - saveStart) / 1e9));
    }

    public static List<Card> getAllCards() {
        return getAllCards(true);
    }

    public static List<Card> getAllCards(boolean ignoreCustomSets) {
        Collection<ExpansionSet> sets = Sets.getInstance().values();
        List<Card> cards = new ArrayList<>();
        for (ExpansionSet set : sets) {
            if (ignoreCustomSets && set.getSetType().isCustomSet()) {
                continue;
            }
            for (ExpansionSet.SetCardInfo setInfo : set.getSetCardInfo()) {
                cards.add(CardImpl.createCard(setInfo.getCardClass(), new CardSetInfo(setInfo.getName(), set.getCode(),
                        setInfo.getCardNumber(), setInfo.getRarity(), setInfo.getGraphicInfo())));
            }
        }
        return cards;
    }
}
