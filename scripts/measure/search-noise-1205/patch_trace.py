"""Apply the per-simulation trace hooks to an agent-core source tree (main and 332dfb4 alike)."""
import sys
root = sys.argv[1]

def patch(rel, pairs):
    p = f'{root}/{rel}'
    s = open(p, encoding='utf-8').read()
    for a, b in pairs:
        assert s.count(a) == 1, (rel, a[:60], s.count(a))
        s = s.replace(a, b)
    open(p, 'w', encoding='utf-8', newline='').write(s)

patch('agent-core/src/main/java/magicdosa/agent/search/IsMcts.java', [
("""            SplittableRandom simRng = rng.split();
            out.iterations++;
""", """            SplittableRandom simRng = rng.split();
            out.iterations++;
            if (magicdosa.agent.SimTrace.ON) {
                magicdosa.agent.SimTrace.begin(it + " arm " + forced);
            }
"""),
("""            out.determinizations++;
            out.depth(walk.path.size());
""", """            out.determinizations++;
            out.depth(walk.path.size());
            if (magicdosa.agent.SimTrace.ON) {
                magicdosa.agent.SimTrace.end(String.format(java.util.Locale.ROOT, "backed up %.5f, tree steps %d%s", v,
                    walk.path.size(), walk.created != null ? ", new node" : ""));
            }
"""),
("""    static final boolean ARM_STATS = Boolean.getBoolean("magicdosa.search.armStats");
""", """    static final boolean ARM_STATS = Boolean.getBoolean("magicdosa.search.armStats");
    static {
        if (magicdosa.agent.SimTrace.ON) {
            ForgeSearchGame.LEAF_TRACE = (kind, seat) -> magicdosa.agent.SimTrace.add("leaf " + kind + ", valued in seat "
                + seat + "'s view");
        }
    }
"""),
])

patch('agent-core/src/main/java/magicdosa/agent/search/ForgeSearchGame.java', [
("""        deal(source, copier, rng);
""", """        deal(source, copier, rng);
        if (magicdosa.agent.SimTrace.ON) {
            magicdosa.agent.SimTrace.add(dealtTrace(copy));
        }
"""),
("""    private void deal(Game source, GameCopier copier, SplittableRandom rng) {
""", """    /** {@link magicdosa.agent.SimTrace}: each seat's hand and library top as the copy dealt them. */
    private String dealtTrace(Game copy) {
        StringBuilder b = new StringBuilder("deal (root seat " + rootSeat + ", turn " + copy.getPhaseHandler().getTurn()
            + " " + copy.getPhaseHandler().getPhase() + "):");
        for (Player p : copy.getRegisteredPlayers()) {
            int seat = copy.getRegisteredPlayers().indexOf(p);
            List<String> hand = new ArrayList<>();
            p.getCardsIn(ZoneType.Hand).forEach(c -> hand.add(c.getName()));
            List<String> lib = new ArrayList<>();
            List<Card> l = new ArrayList<>(p.getCardsIn(ZoneType.Library));
            for (int i = 0; i < Math.min(4, l.size()); i++) {
                lib.add(l.get(i).getName());
            }
            b.append(" | seat ").append(seat).append(" hand ").append(hand.size()).append(' ').append(hand)
                .append(" library top ").append(lib);
        }
        return b.toString();
    }

    private void deal(Game source, GameCopier copier, SplittableRandom rng) {
"""),
("""        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
""", """        public void delegated(DecisionRequest request, List<Integer> chosen, String engineDecision, boolean substituted) {
            if (magicdosa.agent.SimTrace.ON) {
                magicdosa.agent.SimTrace.add("    forge-ai answered seat " + request.getSeat() + ": " + engineDecision);
            }
"""),
("""        @Override
        public DecisionResponse decide(DecisionRequest r) {
""", """        @Override
        public DecisionResponse decide(DecisionRequest r) {
            if (!magicdosa.agent.SimTrace.ON) {
                return decide0(r);
            }
            PhaseHandler ph = copyGame.getPhaseHandler();
            String head = "req seat " + r.getSeat() + " " + r.getType().name().replace("DECISION_TYPE_", "") + " turn "
                + ph.getTurn() + " " + ph.getPhase() + (askedRoot ? "" : " [root]") + (turnPlayout ? " [turn playout]" : "")
                + (combatPlayout ? " [combat playout]" : "") + (chooser.outOfTree() ? " [out of tree]" : " [tree]");
            try {
                DecisionResponse x = decide0(r);
                StringBuilder a = new StringBuilder();
                for (int i : x.getChosenList()) {
                    String c = i >= 0 && i < r.getCandidatesCount()
                        ? com.google.protobuf.TextFormat.shortDebugString(r.getCandidates(i)) : String.valueOf(i);
                    a.append(c, 0, Math.min(90, c.length())).append("; ");
                }
                magicdosa.agent.SimTrace.add(head + " -> " + (delegate ? "delegated (forge ai)" : x.getChosenCount() == 0
                    ? "done/none" : a.toString()));
                return x;
            } catch (RuntimeException e) {
                magicdosa.agent.SimTrace.add(head + " -> " + e.getClass().getSimpleName());
                throw e;
            }
        }

        private DecisionResponse decide0(DecisionRequest r) {
"""),
])

patch('agent-core/src/main/java/magicdosa/agent/model/OnnxEvaluator.java', [
("""        return new Evaluation(softmax(logits), Math.min(1, Math.max(0, value)));
""", """        if (magicdosa.agent.SimTrace.ON) {
            magicdosa.agent.SimTrace.add(String.format(java.util.Locale.ROOT,
                "eval seat %d %s, %d candidates, value %.5f, state digest %s, input digest %s", request.getSeat(),
                request.getType().name().replace("DECISION_TYPE_", ""), candidates.size(), value,
                magicdosa.agent.SimTrace.digest(e.global(), e.tokenKind(), e.tokenCard(), e.tokenKey(), e.attrToken(),
                    e.attrString(), e.attrValue(), e.relSrc(), e.relDst(), e.relKind(), e.deckCard(), e.deckCount(),
                    e.deckGroup(), e.tokenFeat()),
                magicdosa.agent.SimTrace.digest(e.global(), e.tokenKind(), e.tokenCard(), e.tokenKey(), e.attrToken(),
                    e.attrString(), e.attrValue(), e.relSrc(), e.relDst(), e.relKind(), e.deckCard(), e.deckCount(),
                    e.deckGroup(), st.tokenFeat(), st.candKind(), st.candRef0(), st.candRef1(), st.candCard(),
                    st.candKey(), st.candString(), st.candFeat(), new long[] {request.getTypeValue()})));
        }
        return new Evaluation(softmax(logits), Math.min(1, Math.max(0, value)));
"""),
])
print('patched', root)
