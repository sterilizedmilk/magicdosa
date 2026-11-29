package magicdosa.agent.encoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Card text vs inputs (2026-11-29 directive "input check", script 3): the state-referencing expressions in the oracle
 * text of the decks' cards (main and sideboard), each paired with the input that represents it by
 * {@code docs/checks/card-text-inputs.tsv}. Reports the sentences no row covers and the rows marked unpaired.
 *
 * <pre>CardTextCheck &lt;decks dir&gt; &lt;forge-gui/res/cardsfolder&gt; [card-text-inputs.tsv]</pre>
 * Run when the encoder version, the decks or the cards change.
 */
public final class CardTextCheck {
    private CardTextCheck() {
    }

    /** Words that mark a sentence as referring to game state or history. */
    static final Pattern MARKERS = Pattern.compile("this turn|each turn|entered|enters with|attacked|attacks each|blocked|"
        + "dealt damage|deals combat damage|died|dies|left the battlefield|lost life|phase|counter|revealed|chapter|"
        + "instead|first time|second spell|card types|exiled with|chosen|opening hand|starting player|was kicked|"
        + "mana was spent|would|power or toughness|mana value \\d|enters tapped|prevent|rather than|can't be countered|can't enter",
        Pattern.CASE_INSENSITIVE);

    record Row(Pattern pattern, String kind, String input) {}

    public static void main(String[] args) throws Exception {
        Path decks = Path.of(args[0]);
        Path cards = Path.of(args[1]);
        Path tsv = Path.of(args.length > 2 ? args[2] : "docs/checks/card-text-inputs.tsv");
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(tsv, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            rows.add(new Row(Pattern.compile(f[0], Pattern.CASE_INSENSITIVE), f[1], f.length > 2 ? f[2] : ""));
        }
        Map<String, List<String>> text = oracle(names(decks), cards);
        System.out.print(report(text, rows));
    }

    /** Card names of every deck (main and sideboard). */
    static TreeSet<String> names(Path decks) throws Exception {
        TreeSet<String> out = new TreeSet<>();
        Pattern entry = Pattern.compile("^(\\d+)\\s+([^|]+?)(\\|.*)?$");
        try (Stream<Path> s = Files.list(decks)) {
            for (Path d : s.filter(p -> p.toString().endsWith(".dck")).toList()) {
                for (String line : Files.readAllLines(d, StandardCharsets.UTF_8)) {
                    Matcher m = entry.matcher(line.trim());
                    if (m.matches()) {
                        out.add(m.group(2).trim());
                    }
                }
            }
        }
        return out;
    }

    /** Oracle sentences per card from Forge's card scripts (every face), reminder text removed. */
    static Map<String, List<String>> oracle(TreeSet<String> names, Path cards) throws Exception {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String n : names) {
            Path f = script(n, cards);
            List<String> sentences = new ArrayList<>();
            if (f != null) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (line.startsWith("Oracle:")) {
                        String t = line.substring(7).replace("\\n", "\n").replaceAll("\\([^)]*\\)", "");
                        for (String s : t.split("(?<=[.])\\s+|\n")) {
                            if (!s.isBlank()) {
                                sentences.add(s.trim());
                            }
                        }
                    }
                }
            } else {
                sentences.add("<no card script found>");
            }
            out.put(n, sentences);
        }
        return out;
    }

    static Path script(String name, Path cards) throws Exception {
        String base = name.toLowerCase(Locale.ROOT).replace(" // ", "_").replaceAll("[',]", "").replaceAll("[ -]", "_");
        Path p = cards.resolve(base.substring(0, 1)).resolve(base + ".txt");
        if (Files.exists(p)) {
            return p;
        }
        try (Stream<Path> s = Files.list(cards.resolve(base.substring(0, 1)))) {
            for (Path f : s.toList()) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (line.equals("Name:" + name)) {
                        return f;
                    }
                }
            }
        }
        return null;
    }

    static String report(Map<String, List<String>> text, List<Row> rows) {
        List<String> uncovered = new ArrayList<>(), unpaired = new ArrayList<>();
        Map<String, List<String>> paired = new TreeMap<>();
        int marked = 0;
        for (var card : text.entrySet()) {
            for (String s : card.getValue()) {
                if (!MARKERS.matcher(s).find()) {
                    continue;
                }
                marked++;
                List<Row> hits = new ArrayList<>();
                for (Row r : rows) {
                    if (r.pattern().matcher(s).find()) {
                        hits.add(r);
                    }
                }
                String where = card.getKey() + ": \"" + s + "\"";
                if (hits.isEmpty()) {
                    uncovered.add(where);
                }
                for (Row r : hits) {
                    if (r.kind().equals("unpaired")) {
                        unpaired.add(where + "  -- " + r.input());
                    } else {
                        paired.computeIfAbsent(r.kind() + ": " + r.input(), k -> new ArrayList<>()).add(card.getKey());
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("CardTextCheck: ").append(text.size()).append(" cards, ").append(marked)
            .append(" state-referencing sentences: ").append(uncovered.size()).append(" not covered by a row, ")
            .append(unpaired.size()).append(" unpaired\n");
        sb.append("\n== unpaired (state the inputs do not have) ==\n");
        unpaired.forEach(x -> sb.append("  ").append(x).append('\n'));
        sb.append("\n== not covered by any row (add a row) ==\n");
        uncovered.forEach(x -> sb.append("  ").append(x).append('\n'));
        sb.append("\n== paired ==\n");
        paired.forEach((k, v) -> sb.append("  ").append(k).append("  <- ").append(new TreeSet<>(v)).append('\n'));
        return sb.toString();
    }
}
