package eu.kalafatic.dcode.tests.server;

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

import eu.kalafatic.dcode.server.DCodeApi;

/**
 * Frontend delivery invariant: there is exactly ONE authoritative frontend source
 * (the {@code web/} tree of the server bundle), and every execution mode — PDE
 * workspace launch, packaged RCP product, headless and standalone web — resolves
 * the same resources from the bundle classpath. This test fails when the packaged
 * bundle is stale relative to the source tree or when the frontend build constant
 * drifts from the backend {@code DCodeApi.FRONTEND_VERSION}.
 */
class FrontendDeliveryTest {

    private static final List<String> FILES = List.of(
            "web/index.html", "web/js/api.js", "web/js/app.js", "web/js/chat.js",
            "web/js/markdown.js", "web/js/runtimes.js", "web/js/monitor.js",
            "web/js/sessions.js", "web/js/diff.js",
            "web/css/app.css", "web/settings.html", "web/css/settings.css",
            "web/help.html", "web/controlroom.html",
            "web/shared/shell.css", "web/shared/shell.js", "web/shared/shell-init.js",
            "web/shared/nav.js");

    private static final String BUILD = "web-20261209-r1";

    @Test
    void firstRowSelectorsAndProviderPopupAreDelivered() throws Exception {
        var bundle = FrameworkUtil.getBundle(DCodeApi.class);
        assertNotNull(bundle, "server bundle must be resolvable in the test runtime");
        String index = readBundle(bundle, "web/index.html");
        assertTrue(index.contains("id=\"top-workspace\""), "index must expose a workspace selector");
        assertTrue(index.contains("id=\"top-runtime\""), "index must expose a runtime selector");
        assertTrue(index.contains("id=\"top-model\""), "index must expose a model selector");
        assertTrue(index.contains("id=\"btn-workspace-new\""),
                "index must expose workspace creation");
        assertTrue(index.contains("id=\"btn-workspace-open\""),
                "index must expose open-folder-as-workspace");
        assertTrue(index.contains("data-dcode-page=\"settings\""),
                "index must navigate to the settings page");
        String settings = readBundle(bundle, "web/settings.html");
        assertTrue(settings.contains("data-dcode-page=\"inference\""),
                "settings must link back to the inference page");
        assertTrue(settings.contains("shared/nav.js"),
                "settings must load the shared page navigation");
        String controlRoom = readBundle(bundle, "web/controlroom.html");
        assertTrue(controlRoom.contains("data-dcode-page=\"inference\""),
                "control room must link back to the inference page");
        String navigation = readBundle(bundle, "web/shared/nav.js");
        assertTrue(navigation.contains("dcodeSwitchPage"),
                "navigation must switch embedded editor pages");
        assertTrue(navigation.contains("dcodePickFolder"),
                "navigation must expose the optional folder picker");
        assertTrue(navigation.contains("dcodeSelectWorkspace"),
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

    private static String readBundle(org.osgi.framework.Bundle bundle, String file)
            throws Exception {
        try (InputStream in = bundle.getEntry(file).openStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Path sourceRoot() {
        Path module = Path.of("").toAbsolutePath();
        for (Path candidate : List.of(
                module.resolve("../../plugins/eu.kalafatic.dcode.server"),
                module.resolve("../../../plugins/eu.kalafatic.dcode.server"),
                module.resolve("../../../../plugins/eu.kalafatic.dcode.server"))) {
            if (Files.isDirectory(candidate.resolve("web"))) {
                return candidate;
            }
        }
        return null;
    }

    @Test
    void bundledWebAssetsMatchTheSourceTree() throws Exception {
        var bundle = FrameworkUtil.getBundle(DCodeApi.class);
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
        assertEquals(BUILD, DCodeApi.FRONTEND_VERSION,
                "backend FRONTEND_VERSION must match the frontend build");
        var bundle = FrameworkUtil.getBundle(DCodeApi.class);
        assertNotNull(bundle);
        String api;
        try (InputStream in = bundle.getEntry("web/js/api.js").openStream()) {
            api = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(api.contains("DCODE_FRONTEND_BUILD = '" + BUILD + "'"),
                "api.js must declare DCODE_FRONTEND_BUILD = " + BUILD);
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
