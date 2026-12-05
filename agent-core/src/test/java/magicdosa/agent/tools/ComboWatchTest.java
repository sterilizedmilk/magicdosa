package magicdosa.agent.tools;

import magicdosa.protocol.v1.ActivateAbility;
import magicdosa.protocol.v1.Event;
import magicdosa.protocol.v1.GameOver;
import magicdosa.protocol.v1.LogHeader;
import magicdosa.protocol.v1.LogRecord;
import magicdosa.protocol.v1.ObjectCreated;
import magicdosa.protocol.v1.Zone;
import magicdosa.protocol.v1.ZoneMove;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ComboWatchTest {
    private static final String BOMBARDMENT = "oracle-bombardment";
    private static final String FAMILIAR = "oracle-familiar";

    private static LogRecord event(int turn, Event.Builder e) {
        return LogRecord.newBuilder().setEvent(e.setViewerSeat(1).setTurn(turn)).build();
    }

    private static String run(Path dir, List<LogRecord> records) throws Exception {
        Path log = dir.resolve("g.pb.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(log))) {
            for (LogRecord r : records) {
                r.writeDelimitedTo(out);
            }
        }
        Map<String, String> names = new HashMap<>(Map.of(BOMBARDMENT, "Goblin Bombardment", FAMILIAR, "Cauldron Familiar"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new ComboWatch.Game(log, names, 10, ps).read();
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void repeatedSacrificeAndReturnInTheWinningTurnIsAComboWin(@TempDir Path dir) throws Exception {
        List<LogRecord> r = new java.util.ArrayList<>();
        r.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setGameId("g").addAgentSeats(1)).build());
        r.add(event(5, Event.newBuilder().setObjectCreated(ObjectCreated.newBuilder().setId(7).setOracleId(BOMBARDMENT))));
        long id = 20;
        r.add(event(5, Event.newBuilder().setZoneMove(ZoneMove.newBuilder().setId(id).setPrevId(19).setFrom(Zone.ZONE_HAND)
            .setTo(Zone.ZONE_BATTLEFIELD).setOracleId(FAMILIAR).setOwnerSeat(1).setControllerSeat(1))));
        for (int i = 0; i < 12; i++) {
            r.add(event(5, Event.newBuilder().setActivateAbility(ActivateAbility.newBuilder().setSeat(1).setSourceId(7))));
            r.add(event(5, Event.newBuilder().setZoneMove(ZoneMove.newBuilder().setId(id + 1).setPrevId(id)
                .setFrom(Zone.ZONE_BATTLEFIELD).setTo(Zone.ZONE_GRAVEYARD).setOracleId(FAMILIAR).setOwnerSeat(1))));
            r.add(event(5, Event.newBuilder().setZoneMove(ZoneMove.newBuilder().setId(id + 2).setPrevId(id + 1)
                .setFrom(Zone.ZONE_GRAVEYARD).setTo(Zone.ZONE_BATTLEFIELD).setOracleId(FAMILIAR).setOwnerSeat(1)
                .setControllerSeat(1))));
            id += 2;
        }
        r.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(1).setTurns(5)).build());
        String out = run(dir, r);
        assertTrue(out.contains("\"acts\":{\"Goblin Bombardment\":12}"), out);
        assertTrue(out.contains("\"max_returns\":12,\"loop\":true,\"combo_win\":true"), out);
    }

    @Test
    void fewActivationsAreNoLoop(@TempDir Path dir) throws Exception {
        List<LogRecord> r = new java.util.ArrayList<>();
        r.add(LogRecord.newBuilder().setHeader(LogHeader.newBuilder().setGameId("g").addAgentSeats(1)).build());
        r.add(event(3, Event.newBuilder().setObjectCreated(ObjectCreated.newBuilder().setId(7).setOracleId(BOMBARDMENT))));
        for (int i = 0; i < 9; i++) {
            r.add(event(3, Event.newBuilder().setActivateAbility(ActivateAbility.newBuilder().setSeat(1).setSourceId(7))));
        }
        r.add(LogRecord.newBuilder().setGameOver(GameOver.newBuilder().setWinnerSeat(1).setTurns(3)).build());
        String out = run(dir, r);
        assertTrue(out.contains("\"loop\":false,\"combo_win\":false"), out);
    }
}
