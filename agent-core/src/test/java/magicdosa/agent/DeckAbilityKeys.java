package magicdosa.agent;

import forge.card.CardStateName;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.item.PaperCard;
import forge.player.GamePlayerUtil;
import magicdosa.adapter.forge.CardKeys;
import magicdosa.adapter.forge.GameCreation;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Ability keys of every card in the decks (main and sideboard): every printed trait of every face (spells, activated
 * and mana abilities, triggers, statics, replacement effects) through {@link CardKeys}, and what is left unmapped.
 * A static sweep for a new Forge build, whose generated or rewritten texts can stop matching the oracle paragraphs; the
 * gate (AllPairings) only finds what its games happen to reach.
 *
 * <pre>DeckAbilityKeys &lt;decks dir&gt;</pre>
 * Prints {@code RESULT cards=N traits=N unmapped=N} and each unmapped trait. Traits without text (a game rule's own
 * abilities, which the adapter does not key) are left out, as {@code CardKeys.abilityKeyIfNamed} leaves them out.
 *
 * <p>Baseline on Forge bb13cb2 (2.0.17), 2026-11-30: 104 cards, 241 traits, 5 unmapped, all rule traits Forge generates
 * the same way since 2.0.16 and the adapter never keys in play (no gate run reported them): the adventure replacement
 * ("Adventure", Brazen Borrower), the loyalty and lore counters a planeswalker or Saga enters with (Narset, Teferi,
 * Urza's Saga), and Dragon's Rage Channeler's text-less must-attack static. A new line after a Forge update is a text
 * to look at.
 */
public final class DeckAbilityKeys {
    private DeckAbilityKeys() {
    }

    public static void main(String[] args) throws Exception {
        CardKeys keys = ForgeTestSetup.keys();
        Game game = newGame();
        Player owner = game.getRegisteredPlayers().get(0);
        TreeSet<String> names = new TreeSet<>();
        List<PaperCard> cards = new ArrayList<>();
        File[] files = new File(args[0]).listFiles((d, n) -> n.endsWith(".dck"));
        for (File f : files) {
            Deck deck = DeckFiles.load(f);
            for (DeckSection s : new DeckSection[] {DeckSection.Main, DeckSection.Sideboard}) {
                if (deck.get(s) == null) {
                    continue;
                }
                for (Map.Entry<PaperCard, Integer> e : deck.get(s)) {
                    if (names.add(e.getKey().getName())) {
                        cards.add(e.getKey());
                    }
                }
            }
        }
        int before = keys.unmapped().size();
        int traits = 0;
        TreeSet<String> unmapped = new TreeSet<>();
        for (PaperCard pc : cards) {
            Card c = Card.fromPaperCard(pc, owner);
            for (CardStateName sn : c.getStates()) {
                CardState state = c.getState(sn);
                List<CardTraitBase> all = new ArrayList<>();
                all.addAll(state.getSpellAbilities());
                all.addAll(state.getTriggers());
                all.addAll(state.getStaticAbilities());
                all.addAll(state.getReplacementEffects());
                for (CardTraitBase t : all) {
                    if (t instanceof SpellAbility sa && (sa.getDescription() == null || sa.getDescription().isBlank())) {
                        continue;
                    }
                    traits++;
                    List<String> was = new ArrayList<>(keys.unmapped());
                    try {
                        if (t instanceof SpellAbility sa && sa.isSpell()) {
                            keys.spellKey(sa);
                        } else {
                            keys.abilityKey(t);
                        }
                    } catch (RuntimeException ex) {
                        unmapped.add(c.getName() + " [" + state.getStateName() + "] " + t.getClass().getSimpleName() + ": " + ex);
                    }
                    for (String u : keys.unmapped()) {
                        if (!was.contains(u)) {
                            unmapped.add(c.getName() + " [" + state.getStateName() + "] " + t.getClass().getSimpleName() + ": " + u);
                        }
                    }
                }
            }
        }
        unmapped.forEach(u -> System.out.println("  " + u));
        System.out.printf("RESULT cards=%d traits=%d unmapped=%d (unmapped before the sweep: %d)%n", cards.size(), traits,
            unmapped.size(), before);
        System.exit(0);
    }

    private static Game newGame() {
        List<RegisteredPlayer> ps = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            RegisteredPlayer p = new RegisteredPlayer(new Deck());
            p.setPlayer(GamePlayerUtil.createAiPlayer("P" + i, i));
            ps.add(p);
        }
        Game game = GameCreation.createGame(new Match(new GameRules(GameType.Constructed), ps, "deck-ability-keys"));
        game.setNoGUIUser();
        return game;
    }
}
