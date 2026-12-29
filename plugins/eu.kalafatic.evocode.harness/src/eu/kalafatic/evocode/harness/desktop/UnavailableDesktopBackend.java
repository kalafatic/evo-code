package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;

import java.util.List;
import java.util.Optional;

/** Explicit no-desktop backend: every interaction fails with a precise reason. */
public final class UnavailableDesktopBackend implements DesktopBackend {

    private final String reason;

    public UnavailableDesktopBackend(String reason) {
        this.reason = reason == null || reason.isBlank()
                ? "No graphical desktop session is available" : reason;
    }

    @Override public String name() { return "unavailable"; }
    @Override public String detail() { return reason; }
    @Override public boolean available() { return false; }
    @Override public boolean screenshotAvailable() { return false; }
    @Override public boolean inputAvailable() { return false; }
    @Override public boolean windowManagementAvailable() { return false; }
    @Override public boolean clipboardAvailable() { return false; }
    @Override public List<String> limitations() { return List.of(reason); }
    @Override public List<DisplayInfo> displays() { return List.of(); }
    @Override public List<WindowInfo> windows() {
        throw new DesktopException("DESKTOP_UNAVAILABLE", reason);
    }
    @Override public Optional<WindowInfo> activeWindow() { return Optional.empty(); }
    @Override public Optional<WindowInfo> window(String windowId) { return Optional.empty(); }
    @Override public void activateWindow(String windowId) { throw unavailable(); }
    @Override public void minimizeWindow(String windowId) { throw unavailable(); }
    @Override public void maximizeWindow(String windowId) { throw unavailable(); }
    @Override public void restoreWindow(String windowId) { throw unavailable(); }
    @Override public void moveResizeWindow(String windowId, int x, int y, int width, int height) {
        throw unavailable();
    }
    @Override public void requestCloseWindow(String windowId) { throw unavailable(); }
    @Override public Screenshot capture(Bounds region) { throw unavailable(); }
    @Override public void moveMouse(int x, int y) { throw unavailable(); }
    @Override public void click(int x, int y, int button, int clicks) { throw unavailable(); }
    @Override public void drag(int fromX, int fromY, int toX, int toY, int durationMs) {
        throw unavailable();
    }
    @Override public void scroll(int x, int y, int amount, int direction) {
        throw unavailable();
    }
    @Override public void typeText(String text) { throw unavailable(); }
    @Override public void pressKey(String key) { throw unavailable(); }
    @Override public void hotkey(String combination) { throw unavailable(); }
    @Override public String readClipboard() { throw unavailable(); }
    @Override public void writeClipboard(String text) { throw unavailable(); }
    @Override public void close() {
    }

    private DesktopException unavailable() {
        return new DesktopException("DESKTOP_UNAVAILABLE", reason);
    }
}
