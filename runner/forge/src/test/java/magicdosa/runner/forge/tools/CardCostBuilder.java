package magicdosa.runner.forge.tools;

import forge.GuiDesktop;
import forge.card.CardRules;
import forge.card.ICardFace;
import forge.card.mana.ManaCost;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.model.FModel;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.agent.DeckFiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Builds agent-core's printed-cost table (encoder 12 item 3, {@code card-costs.tsv}): for every card of the deck lists
 * (main and sideboard, retired decks too), its oracle_id, name, whether it is a land, the mana costs of its castable
 * faces, and its alternative costs that replace the mana cost. The encoder reads it to tell whether an opponent's
 * remaining card is payable from the opponent's public mana ({@code e12_prior_now}); engine-neutral data keyed by
 * oracle_id, like the vocabulary.
 * <ul>
 *   <li>cost: the castable faces' mana costs in braces, {@code |}-separated ({@code {X}{W}}, {@code {1}{B/P}{B/P}},
 *       {@code {G/W}}); empty for a land face or a face without a cost.</li>
 *   <li>alt: {@code ;}-separated alternative costs: {@code mana:{R}} (evoke for mana), {@code pitch} (exile a card from
 *       hand: depends on a hidden card), {@code other} (any other non-mana cost).</li>
 *   <li>flags: {@code x} (X in a cost), {@code delve}, {@code convoke}, {@code affinity}, {@code reduce} (a
 *       cost-reducing static of its own).</li>
 * </ul>
 *
 * <pre>CardCostBuilder &lt;decks dir&gt; &lt;out card-costs.tsv&gt;</pre>
 * (working directory forge/forge-gui)
 */
public final class CardCostBuilder {
    private CardCostBuilder() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        Path deckDir = Path.of(args[0]);
        Path out = Path.of(args[1]);
        CardKeys keys = CardKeys.load();
        Map<String, String> rows = new TreeMap<>();
        List<Path> decks = new ArrayList<>();
        for (Path dir : List.of(deckDir, deckDir.resolve("retired"))) {
            if (Files.isDirectory(dir)) {
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(p -> p.toString().endsWith(".dck")).sorted().forEach(decks::add);
                }
            }
        }
        for (Path d : decks) {
            Deck deck = DeckFiles.load(d.toFile());
            List<PaperCard> cards = new ArrayList<>(deck.getMain().toFlatList());
            if (deck.has(DeckSection.Sideboard)) {
                cards.addAll(deck.get(DeckSection.Sideboard).toFlatList());
            }
            for (PaperCard pc : cards) {
                String oracle = keys.oracleIdByName(pc.getName());
                if (oracle.isEmpty() || rows.containsKey(oracle)) {
                    continue;
                }
                rows.put(oracle, row(oracle, pc.getRules()));
            }
        }
        StringBuilder b = new StringBuilder();
        b.append("# agent-core printed costs (encoder 12 item 3): oracle_id<TAB>name<TAB>land<TAB>cost<TAB>alt<TAB>flags\n");
        b.append("# built by runner/forge tools.CardCostBuilder from Forge's card rules; do not edit by hand\n");
        rows.values().forEach(r -> b.append(r).append('\n'));
        Files.writeString(out, b.toString(), StandardCharsets.UTF_8);
        System.out.println("wrote " + rows.size() + " cards to " + out);
    }

    static String row(String oracle, CardRules rules) {
        boolean land = rules.getType().isLand();
        List<String> costs = new ArrayList<>();
        List<String> alts = new ArrayList<>();
        List<String> flags = new ArrayList<>();
        List<ICardFace> faces = new ArrayList<>();
        rules.getAllFaces().forEach(f -> {
            if (f != null) {
                faces.add(f);
            }
        });
        for (ICardFace f : faces) {
            ManaCost m = f.getManaCost();
            if (!f.getType().isLand() && m != null && !m.isNoCost()) {
                costs.add(braces(m));
                if (m.countX() > 0) {
                    add(flags, "x");
                }
            }
            for (String k : f.getKeywords()) {
                if (k.startsWith("Evoke:")) {
                    String c = k.substring("Evoke:".length());
                    alts.add(c.contains("ExileFromHand") ? "pitch" : manaAlt(c));
                } else if (k.equals("Delve")) {
                    add(flags, "delve");
                } else if (k.equals("Convoke")) {
                    add(flags, "convoke");
                } else if (k.startsWith("Affinity")) {
                    add(flags, "affinity");
                }
            }
            for (String st : f.getStaticAbilities()) {
                if (st.contains("Mode$ AlternativeCost") && st.contains("Spell.Self")) {
                    String c = param(st, "Cost$");
                    alts.add(c.contains("ExileFromHand") ? "pitch" : manaAlt(c));
                } else if (st.contains("Mode$ ReduceCost") && st.contains("Card.Self")) {
                    add(flags, "reduce");
                }
            }
        }
        String name = faces.isEmpty() ? "" : faces.get(0).getName();
        return String.join("\t", oracle, name, land ? "1" : "0", String.join("|", costs), String.join(";", alts),
            String.join(",", flags));
    }

    private static void add(List<String> l, String s) {
        if (!l.contains(s)) {
            l.add(s);
        }
    }

    /** A cost string with only mana ("R", "1 U") as {@code mana:{R}}; anything else {@code other}. */
    private static String manaAlt(String cost) {
        try {
            ManaCost m = new ManaCost(new forge.card.mana.ManaCostParser(cost.trim()));
            if (!m.isNoCost() && cost.trim().matches("[0-9WUBRGCXP/ ]+")) {
                return "mana:" + braces(m);
            }
        } catch (RuntimeException e) {
            // not a plain mana cost
        }
        return "other";
    }

    private static String param(String ability, String key) {
        int i = ability.indexOf(key);
        if (i < 0) {
            return "";
        }
        int end = ability.indexOf('|', i);
        return ability.substring(i + key.length(), end < 0 ? ability.length() : end).trim();
    }

    /** The cost in braces, one symbol each ({@code {2}{U}{U}}, {@code {B/P}}, {@code {G/W}}). */
    static String braces(ManaCost m) {
        StringBuilder b = new StringBuilder();
        if (m.getGenericCost() > 0 || m.isZero()) {
            b.append('{').append(m.getGenericCost()).append('}');
        }
        for (var shard : m) {
            if (shard == forge.card.mana.ManaCostShard.GENERIC) {
                continue;
            }
            b.append(shard.toString());
        }
        return b.toString();
    }
}
