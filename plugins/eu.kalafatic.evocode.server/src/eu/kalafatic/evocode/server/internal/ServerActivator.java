package eu.kalafatic.evocode.server.internal;

import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.lifecycle.LifecycleStage;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.port.EvoCodePorts;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.core.server.WebServerControl;
import eu.kalafatic.evocode.core.server.WebServerState;
import eu.kalafatic.evocode.core.service.DynamicServiceLookup;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.ServiceAvailabilityGate;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

import java.util.function.Supplier;

/**
 * Starts the NanoHTTPD API server at the SERVER lifecycle stage. Startup is retried
 * through a service-availability gate: bundle start order is irrelevant.
 *
 * <p>Startup follows the shared application configuration:
 * <ul>
 *   <li>{@code webServer.enabled=false} — the server is never started (state DISABLED).</li>
 *   <li>{@code webServer.autoStart=false} — the server is not started automatically;
 *       it can be started later via the {@link WebServerControl} service
 *       (RCP Web Interface menu or headless CLI).</li>
 * </ul>
 * Defaults keep the historical behavior: the server auto-starts in both headless
 * and RCP modes. The single {@link WebServerControl} service registered here is
 * the only start/stop authority; nothing else touches the HTTP server instance.
 */
public final class ServerActivator implements BundleActivator {

    private EvoCodeHttpServer server;
    private DynamicServiceLookup services;
    private ServiceAvailabilityGate gate;
    private BundleContext context;
    private ConfigurationService configuration;
    private EvoCodeApi api;
    private volatile int boundPort = -1;
    private volatile String boundAddress = "127.0.0.1";
    private volatile WebServerState state = WebServerState.STOPPED;
    private ServiceRegistration<WebServerControl> controlRegistration;

    @Override
    public void start(BundleContext context) {
        this.context = context;
        gate = new ServiceAvailabilityGate(context, new Class<?>[]{
                EventBus.class, EvoCodeLifecycle.class, ConfigurationService.class,
                ProviderRegistry.class, RuntimeRegistry.class, ToolRegistry.class,
                SessionExecutor.class},
                this::wire);
        gate.runIfAvailable();
    }

