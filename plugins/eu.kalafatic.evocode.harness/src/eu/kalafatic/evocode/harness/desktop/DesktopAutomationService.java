package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Capabilities;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.ElementInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Single desktop automation capability for EVO-Code, shared by tools, server API and UI.
 * It owns one selected desktop backend and one optional AT-SPI accessibility provider;
 * per-EVO-Code-session interaction contexts (lock, element references, last action and
 * verification) are kept in memory keyed by the existing session id. No desktop session
 * manager, agent runtime or event bus is created here.
 */
public final class DesktopAutomationService implements AutoCloseable {

    private static final int MAX_ELEMENT_REFS_PER_SESSION = 600;
    private static final long CONTEXT_IDLE_TTL_MS = 30 * 60 * 1000L;
    private static final int MAX_SCREENSHOT_BYTES = 8 * 1024 * 1024;

    public record ScreenshotRequest(String windowId, Bounds region, Integer maxWidth,
                                    Integer maxHeight, boolean includeBase64) {
    }

    public record TreeRequest(AtspiAccessibilityProvider.ScopeSelector selector, int maxDepth,
                              int maxNodes, int maxValueChars) {
    }

    public record FindRequest(AtspiAccessibilityProvider.ScopeSelector selector,
                              AtspiAccessibilityProvider.ElementQuery query, int maxResults) {
    }

    private record ElementRef(String refId, AtspiAccessibilityProvider.Locator locator,
                              String windowId, String application, int pid, long createdAt) {
    }

    private static final class SessionContext {
        final ReentrantLock lock = new ReentrantLock();
        final LinkedHashMap<String, ElementRef> elements = new LinkedHashMap<>();
        int nextElementId = 1;
        long lastAccess = System.currentTimeMillis();
        String activeWindowId = "";
        String lastOperation = "";
        String lastStrategy = "";
        String lastVerification = "";
        String lastError = "";
        String lastScreenshotAttachment = "";
        String lastElementRef = "";
    }

    private final DesktopAutomationConfig config;
    private final DesktopEnvironment.Probe probe;
    private final DesktopBackend backend;
    private final AtspiAccessibilityProvider accessibility;
    private final Supplier<AttachmentService> attachmentSupplier;
    private final Path tempDir;
    private final ConcurrentHashMap<String, SessionContext> contexts = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /** Runtime constructor: reads existing EVO-Code configuration and probes the desktop. */
    public DesktopAutomationService(Supplier<AttachmentService> attachmentSupplier,
                                    Supplier<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>
                                            configurationSupplier) {
        this(DesktopAutomationConfig.load(configurationSupplier), DesktopEnvironment.probe(),
                null, null, attachmentSupplier,
                Path.of(System.getProperty("java.io.tmpdir", "/tmp")));
    }

    /** Deterministic constructor for tests/diagnostics with injectable probe/backends. */
    public DesktopAutomationService(DesktopAutomationConfig config,
                                    DesktopEnvironment.Probe probe,
                                    DesktopBackend injectedBackend,
                                    AtspiAccessibilityProvider injectedAccessibility,
                                    Supplier<AttachmentService> attachmentSupplier,
                                    Path tempDir) {
        this.config = config == null ? DesktopAutomationConfig.defaults() : config;
        this.probe = probe == null ? DesktopEnvironment.analyze(Map.of(), null) : probe;
        this.attachmentSupplier = attachmentSupplier == null ? () -> null : attachmentSupplier;
        this.tempDir = tempDir == null
                ? Path.of(System.getProperty("java.io.tmpdir", "/tmp")) : tempDir;
        if (!this.config.enabled()
                || DesktopAutomationConfig.BACKEND_DISABLED.equals(this.config.backend())) {
            this.backend = new UnavailableDesktopBackend(
                    "Desktop automation is disabled by configuration");
            this.accessibility = null;
        } else {
            this.backend = injectedBackend != null ? injectedBackend : selectBackend(this.probe,
                    this.config);
            if (injectedAccessibility != null) {
                this.accessibility = injectedAccessibility;
            } else if (this.config.accessibilityEnabled() && this.backend.available()) {
                this.accessibility = new AtspiAccessibilityProvider();
            } else {
                this.accessibility = null;
            }
        }
    }

    private static DesktopBackend selectBackend(DesktopEnvironment.Probe probe,
                                                 DesktopAutomationConfig config) {
        String requested = config.backend();
        if (DesktopAutomationConfig.BACKEND_X11.equals(requested)) {
            if (!probe.x11Display()) {
                return new UnavailableDesktopBackend(probe.displayVariablePresent()
                        ? "X11 display is inaccessible from this process (check DISPLAY/XAUTHORITY)"
                        : "X11 backend requested but DISPLAY is not available");
            }
            return new X11DesktopBackend();
        }
        if (DesktopAutomationConfig.BACKEND_WAYLAND.equals(requested)) {
            if (!probe.waylandSession()) {
                return new UnavailableDesktopBackend(
                        "Wayland backend requested but no Wayland session was detected");
            }
            return new WaylandDesktopBackend(probe, Path.of(System.getProperty(
                    "java.io.tmpdir", "/tmp")), config.operationTimeoutMs());
        }
        // auto
        if (probe.waylandSession()) {
            return new WaylandDesktopBackend(probe, Path.of(System.getProperty(
                    "java.io.tmpdir", "/tmp")), config.operationTimeoutMs());
        }
        if (probe.x11Display()) {
            return new X11DesktopBackend();
        }
        if (probe.displayVariablePresent()) {
            return new UnavailableDesktopBackend(
                    "Display is set but not accessible (headless/AWT or permission failure)");
        }
        return new UnavailableDesktopBackend(
                "No graphical desktop session is available (DISPLAY/WAYLAND_DISPLAY absent)");
    }

    public DesktopAutomationConfig configuration() {
        return config;
    }

    public DesktopEnvironment.Probe probe() {
        return probe;
    }

    public DesktopBackend backend() {
        return backend;
    }

    public boolean accessibilityAvailable() {
        return accessibility != null && accessibility.available()
                && backend.available();
    }

    /** Full capability report; never overclaims unsupported capabilities. */
    public Capabilities capabilities() {
        List<String> limitations = new ArrayList<>(backend.limitations());
        boolean desktopAvailable = backend.available() && (backend.screenshotAvailable()
                || backend.inputAvailable() || backend.windowManagementAvailable()
                || probe.x11Display() || probe.waylandSession());
        if (!desktopAvailable) {
            limitations.add(0, backend.detail());
        }
        boolean accessibilityAvailable = accessibility != null && accessibility.available()
                && desktopAvailable;
        if (!accessibilityAvailable) {
            String reason = accessibility == null
                    ? (!config.accessibilityEnabled()
                    ? "Accessibility integration disabled by configuration"
                    : "Desktop backend unavailable")
                    : (accessibility.unavailableReason().isBlank()
                    ? "Accessibility unavailable" : accessibility.unavailableReason());
            if (!limitations.contains(reason)) {
                limitations.add(reason);
            }
        }
        if (accessibilityAvailable && !backend.limitations().isEmpty()) {
            limitations.add("Semantic AT-SPI interaction may still be available even where "
                    + "backend window/screenshot/input capabilities are limited");
        }
        if ("wayland".equals(probe.sessionType())) {
            limitations.add("Wayland: only the detected backend subset is supported; "
                    + "no generic native Wayland window management");
        }
        boolean permissions = desktopAvailable;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("backendDetail", backend.detail());
        details.put("sessionType", probe.sessionType());
        details.put("desktopEnvironment", probe.desktopEnvironment());
        details.put("os", probe.osName() + " " + probe.osVersion());
        details.put("java", probe.javaVersion());
        details.put("displayEnv", probe.displayVariablePresent());
        details.put("waylandDisplay", probe.waylandDisplayPresent());
        details.put("libraries", probe.libraries());
        details.put("utilities", probe.utilities());
        details.put("backendLimitations", backend.limitations());
        details.put("operationTimeoutMs", config.operationTimeoutMs());
        details.put("verificationPolicy", config.verificationPolicy());
        details.put("allowedApplications", config.allowedApplications());
        details.put("accessibilityReason", accessibility == null ? "not initialized"
                : accessibility.unavailableReason());
        return new Capabilities(
                probe.osName() + " " + probe.osVersion(),
                probe.desktopEnvironment(),
                probe.sessionType(),
                backend.name(),
                backend.detail(),
                config.enabled(),
                desktopAvailable,
                desktopAvailable && backend.screenshotAvailable(),
                desktopAvailable && backend.inputAvailable(),
                desktopAvailable && backend.windowManagementAvailable(),
                accessibilityAvailable,
                desktopAvailable && backend.clipboardAvailable(),
                permissions,
                displays().size(),
                List.copyOf(new LinkedHashSet<>(limitations)),
                details);
    }

