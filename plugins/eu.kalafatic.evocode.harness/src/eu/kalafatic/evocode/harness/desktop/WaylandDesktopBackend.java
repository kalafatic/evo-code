package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Honest Wayland backend subset. Native Wayland has no generic window-management protocol
 * available through Java standard APIs; this backend uses only detected optional command
 * line utilities ({@code grim} screenshot, {@code wtype} keyboard input, {@code wl-copy}/
 * {@code wl-paste} clipboard) and explicitly reports every unsupported capability. It does
 * not claim universal Wayland support.
 */
public final class WaylandDesktopBackend implements DesktopBackend {

    private final DesktopEnvironment.Probe probe;
    private final Path tempDir;
    private final int timeoutMs;
    private final boolean grim;
    private final boolean wtype;
    private final boolean wlCopy;
    private final boolean wlPaste;

    public WaylandDesktopBackend(DesktopEnvironment.Probe probe, Path tempDir, int timeoutMs) {
        this.probe = probe;
        this.tempDir = tempDir;
        this.timeoutMs = Math.max(500, timeoutMs);
        this.grim = probe != null && probe.utility("grim");
        this.wtype = probe != null && probe.utility("wtype");
        this.wlCopy = probe != null && probe.utility("wl-copy");
        this.wlPaste = probe != null && probe.utility("wl-paste");
    }

    @Override public String name() { return "wayland"; }

    @Override
    public String detail() {
        return "Wayland subset (no generic native window management; optional tools: "
                + "grim=" + grim + ", wtype=" + wtype + ", wl-copy=" + wlCopy
                + ", wl-paste=" + wlPaste + ")";
    }

    @Override
    public boolean available() {
        return probe != null && probe.waylandSession();
    }

    @Override public boolean screenshotAvailable() { return available() && grim; }
    @Override public boolean inputAvailable() { return available() && wtype; }
    @Override public boolean windowManagementAvailable() { return false; }
    @Override public boolean clipboardAvailable() { return available() && wlCopy && wlPaste; }

    @Override
    public List<String> limitations() {
        List<String> out = new ArrayList<>();
        if (!available()) {
            out.add("Not a Wayland session");
        }
        out.add("Native Wayland window discovery/activation is not supported by this backend");
        if (!grim) {
            out.add("Screenshot requires the optional 'grim' utility (not detected)");
        }
        if (!wtype) {
            out.add("Keyboard input requires the optional 'wtype' utility (not detected)");
        }
        out.add("Mouse/pointer input is not supported by this backend");
        if (!wlCopy || !wlPaste) {
            out.add("Clipboard requires optional 'wl-copy' and 'wl-paste' utilities");
        }
        if (probe != null && probe.displayVariablePresent()) {
            out.add("DISPLAY is set (XWayland); native Wayland windows remain limited");
        }
        return List.copyOf(out);
    }

    @Override
    public List<DisplayInfo> displays() {
        // Wayland display geometry is not available through Java AWT reliably; return
        // empty rather than fabricating dimensions. AT-SPI component extents remain usable.
        return List.of();
    }

    @Override public List<WindowInfo> windows() { throw unsupportedOp("Window enumeration"); }
    @Override public Optional<WindowInfo> activeWindow() { return Optional.empty(); }
    @Override public Optional<WindowInfo> window(String windowId) { return Optional.empty(); }
    @Override public void activateWindow(String windowId) { throw unsupportedOp("Window activation"); }
    @Override public void minimizeWindow(String windowId) { throw unsupportedOp("Window minimize"); }
    @Override public void maximizeWindow(String windowId) { throw unsupportedOp("Window maximize"); }
    @Override public void restoreWindow(String windowId) { throw unsupportedOp("Window restore"); }
    @Override public void moveResizeWindow(String windowId, int x, int y, int width, int height) {
        throw unsupportedOp("Window move/resize");
    }
    @Override public void requestCloseWindow(String windowId) {
        throw unsupportedOp("Window close");
    }

