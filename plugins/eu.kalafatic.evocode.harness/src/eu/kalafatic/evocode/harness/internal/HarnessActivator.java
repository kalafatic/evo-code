package eu.kalafatic.evocode.harness.internal;

import eu.kalafatic.evocode.config.git.GitAccountManager;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.service.DynamicServiceLookup;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.ServiceAvailabilityGate;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;
import eu.kalafatic.evocode.harness.tools.BuildTool;
import eu.kalafatic.evocode.harness.tools.DelegateTaskTool;
import eu.kalafatic.evocode.harness.tools.EditFileTool;
import eu.kalafatic.evocode.harness.tools.GitCommitTool;
import eu.kalafatic.evocode.harness.tools.GitDiffTool;
import eu.kalafatic.evocode.harness.tools.GitStatusTool;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.harness.tools.SearchTool;
import eu.kalafatic.evocode.harness.tools.ShellTool;
import eu.kalafatic.evocode.harness.tools.TestTool;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;

import java.util.function.Supplier;

/**
 * Wires the EVO-Code native harness in OSGi (manual wiring, family convention).
 *
 * <p>Session/workspace/review services are resolved dynamically so the durable SQLite
 * implementations (higher service ranking) are used whenever present. Startup retries
 * through a service-availability gate: bundle start order is irrelevant.</p>
 */
public final class HarnessActivator implements BundleActivator {

    private BundleContext context;
    private ServiceRegistration<ToolRegistry> toolRegistryRegistration;
    private ServiceRegistration<SessionService> sessionServiceRegistration;
    private ServiceRegistration<SessionExecutor> sessionExecutorRegistration;
    private ServiceRegistration<ReviewService> reviewServiceRegistration;
    private ServiceRegistration<ToolEngine> toolEngineRegistration;
    private ServiceRegistration<ExecutionService> executionServiceRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.harness.registry.HarnessRegistry>
            harnessRegistryRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.harness.evolution.EvolutionEngine>
            evolutionEngineRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.harness.eto.EtoOrchestrator>
            etoOrchestratorRegistration;
    private ServiceRegistration<eu.kalafatic.evocode.harness.desktop.DesktopAutomationService>
            desktopServiceRegistration;
    private Thread etoStarter;
    private DynamicServiceLookup services;
    private ServiceAvailabilityGate gate;
    private InMemorySessionService fallbackSessionService;

    @Override
    public void start(BundleContext context) {
        this.context = context;
        gate = new ServiceAvailabilityGate(context, new Class<?>[]{
                EventBus.class, EvoCodeLifecycle.class, WorkspaceService.class,
                RepositoryOperations.class, ProviderRegistry.class, ModelRouter.class,
                ConfigurationService.class},
                this::wire);
        gate.runIfAvailable();
    }

