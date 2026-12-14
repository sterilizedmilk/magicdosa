package magicdosa.agent.shadow;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.GameCreation;
import magicdosa.agent.DeckFiles;
import magicdosa.agent.ForgeTestSetup;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a search copy keeps of the turn (encoder-11 survey E5-E7, 2026-12-04): the state the copy plays on must hold
 * the history the rules read later in the turn.
 */
class CopyFidelityTest {

    /**
     * E5: Fear of Missing Out adds a combat after this one and asks whether a creature attacks for the first time this
     * turn. A copy kept neither the extra phase nor the attack history: it played one combat and counted every attack
     * as the first.
     */
    @Test
    void theExtraCombatAndTheAttacksThisTurnAreCopied() throws Exception {
        String[] got = new String[1];
        onGameThread(() -> {
            Game game = game("turn=3", "activeplayer=human", "activephase=COMBAT_END", "humanbattlefield=Monastery Swiftspear",
                "aibattlefield=Island");
            Player human = game.getPlayers().get(0);
            Player ai = game.getPlayers().get(1);
            Card swiftspear = human.getCardsIn(ZoneType.Battlefield).get(0);
            swiftspear.getDamageHistory().setCreatureAttackedThisCombat(ai, 0);
            human.addCreaturesAttackedThisTurn(swiftspear, ai);
            game.getPhaseHandler().addExtraPhase(PhaseType.COMBAT_END, List.of(PhaseType.COMBAT_BEGIN), PhaseType.MAIN2);
            java.lang.reflect.Field combats = forge.game.phase.PhaseHandler.class.getDeclaredField("nCombatsThisTurn");
            combats.setAccessible(true);
            combats.setInt(game.getPhaseHandler(), 1);

            Game copy = new GameCopier(game).makeCopy();
            Player h = copy.getPlayers().get(0);
            Player a = copy.getPlayers().get(1);
            Card s = h.getCardsIn(ZoneType.Battlefield).get(0);
            got[0] = copy.getPhaseHandler().hasExtraPhaseAfter(PhaseType.COMBAT_END, PhaseType.COMBAT_BEGIN)
                + " " + copy.getPhaseHandler().isFirstCombat()
                + " " + s.getDamageHistory().getCreatureAttacksThisTurn()
                + " " + s.getDamageHistory().hasAttackedThisTurn(a)
                + " " + h.getCreaturesAttackedThisTurn(a).contains(s);
        });
        assertEquals("true true 1 true true", got[0],
            "extra combat after this one, first combat, attacks this turn, attacked the opponent, the player's list");
    }

    /**
     * E6: Seam Rip exiles a permanent until it leaves the battlefield. Forge returns the card by a command on Seam Rip
     * over the original game's objects; the copy has a command of its own: Seam Rip leaving the copy puts the card back.
     */
    @Test
    void aCardExiledUntilTheHostLeavesComesBackInTheCopy() throws Exception {
        String[] got = new String[1];
        onGameThread(() -> {
            Game game = game("turn=3", "activeplayer=human", "activephase=MAIN1", "humanbattlefield=Seam Rip",
                "aiexile=Monastery Swiftspear");
            Player human = game.getPlayers().get(0);
            Player ai = game.getPlayers().get(1);
            Card rip = human.getCardsIn(ZoneType.Battlefield).get(0);
            Card exiled = ai.getCardsIn(ZoneType.Exile).get(0);
            rip.addUntilLeavesBattlefield(exiled);
            exiled.setExiledWith(rip);
            exiled.setExiledBy(human);

            Game copy = new GameCopier(game).makeCopy();
            Player h = copy.getPlayers().get(0);
            Player a = copy.getPlayers().get(1);
            Card ripCopy = h.getCardsIn(ZoneType.Battlefield).get(0);
            Card exiledCopy = a.getCardsIn(ZoneType.Exile).get(0);
            String linked = (exiledCopy.getExiledWith() == ripCopy) + " " + ripCopy.getUntilLeavesBattlefield().contains(exiledCopy);
            copy.getAction().moveToGraveyard(ripCopy, null, null);
            got[0] = linked + " " + a.getCardsIn(ZoneType.Battlefield).size() + " " + a.getCardsIn(ZoneType.Exile).size()
                + " " + ai.getCardsIn(ZoneType.Exile).size();
        });
        assertEquals("true true 1 0 1", got[0],
            "linked in the copy; after Seam Rip left the copy: the opponent's battlefield, its exile; the original's exile");
    }

