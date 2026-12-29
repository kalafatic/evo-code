package eu.kalafatic.evocode.tests.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.osgi.framework.FrameworkUtil;

import eu.kalafatic.evocode.server.EvoCodeApi;

/**
 * Frontend delivery invariant: there is exactly ONE authoritative frontend source
 * (the {@code web/} tree of the server bundle), and every execution mode — PDE
 * workspace launch, packaged RCP product, headless and standalone web — resolves
 * the same resources from the bundle classpath. This test fails when the packaged
 * bundle is stale relative to the source tree or when the frontend build constant
 * drifts from the backend {@code EvoCodeApi.FRONTEND_VERSION}.
 */
class FrontendDeliveryTest {

    private static final List<String> FILES = List.of(
            "web/index.html", "web/js/api.js", "web/js/app.js", "web/js/chat.js",
            "web/js/markdown.js", "web/js/runtimes.js", "web/js/monitor.js",
            "web/js/sessions.js", "web/js/diff.js",
            "web/css/app.css", "web/settings.html", "web/css/settings.css",
            "web/help.html", "web/controlroom.html",
            "web/evo-ui/css/evo.css",
            "web/shared/shell.css", "web/shared/shell.js", "web/shared/shell-init.js",
            "web/shared/nav.js", "web/desktop.html", "web/js/desktop.js");

    private static final String BUILD = "web-20261223-r1";

