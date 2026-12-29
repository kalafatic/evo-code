package eu.kalafatic.evocode.tests.desktop;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationConfig;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopBackend;
import eu.kalafatic.evocode.harness.desktop.DesktopEnvironment;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Capabilities;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.desktop.UnavailableDesktopBackend;
import eu.kalafatic.evocode.harness.desktop.WaylandDesktopBackend;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tools.DesktopCommitTool;
import eu.kalafatic.evocode.harness.tools.DesktopInspectTool;
import eu.kalafatic.evocode.harness.tools.DesktopInteractTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Deterministic Phase 1-4 desktop automation unit/integration tests (no real desktop). */
class DesktopAutomationUnitTest {

    @TempDir
    Path temp;

    // ------------------------------------------------------------- fakes

    static final class FakeBackend implements DesktopBackend {
        boolean available = true;
        boolean screenshot = true;
        boolean input = true;
        boolean windows = true;
        boolean clipboard = true;
        final List<WindowInfo> windowList = new CopyOnWriteArrayList<>();
        String activeId = "";
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<String> typed = new CopyOnWriteArrayList<>();
        volatile long sleepMs = 0;
        byte[] screenshotBytes = png(800, 600);

        @Override public String name() { return "fake"; }
        @Override public String detail() { return "fake backend"; }
        @Override public boolean available() { return available; }
        @Override public boolean screenshotAvailable() { return screenshot; }
        @Override public boolean inputAvailable() { return input; }
        @Override public boolean windowManagementAvailable() { return windows; }
        @Override public boolean clipboardAvailable() { return clipboard; }
        @Override public List<String> limitations() { return List.of(); }
        @Override public List<DisplayInfo> displays() {
            return List.of(new DisplayInfo(":0", true, new Bounds(0, 0, 1920, 1080), 1.0, 1.0));
        }
        @Override public List<WindowInfo> windows() {
            calls.add("windows");
            maybeSleep();
            return List.copyOf(windowList);
        }
        @Override public Optional<WindowInfo> activeWindow() {
            return windowList.stream().filter(w -> w.id().equals(activeId)).findFirst();
        }
        @Override public Optional<WindowInfo> window(String windowId) {
            return windowList.stream().filter(w -> w.id().equals(windowId)).findFirst();
        }
        @Override public void activateWindow(String windowId) {
            calls.add("activate:" + windowId);
            activeId = windowId;
            replaceWindow(windowId, w -> new WindowInfo(w.id(), w.title(), w.application(),
                    w.className(), w.pid(), w.role(), w.bounds(), true, w.minimized(),
                    w.maximized(), w.visible(), w.desktop(), w.stackOrder()));
            for (WindowInfo w : List.copyOf(windowList)) {
                if (!w.id().equals(windowId) && w.active()) {
                    replaceWindow(w.id(), old -> new WindowInfo(old.id(), old.title(),
                            old.application(), old.className(), old.pid(), old.role(),
                            old.bounds(), false, old.minimized(), old.maximized(),
                            old.visible(), old.desktop(), old.stackOrder()));
                }
            }
        }
        private void replaceWindow(String id, java.util.function.UnaryOperator<WindowInfo> fn) {
            for (int i = 0; i < windowList.size(); i++) {
                WindowInfo w = windowList.get(i);
                if (w.id().equals(id)) {
                    windowList.set(i, fn.apply(w));
                    return;
                }
            }
        }
        @Override public void minimizeWindow(String windowId) {
            calls.add("minimize:" + windowId);
            replaceWindow(windowId, w -> copy(w, true, w.maximized(), false));
        }
        @Override public void maximizeWindow(String windowId) {
            calls.add("maximize:" + windowId);
            replaceWindow(windowId, w -> copy(w, w.minimized(), true, true));
        }
        @Override public void restoreWindow(String windowId) {
            calls.add("restore:" + windowId);
            replaceWindow(windowId, w -> copy(w, false, false, true));
        }
        @Override public void moveResizeWindow(String windowId, int x, int y, int width,
                                               int height) {
            calls.add("moveResize:" + windowId + ":" + x + "," + y + "," + width + "," + height);
            replaceWindow(windowId, w -> new WindowInfo(w.id(), w.title(), w.application(),
                    w.className(), w.pid(), w.role(), new Bounds(x, y, width, height),
                    w.active(), w.minimized(), w.maximized(), w.visible(), w.desktop(),
                    w.stackOrder()));
        }
        private WindowInfo copy(WindowInfo w, boolean minimized, boolean maximized,
                                boolean visible) {
            return new WindowInfo(w.id(), w.title(), w.application(), w.className(), w.pid(),
                    w.role(), w.bounds(), w.active(), minimized, maximized, visible,
                    w.desktop(), w.stackOrder());
        }
        @Override public void requestCloseWindow(String windowId) {
            calls.add("close:" + windowId);
            windowList.removeIf(w -> w.id().equals(windowId));
        }
        @Override public Screenshot capture(Bounds region) {
            calls.add("capture");
            maybeSleep();
            try {
                BufferedImage image = ImageIO.read(new java.io.ByteArrayInputStream(
                        screenshotBytes));
                int w = image.getWidth();
                int h = image.getHeight();
                Bounds b = region == null ? new Bounds(0, 0, w, h) : region;
                return new Screenshot(screenshotBytes, "image/png", w, h, w, h, b, 5);
            } catch (Exception e) {
                throw new DesktopException("SCREENSHOT_FAILED", e.getMessage(), e);
            }
        }
        @Override public void moveMouse(int x, int y) { calls.add("move:" + x + "," + y); }
        @Override public void click(int x, int y, int button, int clicks) {
            calls.add("click:" + x + "," + y + ":" + button + "x" + clicks);
        }
        @Override public void drag(int fromX, int fromY, int toX, int toY, int durationMs) {
            calls.add("drag:" + fromX + "," + fromY + "->" + toX + "," + toY);
        }
        @Override public void scroll(int x, int y, int amount, int direction) {
            calls.add("scroll:" + x + "," + y + ":" + amount + ":" + direction);
        }
        @Override public void typeText(String text) {
            typed.add(text);
            calls.add("typeText:" + text.length());
            maybeSleep();
        }
        @Override public void pressKey(String key) { calls.add("pressKey:" + key); }
        @Override public void hotkey(String combination) { calls.add("hotkey:" + combination); }
        @Override public String readClipboard() { return "clip"; }
        @Override public void writeClipboard(String text) { calls.add("clip:" + text.length()); }
        @Override public void close() { calls.add("close"); }

