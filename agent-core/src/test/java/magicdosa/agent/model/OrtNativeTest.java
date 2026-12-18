package magicdosa.agent.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link OrtNative}: one fixed native folder instead of a leaked temporary folder per JVM (docs/inference.md). */
class OrtNativeTest {
    @TempDir
    Path tmp;

    @Test
    void manyThreadsExtractingAtOnceGetOneCompleteFolder() throws Exception {
        String platform = OrtNative.platform();
        assertNotNull(platform, "a platform ONNX Runtime ships natives for");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Path>> jobs = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                jobs.add(() -> OrtNative.extract(tmp, platform, OrtNative.class.getClassLoader()));
            }
            Set<Path> dirs = new HashSet<>();
            for (Future<Path> f : pool.invokeAll(jobs)) {
                dirs.add(f.get());
            }
            assertEquals(1, dirs.size(), "every extraction gives the same folder");
            Path dir = dirs.iterator().next();
            assertTrue(dir.getFileName().toString().startsWith(platform + "-"));
            for (String lib : OrtNative.LIBRARIES) {
                String file = System.mapLibraryName(lib);
                long expected;
                try (var in = getClass().getClassLoader().getResourceAsStream("ai/onnxruntime/native/" + platform + "/" + file)) {
                    expected = in.readAllBytes().length;
                }
                assertEquals(expected, Files.size(dir.resolve(file)), file);
            }
            try (Stream<Path> s = Files.list(dir)) {
                assertEquals(OrtNative.LIBRARIES.size(), s.count(), "no temporary .part files left");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cleanupRemovesOnlyOldLoaderFolders() throws Exception {
        Path old = Files.createDirectory(tmp.resolve("onnxruntime-java111"));
        Files.writeString(old.resolve("onnxruntime.dll"), "x");
        Path young = Files.createDirectory(tmp.resolve("onnxruntime-java222"));
        Files.writeString(young.resolve("onnxruntime.dll"), "x");
        Path other = Files.createDirectory(tmp.resolve("something-else"));
        long now = System.currentTimeMillis();
        Files.setLastModifiedTime(old, FileTime.fromMillis(now - TimeUnit.HOURS.toMillis(3)));
        Files.setLastModifiedTime(other, FileTime.fromMillis(now - TimeUnit.HOURS.toMillis(3)));
        assertEquals(1, OrtNative.cleanStale(tmp, now - OrtNative.STALE_MILLIS));
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(young.resolve("onnxruntime.dll")), "a folder younger than an hour may still be in use");
        assertTrue(Files.exists(other));
    }

    /** A JVM that loads ONNX Runtime the way the evaluators do (with {@code prepare} or, as before, without). */
    public static final class LoadOnce {
        public static void main(String[] args) throws Exception {
            if (args.length > 0 && args[0].equals("prepare")) {
                OrtNative.prepare();
            }
            ai.onnxruntime.OrtEnvironment.getEnvironment();
            System.out.println("native path " + System.getProperty(OrtNative.NATIVE_PATH));
        }
    }

    private List<String> loaderFoldersAfterJvm(Path jvmTmp, boolean prepare) throws Exception {
        Files.createDirectories(jvmTmp);
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Djava.io.tmpdir=" + jvmTmp, "-cp", System.getProperty("java.class.path"), LoadOnce.class.getName()));
        if (prepare) {
            cmd.add("prepare");
        }
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(jvmTmp.resolve("out.txt").toFile()).start();
        assertTrue(p.waitFor(2, TimeUnit.MINUTES), "child JVM finished");
        assertEquals(0, p.exitValue(), Files.readString(jvmTmp.resolve("out.txt")));
        List<String> left = new ArrayList<>();
        for (File f : jvmTmp.toFile().listFiles()) {
            if (f.getName().startsWith("onnxruntime-java")) {
                left.add(f.getName());
            }
        }
        return left;
    }

    @Test
    void aJvmThatPreparesLeavesNoLoaderFolderAndReusesTheFixedOne() throws Exception {
        Path jvmTmp = tmp.resolve("jvm");
        assertEquals(List.of(), loaderFoldersAfterJvm(jvmTmp, true));
        assertEquals(List.of(), loaderFoldersAfterJvm(jvmTmp, true), "a second JVM uses the folder the first extracted");
        try (Stream<Path> s = Files.list(jvmTmp.resolve("magicdosa-ort-native"))) {
            assertEquals(1, s.count(), "one fixed folder");
        }
        assertTrue(Files.readString(jvmTmp.resolve("out.txt")).contains("magicdosa-ort-native"));
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            // the control: ONNX Runtime's own loader leaves its folder behind on Windows (a loaded DLL cannot be deleted)
            assertEquals(1, loaderFoldersAfterJvm(tmp.resolve("control"), false).size());
        }
    }
}
