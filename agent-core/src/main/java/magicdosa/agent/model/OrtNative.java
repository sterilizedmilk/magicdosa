package magicdosa.agent.model;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Loads ONNX Runtime's native libraries from one fixed folder instead of a fresh temporary folder per JVM
 * (docs/inference.md, "Native libraries").
 *
 * <p>Without {@code onnxruntime.native.path}, ONNX Runtime's Java loader extracts its DLLs into a new
 * {@code onnxruntime-java<number>} folder under the system temporary directory on every JVM start and tries to delete it
 * after loading. On Windows a loaded DLL cannot be deleted, neither then nor at exit, so every JVM left about 11 MB
 * behind (12-12 to 12-18: 2,962 folders, 33 GB, until the system drive filled). {@link #prepare()} extracts the
 * libraries once into {@code <base>/<platform>-<content hash>/} and sets {@code onnxruntime.native.path} to it, so the
 * loader's own temporary folder stays empty and is deleted.
 *
 * <p>Safe for many JVMs starting at once: each writes its own temporary file in the folder and moves it into place
 * atomically; a library already in place (same content, the hash is in the folder name) is used as it is and never
 * replaced, since another JVM may have it loaded.
 *
 * <p>Properties:
 * <ul>
 *   <li>{@code onnxruntime.native.path} set by the caller: used as given, nothing extracted.</li>
 *   <li>{@code magicdosa.ortNativeDir}: the base folder (default: {@code <java.io.tmpdir>/magicdosa-ort-native}).</li>
 *   <li>{@code magicdosa.ortTempCleanup} (default true): also delete {@code onnxruntime-java*} folders in the temporary
 *       directory last modified more than an hour ago, left by older builds. A folder whose DLL another JVM still has
 *       loaded cannot be deleted on Windows and is skipped.</li>
 * </ul>
 */
public final class OrtNative {
    /** The ONNX Runtime loader's property: a folder holding every native library it loads. */
    static final String NATIVE_PATH = "onnxruntime.native.path";
    /** The libraries ONNX Runtime 1.20's loader needs from the folder, in load order (CPU build). */
    static final List<String> LIBRARIES = List.of("onnxruntime", "onnxruntime4j_jni");
    /** Leftover loader folders younger than this are left alone (a JVM of an older build may still be extracting). */
    static final long STALE_MILLIS = TimeUnit.HOURS.toMillis(1);

    private static boolean prepared;

    private OrtNative() {
    }

    /**
     * Points ONNX Runtime at the fixed native folder (extracting it the first time), once per JVM. Call before the first
     * {@code OrtEnvironment.getEnvironment()}. A failure leaves the property unset: ONNX Runtime then loads as before.
     */
    public static synchronized void prepare() {
        if (prepared) {
            return;
        }
        prepared = true;
        if (Boolean.parseBoolean(System.getProperty("magicdosa.ortTempCleanup", "true"))) {
            cleanStale(Paths.get(System.getProperty("java.io.tmpdir")), System.currentTimeMillis() - STALE_MILLIS);
        }
        if (System.getProperty(NATIVE_PATH) != null) {
            return;
        }
        Path base = Paths.get(System.getProperty("magicdosa.ortNativeDir",
            Paths.get(System.getProperty("java.io.tmpdir"), "magicdosa-ort-native").toString()));
        try {
            Path dir = extract(base, platform(), OrtNative.class.getClassLoader());
            if (dir != null) {
                System.setProperty(NATIVE_PATH, dir.toAbsolutePath().toString());
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("ONNX Runtime native folder not prepared (" + e + "); the loader extracts to a temporary folder");
        }
    }

    /** ONNX Runtime's resource folder name for this platform, e.g. {@code win-x64} (its OnnxRuntime.initOsArch). */
    static String platform() {
        String os = System.getProperty("os.name", "generic").toLowerCase(Locale.ROOT);
        String osName = os.contains("mac") || os.contains("darwin") ? "osx" : os.contains("win") ? "win"
            : os.contains("nux") ? "linux" : null;
        String a = System.getProperty("os.arch", "generic").toLowerCase(Locale.ROOT);
        String arch = a.startsWith("amd64") || a.startsWith("x86_64") ? "x64" : a.startsWith("aarch64") ? "aarch64"
            : a.startsWith("x86") ? "x86" : a.startsWith("ppc64") ? "ppc64" : null;
        return osName == null || arch == null ? null : osName + "-" + arch;
    }

    /**
     * Extracts the platform's libraries from the class path into {@code base/<platform>-<hash>} (hash over every
     * library's bytes) unless they are there already, and returns that folder; null when the class path holds no
     * library for the platform (ONNX Runtime then finds them its own way).
     */
    static Path extract(Path base, String platform, ClassLoader loader) throws IOException {
        if (platform == null) {
            return null;
        }
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        for (String lib : LIBRARIES) {
            String file = System.mapLibraryName(lib);
            try (InputStream in = loader.getResourceAsStream("ai/onnxruntime/native/" + platform + "/" + file)) {
                if (in == null) {
                    return null;
                }
                byte[] b = in.readAllBytes();
                bytes.put(file, b);
                sha.update(file.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                sha.update(b);
            }
        }
        Path dir = base.resolve(platform + "-" + HexFormat.of().formatHex(sha.digest()).substring(0, 16));
        Files.createDirectories(dir);
        for (Map.Entry<String, byte[]> e : bytes.entrySet()) {
            place(dir.resolve(e.getKey()), e.getValue());
        }
        return dir;
    }

    /** Writes {@code b} to {@code target} through a private temporary file and an atomic move; an existing target stays. */
    private static void place(Path target, byte[] b) throws IOException {
        if (Files.isRegularFile(target) && Files.size(target) == b.length) {
            return; // same folder hash, same size: already extracted (maybe loaded by another JVM: never replaced)
        }
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName() + ".", ".part");
        try {
            Files.write(tmp, b);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target);
            }
        } catch (FileAlreadyExistsException | java.nio.file.AccessDeniedException e) {
            // another JVM placed it first (or has it loaded): use theirs if complete
            if (!(Files.isRegularFile(target) && Files.size(target) == b.length)) {
                throw e;
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        if (Files.size(target) != b.length) {
            throw new IOException(target + ": " + Files.size(target) + " bytes, expected " + b.length);
        }
    }

    /**
     * Deletes ONNX Runtime loader folders ({@code onnxruntime-java*}) in {@code tmp} last modified before
     * {@code olderThan}; returns how many went. Best effort: a file in use stays (and with it its folder).
     */
    static int cleanStale(Path tmp, long olderThan) {
        int removed = 0;
        List<Path> folders = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(tmp, "onnxruntime-java*")) {
            s.forEach(folders::add);
        } catch (IOException | RuntimeException e) {
            return 0;
        }
        for (Path f : folders) {
            try {
                if (!Files.isDirectory(f) || Files.getLastModifiedTime(f).toMillis() >= olderThan) {
                    continue;
                }
                boolean all = true;
                try (DirectoryStream<Path> s = Files.newDirectoryStream(f)) {
                    for (Path x : s) {
                        try {
                            Files.delete(x);
                        } catch (IOException e) {
                            all = false; // loaded by a live JVM
                        }
                    }
                }
                if (all) {
                    Files.delete(f);
                    removed++;
                }
            } catch (IOException | RuntimeException e) {
                // left for a later start
            }
        }
        return removed;
    }
}
