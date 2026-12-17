import magicdosa.agent.tools.LogText;

import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/**
 * Renders every game log under the given directories with LogText into OUT/<relative dir>/<name>.txt.gz, in one JVM.
 * Existing outputs are kept, so a stopped run resumes. Odd-play audit 2026-12-17; reads logs only.
 *
 * <pre>java -cp CLASSPATH LogTextBatch.java OUT ROOT1 [ROOT2 ...]</pre>
 */
public class LogTextBatch {
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        int done = 0;
        int failed = 0;
        for (int a = 1; a < args.length; a++) {
            Path root = Path.of(args[a]);
            List<Path> logs;
            try (Stream<Path> s = Files.walk(root)) {
                logs = s.filter(p -> p.getFileName().toString().endsWith(".pb.gz")).sorted().toList();
            }
            for (Path log : logs) {
                String rel = root.getFileName() + "/" + root.relativize(log).toString().replace('\\', '/');
                Path target = out.resolve(rel.replaceAll("\\.pb\\.gz$", ".txt.gz"));
                if (Files.exists(target)) {
                    continue;
                }
                Files.createDirectories(target.getParent());
                Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                try {
                    List<String> lines = LogText.render(LogText.read(log), new LogText.Options(-1, false));
                    try (Writer w = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(tmp)),
                            StandardCharsets.UTF_8)) {
                        w.write("log: " + log.toAbsolutePath() + "\n");
                        for (String l : lines) {
                            w.write(l);
                            w.write('\n');
                        }
                    }
                    Files.move(tmp, target);
                    done++;
                } catch (Exception | OutOfMemoryError e) {
                    failed++;
                    System.err.println("FAILED " + log + ": " + e);
                    Files.deleteIfExists(tmp);
                }
            }
            System.err.println("root " + root + " done; rendered " + done + ", failed " + failed);
        }
    }
}