    @Test
    void firstRowSelectorsAndProviderPopupAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("id=\"top-workspace\""), "index must expose a workspace selector");
        assertTrue(index.contains("id=\"top-runtime\""), "index must expose a runtime selector");
        assertTrue(index.contains("id=\"top-model\""), "index must expose a model selector");
        assertTrue(index.contains("id=\"btn-workspace-new\""),
                "index must expose workspace creation");
        assertTrue(index.contains("id=\"btn-workspace-open\""),
                "index must expose open-folder-as-workspace");
        assertTrue(index.contains("data-evo-code-page=\"settings\""),
                "index must navigate to the settings page");
        String settings = readBundle(bundle, "web/settings.html");
        assertTrue(settings.contains("data-evo-code-page=\"inference\""),
                "settings must link back to the inference page");
        assertTrue(settings.contains("shared/nav.js"),
                "settings must load the shared page navigation");
        String controlRoom = readBundle(bundle, "web/controlroom.html");
        assertTrue(controlRoom.contains("data-evo-code-page=\"inference\""),
                "control room must link back to the inference page");
        String navigation = readBundle(bundle, "web/shared/nav.js");
        assertTrue(navigation.contains("evoCodeSwitchPage"),
                "navigation must switch embedded editor pages");
        assertTrue(navigation.contains("evoCodePickFolder"),
                "navigation must expose the optional folder picker");
        assertTrue(navigation.contains("evoCodeSelectWorkspace"),
                "navigation must expose the workspace-selection bridge");
        String app = readBundle(bundle, "web/js/app.js");
        assertTrue(app.contains("provider-problem"), "app must support the provider-problem modal");
        assertTrue(app.contains("showProviderProblem"), "app must expose the provider popup");
        assertTrue(app.contains("getSelection"), "app must expose the shared selection store");
        String chat = readBundle(bundle, "web/js/chat.js");
        assertTrue(chat.contains("getSelection"), "chat must read the top-bar selection");
        assertFalse(chat.contains("chat-selectors"),
                "chat must not render a second runtime/model selection bar");
        assertFalse(chat.contains("selectionLabel"),
                "chat must not render a duplicate selection indicator");
        assertFalse(chat.contains("chat-header"),
                "chat must not render a redundant header row");
        assertTrue(chat.contains("chat-selection-menu"), "chat must offer a selection action menu");
        assertTrue(chat.contains("collectFiles"), "chat must collect files from drop/paste payloads");
        assertTrue(chat.contains("dataTransfer.items"), "drop must read item-based file payloads");
        assertTrue(chat.contains("clipboardData"), "paste must read clipboard contents");
        assertTrue(chat.contains("dragenter"), "drag/drop must be accepted across the chat view");
        assertTrue(chat.contains("namedFile"), "pasted screenshots must receive a usable filename");
        assertTrue(chat.contains("alternativeRuntime"),
                "inference failures must offer a working-runtime recovery action");
        assertTrue(app.contains("folder-browser"),
                "the workspace dialog must provide a server-side folder browser");
        assertTrue(app.contains("/api/v1/filesystem"),
                "the folder browser must use the server-side filesystem API");
        assertTrue(app.contains("set-workspace-root"),
                "workspaces without a root folder must be repairable");
        assertTrue(app.contains("switchRuntime"),
                "the top bar must support switching to an alternative runtime");
        assertTrue(app.contains("buildEditWorkspace"),
                "the workspace editor must be delivered");
        assertTrue(app.contains("buildRemoveWorkspace"),
                "the workspace removal confirmation must be delivered");
        String explorer = readBundle(bundle, "web/js/explorer.js");
        assertTrue(explorer.contains("Edit workspace"),
                "the workspace context menu must offer Edit");
        assertTrue(explorer.contains("Remove workspace"),
                "the workspace context menu must offer Remove");
        assertTrue(chat.contains("pendingComments"), "chat must support multiple pending comments");
        assertTrue(chat.contains("pendingQuotes"), "chat must support multiple pending quotes");
        assertTrue(chat.contains("/api/v1/attachments"), "chat must upload attachments");
        assertTrue(chat.contains("commentPayload"), "chat must serialize anchored comments");
        String css = readBundle(bundle, "web/css/app.css");
        assertTrue(css.contains(".chat-context-area"), "pending context must be bounded and styled");
        assertTrue(css.contains(".chat-selection-menu"), "selection menu must be styled");
        assertTrue(css.contains(".chat-comment-editor"), "anchored comment editor must be styled");
        assertTrue(css.contains("flex-wrap: wrap"), "the top bar must wrap instead of overlapping");
        assertFalse(css.contains("#topbar { flex-wrap: nowrap"),
                "the top bar must never force a single clipped row");
        assertTrue(css.contains("@media (max-width: 1360px)"),
                "the top bar must degrade controls on narrower widths");
    }

    @Test
    void workspaceRepositorySetupAndMultiChatTabsAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("id=\"btn-repository-add\""),
                "index must expose adding a repository to the active workspace");
        String app = readBundle(bundle, "web/js/app.js");
        assertTrue(app.contains("add-repository"),
                "app must deliver the add-repository modal");
        assertTrue(app.contains("openAddRepositoryModal"),
                "app must expose repository setup to chats and explorers");
        assertTrue(app.contains("browseAndAddRepository"),
                "repository combo must support browse-and-add flow");
        assertTrue(app.contains("tab-new"),
                "tab bar must expose a new chat tab button");
        assertTrue(app.contains("onWorkspaceContext"),
                "app must share workspace/repository setup changes with chat tabs");
        assertTrue(app.contains("getWorkspaceContext"),
                "app must expose the active workspace/repository snapshot");
        assertTrue(app.contains("keepAlive"),
                "chat tabs must preserve their live DOM/state when switching tabs");
        assertTrue(app.contains("setTabTitle"),
                "chat tabs must update their title without re-rendering");
        String chat = readBundle(bundle, "web/js/chat.js");
        assertTrue(chat.contains("chat-session-setup"),
                "chat must include an explicit workspace/repository session setup bar");
        assertTrue(chat.contains("__add_repository__"),
                "chat setup must offer adding a repository when none exists");
        assertTrue(chat.contains("browseAndAddRepository"),
                "chat repository combo must browse for a repository folder");
        assertTrue(chat.contains("openAddRepositoryModal"),
                "chat setup must open the repository setup dialog");
        assertTrue(chat.contains("openChat"),
                "New chat must open a new chat tab instead of resetting the current chat");
        assertTrue(chat.contains("workspaceId") && chat.contains("repositoryId"),
                "chat must send the selected workspace/repository context");
        String css = readBundle(bundle, "web/css/app.css");
        assertTrue(css.contains(".chat-session-setup"),
                "the chat session setup bar must be styled");
        String explorer = readBundle(bundle, "web/js/explorer.js");
        assertTrue(explorer.contains("Add repository"),
                "the workspace explorer must expose repository setup");
    }

    @Test
    void multiSelectionAndBulkContextActionsAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String app = readBundle(bundle, "web/js/app.js");
        assertTrue(app.contains("createMultiSelection"),
                "app must expose a shared multi-selection controller");
        assertTrue(app.contains("data-select-key"),
                "multi-selection must use stable row data keys");
        assertTrue(app.contains("event.ctrlKey") && app.contains("event.shiftKey"),
                "multi-selection must support Ctrl/Cmd-toggle and Shift-range");
        assertTrue(app.contains("buildRemoveRepository"),
                "repository removal confirmation must be delivered");
        assertTrue(app.contains("remove-repository"),
                "app must support the remove-repository modal");
        assertTrue(app.contains("Array.isArray(payload.workspaces)")
                        && app.contains("state.workspaces = (state.workspaces || []).filter"),
                "workspace removal must support and update multiple workspaces");
        String explorer = readBundle(bundle, "web/js/explorer.js");
        assertTrue(explorer.contains("Remove repository"),
                "repository context menu must offer Remove repository");
        assertTrue(explorer.contains("Remove ' + count + (count === 1 ? ' workspace'"),
                "workspace context menu must offer bulk remove for multiple workspaces");
        assertTrue(explorer.contains("selectedEntries(keys)")
                        && explorer.contains("sel.context(event, key)"),
                "explorer must preserve multi-selection for right-click actions");
        assertTrue(explorer.contains("fileIndex") && explorer.contains("Copy path"),
                "file trees must support multi-select copy path actions");
        String sessions = readBundle(bundle, "web/js/sessions.js");
        assertTrue(sessions.contains("deleteSessions")
                        && sessions.contains("Delete ' + selected.length + ' sessions"),
                "session/task lists must support bulk delete of selected items");
        assertTrue(sessions.contains("createMultiSelection")
                        && sessions.contains("selection.context"),
                "session/task list must preserve multi-selection on right-click");
        String runtimes = readBundle(bundle, "web/js/runtimes.js");
        assertTrue(runtimes.contains("removeRuntimes")
                        && runtimes.contains("setRuntimesEnabled"),
                "runtime list must support bulk remove and enable/disable");
        assertTrue(runtimes.contains("runtimeSelection.context"),
                "runtime list must preserve multi-selection on right-click");
        String models = readBundle(bundle, "web/js/models.js");
        assertTrue(models.contains("removeModels")
                        && models.contains("Remove ' + selected.length + ' models"),
                "installed model list must support bulk remove of selected models");
        String css = readBundle(bundle, "web/css/app.css");
        assertTrue(css.contains(".list-item.selected"),
                "selected list rows must be visibly styled");
    }

    @Test
    void engineeringTaskOrchestrationUiIsDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("data-view=\"eto\""),
                "navigator must expose the Engineering Task Orchestration view");
        assertTrue(index.contains("js/eto.js"), "index must load the ETO workbench script");
        String eto = readBundle(bundle, "web/js/eto.js");
        assertTrue(eto.contains("Engineering Task Orchestration"), "ETO view title must be present");
        assertTrue(eto.contains("/api/v1/eto/workflows"), "ETO view must use the shared ETO API");
        assertTrue(eto.contains("Clarification required"), "ETO UI must expose clarification controls");
        assertTrue(eto.contains("Resource leases"), "ETO UI must expose resource allocations");
        assertTrue(eto.contains("Acceptance criteria"), "ETO UI must expose acceptance evidence");
        assertTrue(eto.contains("Delivery report"), "ETO UI must expose the final evidence report");
        String app = readBundle(bundle, "web/js/app.js");
        assertTrue(app.contains("EvoCodeEto.render"), "navigation must render the ETO view");
    }

    @Test
    void canonicalDesignSystemAndWorkbenchShellAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("href=\"evo-ui/css/evo.css\""),
                "index must load the canonical EVO stylesheet");
        assertTrue(index.indexOf("evo-ui/css/evo.css") < index.indexOf("css/app.css"),
                "the canonical stylesheet must load before product styles");
        assertTrue(index.contains("topbar-row-1") && index.contains("topbar-row-2"),
                "the workbench header must have two rows");
        assertTrue(index.contains("id=\"top-repository\""),
                "the header must expose the active repository selector");
        assertTrue(index.contains("id=\"top-session\""),
                "the header must expose the active session summary");
        assertTrue(index.contains("id=\"left-search\""),
                "the navigator must offer a filter field");
        assertTrue(index.contains("class=\"inspector-tab") || index.contains("class=\"inspector-tab active\""),
                "the right inspector must be tabbed");
        assertTrue(index.contains("data-rtab=\"context\"")
                && index.contains("data-rtab=\"session\"")
                && index.contains("data-rtab=\"diagnostics\""),
                "the inspector must expose context, session and diagnostics tabs");
        assertTrue(index.contains("id=\"right-content\""),
                "the context inspector content host must remain");
        assertTrue(index.contains("id=\"btn-density\""),
                "the header must expose the density control");
        assertTrue(index.contains("id=\"btn-toggle-left\"")
                && index.contains("id=\"btn-toggle-right\"")
                && index.contains("id=\"btn-toggle-bottom\"")
                && index.contains("id=\"btn-restore-layout\""),
                "the shell must expose independent panel visibility and restore controls");
        assertTrue(index.contains("id=\"btn-bottom-minimize\"")
                && index.contains("id=\"btn-bottom-maximize\""),
                "the bottom dock must expose minimize and maximize controls");
        assertFalse(index.contains("💬") || index.contains("📂") || index.contains("🧑")
                || index.contains("◈") || index.contains("＋"),
                "the workbench shell must use iconography rather than emoji");

        String evo = readBundle(bundle, "web/evo-ui/css/evo.css");
        assertTrue(evo.contains("--bg: #f4f6f9"),
                "the canonical design system must be light-first");
        assertTrue(evo.contains("[data-theme=\"dark\"]"),
                "the canonical design system must provide the dark theme");
        assertTrue(evo.contains("data-density=\"compact\"")
                && evo.contains("data-density=\"comfortable\""),
                "the canonical design system must provide density modes");
        assertTrue(evo.contains(".evo-icon"),
                "the canonical design system must provide the shared icon class");
        assertTrue(evo.contains(".data-table") && evo.contains(".table-toolbar")
                && evo.contains(".app-header"),
                "the canonical design system must keep the shared ENR reference components");
        assertTrue(evo.contains("--evo-ctl-h"),
                "the canonical design system must expose the family control metric aliases");

        String appCss = readBundle(bundle, "web/css/app.css");
        assertFalse(appCss.contains("--bg: #12161f"),
                "product CSS must not redefine canonical palette tokens");
        assertFalse(appCss.contains("border-radius: 0 !important"),
                "product CSS must not suppress the canonical radius system");
        assertTrue(appCss.contains(".topbar-row")
                && appCss.contains(".inspector-tab")
                && appCss.contains(".bottom-minimized"),
                "product CSS must implement the two-row/tabbed workbench shell");
        assertTrue(appCss.contains("[data-density")
                || readBundle(bundle, "web/evo-ui/css/evo.css").contains("--panel-head-h"),
                "density tokens must drive workbench metrics");

        String shellCss = readBundle(bundle, "web/shared/shell.css");
        assertFalse(shellCss.contains("--evo-bg: #10141c"),
                "the shell layer must not define a second palette");
        assertTrue(shellCss.contains("var(--evo-panel)"),
                "the shell layer must consume canonical EVO tokens");

        for (String page : List.of("web/settings.html", "web/controlroom.html")) {
            String html = readBundle(bundle, page);
            assertTrue(html.contains("href=\"evo-ui/css/evo.css\""),
                    page + " must consume the canonical stylesheet");
            if (html.contains("<style>")) {
                assertTrue(html.indexOf("evo-ui/css/evo.css") < html.indexOf("<style>"),
                        page + " must load the canonical stylesheet before page styles");
            }
        }
        String help = readBundle(bundle, "web/help.html");
        assertTrue(help.contains("href=\"evo-ui/css/evo.css\""),
                "help must consume the canonical stylesheet");

        String shellInit = readBundle(bundle, "web/shared/shell-init.js");
        assertTrue(shellInit.contains("evo-code.bottom.state")
                && shellInit.contains("bottom-minimized")
                && shellInit.contains("bottom-maximized"),
                "the shell must persist and apply bottom dock states");
        assertTrue(shellInit.contains("restoreLayout"),
                "the shell must implement restore-default layout");
    }

    @Test
    void desktopAutomationViewAndApiAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("href=\"desktop.html\""),
                "navigation must expose the Desktop Automation view");
        String html = readBundle(bundle, "web/desktop.html");
        assertTrue(html.contains("EVO-Code Desktop Automation"));
        assertTrue(html.contains("js/desktop.js"), "desktop page must load its script");
        assertTrue(html.contains("da-windows") && html.contains("da-shot")
                        && html.contains("da-tree") && html.contains("da-session"),
                "desktop page must expose status, windows, screenshot, accessibility tree "
                        + "and last-operation panels");
        String js = readBundle(bundle, "web/js/desktop.js");
        assertTrue(js.contains("/api/v1/desktop/status"));
        assertTrue(js.contains("/api/v1/desktop/screenshot"));
        assertTrue(js.contains("/api/v1/desktop/tree"));
        assertTrue(js.contains("visual_capture"), "visual capture strategy must be surfaced");
        assertTrue(js.contains("lastStrategy") && js.contains("lastVerification")
                        && js.contains("lastError"),
                "WYSIWYG view must surface last action strategy, verification and errors");
        assertTrue(js.contains("evo-code.chat.session.v1") && js.contains("parsed.sessionId"),
                "Desktop view must read the active session from the existing chat-session "
                        + "record instead of inventing a separate session selection key");
    }

    @Test
    void inputOutputPanelsExposeResizeSashAndCompactControls() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");

        String chat = readBundle(bundle, "web/js/chat.js");
        assertTrue(chat.contains("chat-input-dock"),
                "chat output and input panels must be distinct docked surfaces");
        assertTrue(chat.contains("EVOShell.split"),
                "chat input panel must be resizable through the shared sash");
        assertTrue(chat.contains("evo-code.composer.height"),
                "chat composer height must be persisted");
        assertTrue(chat.contains("composer-tool"),
                "composer controls must use the compact tool styling");
        assertFalse(chat.contains("chat-header"),
                "chat must not reintroduce a redundant header row");

        String css = readBundle(bundle, "web/css/app.css");
        assertTrue(css.contains(".chat-input-dock"),
                "compact input panel styling must be delivered");
        assertTrue(css.contains(".chat-input-dock .evo-composer-box"),
                "composer box must be unified inside the bordered input panel");
        assertTrue(css.contains(".chat-view .chat-copy"),
                "output message controls must be styled");
        assertTrue(css.contains(".chat-view > .evo-splitter--vertical"),
                "output/input resize sash must be styled");

        String shellJs = readBundle(bundle, "web/shared/shell.js");
        assertTrue(shellJs.contains("aria-orientation")
                && shellJs.contains("keydown"),
                "resize sashes must expose accessible separator semantics and keyboard resizing");
        String shellCss = readBundle(bundle, "web/shared/shell.css");
        assertTrue(shellCss.contains(".evo-splitter--vertical::before"),
                "shared resize sashes must render a visible grip");
    }

    private static String readBundle(org.osgi.framework.Bundle bundle, String file)
            throws Exception {
        try (InputStream in = bundle.getEntry(file).openStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Path sourceRoot() {
        Path module = Path.of("").toAbsolutePath();
        for (Path candidate : List.of(
                module.resolve("../../plugins/eu.kalafatic.evocode.server"),
                module.resolve("../../../plugins/eu.kalafatic.evocode.server"),
                module.resolve("../../../../plugins/eu.kalafatic.evocode.server"))) {
            if (Files.isDirectory(candidate.resolve("web"))) {
                return candidate;
            }
        }
        return null;
    }

    @Test
    void bundledWebAssetsMatchTheSourceTree() throws Exception {
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        Path source = sourceRoot();
        for (String file : FILES) {
            InputStream stream = null;
            try {
                stream = bundle.getEntry(file).openStream();
                assertNotNull(stream, "bundle must contain " + file);
                String bundled = new String(stream.readAllBytes(),
                        StandardCharsets.UTF_8);
                if (source != null) {
                    String fromSource = Files.readString(source.resolve(file));
                    assertEquals(fromSource, bundled,
                            "stale frontend packaging detected for " + file
                                    + " — the server bundle must be rebuilt");
                }
            } finally {
                if (stream != null) {
                    stream.close();
                }
            }
        }
    }

    @Test
    void frontendBuildConstantIsConsistentEverywhere() throws Exception {
        assertEquals(BUILD, EvoCodeApi.FRONTEND_VERSION,
                "backend FRONTEND_VERSION must match the frontend build");
        var bundle = FrameworkUtil.getBundle(EvoCodeApi.class);
        assertNotNull(bundle);
        String api;
        try (InputStream in = bundle.getEntry("web/js/api.js").openStream()) {
            api = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(api.contains("EVO_CODE_FRONTEND_BUILD = '" + BUILD + "'"),
                "api.js must declare EVO_CODE_FRONTEND_BUILD = " + BUILD);
        String index;
        try (InputStream in = bundle.getEntry("web/index.html").openStream()) {
            index = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(index.contains("frontend-build"),
                "index.html must render the frontend build badge");
    }

    /**
     * Proves the PDE-layout guarantee: a directory-installed bundle (how Eclipse
     * installs workspace bundles in Run/Debug) exposes the SAME logical
     * {@code web/…} paths through the same OSGi entry API the server uses in
     * packaged products — no flattened structure, no output-folder dependency.
     */
    @Test
    void directoryBundleExposesTheSameLogicalWebPaths() throws Exception {
        org.osgi.framework.BundleContext context = FrameworkUtil.getBundle(
                FrontendDeliveryTest.class).getBundleContext();
        assertNotNull(context, "test runtime must provide a bundle context");
        Path dir = Files.createTempDirectory("web-bundle-");
        try {
            Files.createDirectories(dir.resolve("META-INF"));
            Files.createDirectories(dir.resolve("web/css"));
            Files.writeString(dir.resolve("META-INF/MANIFEST.MF"), """
                    Manifest-Version: 1.0
                    Bundle-ManifestVersion: 2
                    Bundle-SymbolicName: frontend.delivery.probe
                    Bundle-Version: 1.0.0

                    """);
            Files.writeString(dir.resolve("web/index.html"), "<html>probe</html>");
            Files.writeString(dir.resolve("web/css/style.css"), "body{}");
            org.osgi.framework.Bundle probe = context.installBundle(
                    dir.toUri().toString());
            try {
                probe.start();
                assertEquals("<html>probe</html>",
                        new String(probe.getEntry("web/index.html").openStream()
                                .readAllBytes(), StandardCharsets.UTF_8));
                assertEquals("body{}",
                        new String(probe.getEntry("web/css/style.css").openStream()
                                .readAllBytes(), StandardCharsets.UTF_8));
                assertTrue(probe.getEntry("index.html") == null,
                        "the web/ prefix must be preserved in the logical path");
            } finally {
                probe.uninstall();
            }
        } finally {
            Files.deleteIfExists(dir.resolve("web/css/style.css"));
            Files.deleteIfExists(dir.resolve("web/index.html"));
            Files.deleteIfExists(dir.resolve("META-INF/MANIFEST.MF"));
            Files.deleteIfExists(dir.resolve("web/css"));
            Files.deleteIfExists(dir.resolve("web"));
            Files.deleteIfExists(dir.resolve("META-INF"));
            Files.deleteIfExists(dir);
        }
    }
}