    /**
     * E7: a planeswalker's loyalty ability used this turn (once each turn): the copy must not let it be used again. The
     * survey found the copier takes it over (activations per ability, and with them the planeswalker's count the
     * restriction reads); this keeps it so.
     */
    @Test
    void aLoyaltyAbilityUsedThisTurnStaysUsedInTheCopy() throws Exception {
        String[] got = new String[1];
        onGameThread(() -> {
            Game game = game("turn=3", "activeplayer=human", "activephase=MAIN1",
                "humanbattlefield=Narset, Parter of Veils|Counters:LOYALTY=5");
            Player human = game.getPlayers().get(0);
            Card narset = human.getCardsIn(ZoneType.Battlefield).get(0);
            forge.game.spellability.SpellAbility loyalty = null;
            for (forge.game.spellability.SpellAbility sa : narset.getAllSpellAbilities()) {
                if (sa.isPwAbility()) {
                    loyalty = sa;
                    break;
                }
            }
            narset.addAbilityActivated(loyalty);

            Game copy = new GameCopier(game).makeCopy();
            Card n = copy.getPlayers().get(0).getCardsIn(ZoneType.Battlefield).get(0);
            int used = 0;
            for (forge.game.spellability.SpellAbility sa : n.getAllSpellAbilities()) {
                if (sa.isPwAbility()) {
                    used += sa.getActivationsThisTurn();
                }
            }
            got[0] = n.getName() + " " + n.getPlaneswalkerAbilityActivated() + " " + used;
        });
        assertEquals("Narset, Parter of Veils 1 1", got[0], "the copy's planeswalker activations this turn, by ability");
    }

    /**
     * A spell on the stack keeps what was chosen when it was cast: the copy's spell is the copied card's own ability,
     * which held no X. A Chord of Calling cast for X=1 resolved with X=0 in every search copy (gen1 Yawgmoth search
     * cell, 2026-12-12: the copy's library search offered only Dryad Arbor, so the root never matched; 10 "search
     * failed").
     */
    @Test
    void aSpellOnTheStackKeepsItsXInTheCopy() throws Exception {
        String[] got = new String[1];
        onGameThread(() -> {
            Game game = game("turn=3", "activeplayer=human", "activephase=MAIN1", "humanputonstack=Chord of Calling");
            forge.game.spellability.SpellAbility sa = game.getStack().peekAbility();
            sa.setXManaCostPaid(1);
            sa.getHostCard().setCastSA(sa); // as a cast does (the state script puts it on the stack without casting)

            Game copy = new GameCopier(game).withStack(true).makeCopy();
            forge.game.spellability.SpellAbility c = copy.getStack().peekAbility();
            got[0] = c.getHostCard().getName() + " " + c.getXManaCostPaid() + " " + c.getHostCard().getXManaCostPaid();
        });
        assertEquals("Chord of Calling 1 1", got[0], "the copy's spell on the stack: its X, as the card reads it");
    }

