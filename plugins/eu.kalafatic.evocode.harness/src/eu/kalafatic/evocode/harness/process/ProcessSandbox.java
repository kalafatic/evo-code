package eu.kalafatic.evocode.harness.process;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Operating-system sandbox policy for {@link ExecutionService}.
 *
 * <p>Mode is selected by system property or environment variable
 * {@code evo-code.sandbox.mode}: {@code auto} (default; enforce when the platform supports
 * Landlock, otherwise fall back for compatibility), {@code required} (fail closed when
 * OS isolation is unavailable), or {@code disabled} (explicit opt-out for diagnostics).
 * When enforced, the child runs under a Landlock ruleset: read-only access to system
 * runtime paths and the Maven repository, read-write access only to the workspace and a
 * private temporary directory, and TCP network bind/connect denied. Application-level
 * path containment in {@code ToolEngine} remains an additional layer, not a replacement.</p>
 */
public final class ProcessSandbox {

    public enum Mode {
        AUTO,
        REQUIRED,
        DISABLED
    }

    public static final String MODE_PROPERTY = "evo-code.sandbox.mode";
    public static final String MODE_ENV = "EVO_CODE_SANDBOX_MODE";

    /** Prepared command plan. {@code tempDir} is non-null only when sandboxed. */
    public record Plan(List<String> command, Path tempDir, boolean sandboxed, String backend) {
        public Plan {
            command = List.copyOf(command);
        }
    }

    private static volatile Boolean available;
    private static volatile String helperClasspath;

    private ProcessSandbox() {
    }

