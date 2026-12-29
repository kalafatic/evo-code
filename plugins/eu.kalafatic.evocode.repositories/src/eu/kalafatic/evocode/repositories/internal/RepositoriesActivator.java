package eu.kalafatic.evocode.repositories.internal;

import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.service.ServiceAvailabilityGate;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.repositories.git.GitEngine;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

/**
 * Registers the repository engine services in OSGi (family convention: manual wiring).
 * Startup retries through a service-availability gate; bundle start order is irrelevant.
 */
public final class RepositoriesActivator implements BundleActivator {

    private BundleContext context;
    private ServiceRegistration<WorkspaceService> workspaceRegistration;
    private ServiceRegistration<GitEngine> gitEngineRegistration;
    private ServiceRegistration<RepositoryOperations> operationsRegistration;
    private ServiceAvailabilityGate gate;

    @Override
    public void start(BundleContext context) {
        this.context = context;
        gate = new ServiceAvailabilityGate(context, new Class<?>[]{
                EventBus.class, EvoCodeLifecycle.class}, this::wire);
        gate.runIfAvailable();
    }

    private void wire() {
        EventBus eventBus = context.getService(context.getServiceReference(EventBus.class));
        EvoCodeLifecycle lifecycle = context.getService(
                context.getServiceReference(EvoCodeLifecycle.class));

        GitEngine gitEngine = new JGitEngine();
        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(eventBus);
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);

        // Register the in-memory registry only when no durable implementation exists;
        // the persistence bundle registers the SQLite-backed service with a higher
        // ranking and consumers resolve it dynamically.
        if (context.getServiceReference(WorkspaceService.class) == null) {
            workspaceRegistration = context.registerService(WorkspaceService.class,
                    workspaceService, null);
        }
        gitEngineRegistration = context.registerService(GitEngine.class, gitEngine, null);
        operationsRegistration = context.registerService(RepositoryOperations.class,
                operations, null);

        lifecycle.registerAction(LifecycleStage.REPOSITORIES, "repositories-services",
                new EvoCodeLifecycle.LifecycleAction() {
                    @Override
                    public void start() {
                        EvoCodeLog.info("repositories", "Repository engine started");
                    }

                    @Override
                    public void stop() {
                        EvoCodeLog.info("repositories", "Repository engine stopped");
                    }
                });
        try {
            lifecycle.startThrough(LifecycleStage.REPOSITORIES);
        } catch (Exception e) {
            EvoCodeLog.error("repositories", "Failed to advance lifecycle to REPOSITORIES", e);
        }
    }

    @Override
    public void stop(BundleContext context) {
        if (workspaceRegistration != null) {
            workspaceRegistration.unregister();
        }
        if (gitEngineRegistration != null) {
            gitEngineRegistration.unregister();
        }
        if (operationsRegistration != null) {
            operationsRegistration.unregister();
        }
        if (gate != null) {
            gate.close();
        }
        workspaceRegistration = null;
        gitEngineRegistration = null;
        operationsRegistration = null;
    }
}