    public List<DisplayInfo> displays() {
        try {
            return backend.displays();
        } catch (DesktopException e) {
            return List.of();
        }
    }

    // -------------------------------------------------------- session context

    private SessionContext context(String sessionId) {
        String key = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
        SessionContext context = contexts.computeIfAbsent(key, k -> new SessionContext());
        synchronized (context) {
            long now = System.currentTimeMillis();
            if (!context.elements.isEmpty()
                    && now - context.lastAccess > CONTEXT_IDLE_TTL_MS) {
                context.elements.clear();
                context.nextElementId = 1;
            }
            context.lastAccess = now;
        }
        return context;
    }

    private <T> T withContextLock(String sessionId, BooleanSupplier cancellationRequested,
                                  String operation, SessionOperation<T> action) {
        if (closed) {
            throw new DesktopException("DESKTOP_UNAVAILABLE", "Desktop automation service closed");
        }
        if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
            throw new DesktopException("CANCELLED", "Desktop operation cancelled");
        }
        SessionContext context = context(sessionId);
        boolean locked;
        try {
            locked = context.lock.tryLock(config.operationTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DesktopException("CANCELLED", "Desktop operation interrupted", e);
        }
        if (!locked) {
            recordError(context, operation, "OPERATION_TIMEOUT",
                    "Desktop session lock not acquired within "
                            + config.operationTimeoutMs() + "ms");
            throw new DesktopException("OPERATION_TIMEOUT",
                    "Desktop session is busy; operation '" + operation
                            + "' did not acquire the session lock within "
                            + config.operationTimeoutMs() + "ms");
        }
        try {
            context.lastAccess = System.currentTimeMillis();
            if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
                throw new DesktopException("CANCELLED", "Desktop operation cancelled");
            }
            T result = action.run();
            return result;
        } catch (DesktopException e) {
            recordError(context, operation, e.code(), e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            recordError(context, operation, "DESKTOP_ERROR", e.getMessage());
            throw new DesktopException("DESKTOP_ERROR",
                    "Desktop operation '" + operation + "' failed: " + e.getMessage(), e);
        } finally {
            context.lock.unlock();
        }
    }

    @FunctionalInterface
    private interface SessionOperation<T> {
        T run();
    }

    private void recordSuccess(SessionContext context, String operation, String strategy,
                               String verification) {
        context.lastOperation = operation == null ? "" : operation;
        context.lastStrategy = strategy == null ? "" : strategy;
        context.lastVerification = verification == null ? "" : verification;
        context.lastError = "";
    }

    private void recordError(SessionContext context, String operation, String code,
                             String message) {
        context.lastOperation = operation == null ? "" : operation;
        context.lastError = (code == null ? "ERROR" : code) + ": "
                + (message == null ? "" : message);
    }

    private void checkAllowedApplication(WindowInfo window) {
        if (window == null) {
            return;
        }
        List<String> allowed = config.allowedApplications();
        if (allowed == null || allowed.isEmpty()) {
            return;
        }
        String app = window.application() == null ? "" : window.application();
        boolean ok = false;
        for (String candidate : allowed) {
            if (candidate == null) {
                continue;
            }
            if (app.equalsIgnoreCase(candidate)
                    || app.toLowerCase(Locale.ROOT).contains(candidate.toLowerCase(Locale.ROOT))
                    || (window.title() != null && window.title().toLowerCase(Locale.ROOT)
                    .contains(candidate.toLowerCase(Locale.ROOT)))
                    || String.valueOf(window.pid()).equals(candidate)) {
                ok = true;
                break;
            }
        }
        if (!ok) {
            throw new DesktopException("PERMISSION_DENIED",
                    "Application '" + app + "' (pid " + window.pid()
                            + ") is not in the configured allowedApplications list");
        }
    }

    // --------------------------------------------------------------- windows

    public List<WindowInfo> windows(String sessionId) {
        return withContextLock(sessionId, null, "list_windows", () -> {
            List<WindowInfo> windows = backend.windows();
            SessionContext context = context(sessionId);
            recordSuccess(context, "list_windows", "backend", "read_only");
            return windows;
        });
    }

    public Optional<WindowInfo> activeWindow() {
        try {
            return backend.activeWindow();
        } catch (DesktopException e) {
            return Optional.empty();
        }
    }

