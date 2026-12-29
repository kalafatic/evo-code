package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;

import javax.imageio.ImageIO;
import java.awt.AWTException;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Linux X11 desktop backend: Java AWT Robot for screenshot/input plus Java 25 FFM against
 * the system libX11 for window discovery and EWMH window management. No external xdotool
 * or wmctrl dependency is required. On XWayland the same X11 path is used for XWayland
 * windows and reports native Wayland limitations explicitly.
 */
public final class X11DesktopBackend implements DesktopBackend {

    private final X11Native x11;
    private final Robot robot;
    private final String unavailableReason;
    private final Object inputLock = new Object();
    private volatile boolean closed;

    public X11DesktopBackend() {
        X11Native nativeHandle = null;
        String reason = null;
        try {
            nativeHandle = new X11Native();
        } catch (Throwable t) {
            reason = "X11 native library/display unavailable: " + t.getMessage();
        }
        this.x11 = nativeHandle;
        Robot created = null;
        if (nativeHandle == null) {
            reason = reason == null ? "X11 display unavailable" : reason;
        } else {
            try {
                if (GraphicsEnvironment.isHeadless()) {
                    reason = "AWT reports headless environment (no DISPLAY)";
                } else {
                    created = new Robot();
                    created.setAutoDelay(15);
                    created.setAutoWaitForIdle(false);
                }
            } catch (AWTException | RuntimeException e) {
                reason = "Java AWT Robot unavailable: " + e.getMessage();
            }
        }
        if (reason != null && created != null) {
            reason = null;
        }
        this.robot = created;
        this.unavailableReason = reason;
    }

    private boolean x11Available() {
        return x11 != null && !closed;
    }

    private boolean robotAvailable() {
        return robot != null && !closed;
    }

    @Override
    public String name() {
        return "x11";
    }

    @Override
    public String detail() {
        return "X11 EWMH/Xlib window management via Java 25 FFM + Java AWT Robot screenshot/input"
                + (robotAvailable() ? "" : " (Robot unavailable)");
    }

    @Override
    public boolean available() {
        return x11Available() && !GraphicsEnvironment.isHeadless();
    }

    @Override
    public boolean screenshotAvailable() {
        return robotAvailable();
    }

    @Override
    public boolean inputAvailable() {
        return robotAvailable();
    }

    @Override
    public boolean windowManagementAvailable() {
        return x11Available();
    }