    private void wire() {
        EventBus eventBus = context.getService(context.getServiceReference(EventBus.class));
        EvoCodeLifecycle lifecycle = context.getService(
                context.getServiceReference(EvoCodeLifecycle.class));
        configuration = context.getService(
                context.getServiceReference(ConfigurationService.class));
        ProviderRegistry providers = context.getService(
                context.getServiceReference(ProviderRegistry.class));
        RuntimeRegistry runtimes = context.getService(
                context.getServiceReference(RuntimeRegistry.class));
        ToolRegistry tools = context.getService(context.getServiceReference(ToolRegistry.class));
        SessionExecutor executor = context.getService(
                context.getServiceReference(SessionExecutor.class));

        services = new DynamicServiceLookup(context);

        Supplier<SessionService> sessionSupplier = () -> services.get(SessionService.class);
        Supplier<WorkspaceService> workspaceSupplier = () -> services.get(WorkspaceService.class);
        Supplier<ReviewService> reviewSupplier = () -> services.get(ReviewService.class);

        api = new EvoCodeApi(sessionSupplier, workspaceSupplier, reviewSupplier,
                providers, runtimes, tools, executor, lifecycle, configuration, eventBus,
                () -> services.get(eu.kalafatic.evocode.harness.tool.ToolEngine.class),
                () -> services.get(eu.kalafatic.evocode.repositories.service.RepositoryOperations.class),
                () -> services.get(eu.kalafatic.evocode.config.git.GitAccountManager.class),
                () -> services.get(eu.kalafatic.evocode.harness.registry.HarnessRegistry.class),
                () -> services.get(eu.kalafatic.evocode.config.agent.AgentRegistry.class),
                () -> services.get(eu.kalafatic.evocode.config.profile.ProfileRegistry.class));
        api.setChangeSetSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ChangeSetService.class));
        api.setVerificationSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.VerificationService.class));
        api.setEventLogSupplier(() -> services.get(
                eu.kalafatic.evocode.persistence.events.EventLog.class));
        api.setProcessSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ProcessService.class));
        api.setHandoffSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.HandoffService.class));
        api.setBuildResultSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.BuildResultService.class));
        api.setDelegationSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.DelegationService.class));
        api.setExperienceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.ExperienceService.class));
        api.setInterventionSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.InterventionService.class));
        api.setInterventionProcessorSupplier(() ->
                new eu.kalafatic.evocode.harness.intervention.InterventionProcessor(
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.InterventionService.class),
                        eventBus));
        api.setCandidateSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.CandidateService.class));
        api.setIntelligenceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService.class));
        api.setAttachmentSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.AttachmentService.class));
        api.setSystemConfigSupplier(() -> services.get(
                eu.kalafatic.evocode.config.system.EvoCodeConfigurationService.class));
        api.setDesktopSupplier(() -> services.get(
                eu.kalafatic.evocode.harness.desktop.DesktopAutomationService.class));
        eu.kalafatic.evocode.server.EvoCodeCleanupService cleanupService =
                new eu.kalafatic.evocode.server.EvoCodeCleanupService(
                configuration.getConfiguration().dataDir(), configuration,
                sessionSupplier,
                () -> services.get(RuntimeRegistry.class),
                () -> services.get(eu.kalafatic.evocode.config.agent.AgentRegistry.class),
                () -> services.get(eu.kalafatic.evocode.config.profile.ProfileRegistry.class),
                () -> services.get(eu.kalafatic.evocode.harness.registry.HarnessRegistry.class),
                () -> services.get(eu.kalafatic.evocode.config.system.EvoCodeConfigurationService.class),
                () -> executor);
        api.setCleanupSupplier(() -> cleanupService);
        api.setEtoSupplier(() -> services.get(eu.kalafatic.evocode.harness.eto.EtoOrchestrator.class));
        eu.kalafatic.evocode.server.ControlRoomService controlRoom =
                new eu.kalafatic.evocode.server.ControlRoomService(sessionSupplier,
                        workspaceSupplier,
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ExecutionAuditService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.DelegationService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.CandidateService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ExperienceService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.ModelPerformanceService.class),
                        () -> services.get(
                                eu.kalafatic.evocode.core.service.BuildResultService.class),
                        providers);
        api.setControlRoom(controlRoom);
        controlRoom.setEventLogSupplier(() -> services.get(
                eu.kalafatic.evocode.persistence.events.EventLog.class));
        controlRoom.setIntelligenceSupplier(() -> services.get(
                eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService.class));

        // Graceful shutdown via POST /api/v1/server/shutdown (the thin CLI `stop`).
        api.setShutdownAction(() -> {
            EvoCodeLog.info("server", "Graceful shutdown requested via API");
            stopHttpServer();
            try {
                context.getBundle(0).stop();
            } catch (Exception e) {
                EvoCodeLog.warn("server", "Framework stop failed, falling back to System.exit: "
                        + e.getMessage());
                System.exit(0);
            }
        });

        boolean enabled = configuration.getConfiguration().webServerEnabled();
        boolean autoStart = configuration.getConfiguration().webServerAutoStart();
        if (!enabled) {
            state = WebServerState.DISABLED;
            EvoCodeLog.info("server",
                    "EVO-Code web server disabled (webServer.enabled=false)");
        } else if (!autoStart) {
            state = WebServerState.STOPPED;
            EvoCodeLog.info("server",
                    "EVO-Code web server auto-start disabled (webServer.autoStart=false); "
                            + "start it via the Web Interface menu or CLI");
        } else {
            lifecycle.registerAction(LifecycleStage.SERVER, "http-server",
                    new EvoCodeLifecycle.LifecycleAction() {
                        @Override
                        public void start() throws Exception {
                            startHttpServer();
                        }

                        @Override
                        public void stop() {
                            stopHttpServer();
                        }
                    });
        }

        controlRegistration = context.registerService(WebServerControl.class,
                new WebServerControl() {
                    @Override
                    public WebServerState state() {
                        return state;
                    }

                    @Override
                    public boolean isRunning() {
                        return state == WebServerState.RUNNING && server != null;
                    }

                    @Override
                    public void start() {
                        startHttpServer();
                    }

                    @Override
                    public void stop() {
                        stopHttpServer();
                    }

                    @Override
                    public void restart() {
                        stopHttpServer();
                        startHttpServer();
                    }

                    @Override
                    public int port() {
                        return boundPort;
                    }

                    @Override
                    public String url() {
                        return isRunning() ? "http://" + boundAddress + ":" + boundPort + "/"
                                : null;
                    }
                }, null);

        try {
            lifecycle.startThrough(LifecycleStage.SERVER);
            // Re-activation recovery: when this bundle is stopped and started again
            // (update/restart scenarios), the shared lifecycle has already passed the
            // SERVER stage — startThrough() is a no-op for started stages, so the
            // newly registered action never fires. Start the server directly to
            // restore the configured state.
            if (enabled && autoStart && lifecycle.isStarted(LifecycleStage.SERVER)
                    && server == null) {
                startHttpServer();
            }
        } catch (Exception e) {
            EvoCodeLog.error("server", "Failed to advance lifecycle to SERVER", e);
        }
    }

    private synchronized void startHttpServer() {
        if (!configuration.getConfiguration().webServerEnabled()) {
            throw new IllegalStateException(
                    "Web server disabled (webServer.enabled=false) in evo-code-config.json");
        }
        if (server != null) {
            return;
        }
        state = WebServerState.STARTING;
        try {
            int configuredPort = configuration.getConfiguration().httpPort();
            String bindAddress = configuration.getConfiguration().bindAddress();
            int port = configuredPort > 0 ? configuredPort
                    : PortAllocator.allocate(EvoCodePorts.HTTP,
                            EvoCodePorts.HTTP_FALLBACK_RANGE);
            boolean conflictFallback = false;
            try {
                server = new EvoCodeHttpServer(bindAddress, port, api,
                        new eu.kalafatic.evocode.server.StaticContent.BundleEntry(
                                context.getBundle()));
                server.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            } catch (java.io.IOException bindFailure) {
                // Configured port occupied: deterministic fallback inside the EVO-Code
                // 48xxx block (never a silent jump to an unrelated port). The fallback
                // is deliberately NOT persisted: a transient process (e.g. a CLI
                // command such as `status`) must not overwrite the configured port,
                // and a primary server should return to its configured port once it
                // is free again.
                if (configuredPort <= 0) {
                    throw bindFailure;
                }
                int fallback = PortAllocator.allocate(EvoCodePorts.HTTP,
                        EvoCodePorts.HTTP_FALLBACK_RANGE);
                server = new EvoCodeHttpServer(bindAddress, fallback, api,
                        new eu.kalafatic.evocode.server.StaticContent.BundleEntry(
                                context.getBundle()));
                server.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false);
                port = fallback;
                conflictFallback = true;
                EvoCodeLog.warn("server", "Configured port " + configuredPort
                        + " is occupied — bound fallback port " + fallback
                        + " (48xxx block)");
            }
            if (configuredPort <= 0) {
                try {
                    configuration.update(
                            configuration.getConfiguration().withHttpPort(port));
                } catch (RuntimeException persistFailure) {
                    EvoCodeLog.warn("server", "Could not persist the bound port "
                            + port + ": " + persistFailure.getMessage());
                }
            }
            boundPort = port;
            boundAddress = bindAddress;
            state = WebServerState.RUNNING;
            // published for ops tooling and runtime-verification tests
            System.setProperty("evo-code.server.port", String.valueOf(port));
            api.setHttpPortActual(port, bindAddress);
            // The actual bound endpoint is the single discovery source for clients
            // (thin CLI). Written only after a successful bind, never on conflict.
            persistEndpoint(bindAddress, port);
            EvoCodeLog.info("server", "EVO-Code HTTP API listening on "
                    + bindAddress + ":" + port + " ("
                    + (configuredPort > 0 ? "configured" : "allocated") + ")");
        } catch (Exception e) {
            server = null;
            state = WebServerState.FAILED;
            EvoCodeLog.error("server", "Failed to start EVO-Code HTTP API", e);
            throw e instanceof RuntimeException re ? re
                    : new IllegalStateException("Failed to start EVO-Code HTTP API: "
                            + e.getMessage(), e);
        }
    }

    /**
     * Persists the actually bound endpoint to {@code <dataDir>/server-endpoint.json}
     * so thin clients (the CLI) can discover a server that bound a non-configured
     * (fallback) port. This is separate from {@code evo-code-config.json httpPort}, which
     * remains the configured/desired port. Never throws; a failed write only reduces
     * discoverability, it does not break the server.
     */
    private void persistEndpoint(String address, int port) {
        try {
            java.nio.file.Path dataDir = configuration.getConfiguration().dataDir();
            java.nio.file.Path endpointFile = dataDir.resolve("server-endpoint.json");
            com.fasterxml.jackson.databind.ObjectMapper mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode node = mapper.createObjectNode();
            node.put("host", address == null ? "127.0.0.1" : address);
            node.put("port", port);
            node.put("pid", ProcessHandle.current().pid());
            node.put("boundAt", System.currentTimeMillis());
            java.nio.file.Files.createDirectories(dataDir);
            java.nio.file.Files.writeString(endpointFile,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(node));
        } catch (Exception e) {
            EvoCodeLog.warn("server", "Could not persist server endpoint: " + e.getMessage());
        }
    }

    private synchronized void stopHttpServer() {
        if (server == null) {
            state = configuration.getConfiguration().webServerEnabled()
                    ? WebServerState.STOPPED : WebServerState.DISABLED;
            return;
        }
        state = WebServerState.STOPPING;
        server.stop();
        server = null;
        boundPort = -1;
        System.clearProperty("evo-code.server.port");
        state = configuration.getConfiguration().webServerEnabled()
                ? WebServerState.STOPPED : WebServerState.DISABLED;
        EvoCodeLog.info("server", "EVO-Code HTTP API stopped");
    }

    @Override
    public void stop(BundleContext context) {
        if (controlRegistration != null) {
            controlRegistration.unregister();
            controlRegistration = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        // The published port must never outlive the server: consumers (the UI web
        // resolution, ops tooling) must not see a stale evo-code.server.port after the
        // server bundle stops.
        System.clearProperty("evo-code.server.port");
        if (services != null) {
            services.close();
        }
        if (gate != null) {
            gate.close();
        }
    }
}