        private void maybeSleep() {
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static final class InMemoryAttachmentService implements AttachmentService {
        final Map<String, ContentAttachment> stored = new ConcurrentHashMap<>();
        final AtomicInteger sequence = new AtomicInteger(1);

        @Override
        public ContentAttachment store(String sessionId, String filename, String mimeType,
                                       byte[] content) {
            String id = "att-" + sequence.getAndIncrement();
            Path file = Path.of(System.getProperty("java.io.tmpdir"),
                    "evo-code-test-att-" + id + ".bin");
            try {
                Files.write(file, content);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            ContentAttachment attachment = new ContentAttachment(id, sessionId, filename,
                    mimeType, content.length, "sha", file.toString(),
                    ContentAttachment.BINARY_AVAILABLE, null, "", Instant.now());
            stored.put(id, attachment);
            return attachment;
        }
        @Override public Optional<ContentAttachment> find(String id) {
            return Optional.ofNullable(stored.get(id));
        }
        @Override public List<ContentAttachment> listBySession(String sessionId) {
            return stored.values().stream()
                    .filter(a -> sessionId == null ? a.sessionId() == null
                            : sessionId.equals(a.sessionId())).toList();
        }
        @Override public void delete(String id) { stored.remove(id); }
    }

    private static byte[] png(int width, int height) {
        try {
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            g.setColor(Color.BLUE);
            g.fillRect(0, 0, width, height);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static WindowInfo window(String id, String title, String app, int pid,
                                     boolean active, boolean visible) {
        return new WindowInfo(id, title, app, app + "," + app, pid, "normal",
                new Bounds(10, 20, 500, 400), active, false, false, visible, 0,
                Long.parseLong(id.substring(2), 16));
    }

    private static DesktopEnvironment.Probe probe() {
        return DesktopEnvironment.analyze(
                Map.of("DISPLAY", ":0", "XDG_SESSION_TYPE", "x11"),
                new DesktopEnvironment.MachineFacts("Linux", "test", "25",
                        false, Map.of("libX11.so.6", true),
                        Map.of("xwininfo", true)));
    }

    private static DesktopAutomationConfig config(boolean accessibility, int timeout,
                                                  int maxW, int maxH,
                                                  List<String> allowed,
                                                  boolean visualDestructive) {
        return new DesktopAutomationConfig(true, "auto", accessibility, maxW, maxH,
                timeout, "semantic_then_visual", allowed, visualDestructive);
    }

    private static ToolContext context(Session session, boolean readOnly) {
        Workspace workspace = new Workspace("w1", "ws", WorkspaceMode.LOCAL, tempPath(),
                List.of(), Instant.now());
        return new ToolContext(session, workspace, Path.of(tempPath()), null, null,
                () -> false, null, null, "run-1", readOnly);
    }

    private static String tempPath() {
        return System.getProperty("java.io.tmpdir", "/tmp");
    }

    private static Session session() {
        return Session.builder().id("s1").workspaceId("w1").title("test")
                .state(SessionState.RUNNING).build();
    }

    // --------------------------------------------------------------- tests

    @Test
    void unavailableDesktopReportsHonestCapabilities() {
        DesktopAutomationService service = new DesktopAutomationService(
                config(true, 1000, 800, 600, List.of(), false), probe(),
                new UnavailableDesktopBackend("No DISPLAY for test"), null, null, temp);
        try {
            Capabilities caps = service.capabilities();
            assertFalse(caps.desktopAvailable());
            assertFalse(caps.screenshotAvailable());
            assertFalse(caps.inputAvailable());
            assertFalse(caps.windowManagementAvailable());
            assertFalse(caps.accessibilityAvailable());
            assertFalse(caps.permissionsSufficient());
            assertFalse(caps.limitations().isEmpty());
            assertTrue(caps.limitations().stream().anyMatch(s -> s.contains("No DISPLAY")));
        } finally {
            service.close();
        }
    }

    @Test
    void waylandWithoutUtilitiesDoesNotOverclaimCapabilities() {
        DesktopEnvironment.Probe waylandProbe = DesktopEnvironment.analyze(
                Map.of("WAYLAND_DISPLAY", "wayland-0", "XDG_SESSION_TYPE", "wayland"),
                new DesktopEnvironment.MachineFacts("Linux", "test", "25", false,
                        Map.of(), Map.of()));
        assertEquals("wayland", waylandProbe.sessionType());
        WaylandDesktopBackend backend = new WaylandDesktopBackend(waylandProbe, temp, 1000);
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 1000, 800, 600, List.of(), false), waylandProbe,
                backend, null, null, temp);
        try {
            Capabilities caps = service.capabilities();
            assertTrue(caps.desktopAvailable());
            assertFalse(caps.screenshotAvailable());
            assertFalse(caps.inputAvailable());
            assertFalse(caps.windowManagementAvailable());
            assertFalse(caps.clipboardAvailable());
            assertFalse(caps.accessibilityAvailable());
            assertTrue(caps.limitations().stream().anyMatch(s -> s.contains("grim")));
            assertTrue(caps.limitations().stream().anyMatch(s -> s.contains("wtype")));
            assertTrue(caps.limitations().stream().anyMatch(s -> s.contains("window")));
            try {
                backend.windows();
                fail("Wayland window enumeration must not claim support");
            } catch (DesktopException e) {
                assertEquals("UNSUPPORTED_BY_BACKEND", e.code());
            }
        } finally {
            service.close();
        }
    }

    @Test
    void windowManagementResolvesMultipleWindowsAndReportsAmbiguity() {
        FakeBackend backend = new FakeBackend();
        backend.windowList.add(window("0x10", "Demo One", "Demo", 1001, true, true));
        backend.windowList.add(window("0x11", "Demo Two", "Demo", 1001, false, true));
        backend.activeId = "0x10";
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 1000, 800, 600, List.of(), false), probe(), backend, null,
                null, temp);
        try {
            List<WindowInfo> found = service.findApplication("s1", "Demo");
            assertEquals(2, found.size());
            // Explicit window id activates the second window and invalidates refs.
            DesktopResult activated = service.activateWindow("s1", "0x11", null, null, null,
                    () -> false);
            assertTrue(activated.success(), activated.error());
            assertTrue(activated.data().get("observedActiveWindow") instanceof WindowInfo);
            assertEquals("0x11", backend.activeId);
            // Ambiguous application query with multiple visible inactive windows is rejected.
            FakeBackend backend2 = new FakeBackend();
            backend2.windowList.add(window("0x20", "Same One", "SameApp", 2001, false, true));
            backend2.windowList.add(window("0x21", "Same Two", "SameApp", 2001, false, true));
            DesktopAutomationService service2 = new DesktopAutomationService(
                    config(false, 1000, 800, 600, List.of(), false), probe(), backend2,
                    null, null, temp);
            try {
                try {
                    service2.activateWindow("s2", null, "SameApp", null, null, () -> false);
                    fail("ambiguous same-application window selection must be explicit");
                } catch (DesktopException e) {
                    assertEquals("AMBIGUOUS_WINDOW", e.code());
                }
            } finally {
                service2.close();
            }
            // Minimize/maximize/restore/close are executed and verified.
            backend.windowList.clear();
            backend.windowList.add(window("0x30", "Control", "Demo", 1001, true, true));
            backend.activeId = "0x30";
            assertTrue(service.windowControl("s1", "minimize_window", "0x30", null, null,
                    null, null, null, null, null, () -> false).success());
            assertTrue(service.windowControl("s1", "maximize_window", "0x30", null, null,
                    null, null, null, null, null, () -> false).success());
            assertTrue(service.windowControl("s1", "restore_window", "0x30", null, null,
                    null, null, null, null, null, () -> false).success());
            DesktopResult moved = service.windowControl("s1", "move_resize_window", "0x30",
                    null, null, null, 50, 60, 640, 480, () -> false);
            assertTrue(moved.success(), moved.error());
            assertTrue(service.windowControl("s1", "close_window", "0x30", null, null, null,
                    null, null, null, null, () -> false).success());
            assertTrue(service.windows("s1").isEmpty());
        } finally {
            service.close();
        }
    }