    @Override
    public boolean clipboardAvailable() {
        if (!robotAvailable()) {
            return false;
        }
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public List<String> limitations() {
        List<String> out = new ArrayList<>();
        if (unavailableReason != null) {
            out.add(unavailableReason);
        }
        if (!x11Available()) {
            out.add("X11 window discovery/management unavailable");
        }
        if (!robotAvailable()) {
            out.add("AWT Robot screenshot/input unavailable");
        }
        return List.copyOf(out);
    }

    @Override
    public List<DisplayInfo> displays() {
        List<DisplayInfo> out = new ArrayList<>();
        try {
            GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
            GraphicsDevice defaultDevice = ge.getDefaultScreenDevice();
            for (GraphicsDevice device : ge.getScreenDevices()) {
                GraphicsConfiguration gc = device.getDefaultConfiguration();
                Rectangle b = gc.getBounds();
                out.add(new DisplayInfo(device.getIDstring(),
                        defaultDevice != null
                                && device.getIDstring().equals(defaultDevice.getIDstring()),
                        new Bounds(b.x, b.y, b.width, b.height),
                        gc.getDefaultTransform().getScaleX(),
                        gc.getDefaultTransform().getScaleY()));
            }
        } catch (Throwable t) {
            if (out.isEmpty()) {
                // keep honest empty result rather than fabricating a display
            }
        }
        return List.copyOf(out);
    }

    private Bounds virtualBounds() {
        List<DisplayInfo> displays = displays();
        if (displays.isEmpty()) {
            throw new DesktopException("SCREENSHOT_FAILED",
                    "No display geometry available (headless or AWT unavailable)");
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (DisplayInfo d : displays) {
            minX = Math.min(minX, d.bounds().x());
            minY = Math.min(minY, d.bounds().y());
            maxX = Math.max(maxX, d.bounds().x() + d.bounds().width());
            maxY = Math.max(maxY, d.bounds().y() + d.bounds().height());
        }
        return new Bounds(minX, minY, maxX - minX, maxY - minY);
    }

    // ------------------------------------------------------------- windows

    @Override
    public List<WindowInfo> windows() {
        if (!x11Available()) {
            throw new DesktopException("WINDOW_MANAGEMENT_UNAVAILABLE",
                    unavailableReason == null ? "X11 unavailable" : unavailableReason);
        }
        return x11.windows();
    }

    @Override
    public Optional<WindowInfo> activeWindow() {
        if (!x11Available()) {
            return Optional.empty();
        }
        return x11.activeWindow();
    }

    @Override
    public Optional<WindowInfo> window(String windowId) {
        if (!x11Available()) {
            return Optional.empty();
        }
        return x11.window(windowId);
    }

    @Override
    public void activateWindow(String windowId) {
        requireWindowManagement("activateWindow");
        x11.activate(parseWindowId(windowId));
    }

    @Override
    public void minimizeWindow(String windowId) {
        requireWindowManagement("minimizeWindow");
        x11.minimize(parseWindowId(windowId));
    }

    @Override
    public void maximizeWindow(String windowId) {
        requireWindowManagement("maximizeWindow");
        x11.maximize(parseWindowId(windowId));
    }

    @Override
    public void restoreWindow(String windowId) {
        requireWindowManagement("restoreWindow");
        x11.restore(parseWindowId(windowId));
    }

    @Override
    public void moveResizeWindow(String windowId, int x, int y, int width, int height) {
        requireWindowManagement("moveResizeWindow");
        if (width <= 0 || height <= 0) {
            throw new DesktopException("INVALID_ARGUMENT", "Window width/height must be positive");
        }
        x11.moveResize(parseWindowId(windowId), x, y, width, height);
    }

    @Override
    public void requestCloseWindow(String windowId) {
        requireWindowManagement("requestCloseWindow");
        x11.requestClose(parseWindowId(windowId));
    }

    private void requireWindowManagement(String operation) {
        if (!x11Available()) {
            throw new DesktopException("WINDOW_MANAGEMENT_UNAVAILABLE",
                    operation + " unavailable: "
                            + (unavailableReason == null ? "X11 unavailable"
                            : unavailableReason));
        }
    }

    private static long parseWindowId(String id) {
        if (id == null || id.isBlank()) {
            throw new DesktopException("WINDOW_NOT_FOUND", "Window id is required");
        }
        String text = id.strip();
        try {
            return text.startsWith("0x") || text.startsWith("0X")
                    ? Long.parseUnsignedLong(text.substring(2), 16)
                    : Long.parseUnsignedLong(text, 10);
        } catch (NumberFormatException e) {
            throw new DesktopException("WINDOW_NOT_FOUND", "Invalid window id: " + id);
        }
    }

    // ---------------------------------------------------------- screenshot

    @Override
    public Screenshot capture(Bounds region) {
        if (!robotAvailable()) {
            throw new DesktopException("SCREENSHOT_FAILED",
                    "Screenshot capture unavailable: "
                            + (unavailableReason == null ? "Robot unavailable"
                            : unavailableReason));
        }
        Bounds requested = region == null ? virtualBounds() : region;
        if (requested.width() <= 0 || requested.height() <= 0) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "Capture region must have positive width and height");
        }
        // Validate integer overflow-safe bounds against the virtual desktop.
        Bounds virtual = virtualBounds();
        long x0 = Math.max(virtual.x(), requested.x());
        long y0 = Math.max(virtual.y(), requested.y());
        long x1 = Math.min((long) virtual.x() + virtual.width(),
                (long) requested.x() + requested.width());
        long y1 = Math.min((long) virtual.y() + virtual.height(),
                (long) requested.y() + requested.height());
        if (x1 <= x0 || y1 <= y0) {
            throw new DesktopException("INVALID_COORDINATES",
                    "Capture region is outside the virtual desktop " + virtual);
        }
        Bounds actual = new Bounds((int) x0, (int) y0, (int) (x1 - x0),
                (int) (y1 - y0));
        long started = System.nanoTime();
        try {
            BufferedImage image;
            synchronized (inputLock) {
                image = robot.createScreenCapture(new Rectangle(actual.x(), actual.y(),
                        actual.width(), actual.height()));
            }
            int ow = image.getWidth();
            int oh = image.getHeight();
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            if (!ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("PNG writer unavailable");
            }
            long elapsed = (System.nanoTime() - started) / 1_000_000L;
            return new Screenshot(out.toByteArray(), "image/png", ow, oh, ow, oh, actual,
                    elapsed);
        } catch (DesktopException e) {
            throw e;
        } catch (Throwable t) {
            throw new DesktopException("SCREENSHOT_FAILED",
                    "Screenshot capture failed: " + t.getMessage(), t);
        }
    }

    // ---------------------------------------------------------------- input

    private Robot requireRobot(String operation) {
        if (!robotAvailable()) {
            throw new DesktopException("INPUT_UNAVAILABLE",
                    operation + " unavailable: "
                            + (unavailableReason == null ? "Robot unavailable"
                            : unavailableReason));
        }
        return robot;
    }

    private void validatePoint(int x, int y) {
        Bounds b = virtualBounds();
        if (!b.contains(x, y)) {
            throw new DesktopException("INVALID_COORDINATES",
                    "Point (" + x + "," + y + ") is outside virtual desktop " + b);
        }
    }

    @Override
    public void moveMouse(int x, int y) {
        synchronized (inputLock) {
            validatePoint(x, y);
            requireRobot("moveMouse").mouseMove(x, y);
        }
    }

    @Override
    public void click(int x, int y, int button, int clicks) {
        synchronized (inputLock) {
            validatePoint(x, y);
            Robot r = requireRobot("click");
            int mask = switch (button) {
                case 1 -> InputEvent.BUTTON1_DOWN_MASK;
                case 2 -> InputEvent.BUTTON2_DOWN_MASK;
                case 3 -> InputEvent.BUTTON3_DOWN_MASK;
                default -> throw new DesktopException("INVALID_ARGUMENT",
                        "Mouse button must be 1, 2 or 3");
            };
            int count = Math.max(1, Math.min(3, clicks));
            r.mouseMove(x, y);
            r.waitForIdle();
            for (int i = 0; i < count; i++) {
                r.mousePress(mask);
                r.mouseRelease(mask);
                r.delay(70);
            }
        }
    }

    @Override
    public void drag(int fromX, int fromY, int toX, int toY, int durationMs) {
        synchronized (inputLock) {
            validatePoint(fromX, fromY);
            validatePoint(toX, toY);
            Robot r = requireRobot("drag");
            int duration = Math.max(80, Math.min(10_000, durationMs));
            r.mouseMove(fromX, fromY);
            r.waitForIdle();
            r.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            try {
                int steps = Math.max(8, Math.min(60, duration / 20));
                for (int i = 1; i <= steps; i++) {
                    double t = (double) i / steps;
                    int x = (int) Math.round(fromX + (toX - fromX) * t);
                    int y = (int) Math.round(fromY + (toY - fromY) * t);
                    r.mouseMove(x, y);
                    r.delay(Math.max(1, duration / steps));
                }
            } finally {
                r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
            }
        }
    }

