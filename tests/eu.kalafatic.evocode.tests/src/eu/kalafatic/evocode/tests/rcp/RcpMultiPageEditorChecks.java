package eu.kalafatic.evocode.tests.rcp;

import eu.kalafatic.evocode.ui.editors.EvoCodeMultiPageEditor;
import eu.kalafatic.evocode.ui.editors.EvoCodeMultiPageEditorInput;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchWindow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared assertions for the automatically-opened harness editor (used by the single
 * workbench runtime smoke test — the workbench can only be created once per OSGi
 * process, so these checks must not live in a second {@code @Test} method).
 */
final class RcpMultiPageEditorChecks {

    private RcpMultiPageEditorChecks() {
    }

    /**
     * The startup flow (WorkbenchAdvisor.postStartup) must have opened the main
     * editor automatically. Verifies: editor present without manual opening, both
     * pages, the initial page, the SWT Browser loading the real web application,
     * and single-instance semantics (reopening returns the same part).
     */
    static EvoCodeMultiPageEditor waitForAutoOpenAndAssert(IWorkbench workbench,
                                                         IWorkbenchWindow window)
            throws Exception {
        // 1. The editor must be present WITHOUT an explicit openEditor call.
        long deadline = System.currentTimeMillis() + 30000;
        EvoCodeMultiPageEditor editor = null;
        while (System.currentTimeMillis() < deadline) {
            final EvoCodeMultiPageEditor[] found = {null};
            workbench.getDisplay().syncExec(() -> {
                var part = window.getActivePage().findEditor(
                        new EvoCodeMultiPageEditorInput());
                if (part instanceof EvoCodeMultiPageEditor multi) {
                    found[0] = multi;
                }
            });
            editor = found[0];
            if (editor != null) {
                break;
            }
            Thread.sleep(200);
        }
        assertNotNull(editor, "the main harness editor must open automatically "
                + "at startup (postStartup) — no manual openEditor call");

        // 2. Pages: Web (initial), Settings, Control Room.
        final EvoCodeMultiPageEditor finalEditor = editor;
        workbench.getDisplay().syncExec(() -> {
            assertEquals(3, finalEditor.pageCount(), "Web + Settings + Control Room pages");
            assertEquals("Web", finalEditor.pageTitle(0), "initial page must be Web");
            assertEquals("Settings", finalEditor.pageTitle(1));
            assertEquals("Control Room", finalEditor.pageTitle(2));
        });

        // 3. The SWT Browser must load the actual web application (readiness wait).
        long webDeadline = System.currentTimeMillis() + 60000;
        while (!finalEditor.isWebLoaded() && System.currentTimeMillis() < webDeadline) {
            Thread.sleep(500);
        }
        if (!finalEditor.isWebLoaded()) {
            // The readiness window may have expired before the server came up:
            // manual reload is part of the contract and must recover.
            workbench.getDisplay().syncExec(finalEditor::reloadWeb);
            webDeadline = System.currentTimeMillis() + 60000;
            while (!finalEditor.isWebLoaded()
                    && System.currentTimeMillis() < webDeadline) {
                Thread.sleep(500);
            }
        }
        assertTrue(finalEditor.isWebLoaded(),
                "the SWT Browser must load the EVO-Code web application — browser "
                        + "created: " + finalEditor.isWebBrowserCreated()
                        + ", status: " + finalEditor.webStatusText()
                        + ", last endpoint: " + finalEditor.lastEndpoint());
        String webUrl = finalEditor.webUrl();
        assertNotNull(webUrl, "resolved web URL must be recorded");
        assertTrue(webUrl.startsWith("http://127.0.0.1:"),
                "web application URL must target the embedded server: " + webUrl);
        assertTrue(webUrl.endsWith("/"), "web application URL must be the root: "
                + webUrl);
        long readyDeadline = System.currentTimeMillis() + 30000;
        while (!finalEditor.isWebReady()
                && System.currentTimeMillis() < readyDeadline) {
            Thread.sleep(200);
        }
        assertTrue(finalEditor.isWebReady(),
                "the web application document must finish loading before the "
                        + "embedded navigation is probed");

        // 3a. SWT rendering path: the real embedded WebKit browser must load the
        // canonical EVO stylesheet and render the two-row workbench shell with
        // applied theme colours (not an unstyled/blank document).
        final String[] styleProbe = {""};
        long shellDeadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < shellDeadline) {
            workbench.getDisplay().syncExec(() -> {
                Object probe = finalEditor.evaluateInWebPage(
                        "return (document.querySelector('link[href*=\"evo-ui/css/evo.css\"]')"
                                + " ? 'css' : 'missing') + '|'"
                                + " + document.querySelectorAll('.topbar-row').length + '|'"
                                + " + getComputedStyle(document.body).backgroundColor;");
                styleProbe[0] = String.valueOf(probe);
            });
            if (styleProbe[0].startsWith("css|2|")
                    && !styleProbe[0].endsWith("rgba(0, 0, 0, 0)")) {
                break;
            }
            Thread.sleep(200);
        }
        assertTrue(styleProbe[0].startsWith("css|2|"),
                "the SWT Browser must load the canonical EVO stylesheet and the two-row "
                        + "workbench shell — probe: " + styleProbe[0]);
        assertTrue(!styleProbe[0].endsWith("rgba(0, 0, 0, 0)"),
                "the SWT Browser must apply the canonical theme styles — probe: "
                        + styleProbe[0]);

