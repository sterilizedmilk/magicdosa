package magicdosa.agent.tools;

import magicdosa.agent.AgentCore;
import magicdosa.agent.encoder.Encoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The encoder's input column names as JSON, for {@code python -m magicdosa.widen --features} (encoder 14: widen a
 * checkpoint to new columns without an encoder-14 shard). {@code FeatureNames <out.json>}.
 */
public final class FeatureNames {
    public static void main(String[] args) throws Exception {
        String json = "{\"encoder_version\": " + AgentCore.ENCODER_VERSION + ",\n \"global\": " + list(Encoder.GLOBAL)
            + ",\n \"token\": " + list(Encoder.TOKEN) + ",\n \"candidate\": " + list(Encoder.CANDIDATE)
            + ",\n \"deck\": " + list(Encoder.DECK) + "}\n";
        Files.writeString(Path.of(args[0]), json, StandardCharsets.UTF_8);
    }

    private static String list(List<String> names) {
        return names.stream().map(n -> "\"" + n + "\"").collect(Collectors.joining(", ", "[", "]"));
    }
}
