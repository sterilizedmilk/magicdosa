package magicdosa.adapter.forge;

import forge.game.player.Player;
import magicdosa.protocol.Versions;
import magicdosa.protocol.v1.Decider;
import magicdosa.protocol.v1.DecisionContext;
import magicdosa.protocol.v1.DecisionRecord;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.DecisionStep;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.FallbackReason;
import magicdosa.protocol.v1.BundleEnd;
import magicdosa.protocol.v1.StepBundle;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.PrivilegedRecord;
import magicdosa.protocol.v1.Rejection;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Candidate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Asking agent-core for a decision and recording the answer, for {@link ForgeGameSession}: the request (decision IDs,
 * the per-request seed, the observation), the checks an answer must pass, what is recorded when the engine applies,
 * rejects or caps an answer or Forge AI answers instead (a delegation), the hidden state recorded with each request
 * in training mode, and the end of a bundle of requests.
 */
final class DecisionExchange {
    private final ForgeGameSession session;

    DecisionExchange(ForgeGameSession session) {
        this.session = session;
    }

    /** Closes a bundle that asked at least one step. {@code completed}: it ended by its own rule (paid, done, stop). */
    void endBundle(ForgeGameSession.Bundle bundle, boolean completed) {
        if (bundle.steps == 0) {
            return;
        }
        session.log.write(LogRecord.newBuilder().setBundleEnd(BundleEnd.newBuilder().setId(bundle.id).setSteps(bundle.steps)
            .setCompleted(completed)).build());
        if (!completed) {
            session.stats.note("bundle cut short: " + bundle.id);
        }
    }
    final List<PrivilegedRecord> privileged = new ArrayList<>();
    private long decisions;

    /** Asks agent-core. The returned response, when present, satisfies the constraints. */
    ForgeGameSession.Asked ask(Player p, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context) {
        return ask(p, p, type, candidates, constraints, context, List.of());
    }

    ForgeGameSession.Asked ask(Player p, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections) {
        return ask(p, p, type, candidates, constraints, context, rejections);
    }

    /** Asks again after the engine refused earlier answers to the same decision (Q15). */
    /** {@code decider} decides for {@code acting}: itself, or a player it controls (deck item 4). */
    ForgeGameSession.Asked ask(Player decider, Player acting, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections) {
        return ask(decider, acting, type, candidates, constraints, context, rejections, null);
    }

