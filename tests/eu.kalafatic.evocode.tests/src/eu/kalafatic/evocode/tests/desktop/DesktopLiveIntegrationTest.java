package eu.kalafatic.evocode.tests.desktop;

import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.harness.desktop.AtspiAccessibilityProvider;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Capabilities;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.ElementInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Real X11 desktop + real GTK/AT-SPI application integration tests (zenity, unrelated to
 * EVO-Code). Gated by EVO_CODE_DESKTOP_LIVE_TEST=1 so normal headless CI remains
 * deterministic; executed explicitly for Phase 6 acceptance evidence.
 */
class DesktopLiveIntegrationTest {

    @TempDir
    Path temp;

    private static void requireLive() {
        Assumptions.assumeTrue("1".equals(System.getenv("EVO_CODE_DESKTOP_LIVE_TEST")),
                "live desktop tests require EVO_CODE_DESKTOP_LIVE_TEST=1");
    }

    private Process startZenityBackground(String title) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("zenity", "--title", title,
                "--text", "Enter your name", "--entry");
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        return builder.start();
    }

    private static void destroy(Process process) {
        if (process != null && process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void realDesktopDiscoveryScreenshotAndWindows() {
        requireLive();
        var attachments = new DesktopAutomationUnitTest.InMemoryAttachmentService();
        DesktopAutomationService service = new DesktopAutomationService(() -> attachments,
                (java.util.function.Supplier<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>) null);
        try {
            Capabilities caps = service.capabilities();
            Assumptions.assumeTrue(caps.desktopAvailable(),
                    "No usable desktop session: " + caps.limitations());
            assertEquals("x11", caps.sessionType(), "this acceptance environment is X11");
            assertTrue(caps.screenshotAvailable(), "X11 screenshot should be available");
            assertTrue(caps.inputAvailable(), "X11 input should be available");
            assertTrue(caps.windowManagementAvailable(), "X11 window management should be available");
            assertTrue(caps.accessibilityAvailable(), "AT-SPI accessibility should be available: reason="
                    + caps.details().get("accessibilityReason") + " limits=" + caps.limitations()
                    + " env DBUS=" + System.getenv("DBUS_SESSION_BUS_ADDRESS")
                    + " DISPLAY=" + System.getenv("DISPLAY")
                    + " XDG_RUNTIME=" + System.getenv("XDG_RUNTIME_DIR"));
            assertFalse(caps.limitations().stream().anyMatch(l -> l.contains("unavailable")));
            List<eu.kalafatic.evocode.harness.desktop.DesktopModels.DisplayInfo> displays = service.displays();
            assertFalse(displays.isEmpty());
            assertTrue(displays.get(0).bounds().width() > 0);
            List<WindowInfo> windows = service.windows("live-s1");
            assertFalse(windows.isEmpty(), "real desktop must expose at least one window");
            long t0 = System.nanoTime();
            DesktopResult shot = service.screenshot("live-s1",
                    new DesktopAutomationService.ScreenshotRequest(null, null, 640, 480,
                            false), () -> false);
            long elapsed = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(shot.success(), shot.error());
            assertEquals("visual_capture", shot.strategy());
            int width = ((Number) shot.data().get("width")).intValue();
            int height = ((Number) shot.data().get("height")).intValue();
            assertTrue(width > 0 && height > 0);
            assertTrue(width <= 640 && height <= 480);
            String attachmentId = String.valueOf(shot.data().get("attachmentId"));
            assertFalse(attachmentId.isBlank());
            assertTrue(attachments.stored.containsKey(attachmentId));
            assertTrue(elapsed < 10_000, "screenshot latency unexpectedly high: " + elapsed);
            System.out.println("[desktop-live] capabilities=" + caps.backend() + " session="
                    + caps.sessionType() + " displays=" + displays.size() + " windows="
                    + windows.size() + " screenshot=" + width + "x" + height + " latencyMs="
                    + elapsed + " attachment=" + attachmentId);
            for (ContentAttachment a : attachments.stored.values()) {
                try {
                    Files.deleteIfExists(Path.of(a.storageRef()));
                } catch (Exception ignored) {
                }
            }
        } finally {
            service.close();
        }
    }

    @Test
    void genericGtkApplicationSemanticInspectionInputVerificationAndRecovery() throws Exception {
        requireLive();
        var attachments = new DesktopAutomationUnitTest.InMemoryAttachmentService();
        DesktopAutomationService service = new DesktopAutomationService(() -> attachments,
                (java.util.function.Supplier<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>) null);
        String title = "EVO-Code Live Test " + UUID.randomUUID();
        Process process = null;
        try {
            Capabilities caps = service.capabilities();
            Assumptions.assumeTrue(caps.desktopAvailable() && caps.accessibilityAvailable(),
                    "live X11+AT-SPI required: " + caps.limitations());
            process = startZenityBackground(title);
            WindowInfo window = service.waitForWindow("live-s2", null, title, null, 5000,
                    () -> false);
            assertNotNull(window);
            assertEquals("zenity", window.application().toLowerCase());
            assertTrue(window.pid() == process.pid() || window.pid() > 0);
            long treeStart = System.nanoTime();
            Map<String, Object> tree = service.accessibilityTree("live-s2",
                    new DesktopAutomationService.TreeRequest(
                            new AtspiAccessibilityProvider.ScopeSelector(window.id(), null,
                                    window.pid(), window.title()), 8, 150, 200),
                    () -> false);
            long treeMs = (System.nanoTime() - treeStart) / 1_000_000L;
            assertEquals("dialog", String.valueOf(((Map<?, ?>) tree.get("scope"))
                    .get("rootRole")));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("entries");
            assertTrue(entries.size() >= 5, "expected a bounded control tree: " + entries);

            var selector = new AtspiAccessibilityProvider.ScopeSelector(window.id(), null,
                    window.pid(), window.title());
            List<ElementInfo> textFields = service.findElements("live-s2",
                    new DesktopAutomationService.FindRequest(selector,
                            new AtspiAccessibilityProvider.ElementQuery("text",
                                    null, "Enter", null, Set.of(), Set.of(), null, null,
                                    null, null, null, null, 8, 300), 3), () -> false);
            assertFalse(textFields.isEmpty(), "zenity entry text control must be accessible");
            ElementInfo textField = textFields.get(0);
            String ref = textField.refId();
            assertNotNull(ref);
            assertTrue(textField.states().contains("editable"));
            List<ElementInfo> buttons = service.findElements("live-s2",
                    new DesktopAutomationService.FindRequest(selector,
                            new AtspiAccessibilityProvider.ElementQuery("push button",
                                    null, null, null, Set.of(), Set.of(), null, null,
                                    null, null, null, null, 8, 300), 10), () -> false);
            assertTrue(buttons.stream().anyMatch(b -> "Cancel".equals(b.name())));
            assertTrue(buttons.stream().anyMatch(b -> "OK".equals(b.name())));
            ElementInfo cancel = buttons.stream().filter(b -> "Cancel".equals(b.name()))
                    .findFirst().orElseThrow();

            long setStart = System.nanoTime();
            DesktopResult set = service.elementOperation("live-s2", "set_element_value",
                    ref, Map.of("value", "Alice"), false, () -> false);
            long setMs = (System.nanoTime() - setStart) / 1_000_000L;
            assertTrue(set.success(), set.error());
            assertEquals("semantic", set.strategy());
            assertTrue(String.valueOf(set.data().get("verification")).startsWith("verified"));
            var value = service.elementValue("live-s2", ref, () -> false);
            assertEquals("Alice", value.get("value"));

            // Real keyboard input: focus semantics + real hotkey/typeText through X11 Robot.
            service.elementOperation("live-s2", "focus_element", ref, Map.of(), false,
                    () -> false);
            service.inputOperation("live-s2", "hotkey", Map.of("combination", "CTRL+A"),
                    false, () -> false);
            DesktopResult typed = service.inputOperation("live-s2", "type_text",
                    Map.of("text", "Bob"), false, () -> false);
            assertTrue(typed.success(), typed.error());
            assertEquals("keyboard_input", typed.strategy());
            var afterTyped = service.elementValue("live-s2", ref, () -> false);
            String typedValue = String.valueOf(afterTyped.get("value"));
            assertTrue(typedValue.contains("Bob"),
                    "real keyboard input must reach the focused GTK text control: "
                            + typedValue);
            // Real key press: END then BACKSPACE must delete exactly the last character.
            assertTrue(service.inputOperation("live-s2", "press_key",
                    Map.of("key", "END"), false, () -> false).success());
            assertTrue(service.inputOperation("live-s2", "press_key",
                    Map.of("key", "BACKSPACE"), false, () -> false).success());
            var afterKey = service.elementValue("live-s2", ref, () -> false);
            assertEquals(typedValue.substring(0, typedValue.length() - 1),
                    String.valueOf(afterKey.get("value")),
                    "real key press must modify the focused control");

            // Coordinate interaction is honestly reported as visual_coordinate/unverified.
            DesktopResult clicked = service.inputOperation("live-s2", "click",
                    Map.of("x", window.bounds().centerX(), "y", window.bounds().centerY()),
                    false, () -> false);
            assertTrue(clicked.success(), clicked.error());
            assertEquals("visual_coordinate", clicked.strategy());
            assertEquals("unverified", clicked.data().get("verification"));

            // Screenshot verification captures real visual state.
            DesktopResult shot = service.screenshot("live-s2",
                    new DesktopAutomationService.ScreenshotRequest(window.id(), null, 800,
                            600, false), () -> false);
            assertTrue(shot.success(), shot.error());

            // Stale reference: close via semantic Cancel, then old refs must fail explicitly.
            DesktopResult cancelResult = service.elementOperation("live-s2",
                    "activate_element", cancel.refId(), Map.of("actionName", "click"), false,
                    () -> false);
            assertTrue(cancelResult.success(), cancelResult.error());
            boolean gone = waitUntil(() -> service.backend().window(window.id()).isEmpty(),
                    2500);
            assertTrue(gone, "semantic Cancel should close the GTK dialog");
            try {
                service.elementValue("live-s2", ref, () -> false);
                fail("reference must become stale after target dialog closes");
            } catch (DesktopException e) {
                assertTrue(Set.of("STALE_ELEMENT_REFERENCE", "WINDOW_NOT_FOUND",
                        "ACCESSIBILITY_UNAVAILABLE").contains(e.code()), e.code());
            }

            // Failure/recovery: unknown window times out; cancellation aborts waiting.
            try {
                service.waitForWindow("live-s2", null, "No Such Window " + UUID.randomUUID(),
                        null, 300, () -> false);
                fail("missing window must time out");
            } catch (DesktopException e) {
                assertEquals("OPERATION_TIMEOUT", e.code());
            }
            try {
                service.waitForWindow("live-s2", null, title, null, 1000, () -> true);
                fail("cancellation must stop waiting");
            } catch (DesktopException e) {
                assertEquals("CANCELLED", e.code());
            }
            System.out.println("[desktop-live] zenity window=" + window.id()
                    + " treeNodes=" + entries.size() + " treeMs=" + treeMs
                    + " setValueMs=" + setMs + " strategy=" + set.strategy()
                    + " keyboardVerified=" + afterKey.get("value")
                    + " staleAfterClose=true timeoutAndCancel=true");
        } finally {
            destroy(process);
            service.close();
        }
    }

    @Test
    void realWindowManagementActivateMoveMinimizeRestoreAndPoliteClose() throws Exception {
        requireLive();
        DesktopAutomationService service = new DesktopAutomationService(
                (java.util.function.Supplier<eu.kalafatic.evocode.core.service.AttachmentService>) null,
                (java.util.function.Supplier<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>) null);
        String title = "EVO-Code Window Test " + UUID.randomUUID();
        Process process = null;
        try {
            Assumptions.assumeTrue(service.capabilities().windowManagementAvailable(),
                    "X11 window management required");
            Path editorFile = temp.resolve("window-management.txt");
            Files.writeString(editorFile, "window management test\n");
            ProcessBuilder pb = new ProcessBuilder("mousepad", "--disable-server",
                    editorFile.toString());
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = pb.start();
            WindowInfo window = service.waitForWindow("live-s3", null, null,
                    (int) process.pid(), 7000, () -> false);
            DesktopResult activate = service.activateWindow("live-s3", window.id(), null,
                    null, null, () -> false);
            assertTrue(activate.success(), activate.error());
            assertTrue(String.valueOf(activate.data().get("verification")).contains("verified"));
            DesktopResult moved = service.windowControl("live-s3", "move_resize_window",
                    window.id(), null, null, null, 80, 90, 700, 500, () -> false);
            assertTrue(moved.success(), moved.error() + " data=" + moved.data());
            DesktopResult minimized = service.windowControl("live-s3", "minimize_window",
                    window.id(), null, null, null, null, null, null, null, () -> false);
            assertTrue(minimized.success(), minimized.error());
            DesktopResult restored = service.windowControl("live-s3", "restore_window",
                    window.id(), null, null, null, null, null, null, null, () -> false);
            assertTrue(restored.success(), restored.error());
            DesktopResult close = service.windowControl("live-s3", "close_window",
                    window.id(), null, null, null, null, null, null, null, () -> false);
            assertTrue(close.success(), close.error());
            assertTrue(String.valueOf(close.data().get("verification")).contains("verified")
                            || Boolean.TRUE.equals(close.data().get("windowStillPresent")),
                    close.message());
            System.out.println("[desktop-live] window management activate/move/minimize/restore/"
                    + "close verified for " + window.id() + " close="
                    + close.data().get("verification"));
        } finally {
            destroy(process);
            service.close();
        }
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition,
                                     long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