    public static Mode configuredMode() {
        String raw = System.getProperty(MODE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(MODE_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return Mode.AUTO;
        }
        return switch (raw.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "required", "require", "strict", "enforce" -> Mode.REQUIRED;
            case "disabled", "off", "false", "none" -> Mode.DISABLED;
            default -> Mode.AUTO;
        };
    }

    /** True when the Landlock helper is available on this platform. Cached per JVM. */
    public static boolean available() {
        Boolean cached = available;
        if (cached != null) {
            return cached;
        }
        synchronized (ProcessSandbox.class) {
            if (available != null) {
                return available;
            }
            available = probe();
            return available;
        }
    }

    /** Resets the cached probe (test/diagnostic support only). */
    static void resetProbeForTests() {
        available = null;
    }

    private static boolean probe() {
        String classpath = helperClasspath();
        if (classpath == null) {
            return false;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(javaExecutable(),
                    "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
                    SandboxLauncher.class.getName(), "--probe");
            stripJvmEnv(builder.environment());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String helperClasspath() {
        String cached = helperClasspath;
        if (cached != null) {
            return cached;
        }
        try {
            URL location = SandboxLauncher.class.getProtectionDomain()
                    .getCodeSource().getLocation();
            if (location == null) {
                return null;
            }
            Path path = Path.of(location.toURI());
            if (!Files.exists(path)) {
                return null;
            }
            helperClasspath = path.toAbsolutePath().toString();
            return helperClasspath;
        } catch (Exception e) {
            return null;
        }
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void stripJvmEnv(Map<String, String> environment) {
        environment.remove("JAVA_TOOL_OPTIONS");
        environment.remove("_JAVA_OPTIONS");
        environment.remove("JDK_JAVA_OPTIONS");
    }

    /**
     * Prepares the command/environment for one execution. Mutates {@code environment} in
     * place to apply sandbox temp settings and remove JVM injection variables from the
     * helper process (they are restored for the actual child command).
     */
    public static Plan prepare(List<String> originalCommand, Path cwd, Path workspaceRoot,
                               Map<String, String> environment) throws IOException {
        return prepare(originalCommand, cwd, workspaceRoot, environment, false);
    }

    /**
     * Prepares the command/environment for one execution. When
     * {@code readOnlyWorkspace} is true the workspace is granted read-only access only
     * (OS-enforced, inheritable by descendants), used for read-only agent roles.
     */
    public static Plan prepare(List<String> originalCommand, Path cwd, Path workspaceRoot,
                               Map<String, String> environment, boolean readOnlyWorkspace)
            throws IOException {
        return prepare(originalCommand, cwd, workspaceRoot, environment, readOnlyWorkspace,
                List.of());
    }

    /**
     * Prepares an execution inside a read-only workspace while allowing writes strictly to
     * explicit build output directories (for example Maven {@code target}). Used by
     * read-only verification roles that must run builds/tests without being able to modify
     * source files. Paths outside the workspace are ignored.
     */
    public static Plan prepare(List<String> originalCommand, Path cwd, Path workspaceRoot,
                               Map<String, String> environment, boolean readOnlyWorkspace,
                               List<Path> additionalWritablePaths) throws IOException {
        Mode mode = configuredMode();
        if (mode == Mode.DISABLED) {
            return new Plan(originalCommand, null, false, "disabled");
        }
        Path workspace = workspaceRoot != null ? workspaceRoot : cwd;
        if (cwd == null || workspace == null) {
            if (mode == Mode.REQUIRED) {
                throw new IOException("OS sandbox required but execution has no cwd/workspace "
                        + "root to confine");
            }
            return new Plan(originalCommand, null, false, "none");
        }
        if (!available()) {
            if (mode == Mode.REQUIRED) {
                throw new IOException("OS sandbox required (Landlock ABI >= 4) but unavailable");
            }
            return new Plan(originalCommand, null, false, "none");
        }
        Path realWorkspace;
        try {
            realWorkspace = workspace.toRealPath();
        } catch (IOException e) {
            realWorkspace = workspace.toAbsolutePath().normalize();
        }
        Path realCwd;
        try {
            realCwd = cwd.toRealPath();
        } catch (IOException e) {
            realCwd = cwd.toAbsolutePath().normalize();
        }
        Path temp = Files.createTempDirectory(
                Path.of(System.getProperty("java.io.tmpdir", "/tmp")), "evo-code-sandbox-");
        try {
            // JVM injection variables are removed from the helper itself to avoid extra
            // "Picked up" diagnostics on every tool call; they are restored explicitly
            // for the real child command.
            String originalJavaToolOptions = environment.remove("JAVA_TOOL_OPTIONS");
            String originalJavaOptions = environment.remove("_JAVA_OPTIONS");
            String originalJdkOptions = environment.remove("JDK_JAVA_OPTIONS");
            String javaToolOptions = (originalJavaToolOptions == null || originalJavaToolOptions.isBlank()
                    ? "" : originalJavaToolOptions.strip() + " ")
                    + "-Djava.io.tmpdir=" + temp + " -XX:-UsePerfData";
            List<String> restore = new ArrayList<>();
            restore.add("JAVA_TOOL_OPTIONS=" + javaToolOptions);
            if (originalJavaOptions != null && !originalJavaOptions.isBlank()) {
                restore.add("_JAVA_OPTIONS=" + originalJavaOptions);
            }
            if (originalJdkOptions != null && !originalJdkOptions.isBlank()) {
                restore.add("JDK_JAVA_OPTIONS=" + originalJdkOptions);
            }
            environment.put("TMPDIR", temp.toString());
            environment.put("TMP", temp.toString());
            environment.put("TEMP", temp.toString());

            Set<String> readOnly = new LinkedHashSet<>();
            for (String systemPath : List.of("/usr", "/bin", "/sbin", "/lib", "/lib64",
                    "/etc", "/proc", "/sys")) {
                Path candidate = Path.of(systemPath);
                if (Files.exists(candidate)) {
                    readOnly.add(systemPath);
                }
            }
            addMavenRepository(readOnly, environment);
            Path mavenWrapper = Path.of(System.getProperty("user.home", ""), ".m2", "wrapper");
            if (Files.exists(mavenWrapper)) {
                readOnly.add(mavenWrapper.toAbsolutePath().toString());
            }

            List<String> command = new ArrayList<>();
            command.add(javaExecutable());
            command.add("--enable-native-access=ALL-UNNAMED");
            command.add("-cp");
            command.add(helperClasspath());
            command.add(SandboxLauncher.class.getName());
            for (String path : readOnly) {
                command.add("--ro");
                command.add(path);
            }
            if (readOnlyWorkspace) {
                command.add("--ro");
                command.add(realWorkspace.toString());
                if (additionalWritablePaths != null) {
                    for (Path candidate : additionalWritablePaths) {
                        if (candidate == null) {
                            continue;
                        }
                        Path normalized;
                        try {
                            normalized = candidate.toRealPath();
                        } catch (IOException e) {
                            normalized = candidate.toAbsolutePath().normalize();
                        }
                        // Only allow build output directories strictly contained in the
                        // workspace; never widen access to arbitrary paths.
                        if (!normalized.startsWith(realWorkspace)
                                || normalized.equals(realWorkspace)
                                || !Files.isDirectory(normalized)) {
                            continue;
                        }
                        command.add("--rw");
                        command.add(normalized.toString());
                    }
                }
            } else {
                command.add("--rw");
                command.add(realWorkspace.toString());
            }
            command.add("--rw");
            command.add(temp.toAbsolutePath().toString());
            command.add("--cwd");
            command.add(realCwd.toString());
            for (String restoreEntry : restore) {
                command.add("--restore");
                command.add(restoreEntry);
            }
            command.add("--");
            command.addAll(originalCommand);
            return new Plan(command, temp, true, "landlock");
        } catch (RuntimeException e) {
            cleanup(temp);
            throw e;
        }
    }

    private static void addMavenRepository(Set<String> readOnly, Map<String, String> environment) {
        Set<Path> homes = new LinkedHashSet<>();
        String envHome = environment.get("HOME");
        if (envHome != null && !envHome.isBlank()) {
            homes.add(Path.of(envHome));
        }
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            homes.add(Path.of(userHome));
        }
        String mavenUserHome = environment.get("MAVEN_USER_HOME");
        if (mavenUserHome != null && !mavenUserHome.isBlank()) {
            homes.add(Path.of(mavenUserHome));
        }
        for (Path home : homes) {
            Path m2 = home.resolve(".m2");
            if (Files.isDirectory(m2)) {
                readOnly.add(m2.toAbsolutePath().toString());
            }
        }
    }

    /** Best-effort recursive cleanup of the per-execution sandbox temp directory. */
    public static void cleanup(Path tempDir) {
        if (tempDir == null || !Files.exists(tempDir)) {
            return;
        }
        try (var paths = Files.walk(tempDir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup
        }
    }
}
