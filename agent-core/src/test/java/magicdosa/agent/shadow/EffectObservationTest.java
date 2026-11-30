package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.card.CardStateName;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.DecisionClient;
import magicdosa.adapter.forge.ForgeGameSession;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.adapter.forge.LogSink;
import magicdosa.agent.DeckFiles;
import magicdosa.protocol.v1.AbilityKey;
import magicdosa.protocol.v1.AdapterMessage;
import magicdosa.protocol.v1.DecisionRequest;
import magicdosa.protocol.v1.DecisionResponse;
import magicdosa.protocol.v1.Effect;
import magicdosa.protocol.v1.EffectDuration;
import magicdosa.protocol.v1.EffectKind;
import magicdosa.protocol.v1.GameObject;
import magicdosa.protocol.v1.Hello;
import magicdosa.protocol.v1.KeywordAbility;
import magicdosa.protocol.v1.HelloReply;
import magicdosa.protocol.v1.Mode;
import magicdosa.protocol.v1.ObjectRef;
import magicdosa.protocol.v1.Observation;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Temporary effects in the observation (2026-11-29 user decision, protocol 25): spells resolved on a Forge board, then
 * the adapter's observation read. Shields (Lava Coil's exile-instead, Fog's prevention) are SHIELD effects with what they
 * act on and how long; Silence and Orim's Chant are CONTINUOUS effects on the player who can't cast; pumps and granted
 * keywords (Mutagenic Growth, Violent Urge, Psychic Frog's flying) show in the creature's current P/T and keywords.
 */
class EffectObservationTest {

    @Test
    void temporaryEffects() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-effect-observation-test"); // a "Game" thread: GameAction.invoke runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    @Test
    void adventureEffect() throws Exception {
        Scenario.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                checkAdventure();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-effect-observation-adventure-test");
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    /**
     * The adventure rule's exile-and-may-cast effect (Brazen Borrower after Petty Theft): its creator's root is the rule's
     * exile ability, which has no text. The effect is named by the permission it grants, rule:adventure; it was counted
     * as an unmapped "ability of Petty Theft" before (pre-gen0 audit, AllPairings seeds 85000+).
     */
    private static void checkAdventure() throws Exception {
        Game g = newGame("Island", "Colossal Dreadmaw", "Brazen Borrower", "Island;Island;Island");
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        CardKeys keys = Scenario.keys();
        ForgeGameSession s = new ForgeGameSession(g, "effect-test", 1, List.of(deck, deck), new int[2], Set.of(0), NO_CLIENT,
            keys, LogSink.DISCARD, Mode.MODE_TRAINING, 1);
        s.attachToCopy();
        s.observe(0);
        Player me = g.getRegisteredPlayers().get(0);
        Card borrower = me.getCardsIn(ZoneType.Hand).get(0);
        ReplacementEffect adventure = borrower.getState(CardStateName.Secondary).getReplacementEffects().stream()
            .filter(r -> "Adventure".equals(r.getParam("Description"))).findFirst().orElseThrow();
        SpellAbility exile = adventure.getOverridingAbility();
        exile.setActivatingPlayer(me);
        AbilityUtils.resolve(exile); // the exile part finds no card on the stack; the may-cast effect is made all the same

        Observation o = s.observe(0);
        Effect e = o.getEffectsList().stream().filter(x -> x.getDescription().endsWith("'s Adventure")).findFirst()
            .orElseThrow(() -> new AssertionError("no adventure effect in " + o.getEffectsList()));
        assertEquals(AbilityKey.newBuilder().setKeyword(KeywordAbility.newBuilder().setName("adventure")).build(),
            e.getAbility(), "the adventure effect is keyed by its rule");
        assertTrue(keys.unmapped().stream().noneMatch(u -> u.contains("Petty Theft") || u.contains("Brazen Borrower")),
            "unmapped: " + keys.unmapped());
    }

    private static final DecisionClient NO_CLIENT = new DecisionClient() {
        @Override
        public HelloReply hello(Hello hello) {
            return HelloReply.getDefaultInstance();
        }

        @Override
        public void send(AdapterMessage message) {
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            throw new UnsupportedOperationException();
        }
    };

    private static void check() throws Exception {
        Game g = newGame("Psychic Frog;Grizzly Bears;Grizzly Bears", "Colossal Dreadmaw",
            "Lava Coil;Fog;Silence;Orim's Chant;Mutagenic Growth;Violent Urge", "Island;Island;Island");
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        ForgeGameSession s = new ForgeGameSession(g, "effect-test", 1, List.of(deck, deck), new int[2], Set.of(0), NO_CLIENT,
            Scenario.keys(), LogSink.DISCARD, Mode.MODE_TRAINING, 1);
        s.attachToCopy();
        s.observe(0); // IDs for the board as it stands
        Player me = g.getRegisteredPlayers().get(0), opp = g.getRegisteredPlayers().get(1);
        Card dreadmaw = opp.getCardsIn(ZoneType.Battlefield).get(0);
        List<Card> bears = new ArrayList<>(me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Grizzly Bears")).toList());
        Card frog = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Psychic Frog")).findFirst().orElseThrow();

        resolve(me, "Lava Coil", dreadmaw);
        resolve(me, "Fog", null);
        resolve(me, "Silence", null);
        resolve(me, "Orim's Chant", opp);
        resolve(me, "Mutagenic Growth", bears.get(0));
        resolve(me, "Violent Urge", bears.get(1));
        for (SpellAbility sa : frog.getSpellAbilities()) {
            if ("Flying".equals(sa.getParam("KW"))) {
                sa.setActivatingPlayer(me);
                AbilityUtils.resolve(sa);
            }
        }

        Observation o = s.observe(0);
        long dreadmawId = s.idOf(dreadmaw);
        Effect coil = effect(o, "Lava Coil");
        assertEquals(EffectKind.EFFECT_KIND_SHIELD, coil.getKind(), "Lava Coil: a shield");
        assertEquals(EffectDuration.EFFECT_DURATION_UNTIL_END_OF_TURN, coil.getDuration());
        assertEquals(List.of(ObjectRef.newBuilder().setEntityId(dreadmawId).build()), coil.getAffectedList(),
            "Lava Coil acts on the creature it damaged");

        Effect fog = effect(o, "Fog");
        assertEquals(EffectKind.EFFECT_KIND_SHIELD, fog.getKind(), "Fog: a prevention shield");
        assertEquals(EffectDuration.EFFECT_DURATION_UNTIL_END_OF_TURN, fog.getDuration());

        Effect silence = effect(o, "Silence");
        assertEquals(EffectKind.EFFECT_KIND_CONTINUOUS, silence.getKind());
        assertEquals(EffectDuration.EFFECT_DURATION_UNTIL_END_OF_TURN, silence.getDuration());
        assertEquals(List.of(ObjectRef.newBuilder().setPlayerSeat(1).build()), silence.getAffectedList(),
            "Silence acts on the opponent (its static's Caster$ Opponent)");
        assertTrue(silence.hasAbility(), "Silence's effect has an ability key");

        Effect chant = effect(o, "Orim's Chant");
        assertEquals(EffectKind.EFFECT_KIND_CONTINUOUS, chant.getKind());
        assertEquals(EffectDuration.EFFECT_DURATION_UNTIL_END_OF_TURN, chant.getDuration());
        assertEquals(List.of(ObjectRef.newBuilder().setPlayerSeat(1).build()), chant.getAffectedList(),
            "Orim's Chant acts on its target player");

        GameObject growth = object(o, s.idOf(bears.get(0)));
        assertEquals(4, growth.getPower(), "Mutagenic Growth: +2/+2");
        assertEquals(4, growth.getToughness());
        GameObject urge = object(o, s.idOf(bears.get(1)));
        assertEquals(3, urge.getPower(), "Violent Urge: +1/+0");
        assertTrue(urge.getCharacteristics().getKeywordsList().stream().anyMatch(k -> k.getName().equals("first strike")),
            "Violent Urge: first strike");
        assertTrue(object(o, s.idOf(frog)).getCharacteristics().getKeywordsList().stream()
            .anyMatch(k -> k.getName().equals("flying")), "Psychic Frog: flying");
    }

    private static void resolve(Player me, String name, Object target) {
        Card c = me.getCardsIn(ZoneType.Hand).stream().filter(x -> x.getName().equals(name)).findFirst().orElseThrow();
        SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        if (target != null) {
            sa.getTargets().add((forge.game.GameObject) target);
        }
        AbilityUtils.resolve(sa);
    }

    private static Effect effect(Observation o, String creator) {
        return o.getEffectsList().stream().filter(e -> e.getDescription().startsWith(creator)).findFirst()
            .orElseThrow(() -> new AssertionError("no effect of " + creator + " in " + o.getEffectsList()));
    }

    private static GameObject object(Observation o, long id) {
        return o.getObjectsList().stream().filter(x -> x.getId() == id).findFirst().orElseThrow();
    }

    private static Game newGame(String mine, String theirs, String myHand, String myLibrary) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "effect-test"));
        game.setNoGUIUser();
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(new ArrayList<>(Arrays.asList("turn=3", "activeplayer=human", "activephase=MAIN1", "humanlife=20",
            "ailife=20", "humanlibrary=" + myLibrary, "ailibrary=Island;Island;Island", "humanbattlefield=" + mine,
            "aibattlefield=" + theirs, "humanhand=" + myHand)));
        st.applyToGame(game);
        return game;
    }
}
