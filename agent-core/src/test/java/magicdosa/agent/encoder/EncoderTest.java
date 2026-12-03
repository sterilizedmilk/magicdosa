package magicdosa.agent.encoder;

import magicdosa.protocol.v1.Candidate;
import magicdosa.protocol.v1.CardCount;
import magicdosa.protocol.v1.CombatOutlook;
import magicdosa.protocol.v1.CombatSummary;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionType;
import magicdosa.protocol.v1.GameGlobal;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.LibraryPosition;
import magicdosa.protocol.v1.MatchContext;
import magicdosa.protocol.v1.MatchPlayer;
import magicdosa.protocol.v1.Observation;
import magicdosa.protocol.v1.PlayerState;
import magicdosa.protocol.v1.SelectionConstraints;
import magicdosa.protocol.v1.Zone;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E3: unknown library cards are not tokens; the remaining compositions and known library positions are encoded. */
class EncoderTest {
    private static Vocab vocab() throws Exception {
        String v = "#version 1\ncard\tbolt\ncard\tmountain\ncard\tpush\n";
        return Vocab.read(new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8)));
    }

    private static CardCount count(String oracle, int n) {
        return CardCount.newBuilder().setOracleId(oracle).setCount(n).build();
    }

    /** Me (seat 0): 4 bolt + 2 mountain; one bolt in hand, one bolt scried to the top, one mountain unknown in library. */
    private static DecisionRequest request(int gameNumber) {
        Observation o = Observation.newBuilder().setViewerSeat(0)
            .setMatch(MatchContext.newBuilder().setGameNumber(gameNumber)
                .addPlayers(MatchPlayer.newBuilder().setSeat(0).addCurrentDeck(count("bolt", 4)).addCurrentDeck(count("mountain", 2)))
                .addPlayers(MatchPlayer.newBuilder().setSeat(1).addMain(count("push", 3))))
            .setGame(GameGlobal.newBuilder().setTurn(3).setActiveSeat(0).setPrioritySeat(0))
            .addPlayers(PlayerState.newBuilder().setSeat(0).setLife(20).setLandsPlayedThisTurn(1).setMaxLandPlaysThisTurn(2)
                .setCardsDrawnThisTurn(3).setPermanentLeftBattlefieldThisTurn(true))
            .addPlayers(PlayerState.newBuilder().setSeat(1).setLife(18))
            .addObjects(GameObject.newBuilder().setId(10).setZone(Zone.ZONE_HAND).setOracleId("bolt").setFace(1))
            .addObjects(GameObject.newBuilder().setId(11).setZone(Zone.ZONE_LIBRARY).setOracleId("bolt").setFace(1)
                .setLibraryPosition(LibraryPosition.newBuilder().setFromTop(0)))
            .addObjects(GameObject.newBuilder().setId(12).setZone(Zone.ZONE_LIBRARY))   // unknown
            .addObjects(GameObject.newBuilder().setId(20).setZone(Zone.ZONE_BATTLEFIELD).setOwnerSeat(1).setControllerSeat(1)
                .setOracleId("push").setEnteredTurn(1).setControlledSinceTurn(3)
                .setEnteredStep(magicdosa.protocol.v1.Step.STEP_MAIN1)
                .addChosen(magicdosa.protocol.v1.ChosenValue.newBuilder().setOracleId("bolt")))
            .build();
        return DecisionRequest.newBuilder().setSeat(0).setType(DecisionType.DECISION_TYPE_PRIORITY).setObservation(o)
            .addCandidates(Candidate.newBuilder().setCardId(10))
            .setConstraints(SelectionConstraints.newBuilder().setMin(1).setMax(1)).build();
    }

    /** Encoder 10: the derived inputs' columns (library, reach, the opponent's known card, a target outcome). */
    @Test
    void encoderTenColumns() throws Exception {
        Vocab v = vocab7();
        DecisionRequest.Builder b = request(1).toBuilder().clearCandidates()
            .addCandidates(Candidate.newBuilder().setTarget(entity(20)))
            .addCandidateOutlooks(magicdosa.protocol.v1.CandidateOutlook.newBuilder().setIndex(0)
                .setTarget(magicdosa.protocol.v1.TargetOutcome.newBuilder().setKnown(true).setRemoved(true).setDamage(3)));
        b.getObservationBuilder()
            .addObjects(GameObject.newBuilder().setId(30).setZone(Zone.ZONE_HAND).setOwnerSeat(1).setControllerSeat(1)
                .setOracleId("push"))
            .setDerivedInputs(magicdosa.protocol.v1.DerivedInputs.newBuilder()
                .setMyLibrary(magicdosa.protocol.v1.LibrarySummary.newBuilder().setCards(30).setLands(12).setNonlands(18)
                    .setLandNext(0.4f))
                .addOpponentCastable(magicdosa.protocol.v1.OpponentCastable.newBuilder().setId(30).setCastable(true))
                .setMyReach(magicdosa.protocol.v1.DamageReach.newBuilder().setCombatMin(4).setCombatMax(9).setBurn(6)
                    .setTotalMin(10).setTotalMax(15).setLethalPossible(true).setDefenderLife(15))
                .setOpponentReach(magicdosa.protocol.v1.DamageReach.newBuilder().setBurn(3).setTotalMin(3).setTotalMax(3)
                    .setDefenderLife(20).setApproximate(true)));
        Encoder.Encoded e = new Encoder(v).encode(b.build());
        float[] g = e.global();
        assertEquals(1f, g[Encoder.globalColumn("e10_lib_known")]);
        assertEquals(12 / 60f, g[Encoder.globalColumn("e10_lib_lands")], 1e-6f);
        assertEquals(0.4f, g[Encoder.globalColumn("e10_land_next")], 1e-6f);
        assertEquals(10 / 20f, g[Encoder.globalColumn("e10_my_reach_total_min")], 1e-6f);
        assertEquals(15 / 20f, g[Encoder.globalColumn("e10_my_reach_total_max")], 1e-6f);
        assertEquals(0f, g[Encoder.globalColumn("e10_my_reach_lethal_confirmed")]);
        assertEquals(1f, g[Encoder.globalColumn("e10_my_reach_lethal_possible")]);
        assertEquals(1f, g[Encoder.globalColumn("e10_opp_reach_approx")]);
        int card = e.tokenOfEntity().get(30L);
        assertEquals(1f, tf(e, card, "e10_castable_known"));
        assertEquals(1f, tf(e, card, "e10_castable"));
        assertEquals(0f, tf(e, e.tokenOfEntity().get(20L), "e10_castable_known"));
        assertEquals(1f, e.candFeat()[Encoder.candidateColumn("e10_tgt_removed")]);
        assertEquals(0.3f, e.candFeat()[Encoder.candidateColumn("e10_tgt_damage")], 1e-6f);
        for (String n : Encoder.GLOBAL) {
            if (n.startsWith("e10_")) {
                assertEquals(0f, new Encoder(v).encode(request(1)).global()[Encoder.globalColumn(n)], n);
            }
        }
    }

    /** Encoder 11: an unless cost's non-mana parts on the context token (protocol 33, "payUnlessCost"). */
    @Test
    void encoderElevenUnlessCostColumns() throws Exception {
        Vocab v = vocab7();
        DecisionRequest.Builder b = request(1).toBuilder();
        b.getContextBuilder().setSourceId(20)
            .addUnlessCost(magicdosa.protocol.v1.UnlessCostPart.newBuilder().setKind("pay_life").setAmount(2))
            .addUnlessCost(magicdosa.protocol.v1.UnlessCostPart.newBuilder().setKind("discard").setAmount(1))
            .addUnlessCost(magicdosa.protocol.v1.UnlessCostPart.newBuilder().setKind("behold").setAmount(1));
        Encoder.Encoded e = new Encoder(v).encode(b.build());
        int ctx = -1;
        for (int i = 0; i < e.tokenKind().length; i++) {
            if (e.tokenKind()[i] == Encoder.CONTEXT) {
                ctx = i;
            }
        }
        assertTrue(ctx >= 0, "no context token");
        assertEquals(0.2f, tf(e, ctx, "unless_life"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "unless_discard"), 1e-6f);
        assertEquals(0f, tf(e, ctx, "unless_sacrifice"));
        assertEquals(0.1f, tf(e, ctx, "unless_other"), 1e-6f);
    }

    private static Map<Integer, Integer> group(Encoder.Encoded e, Vocab v, int group, String card) {
        Map<Integer, Integer> out = new HashMap<>();
        for (int i = 0; i < e.deckGroup().length; i++) {
            if (e.deckGroup()[i] == group) {
                out.put(e.deckCard()[i], e.deckCount()[i]);
            }
        }
        return out;
    }

    private static float tf(Encoder.Encoded e, int token, String column) {
        return e.tokenFeat()[token * Encoder.TOKEN.size() + Encoder.tokenColumn(column)];
    }

    private static Vocab vocab7() throws Exception {
        String v = "#version 4\ncard\tbolt\ncard\tmountain\ncard\tpush\nability\tp:push:1:1\nability\tp:maker:1:1\n"
            + "string\tkeyword:flying\nstring\ttype:Creature\nstring\tcounter:+1/+1\n";
        return Vocab.read(new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8)));
    }

    private static magicdosa.protocol.v1.ObjectRef entity(long id) {
        return magicdosa.protocol.v1.ObjectRef.newBuilder().setEntityId(id).build();
    }

    /**
     * Encoder 7: a spell being cast (its card on the stack, not a stack item yet) is the context token: card, cast key,
     * X, modes, remaining and paid mana, a SOURCE-less TARGETS relation to its chosen target. Without a context, no
     * such token.
     */
    @Test
    void contextToken() throws Exception {
        Vocab v = vocab7();
        Encoder enc = new Encoder(v);
        Encoder.Encoded none = enc.encode(request(1));
        for (int k : none.tokenKind()) {
            assertFalse(k == Encoder.CONTEXT);
        }
        DecisionRequest.Builder b = request(1).toBuilder().setType(DecisionType.DECISION_TYPE_MANA_PAYMENT);
        b.getObservationBuilder().addObjects(GameObject.newBuilder().setId(30).setZone(Zone.ZONE_STACK).setOracleId("bolt"));
        b.setContext(magicdosa.protocol.v1.DecisionContext.newBuilder().setSourceId(30)
            .setSpell(magicdosa.protocol.v1.SpellKey.newBuilder().setCard(magicdosa.protocol.v1.CardFaceKey.newBuilder()
                .setOracleId("bolt").setFace(1)))
            .addTargets(entity(20)).addModes(1).addModes(9).setX(2).setManaCost("{X}{2}{R}{W/U}{B/P}")
            .addPaid(magicdosa.protocol.v1.ManaUnit.newBuilder().setColor("R").setAmount(1)));
        Encoder.Encoded e = enc.encode(b.build());
        assertFalse(e.tokenOfEntity().containsKey(30L), "the card on the stack is not an object token");
        int ctx = -1;
        for (int i = 0; i < e.tokenKind().length; i++) {
            if (e.tokenKind()[i] == Encoder.CONTEXT) {
                ctx = i;
            }
        }
        assertTrue(ctx >= 0);
        assertEquals(v.card("bolt"), e.tokenCard()[ctx]);
        assertEquals(0.2f, tf(e, ctx, "x"), 1e-6f);
        assertEquals(1f, tf(e, ctx, "mode_1"));
        assertEquals(1f, tf(e, ctx, "mode_7"), "mode 9 goes to the last column");
        assertEquals(0f, tf(e, ctx, "mode_0"));
        assertEquals(1f, tf(e, ctx, "cost_known"));
        assertEquals(0.2f, tf(e, ctx, "cost_generic"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "cost_r"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "cost_x"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "cost_hybrid"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "cost_phyrexian"), 1e-6f);
        assertEquals(0.5f, tf(e, ctx, "cost_total"), 1e-6f);
        assertEquals(0.1f, tf(e, ctx, "paid_r"), 1e-6f);
        boolean targets = false;
        for (int i = 0; i < e.relKind().length; i++) {
            if (e.relSrc()[i] == ctx && e.relKind()[i] == Encoder.TARGETS) {
                targets = e.relDst()[i] == e.tokenOfEntity().get(20L);
            }
        }
        assertTrue(targets);
    }

    /** Encoder 7: damage assignment marks the recipient, each lethal amount and the engine's default on their tokens. */
    @Test
    void damageAssignment() throws Exception {
        Vocab v = vocab7();
        DecisionRequest.Builder b = request(1).toBuilder().setType(DecisionType.DECISION_TYPE_DAMAGE_ASSIGNMENT);
        b.getObservationBuilder().addObjects(GameObject.newBuilder().setId(40).setZone(Zone.ZONE_BATTLEFIELD)
            .setOracleId("bolt"));
        b.setContext(magicdosa.protocol.v1.DecisionContext.newBuilder().setSourceId(40)
            .setDamage(magicdosa.protocol.v1.DamageAssignment.newBuilder().setRecipient(entity(20)).setTotal(6)
                .setRemaining(4).setTrample(true)
                .addLethal(magicdosa.protocol.v1.DamageShare.newBuilder().setTo(entity(20)).setAmount(3))
                .addEngineDefault(magicdosa.protocol.v1.DamageShare.newBuilder().setTo(entity(20)).setAmount(3))
                .addEngineDefault(magicdosa.protocol.v1.DamageShare.newBuilder()
                    .setTo(magicdosa.protocol.v1.ObjectRef.newBuilder().setPlayerSeat(1)).setAmount(3))));
        Encoder.Encoded e = new Encoder(v).encode(b.build());
        int blocker = e.tokenOfEntity().get(20L);
        int player = e.tokenOfPlayer().get(1);
        assertEquals(1f, tf(e, blocker, "dmg_recipient"));
        assertEquals(0.3f, tf(e, blocker, "dmg_lethal"), 1e-6f);
        assertEquals(0.3f, tf(e, blocker, "dmg_default"), 1e-6f);
        assertEquals(0.3f, tf(e, player, "dmg_default"), 1e-6f);
        int ctx = e.tokenKind().length - 1;
        assertEquals(Encoder.CONTEXT, e.tokenKind()[ctx]);
        assertEquals(0.6f, tf(e, ctx, "dmg_total"), 1e-6f);
        assertEquals(0.4f, tf(e, ctx, "dmg_remaining"), 1e-6f);
        assertEquals(1f, tf(e, ctx, "dmg_trample"));
        boolean source = false;
        for (int i = 0; i < e.relKind().length; i++) {
            source |= e.relSrc()[i] == ctx && e.relKind()[i] == Encoder.SOURCE && e.relDst()[i] == e.tokenOfEntity().get(40L);
        }
        assertTrue(source);
    }

    /**
     * Encoder 7: current keywords, types and counters are attributes (vocabulary string, value) of their token;
     * colours are columns; a token without a Scryfall card is keyed by its maker's ability, not a hidden card;
     * potential casts and stack modes are flagged; available mana fills its global columns.
     */
    @Test
    void attributesManaAndFlags() throws Exception {
        Vocab v = vocab7();
        DecisionRequest.Builder b = request(1).toBuilder();
        b.getObservationBuilder()
            .addObjects(GameObject.newBuilder().setId(50).setZone(Zone.ZONE_BATTLEFIELD).setOracleId("push")
                .addCounters(magicdosa.protocol.v1.Counter.newBuilder().setKind("+1/+1").setCount(2))
                .setCharacteristics(magicdosa.protocol.v1.Characteristics.newBuilder().addTypes("Creature")
                    .addColors("U").addKeywords(magicdosa.protocol.v1.KeywordAbility.newBuilder().setName("flying"))))
            .addObjects(GameObject.newBuilder().setId(51).setZone(Zone.ZONE_BATTLEFIELD).setToken(true)
                .setTokenFallback(magicdosa.protocol.v1.TokenFallbackKey.newBuilder().setOrdinal(2)
                    .setCreatedBy(magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(
                        magicdosa.protocol.v1.PrintedAbility.newBuilder().setOracleId("maker").setFace(1).setIndex(1)))))
            .addPotentialCasts(magicdosa.protocol.v1.PotentialCast.newBuilder().setSourceId(10)
                .setSpell(magicdosa.protocol.v1.SpellKey.newBuilder().setCard(magicdosa.protocol.v1.CardFaceKey.newBuilder()
                    .setOracleId("bolt").setFace(1))))
            .addStack(magicdosa.protocol.v1.StackItem.newBuilder().setId(60).setSourceId(60).addModes(0).addModes(2))
            .setAvailableMana(magicdosa.protocol.v1.AvailableMana.newBuilder().setTotal(3).setApproximate(true)
                .addColorSets(magicdosa.protocol.v1.ColorSetMana.newBuilder().setColors("UR").setAmount(2)));
        Encoder.Encoded e = new Encoder(v).encode(b.build());
        int creature = e.tokenOfEntity().get(50L);
        Map<Integer, Float> attrs = new HashMap<>();
        for (int i = 0; i < e.attrToken().length; i++) {
            if (e.attrToken()[i] == creature) {
                attrs.put(e.attrString()[i], e.attrValue()[i]);
            }
        }
        assertEquals(Map.of(v.of(Vocab.Kind.STRING, "keyword:flying"), 1f, v.of(Vocab.Kind.STRING, "type:Creature"), 1f,
            v.of(Vocab.Kind.STRING, "counter:+1/+1"), 0.2f), attrs);
        assertEquals(1f, tf(e, creature, "chars_known"));
        assertEquals(1f, tf(e, creature, "color_u"));
        assertEquals(0f, tf(e, creature, "colorless"));
        int token = e.tokenOfEntity().get(51L);
        assertEquals(Vocab.PAD, e.tokenCard()[token], "not a hidden card");
        assertEquals(v.ability(magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(
            magicdosa.protocol.v1.PrintedAbility.newBuilder().setOracleId("maker").setFace(1).setIndex(1)).build()),
            e.tokenKey()[token]);
        assertEquals(1f, tf(e, token, "token_fallback"));
        assertEquals(0.4f, tf(e, token, "token_ordinal"), 1e-6f);
        assertEquals(1f, tf(e, e.tokenOfEntity().get(10L), "potential_cast"));
        int potential = -1;
        for (int i = 0; i < e.tokenKind().length; i++) {
            if (e.tokenKind()[i] == Encoder.POTENTIAL) {
                potential = i;
            }
        }
        assertEquals(v.card("bolt"), e.tokenCard()[potential], "which spell it is");
        boolean fromSource = false;
        for (int i = 0; i < e.relKind().length; i++) {
            fromSource |= e.relSrc()[i] == potential && e.relKind()[i] == Encoder.SOURCE
                && e.relDst()[i] == e.tokenOfEntity().get(10L);
        }
        assertTrue(fromSource);
        int stack = e.tokenOfEntity().get(60L);
        assertEquals(1f, tf(e, stack, "mode_0"));
        assertEquals(0f, tf(e, stack, "mode_1"));
        assertEquals(1f, tf(e, stack, "mode_2"));
        float[] g = e.global();
        assertEquals(1f, g[Encoder.globalColumn("mana_known")]);
        assertEquals(0.3f, g[Encoder.globalColumn("mana_total")], 1e-6f);
        assertEquals(1f, g[Encoder.globalColumn("mana_approx")]);
        assertEquals(0.2f, g[Encoder.globalColumn("mana_ur")], 1e-6f);
        assertEquals(0f, g[Encoder.globalColumn("mana_u")]);
        assertEquals(0, v.oovCount(), "every looked-up string is in the vocabulary");
    }

    /**
     * Encoder 7 candidates: a trigger to order points at its source's token with its ability key (protocol 25); a mana
     * source carries the mana it makes and how many identical sources it stands for.
     */
    @Test
    void triggerAndManaSourceCandidates() throws Exception {
        Vocab v = vocab7();
        magicdosa.protocol.v1.AbilityKey key = magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(
            magicdosa.protocol.v1.PrintedAbility.newBuilder().setOracleId("push").setFace(1).setIndex(1)).build();
        DecisionRequest q = request(1).toBuilder().clearCandidates()
            .addCandidates(Candidate.newBuilder().setTriggeredAbilityId(99).setTriggerSource(
                magicdosa.protocol.v1.TriggerSource.newBuilder().setSourceId(20).setAbility(key)))
            .addCandidates(Candidate.newBuilder().setManaSource(magicdosa.protocol.v1.ManaSourceCandidate.newBuilder()
                .addSourceIds(20).addSourceIds(21)
                .addProduced(magicdosa.protocol.v1.ManaUnit.newBuilder().setColor("R").setAmount(1))))
            .build();
        Encoder.Encoded e = new Encoder(v).encode(q);
        assertEquals(e.tokenOfEntity().get(20L), e.candRef0()[0]);
        assertEquals(v.ability(key), e.candKey()[0]);
        int cw = Encoder.CANDIDATE.size();
        assertEquals(0.1f, e.candFeat()[cw + Encoder.candidateColumn("pool_r")], 1e-6f);
        assertEquals(0.1f, e.candFeat()[cw + Encoder.candidateColumn("pool_amount")], 1e-6f);
        assertEquals(0.2f, e.candFeat()[cw + Encoder.candidateColumn("source_count")], 1e-6f);
    }

    /**
     * Protocol 25 options (audit B4): an option naming an ability points at its source with the key; colours and counter
     * kinds are typed; an announced number says whether it is X (context choice_kind). Library places count from 1, so
     * the top and bottom cards differ (audit logs 4).
     */
    @Test
    void typedOptionsAndLibraryPlaces() throws Exception {
        Vocab v = vocab7();
        magicdosa.protocol.v1.AbilityKey key = magicdosa.protocol.v1.AbilityKey.newBuilder().setPrinted(
            magicdosa.protocol.v1.PrintedAbility.newBuilder().setOracleId("push").setFace(1).setIndex(1)).build();
        DecisionRequest.Builder b = request(1).toBuilder().clearCandidates().setType(DecisionType.DECISION_TYPE_CHOOSE_OPTION)
            .addCandidates(Candidate.newBuilder().setOption(magicdosa.protocol.v1.OptionCandidate.newBuilder().setIndex(0)
                .setSourceId(20).setAbility(key)))
            .addCandidates(Candidate.newBuilder().setOption(magicdosa.protocol.v1.OptionCandidate.newBuilder().setIndex(1)
                .addMana(magicdosa.protocol.v1.ManaUnit.newBuilder().setColor("U").setAmount(2))))
            .addCandidates(Candidate.newBuilder().setOption(magicdosa.protocol.v1.OptionCandidate.newBuilder().setIndex(2)
                .setCounterKind("+1/+1")))
            .setContext(magicdosa.protocol.v1.DecisionContext.newBuilder().setSourceId(20).setChoiceKind("exiled"));
        b.getObservationBuilder().addObjects(GameObject.newBuilder().setId(13).setZone(Zone.ZONE_LIBRARY).setOracleId("bolt")
            .setLibraryPosition(LibraryPosition.newBuilder().setFromBottom(0)));
        Encoder.Encoded e = new Encoder(v).encode(b.build());
        int cw = Encoder.CANDIDATE.size();
        assertEquals(e.tokenOfEntity().get(20L), e.candRef0()[0]);
        assertEquals(v.ability(key), e.candKey()[0]);
        assertEquals(0.2f, e.candFeat()[cw + Encoder.candidateColumn("pool_u")], 1e-6f);
        assertEquals(v.of(Vocab.Kind.STRING, "counter:+1/+1"), e.candString()[2]);
        int ctx = e.tokenKind().length - 1;
        assertEquals(Encoder.CONTEXT, e.tokenKind()[ctx]);
        assertEquals(1f, tf(e, ctx, "ctx_choice_other"));
        assertEquals(0f, tf(e, ctx, "ctx_choice_x"));
        int top = e.tokenOfEntity().get(11L), bottom = e.tokenOfEntity().get(13L);
        assertEquals(1 / 60f, tf(e, top, "lib_from_top"), 1e-6f);
        assertEquals(0f, tf(e, top, "lib_from_bottom"));
        assertEquals(1 / 60f, tf(e, bottom, "lib_from_bottom"), 1e-6f);
        assertEquals(0f, tf(e, bottom, "lib_from_top"));
    }

    @Test
    void unknownLibraryCardsAreNotTokens() throws Exception {
        Vocab v = vocab();
        Encoder.Encoded e = new Encoder(v).encode(request(1));
        assertFalse(e.tokenOfEntity().containsKey(12L));
        assertTrue(e.tokenOfEntity().containsKey(11L));
        int known = e.tokenOfEntity().get(11L);
        int width = Encoder.TOKEN.size();
        assertEquals(1f, e.tokenFeat()[known * width + Encoder.tokenColumn("lib_known")]);
        assertEquals(1 / 60f, e.tokenFeat()[known * width + Encoder.tokenColumn("lib_from_top")], 1e-6f); // the top card
        assertEquals(v.card("bolt"), e.tokenCard()[known]);
        // the candidate points at the hand card's token
        assertEquals(e.tokenOfEntity().get(10L), e.candRef0()[0]);
        // protocol 25 player state: one land play left, three cards drawn, revolt on; the other seat has none of it
        int me = e.tokenOfPlayer().get(0), opp = e.tokenOfPlayer().get(1);
        assertEquals(1 / 3f, e.tokenFeat()[me * width + Encoder.tokenColumn("land_plays_left")], 1e-6f);
        assertEquals(1f, e.tokenFeat()[me * width + Encoder.tokenColumn("land_plays_known")]);
        assertEquals(3 / 5f, e.tokenFeat()[me * width + Encoder.tokenColumn("cards_drawn")], 1e-6f);
        assertEquals(1f, e.tokenFeat()[me * width + Encoder.tokenColumn("left_battlefield")]);
        assertEquals(0f, e.tokenFeat()[opp * width + Encoder.tokenColumn("land_plays_known")]);
        // protocol 25: entered on turn 1 (now turn 3), under its controller since turn 3; the step only counts this turn
        int push = e.tokenOfEntity().get(20L);
        assertEquals(0.2f, e.tokenFeat()[push * width + Encoder.tokenColumn("entered_turns_ago")], 1e-6f);
        assertEquals(0f, e.tokenFeat()[push * width + Encoder.tokenColumn("entered_this_turn")]);
        assertEquals(0f, e.tokenFeat()[push * width + Encoder.tokenColumn("entered_step")]);
        assertEquals(1f, e.tokenFeat()[push * width + Encoder.tokenColumn("control_known")]);
        assertEquals(0f, e.tokenFeat()[push * width + Encoder.tokenColumn("controlled_turns_ago")]);
        // protocol 25: the chosen name is a token of its own (the card index), related to the permanent
        int chosen = -1;
        for (int i = 0; i < e.tokenKind().length; i++) {
            if (e.tokenKind()[i] == Encoder.CHOSEN) {
                chosen = i;
            }
        }
        assertEquals(v.card("bolt"), e.tokenCard()[chosen]);
        boolean related = false;
        for (int i = 0; i < e.relKind().length; i++) {
            related |= e.relSrc()[i] == chosen && e.relDst()[i] == push && e.relKind()[i] == Encoder.SOURCE;
        }
        assertTrue(related);
        DecisionRequest.Builder pass = request(1).toBuilder();
        pass.getObservationBuilder().getGameBuilder().setPassOutcome(magicdosa.protocol.v1.PassOutcome.PASS_OUTCOME_RESOLVES_TOP);
        float[] g = new Encoder(v).encode(pass.build()).global();
        assertEquals(1f, g[Encoder.globalColumn("pass_resolves")]);
        assertEquals(0f, g[Encoder.globalColumn("pass_opponent")]);
    }

    /** Encoder 6: the combat summary's columns; without a summary they are all zero and combat_known is 0. */
    @Test
    void combatSummary() throws Exception {
        Vocab v = vocab();
        float[] none = new Encoder(v).encode(request(1)).global();
        for (String name : Encoder.COMBAT) {
            assertEquals(0f, none[Encoder.globalColumn(name)], name);
        }
        DecisionRequest.Builder b = request(1).toBuilder();
        b.getObservationBuilder().setCombatSummary(CombatSummary.newBuilder()
            .setMyAttack(CombatOutlook.newBuilder().setThisTurn(true).setMinDamage(4).setMaxDamage(9).setDefenderLife(6))
            .setOpponentAttack(CombatOutlook.newBuilder().setMinDamage(20).setMaxDamage(30).setDefenderLife(20)
                .setApproximate(true)));
        float[] g = new Encoder(v).encode(b.build()).global();
        Map<String, Float> want = new HashMap<>();
        want.put("combat_known", 1f);
        want.put("my_atk_this_turn", 1f);
        want.put("my_atk_min", 4 / 20f);
        want.put("my_atk_max", 9 / 20f);
        want.put("my_atk_min_ratio", 4 / 6f);
        want.put("my_atk_max_ratio", 1.5f);
        want.put("my_atk_lethal", 0f);           // 4 < 6
        want.put("my_atk_approx", 0f);
        want.put("opp_atk_this_turn", 0f);
        want.put("opp_atk_min", 1f);
        want.put("opp_atk_max", 1.5f);
        want.put("opp_atk_min_ratio", 1f);
        want.put("opp_atk_max_ratio", 1.5f);
        want.put("opp_atk_lethal", 1f);
        want.put("opp_atk_approx", 1f);
        assertEquals(Encoder.COMBAT.size(), want.size());
        for (var e : want.entrySet()) {
            assertEquals(e.getValue(), g[Encoder.globalColumn(e.getKey())], 1e-6f, e.getKey());
        }
        assertEquals(Encoder.GLOBAL.size(), g.length);
    }

    @Test
    void remainingCompositions() throws Exception {
        Vocab v = vocab();
        Encoder.Encoded e = new Encoder(v).encode(request(1));
        // mine: 4 bolt + 2 mountain, minus the bolt in hand and the known bolt on top
        Map<Integer, Integer> mine = group(e, v, Encoder.MY_REMAINING, null);
        assertEquals(2, mine.get(v.card("bolt")));
        assertEquals(2, mine.get(v.card("mountain")));
        // the opponent's 60 is known in game 1: 3 push minus the one on the battlefield
        assertEquals(2, group(e, v, Encoder.OPP_REMAINING, null).get(v.card("push")));
        // game 2: the opponent may have sideboarded, so no remaining composition
        assertTrue(group(new Encoder(v).encode(request(2)), v, Encoder.OPP_REMAINING, null).isEmpty());
        assertEquals(0, v.oovCount());
    }
}
