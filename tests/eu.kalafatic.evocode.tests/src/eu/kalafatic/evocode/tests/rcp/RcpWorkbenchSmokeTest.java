package eu.kalafatic.evocode.tests.rcp;

import eu.kalafatic.evocode.ui.EvoCodeWorkbenchAdvisor;
import eu.kalafatic.evocode.ui.RuntimeConnection;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.PlatformUI;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP5.10 RCP runtime test: the real EVO-Code workbench (SWT + Eclipse Workbench + the
 * EVO-Code perspective and views) starts against the assembled platform. Requires a
 * display (DISPLAY=:1 on the build machine); skipped cleanly when headless.
 */
class RcpWorkbenchSmokeTest {

    @Test
    void workbenchStartsWithEvoCodePerspective() throws Exception {
        Assumptions.assumeTrue(System.getenv("DISPLAY") != null
                || !java.awt.GraphicsEnvironment.isHeadless(),
                "no display available; workbench smoke test skipped");

        CountDownLatch started = new CountDownLatch(1);
        final int[] returnCode = {-1};
        final Throwable[] startupFailure = {null};
        Thread workbenchThread = new Thread(() -> {
            Display display = PlatformUI.createDisplay();
            try {
                returnCode[0] = PlatformUI.createAndRunWorkbench(display,
                        new EvoCodeWorkbenchAdvisor());
            } catch (Throwable t) {
                startupFailure[0] = t;
            } finally {
                started.countDown();
                if (display != null && !display.isDisposed()) {
                    display.dispose();
                }
            }
        }, "evo-code-workbench-test");
        workbenchThread.setDaemon(true);
        workbenchThread.start();

        // wait for the workbench to come up; the in-process harness registers the
        // window asynchronously, so we assert on what is deterministic: workbench
        // creation, the advisor flow and the registry contents.
        long deadline = System.currentTimeMillis() + 60000;
        IWorkbench workbench = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                workbench = PlatformUI.getWorkbench();
                if (workbench != null
                        && eu.kalafatic.evocode.ui.EvoCodeWorkbenchProbe.windowAdvisorCalled) {
                    break;
                }
            } catch (IllegalStateException notYetCreated) {
                // workbench still starting on the worker thread
            }
            Thread.sleep(200);
        }
        assertNotNull(workbench, "workbench must start; startup failure: "
                + (startupFailure[0] != null ? startupFailure[0] : "none"));
        assertTrue(eu.kalafatic.evocode.ui.EvoCodeWorkbenchProbe.windowAdvisorCalled,
                "the EVO-Code main window advisor must run (window creation started)");

        // Registry reads are lazy-computed on the workbench thread — read them on the
        // display thread to avoid racing the registry computation.
        final IWorkbench registryWorkbench = workbench;
        workbench.getDisplay().syncExec(() -> {
            assertNotNull(registryWorkbench.getPerspectiveRegistry()
                            .findPerspectiveWithId("eu.kalafatic.evocode.ui.perspective"),
                    "EVO-Code perspective must be registered");
            for (String viewId : new String[]{
                    "eu.kalafatic.evocode.ui.views.workspace",
                    "eu.kalafatic.evocode.ui.views.sessions",
                    "eu.kalafatic.evocode.ui.views.chat",
                    "eu.kalafatic.evocode.ui.views.activity",
                    "eu.kalafatic.evocode.ui.views.console",
                    "eu.kalafatic.evocode.ui.views.javatools",
                    "eu.kalafatic.evocode.ui.views.changes",
                    "eu.kalafatic.evocode.ui.views.providers",
                    "eu.kalafatic.evocode.ui.views.connection",
                    "eu.kalafatic.evocode.ui.views.inference",
                    "eu.kalafatic.evocode.ui.views.desktop"}) {
                assertNotNull(registryWorkbench.getViewRegistry().find(viewId),
                        "view must be registered: " + viewId);
            }
        });

        // The inference workspace is part of the default perspective layout: it must
        // instantiate without becoming an error part. The window is created
        // asynchronously on the workbench thread, so poll for it.
        org.eclipse.ui.IWorkbenchWindow window = null;
        long windowDeadline = System.currentTimeMillis() + 30000;
        while (System.currentTimeMillis() < windowDeadline) {
            if (workbench.getWorkbenchWindows().length > 0) {
                window = workbench.getWorkbenchWindows()[0];
            } else if (workbench.getActiveWorkbenchWindow() != null) {
                window = workbench.getActiveWorkbenchWindow();
            }
            if (window != null && window.getActivePage() != null) {
                break;
            }
            Thread.sleep(200);
        }
        assertNotNull(window, "workbench window must appear");
        final org.eclipse.ui.IWorkbenchWindow finalWindow = window;
        org.eclipse.ui.IWorkbenchPage page = window.getActivePage();
        assertNotNull(page, "active page must exist");
        workbench.getDisplay().syncExec(() -> {
            try {
                page.showView("eu.kalafatic.evocode.ui.views.inference");
            } catch (org.eclipse.ui.PartInitException e) {
                throw new RuntimeException("Inference workspace failed to open: "
                        + e.getMessage(), e);
            }
        });
        workbench.getDisplay().syncExec(() -> {
            org.eclipse.ui.IViewReference reference = finalWindow.getActivePage()
                    .findViewReference("eu.kalafatic.evocode.ui.views.inference");
            assertNotNull(reference, "inference workspace view reference must exist");
            assertNotNull(reference.getView(false),
                    "inference workspace view must instantiate");
        });
        // The Desktop Automation WYSIWYG view must also instantiate in the real
        // workbench (it only observes the read-only desktop HTTP endpoints and never
        // executes desktop actions itself).
        workbench.getDisplay().syncExec(() -> {
            try {
                page.showView("eu.kalafatic.evocode.ui.views.desktop");
            } catch (org.eclipse.ui.PartInitException e) {
                throw new RuntimeException("Desktop Automation view failed to open: "
                        + e.getMessage(), e);
            }
        });
        workbench.getDisplay().syncExec(() -> {
            org.eclipse.ui.IViewReference reference = finalWindow.getActivePage()
                    .findViewReference("eu.kalafatic.evocode.ui.views.desktop");
            assertNotNull(reference, "Desktop Automation view reference must exist");
            assertNotNull(reference.getView(false),
                    "Desktop Automation view must instantiate");
        });

        // Web server runtime: the product auto-starts the server bundle. Other
        // tests may have stopped it (order-dependent), so restore the product-runtime
        // state first: start the bundle and trigger its lazy activation. This also
        // makes the web application reachable for the editor's readiness sequence.
        org.osgi.framework.BundleContext bundleContext =
                org.osgi.framework.FrameworkUtil.getBundle(RcpWorkbenchSmokeTest.class)
                        .getBundleContext();
        // The surefire runtime starts bundles lazily; a real product configuration
        // lists every EVO-Code bundle with start. Start the whole platform set first so
        // this test is independent of execution order (cold starts included) — the
        // server bundle's service gate depends on services registered by the other
        // platform bundles.
        for (org.osgi.framework.Bundle bundle : bundleContext.getBundles()) {
            String name = bundle.getSymbolicName();
            if (name != null && name.startsWith("eu.kalafatic.evocode")
                    && bundle.getState() != org.osgi.framework.Bundle.ACTIVE) {
                bundle.start();
            }
        }
        org.osgi.framework.Bundle serverBundle = null;
        for (org.osgi.framework.Bundle bundle : bundleContext.getBundles()) {
            if ("eu.kalafatic.evocode.server".equals(bundle.getSymbolicName())) {
                serverBundle = bundle;
            }
        }
        assertNotNull(serverBundle, "server bundle must be in the test runtime");
        serverBundle.start();
        serverBundle.loadClass(
                "eu.kalafatic.evocode.server.internal.ServerActivator");
        long webDeadline = System.currentTimeMillis() + 20000;
        while (eu.kalafatic.evocode.ui.WebServerControlAccess.get() == null
                && System.currentTimeMillis() < webDeadline) {
            Thread.sleep(100);
        }
        assertNotNull(eu.kalafatic.evocode.ui.WebServerControlAccess.get(),
                "the local WebServerControl service must be registered in the "
                        + "product runtime (Web Interface start/stop/restart actions)");
        assertEquals(eu.kalafatic.evocode.core.server.WebServerState.RUNNING,
                eu.kalafatic.evocode.ui.WebServerControlAccess.get().state(),
                "the re-activated server runtime must recover the running web "
                        + "server (lifecycle re-activation)");
        assertNotNull(RuntimeConnection.instance().webBaseUrl(),
                "a EVO-Code web surface must resolve in the product runtime "
                        + "(\"Open Web Interface\" must be enabled)");

        // Re-point the runtime connection at the local embedded server (the product
        // self-heals the same way when a configured endpoint is not a EVO-Code backend).
        RuntimeConnection.instance().useLocalServer();
        long readyDeadline = System.currentTimeMillis() + 20000;
        while (RuntimeConnection.instance().state()
                != eu.kalafatic.evocode.client.ConnectionState.READY
                && System.currentTimeMillis() < readyDeadline) {
            Thread.sleep(200);
        }
        assertEquals(eu.kalafatic.evocode.client.ConnectionState.READY,
                RuntimeConnection.instance().state(),
                "the connection must become READY against the local EVO-Code server");

        // File-based diagnostics (tycho-surefire does not capture stdout reliably).
        try {
            var control = eu.kalafatic.evocode.ui.WebServerControlAccess.get();
            StringBuilder diag = new StringBuilder();
            diag.append("property=").append(System.getProperty("evo-code.server.port"))
                    .append('\n');
            diag.append("control=").append(control == null ? "null"
                    : control.state() + " port=" + control.port()
                            + " url=" + control.url()).append('\n');
            diag.append("connection=").append(RuntimeConnection.instance().state())
                    .append(" endpoint=").append(RuntimeConnection.instance().endpoint())
                    .append(" identity=").append(RuntimeConnection.instance().identity())
                    .append('\n');
            diag.append("webBaseUrl=").append(RuntimeConnection.instance().webBaseUrl())
                    .append('\n');
            for (org.osgi.framework.Bundle b : bundleContext.getBundles()) {
                if ("eu.kalafatic.evocode.server".equals(b.getSymbolicName())) {
                    diag.append("serverBundleState=").append(b.getState()).append('\n');
                }
            }
            String resolvedBase = RuntimeConnection.instance().webBaseUrl();
            try {
                var http = java.net.http.HttpClient.newBuilder()
                        .connectTimeout(java.time.Duration.ofSeconds(3)).build();
                var response = http.send(java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create(resolvedBase + "/"))
                                .timeout(java.time.Duration.ofSeconds(5)).GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                diag.append("httpStatus=").append(response.statusCode()).append('\n');
            } catch (Exception e) {
                diag.append("httpError=").append(e).append('\n');
            }
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of("/tmp/opencode/evo-code-smoke-diagnostics.txt"),
                    diag.toString());
        } catch (Exception e) {
            // diagnostics are best-effort
        }

        // The harness editor (Web + Settings) must open automatically at startup —
        // the main working area of the workbench — and its SWT Browser must load
        // the real web application.
        final IWorkbench openWorkbench = workbench;
        RcpMultiPageEditorChecks.waitForAutoOpenAndAssert(openWorkbench, finalWindow);

        // graceful close
        final IWorkbench startedWorkbench = workbench;
        workbench.getDisplay().syncExec(() -> startedWorkbench.close());
        assertTrue(started.await(30, TimeUnit.SECONDS), "workbench must shut down");
        assertEquals(0, returnCode[0], "workbench must exit cleanly");
    }
}