        // 3b. In-page navigation bridge: the shared navigation must switch the
        // editor page (settings ⇄ inference) without reloading the Web tab, and
        // the optional folder picker must be exposed to the embedded page.
        // evaluate() runs synchronously, so it only probes values here; actual
        // bridge calls are dispatched with execute() below.
        String switchType = "undefined";
        String pickType = "undefined";
        String selectType = "undefined";
        long bridgeDeadline = System.currentTimeMillis() + 15000;
        while (!("function".equals(switchType) && "function".equals(pickType)
                && "function".equals(selectType))
                && System.currentTimeMillis() < bridgeDeadline) {
            final String[] probe = {null, null, null};
            workbench.getDisplay().syncExec(() -> {
                probe[0] = String.valueOf(finalEditor.evaluateInWebPage(
                        "return typeof evoCodeSwitchPage;"));
                probe[1] = String.valueOf(finalEditor.evaluateInWebPage(
                        "return typeof evoCodePickFolder;"));
                probe[2] = String.valueOf(finalEditor.evaluateInWebPage(
                        "return typeof evoCodeSelectWorkspace;"));
            });
            switchType = probe[0];
            pickType = probe[1];
            selectType = probe[2];
            if (!("function".equals(switchType) && "function".equals(pickType)
                    && "function".equals(selectType))) {
                Thread.sleep(200);
            }
        }
        assertEquals("function", switchType,
                "the embedded page must expose the page-switch bridge");
        assertEquals("function", pickType,
                "the embedded page must expose the folder bridge");
        assertEquals("function", selectType,
                "the embedded page must expose the workspace-selection bridge");

        workbench.getDisplay().syncExec(() ->
                finalEditor.executeInWebPage("evoCodeSwitchPage('settings')"));
        long navDeadline = System.currentTimeMillis() + 15000;
        while (activePage(workbench, finalEditor) != 1
                && System.currentTimeMillis() < navDeadline) {
            Thread.sleep(100);
        }
        assertEquals(1, activePage(workbench, finalEditor),
                "the in-page navigation bridge must switch to Settings");
        workbench.getDisplay().syncExec(() ->
                finalEditor.executeInWebPage("evoCodeSwitchPage('inference')"));
        navDeadline = System.currentTimeMillis() + 15000;
        while (activePage(workbench, finalEditor) != 0
                && System.currentTimeMillis() < navDeadline) {
            Thread.sleep(100);
        }
        assertEquals(0, activePage(workbench, finalEditor),
                "the in-page navigation bridge must return to Inference");

        // 4. Single instance: reopening with the same stable input returns the
        //    same part — no duplicate editors.
        final EvoCodeMultiPageEditor[] reopened = {null};
        workbench.getDisplay().syncExec(() -> {
            try {
                reopened[0] = (EvoCodeMultiPageEditor) window.getActivePage()
                        .openEditor(new EvoCodeMultiPageEditorInput(),
                                EvoCodeMultiPageEditor.EDITOR_ID);
            } catch (org.eclipse.ui.PartInitException e) {
                throw new RuntimeException(e);
            }
        });
        assertSame(finalEditor, reopened[0],
                "reopening the editor input must reuse the single editor instance");

        // 5. The Settings tab must load its configuration from the backend.
        workbench.getDisplay().syncExec(() -> finalEditor.showPage(1));
        long settingsDeadline = System.currentTimeMillis() + 30000;
        while (!finalEditor.isSettingsReady()
                && System.currentTimeMillis() < settingsDeadline) {
            Thread.sleep(300);
        }
        assertTrue(finalEditor.isSettingsReady(),
                "the Settings tab must load all settings from the backend — "
                        + "diag: " + finalEditor.settingsDiagnostics());
        workbench.getDisplay().syncExec(() -> finalEditor.showPage(0));

        // 6. Reset Perspective must restore the layout panels and the main editor
        //    with its pages.
        workbench.getDisplay().syncExec(() -> window.getActivePage().resetPerspective());
        EvoCodeMultiPageEditor restored = null;
        long resetDeadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < resetDeadline) {
            final EvoCodeMultiPageEditor[] found = {null};
            workbench.getDisplay().syncExec(() -> {
                var part = window.getActivePage().findEditor(
                        new EvoCodeMultiPageEditorInput());
                if (part instanceof EvoCodeMultiPageEditor multi) {
                    found[0] = multi;
                }
            });
            restored = found[0];
            if (restored != null) {
                break;
            }
            Thread.sleep(300);
        }
        assertNotNull(restored,
                "the main editor must be present after Reset Perspective");
        final EvoCodeMultiPageEditor finalRestored = restored;
        workbench.getDisplay().syncExec(() -> {
            assertEquals(3, finalRestored.pageCount(),
                    "Web + Settings + Control Room pages after reset");
        });
        long restoredWebDeadline = System.currentTimeMillis() + 30000;
        while (!finalRestored.isWebLoaded()
                && System.currentTimeMillis() < restoredWebDeadline) {
            Thread.sleep(300);
        }
        assertTrue(finalRestored.isWebLoaded(),
                "the Web tab must be loaded after Reset Perspective");
        return finalEditor;
    }

    /** Reads the active editor page on the workbench thread. */
    private static int activePage(IWorkbench workbench, EvoCodeMultiPageEditor editor) {
        final int[] index = {-1};
        workbench.getDisplay().syncExec(() -> index[0] = editor.activePageIndex());
        return index[0];
    }
}