    @Test
    void screenshotIsScaledStoredInAttachmentServiceAndExposesImageReference() throws Exception {
        FakeBackend backend = new FakeBackend();
        backend.screenshotBytes = png(1200, 900);
        InMemoryAttachmentService attachments = new InMemoryAttachmentService();
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 2000, 400, 300, List.of(), false), probe(), backend, null,
                () -> attachments, temp);
        try {
            DesktopResult result = service.screenshot("s-shot",
                    new DesktopAutomationService.ScreenshotRequest(null, null, 400, 300,
                            false), () -> false);
            assertTrue(result.success(), result.error());
            assertEquals("visual_capture", result.strategy());
            assertEquals(400, ((Number) result.data().get("width")).intValue());
            assertEquals(300, ((Number) result.data().get("height")).intValue());
            assertEquals(1200, ((Number) result.data().get("originalWidth")).intValue());
            String attachmentId = String.valueOf(result.data().get("attachmentId"));
            assertFalse(attachmentId.isBlank());
            assertTrue(attachments.stored.containsKey(attachmentId));
            assertEquals("s-shot", attachments.stored.get(attachmentId).sessionId());
            assertFalse(result.data().containsKey("imageBase64"));
            List<?> imageRefs = (List<?>) result.data().get("imageAttachments");
            assertEquals(List.of(attachmentId), imageRefs);

            DesktopResult preview = service.screenshot("s-shot",
                    new DesktopAutomationService.ScreenshotRequest(null, null, 400, 300,
                            true), () -> false);
            assertTrue(preview.success());
            assertNotNull(preview.data().get("imageDataUrl"));
            Files.deleteIfExists(Path.of(attachments.stored.get(attachmentId).storageRef()));
        } finally {
            service.close();
        }
    }

    @Test
    void sessionLockTimeoutAndCancellationAreExplicit() {
        FakeBackend backend = new FakeBackend();
        backend.windowList.add(window("0x40", "Slow", "SlowApp", 3001, true, true));
        backend.sleepMs = 750;
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 500, 800, 600, List.of(), false), probe(), backend, null,
                null, temp);
        try {
            Thread worker = new Thread(() -> service.windows("lock-session"));
            worker.start();
            Thread.sleep(80);
            try {
                service.windows("lock-session");
                fail("concurrent desktop operation must not interleave silently");
            } catch (DesktopException e) {
                assertEquals("OPERATION_TIMEOUT", e.code());
            }
            worker.join(2000);
            backend.sleepMs = 0;
            try {
                service.screenshot("cancel-session",
                        new DesktopAutomationService.ScreenshotRequest(null, null, null,
                                null, false), () -> true);
                fail("cancelled supplier must stop operation");
            } catch (DesktopException e) {
                assertEquals("CANCELLED", e.code());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            service.close();
        }
    }

    @Test
    void allowedApplicationsDeniesUnlistedTarget() {
        FakeBackend backend = new FakeBackend();
        backend.windowList.add(window("0x50", "Secret App", "SecretApp", 4001, true, true));
        backend.activeId = "0x50";
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 1000, 800, 600, List.of("AllowedApp"), false), probe(),
                backend, null, null, temp);
        try {
            try {
                service.activateWindow("s1", "0x50", null, null, null, () -> false);
                fail("unlisted application must be denied");
            } catch (DesktopException e) {
                assertEquals("PERMISSION_DENIED", e.code());
            }
            try {
                service.inputOperation("s1", "click", Map.of("x", 100, "y", 100), false,
                        () -> false);
                fail("input targeting unlisted active application must be denied");
            } catch (DesktopException e) {
                assertEquals("PERMISSION_DENIED", e.code());
            }
        } finally {
            service.close();
        }
    }

    @Test
    void toolsEnforceReadOnlyRolesRedactionConfirmationsAndStrategyHonesty() {
        FakeBackend backend = new FakeBackend();
        backend.windowList.add(window("0x60", "Editor", "Demo", 5001, true, true));
        backend.activeId = "0x60";
        InMemoryAttachmentService attachments = new InMemoryAttachmentService();
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 1000, 800, 600, List.of(), false), probe(), backend, null,
                () -> attachments, temp);
        try {
            DefaultToolRegistry registry = new DefaultToolRegistry();
            registry.register(new DesktopInspectTool(service));
            registry.register(new DesktopInteractTool(service));
            registry.register(new DesktopCommitTool(service));
            InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
            List<String> events = new CopyOnWriteArrayList<>();
            bus.subscribe(e -> true, e -> events.add(e.type().name() + ":" + e.dataJson()));
            ToolEngine engine = new ToolEngine(registry, bus);
            Session session = session();

            // Tool definitions are read-only/reversible/commit split correctly.
            assertTrue(registry.find("desktop_inspect").orElseThrow().definition().readOnly());
            assertFalse(registry.find("desktop_interact").orElseThrow().definition().readOnly());
            assertFalse(registry.find("desktop_commit").orElseThrow().definition().readOnly());

            ToolContext readOnly = context(session, true);
            ToolCall inspect = engine.execute(readOnly, "desktop_inspect",
                    Map.of("action", "capabilities"));
            assertEquals("COMPLETED", inspect.state().name());
            ToolCall interact = engine.execute(readOnly, "desktop_interact",
                    Map.of("action", "click", "x", 50, "y", 50));
            assertEquals("FAILED", interact.state().name());
            assertTrue(interact.errorMessage().contains("read-only"));
            ToolCall commit = engine.execute(readOnly, "desktop_commit",
                    Map.of("action", "click", "x", 50, "y", 50, "confirm", true));
            assertEquals("FAILED", commit.state().name());

            ToolContext normal = context(session, false);
            // Coordinate input reports visual_coordinate and explicit unverified status.
            ToolCall click = engine.execute(normal, "desktop_interact",
                    Map.of("action", "click", "x", 50, "y", 60));
            assertEquals("COMPLETED", click.state().name());
            assertTrue(click.resultJson().contains("visual_coordinate"));
            assertTrue(click.resultJson().contains("unverified"));

            // Sensitive text is redacted from audit arguments, events and result output.
            ToolCall typed = engine.execute(normal, "desktop_interact",
                    Map.of("action", "type_text", "text", "super-secret-value",
                            "sensitive", true));
            assertEquals("COMPLETED", typed.state().name());
            assertEquals(List.of("super-secret-value"), backend.typed);
            assertFalse(typed.argumentsJson().contains("super-secret-value"));
            assertFalse(typed.resultJson().contains("super-secret-value"));
            assertTrue(events.stream().noneMatch(e -> e.contains("super-secret-value")));

            // Commit requires explicit confirmation and refuses visual destructive clicks.
            ToolCall unconfirmed = engine.execute(normal, "desktop_commit",
                    Map.of("action", "click", "x", 10, "y", 10));
            assertEquals("FAILED", unconfirmed.state().name());
            assertTrue(unconfirmed.errorMessage().contains("CONFIRMATION_REQUIRED"));
            ToolCall destructive = engine.execute(normal, "desktop_commit",
                    Map.of("action", "click", "x", 10, "y", 10,
                            "confirm", true, "risk", "destructive"));
            assertEquals("FAILED", destructive.state().name());
            assertTrue(destructive.errorMessage().contains("SEMANTIC_CONFIRMATION_REQUIRED"));
            ToolCall missingRef = engine.execute(normal, "desktop_commit",
                    Map.of("action", "activate_element", "confirm", true));
            assertEquals("FAILED", missingRef.state().name());
            assertTrue(missingRef.errorMessage().contains("ELEMENT_REFERENCE_REQUIRED"));

            // Inspect screenshot exposes bounded attachment image reference.
            ToolCall shot = engine.execute(normal, "desktop_inspect",
                    Map.of("action", "capture_screenshot", "maxWidth", 400, "maxHeight", 300));
            assertEquals("COMPLETED", shot.state().name());
            assertTrue(shot.resultJson().contains("\"imageAttachments\":[\"att-"));
            assertFalse(shot.resultJson().contains("imageBase64"));
            for (ContentAttachment attachment : attachments.stored.values()) {
                Files.deleteIfExists(Path.of(attachment.storageRef()));
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            service.close();
        }
    }

    @Test
    void unknownReferencedElementIsStaleAndPersistentNamesAreClassified() {
        FakeBackend backend = new FakeBackend();
        DesktopAutomationService service = new DesktopAutomationService(
                config(false, 1000, 800, 600, List.of(), false), probe(), backend, null,
                null, temp);
        try {
            try {
                service.elementOperation("s1", "focus_element", "el-999", Map.of(), false,
                        () -> false);
                fail("unknown element reference must fail explicitly");
            } catch (DesktopException e) {
                assertEquals("STALE_ELEMENT_REFERENCE", e.code());
            }
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName("Apply"));
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName("Save"));
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName(
                    "Delete permanently"));
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName("OK"));
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName("Apply and Close"));
            assertTrue(DesktopAutomationService.isPersistentOrDestructiveName("Reset Defaults"));
            assertFalse(DesktopAutomationService.isPersistentOrDestructiveName("Cancel"));
            assertFalse(DesktopAutomationService.isPersistentOrDestructiveName("General"));
            assertFalse(DesktopAutomationService.isPersistentOrDestructiveName("Bookmarks"),
                    "substring 'ok' must not classify benign labels as destructive");
            assertFalse(DesktopAutomationService.isPersistentOrDestructiveName("Token settings"));
            assertFalse(DesktopAutomationService.isPersistentOrDestructiveName("Look up"));
        } finally {
            service.close();
        }
    }
}
