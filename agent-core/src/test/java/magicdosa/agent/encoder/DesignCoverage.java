package magicdosa.agent.encoder;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import magicdosa.protocol.v1.DecisionRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Design vs protocol (2026-11-29 directive "input check", script 2): every item of the design doc's "관측 스키마" and
 * "확정 정보" tables, from the checked-in copy {@code docs/checks/design-observation-schema.tsv}, against the
 * {@link DecisionRequest} fields it names. Reports items with no field (and why) and field paths that no longer exist.
 *
 * <pre>DesignCoverage [docs/checks/design-observation-schema.tsv]</pre>
 * Runs offline; the copy is kept current by hand when the design tab's tables change (see the file's header).
 */
public final class DesignCoverage {
    private DesignCoverage() {
    }

    public static void main(String[] args) throws Exception {
        Path tsv = Path.of(args.length > 0 ? args[0] : "docs/checks/design-observation-schema.tsv");
        System.out.print(report(Files.readAllLines(tsv, StandardCharsets.UTF_8)));
    }

    static String report(List<String> lines) {
        List<String> missing = new ArrayList<>(), stale = new ArrayList<>(), ok = new ArrayList<>();
        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            String item = f[0] + " / " + f[1];
            String note = f.length > 3 && !f[3].isBlank() ? "  -- " + f[3] : "";
            if (f.length < 3 || f[2].isBlank() || f[2].equals("-")) {
                missing.add(item + note);
                continue;
            }
            List<String> bad = new ArrayList<>();
            for (String path : f[2].split(",")) {
                if (!exists(DecisionRequest.getDescriptor(), path.trim())) {
                    bad.add(path.trim());
                }
            }
            if (bad.isEmpty()) {
                ok.add(item + "  <- " + f[2] + note);
            } else {
                stale.add(item + "  (no such field: " + String.join(", ", bad) + ")");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("DesignCoverage: ").append(ok.size() + missing.size() + stale.size()).append(" design items: ")
            .append(ok.size()).append(" in the protocol, ").append(missing.size()).append(" not in it, ")
            .append(stale.size()).append(" naming fields that do not exist\n");
        sb.append("\n== not in the protocol ==\n");
        missing.forEach(s -> sb.append("  ").append(s).append('\n'));
        sb.append("\n== field paths that do not exist (fix the copy or the protocol) ==\n");
        stale.forEach(s -> sb.append("  ").append(s).append('\n'));
        sb.append("\n== in the protocol ==\n");
        ok.forEach(s -> sb.append("  ").append(s).append('\n'));
        return sb.toString();
    }

    static boolean exists(Descriptor d, String path) {
        Descriptor at = d;
        String[] parts = path.split("\\.");
        for (int i = 0; i < parts.length; i++) {
            FieldDescriptor f = at.findFieldByName(parts[i]);
            if (f == null) {
                return false;
            }
            if (i < parts.length - 1) {
                if (f.getJavaType() != FieldDescriptor.JavaType.MESSAGE) {
                    return false;
                }
                at = f.getMessageType();
            }
        }
        return true;
    }
}