    private void wire() {
        EventBus eventBus = context.getService(context.getServiceReference(EventBus.class));
        EvoCodeLifecycle lifecycle = context.getService(
                context.getServiceReference(EvoCodeLifecycle.class));
        RepositoryOperations repositoryOperations = context.getService(
                context.getServiceReference(RepositoryOperations.class));
        ProviderRegistry providerRegistry = context.getService(
                context.getServiceReference(ProviderRegistry.class));
        ModelRouter modelRouter = context.getService(
                context.getServiceReference(ModelRouter.class));
        ConfigurationService configurationService = context.getService(
                context.getServiceReference(ConfigurationService.class));
        ServiceReference<GitAccountManager> gitRef =
                context.getServiceReference(GitAccountManager.class);
        GitAccountManager gitAccounts = gitRef != null ? context.getService(gitRef) : null;

        // Fallback session service: registered only when no (durable) implementation
        // exists yet; dynamic lookup prefers the best-ranked service at call time.
        ServiceReference<SessionService> sessionRef =
                context.getServiceReference(SessionService.class);
        services = new DynamicServiceLookup(context);
        fallbackSessionService = new InMemorySessionService(eventBus,
                () -> services.get(WorkspaceService.class));
        if (sessionRef == null) {
            sessionServiceRegistration = context.registerService(SessionService.class,
                    fallbackSessionService, null);
        }

        if (services.get(ReviewService.class) == null) {
            reviewServiceRegistration = context.registerService(ReviewService.class,
                    new InMemoryReviewService(), null);
        }

        Supplier<SessionService> sessionSupplier = () -> {
            SessionService service = services.get(SessionService.class);
            return service != null ? service : fallbackSessionService;
        };
        Supplier<WorkspaceService> workspaceSupplier = () -> services.get(WorkspaceService.class);
        Supplier<ReviewService> reviewSupplier = () -> {
            ReviewService service = services.get(ReviewService.class);
            if (service == null) {
                throw new IllegalStateException("No review service available");
            }
            return service;
        };

        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        // One shared execution service: process lifecycle is a single authority and tools
        // are stateless adapters over it (no per-session mutable process state). The audit
        // service is resolved lazily so the persistence bundle's registration order does
        // not matter.
        java.util.function.Supplier<eu.kalafatic.evocode.core.service.ExecutionAuditService>
                auditSupplier = () -> services.get(
                        eu.kalafatic.evocode.core.service.ExecutionAuditService.class);
        ExecutionService executionService = new ExecutionService(
                ExecutionService.DEFAULT_MAX_OUTPUT_CHARS, auditSupplier);
        java.util.function.Supplier<eu.kalafatic.evocode.core.service.BuildResultService>
                buildResultSupplier = () -> services.get(
                        eu.kalafatic.evocode.core.service.BuildResultService.class);
        toolRegistry.register(new ListFilesTool());
        toolRegistry.register(new ReadFileTool());
        toolRegistry.register(new WriteFileTool());
        toolRegistry.register(new EditFileTool());
        toolRegistry.register(new SearchTool());
        toolRegistry.register(new ShellTool(executionService));
        toolRegistry.register(new BuildTool(executionService, buildResultSupplier));
        toolRegistry.register(new TestTool(executionService, buildResultSupplier));
        toolRegistry.register(new GitStatusTool());
        toolRegistry.register(new GitDiffTool());
        toolRegistry.register(new GitCommitTool());

        ToolEngine toolEngine = new ToolEngine(toolRegistry, eventBus, auditSupplier);
        AgentEngine agentEngine = new AgentEngine(eventBus, auditSupplier);
        ContextEngine contextEngine = new ContextEngine(repositoryOperations);
        ToolCallingAgentLoop agentLoop = new ToolCallingAgentLoop(providerRegistry,
                toolEngine, toolRegistry, contextEngine, fallbackSessionService);
        agentLoop.setIntelligenceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService.class));
        // One shared multi-agent runtime is the single authority for delegated (parallel)
        // sub-agent execution; the durable delegation store is resolved lazily so bundle
        // start order does not matter.
        eu.kalafatic.evocode.harness.agent.MultiAgentRuntime multiAgentRuntime =
                new eu.kalafatic.evocode.harness.agent.MultiAgentRuntime(providerRegistry,
                        modelRouter, agentLoop, agentEngine, eventBus, sessionSupplier,
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.DelegationService.class),
                        () -> toolEngine);
        eu.kalafatic.evocode.harness.agent.SubagentResultIntegrator subagentIntegrator =
                new eu.kalafatic.evocode.harness.agent.SubagentResultIntegrator(
                        () -> toolEngine, eventBus,
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.DelegationService.class));
        toolRegistry.register(new DelegateTaskTool(multiAgentRuntime, subagentIntegrator));
        toolRegistry.register(new eu.kalafatic.evocode.harness.tools.RunEngineeringWorkflowTool(
                new eu.kalafatic.evocode.harness.agent.EngineeringWorkflow(
                        multiAgentRuntime, subagentIntegrator, eventBus, () -> toolEngine)));
        java.util.function.Supplier<eu.kalafatic.evocode.core.service.AttachmentService>
                attachmentSupplier = () -> services.get(
                        eu.kalafatic.evocode.core.service.AttachmentService.class);
        multiAgentRuntime.setAttachmentSupplier(attachmentSupplier);
        eu.kalafatic.evocode.harness.desktop.DesktopAutomationService desktopService =
                new eu.kalafatic.evocode.harness.desktop.DesktopAutomationService(
                        attachmentSupplier,
                        () -> services.get(eu.kalafatic.evocode.config.system
                                .EvoCodeConfigurationService.class));
        desktopServiceRegistration = context.registerService(
                eu.kalafatic.evocode.harness.desktop.DesktopAutomationService.class,
                desktopService, null);
        toolRegistry.register(new eu.kalafatic.evocode.harness.tools.DesktopInspectTool(
                desktopService, attachmentSupplier));
        toolRegistry.register(new eu.kalafatic.evocode.harness.tools.DesktopInteractTool(
                desktopService));
        toolRegistry.register(new eu.kalafatic.evocode.harness.tools.DesktopCommitTool(
                desktopService));
        // Optional Eclipse-native tools owned by EVO-Studio (live JDT/Workbench context).
        eu.kalafatic.evocode.harness.remote.RemoteEclipseToolProvider
                .startIfConfigured(toolRegistry);
        ChangeManager changeManager = new ChangeManager(repositoryOperations, toolEngine,
                () -> services.get(
                        eu.kalafatic.evocode.core.service.ChangeSetService.class));
        SessionExecutor sessionExecutor = new SessionExecutor(sessionSupplier,
                workspaceSupplier, reviewSupplier, providerRegistry, modelRouter,
                repositoryOperations, gitAccounts, agentEngine, agentLoop, changeManager,
                eventBus);
        sessionExecutor.setVerificationSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.VerificationService.class));
        sessionExecutor.setProcessSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ProcessService.class));
        sessionExecutor.setBuildResultSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.BuildResultService.class));
        sessionExecutor.setHandoffSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.HandoffService.class));
        sessionExecutor.setExperienceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ExperienceService.class));
        sessionExecutor.setModelPerformanceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ModelPerformanceService.class));
        sessionExecutor.setAttachmentSupplier(attachmentSupplier);
        sessionExecutor.setIntelligenceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService.class));
        sessionExecutor.setInterventionSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.InterventionService.class));
        sessionExecutor.setAdaptiveModelSelector(
                new eu.kalafatic.evocode.config.routing.AdaptiveModelSelector(
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ModelPerformanceService.class)));
        EvaluationEngine evaluationEngine = new EvaluationEngine(providerRegistry,
                modelRouter);
        sessionExecutor.setEvaluationEngine(evaluationEngine);
        eu.kalafatic.evocode.harness.strategy.StrategyPlanner strategyPlanner =
                new eu.kalafatic.evocode.harness.strategy.StrategyPlanner(
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ProcessService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ExperienceService.class),
                        eventBus);
        strategyPlanner.setProposer(() -> new eu.kalafatic.evocode.harness.strategy
                .ModelStrategyProposer(providerRegistry, modelRouter));
        sessionExecutor.setStrategyPlanner(strategyPlanner);

        // Evolutionary engineering coordinator: develops independent candidate solutions in
        // isolated environments and selects the strongest verified candidate. A coordinator
        // over the existing loop/evaluator/agent primitives — not a second execution engine.
        eu.kalafatic.evocode.harness.evolution.EvolutionEngine evolutionEngine =
                new eu.kalafatic.evocode.harness.evolution.EvolutionEngine(agentLoop,
                        evaluationEngine, agentEngine, eventBus,
                        () -> services.get(eu.kalafatic.evocode.core.service.CandidateService.class),
                        sessionSupplier, workspaceSupplier,
                        new eu.kalafatic.evocode.repositories.git.JGitEngine(),
                        configurationService.getConfiguration().dataDir()
                                .resolve("candidates"));
        evolutionEngine.setToolEngineSupplier(() -> toolEngine);
        evolutionEngine.setBuildResultServiceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.BuildResultService.class));
        evolutionEngine.setExperienceMemory(new eu.kalafatic.evocode.harness.memory
                .ExperienceMemory(() -> services.get(
                        eu.kalafatic.evocode.core.service.ExperienceService.class), eventBus));
        sessionExecutor.setEvolutionSupplier(() -> services.get(
                eu.kalafatic.evocode.harness.evolution.EvolutionEngine.class));
        evolutionEngineRegistration = context.registerService(
                eu.kalafatic.evocode.harness.evolution.EvolutionEngine.class,
                evolutionEngine, null);

        toolRegistryRegistration = context.registerService(ToolRegistry.class,
                toolRegistry, null);
        sessionExecutorRegistration = context.registerService(SessionExecutor.class,
                sessionExecutor, null);
        // Expose the single tool engine (audit + events) to API clients such as the
        // web interface; tools are never executed outside this engine.
        toolEngineRegistration = context.registerService(ToolEngine.class,
                toolEngine, null);
        // Expose the process-execution authority for API observability (list/cancel).
        executionServiceRegistration = context.registerService(ExecutionService.class,
                executionService, null);
        harnessRegistryRegistration = context.registerService(
                eu.kalafatic.evocode.harness.registry.HarnessRegistry.class,
                new eu.kalafatic.evocode.harness.registry.DefaultHarnessRegistry(
                        configurationService.getConfiguration().dataDir()), null);
        startEtoRuntime(configurationService, eventBus, sessionSupplier, sessionExecutor,
                executionService, toolRegistry);

        lifecycle.registerAction(LifecycleStage.HARNESS, "harness-services",
                new EvoCodeLifecycle.LifecycleAction() {
                    @Override
                    public void start() {
                        EvoCodeLog.info("harness", "Native coding harness started ("
                                + toolRegistry.tools().size() + " tools)");
                    }

                    @Override
                    public void stop() {
                        EvoCodeLog.info("harness", "Native coding harness stopped");
                    }
                });
        try {
            lifecycle.startThrough(LifecycleStage.HARNESS);
        } catch (Exception e) {
            EvoCodeLog.error("harness", "Failed to advance lifecycle to HARNESS", e);
        }
    }

    /**
     * Registers the ETO orchestrator once the durable ETO store (persistence bundle) is
     * available. It reuses the existing SessionExecutor, ExecutionService, ToolRegistry,
     * EventBus and SQLite persistence; no second runtime is created.
     */
    private void startEtoRuntime(ConfigurationService configurationService, EventBus eventBus,
                                 Supplier<SessionService> sessionSupplier,
                                 SessionExecutor sessionExecutor,
                                 ExecutionService executionService, ToolRegistry toolRegistry) {
        etoStarter = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    EtoWorkflowService etoStore = services.get(EtoWorkflowService.class);
                    if (etoStore != null) {
                        eu.kalafatic.evocode.harness.eto.EtoResourceManager resources =
                                new eu.kalafatic.evocode.harness.eto.EtoResourceManager(
                                        etoStore, () -> toolRegistry, () -> executionService,
                                        configurationService.getConfiguration().dataDir(),
                                        Long.getLong("evo-code.eto.leaseSeconds", 900L));
                        eu.kalafatic.evocode.harness.eto.EtoOrchestrator orchestrator =
                                new eu.kalafatic.evocode.harness.eto.EtoOrchestrator(
                                        etoStore, () -> services.get(WorkspaceService.class),
                                        sessionSupplier, () -> sessionExecutor, eventBus,
                                        resources,
                                        new eu.kalafatic.evocode.harness.eto.SessionEtoTaskExecutor(
                                                sessionSupplier, () -> sessionExecutor,
                                                Long.getLong("evo-code.eto.taskTimeoutSeconds", 600L)),
                                        new eu.kalafatic.evocode.harness.eto.ProcessEtoVerificationRunner(
                                                () -> executionService,
                                                Long.getLong("evo-code.eto.verifyTimeoutSeconds", 300L)));
                        orchestrator.setIntelligenceSupplier(() -> services.get(
                                eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService.class));
                        etoOrchestratorRegistration = context.registerService(
                                eu.kalafatic.evocode.harness.eto.EtoOrchestrator.class,
                                orchestrator, null);
                        EvoCodeLog.info("eto", "Engineering Task Orchestration service registered");
                        try {
                            orchestrator.resumeInterruptedWorkflows();
                        } catch (RuntimeException e) {
                            EvoCodeLog.warn("eto", "ETO resume at startup failed: "
                                    + e.getMessage());
                        }
                        return;
                    }
                    Thread.sleep(500L);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "evo-code-eto-startup");
        etoStarter.setDaemon(true);
        etoStarter.start();
    }

    @Override
    public void stop(BundleContext context) {
        if (toolRegistryRegistration != null) {
            toolRegistryRegistration.unregister();
        }
        if (sessionServiceRegistration != null) {
            sessionServiceRegistration.unregister();
        }
        if (sessionExecutorRegistration != null) {
            sessionExecutorRegistration.unregister();
        }
        if (reviewServiceRegistration != null) {
            reviewServiceRegistration.unregister();
        }
        if (toolEngineRegistration != null) {
            toolEngineRegistration.unregister();
        }
        if (executionServiceRegistration != null) {
            executionServiceRegistration.unregister();
        }
        if (harnessRegistryRegistration != null) {
            harnessRegistryRegistration.unregister();
        }
        if (evolutionEngineRegistration != null) {
            evolutionEngineRegistration.unregister();
        }
        if (etoStarter != null) {
            etoStarter.interrupt();
            etoStarter = null;
        }
        if (etoOrchestratorRegistration != null) {
            etoOrchestratorRegistration.unregister();
        }
        if (desktopServiceRegistration != null) {
            eu.kalafatic.evocode.harness.desktop.DesktopAutomationService desktop =
                    context.getService(desktopServiceRegistration.getReference());
            if (desktop != null) {
                desktop.close();
            }
            desktopServiceRegistration.unregister();
        }
        if (services != null) {
            services.close();
        }
        if (gate != null) {
            gate.close();
        }
        toolRegistryRegistration = null;
        sessionServiceRegistration = null;
        sessionExecutorRegistration = null;
        reviewServiceRegistration = null;
        toolEngineRegistration = null;
        executionServiceRegistration = null;
        harnessRegistryRegistration = null;
        evolutionEngineRegistration = null;
        etoOrchestratorRegistration = null;
        fallbackSessionService = null;
    }
}
