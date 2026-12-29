package eu.kalafatic.evocode.tests.osgi;

import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;
import eu.kalafatic.evocode.repositories.git.GitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OSGi runtime wiring verification: the real bundle set (core, config, repositories,
 * harness, persistence, server) is started by the Tycho surefire runtime and every
 * service contract is registered and reachable through the OSGi service registry —
 * proving the headless runtime assembles itself without SWT or Workbench.
 */
class OsgiWiringTest {

    @BeforeAll
    static void startEvoCodeBundles() throws Exception {
        // A real product runtime lists all bundles in its configuration; the surefire
        // runtime starts bundles lazily, so start the EVO-Code set explicitly to mirror
        // the product configuration.
        BundleContext context = FrameworkUtil.getBundle(OsgiWiringTest.class)
                .getBundleContext();
        for (Bundle bundle : context.getBundles()) {
            String name = bundle.getSymbolicName();
            if (name != null && name.startsWith("eu.kalafatic.evocode")) {
                bundle.start();
            }
        }
    }

    private BundleContext context() {
        return FrameworkUtil.getBundle(OsgiWiringTest.class).getBundleContext();
    }

    @Test
    void allServicesRegistered() {
        BundleContext context = context();
        assertNotNull(context.getServiceReference(eu.kalafatic.evocode.core.event.EventBus.class),
                "EventBus must be registered by the core bundle");

        assertNotNull(context.getServiceReference(SessionService.class),
                "SessionService (durable SQLite impl expected, higher ranking)");
        assertNotNull(context.getServiceReference(WorkspaceService.class));
        assertNotNull(context.getServiceReference(ReviewService.class));
        assertNotNull(context.getServiceReference(ProviderRegistry.class));
        assertNotNull(context.getServiceReference(ToolRegistry.class));
        assertNotNull(context.getServiceReference(SessionExecutor.class));
        assertNotNull(context.getServiceReference(GitEngine.class));
        assertNotNull(context.getServiceReference(RepositoryOperations.class));
    }

    @Test
    void durableImplementationIsPreferred() {
        SessionService sessionService = context().getService(
                context().getServiceReference(SessionService.class));
        assertNotNull(sessionService);
        assertTrue(sessionService.getClass().getName().contains("persistence"),
                "expected the SQLite-backed session service, got "
                        + sessionService.getClass().getName());

        WorkspaceService workspaceService = context().getService(
                context().getServiceReference(WorkspaceService.class));
        assertTrue(workspaceService.getClass().getName().contains("persistence"),
                "expected the SQLite-backed workspace service, got "
                        + workspaceService.getClass().getName());
    }

    @Test
    void fullLifecycleReachedServerStage() {
        EvoCodeLifecycle lifecycle = context().getService(
                context().getServiceReference(EvoCodeLifecycle.class));
        assertNotNull(lifecycle);
        if (lifecycle instanceof eu.kalafatic.evocode.core.CoreRuntime runtime) {
            System.out.println("[OsgiWiringTest] stages=" + runtime.describeStages());
            System.out.println("[OsgiWiringTest] lastFailure=" + runtime.lastFailure());
        }
        assertEquals(eu.kalafatic.evocode.core.lifecycle.StageState.STARTED,
                lifecycle.getStageState(LifecycleStage.HARNESS));
        assertEquals(eu.kalafatic.evocode.core.lifecycle.StageState.STARTED,
                lifecycle.getStageState(LifecycleStage.SERVER));
        assertTrue(lifecycle.isReady());
    }

    @Test
    void builtinToolsRegistered() {
        ToolRegistry registry = context().getService(
                context().getServiceReference(ToolRegistry.class));
        assertNotNull(registry);
        assertTrue(registry.tools().size() >= 10, "expected the built-in tool set, got "
                + registry.tools().size());
        assertTrue(registry.find("write_file").isPresent());
        // Git tools (git_status/git_diff/git_commit) were removed from the harness to
        // keep the project filesystem-oriented (sync-241126-1); the core file/shell/build
        // tools remain the harness surface.
        assertTrue(registry.find("shell").isPresent());
        assertTrue(registry.find("run_build").isPresent());
    }

    @Test
    void ollamaProviderRegisteredByDefault() {
        ProviderRegistry registry = context().getService(
                context().getServiceReference(ProviderRegistry.class));
        assertNotNull(registry);
        assertTrue(registry.find("ollama").isPresent());
    }
}