    /**
     * cover3 c3-7-1-g2 decision 471 (2026-12-14): Consign to Memory on the stack whose target, an ability, has left the
     * stack (its replicate copy countered it). The copy left the spell out ("stack not copied: 0 of 1"); now its target
     * is a last-known copy of the ability, with the ability's id, on no stack, and the spell fizzles in the copy exactly
     * as it does in the real game: the same resolution event and the same zones after; copying moves none of the original's
     * id counters, nor the copy's card counter (the target is a last-known copy, which keeps the id).
     */
    @Test
    void aSpellWhoseAbilityTargetLeftTheStackFizzlesInTheCopyAsInTheGame() throws Exception {
        String[] got = new String[2];
        onGameThread(() -> {
            Game game = game("turn=3", "activeplayer=human", "activephase=MAIN1", "humanbattlefield=Mishra's Bauble;Island;Island",
                "humanhand=Consign to Memory", "aibattlefield=Island");
            Player human = game.getPlayers().get(0);
            Card bauble = human.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Mishra's Bauble"))
                .findFirst().orElseThrow();
            forge.game.spellability.SpellAbility look = bauble.getSpellAbilities().stream()
                .filter(forge.game.spellability.SpellAbility::isActivatedAbility).filter(sa -> !sa.isManaAbility())
                .findFirst().orElseThrow();
            look.setActivatingPlayer(human);
            look.getTargets().add(game.getPlayers().get(1)); // "look at the top card of target player's library"
            game.getStack().addAndUnfreeze(look);
            forge.game.spellability.SpellAbilityStackInstance looking = game.getStack().peek();
            Card consign = human.getCardsIn(ZoneType.Hand).get(0);
            forge.game.spellability.SpellAbility counter = consign.getFirstSpellAbility();
            counter.setActivatingPlayer(human);
            counter.getTargets().add(looking.getSpellAbility());
            Card onStack = game.getAction().moveToStack(consign, counter);
            counter.setHostCard(onStack);
            game.getStack().addAndUnfreeze(counter);
            // the ability is countered (by the replicate copy in the real game): Consign stays, its target gone
            game.getStack().remove(looking);
            assertEquals(1, game.getStack().size(), "Consign to Memory alone is on the stack");

            int[] counters = AbilityIdCounters.read(game);
            int cards = cardCounter(game);
            Game copy = new GameCopier(game).withStack(true).makeCopy();
            assertEquals(Arrays.toString(counters), Arrays.toString(AbilityIdCounters.read(game)), "the original's ability ids");
            assertEquals(cards, cardCounter(copy), "the copy's card counter");
            assertEquals(1, copy.getStack().size(), "Consign to Memory is on the copy's stack");
            forge.game.spellability.SpellAbility copied = copy.getStack().peekAbility();
            forge.game.spellability.SpellAbility target =
                (forge.game.spellability.SpellAbility) copied.getTargets().iterator().next();
            assertEquals(looking.getSpellAbility().getId(), target.getId(), "the copy's target keeps the ability's id");
            assertEquals(copy.findById(bauble.getId()), target.getHostCard(), "its source is the copy's Bauble");

            got[0] = resolved(game);
            got[1] = resolved(copy);
        });
        assertEquals("[fizzled] stack 0, Consign to Memory in Graveyard, Mishra's Bauble in Battlefield", got[0],
            "the real game: Consign to Memory fizzles");
        assertEquals(got[0], got[1], "the copy resolves it as the real game does");
    }

    /** Resolves the top of the stack: whether it fizzled, and where Consign to Memory and the Bauble are after. */
    private static String resolved(Game game) {
        List<String> events = new ArrayList<>();
        game.subscribeToEvents(new Object() {
            @com.google.common.eventbus.Subscribe
            public void on(forge.game.event.GameEventSpellResolved e) {
                events.add(e.hasFizzled() ? "fizzled" : "resolved");
            }
        });
        game.getStack().resolveStack();
        Player human = game.getPlayers().get(0);
        return events + " stack " + game.getStack().size() + ", " + whereIs(human, "Consign to Memory") + ", "
            + whereIs(human, "Mishra's Bauble");
    }

    private static String whereIs(Player p, String name) {
        for (ZoneType z : List.of(ZoneType.Hand, ZoneType.Stack, ZoneType.Graveyard, ZoneType.Battlefield, ZoneType.Exile)) {
            if (p.getCardsIn(z).stream().anyMatch(c -> c.getName().equals(name))) {
                return name + " in " + z;
            }
        }
        return name + " nowhere";
    }

    private static int cardCounter(Game game) throws Exception {
        java.lang.reflect.Field f = Game.class.getDeclaredField("cardIdCounter");
        f.setAccessible(true);
        return f.getInt(game);
    }

    static Game game(String... state) throws Exception {
        Deck deck = DeckFiles.load(new File(System.getProperty("magicdosa.decks", "../../decks"), "IzzetProwess.dck"));
        List<RegisteredPlayer> ps = new ArrayList<>();
        RegisteredPlayer a = new RegisteredPlayer(new Deck(deck));
        a.setPlayer(GamePlayerUtil.createAiPlayer("A", 0));
        RegisteredPlayer b = new RegisteredPlayer(new Deck(deck));
        b.setPlayer(GamePlayerUtil.createAiPlayer("B", 1));
        ps.add(a);
        ps.add(b);
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "copy-fidelity-test"));
        game.setNoGUIUser();
        List<String> lines = new ArrayList<>(Arrays.asList(state));
        lines.addAll(List.of("humanlife=20", "ailife=20", "humanlibrary=Island;Mountain;Island", "ailibrary=Island;Mountain"));
        forge.game.GameState st = new forge.game.GameState() { };
        st.parse(lines);
        st.applyToGame(game);
        return game;
    }

    interface Check {
        void run() throws Exception;
    }

    static void onGameThread(Check check) throws Exception {
        ForgeTestSetup.keys();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                check.run();
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "Game-copy-fidelity-test"); // a "Game" thread: GameState.applyToGame runs inline
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }
}
