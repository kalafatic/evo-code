package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;

import java.util.List;
import java.util.Optional;

/**
 * One desktop backend (X11, optional Wayland subset, unavailable). Backends are selected
 * once by {@link DesktopAutomationService}; unsupported operations throw an explicit
 * {@link DesktopException} with a stable code rather than silently substituting a
 * different behavior.
 */
public interface DesktopBackend extends AutoCloseable {

    /** Backend id ({@code x11}, {@code wayland}, {@code unavailable}). */
    String name();

    String detail();

    boolean available();

    boolean screenshotAvailable();

    boolean inputAvailable();

    boolean windowManagementAvailable();

    boolean clipboardAvailable();

    List<String> limitations();

    /** Screenshot result with bounds and timing. */
    record Screenshot(byte[] bytes, String mimeType, int width, int height,
                      int originalWidth, int originalHeight, Bounds bounds,
                      long elapsedMs) {
    }

    List<DisplayInfo> displays();

    List<WindowInfo> windows();

    Optional<WindowInfo> activeWindow();

    Optional<WindowInfo> window(String windowId);

    void activateWindow(String windowId);

    void minimizeWindow(String windowId);

    void maximizeWindow(String windowId);

    void restoreWindow(String windowId);

    void moveResizeWindow(String windowId, int x, int y, int width, int height);

    /** Politely requests close (WM_DELETE_WINDOW / _NET_CLOSE_WINDOW); never force-kills. */
    void requestCloseWindow(String windowId);

    Screenshot capture(Bounds region);

    void moveMouse(int x, int y);

    void click(int x, int y, int button, int clicks);

    void drag(int fromX, int fromY, int toX, int toY, int durationMs);

    void scroll(int x, int y, int amount, int direction);

    void typeText(String text);

    void pressKey(String key);

    void hotkey(String combination);

    String readClipboard();

    void writeClipboard(String text);

    @Override
    void close();

    // ---- default explicit unsupported implementations ----

    default void unsupported(String operation) {
        throw new DesktopException("UNSUPPORTED_BY_BACKEND",
                operation + " is not supported by desktop backend '" + name()
                        + "': " + String.join("; ", limitations()));
    }
}