    @Override
    public void scroll(int x, int y, int amount, int direction) {
        synchronized (inputLock) {
            validatePoint(x, y);
            Robot r = requireRobot("scroll");
            int notches = Math.max(-40, Math.min(40, amount));
            if (notches == 0) {
                return;
            }
            r.mouseMove(x, y);
            r.waitForIdle();
            boolean horizontal = direction == 2 || direction == 3;
            if (horizontal) {
                r.keyPress(KeyEvent.VK_SHIFT);
            }
            try {
                int wheel = horizontal ? -notches : -notches;
                for (int i = 0; i < Math.abs(wheel); i++) {
                    r.mouseWheel(wheel > 0 ? 1 : -1);
                    r.delay(25);
                }
            } finally {
                if (horizontal) {
                    r.keyRelease(KeyEvent.VK_SHIFT);
                }
            }
        }
    }

    @Override
    public void typeText(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (text.length() > 10_000) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "Text input is bounded to 10000 characters");
        }
        synchronized (inputLock) {
            Robot r = requireRobot("typeText");
            String previous = null;
            boolean clipboardWorked = false;
            try {
                var clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
                try {
                    Object data = clipboard.getData(DataFlavor.stringFlavor);
                    if (data instanceof String s) {
                        previous = s;
                    }
                } catch (Exception ignored) {
                    // no previous text clipboard content to preserve
                }
                clipboard.setContents(new StringSelection(text), null);
                clipboardWorked = true;
                r.keyPress(KeyEvent.VK_CONTROL);
                r.keyPress(KeyEvent.VK_V);
                r.keyRelease(KeyEvent.VK_V);
                r.keyRelease(KeyEvent.VK_CONTROL);
                r.delay(120);
                r.waitForIdle();
            } catch (Throwable clipboardFailure) {
                clipboardWorked = false;
            } finally {
                if (clipboardWorked && previous != null) {
                    try {
                        Toolkit.getDefaultToolkit().getSystemClipboard()
                                .setContents(new StringSelection(previous), null);
                    } catch (Throwable ignored) {
                        // best effort restore
                    }
                }
            }
            if (!clipboardWorked) {
                typeViaKeyEvents(r, text);
            }
        }
    }

    private void typeViaKeyEvents(Robot r, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                tap(r, KeyEvent.VK_ENTER);
                continue;
            }
            if (c == '\t') {
                tap(r, KeyEvent.VK_TAB);
                continue;
            }
            KeyStroke stroke = strokeForChar(c);
            if (stroke == null) {
                throw new DesktopException("ACTION_NOT_SUPPORTED",
                        "Character cannot be typed directly: U+"
                                + Integer.toHexString(c));
            }
            if (stroke.shift()) {
                r.keyPress(KeyEvent.VK_SHIFT);
            }
            tap(r, stroke.vk());
            if (stroke.shift()) {
                r.keyRelease(KeyEvent.VK_SHIFT);
            }
            r.delay(8);
        }
    }

    @Override
    public void pressKey(String key) {
        if (key == null || key.isBlank()) {
            throw new DesktopException("INVALID_ARGUMENT", "key is required");
        }
        synchronized (inputLock) {
            Robot r = requireRobot("pressKey");
            KeyStroke resolved = resolveKey(key.strip());
            if (resolved == null) {
                throw new DesktopException("ACTION_NOT_SUPPORTED",
                        "Unsupported key: " + key);
            }
            if (resolved.shift()) {
                r.keyPress(KeyEvent.VK_SHIFT);
            }
            tap(r, resolved.vk());
            if (resolved.shift()) {
                r.keyRelease(KeyEvent.VK_SHIFT);
            }
        }
    }

    @Override
    public void hotkey(String combination) {
        if (combination == null || combination.isBlank()) {
            throw new DesktopException("INVALID_ARGUMENT", "hotkey combination is required");
        }
        synchronized (inputLock) {
            Robot r = requireRobot("hotkey");
            String[] parts = combination.split("\\+");
            List<Integer> modifiers = new ArrayList<>();
            boolean needsShift = false;
            KeyStroke key = null;
            for (String rawPart : parts) {
                String part = rawPart.strip();
                if (part.isEmpty()) {
                    throw new DesktopException("INVALID_ARGUMENT",
                            "Empty token in hotkey: " + combination);
                }
                Integer modifier = modifierKey(part);
                if (modifier != null && key == null) {
                    modifiers.add(modifier);
                } else if (key == null) {
                    key = resolveKey(part);
                    if (key == null) {
                        throw new DesktopException("ACTION_NOT_SUPPORTED",
                                "Unsupported hotkey token: " + part);
                    }
                    needsShift = key.shift();
                } else {
                    throw new DesktopException("INVALID_ARGUMENT",
                            "Hotkey must contain one main key: " + combination);
                }
            }
            if (key == null) {
                throw new DesktopException("INVALID_ARGUMENT",
                        "Hotkey has no main key: " + combination);
            }
            if (needsShift && !modifiers.contains(KeyEvent.VK_SHIFT)) {
                modifiers.add(KeyEvent.VK_SHIFT);
            }
            for (int modifier : modifiers) {
                r.keyPress(modifier);
            }
            tap(r, key.vk());
            for (int i = modifiers.size() - 1; i >= 0; i--) {
                r.keyRelease(modifiers.get(i));
            }
        }
    }

    private record KeyStroke(int vk, boolean shift) {
    }

    private static void tap(Robot robot, int vk) {
        robot.keyPress(vk);
        robot.keyRelease(vk);
        robot.delay(25);
    }

    private static Integer modifierKey(String token) {
        return switch (token.toUpperCase(Locale.ROOT)) {
            case "CTRL", "CONTROL" -> KeyEvent.VK_CONTROL;
            case "SHIFT" -> KeyEvent.VK_SHIFT;
            case "ALT" -> KeyEvent.VK_ALT;
            case "META", "SUPER", "WIN", "CMD", "COMMAND" -> KeyEvent.VK_META;
            default -> null;
        };
    }

    private static KeyStroke resolveKey(String token) {
        Integer named = namedKey(token);
        if (named != null) {
            return new KeyStroke(named, false);
        }
        if (token.length() == 1) {
            return strokeForChar(token.charAt(0));
        }
        return null;
    }

    private static Integer namedKey(String token) {
        return switch (token.toUpperCase(Locale.ROOT)) {
            case "ENTER", "RETURN" -> KeyEvent.VK_ENTER;
            case "TAB" -> KeyEvent.VK_TAB;
            case "ESC", "ESCAPE" -> KeyEvent.VK_ESCAPE;
            case "BACKSPACE" -> KeyEvent.VK_BACK_SPACE;
            case "DELETE", "DEL" -> KeyEvent.VK_DELETE;
            case "SPACE" -> KeyEvent.VK_SPACE;
            case "UP" -> KeyEvent.VK_UP;
            case "DOWN" -> KeyEvent.VK_DOWN;
            case "LEFT" -> KeyEvent.VK_LEFT;
            case "RIGHT" -> KeyEvent.VK_RIGHT;
            case "HOME" -> KeyEvent.VK_HOME;
            case "END" -> KeyEvent.VK_END;
            case "PAGE_UP", "PAGEUP" -> KeyEvent.VK_PAGE_UP;
            case "PAGE_DOWN", "PAGEDOWN" -> KeyEvent.VK_PAGE_DOWN;
            case "INSERT", "INS" -> KeyEvent.VK_INSERT;
            case "F1" -> KeyEvent.VK_F1;
            case "F2" -> KeyEvent.VK_F2;
            case "F3" -> KeyEvent.VK_F3;
            case "F4" -> KeyEvent.VK_F4;
            case "F5" -> KeyEvent.VK_F5;
            case "F6" -> KeyEvent.VK_F6;
            case "F7" -> KeyEvent.VK_F7;
            case "F8" -> KeyEvent.VK_F8;
            case "F9" -> KeyEvent.VK_F9;
            case "F10" -> KeyEvent.VK_F10;
            case "F11" -> KeyEvent.VK_F11;
            case "F12" -> KeyEvent.VK_F12;
            case "PLUS" -> KeyEvent.VK_PLUS;
            case "MINUS" -> KeyEvent.VK_MINUS;
            case "COMMA" -> KeyEvent.VK_COMMA;
            case "PERIOD" -> KeyEvent.VK_PERIOD;
            case "SLASH" -> KeyEvent.VK_SLASH;
            default -> null;
        };
    }

    private static KeyStroke strokeForChar(char c) {
        if (c >= 'a' && c <= 'z') {
            return new KeyStroke(KeyEvent.VK_A + (c - 'a'), false);
        }
        if (c >= 'A' && c <= 'Z') {
            return new KeyStroke(KeyEvent.VK_A + (c - 'A'), true);
        }
        if (c >= '0' && c <= '9') {
            return new KeyStroke(KeyEvent.VK_0 + (c - '0'), false);
        }
        return switch (c) {
            case ' ' -> new KeyStroke(KeyEvent.VK_SPACE, false);
            case '!' -> new KeyStroke(KeyEvent.VK_1, true);
            case '@' -> new KeyStroke(KeyEvent.VK_2, true);
            case '#' -> new KeyStroke(KeyEvent.VK_3, true);
            case '$' -> new KeyStroke(KeyEvent.VK_4, true);
            case '%' -> new KeyStroke(KeyEvent.VK_5, true);
            case '^' -> new KeyStroke(KeyEvent.VK_6, true);
            case '&' -> new KeyStroke(KeyEvent.VK_7, true);
            case '*' -> new KeyStroke(KeyEvent.VK_8, true);
            case '(' -> new KeyStroke(KeyEvent.VK_9, true);
            case ')' -> new KeyStroke(KeyEvent.VK_0, true);
            case '-' -> new KeyStroke(KeyEvent.VK_MINUS, false);
            case '_' -> new KeyStroke(KeyEvent.VK_MINUS, true);
            case '=' -> new KeyStroke(KeyEvent.VK_EQUALS, false);
            case '+' -> new KeyStroke(KeyEvent.VK_EQUALS, true);
            case '[' -> new KeyStroke(KeyEvent.VK_OPEN_BRACKET, false);
            case '{' -> new KeyStroke(KeyEvent.VK_OPEN_BRACKET, true);
            case ']' -> new KeyStroke(KeyEvent.VK_CLOSE_BRACKET, false);
            case '}' -> new KeyStroke(KeyEvent.VK_CLOSE_BRACKET, true);
            case '\\' -> new KeyStroke(KeyEvent.VK_BACK_SLASH, false);
            case '|' -> new KeyStroke(KeyEvent.VK_BACK_SLASH, true);
            case ';' -> new KeyStroke(KeyEvent.VK_SEMICOLON, false);
            case ':' -> new KeyStroke(KeyEvent.VK_SEMICOLON, true);
            case '\'' -> new KeyStroke(KeyEvent.VK_QUOTE, false);
            case '"' -> new KeyStroke(KeyEvent.VK_QUOTE, true);
            case ',' -> new KeyStroke(KeyEvent.VK_COMMA, false);
            case '<' -> new KeyStroke(KeyEvent.VK_COMMA, true);
            case '.' -> new KeyStroke(KeyEvent.VK_PERIOD, false);
            case '>' -> new KeyStroke(KeyEvent.VK_PERIOD, true);
            case '/' -> new KeyStroke(KeyEvent.VK_SLASH, false);
            case '?' -> new KeyStroke(KeyEvent.VK_SLASH, true);
            case '`' -> new KeyStroke(KeyEvent.VK_BACK_QUOTE, false);
            case '~' -> new KeyStroke(KeyEvent.VK_BACK_QUOTE, true);
            default -> null;
        };
    }

    @Override
    public String readClipboard() {
        synchronized (inputLock) {
            requireRobot("readClipboard");
            try {
                Object data = Toolkit.getDefaultToolkit().getSystemClipboard()
                        .getData(DataFlavor.stringFlavor);
                return data instanceof String s ? s : "";
            } catch (Throwable t) {
                throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                        "Clipboard read failed: " + t.getMessage(), t);
            }
        }
    }

    @Override
    public void writeClipboard(String text) {
        synchronized (inputLock) {
            requireRobot("writeClipboard");
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard()
                        .setContents(new StringSelection(text == null ? "" : text), null);
            } catch (Throwable t) {
                throw new DesktopException("CLIPBOARD_UNAVAILABLE",
                        "Clipboard write failed: " + t.getMessage(), t);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        if (x11 != null) {
            x11.close();
        }
    }

    // =====================================================================
    // X11 FFM implementation
    // =====================================================================

    private static final class X11Native {
        private static final Linker LINKER = Linker.nativeLinker();
        private static final SymbolLookup LIB = SymbolLookup.libraryLookup("libX11.so.6",
                Arena.global());
        private static final MethodHandle XOpenDisplay = handle("XOpenDisplay",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        private static final MethodHandle XCloseDisplay = handle("XCloseDisplay",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        private static final MethodHandle XDefaultRootWindow = handle("XDefaultRootWindow",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        private static final MethodHandle XInternAtom = handle("XInternAtom",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        private static final MethodHandle XGetWindowProperty = handle("XGetWindowProperty",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS));
        private static final MethodHandle XFree = handle("XFree",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        private static final MethodHandle XQueryTree = handle("XQueryTree",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        private static final MethodHandle XGetWindowAttributes = handle("XGetWindowAttributes",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        private static final MethodHandle XTranslateCoordinates = handle("XTranslateCoordinates",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        private static final MethodHandle XGetInputFocus = handle("XGetInputFocus",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        private static final MethodHandle XSendEvent = handle("XSendEvent",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        private static final MethodHandle XSync = handle("XSync",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT));
        private static final MethodHandle XFlush = handle("XFlush",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        private static final MethodHandle XRaiseWindow = handle("XRaiseWindow",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG));
        private static final MethodHandle XMapRaised = handle("XMapRaised",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG));
        private static final MethodHandle XSetInputFocus = handle("XSetInputFocus",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG));
        private static final MethodHandle XGetAtomName = handle("XGetAtomName",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG));
        private static final MethodHandle XInitThreads = handle("XInitThreads",
                FunctionDescriptor.of(ValueLayout.JAVA_INT));

        private final MemorySegment display;
        private final long root;
        private final Map<String, Long> atomCache = new HashMap<>();

        X11Native() {
            try {
                int initResult = (int) XInitThreads.invokeExact();
                if (initResult == 0) {
                    // XInitThreads failure is non-fatal for single-threaded access
                }
            } catch (Throwable ignored) {
                // optional thread initialization
            }
            try {
                display = (MemorySegment) XOpenDisplay.invokeExact(
                        (MemorySegment) MemorySegment.NULL);
            } catch (Throwable t) {
                throw new IllegalStateException("XOpenDisplay failed: " + t.getMessage(), t);
            }
            if (display == null || display.address() == 0) {
                throw new IllegalStateException("XOpenDisplay returned NULL (no DISPLAY)");
            }
            try {
                root = (long) XDefaultRootWindow.invokeExact(display);
            } catch (Throwable t) {
                throw new IllegalStateException("XDefaultRootWindow failed", t);
            }
        }

        private static MethodHandle handle(String name, FunctionDescriptor descriptor) {
            return LINKER.downcallHandle(LIB.find(name).orElseThrow(
                    () -> new IllegalStateException("Missing X11 symbol: " + name)),
                    descriptor);
        }

        synchronized long atom(String name) {
            Long cached = atomCache.get(name);
            if (cached != null) {
                return cached;
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment cName = arena.allocateFrom(name, StandardCharsets.UTF_8);
                long id = (long) XInternAtom.invokeExact(display, cName,
                        (int) 0);
                atomCache.put(name, id);
                return id;
            } catch (Throwable t) {
                throw new IllegalStateException("Cannot intern X11 atom " + name, t);
            }
        }

        synchronized void close() {
            try {
                XCloseDisplay.invokeExact(display);
            } catch (Throwable ignored) {
                // best effort close
            }
        }

        private record RawProperty(long actualType, int format, byte[] bytes) {
        }

        private RawProperty rawProperty(long window, String name, String requestType,
                                        int maxLongs) {
            try (Arena arena = Arena.ofConfined()) {
                long property = atom(name);
                long reqType = requestType == null || requestType.isBlank()
                        ? 0L : atom(requestType);
                MemorySegment actualType = arena.allocate(ValueLayout.JAVA_LONG);
                MemorySegment actualFormat = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment nitems = arena.allocate(ValueLayout.JAVA_LONG);
                MemorySegment bytesAfter = arena.allocate(ValueLayout.JAVA_LONG);
                MemorySegment prop = arena.allocate(ValueLayout.ADDRESS);
                int status = (int) XGetWindowProperty.invokeExact(display, window, property,
                        0L, (long) maxLongs, 0, reqType, actualType, actualFormat,
                        nitems, bytesAfter, prop);
                if (status != 0) {
                    return null;
                }
                long count = nitems.get(ValueLayout.JAVA_LONG, 0);
                int format = actualFormat.get(ValueLayout.JAVA_INT, 0);
                MemorySegment data = prop.get(ValueLayout.ADDRESS, 0);
                if (data == null || data.address() == 0 || count <= 0) {
                    if (data != null && data.address() != 0) {
                        int freeResult = (int) XFree.invokeExact(data);
                    }
                    return null;
                }
                int byteCount = switch (format) {
                    case 8 -> (int) Math.min(Integer.MAX_VALUE, count);
                    case 16 -> (int) Math.min(Integer.MAX_VALUE, count * 2L);
                    case 32 -> (int) Math.min(Integer.MAX_VALUE, count * 8L);
                    default -> 0;
                };
                byte[] bytes = byteCount <= 0 ? new byte[0]
                        : data.reinterpret(byteCount).toArray(ValueLayout.JAVA_BYTE);
                int freeResult = (int) XFree.invokeExact(data);
                return new RawProperty(actualType.get(ValueLayout.JAVA_LONG, 0), format,
                        bytes);
            } catch (Throwable t) {
                if (t instanceof DesktopException de) {
                    throw de;
                }
                throw new IllegalStateException("XGetWindowProperty failed for " + name
                        + ": " + t.getMessage(), t);
            }
        }

        private String stringProperty(long window, String name, String requestType) {
            RawProperty p = rawProperty(window, name, requestType, 4096);
            if (p == null || p.bytes().length == 0) {
                return "";
            }
            int len = p.bytes().length;
            for (int i = 0; i < p.bytes().length; i++) {
                if (p.bytes()[i] == 0) {
                    len = i;
                    break;
                }
            }
            return new String(p.bytes(), 0, len, StandardCharsets.UTF_8);
        }

        private List<Long> longProperty(long window, String name, String requestType) {
            RawProperty p = rawProperty(window, name, requestType, 1024);
            if (p == null || p.format() != 32 || p.bytes().length < 8) {
                return List.of();
            }
            int count = p.bytes().length / 8;
            List<Long> values = new ArrayList<>(count);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(p.bytes())
                    .order(java.nio.ByteOrder.nativeOrder());
            for (int i = 0; i < count; i++) {
                values.add(buffer.getLong(i * 8));
            }
            return values;
        }

        private long cardinalProperty(long window, String name, long fallback) {
            List<Long> values = longProperty(window, name, null);
            return values.isEmpty() ? fallback : values.get(0);
        }

        private String atomName(long atomId) {
            if (atomId == 0) {
                return "";
            }
            try {
                MemorySegment ptr = (MemorySegment) XGetAtomName.invokeExact(display, atomId);
                if (ptr == null || ptr.address() == 0) {
                    return "";
                }
                String name = ptr.reinterpret(1L << 16).getString(0);
                int freeResult = (int) XFree.invokeExact(ptr);
                return name;
            } catch (Throwable t) {
                return "";
            }
        }

        private List<Long> windowIdsFromRoot() {
            List<Long> clients = longProperty(root, "_NET_CLIENT_LIST", "WINDOW");
            if (clients.isEmpty()) {
                List<Long> query = queryTree(root);
                clients = query;
            }
            return clients;
        }

        private List<Long> queryTree(long window) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment rootOut = arena.allocate(ValueLayout.JAVA_LONG);
                MemorySegment parentOut = arena.allocate(ValueLayout.JAVA_LONG);
                MemorySegment childrenOut = arena.allocate(ValueLayout.ADDRESS);
                MemorySegment countOut = arena.allocate(ValueLayout.JAVA_INT);
                int status = (int) XQueryTree.invokeExact(display, window, rootOut,
                        parentOut, childrenOut, countOut);
                if (status == 0) {
                    return List.of();
                }
                int count = countOut.get(ValueLayout.JAVA_INT, 0);
                MemorySegment children = childrenOut.get(ValueLayout.ADDRESS, 0);
                if (children == null || children.address() == 0 || count <= 0) {
                    return List.of();
                }
                List<Long> result = new ArrayList<>(count);
                MemorySegment array = children.reinterpret((long) count * 8L);
                for (int i = 0; i < count; i++) {
                    result.add(array.get(ValueLayout.JAVA_LONG, (long) i * 8L));
                }
                int freeResult = (int) XFree.invokeExact(children);
                return result;
            } catch (Throwable t) {
                return List.of();
            }
        }

        private record Attributes(int x, int y, int width, int height, int mapState,
                                  boolean overrideRedirect) {
            boolean viewable() {
                return mapState == 2; // IsViewable
            }
        }

        private Attributes attributes(long window) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment seg = arena.allocate(136, 8);
                seg.fill((byte) 0);
                int status = (int) XGetWindowAttributes.invokeExact(display, window, seg);
                if (status == 0) {
                    return null;
                }
                int x = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 0);
                int y = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 4);
                int w = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 8);
                int h = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 12);
                int mapState = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 92);
                boolean override = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 120) != 0;
                return new Attributes(x, y, w, h, mapState, override);
            } catch (Throwable t) {
                return null;
            }
        }

        private int[] rootCoordinates(long window, Attributes attrs) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment outX = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment outY = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment child = arena.allocate(ValueLayout.JAVA_LONG);
                int ok = (int) XTranslateCoordinates.invokeExact(display, window, root, 0, 0,
                        outX, outY, child);
                if (ok != 0) {
                    return new int[]{outX.get(ValueLayout.JAVA_INT, 0),
                            outY.get(ValueLayout.JAVA_INT, 0)};
                }
            } catch (Throwable ignored) {
                // fallback to attributes below
            }
            return new int[]{attrs.x(), attrs.y()};
        }

        private WindowInfo describe(long window, long activeId, long stackOrder) {
            Attributes attrs = attributes(window);
            if (attrs == null) {
                return null;
            }
            String title = stringProperty(window, "_NET_WM_NAME", "UTF8_STRING");
            if (title.isBlank()) {
                title = stringProperty(window, "WM_NAME", "STRING");
            }
            if (title.isBlank()) {
                title = "Untitled";
            }
            String className = "";
            String instanceName = "";
            RawProperty wmClass = rawProperty(window, "WM_CLASS", "STRING", 512);
            if (wmClass != null && wmClass.bytes().length > 0) {
                String raw = new String(wmClass.bytes(), StandardCharsets.UTF_8);
                String[] parts = raw.split("\0");
                if (parts.length > 0) {
                    instanceName = parts[0];
                }
                if (parts.length > 1) {
                    className = parts[1];
                }
                if (className.isBlank()) {
                    className = instanceName;
                }
            }
            String application = !className.isBlank() ? className
                    : !instanceName.isBlank() ? instanceName : "unknown";
            int pid = (int) cardinalProperty(window, "_NET_WM_PID", -1L);
            List<Long> stateAtoms = longProperty(window, "_NET_WM_STATE", "ATOM");
            long hiddenAtom = atom("_NET_WM_STATE_HIDDEN");
            long maxHorz = atom("_NET_WM_STATE_MAXIMIZED_HORZ");
            long maxVert = atom("_NET_WM_STATE_MAXIMIZED_VERT");
            Set<Long> stateSet = new HashSet<>(stateAtoms);
            boolean minimized = stateSet.contains(hiddenAtom);
            // WM_STATE: 1=Normal, 3=Iconic
            List<Long> wmState = longProperty(window, "WM_STATE", "WM_STATE");
            if (!wmState.isEmpty() && wmState.get(0) == 3L) {
                minimized = true;
            }
            boolean maximized = stateSet.contains(maxHorz) && stateSet.contains(maxVert);
            String role = "normal";
            List<Long> types = longProperty(window, "_NET_WM_WINDOW_TYPE", "ATOM");
            if (!types.isEmpty()) {
                String typeName = atomName(types.get(0));
                if (typeName.startsWith("_NET_WM_WINDOW_TYPE_")) {
                    role = typeName.substring("_NET_WM_WINDOW_TYPE_".length())
                            .toLowerCase(Locale.ROOT).replace('_', '-');
                } else if (!typeName.isBlank()) {
                    role = typeName.toLowerCase(Locale.ROOT);
                }
            }
            long desktopValue = cardinalProperty(window, "_NET_WM_DESKTOP", 0L);
            int desktop = desktopValue == 0xFFFFFFFFL ? -1 : (int) desktopValue;
            int[] coords = rootCoordinates(window, attrs);
            boolean visible = attrs.viewable() && !minimized;
            return new WindowInfo("0x" + Long.toHexString(window), title, application,
                    !instanceName.isBlank() && !className.isBlank()
                            ? instanceName + "," + className : className,
                    pid, role, new Bounds(coords[0], coords[1], attrs.width(),
                    attrs.height()), window == activeId, minimized, maximized, visible,
                    desktop, stackOrder);
        }

        synchronized List<WindowInfo> windows() {
            long activeId = cardinalProperty(root, "_NET_ACTIVE_WINDOW", 0L);
            List<Long> ids = windowIdsFromRoot();
            List<Long> stacking = longProperty(root, "_NET_CLIENT_LIST_STACKING", "WINDOW");
            Map<Long, Long> order = new HashMap<>();
            for (int i = 0; i < stacking.size(); i++) {
                order.put(stacking.get(i), (long) i);
            }
            List<WindowInfo> out = new ArrayList<>();
            for (int i = 0; i < ids.size(); i++) {
                long id = ids.get(i);
                long stack = order.getOrDefault(id, (long) i);
                WindowInfo info = describe(id, activeId, stack);
                if (info != null) {
                    out.add(info);
                }
            }
            // stable descending stacking order (topmost first), then title
            out.sort((a, b) -> {
                int c = Long.compare(b.stackOrder(), a.stackOrder());
                return c != 0 ? c : a.title().compareToIgnoreCase(b.title());
            });
            return List.copyOf(out);
        }

        synchronized Optional<WindowInfo> activeWindow() {
            long activeId = cardinalProperty(root, "_NET_ACTIVE_WINDOW", 0L);
            if (activeId == 0L) {
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment outWin = arena.allocate(ValueLayout.JAVA_LONG);
                    MemorySegment outRevert = arena.allocate(ValueLayout.JAVA_INT);
                    int focusStatus = (int) XGetInputFocus.invokeExact(display, outWin,
                            outRevert);
                    activeId = outWin.get(ValueLayout.JAVA_LONG, 0);
                } catch (Throwable ignored) {
                    activeId = 0L;
                }
            }
            if (activeId == 0L) {
                return Optional.empty();
            }
            WindowInfo info = describe(activeId, activeId, 0);
            if (info == null) {
                return Optional.empty();
            }
            // Use client-list ordering when available for consistency.
            for (WindowInfo candidate : windows()) {
                if (candidate.id().equals(info.id())) {
                    return Optional.of(candidate);
                }
            }
            return Optional.of(info);
        }

        synchronized Optional<WindowInfo> window(String windowId) {
            long id = parseWindowId(windowId);
            for (WindowInfo candidate : windows()) {
                if (candidate.id().equalsIgnoreCase(windowId)
                        || candidate.id().equals("0x" + Long.toHexString(id))) {
                    return Optional.of(candidate);
                }
            }
            WindowInfo info = describe(id, cardinalProperty(root, "_NET_ACTIVE_WINDOW", 0L), 0);
            return Optional.ofNullable(info);
        }

        private void sendClientMessage(long destination, long window, String messageType,
                                       long mask, long... data) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment event = arena.allocate(192, 8);
                event.fill((byte) 0);
                event.set(ValueLayout.JAVA_INT_UNALIGNED, 0, 33); // ClientMessage
                event.set(ValueLayout.JAVA_LONG_UNALIGNED, 32, window);
                event.set(ValueLayout.JAVA_LONG_UNALIGNED, 40, atom(messageType));
                event.set(ValueLayout.JAVA_INT_UNALIGNED, 48, 32);
                for (int i = 0; i < Math.min(5, data.length); i++) {
                    event.set(ValueLayout.JAVA_LONG_UNALIGNED, 56 + (long) i * 8L,
                            data[i]);
                }
                int sendStatus = (int) XSendEvent.invokeExact(display, destination, 0, mask,
                        event);
                int flushStatus = (int) XFlush.invokeExact(display);
            } catch (Throwable t) {
                throw new DesktopException("WINDOW_MANAGEMENT_ERROR",
                        "XSendEvent failed for " + messageType + ": " + t.getMessage(), t);
            }
        }

        private void waitForActive(long window, int attempts) {
            for (int i = 0; i < attempts; i++) {
                long active = cardinalProperty(root, "_NET_ACTIVE_WINDOW", 0L);
                if (active == window) {
                    return;
                }
                try {
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        synchronized void activate(long window) {
            WindowInfo info = window("0x" + Long.toHexString(window)).orElseThrow(
                    () -> new DesktopException("WINDOW_NOT_FOUND",
                            "Window not found: 0x" + Long.toHexString(window)));
            long currentDesktop = cardinalProperty(root, "_NET_CURRENT_DESKTOP", 0L);
            if (info.desktop() >= 0 && info.desktop() != (int) currentDesktop) {
                sendClientMessage(root, root, "_NET_CURRENT_DESKTOP", 0x180000L,
                        info.desktop(), 0L, 0L, 0L, 0L);
            }
            // EWMH _NET_ACTIVE_WINDOW: source=2 (pager/automation), timestamp=0
            sendClientMessage(root, window, "_NET_ACTIVE_WINDOW", 0x180000L,
                    2L, 0L, 0L, 0L, 0L);
            if (info.minimized()) {
                try {
                    int mapStatus = (int) XMapRaised.invokeExact(display, window);
                } catch (Throwable ignored) {
                    // EWMH activation may already deiconify
                }
            }
            try {
                int raiseStatus = (int) XRaiseWindow.invokeExact(display, window);
                int syncStatus = (int) XSync.invokeExact(display, 0);
            } catch (Throwable ignored) {
                // best effort raise
            }
            waitForActive(window, 12);
            long active = cardinalProperty(root, "_NET_ACTIVE_WINDOW", 0L);
            if (active != window) {
                try {
                    int raiseStatus = (int) XRaiseWindow.invokeExact(display, window);
                    int focusStatus = (int) XSetInputFocus.invokeExact(display, window, 2, 0L);
                    int syncStatus = (int) XSync.invokeExact(display, 0);
                } catch (Throwable ignored) {
                    // fallback focus
                }
            }
        }

        synchronized void minimize(long window) {
            // WM_CHANGE_STATE(IconicState=3) to root per ICCCM/EWMH
            sendClientMessage(root, window, "WM_CHANGE_STATE", 0x180000L, 3L, 0L, 0L, 0L, 0L);
        }

        synchronized void maximize(long window) {
            sendClientMessage(root, window, "_NET_WM_STATE", 0x180000L,
                    1L, atom("_NET_WM_STATE_MAXIMIZED_HORZ"),
                    atom("_NET_WM_STATE_MAXIMIZED_VERT"), 2L, 0L);
        }

        synchronized void restore(long window) {
            sendClientMessage(root, window, "_NET_WM_STATE", 0x180000L,
                    0L, atom("_NET_WM_STATE_MAXIMIZED_HORZ"),
                    atom("_NET_WM_STATE_MAXIMIZED_VERT"), 2L, 0L);
            WindowInfo info = window("0x" + Long.toHexString(window)).orElse(null);
            if (info != null && info.minimized()) {
                activate(window);
            }
        }

        synchronized void moveResize(long window, int x, int y, int width, int height) {
            // StaticGravity (10) + flags bits 8..11 (x|y|w|h) so client coordinates are
            // referenced directly rather than the outer frame corner.
            sendClientMessage(root, window, "_NET_MOVERESIZE_WINDOW", 0x180000L,
                    0x0F00L | 10L, x, y, width, height);
        }

        synchronized void requestClose(long window) {
            sendClientMessage(root, window, "_NET_CLOSE_WINDOW", 0x180000L,
                    0L, 2L, 0L, 0L, 0L);
        }
    }
}
