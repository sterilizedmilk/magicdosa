package magicdosa.agent.shadow;

import forge.card.CardRules;
import forge.card.ICardFace;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;
import magicdosa.agent.DeckFiles;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Copy-cost study 2 (2026-12-02, item B, measurement only): which cards of our decks read a library, and how, from their
 * scripts. A lazy ("abstract") library has to materialise unknown cards for every read that needs their identity or
 * characteristics; this lists the reads our decks can make. Arguments: the decks folder.
 */
public final class LibraryReachScan {
    /** Category, pattern over a script line. */
    private static final Map<String, Pattern> KINDS = new LinkedHashMap<>();

    static {
        KINDS.put("search (whole library, by characteristics)",
            Pattern.compile("ChangeZone(All)?\\b.*Origin\\$ ([A-Za-z,]*,)?Library|Origin\\$ ([A-Za-z,]*,)?Library.*ChangeZone(All)?\\b"));
        KINDS.put("seek/discover/cascade (random or first matching card)",
            Pattern.compile("\\bSeek\\b|\\bDiscover\\b|\\bCascade\\b|DigUntil"));
        KINDS.put("look at / reveal top N (dig, peek, scry, surveil, explore)",
            Pattern.compile("\\bDig\\b|DigMultiple|PeekAndReveal|RearrangeTopOfLibrary|\\bScry\\b|\\bSurveil\\b|\\bExplore\\b"));
        KINDS.put("mill (top N leave)", Pattern.compile("\\bMill\\b"));
        KINDS.put("draw (top N leave)", Pattern.compile("\\bDraw\\b"));
        KINDS.put("top card's characteristics (static / condition)", Pattern.compile("TopLibrary|TopOfLibrary"));
        KINDS.put("count or test library contents", Pattern.compile("ValidLibrary|InYourLibrary|Count\\$.*Library|IsPresent.*Library|PresentZone\\$ Library"));
        KINDS.put("ability active in the library", Pattern.compile("EffectZone\\$ ([A-Za-z,]*,)?(All|Library)|TriggerZones\\$ ([A-Za-z,]*,)?Library|ActiveZone\\$ Library"));
        KINDS.put("shuffle (order only)", Pattern.compile("\\bShuffle\\b"));
    }

    public static void main(String[] args) throws Exception {
        magicdosa.agent.ForgeTestSetup.keys();
        File decks = new File(args[0]);
        for (String f : new String[] {"IzzetProwess.dck", "AzoriousControl.dck", "Yawgmoth.dck", "RakdosMidrange.dck",
                "retired/EsperBlink.dck"}) {
            Deck d = DeckFiles.load(new File(decks, f));
            Map<String, Set<String>> byKind = new TreeMap<>();
            for (DeckSection s : new DeckSection[] {DeckSection.Main, DeckSection.Sideboard}) {
                if (!d.has(s)) {
                    continue;
                }
                Map<String, Integer> counts = new TreeMap<>();
                for (PaperCard pc : d.get(s).toFlatList()) {
                    counts.merge(pc.getName(), 1, Integer::sum);
                }
                for (PaperCard pc : new java.util.LinkedHashSet<>(d.get(s).toFlatList())) {
                    for (String k : kinds(pc.getRules())) {
                        byKind.computeIfAbsent(k, x -> new TreeSet<>())
                            .add(pc.getName() + " x" + counts.get(pc.getName()) + (s == DeckSection.Sideboard ? " (sb)" : ""));
                    }
                }
            }
            System.out.println("== " + f);
            byKind.forEach((k, v) -> System.out.println("  " + k + ": " + v));
        }
    }

    static Set<String> kinds(CardRules rules) {
        Set<String> out = new TreeSet<>();
        List<ICardFace> faces = new ArrayList<>();
        faces.add(rules.getMainPart());
        if (rules.getOtherPart() != null) {
            faces.add(rules.getOtherPart());
        }
        for (ICardFace f : faces) {
            List<String> lines = new ArrayList<>();
            f.getAbilities().forEach(lines::add);
            f.getTriggers().forEach(lines::add);
            f.getStaticAbilities().forEach(lines::add);
            f.getReplacements().forEach(lines::add);
            f.getKeywords().forEach(lines::add);
            for (Map.Entry<String, String> v : f.getVariables()) {
                lines.add(v.getValue());
            }
            for (String line : lines) {
                for (Map.Entry<String, Pattern> k : KINDS.entrySet()) {
                    if (k.getValue().matcher(line).find()) {
                        out.add(k.getKey());
                    }
                }
            }
        }
        return out;
    }
}
