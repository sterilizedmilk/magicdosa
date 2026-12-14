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
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import magicdosa.protocol.v1.AbilityKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Vocabulary coverage of the decks' 75s (random sideboarding 2026-12-14: sideboard cards had never been played, and the
 * vocabulary's log-learned ability keys missed some): builds every main and sideboard card as Forge does and looks up
 * what the adapter would key from it before play: the card, each state's keyword names, spell abilities, triggers, static abilities and replacement effects ({@link CardKeys#abilityKey}), keyword names and type
 * words. Prints each miss with its card and deck, main or sideboard. Keys made only in play (copies, tokens, granted
 * abilities, effects) are not seen here: the game logs show those.
 *
 * <pre>VocabCoverage &lt;decks dir&gt; (working directory forge/forge-gui)</pre>
 */
public final class VocabCoverage {
    public static void main(String[] args) throws Exception {
        CardKeys keys = ForgeTestSetup.keys();
        Vocab v = Vocab.load();
        Path dir = Path.of(args[0]);
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.toString().endsWith(".dck")).sorted().toList();
        }
        Player owner = null;
        Map<String, Set<String>> missing = new TreeMap<>(); // "kind value" -> where
        int cards = 0, looked = 0;
        for (Path f : files) {
            Deck deck = DeckFiles.load(f.toFile());
            if (owner == null) {
                owner = game(deck).getRegisteredPlayers().get(0);
            }
            for (String section : List.of("main", "sideboard")) {
                List<PaperCard> list = section.equals("main") ? deck.getMain().toFlatList()
                    : deck.has(DeckSection.Sideboard) ? deck.get(DeckSection.Sideboard).toFlatList() : List.of();
                Set<String> seen = new TreeSet<>();
                for (PaperCard pc : list) {
                    if (!seen.add(pc.getName())) {
                        continue;
                    }
                    cards++;
                    String where = f.getFileName() + " " + section + ": " + pc.getName();
                    Card c = Card.fromPaperCard(pc, owner);
                    String oracle = keys.oracleIdByName(pc.getName());
                    looked++;
                    if (v.card(oracle) == Vocab.OOV) {
                        missing.computeIfAbsent("card " + oracle, k -> new TreeSet<>()).add(where);
                    }
                    for (forge.card.CardStateName sn : c.getStates()) {
                        CardState st = c.getState(sn);
                        List<AbilityKey> ks = new ArrayList<>();
                        for (KeywordInterface kw : st.getIntrinsicKeywords()) {
                            // a plain keyword is an attribute (keyword: string), not an ability token: its traits
                            // (below) are keyed when it has any
                            AbilityKey k = CardKeys.keywordKey(kw);
                            looked++;
                            if (v.of(Vocab.Kind.STRING, "keyword:" + k.getKeyword().getName()) == Vocab.OOV) {
                                missing.computeIfAbsent("string keyword:" + k.getKeyword().getName(), x -> new TreeSet<>()).add(where);
                            }
                            if (k.getKeyword().getName().equals("protection") && k.getKeyword().getParamsCount() > 0) {
                                // encoder 13: what it is protected from is an attribute of its own
                                String from = "keyword:protection:" + String.join(":", k.getKeyword().getParamsList());
                                if (v.of(Vocab.Kind.STRING, from) == Vocab.OOV) {
                                    missing.computeIfAbsent("string " + from, x -> new TreeSet<>()).add(where);
                                }
                            }
                        }
                        List<forge.game.CardTraitBase> traits = new ArrayList<>();
                        st.getSpellAbilities().forEach(traits::add);
                        st.getTriggers().forEach(traits::add);
                        st.getStaticAbilities().forEach(traits::add);
                        st.getReplacementEffects().forEach(traits::add);
                        for (forge.game.CardTraitBase t : traits) {
                            try {
                                AbilityKey k = keys.abilityKey(t);
                                if (k != null) {
                                    ks.add(k);
                                }
                            } catch (RuntimeException e) {
                                missing.computeIfAbsent("unkeyed " + t, x -> new TreeSet<>()).add(where + " (" + e + ")");
                            }
                        }
                        for (AbilityKey k : ks) {
                            looked++;
                            if (v.ability(k) == Vocab.OOV) {
                                missing.computeIfAbsent("ability " + Vocab.abilityName(k), x -> new TreeSet<>()).add(where);
                            }
                        }
                        for (String word : st.getType().toString().split("\\s+")) {
                            if (!word.isBlank() && !word.equals("-")) {
                                looked++;
                                if (v.of(Vocab.Kind.STRING, "type:" + word) == Vocab.OOV) {
                                    missing.computeIfAbsent("string type:" + word, x -> new TreeSet<>()).add(where);
                                }
                            }
                        }
                    }
                }
            }
        }
        System.out.println("vocabulary " + v.version() + ": " + cards + " distinct deck cards (main and sideboard per deck), "
            + looked + " lookups, " + missing.size() + " missing");
        missing.forEach((k, w) -> System.out.println("MISSING " + k + "  <- " + w));
        System.exit(0);
    }

    private static Game game(Deck deck) {
        List<RegisteredPlayer> ps = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            RegisteredPlayer p = new RegisteredPlayer(new Deck(deck));
            p.setPlayer(GamePlayerUtil.createAiPlayer("P" + i, i));
            ps.add(p);
        }
        return GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "vocab-coverage"));
    }
}
