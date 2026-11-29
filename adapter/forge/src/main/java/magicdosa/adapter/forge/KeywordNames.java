package magicdosa.adapter.forge;

import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The keyword names the adapter writes ({@code KeywordAbility.name}), and every name Forge's cards can give it.
 *
 * <p>A keyword in Forge's {@link Keyword} enum is named by the enum's display name. Any other keyword string is one of
 * Forge's internal keywords (a script's {@code K:Chapter:...}, {@code K:etbCounter:...}, {@code K:ETBReplacement:...},
 * {@code K:MayEffectFromOpeningHand:...}, or a rule sentence such as {@code CARDNAME can't block.}) and is named by its
 * part before the first colon. Those are open-ended, so the set of names is taken from where Forge gets them: every
 * card script's {@code K:} lines and the keyword-granting parameters of its abilities ({@code KW$},
 * {@code AddKeyword$}, ...; "&amp;"-separated lists, and {@code KWChoice$}'s comma-separated choices). Keywords Forge's code builds at runtime start with names the
 * scripts already use ({@code etbCounter} for bloodthirst, fading, ...; enum keywords otherwise).
 */
public final class KeywordNames {
    private KeywordNames() {
    }

    /** Script parameters whose value is a keyword or an "&amp;"-separated keyword list. */
    static final Set<String> KEYWORD_PARAMS = Set.of("KW", "AddKeyword", "AddKeywords", "AddHiddenKeyword", "Keywords",
        "PumpKeywords", "AddKWs", "RemoveKeyword", "RemoveKeywords");
    /** A choice among keywords, comma-separated ({@code KWChoice$ Vigilance,Lifelink,Haste}). */
    static final String CHOICE_PARAM = "KWChoice";

    /** The name the adapter gives a keyword (lower case): the enum's display name, else the text before the first colon. */
    public static String name(KeywordInterface kw) {
        Keyword k = kw.getKeyword();
        String name = k != null && k != Keyword.UNDEFINED ? k.toString() : kw.getOriginal().split(":")[0];
        return name.toLowerCase(Locale.ROOT);
    }

    /** The name of a keyword string as a card script or Forge's code writes it, or null when Forge can't parse it. */
    public static String nameOf(String keyword) {
        String s = keyword.trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return name(Keyword.getInstance(s));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Every keyword name of the card scripts under {@code cardsFolder} (Forge's res/cardsfolder), and the enum's. */
    public static Set<String> all(Path cardsFolder) {
        Set<String> out = new TreeSet<>();
        for (Keyword k : Keyword.values()) {
            if (k != Keyword.UNDEFINED) {
                out.add(k.toString().toLowerCase(Locale.ROOT));
            }
        }
        try (Stream<Path> files = Files.walk(cardsFolder)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".txt")).toList()) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    fromLine(line, out);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    static void fromLine(String line, Set<String> out) {
        if (line.startsWith("K:")) {
            add(line.substring(2), out);
        }
        for (String part : line.split("\\|")) {
            String p = part.trim();
            int dollar = p.indexOf("$ ");
            if (dollar > 0) {
                String param = p.substring(0, dollar);
                int colon = param.lastIndexOf(':'); // "A:AB$ Pump" / "SVar:X:DB$ ..." (the first parameter)
                if (colon >= 0) {
                    param = param.substring(colon + 1);
                }
                if (KEYWORD_PARAMS.contains(param) || param.equals(CHOICE_PARAM)) {
                    for (String kw : p.substring(dollar + 2).split(param.equals(CHOICE_PARAM) ? "," : " & ")) {
                        add(kw, out);
                    }
                }
            }
        }
    }

    private static void add(String keyword, Set<String> out) {
        if (keyword.contains(",") && !keyword.contains(":")) {
            // a comma list of enum keywords (Unfinity sticker sheets: "Keywords$ Deathtouch,Lifelink"): each one
            String[] parts = keyword.split(",");
            boolean all = true;
            for (String part : parts) {
                all &= !part.isBlank() && Keyword.getInstance(part.trim()).getKeyword() != Keyword.UNDEFINED;
            }
            if (all) {
                for (String part : parts) {
                    add(part, out);
                }
                return;
            }
        }
        String n = nameOf(keyword);
        if (n != null && !n.isEmpty()) {
            out.add(n);
        }
    }
}
