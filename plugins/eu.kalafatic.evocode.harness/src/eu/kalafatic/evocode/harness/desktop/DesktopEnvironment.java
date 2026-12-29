package eu.kalafatic.evocode.harness.desktop;

import java.awt.GraphicsEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure desktop environment discovery used by capability reporting and backend selection.
 * Discovery never claims support that was not detected. No system packages are installed
 * or modified.
 */
public final class DesktopEnvironment {

    /** Machine facts that can be injected in tests without touching the real desktop. */
    public record MachineFacts(
            String osName,
            String osVersion,
            String javaVersion,
            boolean awtHeadless,
            Map<String, Boolean> libraries,
            Map<String, Boolean> utilities
    ) {
    }

    public record Probe(
            String osName,
            String osVersion,
            String javaVersion,
            String sessionType,
            String desktopEnvironment,
            boolean displayVariablePresent,
            boolean waylandDisplayPresent,
            boolean awtHeadless,
            Map<String, Boolean> libraries,
            Map<String, Boolean> utilities,
            Map<String, String> environment
    ) {
        public boolean x11Display() {
            return displayVariablePresent && !awtHeadless;
        }

        public boolean waylandSession() {
            return "wayland".equals(sessionType);
        }

        public boolean library(String name) {
            return libraries.getOrDefault(name, false);
        }

        public boolean utility(String name) {
            return utilities.getOrDefault(name, false);
        }

        public String summary() {
            return "os=" + osName + " session=" + sessionType + " desktop="
                    + desktopEnvironment + " display=" + displayVariablePresent
                    + " wayland=" + waylandDisplayPresent + " awtHeadless=" + awtHeadless;
        }
    }

    private static final List<String> LIBRARIES = List.of(
            "libX11.so.6", "libXtst.so.6", "libatspi.so.0",
            "libgobject-2.0.so.0", "libglib-2.0.so.0");
    private static final List<String> UTILITIES = List.of(
            "grim", "wtype", "ydotool", "wl-copy", "wl-paste", "gdbus", "xwininfo");

    private DesktopEnvironment() {
    }

    /** Probes the actual process environment (used by runtime capability discovery). */
    public static Probe probe() {
        return analyze(System.getenv(), collectFacts());
    }

    static MachineFacts collectFacts() {
        boolean headless;
        try {
            headless = GraphicsEnvironment.isHeadless();
        } catch (Throwable t) {
            headless = true;
        }
        Map<String, Boolean> libs = new LinkedHashMap<>();
        for (String lib : LIBRARIES) {
            libs.put(lib, libraryPresent(lib));
        }
        Map<String, Boolean> tools = new LinkedHashMap<>();
        for (String tool : UTILITIES) {
            tools.put(tool, commandPresent(tool, System.getenv("PATH")));
        }
        return new MachineFacts(System.getProperty("os.name", "unknown"),
                System.getProperty("os.version", ""),
                System.getProperty("java.version", ""), headless, libs, tools);
    }

    /** Pure analysis: allows deterministic tests of X11/Wayland/headless detection. */
    public static Probe analyze(Map<String, String> environment, MachineFacts facts) {
        Map<String, String> env = environment == null ? Map.of() : Map.copyOf(environment);
        String display = value(env, "DISPLAY", "WAYLAND_DISPLAY");
        String waylandDisplay = env.getOrDefault("WAYLAND_DISPLAY", "");
        String xdgSession = env.getOrDefault("XDG_SESSION_TYPE", "").strip().toLowerCase(
                Locale.ROOT);
        String sessionType;
        if ("wayland".equals(xdgSession) || !waylandDisplay.isBlank()) {
            sessionType = "wayland";
        } else if (!display.isBlank()) {
            sessionType = "x11";
        } else if ("x11".equals(xdgSession)) {
            sessionType = "x11";
        } else {
            sessionType = "headless";
        }
        String desktop = env.getOrDefault("XDG_CURRENT_DESKTOP",
                env.getOrDefault("DESKTOP_SESSION", ""));
        if (desktop == null || desktop.isBlank()) {
            desktop = "unknown";
        }
        Map<String, Boolean> libs = facts == null || facts.libraries() == null
                ? Map.of() : Map.copyOf(facts.libraries());
        Map<String, Boolean> tools = facts == null || facts.utilities() == null
                ? Map.of() : Map.copyOf(facts.utilities());
        return new Probe(facts == null ? System.getProperty("os.name", "unknown")
                        : facts.osName(),
                facts == null ? "" : facts.osVersion(),
                facts == null ? System.getProperty("java.version", "") : facts.javaVersion(),
                sessionType, desktop,
                !env.getOrDefault("DISPLAY", "").isBlank(), !waylandDisplay.isBlank(),
                facts != null && facts.awtHeadless(), libs, tools, env);
    }

    private static String value(Map<String, String> env, String... keys) {
        for (String key : keys) {
            String v = env.get(key);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    static boolean libraryPresent(String library) {
        if (library == null || library.isBlank()) {
            return false;
        }
        for (String dir : List.of("/lib/x86_64-linux-gnu", "/usr/lib/x86_64-linux-gnu",
                "/lib/aarch64-linux-gnu", "/usr/lib/aarch64-linux-gnu", "/lib64",
                "/usr/lib64", "/lib", "/usr/lib")) {
            if (Files.isRegularFile(Path.of(dir, library))) {
                return true;
            }
        }
        String javaLibraryPath = System.getProperty("java.library.path", "");
        for (String dir : javaLibraryPath.split(java.io.File.pathSeparator)) {
            if (!dir.isBlank() && Files.isRegularFile(Path.of(dir, library))) {
                return true;
            }
        }
        return false;
    }

    static boolean commandPresent(String command, String path) {
        if (command == null || command.isBlank()) {
            return false;
        }
        if (command.contains("/")) {
            return Files.isExecutable(Path.of(command));
        }
        String searchPath = path == null || path.isBlank()
                ? "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" : path;
        for (String dir : searchPath.split(java.io.File.pathSeparator)) {
            if (!dir.isBlank()) {
                Path candidate = Path.of(dir, command);
                if (Files.isExecutable(candidate) && !Files.isDirectory(candidate)) {
                    return true;
                }
            }
        }
        return false;
    }
}
