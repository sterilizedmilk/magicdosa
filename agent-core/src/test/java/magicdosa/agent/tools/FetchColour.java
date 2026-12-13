package magicdosa.agent.tools;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Zone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * ⑭ Fetch colour (2026-12-14, user: "페치 색 지표 추가해"): a search of the seat's own library for a land (a fetch land)
 * that took a land making fewer of the colours the seat needed than another offered land. Observation only (no hand
 * rule in play; tracked per generation). See docs/behavior-metrics.md.
 */
final class FetchColour {
    private FetchColour() {}

    /** One judged fetch: the offered lands' colours, the chosen land's, the colours needed, and whether it missed. */
    record Judged(String chosen, String chosenColours, List<String> offered, String needed, boolean miss) {}

    /**
     * Judges one CHOOSE_CARDS request answered with {@code applied}; null when it is not counted: not a search of the
     * seat's own library ("from your library"), fewer than two land candidates, the lands all make the same colours, or
     * no land chosen.
     */
    static Judged judge(DecisionRequest q, List<Integer> applied, int seat, BehaviorMetrics.Types cards) {
        if (q.getType() != DecisionType.DECISION_TYPE_CHOOSE_CARDS
                || !q.getContext().getEnginePrompt().contains("from your library")) {
            return null;
        }
        Map<Long, GameObject> objects = new HashMap<>();
        for (GameObject g : q.getObservation().getObjectsList()) {
            objects.put(g.getId(), g);
        }
        List<String> offeredColours = new ArrayList<>();
        List<String> offeredNames = new ArrayList<>();
        String chosenColours = null;
        String chosenName = null;
        for (int i = 0; i < q.getCandidatesCount(); i++) {
            Candidate c = q.getCandidates(i);
            long id = c.hasTarget() ? c.getTarget().getEntityId() : c.getCardId();
            GameObject g = objects.get(id);
            if (g == null || g.getZone() != Zone.ZONE_LIBRARY || g.getOwnerSeat() != seat) {
                continue;
            }
            ManaWaste.Face f = ManaWaste.face(g, cards);
            if (f == null || !f.is("Land")) {
                continue;
            }
            String col = f.colours();
            offeredColours.add(col);
            offeredNames.add(ManaWaste.name(g, cards) + " " + (col.isEmpty() ? "-" : col));
            if (applied.contains(i) && chosenColours == null) {
                chosenColours = col;
                chosenName = ManaWaste.name(g, cards);
            }
        }
        if (offeredColours.size() < 2 || chosenColours == null || new TreeSet<>(offeredColours).size() < 2) {
            return null;
        }
        // needed: a coloured pip of a nonland card in the seat's hand that no permanent it controls can make (tapped
        // or not: tapped ones untap)
        StringBuilder sources = new StringBuilder();
        StringBuilder pips = new StringBuilder();
        for (GameObject g : q.getObservation().getObjectsList()) {
            if (g.getControllerSeat() != seat) {
                continue;
            }
            ManaWaste.Face f = ManaWaste.face(g, cards);
            if (f == null) {
                continue;
            }
            if (g.getZone() == Zone.ZONE_BATTLEFIELD) {
                sources.append(f.colours());
            } else if (g.getZone() == Zone.ZONE_HAND && !f.is("Land") && f.manaCost() != null) {
                for (String s : f.manaCost().trim().split("\\s+")) {
                    if (s.length() == 1 && "WUBRG".contains(s)) {
                        pips.append(s);
                    }
                }
            }
        }
        StringBuilder needed = new StringBuilder();
        for (char x : "WUBRG".toCharArray()) {
            if (pips.indexOf(String.valueOf(x)) >= 0 && sources.indexOf(String.valueOf(x)) < 0) {
                needed.append(x);
            }
        }
        // a miss: another offered land makes more of the needed colours than the chosen one (with two colours needed
        // and only single-colour lands offered, no choice is a miss)
        int got = covered(chosenColours, needed);
        boolean miss = offeredColours.stream().anyMatch(o -> covered(o, needed) > got);
        return new Judged(chosenName, chosenColours, offeredNames, needed.toString(), miss);
    }

    private static int covered(String colours, CharSequence needed) {
        int n = 0;
        for (int i = 0; i < needed.length(); i++) {
            n += colours.indexOf(needed.charAt(i)) >= 0 ? 1 : 0;
        }
        return n;
    }

    /** Adds the seat's ⑭ counts for one game to {@code t}, with ⑦'s colour-screw turns after its first miss. */
    static void seat(BehaviorMetrics.Tally t, List<LogRecord> records, int seat, BehaviorMetrics.Types cards, String game) {
        int firstMiss = -1; // record index of the seat's first miss
        int index = -1;
        TreeSet<Integer> screwTurns = new TreeSet<>();
        TreeSet<Integer> screwAfterMiss = new TreeSet<>();
        for (LogRecord r : records) {
            index++;
            if (!r.hasDecision() || r.getDecision().getRequest().getSeat() != seat
                    || r.getDecision().getRequest().getDecisionId() == 0) {
                continue;
            }
            DecisionRecord d = r.getDecision();
            DecisionRequest q = d.getRequest();
            int turn = q.getObservation().getGame().getTurn();
            if (q.getType() == DecisionType.DECISION_TYPE_PRIORITY && d.getResponse().hasAvailableMana()
                    && ManaWaste.colourScrewed(q, d.getResponse().getAvailableMana(), seat, cards)) {
                screwTurns.add(turn);
                if (firstMiss >= 0) {
                    screwAfterMiss.add(turn);
                }
            }
            Judged j = judge(q, d.getAppliedList(), seat, cards);
            if (j == null) {
                continue;
            }
            t.fetchChoices++;
            if (j.miss()) {
                t.fetchMisses++;
                if (firstMiss < 0) {
                    firstMiss = index;
                }
            }
            if (Boolean.getBoolean("magicdosa.fetchColourCases")) {
                System.err.println("fetch colour: " + game + " seat " + seat + " decision " + q.getDecisionId() + " turn "
                    + turn + (j.miss() ? " MISS" : " ok") + " needed " + (j.needed().isEmpty() ? "-" : j.needed())
                    + " chose " + j.chosen() + " " + j.chosenColours() + " of " + j.offered());
            }
        }
        t.fetchGames += t.fetchChoices > 0 ? 1 : 0;
        t.fetchMissGames += t.fetchMisses > 0 ? 1 : 0;
        t.fetchScrewTurns += screwTurns.size();
        t.fetchScrewTurnsAfterMiss += screwAfterMiss.size();
    }

    /** ⑭ cell: misses / fetches, games with a miss / games with a fetch, ⑦ turns after a miss / ⑦ turns. */
    static String cell(BehaviorMetrics.Tally t) {
        if (t.fetchChoices == 0) {
            return "-";
        }
        return BehaviorMetrics.share(t.fetchMisses, t.fetchChoices) + "; games " + BehaviorMetrics.share(t.fetchMissGames,
            t.fetchGames) + "; ⑦ turns after a miss " + BehaviorMetrics.share(t.fetchScrewTurnsAfterMiss, t.fetchScrewTurns);
    }
}