    /** {@code bundle}: this request is the next step of a step bundle (Q18), or null. */
    ForgeGameSession.Asked ask(Player decider, Player acting, DecisionType type, List<Candidate> candidates, SelectionConstraints constraints,
              DecisionContext context, List<Rejection> rejections, ForgeGameSession.Bundle bundle) {
        if (forgeAiDepth > 0) {
            // a decision Forge AI asks itself while it computes a delegated answer (PlayerControllerAi calls its own
            // controller methods): part of that answer, Forge AI's too; no request, nothing recorded
            return new ForgeGameSession.Asked(DecisionRequest.newBuilder().setGameId(session.gameId).setType(type).addAllCandidates(candidates)
                .setConstraints(constraints).build(), null, null, true);
        }
        Player p = decider;
        session.zoneSync.syncZones();
        if (session.zoneSync.snapshotTurn < 0) {
            session.zoneSync.snapshot();
        }
        int seat = session.seat(p);
        long decisionId = ++decisions;
        DecisionRequest.Builder requestBuilder = DecisionRequest.newBuilder()
            .setProtocolVersion(Versions.PROTOCOL).setGameId(session.gameId).setDecisionId(decisionId).setSeat(seat)
            .setAppliedSeq(session.stream.seq.get(seat)).setSeed(ForgeGameSession.requestSeed(session.sessionSeed, decisionId)).setType(type)
            .addAllCandidates(withoutCardNumbers(candidates)).setConstraints(constraints)
            .setContext(context == null ? DecisionContext.getDefaultInstance()
                : context.toBuilder().setEnginePrompt(ForgeGameSession.withoutCardNumbers(context.getEnginePrompt())).build())
            .addAllRejections(rejections);
        if (!session.isQuiet()) {
            requestBuilder.setObservation(session.observation(seat));
        } else {
            session.zoneSync.withinLibrary.clear(); // kept for the observation only
        }
        if (acting != decider) {
            requestBuilder.setActingSeat(session.seat(acting));
        }
        if (bundle != null) {
            if (bundle.steps == 0) {
                bundle.id = decisionId;
            }
            requestBuilder.setBundle(StepBundle.newBuilder().setId(bundle.id).setStep(++bundle.steps));
        }
        DecisionRequest request = requestBuilder.build();
        if (!session.isQuiet() && !session.copyOnly) {
            recordPrivileged(decisionId, seat);
        }
        if (type == DecisionType.DECISION_TYPE_PRIORITY) {
            session.stats.priorityAsks++;
            if (candidates.stream().anyMatch(c -> !c.hasPass() && !(c.hasActivateAbility() && c.getActivateAbility().getManaAbility()))) {
                session.stats.priorityAsksWithAction++;
            }
        }
        DecisionResponse response;
        long waitStart = System.nanoTime(); // measurement only (throughput report), never part of a decision
        try {
            response = session.client.decide(request);
            session.stats.decideNanos += System.nanoTime() - waitStart;
        } catch (Exception e) {
            if (session.client instanceof DelegatingClient) {
                // an in-process client (the shadow, a search copy) has no stream to lose: its failure is a bug of
                // agent-core and must not turn into Forge AI's answer in a session whose log nobody reads (2026-11-29:
                // a pregame answer refused by the search let the shadow's Forge AI bottom other cards than the real
                // game). It goes up: the shadow records an error, a search copy a failed simulation.
                session.stats.inProcessFailures++;
                if (e instanceof RuntimeException r) {
                    throw r;
                }
                throw new IllegalStateException(type + ": the in-process client failed", e);
            }
            if (e instanceof AgentUnavailableException gone) {
                throw gone; // no answer will ever come: the game is aborted, never finished by Forge AI
            }
            return new ForgeGameSession.Asked(request, null, FallbackReason.FALLBACK_REASON_COMMUNICATION_ERROR);
        }
        if (session.client instanceof DelegatingClient d && d.delegateLast()) {
            return new ForgeGameSession.Asked(request, null, null, true);
        }
        if (!valid(request, response)) {
            if (session.client instanceof DelegatingClient) {
                session.stats.inProcessFailures++;
                throw new IllegalStateException(type + ": the in-process client's answer " + response.getChosenList()
                    + " breaks the request's constraints " + com.google.protobuf.TextFormat.shortDebugString(
                        request.getConstraints()) + " (" + request.getCandidatesCount() + " candidates)");
            }
            return new ForgeGameSession.Asked(request, response, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
        }
        return new ForgeGameSession.Asked(request, response, null);
    }

    static boolean valid(DecisionRequest req, DecisionResponse resp) {
        if (resp == null || resp.getDecisionId() != req.getDecisionId()) {
            return false;
        }
        Set<Integer> seen = new HashSet<>();
        for (int i : resp.getChosenList()) {
            if (i < 0 || i >= req.getCandidatesCount() || !seen.add(i)) {
                return false;
            }
        }
        int n = resp.getChosenCount();
        SelectionConstraints c = req.getConstraints();
        // a payment step may stop (min 0: no answer is "done"); a single pick from the pool must name one
        boolean mayStop = req.getType() == DecisionType.DECISION_TYPE_MANA_PAYMENT && c.getMin() == 0;
        if (!mayStop && (n < c.getMin() || n > c.getMax())) {
            return false;
        }
        for (DecisionStep s : resp.getStepsList()) {
            if (s.getDecider() == Decider.DECIDER_UNINTENDED_FALLBACK) {
                return false;
            }
        }
        return true;
    }

    /** Logs what happened for a decision that was asked. */
    /** Logs an answer the engine refused (Q15); the decision is asked again. Not a fallback. */
    void recordRejected(ForgeGameSession.Asked asked, String engineDecision, String reason, DecisionStats.RejectionKind kind) {
        session.stats.rejected(engineDecision, asked.request().getType(), kind);
        session.log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder().setRequest(asked.request())
            .setResponse(asked.response()).setDecider(Decider.DECIDER_MODEL).setEngineDecision(engineDecision)
            .setRejection(kind + ": " + reason)).build());
    }

    /** The seat chose an action past the repeat cap: it passes instead, recorded as a safety cap (not a fallback). */
    void recordSafetyCap(ForgeGameSession.Asked asked, String engineDecision, Candidate chosen) {
        safetyCap(engineDecision + ": " + chosen.getActionCase());
        session.log.write(LogRecord.newBuilder().setDecision(DecisionRecord.newBuilder().setRequest(asked.request())
            .setResponse(asked.response()).setDecider(Decider.DECIDER_MODEL).addApplied(0)
            .setEngineDecision("safety_cap:" + engineDecision)).build());
    }

    void safetyCap(String what) {
        session.stats.safetyCaps++;
        session.stats.note("safety cap: " + what);
    }

    /**
     * A delegated decision (see {@link DelegatingClient}): {@code forgeAi} gives Forge AI's answer as candidate indices
     * of the request. The result is an answer like agent-core's, its step marked as an intended delegation, so the
     * caller goes on as usual (and logs it as a delegation); an answer that maps to no candidate (or breaks the
     * constraints) becomes an unintended fallback, counted by decision type. Not delegated: {@code asked} unchanged.
     */
    private Map<Player, List<forge.game.mana.Mana>> pools() {
        Map<Player, List<forge.game.mana.Mana>> out = new HashMap<>();
        for (Player p : session.game.getRegisteredPlayers()) {
            List<forge.game.mana.Mana> pool = new ArrayList<>();
            p.getManaPool().forEach(pool::add);
            out.put(p, pool);
        }
        return out;
    }

    /**
     * Forge AI weighing its answer pays costs on trial: it spends pool mana and puts it back, at the end of the pool.
     * A pool's order is public and Forge pays from it in order, so a pool Forge AI went through would later spend
     * other mana than the same pool of a seat that did not ask Forge AI (the real game, whose answers come from the
     * shadow). The pools go back to their order (only when they hold the same mana; no events).
     */
    private static void restorePoolOrders(Map<Player, List<forge.game.mana.Mana>> before) {
        before.forEach((p, order) -> {
            List<forge.game.mana.Mana> now = new ArrayList<>();
            p.getManaPool().forEach(now::add);
            if (now.size() != order.size()) {
                return;
            }
            java.util.Set<forge.game.mana.Mana> a = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            a.addAll(now);
            boolean same = true;
            for (int i = 0; i < order.size(); i++) {
                if (!a.contains(order.get(i))) {
                    return;
                }
                same &= order.get(i) == now.get(i);
            }
            if (same) {
                return;
            }
            for (forge.game.mana.Mana m : now) {
                p.getManaPool().removeManaNoEvent(m);
            }
            for (forge.game.mana.Mana m : order) {
                p.getManaPool().addManaNoEvent(m);
            }
        });
    }

    ForgeGameSession.Asked resolveDelegation(ForgeGameSession.Asked asked, java.util.function.Supplier<List<Integer>> forgeAi, String engineDecision) {
        if (!asked.delegate()) {
            return asked;
        }
        DecisionRequest req = asked.request();
        boolean nested = forgeAiDepth > 0;
        if (!nested) {
            delegationDetail = null;
            substitution = null;
        }
        List<Integer> chosen = null;
        java.util.function.UnaryOperator<DecisionResponse> annotate = forgeAi == null ? null
            : ((DelegatingClient) session.client).beforeDelegation(session, session.game, req);
        if (forgeAi != null) {
            forgeAiDepth++;
            Map<Player, List<forge.game.mana.Mana>> pools = nested ? null : pools();
            try {
                chosen = forgeAi.get();
            } catch (RuntimeException e) {
                session.stats.note("Forge AI's answer failed (" + engineDecision + "): " + e);
            } finally {
                forgeAiDepth--;
                if (pools != null) {
                    restorePoolOrders(pools);
                }
            }
        }
        boolean substituted = !nested && substitution != null;
        DecisionResponse resp = chosen == null ? null : DecisionResponse.newBuilder().setGameId(req.getGameId())
            .setDecisionId(req.getDecisionId()).addAllChosen(chosen)
            .addSteps(DecisionStep.newBuilder().setDecider(Decider.DECIDER_INTENDED_DELEGATION).setSubstituted(substituted))
            .build();
        if (resp != null && annotate != null) {
            resp = annotate.apply(resp);
        }
        if (nested) {
            return resp == null || !valid(req, resp) ? new ForgeGameSession.Asked(req, null, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION)
                : new ForgeGameSession.Asked(req, resp, null);
        }
        DelegatingClient d = (DelegatingClient) session.client;
        if (resp == null || !valid(req, resp)) {
            session.stats.note("Forge AI's answer matched no candidate: " + req.getType() + " " + engineDecision);
            d.unmapped(req, delegationDetail == null ? engineDecision : engineDecision + ": " + delegationDetail);
            return new ForgeGameSession.Asked(req, null, FallbackReason.FALLBACK_REASON_ILLEGAL_ACTION);
        }
        d.delegated(req, chosen, engineDecision, substituted);
        return new ForgeGameSession.Asked(req, resp, null);
    }

    /** Why the delegated answer being computed is not Forge AI's own (null: it is); see {@link #substituted}. */
    private String substitution;

    /**
     * The delegated answer being computed stands in for Forge AI's own, which matched no candidate (its action is not
     * offered: it passes instead). Marked on the answer (DecisionStep.substituted) and counted (audit 2026-11-29, S4).
     */
    void substituted(String why) {
        if (forgeAiDepth <= 1) {
            substitution = why;
        }
    }

    /** What Forge AI answered, for the report of an answer that maps to no candidate. */
    private String delegationDetail;

    void delegationDetail(String detail) {
        if (forgeAiDepth <= 1) {
            delegationDetail = detail;
        }
    }

    /** Depth of Forge AI computing a delegated answer (decisions asked inside it are part of it). */
    private int forgeAiDepth;

    void record(ForgeGameSession.Asked asked, List<Integer> applied, String engineDecision, boolean fellBack, FallbackReason reason) {
        if (asked.request().getDecisionId() == 0) {
            return; // asked by Forge AI inside a delegated answer: not a decision of its own
        }
        DecisionRecord.Builder r = DecisionRecord.newBuilder().setRequest(asked.request()).setEngineDecision(engineDecision)
            .addAllApplied(applied);
        if (asked.response() != null) {
            r.setResponse(asked.response());
        }
        if (fellBack) {
            r.setDecider(Decider.DECIDER_UNINTENDED_FALLBACK).setFallbackReason(reason);
            session.stats.fallback(engineDecision + ": " + reason);
        } else if (asked.response() != null && asked.response().getStepsCount() > 0
                && asked.response().getSteps(0).getDecider() == Decider.DECIDER_INTENDED_DELEGATION) {
            // agent-core answered with the shadow game's Forge AI (design: 의도된 위임)
            r.setDecider(Decider.DECIDER_INTENDED_DELEGATION);
            session.stats.delegated(engineDecision + (asked.response().getSteps(0).getSubstituted()
                ? "(shadow Forge AI, substituted)" : "(shadow Forge AI)"), asked.request().getType());
        } else {
            r.setDecider(Decider.DECIDER_MODEL);
            session.stats.decided(asked.request().getType());
        }
        session.log.write(LogRecord.newBuilder().setDecision(r).build());
    }

    void recordPrivileged(long decisionId) {
        for (int seat : session.agentSeats) {
            recordPrivileged(decisionId, seat);
        }
    }

    void recordPrivileged(long decisionId, int seat) {
        PrivilegedRecord r = PrivilegedRecord.newBuilder().setSeq(session.stream.seq.get(seat)).setSeat(seat).setDecisionId(decisionId)
            .setPrivileged(session.observations.privileged(seat)).build();
        session.log.write(LogRecord.newBuilder().setPrivileged(r).build());
        if (session.mode == Mode.MODE_TRAINING) {
            privileged.add(r);
        }
    }

    private static List<Candidate> withoutCardNumbers(List<Candidate> candidates) {
        List<Candidate> out = new ArrayList<>(candidates.size());
        for (Candidate c : candidates) {
            if (c.hasOption() && c.getOption().getLabel().indexOf('(') >= 0) {
                c = c.toBuilder().setOption(c.getOption().toBuilder().setLabel(ForgeGameSession.withoutCardNumbers(c.getOption().getLabel()))).build();
            }
            out.add(c);
        }
        return out;
    }
}
