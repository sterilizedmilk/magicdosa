package magicdosa.agent.encoder;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.keyword.KeywordInterface;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.KeywordNames;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every keyword name the adapter can write is in the vocabulary as a {@code keyword:} string (vocab 5): Forge's enum
 * keywords and its internal ones (Chapter, etbCounter, ETBReplacement, MayEffectFromOpeningHand, rule sentences), from
 * all card scripts and from the decks' cards as Forge builds them. A name missing here would be a vocabulary miss in the
 * shards ("NOT CLEAN"); rebuild the vocabulary with tools.VocabBuilder.
 */
class KeywordVocabTest {

    @Test
    void internalKeywordsAreNamedByTheirFirstPart() {
        ForgeTestSetup.keys();
        assertEquals("etbcounter", KeywordNames.nameOf("etbCounter:P1P1:2"));
        assertEquals("chapter", KeywordNames.nameOf("Chapter:3:DBDestroy,DBToken,DBPumpAll"));
        assertEquals("etbreplacement", KeywordNames.nameOf("ETBReplacement:Other:ChooseCT"));
        assertEquals("mayeffectfromopeninghand", KeywordNames.nameOf("MayEffectFromOpeningHand:RevealCard"));
        assertEquals("first strike", KeywordNames.nameOf("First Strike"));
        assertEquals("ward", KeywordNames.nameOf("Ward:2"));
    }

    @Test
    void everyScriptKeywordIsInTheVocabulary() throws Exception {
        ForgeTestSetup.keys();
        Vocab v = Vocab.load();
        Set<String> names = KeywordNames.all(Path.of(ForgeConstants.CARD_DATA_DIR));
        assertTrue(names.contains("chapter") && names.contains("etbcounter") && names.contains("etbreplacement")
            && names.contains("mayeffectfromopeninghand"), "the scripts' internal keywords are found");
        assertEquals(Set.of(), missing(v, names), "keyword names not in the vocabulary");
        assertEquals(Set.of("no such keyword"), missing(v, Set.of("no such keyword")), "the check sees a missing name");
    }

    @Test
    void everyDeckCardKeywordIsInTheVocabulary() throws Exception {
        ForgeTestSetup.keys();
        Vocab v = Vocab.load();
        Path decks = Path.of(System.getProperty("magicdosa.decks", "../../decks"));
        List<Deck> all = new ArrayList<>();
        try (Stream<Path> files = Files.list(decks)) {
            for (Path d : files.filter(p -> p.toString().endsWith(".dck")).sorted().toList()) {
                all.add(DeckFiles.load(d.toFile()));
            }
        }
        Player owner = game(all.get(0)).getRegisteredPlayers().get(0);
        Set<String> names = new TreeSet<>();
        int cards = 0;
        for (Deck deck : all) {
            List<PaperCard> list = new ArrayList<>(deck.getMain().toFlatList());
            if (deck.has(DeckSection.Sideboard)) {
                list.addAll(deck.get(DeckSection.Sideboard).toFlatList());
            }
            for (PaperCard pc : list) {
                Card c = Card.fromPaperCard(pc, owner);
                cards++;
                for (KeywordInterface kw : c.getKeywords()) {
                    names.add(CardKeys.keywordKey(kw).getKeyword().getName());
                }
                for (forge.card.CardStateName s : c.getStates()) {
                    CardState st = c.getState(s);
                    for (KeywordInterface kw : st.getIntrinsicKeywords()) {
                        names.add(CardKeys.keywordKey(kw).getKeyword().getName());
                    }
                }
            }
        }
        assertTrue(cards > 0);
        assertTrue(names.contains("mayeffectfromopeninghand") || names.contains("etbreplacement")
            || names.contains("etbcounter") || names.contains("chapter"), "the decks have internal keywords: " + names);
        assertEquals(Set.of(), missing(v, names), "the decks' keyword names not in the vocabulary");
    }

    /**
     * Forge writes colour protection without a colon ("Protection from black"): the key keeps what it is from, as it
     * does for "Protection:Human" (12-14: Sanctifier en-Vec was {@code k:protection:} with no parameter), and the
     * encoder's attribute string for it is in the vocabulary.
     */
    @Test
    void protectionKeysCarryWhatTheyAreFrom() throws Exception {
        ForgeTestSetup.keys();
        Vocab v = Vocab.load();
        Path decks = Path.of(System.getProperty("magicdosa.decks", "../../decks"));
        Deck yawgmoth = DeckFiles.load(decks.resolve("Yawgmoth.dck").toFile());
        Player owner = game(yawgmoth).getRegisteredPlayers().get(0);
        Set<String> keys = new TreeSet<>();
        for (String name : List.of("Sanctifier en-Vec", "Yawgmoth, Thran Physician")) {
            Card c = Card.fromPaperCard(forge.model.FModel.getMagicDb().getCommonCards().getCard(name), owner);
            for (KeywordInterface kw : c.getKeywords()) {
                var k = CardKeys.keywordKey(kw).getKeyword();
                if (k.getName().equals("protection")) {
                    String key = "k:protection:" + String.join("|", k.getParamsList());
                    keys.add(key);
                    String attr = "keyword:protection:" + String.join(":", k.getParamsList());
                    assertTrue(v.of(Vocab.Kind.STRING, attr) != Vocab.OOV, attr + " not in the vocabulary");
                }
            }
        }
        assertEquals(Set.of("k:protection:black", "k:protection:red", "k:protection:Human"), keys);
    }

    private static Set<String> missing(Vocab v, Set<String> names) {
        Set<String> out = new TreeSet<>();
        for (String n : names) {
            if (v.of(Vocab.Kind.STRING, "keyword:" + n) == Vocab.OOV) {
                out.add(n);
            }
        }
        return out;
    }

    private static Game game(Deck deck) {
        List<RegisteredPlayer> ps = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            RegisteredPlayer p = new RegisteredPlayer(new Deck(deck));
            p.setPlayer(GamePlayerUtil.createAiPlayer("P" + i, i));
            ps.add(p);
        }
        return GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "keyword-vocab-test"));
    }
}
