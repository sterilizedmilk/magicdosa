package magicdosa.agent.shadow;

import magicdosa.agent.search.ForgeSearchGame;
import magicdosa.agent.search.SearchConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every search copy must reach a root whose observation is the real request's. Roots inside an action are searched
 * from an anchor (the root seat's last priority decision) and the copy replays what happened since. In gen1 (audit G8,
 * 2026-12-03) 25 of 716 such copy roots differed: (a) the other seat's spell cast in response was missing (the copy's
 * other seat passed; sgen1-62-g2 decision 46, Lightning Bolt; sgen1-12-g1, Mutagenic Growth), (b) another land of the
 * same kind was tapped (the copy's entity IDs order a kind otherwise; sgen1-62-g2 decisions 37, 38, 80), (c) a stack
 * item's gone source was named by its object of now (sgen1-62-g2 decision 32). The two logs are searched again from
 * every recorded agent request (the shadow plays the recorded answers) with the root observation check on.
 * sgen1-158-g2 (decision 31): a Dragon's Rage Channeler trigger under an Unholy Heat at the anchor, resolved before the
 * root, its source gone by then. sgen1-172-g2 (decision 18), sgen1-77-g3 (39, 40) and sgen1-6-g1 (52): a look at the
 * other seat's top card (Mishra's Bauble) counted in the root seat's anchor block (M2); sgen1-6-g1 also has the other
 * seat's replayed spell set off requests of its own before the root.
 * mod-0-g3 (decision 119, 2026-12-05): the other seat's flashback Lava Dart sacrificed a Mountain before the root (a
 * surveil); the copy's Forge AI sacrificed its other land, the recorded cast names the one that was paid.
 * The other seat's choices before the root answered from the record (2026-12-06, gen0-c305 mixed-prior logs):
 * mxf-42-g1 (decision 84), a surveil that Forge AI answered otherwise. mxs-24-g3 (188, 189), a Lightning Bolt whose
 * recorded target, a Monk token, has ceased to exist by the root: the copy's Forge AI hit the player. mxs-7-g2 (213 to
 * 218, game 2), a surveil of a card the shadow's sampled 60 did not have (in the copy's sideboard), and the other
 * seat's priorities it is not asked at with the copy's hand, after which its flashback Lava Dart was not cast.
 */
class AnchoredRootObservationTest {

    @Test
    void everyCopyRootIsTheRealRequest() throws Exception {
        magicdosa.adapter.forge.CardKeys keys = Scenario.keys();
        String follow = System.getProperty("follow");
        boolean check = ForgeSearchGame.CHECK_ROOT_OBSERVATION;
        System.setProperty("follow", "true");
        ForgeSearchGame.CHECK_ROOT_OBSERVATION = true;
        ForgeSearchGame.ROOT_OBSERVATION_CHECKED.reset();
        ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.reset();
        try {
            for (String log : new String[] {"sgen1-62-g2.pb.gz", "sgen1-12-g1.pb.gz", "sgen1-158-g2.pb.gz",
                    "sgen1-172-g2.pb.gz", "sgen1-77-g3.pb.gz", "sgen1-6-g1.pb.gz", "mod-0-g3.pb.gz",
                    "mxf-42-g1.pb.gz", "mxs-24-g3.pb.gz", "mxs-7-g2.pb.gz"}) {
                SearchReplay.replay(Path.of(getClass().getResource(log).toURI()), keys,
                    SearchConfig.fromSystemProperties(1).perCandidate(2, 1), 0);
            }
        } finally {
            ForgeSearchGame.CHECK_ROOT_OBSERVATION = check;
            if (follow == null) {
                System.clearProperty("follow");
            } else {
                System.setProperty("follow", follow);
            }
        }
        String why;
        synchronized (ForgeSearchGame.ROOT_OBSERVATION_SAMPLES) {
            why = String.join("\n", ForgeSearchGame.ROOT_OBSERVATION_SAMPLES);
        }
        assertTrue(ForgeSearchGame.ROOT_OBSERVATION_CHECKED.sum() > 300, "checked " + ForgeSearchGame.ROOT_OBSERVATION_CHECKED.sum());
        assertEquals(0, ForgeSearchGame.ROOT_OBSERVATION_DIFFERENT.sum(), why);
    }
}