    @Override
    public Screenshot capture(Bounds region) {
        if (!screenshotAvailable()) {
            throw new DesktopException("SCREENSHOT_FAILED",
                    "Wayland screenshot requires optional 'grim' utility");
        }
        Path file = null;
        long started = System.nanoTime();
        try {
            Files.createDirectories(tempDir);
            file = Files.createTempFile(tempDir, "evo-code-wayland-shot-", ".png");
            List<String> cmd = new ArrayList<>();
            cmd.add("grim");
            if (region != null) {
                cmd.add("-g");
                cmd.add(region.x() + "," + region.y() + " " + region.width() + "x"
                        + region.height());
            }
            cmd.add(file.toString());
            ProcessResult result = run(cmd, null);
            if (result.exitCode != 0 || !Files.exists(file)) {
                throw new DesktopException("SCREENSHOT_FAILED",
                        "grim failed (exit " + result.exitCode + "): " + result.stderr);
            }
            byte[] bytes = Files.readAllBytes(file);
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
            if (image == null) {
                throw new DesktopException("SCREENSHOT_FAILED",
                        "grim produced unreadable image data");
            }
            int w = image.getWidth();
            int h = image.getHeight();
            Bounds bounds = region == null ? new Bounds(0, 0, w, h) : region;
            return new Screenshot(bytes, "image/png", w, h, w, h, bounds,
                    (System.nanoTime() - started) / 1_000_000L);
        } catch (DesktopException e) {
            throw e;
        } catch (Exception e) {
            throw new DesktopException("SCREENSHOT_FAILED",
                    "Wayland screenshot failed: " + e.getMessage(), e);
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // best effort temp cleanup
                }
            }
        }
    }

    private void requireInput(String operation) {
        if (!inputAvailable()) {
            throw new DesktopException("INPUT_UNAVAILABLE",
                    operation + " requires optional 'wtype' utility on Wayland");
        }
    }

    @Override public void moveMouse(int x, int y) { throw unsupportedOp("Mouse movement"); }
    @Override public void click(int x, int y, int button, int clicks) {
        throw unsupportedOp("Mouse click");
    }
    @Override public void drag(int fromX, int fromY, int toX, int toY, int durationMs) {
        throw unsupportedOp("Mouse drag");
    }
    @Override public void scroll(int x, int y, int amount, int direction) {
        throw unsupportedOp("Mouse scroll");
    }

    @Override
    public void typeText(String text) {
        requireInput("typeText");
        if (text == null || text.isEmpty()) {
            return;
        }
        ProcessResult result = run(List.of("wtype", "--", text), null);
        if (result.exitCode != 0) {
            throw new DesktopException("INPUT_FAILED",
                    "wtype typeText failed (exit " + result.exitCode + "): "
                            + result.stderr);
        }
    }

    @Override
    public void pressKey(String key) {
        requireInput("pressKey");
        String mapped = waylandKeyName(key);
        ProcessResult result = run(List.of("wtype", "-k", mapped), null);
        if (result.exitCode != 0) {
            throw new DesktopException("INPUT_FAILED",
                    "wtype pressKey failed (exit " + result.exitCode + "): "
                            + result.stderr);
        }
    }

    @Override
    public void hotkey(String combination) {
        requireInput("hotkey");
        String[] parts = combination.split("\\+");
        List<String> cmd = new ArrayList<>();
        cmd.add("wtype");
        List<String> modifiers = new ArrayList<>();
        String key = null;
        for (String raw : parts) {
            String part = raw.strip();
            if (part.isEmpty()) {
                throw new DesktopException("INVALID_ARGUMENT",
                        "Empty token in hotkey: " + combination);
            }
            switch (part.toLowerCase(Locale.ROOT)) {
                case "ctrl", "control" -> modifiers.add("ctrl");
                case "shift" -> modifiers.add("shift");
                case "alt" -> modifiers.add("alt");
                case "meta", "super", "win", "cmd", "command" -> modifiers.add("logo");
                default -> {
                    if (key == null) {
                        key = waylandKeyName(part);
                    } else {
                        throw new DesktopException("INVALID_ARGUMENT",
                                "Hotkey must contain one main key: " + combination);
                    }
                }
            }
        }
        if (key == null) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "Hotkey has no main key: " + combination);
        }
        for (String modifier : modifiers) {
            cmd.add("-M");
            cmd.add(modifier);
        }
        cmd.add("-k");
        cmd.add(key);
        for (int i = modifiers.size() - 1; i >= 0; i--) {
            cmd.add("-m");
            cmd.add(modifiers.get(i));
        }
        ProcessResult result = run(cmd, null);
        if (result.exitCode != 0) {
            throw new DesktopException("INPUT_FAILED",
                    "wtype hotkey failed (exit " + result.exitCode + "): "
                            + result.stderr);
        }
    }

    private static String waylandKeyName(String key) {
        return switch (key.toUpperCase(Locale.ROOT)) {
            case "ENTER", "RETURN" -> "Return";
            case "TAB" -> "Tab";
            case "ESC", "ESCAPE" -> "Escape";
            case "BACKSPACE" -> "BackSpace";
            case "DELETE", "DEL" -> "Delete";
            case "SPACE" -> "space";
            case "UP" -> "Up";
            case "DOWN" -> "Down";
            case "LEFT" -> "Left";
            case "RIGHT" -> "Right";
            default -> key.length() == 1 ? key.toLowerCase(Locale.ROOT) : key;
        };
    }

    @Override
    public String readClipboard() {
        if (!clipboardAvailable()) {
            throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                    "Wayland clipboard requires optional 'wl-paste' and 'wl-copy'");
        }
        ProcessResult result = run(List.of("wl-paste", "--no-newline"), null);
        if (result.exitCode != 0) {
            throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                    "wl-paste failed (exit " + result.exitCode + "): " + result.stderr);
        }
        return result.stdout;
    }

    @Override
    public void writeClipboard(String text) {
        if (!clipboardAvailable()) {
            throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                    "Wayland clipboard requires optional 'wl-copy' and 'wl-paste'");
        }
        ProcessResult result = run(List.of("wl-copy"), text == null ? "" : text);
        if (result.exitCode != 0) {
            throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                    "wl-copy failed (exit " + result.exitCode + "): " + result.stderr);
        }
    }

    @Override
    public void close() {
    }

    private DesktopException unsupportedOp(String operation) {
        return new DesktopException("UNSUPPORTED_BY_BACKEND",
                operation + " is not supported by the Wayland backend: "
                        + String.join("; ", limitations()));
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {
    }

    private ProcessResult run(List<String> command, String stdin) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (stdin != null) {
                builder.redirectInput(ProcessBuilder.Redirect.PIPE);
            }
            Process process = builder.start();
            if (stdin != null) {
                try (var out = process.getOutputStream()) {
                    out.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                process.getOutputStream().close();
            }
            byte[] outBytes = process.getInputStream().readAllBytes();
            byte[] errBytes = process.getErrorStream().readAllBytes();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new ProcessResult(-1, "", "utility timed out");
            }
            return new ProcessResult(process.exitValue(),
                    new String(outBytes, StandardCharsets.UTF_8),
                    new String(errBytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new ProcessResult(-1, "", e.getMessage() == null ? "failed" : e.getMessage());
        }
    }
}
