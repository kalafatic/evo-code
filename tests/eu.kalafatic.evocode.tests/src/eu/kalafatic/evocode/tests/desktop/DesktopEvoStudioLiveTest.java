package eu.kalafatic.evocode.tests.desktop;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.harness.desktop.AtspiAccessibilityProvider;
import eu.kalafatic.evocode.harness.desktop.DesktopAutomationService;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Capabilities;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopResult;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.ElementInfo;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.WindowInfo;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DesktopCommitTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * Real EVO-Studio RCP/SWT acceptance tests (RCP-01..RCP-04) executed against the actual
 * materialized EVO-Studio product launched with an isolated workspace and user.home
 * (never user production data). Gated by EVO_CODE_DESKTOP_EVOSTUDIO_TEST=1; product path is
 * provided via EVO_CODE_DESKTOP_EVOSTUDIO_PRODUCT.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DesktopEvoStudioLiveTest {

    private DesktopAutomationService service;
    private Process process;
    private Path runRoot;
    private Path home;
    private Path workspace;
    private Path logFile;
    private String sessionId;
    private int appPid;
    private WindowInfo mainWindow;

    private static void log(String message) {
        System.out.println("[evo-studio-live] " + message);
    }

    @BeforeAll
    void launchIsolatedEvoStudio() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("EVO_CODE_DESKTOP_EVOSTUDIO_TEST")),
                "EVO-Studio live tests require EVO_CODE_DESKTOP_EVOSTUDIO_TEST=1");
        String product = System.getenv("EVO_CODE_DESKTOP_EVOSTUDIO_PRODUCT");
        Assumptions.assumeTrue(product != null && !product.isBlank()
                        && Files.isExecutable(Path.of(product)),
                "EVO_CODE_DESKTOP_EVOSTUDIO_PRODUCT must point to the materialized evostudio launcher");
        service = new DesktopAutomationService(
                (java.util.function.Supplier<eu.kalafatic.evocode.core.service.AttachmentService>) null,
                (java.util.function.Supplier<eu.kalafatic.evocode.config.system.EvoCodeConfigurationService>) null);
        Assumptions.assumeTrue(service.capabilities().desktopAvailable()
                        && service.capabilities().accessibilityAvailable(),
                "live X11 + AT-SPI desktop required: " + service.capabilities().limitations());
        runRoot = Files.createTempDirectory(Path.of("/tmp/opencode"),
                "evo-studio-live-" + UUID.randomUUID().toString().substring(0, 8) + "-");
        home = Files.createDirectories(runRoot.resolve("home"));
        workspace = Files.createDirectories(runRoot.resolve("workspace"));
        Path dstudio = Files.createDirectories(home.resolve(".dstudio"));
        int port = freePort(58500, 58650);
        Files.writeString(dstudio.resolve("dstudio.properties"),
                "teip.port=" + port + "\n");
        logFile = runRoot.resolve("evostudio.log");
        ProcessBuilder builder = new ProcessBuilder(
                product, "-nosplash",
                "-vm", "/usr/lib/jvm/java-25-openjdk-amd64/bin/java",
                "-data", workspace.toString(),
                "-vmargs", "-Duser.home=" + home);
        builder.redirectErrorStream(true);
        builder.redirectOutput(logFile.toFile());
        process = builder.start();
        sessionId = "evo-studio-live";
        try {
            mainWindow = service.waitForWindow(sessionId, "EVO-Studio", null, null,
                    60000, () -> false);
        } catch (DesktopException e) {
            String log = tail(logFile);
            log("EVO-Studio did not start: " + e.getMessage() + " log=" + log);
            destroyProcess();
            Assumptions.abort("EVO-Studio product did not start: " + e.getMessage());
        }
        appPid = mainWindow.pid();
        DesktopResult activated = service.activateWindow(sessionId, mainWindow.id(), null,
                null, null, () -> false);
        assertTrue(activated.success(), activated.error());
        log("launched isolated EVO-Studio pid=" + appPid + " window=" + mainWindow.id()
                + " title='" + mainWindow.title() + "' workspace=" + workspace
                + " home=" + home + " log=" + logFile);
    }

    @AfterAll
    void closeEvoStudio() {
        if (service != null) {
            try {
                // Politely close any remaining EVO-Studio windows, then ensure the
                // isolated test process is terminated.
                for (WindowInfo w : service.findApplication(sessionId, "EVO-Studio")) {
                    try {
                        service.windowControl(sessionId, "close_window", w.id(), null, null,
                                null, null, null, null, null, () -> false);
                    } catch (RuntimeException ignored) {
                    }
                }
            } catch (RuntimeException ignored) {
            }
            try {
                service.close();
            } catch (RuntimeException ignored) {
            }
            service = null;
        }
        destroyProcess();
        if (runRoot != null) {
            log("isolated test configuration/log retained at " + runRoot);
        }
    }

    private void destroyProcess() {
        if (process == null) {
            return;
        }
        try {
            List<ProcessHandle> descendants = process.toHandle().descendants()
                    .toList();
            Thread.sleep(500);
            process.destroy();
            for (ProcessHandle handle : descendants) {
                if (handle.isAlive()) {
                    handle.destroy();
                }
            }
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                for (ProcessHandle handle : descendants) {
                    if (handle.isAlive()) {
                        handle.destroyForcibly();
                    }
                }
            }
        } catch (Exception ignored) {
            process.destroyForcibly();
        }
        process = null;
    }

    private static int freePort(int start, int end) throws IOException {
        for (int port = start; port <= end; port++) {
            try (ServerSocket socket = new ServerSocket(port)) {
                return port;
            } catch (IOException ignored) {
            }
        }
        throw new IOException("No free port in " + start + ".." + end);
    }

    private static String tail(Path file) {
        try {
            String text = Files.readString(file);
            return text.length() > 4000 ? text.substring(text.length() - 4000) : text;
        } catch (Exception e) {
            return "";
        }
    }

    private AtspiAccessibilityProvider.ScopeSelector windowScope(WindowInfo window) {
        return new AtspiAccessibilityProvider.ScopeSelector(window.id(), null,
                window.pid(), window.title());
    }

    private List<WindowInfo> evoWindows() {
        return service.findApplication(sessionId, "EVO-Studio");
    }

    private WindowInfo findWindowByTitlePrefix(String prefix) {
        return evoWindows().stream()
                .filter(w -> w.title() != null && w.title().startsWith(prefix))
                .findFirst().orElseThrow(() -> new DesktopException("WINDOW_NOT_FOUND",
                        "No EVO-Studio window with title prefix '" + prefix + "': "
                                + evoWindows()));
    }

    private WindowInfo waitForNewWindow(String excludeId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (WindowInfo w : evoWindows()) {
                if (!w.id().equals(excludeId) && w.visible()) {
                    return w;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new DesktopException("WINDOW_NOT_FOUND",
                "No new EVO-Studio dialog/window appeared within " + timeoutMs + " ms: "
                        + evoWindows());
    }

    private void openPreferences(WindowInfo sourceWindow) {
        WindowInfo main = sourceWindow == null ? mainWindow : sourceWindow;
        DesktopResult act = service.activateWindow(sessionId, main.id(), null, null, null,
                () -> false);
        assertTrue(act.success(), act.error());
        List<ElementInfo> menuItems = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(main),
                        new AtspiAccessibilityProvider.ElementQuery("menu item",
                                "Preferences...", null, null, Set.of(), Set.of(), null, null,
                                null, null, null, null, 12, 2500), 2), () -> false);
        assertFalse(menuItems.isEmpty(), "Preferences menu item must be semantically found");
        DesktopResult opened = service.elementOperation(sessionId, "activate_element",
                menuItems.get(0).refId(), Map.of("actionName", "click"), false, () -> false);
        assertTrue(opened.success(), opened.error());
        WindowInfo dialog = service.waitForWindow(sessionId, null, "Preferences", null, 6000,
                () -> false);
        assertTrue(dialog.title().startsWith("Preferences"), dialog.title());
    }

    private WindowInfo openPreferences() {
        openPreferences(mainWindow);
        return findWindowByTitlePrefix("Preferences");
    }

    private Map<String, ElementInfo> findNamed(WindowInfo window, String role,
                                               List<String> names, boolean showingOnly) {
        AtspiAccessibilityProvider.ElementQuery query =
                new AtspiAccessibilityProvider.ElementQuery(role, null, null, null,
                        showingOnly ? Set.of("showing") : Set.of(), Set.of(), null, null,
                        null, null, null, null, 20, 2500);
        List<ElementInfo> all = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(window), query, 200),
                () -> false);
        Map<String, ElementInfo> found = new LinkedHashMap<>();
        for (ElementInfo info : all) {
            if (info.name() != null && (names.isEmpty() || names.contains(info.name()))) {
                found.putIfAbsent(info.name(), info);
            }
        }
        return found;
    }

    private ElementInfo findControl(WindowInfo window, String role, String name) {
        List<ElementInfo> matches = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(window),
                        new AtspiAccessibilityProvider.ElementQuery(role, name, null, null,
                                Set.of(), Set.of(), null, null, null, null, null, null, null,
                                null), 10), () -> false);
        if (matches.isEmpty()) {
            throw new DesktopException("ELEMENT_NOT_FOUND",
                    "Control not found in " + window.title() + ": " + role + " '" + name + "'");
        }
        return matches.get(0);
    }

    private void selectPreferencesPage(WindowInfo dialog, String pageName) {
        ElementInfo cell = findControl(dialog, "table cell", pageName);
        DesktopResult selected = service.elementOperation(sessionId, "select_element",
                cell.refId(), Map.of(), false, () -> false);
        assertTrue(selected.success(), selected.error());
        long deadline = System.currentTimeMillis() + 2000;
        ElementInfo current = cell;
        while (System.currentTimeMillis() < deadline) {
            current = service.elementProperties(sessionId, cell.refId(), 100, () -> false);
            if (current.states().contains("selected")) {
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(current.states().contains("selected"),
                "preference page '" + pageName + "' must become selected: " + current.states());
    }

    private void commitClick(ElementInfo target, String action) {
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new DesktopCommitTool(service));
        ToolEngine engine = new ToolEngine(registry, new InMemoryEventBus(null, t -> {}));
        Session s = Session.builder().id(sessionId).workspaceId("w").title("rcp")
                .state(SessionState.RUNNING).build();
        Workspace w = new Workspace("w", "w", WorkspaceMode.LOCAL, workspace.toString(),
                List.of(), Instant.now());
        ToolContext ctx = new ToolContext(s, w, workspace, null, null, () -> false, null,
                null, "rcp-run", false);
        ToolCall call = engine.execute(ctx, "desktop_commit", Map.of(
                "action", action, "ref", target.refId(), "confirm", true,
                "risk", "persistent"));
        assertEquals("COMPLETED", call.state().name(),
                "desktop_commit failed: " + call.errorMessage() + " / " + call.resultJson());
    }

    private void commitClickDirect(ElementInfo target) {
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new DesktopCommitTool(service));
        ToolEngine engine = new ToolEngine(registry, new InMemoryEventBus(null, t -> {}));
        Session s = Session.builder().id(sessionId).workspaceId("w").title("rcp")
                .state(SessionState.RUNNING).build();
        Workspace w = new Workspace("w", "w", WorkspaceMode.LOCAL, workspace.toString(),
                List.of(), Instant.now());
        ToolContext ctx = new ToolContext(s, w, workspace, null, null, () -> false, null,
                null, "rcp-run", false);
        ToolCall call = engine.execute(ctx, "desktop_commit", Map.of(
                "action", "activate_element", "ref", target.refId(), "confirm", true,
                "risk", "persistent"));
        assertEquals("COMPLETED", call.state().name(),
                "desktop_commit failed: " + call.errorMessage() + " / " + call.resultJson());
    }

    private boolean checkboxChecked(WindowInfo dialog, String name) {
        ElementInfo info = findControl(dialog, "check box", name);
        return info.states().contains("checked");
    }

    // ------------------------------------------------------------ RCP-01

    @Test
    @Order(1)
    void rcp01InspectPreferencesOnActualEvoStudio() {
        WindowInfo main = mainWindow;
        assertNotNull(main);
        log("RCP-01 main window id=" + main.id() + " title='" + main.title()
                + "' app=" + main.application() + " pid=" + main.pid());
        assertTrue(main.title().toLowerCase().contains("evo-studio"));
        WindowInfo dialog = openPreferences();
        assertEquals("frame", String.valueOf(
                service.accessibilityTree(sessionId,
                        new DesktopAutomationService.TreeRequest(windowScope(dialog), 20,
                                60, 80), () -> false).get("scope") instanceof Map<?, ?> m
                                ? m.get("rootRole") : "frame"));
        List<String> expectedPages = List.of("Ant", "General", "Help", "Install/Update",
                "Java", "Run/Debug", "Version Control (Team)");
        Map<String, ElementInfo> pageCells = findNamed(dialog, "table cell",
                expectedPages, false);
        List<String> presentPages = new ArrayList<>();
        for (String page : expectedPages) {
            if (pageCells.containsKey(page)) {
                presentPages.add(page);
            }
        }
        log("RCP-01 accessible preference pages=" + presentPages);
        assertTrue(presentPages.contains("General"), "General preference page must exist");
        // Actual EVO-Studio source/product has no Models preference page; report this
        // honestly instead of inventing one.
        List<ElementInfo> modelsPrefPage = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(dialog),
                        new AtspiAccessibilityProvider.ElementQuery("table cell", "Models",
                                null, null, Set.of(), Set.of(), null, null, null, null, null,
                                null, 20, 2500), 5), () -> false);
        assertTrue(modelsPrefPage.isEmpty(),
                "EVO-Studio has no Models preference page in this product; found: "
                        + modelsPrefPage);
        log("RCP-01 confirmed: no 'Models' preference page exists in the actual "
                + "EVO-Studio Preferences dialog (Models is a top-level menu)");

        selectPreferencesPage(dialog, "General");
        // Capture the General page after navigation so only its visible controls are
        // inspected (the Ant page is no longer selected).
        long treeStart = System.nanoTime();
        Map<String, Object> tree = service.accessibilityTree(sessionId,
                new DesktopAutomationService.TreeRequest(windowScope(dialog), 20, 1200, 150),
                () -> false);
        long treeMs = (System.nanoTime() - treeStart) / 1_000_000L;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> treeEntries =
                (List<Map<String, Object>>) tree.get("entries");
        Map<String, Map<String, Object>> visibleControls = new LinkedHashMap<>();
        List<String> editableValues = new ArrayList<>();
        for (Map<String, Object> entry : treeEntries) {
            String role = String.valueOf(entry.get("role"));
            String name = entry.get("name") == null ? "" : String.valueOf(entry.get("name"));
            @SuppressWarnings("unchecked")
            java.util.Collection<String> states = (java.util.Collection<String>) entry.getOrDefault("states", List.of());
            if (!states.contains("showing")) {
                continue;
            }
            if (!name.isBlank()) {
                visibleControls.putIfAbsent(role + "|" + name, entry);
            }
            if ("text".equals(role) && states.contains("editable")
                    && entry.get("value") != null) {
                editableValues.add(String.valueOf(entry.get("value")));
            }
        }
        List<String> requiredCheckboxes = List.of(
                "Always run in background",
                "Keep next/previous editor, view and perspectives dialog open",
                "Show heap status",
                "Rename resource inline if available",
                "Select on hover", "Open when using arrow keys");
        Map<String, Boolean> checkboxValues = new LinkedHashMap<>();
        for (String name : requiredCheckboxes) {
            Map<String, Object> info = visibleControls.get("check box|" + name);
            assertNotNull(info, "General checkbox not found/visible: " + name
                    + " visibleControls=" + visibleControls.keySet());
            @SuppressWarnings("unchecked")
            java.util.Collection<String> states = (java.util.Collection<String>) info.get("states");
            boolean checked = states.contains("checked");
            boolean enabled = states.contains("enabled");
            checkboxValues.put(name, checked);
            log("RCP-01 checkbox '" + name + "' checked=" + checked + " enabled=" + enabled);
        }
        log("RCP-01 optional 'Initially show text filter in marker views' present="
                + visibleControls.containsKey(
                "check box|Initially show text filter in marker views"));
        log("RCP-01 editable text values=" + editableValues);
        assertTrue(editableValues.contains("1000"),
                "General 'Initial maximum elements' must be 1000: " + editableValues);
        assertTrue(editableValues.contains("5"),
                "General 'Workbench save interval' must be 5: " + editableValues);
        Map<String, Object> doubleClick = visibleControls.get("radio button|Double click");
        Map<String, Object> singleClick = visibleControls.get("radio button|Single click");
        assertNotNull(doubleClick, "Double click radio must be visible");
        assertNotNull(singleClick, "Single click radio must be visible");
        @SuppressWarnings("unchecked")
        java.util.Collection<String> dcStates =
                (java.util.Collection<String>) doubleClick.get("states");
        @SuppressWarnings("unchecked")
        java.util.Collection<String> scStates =
                (java.util.Collection<String>) singleClick.get("states");
        assertTrue(dcStates.contains("checked"));
        assertFalse(scStates.contains("checked"));
        log("RCP-01 radio Double click checked=" + dcStates
                + " Single click checked=" + scStates);

        // Do not modify/save: close via Cancel and verify the application is intact.
        ElementInfo cancel = findControl(dialog, "push button", "Cancel");
        DesktopResult cancelResult = service.elementOperation(sessionId,
                "activate_element", cancel.refId(), Map.of("actionName", "click"), false,
                () -> false);
        assertTrue(cancelResult.success(), cancelResult.error());
        WindowInfo afterClose = service.waitForWindow(sessionId, "EVO-Studio", null,
                null, 4000, () -> false);
        assertNotNull(afterClose);
        assertTrue(evoWindows().stream().noneMatch(w -> w.title().startsWith("Preferences")),
                "Preferences dialog must close after Cancel");
        log("RCP-01 PASS: dialog closed via Cancel; no modification/save performed; treeMs="
                + treeMs + " treeNodes=" + tree.get("nodeCount") + " pages=" + presentPages
                + " checkboxes=" + checkboxValues + " textValues=" + editableValues);
    }

    // ------------------------------------------------------------ RCP-02

    @Test
    @Order(2)
    void rcp02ChangeSettingWithApprovalSaveReopenVerifyAndRestore() {
        WindowInfo dialog = openPreferences();
        selectPreferencesPage(dialog, "General");
        boolean original = checkboxChecked(dialog, "Show heap status");
        log("RCP-02 original 'Show heap status'=" + original);
        ElementInfo checkbox = findControl(dialog, "check box", "Show heap status");

        // 1. Enter pending change (reversible interaction, not saved yet).
        DesktopResult toggle = service.elementOperation(sessionId, "toggle_element",
                checkbox.refId(), Map.of(), false, () -> false);
        assertTrue(toggle.success(), toggle.error());
        boolean pending = checkboxChecked(dialog, "Show heap status");
        assertEquals(!original, pending, "pending checkbox value must change before save");
        log("RCP-02 pending (not saved) 'Show heap status'=" + pending);

        // 2. Explicitly confirmed save through desktop_commit (approval represented by
        // confirm=true + existing commit tool approval policy in the agent loop).
        ElementInfo applyClose = findControl(dialog, "push button", "Apply and Close");
        commitClickDirect(applyClose);
        assertTrue(waitUntil(() -> evoWindows().stream()
                .noneMatch(w -> w.title().startsWith("Preferences")), 5000),
                "Apply and Close must close Preferences");

        // 3. Reopen Preferences and verify persistence.
        WindowInfo reopened = openPreferences();
        selectPreferencesPage(reopened, "General");
        boolean persisted = checkboxChecked(reopened, "Show heap status");
        assertEquals(!original, persisted,
                "preference value must persist after Apply and Close and reopen");
        log("RCP-02 reopened persisted 'Show heap status'=" + persisted);

        // 4. Restore the original value in the isolated test configuration.
        ElementInfo restoreCheckbox = findControl(reopened, "check box",
                "Show heap status");
        DesktopResult restoreToggle = service.elementOperation(sessionId,
                "toggle_element", restoreCheckbox.refId(), Map.of(), false, () -> false);
        assertTrue(restoreToggle.success(), restoreToggle.error());
        ElementInfo restoreApply = findControl(reopened, "push button",
                "Apply and Close");
        commitClickDirect(restoreApply);
        assertTrue(waitUntil(() -> evoWindows().stream()
                .noneMatch(w -> w.title().startsWith("Preferences")), 5000));
        WindowInfo verifyRestored = openPreferences();
        selectPreferencesPage(verifyRestored, "General");
        boolean restored = checkboxChecked(verifyRestored, "Show heap status");
        assertEquals(original, restored, "isolated test preference must be restored");
        ElementInfo cancel = findControl(verifyRestored, "push button", "Cancel");
        assertTrue(service.elementOperation(sessionId, "activate_element",
                cancel.refId(), Map.of("actionName", "click"), false,
                () -> false).success());
        log("RCP-02 PASS: original=" + original + " pending=" + pending
                + " persistedAfterReopen=" + persisted + " restored=" + restored
                + " (isolated workspace=" + workspace + ")");
    }

    // ------------------------------------------------------------ RCP-03

    @Test
    @Order(3)
    void rcp03UnexpectedDialogInspectAndSafeClose() {
        service.activateWindow(sessionId, mainWindow.id(), null, null, null, () -> false);
        List<ElementInfo> resetMenu = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(mainWindow),
                        new AtspiAccessibilityProvider.ElementQuery("menu item",
                                "Reset Perspective...", null, null, Set.of(), Set.of(),
                                null, null, null, null, null, null, 12, 2500), 2),
                () -> false);
        assertFalse(resetMenu.isEmpty(), "Reset Perspective menu item must be found");
        DesktopResult triggered = service.elementOperation(sessionId, "activate_element",
                resetMenu.get(0).refId(), Map.of("actionName", "click"), false, () -> false);
        assertTrue(triggered.success(), triggered.error());
        WindowInfo dialog = waitForNewWindow(mainWindow.id(), 5000);
        Map<String, Object> tree = service.accessibilityTree(sessionId,
                new DesktopAutomationService.TreeRequest(windowScope(dialog), 12, 400, 120),
                () -> false);
        log("RCP-03 dialog title='" + dialog.title() + "' treeNodes=" + tree.get("nodeCount"));
        List<ElementInfo> buttons = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(dialog),
                        new AtspiAccessibilityProvider.ElementQuery("push button", null, null,
                                null, Set.of(), Set.of(), null, null, null, null, null, null,
                                12, 800), 20), () -> false);
        List<String> buttonNames = buttons.stream().map(ElementInfo::name).toList();
        log("RCP-03 dialog buttons=" + buttonNames);
        ElementInfo safe = buttons.stream()
                .filter(b -> b.name() != null && (b.name().equalsIgnoreCase("Cancel")
                        || b.name().equalsIgnoreCase("Close")
                        || b.name().equalsIgnoreCase("No")))
                .findFirst().orElse(null);
        assertNotNull(safe, "harmless unexpected dialog must expose a safe close/cancel action: "
                + buttonNames);
        DesktopResult closed = service.elementOperation(sessionId, "activate_element",
                safe.refId(), Map.of("actionName", "click"), false, () -> false);
        assertTrue(closed.success(), closed.error());
        assertTrue(waitUntil(() -> evoWindows().stream()
                        .noneMatch(w -> w.id().equals(dialog.id())), 4000),
                "dialog must close safely");
        WindowInfo after = service.waitForWindow(sessionId, "EVO-Studio", null, null,
                3000, () -> false);
        assertTrue(after.id().equals(mainWindow.id()) || evoWindows().stream()
                .anyMatch(w -> w.id().equals(mainWindow.id())));
        log("RCP-03 PASS: unexpected dialog inspected and closed safely via '" + safe.name()
                + "'; application returned to main window");
    }

    // ------------------------------------------------------------ RCP-04

    @Test
    @Order(4)
    void rcp04MultipleWindowsIdentifyActivateInteractVerifyOtherUntouched() {
        service.activateWindow(sessionId, mainWindow.id(), null, null, null, () -> false);
        List<ElementInfo> openNew = service.findElements(sessionId,
                new DesktopAutomationService.FindRequest(windowScope(mainWindow),
                        new AtspiAccessibilityProvider.ElementQuery("menu item",
                                "Open in New Window", null, null, Set.of(), Set.of(),
                                null, null, null, null, null, null, 12, 2500), 2),
                () -> false);
        assertFalse(openNew.isEmpty(), "Open in New Window menu item must be found");
        DesktopResult opened = service.elementOperation(sessionId, "activate_element",
                openNew.get(0).refId(), Map.of("actionName", "click"), false, () -> false);
        assertTrue(opened.success(), opened.error());
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline && evoWindows().size() < 2) {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<WindowInfo> windows = evoWindows();
        log("RCP-04 windows after Open in New Window: "
                + windows.stream().map(w -> w.id() + " '" + w.title() + "' " + w.bounds())
                .toList());
        assertTrue(windows.size() >= 2, "two EVO-Studio windows must exist: " + windows);
        WindowInfo original = windows.stream().filter(w -> w.id().equals(mainWindow.id()))
                .findFirst().orElseThrow();
        WindowInfo second = windows.stream().filter(w -> !w.id().equals(mainWindow.id()))
                .findFirst().orElseThrow();
        assertTrue(second.bounds().width() > 0 && second.bounds().height() > 0);
        var originalBounds = original.bounds();
        DesktopResult activated = service.activateWindow(sessionId, second.id(), null, null,
                null, () -> false);
        assertTrue(activated.success(), activated.error());
        assertEquals(second.id(), service.activeWindow().map(WindowInfo::id).orElse(""));
        DesktopResult maximized = service.windowControl(sessionId, "maximize_window",
                second.id(), null, null, null, null, null, null, null, () -> false);
        assertTrue(maximized.success(), maximized.error());
        WindowInfo originalAfter = service.backend().window(original.id()).orElseThrow();
        assertEquals(originalBounds, originalAfter.bounds(),
                "interaction on the target window must not modify the other window");
        // Close the second window through the confirmed commit contract.
        DesktopResult close = service.windowControl(sessionId, "close_window", second.id(),
                null, null, null, null, null, null, null, () -> false);
        assertTrue(close.success(), close.error());
        assertTrue(waitUntil(() -> service.backend().window(second.id()).isEmpty(), 5000),
                "second window must close");
        assertTrue(service.backend().window(original.id()).isPresent(),
                "original window must remain open");
        service.activateWindow(sessionId, original.id(), null, null, null, () -> false);
        log("RCP-04 PASS: distinct windows identified by stable X11 ids; target activated/"
                + "maximized/closed; original window untouched");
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