    public List<WindowInfo> findApplication(String sessionId, String query) {
        if (query == null || query.isBlank()) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "application query (name, title or pid) is required");
        }
        String needle = query.strip().toLowerCase(Locale.ROOT);
        return withContextLock(sessionId, null, "find_application", () -> {
            List<WindowInfo> matched = new ArrayList<>();
            for (WindowInfo w : backend.windows()) {
                String app = (w.application() == null ? "" : w.application())
                        .toLowerCase(Locale.ROOT);
                String title = (w.title() == null ? "" : w.title()).toLowerCase(Locale.ROOT);
                String pid = String.valueOf(w.pid());
                if (app.contains(needle) || title.contains(needle)
                        || pid.equals(needle) || w.className().toLowerCase(Locale.ROOT)
                        .contains(needle)) {
                    matched.add(w);
                }
            }
            matched.sort(Comparator.comparing((WindowInfo w) -> !w.active())
                    .thenComparing(w -> !w.visible())
                    .thenComparing(WindowInfo::title));
            SessionContext context = context(sessionId);
            recordSuccess(context, "find_application", "backend", "read_only");
            return List.copyOf(matched);
        });
    }

    private WindowInfo resolveWindow(String windowId, String application, String title,
                                     Integer pid, boolean activeFallback) {
        if (windowId != null && !windowId.isBlank()) {
            return backend.window(windowId).orElseThrow(() -> new DesktopException(
                    "WINDOW_NOT_FOUND", "Window not found or already closed: " + windowId));
        }
        List<WindowInfo> all;
        try {
            all = backend.windows();
        } catch (DesktopException e) {
            throw e;
        }
        if ((application == null || application.isBlank())
                && (title == null || title.isBlank()) && pid == null) {
            if (activeFallback) {
                return backend.activeWindow().orElseThrow(() -> new DesktopException(
                        "WINDOW_NOT_FOUND", "No active window is available"));
            }
            throw new DesktopException("INVALID_ARGUMENT",
                    "windowId, application, title or pid is required");
        }
        List<WindowInfo> matches = new ArrayList<>();
        for (WindowInfo w : all) {
            if (pid != null && w.pid() != pid) {
                continue;
            }
            if (application != null && !application.isBlank()) {
                String q = application.strip().toLowerCase(Locale.ROOT);
                String app = (w.application() == null ? "" : w.application())
                        .toLowerCase(Locale.ROOT);
                if (!app.contains(q) && !w.className().toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
            }
            if (title != null && !title.isBlank()) {
                String q = title.strip().toLowerCase(Locale.ROOT);
                String wt = (w.title() == null ? "" : w.title()).toLowerCase(Locale.ROOT);
                if (!wt.equals(q) && !wt.contains(q)) {
                    continue;
                }
            }
            matches.add(w);
        }
        if (matches.isEmpty()) {
            throw new DesktopException("WINDOW_NOT_FOUND",
                    "No window matched application=" + application + " title=" + title
                            + " pid=" + pid);
        }
        matches.sort(Comparator.comparing((WindowInfo w) -> !w.active())
                .thenComparing(w -> !w.visible())
                .thenComparing((WindowInfo w) -> -w.stackOrder()));
        if (matches.size() > 1 && application != null && title == null) {
            // Multiple windows of the same app: prefer active/visible, otherwise report
            // the ambiguity so callers select a window id explicitly.
            WindowInfo first = matches.get(0);
            WindowInfo second = matches.get(1);
            if (!first.active() && first.visible() == second.visible()) {
                throw new DesktopException("AMBIGUOUS_WINDOW",
                        "Multiple windows matched application '" + application + "': "
                                + matches.stream().map(w -> w.id() + " \"" + w.title() + "\"")
                                .limit(8).toList()
                                + ". Specify windowId or title.");
            }
            return first;
        }
        return matches.get(0);
    }

    public DesktopResult activateWindow(String sessionId, String windowId, String application,
                                        String title, Integer pid,
                                        BooleanSupplier cancellationRequested) {
        return withContextLock(sessionId, cancellationRequested, "activate_window", () -> {
            WindowInfo target = resolveWindow(windowId, application, title, pid, true);
            checkAllowedApplication(target);
            backend.activateWindow(target.id());
            SessionContext context = context(sessionId);
            boolean verified = waitUntil(() -> backend.activeWindow()
                    .map(w -> w.id().equalsIgnoreCase(target.id())).orElse(false), 1200,
                    cancellationRequested);
            WindowInfo observed = backend.activeWindow().orElse(null);
            // Window switch invalidates previously captured element references.
            clearElementRefs(context);
            context.activeWindowId = target.id();
            String verification = verified ? "verified" : "unconfirmed";
            recordSuccess(context, "activate_window", "backend", verification);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("target", target);
            data.put("observedActiveWindow", observed);
            data.put("verified", verified);
            data.put("verification", verification);
            data.put("strategy", "backend");
            DesktopResult result = DesktopResult.ok("activate_window", "backend",
                    verified ? "Window activated: " + target.id()
                            : "Activation requested for " + target.id()
                            + " but active-window state was not confirmed",
                    data);
            if (!verified) {
                return new DesktopResult(false, "activate_window", "VERIFICATION_FAILED",
                        "backend", "", "Active window did not become " + target.id()
                        + " (observed " + (observed == null ? "none" : observed.id()) + ")",
                        verification, data);
            }
            return result;
        });
    }

    public DesktopResult windowControl(String sessionId, String action, String windowId,
                                       String application, String title, Integer pid,
                                       Integer x, Integer y, Integer width, Integer height,
                                       BooleanSupplier cancellationRequested) {
        return withContextLock(sessionId, cancellationRequested, action, () -> {
            WindowInfo target = resolveWindow(windowId, application, title, pid, true);
            checkAllowedApplication(target);
            SessionContext context = context(sessionId);
            String verification = "unconfirmed";
            boolean verified = false;
            boolean stillPresent = false;
            WindowInfo observed = null;
            switch (action) {
                case "minimize_window" -> {
                    backend.minimizeWindow(target.id());
                    verified = waitUntil(() -> backend.window(target.id())
                            .map(WindowInfo::minimized).orElse(true), 1500,
                            cancellationRequested);
                    observed = backend.window(target.id()).orElse(null);
                    verification = verified ? "verified" : "unconfirmed";
                }
                case "maximize_window" -> {
                    backend.maximizeWindow(target.id());
                    verified = waitUntil(() -> backend.window(target.id())
                            .map(WindowInfo::maximized).orElse(false), 1500,
                            cancellationRequested);
                    observed = backend.window(target.id()).orElse(null);
                    verification = verified ? "verified" : "unconfirmed";
                }
                case "restore_window" -> {
                    backend.restoreWindow(target.id());
                    verified = waitUntil(() -> backend.window(target.id())
                            .map(w -> !w.maximized() && !w.minimized()).orElse(false), 1500,
                            cancellationRequested);
                    observed = backend.window(target.id()).orElse(null);
                    verification = verified ? "verified" : "unconfirmed";
                }
                case "move_resize_window" -> {
                    if (x == null || y == null || width == null || height == null) {
                        throw new DesktopException("INVALID_ARGUMENT",
                                "x, y, width and height are required for move_resize_window");
                    }
                    backend.moveResizeWindow(target.id(), x, y, width, height);
                    verified = waitUntil(() -> backend.window(target.id())
                            .map(w -> Math.abs(w.bounds().x() - x) <= 2
                                    && Math.abs(w.bounds().y() - y) <= 2
                                    && Math.abs(w.bounds().width() - width) <= 2
                                    && Math.abs(w.bounds().height() - height) <= 2)
                            .orElse(false), 1500, cancellationRequested);
                    observed = backend.window(target.id()).orElse(null);
                    verification = verified ? "verified" : "unconfirmed";
                }
                case "close_window" -> {
                    backend.requestCloseWindow(target.id());
                    boolean gone = waitUntil(() -> backend.window(target.id()).isEmpty(), 1200,
                            cancellationRequested);
                    observed = backend.window(target.id()).orElse(null);
                    stillPresent = !gone;
                    verified = gone;
                    verification = gone ? "verified" : "close_requested_unconfirmed";
                    if (gone) {
                        clearElementRefs(context);
                        if (target.id().equals(context.activeWindowId)) {
                            context.activeWindowId = "";
                        }
                    }
                }
                default -> throw new DesktopException("INVALID_ARGUMENT",
                        "Unsupported window action: " + action);
            }
            recordSuccess(context, action, "backend", verification);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("target", target);
            data.put("observedWindow", observed);
            data.put("verified", verified);
            data.put("verification", verification);
            data.put("strategy", "backend");
            if ("close_window".equals(action)) {
                data.put("windowStillPresent", stillPresent);
                data.put("confirmationDialogPossible", stillPresent);
                if (stillPresent) {
                    data.put("note", "Close was requested politely; the window is still present "
                            + "(it may be showing a save/confirmation dialog). Inspect windows "
                            + "before further actions.");
                }
            }
            if (verified) {
                return DesktopResult.ok(action, "backend", action + " verified for "
                        + target.id(), data);
            }
            if ("close_window".equals(action)) {
                // The close request was dispatched; do not kill the process. The result is
                // successful as a request, but verified=false makes the outcome explicit.
                return DesktopResult.ok(action, "backend",
                        stillPresent
                                ? "Close requested politely; window is still present (possible "
                                + "confirmation/save dialog). Inspect before further actions."
                                : "Window closed and verified absent", data);
            }
            return new DesktopResult(false, action, "VERIFICATION_FAILED", "backend", "",
                    action + " was not confirmed by observing the window state", verification,
                    data);
        });
    }

    // ------------------------------------------------------------ screenshot

    public DesktopResult screenshot(String sessionId, ScreenshotRequest request,
                                    BooleanSupplier cancellationRequested) {
        ScreenshotRequest req = request == null
                ? new ScreenshotRequest(null, null, null, null, false) : request;
        return withContextLock(sessionId, cancellationRequested, "capture_screenshot", () -> {
            Bounds region = req.region();
            if (req.windowId() != null && !req.windowId().isBlank()) {
                WindowInfo target = resolveWindow(req.windowId(), null, null, null, false);
                checkAllowedApplication(target);
                if (region == null) {
                    region = target.bounds();
                }
            } else if (region == null) {
                Optional<WindowInfo> active = backend.activeWindow();
                if (active.isPresent()) {
                    checkAllowedApplication(active.get());
                }
            } else {
                backend.activeWindow().ifPresent(this::checkAllowedApplication);
            }
            DesktopBackend.Screenshot shot = backend.capture(region);
            int maxW = req.maxWidth() == null || req.maxWidth() <= 0
                    ? config.screenshotMaxWidth()
                    : Math.max(320, Math.min(7680, req.maxWidth()));
            int maxH = req.maxHeight() == null || req.maxHeight() <= 0
                    ? config.screenshotMaxHeight()
                    : Math.max(240, Math.min(4320, req.maxHeight()));
            byte[] bytes = shot.bytes();
            int finalW = shot.width();
            int finalH = shot.height();
            if (shot.width() > maxW || shot.height() > maxH) {
                byte[] scaled = scaleImage(bytes, maxW, maxH);
                try {
                    BufferedImage processed = ImageIO.read(new ByteArrayInputStream(scaled));
                    if (processed != null) {
                        bytes = scaled;
                        finalW = processed.getWidth();
                        finalH = processed.getHeight();
                    }
                } catch (java.io.IOException ignored) {
                    // keep original capture if scaled bytes cannot be re-read
                }
            }
            if (bytes.length > MAX_SCREENSHOT_BYTES) {
                throw new DesktopException("SCREENSHOT_TOO_LARGE",
                        "Screenshot is " + bytes.length + " bytes (limit "
                                + MAX_SCREENSHOT_BYTES + "); reduce maxWidth/maxHeight");
            }
            byte[] finalBytes = bytes;
            String sha = sha256(finalBytes);
            String attachmentId = "";
            String attachmentStatus = "not_stored";
            AttachmentService attachments = attachmentSupplier.get();
            if (attachments != null) {
                String filename = "desktop-screenshot-" + System.currentTimeMillis() + ".png";
                ContentAttachment stored = attachments.store(sessionId, filename,
                        "image/png", finalBytes);
                attachmentId = stored.id();
                attachmentStatus = stored.status();
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("attachmentId", attachmentId);
            data.put("attachmentStatus", attachmentStatus);
            data.put("mimeType", "image/png");
            data.put("width", finalW);
            data.put("height", finalH);
            data.put("originalWidth", shot.originalWidth());
            data.put("originalHeight", shot.originalHeight());
            data.put("bytes", finalBytes.length);
            data.put("sha256", sha);
            data.put("bounds", shot.bounds());
            data.put("virtualDesktop", displays().isEmpty() ? null : virtualDesktopBounds());
            data.put("captureMs", shot.elapsedMs());
            data.put("capturedAt", Instant.now().toString());
            data.put("strategy", "visual_capture");
            data.put("verification", "captured");
            if (req.includeBase64()) {
                // Explicit preview requests (WYSIWYG UI) may need base64 even when a
                // durable attachment was also stored; ordinary agent tool calls leave it off.
                String encoded = Base64.getEncoder().encodeToString(finalBytes);
                data.put("imageBase64", encoded);
                data.put("imageDataUrl", "data:image/png;base64," + encoded);
            }
            List<String> imageAttachments = attachmentId.isBlank() ? List.of()
                    : List.of(attachmentId);
            data.put("imageAttachments", imageAttachments);
            SessionContext context = context(sessionId);
            context.lastScreenshotAttachment = attachmentId;
            recordSuccess(context, "capture_screenshot", "visual_capture", "captured");
            String message = "Screenshot captured (" + finalW + "x" + finalH + ", "
                    + finalBytes.length + " bytes)";
            DesktopResult result = DesktopResult.ok("capture_screenshot", "visual_capture",
                    message, data);
            return result;
        });
    }

    private void validatePoint(int x, int y) {
        Bounds virtual = virtualDesktopBounds();
        if (virtual != null && !virtual.contains(x, y)) {
            throw new DesktopException("INVALID_COORDINATES",
                    "Point (" + x + "," + y + ") is outside the virtual desktop " + virtual
                            + " (coordinates use virtual-desktop pixels)");
        }
    }

    private Bounds virtualDesktopBounds() {
        List<DisplayInfo> ds = displays();
        if (ds.isEmpty()) {
            return null;
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (DisplayInfo d : ds) {
            minX = Math.min(minX, d.bounds().x());
            minY = Math.min(minY, d.bounds().y());
            maxX = Math.max(maxX, d.bounds().x() + d.bounds().width());
            maxY = Math.max(maxY, d.bounds().y() + d.bounds().height());
        }
        return new Bounds(minX, minY, maxX - minX, maxY - minY);
    }

    private static byte[] scaleImage(byte[] bytes, int maxW, int maxH) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source == null) {
                return bytes;
            }
            double scale = Math.min((double) maxW / source.getWidth(),
                    (double) maxH / source.getHeight());
            int w = Math.max(1, (int) Math.round(source.getWidth() * scale));
            int h = Math.max(1, (int) Math.round(source.getHeight() * scale));
            BufferedImage target = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = target.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING,
                        RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(source, 0, 0, w, h, null);
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
            ImageIO.write(target, "png", out);
            return out.toByteArray();
        } catch (Exception e) {
            return bytes;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------- accessibility

    private AtspiAccessibilityProvider accessibility() {
        if (accessibility == null) {
            throw new DesktopException("ACCESSIBILITY_UNAVAILABLE",
                    config.accessibilityEnabled()
                            ? "Accessibility provider was not initialized (desktop unavailable)"
                            : "Accessibility integration is disabled by configuration");
        }
        if (!accessibility.available()) {
            throw new DesktopException("ACCESSIBILITY_UNAVAILABLE",
                    accessibility.unavailableReason());
        }
        return accessibility;
    }

    private AtspiAccessibilityProvider.ScopeSelector resolveScopeSelector(String windowId,
                                                                         String application,
                                                                         Integer pid,
                                                                         String title,
                                                                         BooleanSupplier cancel) {
        if (windowId != null && !windowId.isBlank()) {
            WindowInfo w = backend.window(windowId).orElseThrow(() -> new DesktopException(
                    "WINDOW_NOT_FOUND", "Window not found: " + windowId));
            checkAllowedApplication(w);
            return new AtspiAccessibilityProvider.ScopeSelector(w.id(), null,
                    w.pid() > 0 ? w.pid() : null, w.title());
        }
        if ((application == null || application.isBlank())
                && (title == null || title.isBlank()) && pid == null) {
            WindowInfo active = backend.activeWindow().orElse(null);
            if (active == null) {
                List<WindowInfo> candidates = backend.windows();
                active = candidates.stream().filter(w -> w.visible() && !w.minimized()
                        && !"desktop".equalsIgnoreCase(w.role())
                        && !"dock".equalsIgnoreCase(w.role())).findFirst().orElse(null);
            }
            if (active != null) {
                checkAllowedApplication(active);
                return new AtspiAccessibilityProvider.ScopeSelector(active.id(), null,
                        active.pid() > 0 ? active.pid() : null, active.title());
            }
        } else if (backend.windowManagementAvailable()) {
            WindowInfo matched = null;
            try {
                matched = resolveWindow(null, application, title, pid, false);
            } catch (DesktopException ignored) {
                // accessibility may still find the app by name without an X11 window
            }
            if (matched != null) {
                checkAllowedApplication(matched);
                return new AtspiAccessibilityProvider.ScopeSelector(matched.id(), null,
                        matched.pid() > 0 ? matched.pid() : null,
                        title == null || title.isBlank() ? matched.title() : title);
            }
        }
        return new AtspiAccessibilityProvider.ScopeSelector(windowId,
                application == null || application.isBlank() ? null : application,
                pid, title == null || title.isBlank() ? null : title);
    }

    private String registerElement(SessionContext context, String windowId, String application,
                                   int pid, AtspiAccessibilityProvider.Locator locator,
                                   ElementInfo info) {
        synchronized (context) {
            if (context.elements.size() >= MAX_ELEMENT_REFS_PER_SESSION) {
                var iterator = context.elements.entrySet().iterator();
                if (iterator.hasNext()) {
                    iterator.next();
                    iterator.remove();
                }
            }
            String refId = "el-" + context.nextElementId++;
            ElementRef ref = new ElementRef(refId, locator, windowId,
                    application == null ? locator.appName() : application, pid,
                    System.currentTimeMillis());
            context.elements.put(refId, ref);
            context.lastElementRef = refId;
            return refId;
        }
    }

    private ElementRef requireElementRef(SessionContext context, String refId) {
        if (refId == null || refId.isBlank()) {
            throw new DesktopException("ELEMENT_REFERENCE_REQUIRED",
                    "An accessibility element reference (ref) is required");
        }
        ElementRef ref;
        synchronized (context) {
            ref = context.elements.get(refId);
        }
        if (ref == null) {
            throw new DesktopException("STALE_ELEMENT_REFERENCE",
                    "Unknown or expired element reference: " + refId
                            + ". Re-enumerate/find the element; references are scoped to this "
                            + "desktop session and invalidated on window changes.");
        }
        return ref;
    }

    private ElementInfo withRef(SessionContext context, ElementInfo info, LocatorHolder holder) {
        String refId = registerElement(context, holder.windowId, holder.application,
                holder.pid, holder.locator, info);
        return new ElementInfo(refId, info.role(), info.name(), info.description(),
                info.value(), info.states(), info.actions(), info.bounds(), holder.windowId,
                holder.application, info.childCount());
    }

    private record LocatorHolder(AtspiAccessibilityProvider.Locator locator, String windowId,
                                 String application, int pid) {
    }

    public Map<String, Object> accessibilityTree(String sessionId, TreeRequest request,
                                                 BooleanSupplier cancellationRequested) {
        TreeRequest req = request == null
                ? new TreeRequest(null, 8, 250, 500) : request;
        return withContextLock(sessionId, cancellationRequested, "get_accessibility_tree", () -> {
            AtspiAccessibilityProvider provider = accessibility();
            AtspiAccessibilityProvider.ScopeSelector selector = resolveScopeSelector(
                    req.selector() == null ? null : req.selector().windowId(),
                    req.selector() == null ? null : req.selector().application(),
                    req.selector() == null ? null : req.selector().pid(),
                    req.selector() == null ? null : req.selector().title(),
                    cancellationRequested);
            AtspiAccessibilityProvider.TreeData data = provider.tree(selector,
                    req.maxDepth(), req.maxNodes(), req.maxValueChars());
            SessionContext context = context(sessionId);
            AtspiAccessibilityProvider.ScopeInfo scope = data.scope();
            List<Map<String, Object>> entries = new ArrayList<>();
            LocatorHolder rootHolder = new LocatorHolder(scope.rootLocator(),
                    scope.windowId(), scope.application(), scope.pid());
            entries.add(entry(0, withRef(context, data.root(), rootHolder)));
            for (AtspiAccessibilityProvider.TreeData.TreeNode node : data.nodes()) {
                LocatorHolder holder = new LocatorHolder(node.locator(), scope.windowId(),
                        scope.application(), scope.pid());
                entries.add(entry(node.depth(), withRef(context, node.element(), holder)));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("scope", Map.of(
                    "application", scope.application(),
                    "pid", scope.pid(),
                    "windowId", scope.windowId() == null ? "" : scope.windowId(),
                    "rootRole", scope.rootRole(),
                    "rootName", scope.rootName(),
                    "windowMatched", scope.windowMatched()));
            result.put("entries", entries);
            result.put("nodeCount", data.nodeCount());
            result.put("truncated", data.truncated());
            result.put("elapsedMs", data.elapsedMs());
            result.put("strategy", "semantic");
            result.put("verification", "read_only");
            recordSuccess(context, "get_accessibility_tree", "semantic", "read_only");
            return result;
        });
    }

    private static Map<String, Object> entry(int depth, ElementInfo info) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("depth", depth);
        map.put("ref", info.refId());
        map.put("role", info.role());
        map.put("name", info.name());
        if (info.description() != null && !info.description().isBlank()) {
            map.put("description", info.description());
        }
        if (info.value() != null) {
            map.put("value", info.value());
        }
        map.put("states", info.states());
        map.put("actions", info.actions());
        if (info.bounds() != null) {
            map.put("bounds", info.bounds());
        }
        map.put("childCount", info.childCount());
        return map;
    }

    public List<ElementInfo> findElements(String sessionId, FindRequest request,
                                          BooleanSupplier cancellationRequested) {
        FindRequest req = request == null
                ? new FindRequest(null, null, 5) : request;
        return withContextLock(sessionId, cancellationRequested, "find_element", () -> {
            AtspiAccessibilityProvider provider = accessibility();
            AtspiAccessibilityProvider.ScopeSelector selector = resolveScopeSelector(
                    req.selector() == null ? null : req.selector().windowId(),
                    req.selector() == null ? null : req.selector().application(),
                    req.selector() == null ? null : req.selector().pid(),
                    req.selector() == null ? null : req.selector().title(),
                    cancellationRequested);
            List<AtspiAccessibilityProvider.ElementData> found = provider.find(selector,
                    req.query(), req.maxResults() <= 0 ? 5 : req.maxResults());
            SessionContext context = context(sessionId);
            List<ElementInfo> out = new ArrayList<>();
            for (AtspiAccessibilityProvider.ElementData item : found) {
                LocatorHolder holder = new LocatorHolder(item.locator(),
                        selector.windowId(), item.locator().appName(),
                        item.locator().appPid());
                out.add(withRef(context, item.element(), holder));
            }
            recordSuccess(context, "find_element", "semantic", "read_only");
            return List.copyOf(out);
        });
    }

    public ElementInfo elementProperties(String sessionId, String refId,
                                         int maxValueChars,
                                         BooleanSupplier cancellationRequested) {
        return withContextLock(sessionId, cancellationRequested, "get_element_properties", () -> {
            SessionContext context = context(sessionId);
            ElementRef ref = requireElementRef(context, refId);
            ElementInfo info = accessibility().properties(ref.locator(), maxValueChars);
            ElementInfo result = new ElementInfo(ref.refId(), info.role(), info.name(),
                    info.description(), info.value(), info.states(), info.actions(),
                    info.bounds(), ref.windowId(), ref.application(), info.childCount());
            recordSuccess(context, "get_element_properties", "semantic", "read_only");
            return result;
        });
    }

    public Map<String, Object> elementValue(String sessionId, String refId,
                                            BooleanSupplier cancellationRequested) {
        return withContextLock(sessionId, cancellationRequested, "get_element_value", () -> {
            SessionContext context = context(sessionId);
            ElementRef ref = requireElementRef(context, refId);
            AtspiAccessibilityProvider.ElementValue value = accessibility().value(ref.locator());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ref", ref.refId());
            out.put("role", ref.locator().role());
            out.put("name", ref.locator().name());
            out.put("hasValue", value.hasValue());
            out.put("value", value.redacted() && value.hasValue() ? "[redacted]" : value.text());
            if (value.numericValue() != null) {
                out.put("numericValue", value.numericValue());
            }
            out.put("redacted", value.redacted());
            out.put("editable", value.editable());
            out.put("strategy", "semantic");
            out.put("verification", "read_only");
            recordSuccess(context, "get_element_value", "semantic", "read_only");
            return out;
        });
    }

    public DesktopResult elementOperation(String sessionId, String action, String refId,
                                          Map<String, Object> arguments,
                                          boolean commitOperation,
                                          BooleanSupplier cancellationRequested) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        return withContextLock(sessionId, cancellationRequested, action, () -> {
            SessionContext context = context(sessionId);
            ElementRef ref = requireElementRef(context, refId);
            AtspiAccessibilityProvider provider = accessibility();
            ElementInfo before = safeProperties(provider, ref);
            boolean sensitive = boolArg(args, "sensitive");
            if (!commitOperation && "activate_element".equals(action)
                    && isPersistentOrDestructiveName(before == null ? ""
                    : before.name())) {
                throw new DesktopException("APPROVAL_REQUIRED",
                        "Element '" + (before == null ? "" : before.name())
                                + "' triggers a persistent/destructive action; use "
                                + "desktop_commit with confirm=true after user approval");
            }
            String verification = "unconfirmed";
            boolean verified = false;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ref", ref.refId());
            data.put("target", sensitive && before != null
                    ? new ElementInfo(before.refId(), before.role(), before.name(),
                    before.description(), before.value() == null ? null : "[redacted]",
                    before.states(), before.actions(), before.bounds(), before.windowId(),
                    before.application(), before.childCount())
                    : before);
            data.put("strategy", "semantic");
            data.put("risk", commitOperation ? "persistent" : "reversible");
            switch (action) {
                case "focus_element" -> {
                    provider.focus(ref.locator());
                    verified = waitUntil(() -> {
                        ElementInfo info = safeProperties(provider, ref);
                        return info != null && info.states().contains("focused");
                    }, 700, cancellationRequested);
                    verification = verified ? "verified" : "unconfirmed";
                }
                case "activate_element" -> {
                    String requestedAction = stringArg(args, "actionName", null);
                    provider.performAction(ref.locator(), requestedAction);
                    ElementInfo after = safeProperties(provider, ref);
                    data.put("after", after);
                    data.put("observedActiveWindow", backend.activeWindow().orElse(null));
                    verification = "action_dispatched";
                    verified = false;
                    // For checks/radios, activation toggles; report observed state truthfully.
                }
                case "set_element_value" -> {
                    String value = stringArg(args, "value", null);
                    if (value == null) {
                        throw new DesktopException("INVALID_ARGUMENT", "value is required");
                    }
                    provider.setValue(ref.locator(), value);
                    AtspiAccessibilityProvider.ElementValue afterValue = provider.value(
                            ref.locator());
                    if (sensitive || afterValue.redacted()) {
                        data.put("afterValue", "[redacted]");
                        verification = "value_redacted";
                        verified = false;
                    } else {
                        data.put("afterValue", afterValue.text());
                        verified = value.equals(afterValue.text());
                        verification = verified ? "verified" : "value_mismatch";
                        if (!verified) {
                            throw new DesktopException("VERIFICATION_FAILED",
                                    "Value read-back mismatch after setValue (expected '"
                                            + value + "', observed '" + afterValue.text()
                                            + "')");
                        }
                        data.put("after", safeProperties(provider, ref));
                    }
                }
                case "select_element" -> {
                    provider.select(ref.locator());
                    verified = waitUntil(() -> {
                        ElementInfo info = safeProperties(provider, ref);
                        return info != null && info.states().contains("selected");
                    }, 700, cancellationRequested);
                    verification = verified ? "verified" : "unconfirmed";
                    data.put("after", safeProperties(provider, ref));
                }
                case "toggle_element" -> {
                    boolean beforeChecked = before != null
                            && before.states().contains("checked");
                    provider.toggle(ref.locator());
                    final boolean expected = !beforeChecked;
                    verified = waitUntil(() -> {
                        ElementInfo info = safeProperties(provider, ref);
                        return info != null && info.states().contains("checked") == expected;
                    }, 800, cancellationRequested);
                    verification = verified ? "verified" : "unconfirmed";
                    data.put("beforeChecked", beforeChecked);
                    data.put("after", safeProperties(provider, ref));
                    if (!verified) {
                        throw new DesktopException("VERIFICATION_FAILED",
                                "Checkbox toggle was not observed (before checked="
                                        + beforeChecked + ")");
                    }
                }
                case "expand_element", "collapse_element" -> {
                    boolean expand = "expand_element".equals(action);
                    provider.expand(ref.locator(), expand);
                    verified = waitUntil(() -> {
                        ElementInfo info = safeProperties(provider, ref);
                        return info != null
                                && info.states().contains("expanded") == expand;
                    }, 800, cancellationRequested);
                    verification = verified ? "verified" : "unconfirmed";
                    data.put("after", safeProperties(provider, ref));
                    if (!verified) {
                        throw new DesktopException("VERIFICATION_FAILED",
                                "Expanded state did not become " + expand);
                    }
                }
                case "scroll_element" -> {
                    ElementInfo info = safeProperties(provider, ref);
                    if (info == null || info.bounds() == null) {
                        throw new DesktopException("ACTION_NOT_SUPPORTED",
                                "Element has no screen bounds for scrolling");
                    }
                    int amount = intArg(args, "amount", 3);
                    backend.scroll(info.bounds().centerX(), info.bounds().centerY(),
                            amount, intArg(args, "direction", 1));
                    verification = "unconfirmed";
                    verified = false;
                }
                default -> throw new DesktopException("INVALID_ARGUMENT",
                        "Unsupported semantic element action: " + action);
            }
            if (boolArg(args, "verifyScreenshot")) {
                DesktopResult shot = screenshot(sessionId,
                        new ScreenshotRequest(null, null, null, null, false),
                        cancellationRequested);
                data.put("verificationScreenshot", shot.data());
                if (shot.success()) {
                    verification = verified ? "verified+screenshot" : "screenshot_captured";
                }
            }
            data.put("verification", verification);
            data.put("verified", verified);
            recordSuccess(context, action, "semantic", verification);
            return DesktopResult.ok(action, "semantic",
                    action + " performed semantically on " + ref.locator().role() + " '"
                            + ref.locator().name() + "' (" + verification + ")", data);
        });
    }

    /**
     * Names that commonly commit settings or trigger destructive actions. Matching is
     * word-based so benign labels containing short tokens (for example "Bookmarks"
     * containing "ok") are not misclassified.
     */
    public static boolean isPersistentOrDestructiveName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        java.util.Set<String> words = new java.util.LinkedHashSet<>();
        for (String word : lower.split("[^a-z0-9]+")) {
            if (!word.isBlank()) {
                words.add(word);
            }
        }
        for (String token : List.of("save", "apply", "delete", "remove", "overwrite",
                "confirm", "submit", "publish", "commit", "discard", "reset defaults",
                "erase", "close", "ok")) {
            if (token.contains(" ")) {
                if (lower.contains(token)) {
                    return true;
                }
            } else if (words.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static ElementInfo safeProperties(AtspiAccessibilityProvider provider,
                                              ElementRef ref) {
        try {
            return provider.properties(ref.locator(), 500);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- input

    public DesktopResult inputOperation(String sessionId, String action,
                                        Map<String, Object> arguments,
                                        boolean commitOperation,
                                        BooleanSupplier cancellationRequested) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        return withContextLock(sessionId, cancellationRequested, action, () -> {
            SessionContext context = context(sessionId);
            WindowInfo target = backend.activeWindow().orElse(null);
            if (target != null) {
                checkAllowedApplication(target);
                context.activeWindowId = target.id();
            }
            String strategy;
            String verification = "unverified";
            boolean verified = false;
            Map<String, Object> data = new LinkedHashMap<>();
            switch (action) {
                case "click", "double_click", "right_click" -> {
                    int x = requiredInt(args, "x");
                    int y = requiredInt(args, "y");
                    validatePoint(x, y);
                    int button = "right_click".equals(action) ? 3 : intArg(args, "button", 1);
                    int clicks = "double_click".equals(action) ? 2 : 1;
                    backend.click(x, y, button, clicks);
                    strategy = "visual_coordinate";
                    data.put("x", x);
                    data.put("y", y);
                    data.put("button", button);
                    data.put("clicks", clicks);
                    verification = verifyVisualPostAction(sessionId, args, data,
                            cancellationRequested);
                    verified = !"unverified".equals(verification);
                }
                case "move" -> {
                    int x = requiredInt(args, "x");
                    int y = requiredInt(args, "y");
                    validatePoint(x, y);
                    backend.moveMouse(x, y);
                    strategy = "visual_coordinate";
                    data.put("x", x);
                    data.put("y", y);
                    verification = "action_dispatched";
                }
                case "drag" -> {
                    int fx = requiredInt(args, "fromX");
                    int fy = requiredInt(args, "fromY");
                    int tx = requiredInt(args, "toX");
                    int ty = requiredInt(args, "toY");
                    validatePoint(fx, fy);
                    validatePoint(tx, ty);
                    int duration = Math.max(80, intArg(args, "durationMs", 350));
                    backend.drag(fx, fy, tx, ty, duration);
                    strategy = "visual_coordinate";
                    data.put("from", Map.of("x", fx, "y", fy));
                    data.put("to", Map.of("x", tx, "y", ty));
                    verification = verifyVisualPostAction(sessionId, args, data,
                            cancellationRequested);
                    verified = !"unverified".equals(verification);
                }
                case "scroll" -> {
                    int x = requiredInt(args, "x");
                    int y = requiredInt(args, "y");
                    int amount = requiredInt(args, "amount");
                    int direction = intArg(args, "direction", 1);
                    validatePoint(x, y);
                    backend.scroll(x, y, amount, direction);
                    strategy = "visual_coordinate";
                    data.put("x", x);
                    data.put("y", y);
                    data.put("amount", amount);
                    data.put("direction", direction);
                    verification = verifyVisualPostAction(sessionId, args, data,
                            cancellationRequested);
                    verified = !"unverified".equals(verification);
                }
                case "type_text" -> {
                    String text = stringArg(args, "text", null);
                    if (text == null) {
                        throw new DesktopException("INVALID_ARGUMENT", "text is required");
                    }
                    boolean sensitive = boolArg(args, "sensitive");
                    String refId = stringArg(args, "ref", null);
                    if (refId != null && !refId.isBlank()) {
                        ElementRef ref = requireElementRef(context, refId);
                        AtspiAccessibilityProvider provider = accessibility();
                        ElementInfo before = safeProperties(provider, ref);
                        boolean editable = before != null
                                && before.states().contains("editable");
                        if (editable) {
                            try {
                                provider.setValue(ref.locator(), text);
                                strategy = "semantic";
                                if (!sensitive) {
                                    AtspiAccessibilityProvider.ElementValue after =
                                            provider.value(ref.locator());
                                    verified = text.equals(after.text());
                                    verification = verified ? "verified" : "value_mismatch";
                                    data.put("afterValue", after.redacted() ? "[redacted]"
                                            : after.text());
                                    if (!verified && !after.redacted()) {
                                        throw new DesktopException("VERIFICATION_FAILED",
                                                "Text field value did not match after setValue");
                                    }
                                } else {
                                    verification = "value_redacted";
                                    verified = false;
                                }
                                data.put("ref", ref.refId());
                                break;
                            } catch (DesktopException e) {
                                if (!"ACTION_NOT_SUPPORTED".equals(e.code())
                                        && !"ACTION_FAILED".equals(e.code())) {
                                    throw e;
                                }
                                provider.focus(ref.locator());
                            }
                        } else {
                            provider.focus(ref.locator());
                        }
                        backend.typeText(text);
                        strategy = "semantic_focus+keyboard_input";
                        if (!sensitive) {
                            AtspiAccessibilityProvider.ElementValue after =
                                    provider.value(ref.locator());
                            if (after.hasValue() && !after.redacted()) {
                                verified = text.equals(after.text());
                                verification = verified ? "verified" : "value_mismatch";
                                data.put("afterValue", after.text());
                            } else {
                                verification = "unconfirmed";
                            }
                        } else {
                            verification = "value_redacted";
                        }
                        data.put("ref", ref.refId());
                    } else {
                        backend.typeText(text);
                        strategy = "keyboard_input";
                        verification = "unverified";
                    }
                    data.put("sensitive", sensitive);
                    // Never echo typed text in results/audit when sensitive.
                    data.put("textLength", text.length());
                }
                case "press_key" -> {
                    String key = stringArg(args, "key", null);
                    if (key == null || key.isBlank()) {
                        throw new DesktopException("INVALID_ARGUMENT", "key is required");
                    }
                    backend.pressKey(key);
                    strategy = "keyboard_input";
                    data.put("key", key);
                    verification = verifyVisualPostAction(sessionId, args, data,
                            cancellationRequested);
                    verified = !"unverified".equals(verification);
                }
                case "hotkey" -> {
                    String combo = stringArg(args, "combination", null);
                    if (combo == null || combo.isBlank()) {
                        throw new DesktopException("INVALID_ARGUMENT",
                                "combination is required");
                    }
                    backend.hotkey(combo);
                    strategy = "keyboard_input";
                    data.put("combination", combo);
                    verification = verifyVisualPostAction(sessionId, args, data,
                            cancellationRequested);
                    verified = !"unverified".equals(verification);
                }
                case "read_clipboard" -> {
                    String text = backend.readClipboard();
                    strategy = "backend";
                    data.put("text", text);
                    verification = "read_only";
                    verified = true;
                }
                case "write_clipboard" -> {
                    String text = stringArg(args, "text", null);
                    if (text == null) {
                        throw new DesktopException("INVALID_ARGUMENT", "text is required");
                    }
                    boolean sensitive = boolArg(args, "sensitive");
                    backend.writeClipboard(text);
                    strategy = "backend";
                    data.put("textLength", text.length());
                    data.put("sensitive", sensitive);
                    verification = "action_dispatched";
                }
                default -> throw new DesktopException("INVALID_ARGUMENT",
                        "Unsupported desktop input action: " + action);
            }
            WindowInfo observed = backend.activeWindow().orElse(null);
            data.put("observedActiveWindow", observed);
            data.put("strategy", strategy);
            data.put("verification", verification);
            data.put("verified", verified);
            data.put("risk", commitOperation ? "persistent" : "reversible");
            recordSuccess(context, action, strategy, verification);
            return DesktopResult.ok(action, strategy,
                    action + " performed (" + strategy + ", " + verification + ")", data);
        });
    }

    private String verifyVisualPostAction(String sessionId, Map<String, Object> args,
                                          Map<String, Object> data,
                                          BooleanSupplier cancellationRequested) {
        boolean verifyScreenshot = boolArg(args, "verifyScreenshot");
        boolean configVisual = DesktopAutomationConfig.VERIFY_VISUAL.equals(
                config.verificationPolicy());
        if (verifyScreenshot || configVisual) {
            DesktopResult shot = screenshot(sessionId,
                    new ScreenshotRequest(null, null, null, null, false),
                    cancellationRequested);
            data.put("verificationScreenshot", shot.data());
            return "screenshot_captured";
        }
        return "unverified";
    }

    // ------------------------------------------------------------- waiting

    public WindowInfo waitForWindow(String sessionId, String application, String title,
                                    Integer pid, int timeoutMs,
                                    BooleanSupplier cancellationRequested) {
        return withContextLock(sessionId, cancellationRequested, "wait_for_window", () -> {
            long deadline = System.currentTimeMillis() + Math.max(100,
                    Math.min(config.operationTimeoutMs(), timeoutMs <= 0 ? 5000 : timeoutMs));
            String lastError = "";
            while (System.currentTimeMillis() < deadline) {
                if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
                    throw new DesktopException("CANCELLED", "wait_for_window cancelled");
                }
                try {
                    WindowInfo found = resolveWindow(null, application, title, pid, false);
                    recordSuccess(context(sessionId), "wait_for_window", "backend", "verified");
                    return found;
                } catch (DesktopException e) {
                    lastError = e.getMessage();
                }
                sleepQuietly(100);
            }
            throw new DesktopException("OPERATION_TIMEOUT",
                    "Window not found before timeout: " + lastError);
        });
    }

    public ElementInfo waitForElement(String sessionId, String refId,
                                      int timeoutMs,
                                      BooleanSupplier cancellationRequested) {
        // waitForElement can wait on a selector instead of an existing ref; callers pass a
        // find request through findElements and inspect. This overload verifies that an
        // existing reference remains resolvable/visible within timeout.
        return withContextLock(sessionId, cancellationRequested, "wait_for_element", () -> {
            SessionContext context = context(sessionId);
            ElementRef ref = requireElementRef(context, refId);
            long deadline = System.currentTimeMillis() + Math.max(100,
                    Math.min(config.operationTimeoutMs(), timeoutMs <= 0 ? 5000 : timeoutMs));
            while (System.currentTimeMillis() < deadline) {
                if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
                    throw new DesktopException("CANCELLED", "wait_for_element cancelled");
                }
                ElementInfo info = safeProperties(accessibility(), ref);
                if (info != null && info.states().contains("showing")) {
                    recordSuccess(context, "wait_for_element", "semantic", "verified");
                    return new ElementInfo(ref.refId(), info.role(), info.name(),
                            info.description(), info.value(), info.states(), info.actions(),
                            info.bounds(), ref.windowId(), ref.application(),
                            info.childCount());
                }
                sleepQuietly(100);
            }
            throw new DesktopException("OPERATION_TIMEOUT",
                    "Element did not become showing before timeout: " + refId);
        });
    }

    // ------------------------------------------------------------- helpers

    public void clearElementRefs(SessionContext context) {
        synchronized (context) {
            context.elements.clear();
        }
    }

    public void resetSessionContext(String sessionId) {
        SessionContext context = context(sessionId);
        boolean locked = false;
        try {
            locked = context.lock.tryLock(config.operationTimeoutMs(),
                    TimeUnit.MILLISECONDS);
            clearElementRefs(context);
            context.activeWindowId = "";
            context.lastOperation = "";
            context.lastStrategy = "";
            context.lastVerification = "";
            context.lastError = "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                context.lock.unlock();
            }
        }
    }

    private static boolean waitUntil(Check check, long timeoutMs,
                                     BooleanSupplier cancellationRequested) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() <= deadline) {
            if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
                return false;
            }
            try {
                if (check.ok()) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // keep polling
            }
            sleepQuietly(50);
        }
        return false;
    }

    @FunctionalInterface
    private interface Check {
        boolean ok();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(Math.max(1, ms));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean boolArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return text.equals("true") || text.equals("1") || text.equals("yes");
    }

    private static String stringArg(Map<String, Object> args, String key, String fallback) {
        Object value = args.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static int requiredInt(Map<String, Object> args, String key) {
        if (!args.containsKey(key) || args.get(key) == null) {
            throw new DesktopException("INVALID_ARGUMENT",
                    "Integer argument '" + key + "' is required");
        }
        return intArg(args, key, 0);
    }

    private static int intArg(Map<String, Object> args, String key, int fallback) {
        Object value = args.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                throw new DesktopException("INVALID_ARGUMENT",
                        "Integer argument '" + key + "' is invalid: " + text);
            }
        }
        return fallback;
    }

    /** Snapshot for WYSIWYG views (no mutation, bounded size). */
    public Map<String, Object> statusSnapshot(String sessionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("capabilities", capabilities());
        List<WindowInfo> windows;
        try {
            windows = backend.available() ? backend.windows() : List.of();
        } catch (RuntimeException e) {
            windows = List.of();
        }
        out.put("windows", windows);
        out.put("activeWindow", activeWindow().orElse(null));
        out.put("displays", displays());
        if (sessionId != null && !sessionId.isBlank()) {
            SessionContext context = contexts.get(sessionId);
            if (context != null) {
                synchronized (context) {
                    Map<String, Object> ctx = new LinkedHashMap<>();
                    ctx.put("sessionId", sessionId);
                    ctx.put("elementReferenceCount", context.elements.size());
                    ctx.put("activeWindowId", context.activeWindowId);
                    ctx.put("lastOperation", context.lastOperation);
                    ctx.put("lastStrategy", context.lastStrategy);
                    ctx.put("lastVerification", context.lastVerification);
                    ctx.put("lastError", context.lastError);
                    ctx.put("lastScreenshotAttachment", context.lastScreenshotAttachment);
                    ctx.put("lastElementRef", context.lastElementRef);
                    ctx.put("lastAccess", Instant.ofEpochMilli(context.lastAccess).toString());
                    ElementRef last = context.lastElementRef.isBlank() ? null
                            : context.elements.get(context.lastElementRef);
                    if (last != null) {
                        Map<String, Object> element = new LinkedHashMap<>();
                        element.put("ref", last.refId());
                        element.put("role", last.locator().role());
                        element.put("name", last.locator().name());
                        element.put("description", last.locator().description());
                        element.put("application", last.application());
                        element.put("windowId", last.windowId());
                        ctx.put("selectedElement", element);
                    }
                    out.put("sessionContext", ctx);
                }
            }
        }
        out.put("timestamp", Instant.now().toString());
        return out;
    }

    @Override
    public void close() {
        closed = true;
        contexts.clear();
        try {
            backend.close();
        } catch (RuntimeException ignored) {
            // best effort close
        }
        if (accessibility != null) {
            accessibility.close();
        }
    }
}
