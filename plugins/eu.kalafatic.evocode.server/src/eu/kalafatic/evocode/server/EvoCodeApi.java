package eu.kalafatic.evocode.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.ModelManagementClient;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeInfo;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistration;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeType;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import eu.kalafatic.evocode.config.system.EvoCodeConfigurationService;
import eu.kalafatic.evocode.core.config.ConfigurationService;
import eu.kalafatic.evocode.core.event.EvoCodeEvent;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.lifecycle.EvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.core.model.StructuredInputAssembler;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.harness.eto.EtoOrchestrator;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.core.service.CleanupAction;
import eu.kalafatic.evocode.core.service.CleanupCategory;
import eu.kalafatic.evocode.core.service.CleanupCategorySummary;
import eu.kalafatic.evocode.core.service.CleanupExecutionResult;
import eu.kalafatic.evocode.core.service.CleanupItem;
import eu.kalafatic.evocode.core.service.CleanupItemResult;
import eu.kalafatic.evocode.core.service.CleanupManifestSummary;
import eu.kalafatic.evocode.core.service.CleanupPreview;
import eu.kalafatic.evocode.core.service.CleanupScope;
import eu.kalafatic.evocode.core.service.CleanupService;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;
import fi.iki.elonen.NanoHTTPD;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * REST dispatch for the EVO-Code HTTP API. No business logic: every operation delegates to
 * application services; JSON is the only wire format.
 */
public final class EvoCodeApi {

    /** Frontend revision the web UI reports; must match web/js/api.js
     *  EVO_CODE_FRONTEND_BUILD (asserted by FrontendDeliveryTest). */
    public static final String FRONTEND_VERSION = "web-20261223-r1";

    /** Bounded default output budget for direct-chat requests (provider-neutral). */
    public static final int DEFAULT_DIRECT_MAX_TOKENS = 2048;

    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final Supplier<ReviewService> reviewSupplier;
    private final ProviderRegistry providerRegistry;
    private final RuntimeRegistry runtimes;
    private final ToolRegistry toolRegistry;
    private final SessionExecutor sessionExecutor;
    private final EvoCodeLifecycle lifecycle;
    private final ConfigurationService configuration;
    private final SseHub sseHub;
    private final InferenceStreamHub inferenceStreams;
    private final ObjectMapper mapper = createObjectMapper();

    /**
     * API JSON mapper with explicit Java-time serializers. Candidate and intelligence
     * records contain Instants; without these serializers the default mapper rejects
     * them at runtime (historic HTTP 400 defect when candidates existed).
     */
    private static ObjectMapper createObjectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        SimpleModule module = new SimpleModule("evo-code-api-time");
        module.addSerializer(Instant.class, new JsonSerializer<Instant>() {
            @Override
            public void serialize(Instant value, JsonGenerator gen,
                                  SerializerProvider serializers) throws IOException {
                gen.writeString(value.toString());
            }
        });
        module.addSerializer(java.time.LocalDate.class,
                new JsonSerializer<java.time.LocalDate>() {
                    @Override
                    public void serialize(java.time.LocalDate value, JsonGenerator gen,
                                          SerializerProvider serializers) throws IOException {
                        gen.writeString(value.toString());
                    }
                });
        module.addSerializer(java.time.LocalDateTime.class,
                new JsonSerializer<java.time.LocalDateTime>() {
                    @Override
                    public void serialize(java.time.LocalDateTime value, JsonGenerator gen,
                                          SerializerProvider serializers) throws IOException {
                        gen.writeString(value.toString());
                    }
                });
        objectMapper.registerModule(module);
        return objectMapper;
    }
    private final java.util.function.Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier;
    private final java.util.function.Supplier<eu.kalafatic.evocode.repositories.service.RepositoryOperations> repositoryOperationsSupplier;
    private final java.util.function.Supplier<eu.kalafatic.evocode.config.git.GitAccountManager> gitAccountsSupplier;
    private final java.util.function.Supplier<eu.kalafatic.evocode.harness.registry.HarnessRegistry> harnessSupplier;
    private final java.util.function.Supplier<eu.kalafatic.evocode.config.agent.AgentRegistry> agentSupplier;
    private final java.util.function.Supplier<eu.kalafatic.evocode.config.profile.ProfileRegistry> profileSupplier;
    private java.util.function.Supplier<EvoCodeConfigurationService> systemConfigSupplier = () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.ChangeSetService> changeSetSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.VerificationService> verificationSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.persistence.events.EventLog> eventLogSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.ProcessService> processSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.HandoffService> handoffSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.BuildResultService> buildResultSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.DelegationService> delegationSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.ExperienceService> experienceSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.InterventionService> interventionSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.harness.intervention.InterventionProcessor> interventionProcessorSupplier =
            () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.CandidateService> candidateSupplier =
            () -> null;
    private java.util.function.Supplier<AttachmentService> attachmentSupplier = () -> null;
    private java.util.function.Supplier<eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService>
            intelligenceSupplier = () -> null;
    private java.util.function.Supplier<
            eu.kalafatic.evocode.harness.desktop.DesktopAutomationService> desktopSupplier =
            () -> null;
    private java.util.function.Supplier<CleanupService> cleanupSupplier = () -> null;
    private ControlRoomService controlRoom;
    private java.util.function.Supplier<EtoOrchestrator> etoSupplier = () -> null;
    private volatile int httpPortActual;
    private volatile String httpPortBindAddress = "";
    private volatile Runnable shutdownAction;
    /**
     * Tracks in-flight mutating tool calls per session so the session state transition
     * lock is held only around state mutation, never across tool/model/child execution.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, SessionToolActivity>
            toolActivities = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class SessionToolActivity {
        int active;
        boolean returnsToSuspended;
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus) {
        this(sessionSupplier, workspaceSupplier, reviewSupplier, providerRegistry,
                null, toolRegistry, sessionExecutor, lifecycle, configuration, eventBus,
                () -> null, () -> null, () -> null, () -> null);
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.repositories.service.RepositoryOperations> repositoryOperationsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.git.GitAccountManager> gitAccountsSupplier) {
        this(sessionSupplier, workspaceSupplier, reviewSupplier, providerRegistry, null,
                toolRegistry, sessionExecutor, lifecycle, configuration, eventBus,
                toolEngineSupplier, repositoryOperationsSupplier, gitAccountsSupplier,
                () -> null);
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, RuntimeRegistry runtimes,
                    ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus) {
        this(sessionSupplier, workspaceSupplier, reviewSupplier, providerRegistry,
                runtimes, toolRegistry, sessionExecutor, lifecycle, configuration,
                eventBus, () -> null, () -> null, () -> null, () -> null);
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, RuntimeRegistry runtimes,
                    ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.repositories.service.RepositoryOperations> repositoryOperationsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.git.GitAccountManager> gitAccountsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.registry.HarnessRegistry> harnessSupplier) {
        this(sessionSupplier, workspaceSupplier, reviewSupplier, providerRegistry,
                runtimes, toolRegistry, sessionExecutor, lifecycle, configuration,
                eventBus, toolEngineSupplier, repositoryOperationsSupplier,
                gitAccountsSupplier, harnessSupplier, () -> null, () -> null);
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, RuntimeRegistry runtimes,
                    ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.repositories.service.RepositoryOperations> repositoryOperationsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.git.GitAccountManager> gitAccountsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.registry.HarnessRegistry> harnessSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.agent.AgentRegistry> agentSupplier) {
        this(sessionSupplier, workspaceSupplier, reviewSupplier, providerRegistry,
                runtimes, toolRegistry, sessionExecutor, lifecycle, configuration,
                eventBus, toolEngineSupplier, repositoryOperationsSupplier,
                gitAccountsSupplier, harnessSupplier, agentSupplier, () -> null);
    }

    public EvoCodeApi(Supplier<SessionService> sessionSupplier,
                    Supplier<WorkspaceService> workspaceSupplier,
                    Supplier<ReviewService> reviewSupplier,
                    ProviderRegistry providerRegistry, RuntimeRegistry runtimes,
                    ToolRegistry toolRegistry,
                    SessionExecutor sessionExecutor, EvoCodeLifecycle lifecycle,
                    ConfigurationService configuration, EventBus eventBus,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.repositories.service.RepositoryOperations> repositoryOperationsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.git.GitAccountManager> gitAccountsSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.harness.registry.HarnessRegistry> harnessSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.agent.AgentRegistry> agentSupplier,
                    java.util.function.Supplier<eu.kalafatic.evocode.config.profile.ProfileRegistry> profileSupplier) {
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.reviewSupplier = Objects.requireNonNull(reviewSupplier, "reviewSupplier");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.runtimes = runtimes; // optional in embedded/test deployments
        this.toolRegistry = Objects.requireNonNull(toolRegistry, "toolRegistry");
        this.sessionExecutor = sessionExecutor; // optional in embedded/test deployments
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.sseHub = new SseHub(eventBus, () -> eventLogSupplier.get());
        this.inferenceStreams = runtimes != null ? new InferenceStreamHub(runtimes) : null;
        this.toolEngineSupplier = Objects.requireNonNull(toolEngineSupplier, "toolEngineSupplier");
        this.repositoryOperationsSupplier = Objects.requireNonNull(repositoryOperationsSupplier,
                "repositoryOperationsSupplier");
        this.gitAccountsSupplier = Objects.requireNonNull(gitAccountsSupplier, "gitAccountsSupplier");
        this.harnessSupplier = Objects.requireNonNull(harnessSupplier, "harnessSupplier");
        this.agentSupplier = Objects.requireNonNull(agentSupplier, "agentSupplier");
        this.profileSupplier = Objects.requireNonNull(profileSupplier, "profileSupplier");
        this.modelManagementClient = new ModelManagementClient(
                resolveModelManagementEndpoint(), null);
    }

    /**
     * Endpoint for the shared ENR model management service: the explicit
     * {@code evo-code.enr.endpoint} system property, then the registered ENR
     * runtime (kept in sync with live endpoint detection by the
     * RuntimeManager), then the client default probing.
     */
    private String resolveModelManagementEndpoint() {
        String configured = System.getProperty("evo-code.enr.endpoint");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        if (runtimes != null) {
            var enr = runtimes.info(eu.kalafatic.evocode.config.provider.EnrProvider
                    .DEFAULT_PROVIDER_ID);
            if (enr.isPresent() && enr.get().endpoint() != null
                    && !enr.get().endpoint().isBlank()) {
                return enr.get().endpoint();
            }
        }
        return null;
    }

    /** Injects the independent EVO-Code system configuration service. */
    public void setSystemConfigSupplier(Supplier<EvoCodeConfigurationService> supplier) {
        this.systemConfigSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the unified CLEAN service (single shared implementation for all surfaces). */
    public void setCleanupSupplier(Supplier<CleanupService> supplier) {
        this.cleanupSupplier = supplier == null ? () -> null : supplier;
    }

    /** Authorization: bearer token required only when a server token is configured. */
    public boolean isAuthorized(String authorizationHeader) {
        var expected = configuration.getSecret("server.authToken");
        if (expected.isEmpty()) {
            return true; // development mode: loopback without a token
        }
        String token = expected.get();
        return authorizationHeader != null
                && authorizationHeader.strip().equals("Bearer " + token);
    }

    /** Records the actually bound HTTP port (set by the server activator after start). */
    public void setHttpPortActual(int port, String bindAddress) {
        this.httpPortActual = port;
        this.httpPortBindAddress = bindAddress == null ? "" : bindAddress;
    }

    /**
     * Registers the graceful-shutdown action invoked by {@code POST /api/v1/server/shutdown}.
     * Set by the owning runtime (headless application) after wiring; when unset the
     * endpoint acknowledges but does not terminate the process.
     */
    public void setShutdownAction(Runnable action) {
        this.shutdownAction = action;
    }

    /** Injects the durable change-set store for the /changesets API. */
    public void setChangeSetSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.ChangeSetService> supplier) {
        this.changeSetSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable verification store for the /verifications API. */
    public void setVerificationSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.VerificationService> supplier) {
        this.verificationSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable event log for the /events replay API. */
    public void setEventLogSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.persistence.events.EventLog> supplier) {
        this.eventLogSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable process store for the process-intelligence API. */
    public void setProcessSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.ProcessService> supplier) {
        this.processSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable handoff store for the /handoffs API. */
    public void setHandoffSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.HandoffService> supplier) {
        this.handoffSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable build/test result store for the /builds API. */
    public void setBuildResultSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.BuildResultService> supplier) {
        this.buildResultSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable delegation store for the /delegations API. */
    public void setDelegationSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.DelegationService> supplier) {
        this.delegationSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable experience store (human-acceptance learning). */
    public void setExperienceSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.ExperienceService> supplier) {
        this.experienceSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable intervention store (interactive collaboration). */
    public void setInterventionSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.InterventionService> supplier) {
        this.interventionSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the intervention processor (classify + decide). */
    public void setInterventionProcessorSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.harness.intervention.InterventionProcessor> supplier) {
        this.interventionProcessorSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable candidate store (evolutionary execution). */
    public void setCandidateSupplier(
            java.util.function.Supplier<eu.kalafatic.evocode.core.service.CandidateService> supplier) {
        this.candidateSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable attachment authority (structured inference input). */
    public void setAttachmentSupplier(Supplier<AttachmentService> supplier) {
        this.attachmentSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable adaptive intelligence store (strategy/opportunity/budget views). */
    public void setIntelligenceSupplier(java.util.function.Supplier<
            eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService> supplier) {
        this.intelligenceSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the shared desktop automation service for read-only WYSIWYG views. */
    public void setDesktopSupplier(java.util.function.Supplier<
            eu.kalafatic.evocode.harness.desktop.DesktopAutomationService> supplier) {
        this.desktopSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the read-only Control Room observability service. */
    public void setControlRoom(ControlRoomService controlRoom) {
        this.controlRoom = controlRoom;
    }

    /** Injects the Engineering Task Orchestration (ETO) service. */
    public void setEtoSupplier(Supplier<EtoOrchestrator> supplier) {
        this.etoSupplier = supplier == null ? () -> null : supplier;
    }

    /** Opens an SSE stream for one session (or all events when sessionId is null). */
    public InputStream openEventStream(String sessionId) {
        return sseHub.open(sessionId);
    }

    /**
     * Opens an SSE stream, first replaying durable events after the given
     * {@code Last-Event-ID} (standard reconnection), then continuing with live events.
     */
    public InputStream openEventStream(String sessionId, long lastEventId) {
        return sseHub.open(sessionId, lastEventId);
    }

    /** Dispatch result: HTTP status + JSON body. */
    public record ApiPayload(int status, String body) {
    }

    public ApiPayload dispatch(String method, String path, NanoHTTPD.IHTTPSession session) {
        String normalized = path.startsWith("/health")
                ? API + "/health" : path;
        try {
            if (method.equals("GET") && normalized.equals(API + "/health")) {
                return payload(health());
            }
            if (!normalized.startsWith(API)) {
                throw new NotFoundException("Unknown route: " + path);
            }
            String route = normalized.substring(API.length());
            String[] parts = route.split("/");
            // route: ["", "workspaces", ...]
            if (parts.length >= 2 && parts[1].equals("status")) {
                return payload(requireGet(method, status()));
            }
            if (parts.length >= 2 && parts[1].equals("workspaces")) {
                return payload(handleWorkspaces(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("filesystem")) {
                return payload(handleFilesystem(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("sessions")) {
                return payload(handleSessions(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("attachments")) {
                return payload(handleAttachments(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("profiles")) {
                return payload(handleProfiles(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("reviews")) {
                return payload(handleReviews(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("providers")) {
                return payload(handleProviders(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("runtimes")) {
                return payload(handleRuntimes(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("inference")) {
                return payload(handleInference(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("harnesses")) {
                return payload(handleHarnesses(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("ports")) {
                return payload(requireGet(method, ports()));
            }
            if (parts.length >= 2 && parts[1].equals("server")) {
                return payload(handleServer(method, parts));
            }
            if (parts.length >= 2 && parts[1].equals("agents")) {
                return payload(handleAgents(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("config")) {
                return handleSystemConfiguration(method, parts, session);
            }
            if (parts.length >= 2 && parts[1].equals("clean")) {
                return handleClean(method, parts, session);
            }
            if (parts.length >= 2 && parts[1].equals("models")) {
                return payload(handleModels(method, parts, session));
            }
            if (parts.length >= 2 && parts[1].equals("desktop")) {
                return payload(requireGet(method, desktop(parts, session)));
            }
            if (parts.length >= 2 && parts[1].equals("tools")) {
                if (parts.length == 4 && parts[3].equals("execute") && method.equals("POST")) {
                    return payload(executeTool(parts[2], session));
                }
                return payload(requireGet(method, tools()));
            }
            if (parts.length >= 2 && parts[1].equals("controlroom")) {
                return payload(handleControlRoom(method, parts));
            }
            if (parts.length >= 2 && parts[1].equals("eto")) {
                return payload(handleEto(method, parts, session));
            }
            throw new NotFoundException("Unknown route: " + path);
        } catch (NotFoundException e) {
            return errorPayload(404, "NOT_FOUND", e.getMessage(), false);
        } catch (eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException e) {
            int status = switch (e.code()) {
                case "PERMISSION_DENIED", "APPROVAL_REQUIRED", "CONFIRMATION_REQUIRED",
                        "SEMANTIC_CONFIRMATION_REQUIRED" -> 403;
                case "WINDOW_NOT_FOUND", "ELEMENT_NOT_FOUND", "STALE_ELEMENT_REFERENCE",
                        "APPLICATION_NOT_FOUND" -> 404;
                case "DESKTOP_UNAVAILABLE", "ACCESSIBILITY_UNAVAILABLE",
                        "SCREENSHOT_FAILED", "INPUT_UNAVAILABLE",
                        "WINDOW_MANAGEMENT_UNAVAILABLE", "CLIPBOARD_UNAVAILABLE" -> 503;
                case "OPERATION_TIMEOUT" -> 504;
                default -> 400;
            };
            return errorPayload(status, e.code(), e.getMessage(), false);
        } catch (ProviderException e) {
            return errorPayload(503, "UPSTREAM_UNAVAILABLE", e.getMessage(), true);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return errorPayload(400, "VALIDATION_FAILED", e.getMessage(), false);
        } catch (eu.kalafatic.evocode.core.service.InvalidStateTransitionException e) {
            return errorPayload(409, "CONFLICT", e.getMessage(), false);
        } catch (Exception e) {
            return errorPayload(500, "INTERNAL_ERROR", e.getClass().getSimpleName() + ": "
                    + e.getMessage(), false);
        }
    }


    // ---- unified CLEAN ----

    private ApiPayload handleClean(String method, String[] parts,
                                   NanoHTTPD.IHTTPSession session) throws IOException {
        CleanupService service = cleanupSupplier.get();
        if (service == null) {
            throw new IllegalStateException("CLEAN service is unavailable");
        }
        String sub = parts.length > 2 ? parts[2] : "";
        switch (sub) {
            case "preview" -> {
                if (!"GET".equals(method) && !"POST".equals(method)) {
                    throw new IllegalArgumentException("Only GET/POST supported for /api/v1/clean/preview");
                }
                String scopeValue = null;
                if ("POST".equals(method)) {
                    JsonNode body = parseBody(session);
                    scopeValue = body.path("scope").asText(null);
                }
                if (scopeValue == null || scopeValue.isBlank()) {
                    Map<String, List<String>> query = session.getParameters();
                    if (query != null && query.get("scope") != null
                            && !query.get("scope").isEmpty()) {
                        scopeValue = query.get("scope").get(0);
                    }
                }
                CleanupScope scope = CleanupScope.parse(scopeValue);
                return payload(cleanupPreviewJson(service.preview(scope)));
            }
            case "execute" -> {
                if (!"POST".equals(method) && !"PUT".equals(method)) {
                    throw new IllegalArgumentException("Only POST/PUT supported for /api/v1/clean/execute");
                }
                JsonNode body = parseBody(session);
                String operationId = body.path("operationId").asText(
                        body.path("previewId").asText(""));
                if (operationId.isBlank()) {
                    throw new IllegalArgumentException("Field 'operationId' is required");
                }
                boolean confirmed = body.path("confirm").asBoolean(false)
                        || body.path("confirmed").asBoolean(false);
                boolean force = body.path("force").asBoolean(false)
                        || body.path("forceDelete").asBoolean(false)
                        || body.path("force_delete").asBoolean(false);
                CleanupScope scope = body.hasNonNull("scope")
                        && !body.path("scope").asText("").isBlank()
                        ? CleanupScope.parse(body.path("scope").asText("")) : null;
                CleanupExecutionResult result = service.execute(operationId, scope, confirmed,
                        force);
                return payload(cleanupResultJson(result));
            }
            case "manifests" -> {
                if (!"GET".equals(method)) {
                    throw new IllegalArgumentException("Only GET supported for /api/v1/clean/manifests");
                }
                if (parts.length == 3) {
                    return payload(cleanupManifestsJson(service.listManifests()));
                }
                if (parts.length == 4) {
                    java.util.Optional<String> raw = service.readManifest(parts[3]);
                    if (raw.isEmpty()) {
                        throw new NotFoundException("Unknown CLEAN manifest: " + parts[3]);
                    }
                    return new ApiPayload(200, raw.get());
                }
                throw new NotFoundException("Unknown CLEAN manifests route");
            }
            default -> throw new NotFoundException("Unknown CLEAN route: /clean/" + sub);
        }
    }

    private String cleanupPreviewJson(CleanupPreview preview) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("application", preview.application());
        root.put("operationId", preview.operationId());
        root.put("generatedAt", preview.generatedAt().toString());
        root.put("scope", preview.scope().name());
        root.put("settingsRetention", preview.settingsRetention());
        root.put("planHash", preview.planHash());
        root.put("forceSupported", true);
        ArrayNode categories = root.putArray("categories");
        for (CleanupCategorySummary summary : preview.categories()) {
            ObjectNode cat = categories.addObject();
            cat.put("category", summary.category().name());
            cat.put("found", summary.found());
            cat.put("retained", summary.retained());
            cat.put("toDelete", summary.toDelete());
            cat.put("blocked", summary.blocked());
            cat.put("excluded", summary.excluded());
            ArrayNode items = cat.putArray("items");
            for (CleanupItem item : summary.items()) {
                items.add(cleanupItemJson(item));
            }
        }
        return mapper.writeValueAsString(root);
    }

    private ObjectNode cleanupItemJson(CleanupItem item) {
        ObjectNode node = mapper.createObjectNode();
        node.put("category", item.category().name());
        node.put("subCategory", item.subCategory() == null ? "" : item.subCategory());
        node.put("id", item.id());
        node.put("objectId", item.id());
        node.put("location", item.location() == null ? "" : item.location());
        node.put("originalStorageLocation", item.location() == null ? "" : item.location());
        node.put("sizeBytes", item.sizeBytes());
        node.put("updatedAtMillis", item.updatedAtMillis());
        node.put("action", item.action().name());
        node.put("reason", item.reason() == null ? "" : item.reason());
        return node;
    }

    private String cleanupResultJson(CleanupExecutionResult result) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("operationId", result.operationId());
        root.put("application", result.application());
        root.put("executedAt", result.executedAt().toString());
        root.put("status", result.status());
        root.put("manifestPath", result.manifestPath() == null ? "" : result.manifestPath());
        ArrayNode items = root.putArray("items");
        for (CleanupItemResult item : result.items()) {
            ObjectNode node = items.addObject();
            node.put("category", item.category().name());
            node.put("subCategory", item.subCategory() == null ? "" : item.subCategory());
            node.put("id", item.id());
            node.put("objectId", item.id());
            node.put("location", item.location() == null ? "" : item.location());
            node.put("originalStorageLocation", item.location() == null ? "" : item.location());
            node.put("action", item.action().name());
            node.put("result", item.result() == null ? "" : item.result());
            node.put("failureReason",
                    item.failureReason() == null ? "" : item.failureReason());
        }
        return mapper.writeValueAsString(root);
    }

    private String cleanupManifestsJson(List<CleanupManifestSummary> manifests)
            throws IOException {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode array = root.putArray("manifests");
        for (CleanupManifestSummary m : manifests) {
            ObjectNode node = array.addObject();
            node.put("operationId", m.operationId());
            node.put("application", m.application());
            node.put("timestamp", m.timestamp());
            node.put("status", m.status());
            node.put("manifestPath", m.manifestPath());
            node.put("toDelete", m.toDelete());
            node.put("failed", m.failed());
        }
        return mapper.writeValueAsString(root);
    }

    // ---- independent EVO-Code system configuration ----

    private ApiPayload handleSystemConfiguration(String method, String[] parts,
                                                 NanoHTTPD.IHTTPSession session) throws IOException {
        EvoCodeConfigurationService service = systemConfigSupplier.get();
        if (service == null) {
            throw new IllegalStateException("EVO-Code configuration service is unavailable");
        }
        String sub = parts.length > 2 ? parts[2] : "";
        try {
            return dispatchSystemConfiguration(service, method, sub, session);
        } catch (IllegalStateException e) {
            return errorPayload(409, "CONFLICT", e.getMessage(), false);
        }
    }

    private ApiPayload dispatchSystemConfiguration(EvoCodeConfigurationService service,
                                                     String method, String sub,
                                                     NanoHTTPD.IHTTPSession session) throws IOException {
        switch (sub) {
            case "" -> {
                if ("GET".equals(method)) {
                    return payload(service.snapshotJson());
                }
                if ("PUT".equals(method) || "POST".equals(method)) {
                    JsonNode body = parseBody(session);
                    JsonNode proposed = body.has("configuration") ? body.get("configuration") : body;
                    long expected = expectedConfigRevision(body);
                    String json = service.saveJson(proposed.toString(), expected);
                    JsonNode res = mapper.readTree(json);
                    return new ApiPayload(res.path("saved").asBoolean(false) ? 200 : 422, json);
                }
                throw new IllegalArgumentException("Only GET/PUT/POST supported for /api/v1/config");
            }
            case "validate" -> {
                requireMethod(method, "POST");
                JsonNode body = parseBody(session);
                JsonNode proposed = body.has("configuration") ? body.get("configuration") : body;
                String proposedJson = proposed.isObject() && proposed.size() == 0
                        ? service.configurationJson() : proposed.toString();
                return payload(service.validateJson(proposedJson));
            }
            case "save" -> {
                requireMethod(method, "POST", "PUT");
                JsonNode body = parseBody(session);
                JsonNode proposed = body.has("configuration") ? body.get("configuration") : body;
                String json = service.saveJson(proposed.toString(), expectedConfigRevision(body));
                JsonNode res = mapper.readTree(json);
                return new ApiPayload(res.path("saved").asBoolean(false) ? 200 : 422, json);
            }
            case "reset" -> {
                requireMethod(method, "POST", "PUT");
                JsonNode body = parseBody(session);
                return payload(service.resetJson(expectedConfigRevision(body)));
            }
            case "export" -> {
                requireMethod(method, "GET");
                return payload(service.exportJson());
            }
            case "import" -> {
                requireMethod(method, "POST");
                JsonNode body = parseBody(session);
                JsonNode imported = body.has("configuration") ? body.get("configuration") : body;
                String json = service.importJson(imported.toString(), expectedConfigRevision(body));
                JsonNode res = mapper.readTree(json);
                return new ApiPayload(res.path("saved").asBoolean(false) ? 200 : 422, json);
            }
            case "backups" -> {
                requireMethod(method, "GET");
                return payload(service.backupsJson());
            }
            case "rollback" -> {
                requireMethod(method, "POST");
                JsonNode body = parseBody(session);
                String id = body.path("backupId").asText(body.path("id").asText(""));
                return payload(service.rollbackJson(id));
            }
            case "diagnostics" -> {
                requireMethod(method, "GET");
                return payload(service.diagnosticsJson());
            }
            case "effective" -> {
                requireMethod(method, "GET");
                return payload(service.effectiveJson());
            }
            case "negotiate" -> {
                requireMethod(method, "POST", "GET");
                JsonNode body = parseBody(session);
                return payload(service.negotiateJson(body.toString()));
            }
            default -> throw new NotFoundException("Unknown configuration route: /config/" + sub);
        }
    }

    private static long expectedConfigRevision(JsonNode body) {
        if (body != null && body.has("expectedRevision")) return body.get("expectedRevision").asLong(-1);
        if (body != null && body.get("configuration") != null
                && body.get("configuration").has("revision")) {
            return body.get("configuration").get("revision").asLong(-1);
        }
        if (body != null && body.has("revision")) return body.get("revision").asLong(-1);
        return -1;
    }

    private static void requireMethod(String actual, String... allowed) {
        for (String candidate : allowed) {
            if (candidate.equals(actual)) return;
        }
        throw new IllegalArgumentException("Method " + actual + " not allowed");
    }

    // ---- filesystem browsing (server-side folder picker) ----

    private String handleFilesystem(String method, String[] parts,
                                    NanoHTTPD.IHTTPSession session) throws IOException {
        if (parts.length == 3 && parts[2].equals("directory") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String value = body.path("path").asText("");
            if (value.isBlank()) {
                throw new IllegalArgumentException("Field 'path' is required");
            }
            Path dir;
            try {
                dir = FilesystemBrowser.createDirectory(value);
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot create folder '" + value
                        + "': " + e.getMessage());
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("path", dir.toString());
            node.put("created", true);
            return ok(node);
        }
        if (parts.length != 2 || !method.equals("GET")) {
            throw new NotFoundException("Unknown route segment");
        }
        String requested = session.getParms().get("path");
        Path dir;
        try {
            dir = requested == null || requested.isBlank()
                    ? Path.of(System.getProperty("user.home", "."))
                    : FilesystemBrowser.expand(requested);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid folder path: " + requested);
        }
        FilesystemBrowser.Listing listing;
        try {
            listing = FilesystemBrowser.list(dir);
        } catch (AccessDeniedException e) {
            throw new IllegalArgumentException("Cannot browse folder '" + dir
                    + "': permission denied");
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot browse folder '" + dir
                    + "': " + e.getMessage());
        }

        ObjectNode node = mapper.createObjectNode();
        node.put("path", listing.path().toString());
        node.put("parent", listing.parent() != null ? listing.parent().toString() : "");
        node.put("home", listing.home());
        ArrayNode roots = node.putArray("roots");
        addBrowseRoot(roots, "Home", System.getProperty("user.home"));
        addBrowseRoot(roots, "Working directory", System.getProperty("user.dir"));
        addBrowseRoot(roots, "EVO-Code data",
                configuration.getConfiguration().dataDir() == null ? null
                        : configuration.getConfiguration().dataDir().toString());
        addBrowseRoot(roots, "Workspaces",
                configuration.getConfiguration().workspacesDir() == null ? null
                        : configuration.getConfiguration().workspacesDir().toString());
        addBrowseRoot(roots, "Filesystem", "/");

        ArrayNode entries = node.putArray("entries");
        for (FilesystemBrowser.Entry entry : listing.entries()) {
            ObjectNode item = entries.addObject();
            item.put("name", entry.name());
            item.put("path", entry.path());
            item.put("hidden", entry.hidden());
        }
        node.put("truncated", listing.truncated());
        return ok(node);
    }

    private static void addBrowseRoot(ArrayNode roots, String name, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        Path candidate = Path.of(path).toAbsolutePath().normalize();
        if (!Files.isDirectory(candidate)) {
            return;
        }
        ObjectNode root = roots.addObject();
        root.put("name", name);
        root.put("path", candidate.toString());
    }

    private static Path expandPath(String value) {
        return FilesystemBrowser.expand(value);
    }

    private static void requireExistingDirectory(Path path, String label) {
        FilesystemBrowser.requireDirectory(path, label);
    }

    // ---- control room (read-only observability) ----

    private String handleControlRoom(String method, String[] parts) {
        if (!method.equals("GET")) {
            throw new NotFoundException("Use GET");
        }
        if (controlRoom == null) {
            throw new IllegalStateException("Control Room observability is not available");
        }
        if (parts.length == 3 && parts[2].equals("health")) {
            return controlRoom.healthJson();
        }
        if (parts.length == 3 && parts[2].equals("candidates")) {
            return controlRoom.candidatesJson();
        }
        if (parts.length == 3 && parts[2].equals("adaptive")) {
            return controlRoom.adaptiveIntelligenceJson();
        }
        if (parts.length == 3 && parts[2].equals("bottlenecks")) {
            return controlRoom.bottlenecksJson();
        }
        if (parts.length == 3 && parts[2].equals("experience")) {
            return controlRoom.experienceJson();
        }
        if (parts.length == 3 && parts[2].equals("agents")) {
            return controlRoom.agentsJson();
        }
        if (parts.length == 3 && parts[2].equals("quality")) {
            return controlRoom.qualityJson();
        }
        if (parts.length == 3 && parts[2].equals("performance")) {
            return controlRoom.performanceJson();
        }
        if (parts.length == 3 && parts[2].equals("timeline")) {
            return controlRoom.timelineJson(200);
        }
        throw new NotFoundException("Unknown route segment");
    }

    // ---- workspaces ----

    private String handleWorkspaces(String method, String[] parts,
                                    NanoHTTPD.IHTTPSession session) throws IOException {
        WorkspaceService workspaces = workspaceSupplier.get();
        if (parts.length == 2) {
            if (method.equals("GET")) {
                ArrayNode array = mapper.createArrayNode();
                for (var ws : workspaces.listWorkspaces()) {
                    array.add(workspaceNode(ws));
                }
                return ok(array);
            }
            if (method.equals("POST")) {
                JsonNode body = parseBody(session);
                String name = body.path("name").asText("");
                String rootPath = body.path("rootPath").asText(null);
                if (name.isBlank()) {
                    throw new IllegalArgumentException("Field 'name' is required");
                }
                if (rootPath == null || rootPath.isBlank()) {
                    throw new IllegalArgumentException("Field 'rootPath' is required: choose "
                            + "or create a server-side folder");
                }
                Path root = expandPath(rootPath);
                requireExistingDirectory(root, "Workspace root folder");
                var ws = workspaces.createWorkspace(name, WorkspaceMode.LOCAL,
                        root.toString());
                return ok(workspaceNode(ws));
            }
        }
        if (parts.length == 3 && method.equals("GET")) {
            var ws = workspaces.getWorkspace(parts[2])
                    .orElseThrow(() -> new NotFoundException("Unknown workspace"));
            return ok(workspaceNode(ws));
        }
        if (parts.length == 3 && method.equals("DELETE")) {
            SessionService sessions = sessionSupplier.get();
            for (var workspaceSession : sessions.listSessions(parts[2])) {
                if (sessionExecutor != null) {
                    sessionExecutor.cancel(workspaceSession.getId());
                }
            }
            workspaces.deleteWorkspace(parts[2]);
            ObjectNode node = mapper.createObjectNode();
            node.put("id", parts[2]);
            node.put("deleted", true);
            return ok(node);
        }
        if (parts.length == 4 && parts[3].equals("rename") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String name = body.path("name").asText("");
            if (name.isBlank()) {
                throw new IllegalArgumentException("Field 'name' is required");
            }
            return ok(workspaceNode(workspaces.renameWorkspace(parts[2], name)));
        }
        if (parts.length == 4 && parts[3].equals("root") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String rootPath = body.path("rootPath").asText(null);
            if (rootPath == null || rootPath.isBlank()) {
                throw new IllegalArgumentException("Field 'rootPath' is required");
            }
            Path root = expandPath(rootPath);
            requireExistingDirectory(root, "Workspace root folder");
            return ok(workspaceNode(workspaces.setRootPath(parts[2], root.toString())));
        }
        if (parts.length == 4 && parts[3].equals("repositories")) {
            if (method.equals("POST")) {
                JsonNode body = parseBody(session);
                String name = body.path("name").asText("");
                String localPath = body.path("localPath").asText("");
                if (name.isBlank() || localPath.isBlank()) {
                    throw new IllegalArgumentException("Fields 'name' and 'localPath' are required");
                }
                RepositoryRef repository = new RepositoryRef(UUID.randomUUID().toString(),
                        name, localPath, body.path("remoteUrl").asText(null),
                        body.path("branch").asText(""),
                        body.path("accessPolicy").asText("READ_WRITE")
                                .equals("READ_ONLY")
                                ? RepositoryAccessPolicy.READ_ONLY
                                : RepositoryAccessPolicy.READ_WRITE,
                        Instant.now());
                return ok(workspaceNode(workspaces.addRepository(parts[2], repository)));
            }
            if (method.equals("GET")) {
                var ws = workspaces.getWorkspace(parts[2])
                        .orElseThrow(() -> new NotFoundException("Unknown workspace"));
                return ok(workspaceNode(ws));
            }
        }
        if (parts.length == 5 && parts[3].equals("repositories") && method.equals("DELETE")) {
            return ok(workspaceNode(workspaces.removeRepository(parts[2], parts[4])));
        }
        if (parts.length == 6 && parts[3].equals("repositories")) {
            return repositoryOperation(workspaces, parts[2], parts[4], parts[5], method,
                    session);
        }
        if (parts.length == 4 && parts[3].equals("tree") && method.equals("GET")) {
            return tree(workspaces, parts[2], session);
        }
        if (parts.length == 4 && parts[3].equals("files") && method.equals("GET")) {
            return readFile(workspaces, parts[2], session);
        }
        throw new NotFoundException("Unknown route segment");
    }

    // ---- sessions ----

    private String handleSessions(String method, String[] parts,
                                  NanoHTTPD.IHTTPSession session) throws IOException {
        SessionService sessions = sessionSupplier.get();
        if (parts.length == 2) {
            if (method.equals("GET")) {
                String workspaceId = session.getParms().get("workspaceId");
                ArrayNode array = mapper.createArrayNode();
                if (workspaceId != null) {
                    for (var s : sessions.listSessions(workspaceId)) {
                        array.add(sessionNode(s));
                    }
                } else {
                    for (var ws : workspaceSupplier.get().listWorkspaces()) {
                        for (var s : sessions.listSessions(ws.id())) {
                            array.add(sessionNode(s));
                        }
                    }
                }
                return ok(array);
            }
            if (method.equals("POST")) {
                JsonNode body = parseBody(session);
                String workspaceId = body.path("workspaceId").asText(null);
                if (workspaceId == null) {
                    throw new IllegalArgumentException("Field 'workspaceId' is required");
                }
                AgentRole role = null;
                String roleText = body.path("agentRole").asText(null);
                if (roleText != null && !roleText.isBlank()) {
                    try {
                        role = AgentRole.valueOf(roleText);
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("Unknown agentRole: " + roleText);
                    }
                }
                Map<String, String> metadata = new java.util.LinkedHashMap<>();
                JsonNode metadataNode = body.path("metadata");
                if (metadataNode.isObject()) {
                    metadataNode.fields().forEachRemaining(entry -> {
                        if (entry.getValue() != null && !entry.getValue().isNull()) {
                            metadata.put(entry.getKey(), entry.getValue().asText());
                        }
                    });
                }
                Integer requestedPressure = body.has("evolutionPressure")
                        || body.has("evolution.pressure")
                        ? parseIntOrNull(body.has("evolutionPressure")
                                ? body.path("evolutionPressure")
                                : body.path("evolution.pressure")) : null;
                if (requestedPressure != null) {
                    metadata.put("evolution.pressure",
                            String.valueOf(Math.max(0, Math.min(100, requestedPressure))));
                }
                var created = sessions.createSession(new SessionService.CreateSessionRequest(
                        body.path("title").asText(null), workspaceId,
                        body.path("providerId").asText(null),
                        body.path("modelId").asText(null), role,
                        metadata.isEmpty() ? null : metadata));
                bindAgent(created, body.path("agentId").asText(null));
                bindProfile(created, body.path("profileId").asText(null));
                return ok(sessionNode(created));
            }
        }
        if (parts.length == 3 && method.equals("GET")) {
            return ok(sessionNode(requireSession(sessions, parts[2])));
        }
        if (parts.length == 4 && parts[3].equals("rename") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String title = body.path("title").asText(null);
            if (title == null || title.isBlank()) {
                throw new IllegalArgumentException("Field 'title' is required");
            }
            return ok(sessionNode(sessions.renameSession(parts[2], title)));
        }
        if (parts.length == 3 && method.equals("DELETE")) {
            if (sessionExecutor != null) {
                sessionExecutor.cancel(parts[2]);
            }
            sessions.deleteSession(parts[2]);
            ObjectNode node = mapper.createObjectNode();
            node.put("id", parts[2]);
            node.put("deleted", true);
            return ok(node);
        }
        if (parts.length == 4 && parts[3].equals("start") && method.equals("POST")) {
            if (sessionExecutor == null) {
                throw new IllegalStateException("Execution engine is not available");
            }
            JsonNode body = parseBody(session);
            String providerId = body.path("providerId").asText(null);
            String modelId = body.path("modelId").asText(null);
            eu.kalafatic.evocode.core.model.Session target = requireSession(sessions, parts[2]);
            if (body.has("evolutionPressure") || body.has("evolution.pressure")) {
                Integer p = parseIntOrNull(body.has("evolutionPressure")
                        ? body.path("evolutionPressure") : body.path("evolution.pressure"));
                if (p != null) {
                    sessions.updateMetadata(parts[2], java.util.Map.of("evolution.pressure",
                            String.valueOf(Math.max(0, Math.min(100, p)))));
                }
            }
            bindAgentIfChanged(target, body.path("agentId").asText(null));
            bindProfileIfChanged(target, body.path("profileId").asText(null));
            java.util.List<String> blockedTools = new java.util.ArrayList<>();
            JsonNode blockedNode = body.path("blockedTools");
            if (blockedNode.isArray()) {
                blockedNode.forEach(node -> blockedTools.add(node.asText("")));
            }
            if (!blockedTools.isEmpty()) {
                sessionExecutor.setBlockedTools(parts[2], blockedTools);
            }
            if (hasContextFields(body)) {
                StructuredInput input = StructuredInputJson.parse(body.toString());
                StructuredInput resolved = new StructuredInput(input.text(),
                        resolveAttachments(input.attachments(), parts[2]),
                        input.quotes(), input.comments());
                if (resolved.isEmpty()) {
                    throw new IllegalArgumentException("The submission is empty: enter a "
                            + "prompt or add a quote, comment or attachment");
                }
                sessionExecutor.submit(parts[2], resolved, providerId, modelId);
            } else {
                String task = body.path("task").asText(null);
                if (task == null || task.isBlank()) {
                    task = body.path("text").asText(null);
                }
                if (task == null || task.isBlank()) {
                    throw new IllegalArgumentException("Field 'task' or 'text' is required");
                }
                sessionExecutor.submit(parts[2], task, providerId, modelId);
            }
            return ok(statusNode("accepted", "Execution submitted"));
        }
        if (parts.length == 4 && parts[3].equals("cancel") && method.equals("POST")) {
            if (sessionExecutor == null) {
                throw new IllegalStateException("Execution engine is not available");
            }
            sessionExecutor.cancel(parts[2]);
            return ok(statusNode("accepted", "Cancellation requested"));
        }
        if (parts.length == 4 && parts[3].equals("resume") && method.equals("POST")) {
            if (sessionExecutor == null) {
                throw new IllegalStateException("Execution engine is not available");
            }
            sessionExecutor.resume(parts[2]);
            return ok(statusNode("accepted", "Resume submitted"));
        }
        if (parts.length == 4 && parts[3].equals("messages") && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            for (var message : sessions.listMessages(parts[2])) {
                ObjectNode node = array.addObject();
                node.put("id", message.id());
                node.put("role", message.role().name());
                node.put("content", message.content());
                node.put("sequence", message.sequence());
                node.put("timestamp", message.timestamp().toString());
                if (message.hasMetadata()) {
                    try {
                        node.set("metadata", mapper.readTree(message.metadataJson()));
                    } catch (IOException e) {
                        node.put("metadata", message.metadataJson());
                    }
                }
            }
            return ok(array);
        }
        if (parts.length == 4 && parts[3].equals("context") && method.equals("POST")) {
            return ingestPlatformContext(sessions, parts[2], session);
        }
        if (parts.length == 4 && parts[3].equals("reviews") && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            for (var review : reviewSupplier.get().reviewsOf(parts[2])) {
                array.add(reviewNode(review));
            }
            return ok(array);
        }
        if (parts.length == 4 && parts[3].equals("changes") && method.equals("GET")) {
            return changes(sessions, parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("toolcalls") && method.equals("GET")) {
            var toolEngine = toolEngineSupplier.get();
            if (toolEngine == null) {
                throw new IllegalStateException("Tool engine is not available");
            }
            ArrayNode array = mapper.createArrayNode();
            for (var call : toolEngine.callsOf(parts[2])) {
                ObjectNode node = array.addObject();
                node.put("id", call.id());
                node.put("toolName", call.toolName());
                node.put("state", call.state().name());
                node.put("errorMessage", call.errorMessage() != null
                        ? call.errorMessage() : "");
                node.put("startedAt", call.startedAt() != null
                        ? call.startedAt().toString() : "");
                node.put("completedAt", call.completedAt() != null
                        ? call.completedAt().toString() : "");
                node.put("argumentsJson", call.argumentsJson() != null
                        ? call.argumentsJson() : "");
                node.put("resultJson", call.resultJson() != null
                        ? call.resultJson() : "");
            }
            return ok(array);
        }
        if (parts.length == 4 && parts[3].equals("changesets") && method.equals("GET")) {
            return persistedChangeSets(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("verifications") && method.equals("GET")) {
            return verifications(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("events") && method.equals("GET")) {
            return replayEvents(parts[2], session);
        }
        if (parts.length == 4 && parts[3].equals("process") && method.equals("GET")) {
            return processState(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("strategies") && method.equals("GET")) {
            return strategies(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("decisions") && method.equals("GET")) {
            return decisions(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("handoffs") && method.equals("GET")) {
            return handoffs(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("builds") && method.equals("GET")) {
            return builds(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("delegations") && method.equals("GET")) {
            return delegations(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("interventions") && method.equals("GET")) {
            return interventions(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("interventions") && method.equals("POST")) {
            return submitIntervention(parts[2], session);
        }
        if (parts.length == 4 && parts[3].equals("candidates") && method.equals("GET")) {
            return candidates(parts[2]);
        }
        if (parts.length == 4 && parts[3].equals("intelligence") && method.equals("GET")) {
            requireSession(sessions, parts[2]);
            return intelligence(parts[2]);
        }
        throw new NotFoundException("Unknown route segment");
    }

    // ---- attachments ----

    /**
     * Attachment upload/read/delete. Uploads are JSON ({@code filename},
     * {@code mimeType}, {@code contentBase64}, optional {@code sessionId}); the browser
     * validates size before reading, so arbitrary large files are never loaded.
     */
    private String handleAttachments(String method, String[] parts,
                                     NanoHTTPD.IHTTPSession session) throws IOException {
        AttachmentService attachments = requireAttachments();
        if (parts.length == 2 && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String filename = body.path("filename").asText(null);
            if (filename == null || filename.isBlank()) {
                throw new IllegalArgumentException("Field 'filename' is required");
            }
            String sessionId = body.path("sessionId").asText(null);
            if (sessionId != null && !sessionId.isBlank()) {
                requireSession(sessionSupplier.get(), sessionId);
            } else {
                sessionId = null;
            }
            String encoded = body.path("contentBase64").asText("");
            int comma = encoded.indexOf(',');
            if (encoded.startsWith("data:") && comma >= 0) {
                encoded = encoded.substring(comma + 1);
            }
            if (encoded.isBlank()) {
                throw new IllegalArgumentException("Field 'contentBase64' is required");
            }
            if (encoded.length() > (long) AttachmentService.MAX_ATTACHMENT_BYTES * 2) {
                throw new IllegalArgumentException("Attachment exceeds the "
                        + (AttachmentService.MAX_ATTACHMENT_BYTES / (1024 * 1024))
                        + " MiB limit");
            }
            byte[] content;
            try {
                content = Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid base64 attachment content");
            }
            ContentAttachment stored = attachments.store(sessionId, filename,
                    body.path("mimeType").asText(null), content);
            return ok(attachmentNode(stored));
        }
        if (parts.length == 3 && (method.equals("GET") || method.equals("DELETE"))) {
            String id = parts[2];
            if (method.equals("DELETE")) {
                attachments.delete(id);
                ObjectNode node = mapper.createObjectNode();
                node.put("id", id);
                node.put("deleted", true);
                return ok(node);
            }
            ContentAttachment attachment = attachments.find(id)
                    .orElseThrow(() -> new NotFoundException("Unknown attachment: " + id));
            return ok(attachmentNode(attachment));
        }
        throw new NotFoundException("Unknown route segment");
    }

    /** True when the body carries any contextual element (quotes/comments/attachments). */
    private static boolean hasContextFields(JsonNode body) {
        return body != null
                && ((body.path("quotes").isArray() && body.path("quotes").size() > 0)
                || (body.path("comments").isArray() && body.path("comments").size() > 0)
                || (body.path("attachments").isArray()
                        && body.path("attachments").size() > 0));
    }

    private AttachmentService requireAttachments() {
        AttachmentService service = attachmentSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Attachment service is not available");
        }
        return service;
    }

    /**
     * Resolves stored image attachments to base64 data URLs for providers with image-input
     * support. Text and non-image attachments are never inlined as images. A size/count
     * bound keeps arbitrarily large images out of the request.
     */
    private List<String> resolveImages(List<ContentAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        List<String> images = new ArrayList<>();
        int remaining = 8;
        for (ContentAttachment attachment : attachments) {
            if (remaining <= 0) {
                break;
            }
            if (!attachment.available() || attachment.mimeType() == null
                    || !attachment.mimeType().startsWith("image/")
                    || attachment.storageRef().isBlank()) {
                continue;
            }
            try {
                byte[] bytes = Files.readAllBytes(Path.of(attachment.storageRef()));
                if (bytes.length > 8 * 1024 * 1024) {
                    continue;
                }
                images.add("data:" + attachment.mimeType() + ";base64,"
                        + Base64.getEncoder().encodeToString(bytes));
                remaining--;
            } catch (IOException e) {
                // unreadable image: skip rather than fail the whole turn
            }
        }
        return images;
    }

    private ObjectNode attachmentNode(ContentAttachment attachment) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", attachment.id());
        node.put("sessionId", attachment.sessionId());
        node.put("filename", attachment.filename());
        node.put("mimeType", attachment.mimeType());
        node.put("sizeBytes", attachment.sizeBytes());
        node.put("checksum", attachment.checksum());
        node.put("status", attachment.status());
        node.put("error", attachment.error());
        node.put("hasText", attachment.hasText());
        if (attachment.hasText()) {
            String text = attachment.textContent();
            node.put("textPreview", text.length() > 500
                    ? text.substring(0, 500) + "…" : text);
        }
        node.put("createdAt", attachment.createdAt().toString());
        return node;
    }

    /**
     * Resolves attachment references to durable attachments and enforces ownership. A
     * missing, failed or foreign attachment is an explicit error — content is never
     * silently dropped.
     */
    private List<ContentAttachment> resolveAttachments(
            List<ContentAttachment> references, String sessionId) {
        if (references == null || references.isEmpty()) {
            return List.of();
        }
        AttachmentService service = requireAttachments();
        List<ContentAttachment> resolved = new ArrayList<>();
        for (ContentAttachment reference : references) {
            if (reference.id() == null || reference.id().isBlank()) {
                throw new IllegalArgumentException("Attachment reference has no id");
            }
            ContentAttachment stored = service.findForSession(reference.id(), sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("Attachment '"
                            + reference.id() + "' was not found; upload it again"));
            if (!stored.available()) {
                throw new IllegalArgumentException("Attachment '" + stored.filename()
                        + "' is not available: " + stored.error());
            }
            resolved.add(stored);
        }
        return resolved;
    }

    /** Durable event replay with cursor-based pagination. */
    private String replayEvents(String sessionId, NanoHTTPD.IHTTPSession session) {        var eventLog = eventLogSupplier.get();
        if (eventLog == null) {
            throw new IllegalStateException("Event log is not available");
        }
        long after = parseLong(session.getParms().getOrDefault("after", "0"), 0);
        int limit = (int) Math.min(Math.max(
                parseLong(session.getParms().getOrDefault("limit", "50"), 50), 1), 500);
        var events = eventLog.replay(sessionId, after, limit);
        ObjectNode node = mapper.createObjectNode();
        node.put("sessionId", sessionId);
        ArrayNode array = node.putArray("events");
        long lastSequence = after;
        for (var event : events) {
            ObjectNode eventNode = array.addObject();
            eventNode.put("id", event.id());
            eventNode.put("sessionId", event.sessionId() != null ? event.sessionId() : "");
            eventNode.put("type", event.type());
            eventNode.put("sequence", event.sequence());
            eventNode.put("timestamp", event.timestamp().toString());
            eventNode.put("data", event.dataJson() != null ? event.dataJson() : "");
            lastSequence = event.sequence();
        }
        node.put("hasMore", events.size() == limit);
        node.put("nextSequence", events.isEmpty() ? after : lastSequence + 1);
        return ok(node);
    }

    /** Durable change sets (versions, files, diffs) of a session. */
    private String persistedChangeSets(String sessionId) {
        var service = changeSetSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Change set store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var changeSet : service.listBySession(sessionId)) {
            ObjectNode node = array.addObject();
            node.put("id", changeSet.id());
            node.put("sessionId", changeSet.sessionId());
            node.put("repositoryId", changeSet.repositoryId());
            node.put("summary", changeSet.summary() != null ? changeSet.summary() : "");
            node.put("version", changeSet.version());
            node.put("predecessorId", changeSet.predecessorId() != null
                    ? changeSet.predecessorId() : "");
            node.put("agentRunId", changeSet.agentRunId() != null
                    ? changeSet.agentRunId() : "");
            node.put("state", changeSet.state());
            node.put("createdAt", changeSet.createdAt().toString());
            ArrayNode files = node.putArray("files");
            for (var file : changeSet.files()) {
                ObjectNode fileNode = files.addObject();
                fileNode.put("path", file.path());
                fileNode.put("oldPath", file.oldPath() != null ? file.oldPath() : "");
                fileNode.put("status", file.status().name());
                fileNode.put("diff", file.diff());
            }
        }
        return ok(array);
    }

    /** Durable verification records of a session. */
    private String verifications(String sessionId) {
        var service = verificationSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Verification store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var verification : service.listBySession(sessionId)) {
            ObjectNode node = array.addObject();
            node.put("id", verification.id());
            node.put("sessionId", verification.sessionId());
            node.put("changeSetId", verification.changeSetId() != null
                    ? verification.changeSetId() : "");
            node.put("verdict", verification.verdict().name());
            node.put("evidence", verification.evidence() != null
                    ? verification.evidence() : "");
            node.put("createdAt", verification.createdAt().toString());
        }
        return ok(array);
    }

    /** Persistent process state of a session (goal, state, understanding). */
    private String processState(String sessionId) {
        var service = processSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Process store is not available");
        }
        var process = service.getProcess(sessionId);
        if (process.isEmpty()) {
            return ok(mapper.createObjectNode());
        }
        var p = process.get();
        ObjectNode node = mapper.createObjectNode();
        node.put("id", p.id());
        node.put("sessionId", p.sessionId());
        node.put("goal", p.goal());
        node.put("state", p.state());
        node.put("understanding", p.understanding() != null ? p.understanding() : "");
        node.put("currentStrategyId", p.currentStrategyId() != null
                ? p.currentStrategyId() : "");
        node.put("createdAt", p.createdAt().toString());
        node.put("updatedAt", p.updatedAt().toString());
        return ok(node);
    }

    /** Evolutionary strategies of a session's process (with lineage). */
    private String strategies(String sessionId) {
        var service = processSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Process store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        var process = service.getProcess(sessionId);
        if (process.isPresent()) {
            for (var s : service.strategiesOf(process.get().id())) {
                ObjectNode node = array.addObject();
                node.put("id", s.id());
                node.put("processId", s.processId());
                node.put("parentStrategyId", s.parentStrategyId() != null
                        ? s.parentStrategyId() : "");
                node.put("name", s.name());
                node.put("rationale", s.rationale() != null ? s.rationale() : "");
                node.put("status", s.status());
                node.put("outcome", s.outcome() != null ? s.outcome() : "");
                node.put("createdAt", s.createdAt().toString());
                node.put("updatedAt", s.updatedAt().toString());
            }
        }
        return ok(array);
    }

    /** Decision history of a session's process. */
    private String decisions(String sessionId) {
        var service = processSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Process store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        var process = service.getProcess(sessionId);
        if (process.isPresent()) {
            for (var d : service.decisionsOf(process.get().id())) {
                ObjectNode node = array.addObject();
                node.put("id", d.id());
                node.put("processId", d.processId());
                node.put("sessionId", d.sessionId() != null ? d.sessionId() : "");
                node.put("kind", d.kind());
                node.put("summary", d.summary());
                node.put("evidence", d.evidence() != null ? d.evidence() : "");
                node.put("alternatives", d.alternatives() != null ? d.alternatives() : "");
                node.put("createdAt", d.createdAt().toString());
            }
        }
        return ok(array);
    }

    /** Structured handoffs of a session. */
    private String handoffs(String sessionId) {
        var service = handoffSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Handoff store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var h : service.listBySession(sessionId)) {
            ObjectNode node = array.addObject();
            node.put("id", h.id());
            node.put("sessionId", h.sessionId());
            node.put("processId", h.processId() != null ? h.processId() : "");
            node.put("agentRunId", h.agentRunId() != null ? h.agentRunId() : "");
            node.put("objective", h.objective());
            node.put("state", h.state() != null ? h.state() : "");
            node.put("completedWork", h.completedWork());
            node.put("remainingWork", h.remainingWork() != null ? h.remainingWork() : "");
            node.put("decisions", h.decisions() != null ? h.decisions() : "");
            node.put("modifiedFiles", h.modifiedFiles());
            node.put("knownProblems", h.knownProblems() != null ? h.knownProblems() : "");
            node.put("constraints", h.constraints() != null ? h.constraints() : "");
            node.put("recommendedNextAction", h.recommendedNextAction());
            node.put("createdAt", h.createdAt().toString());
        }
        return ok(array);
    }

    /** Build/test evidence of a session. */
    private String builds(String sessionId) {
        var service = buildResultSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Build result store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var b : service.listBySession(sessionId)) {
            ObjectNode node = array.addObject();
            node.put("id", b.id());
            node.put("sessionId", b.sessionId());
            node.put("repositoryId", b.repositoryId() != null ? b.repositoryId() : "");
            node.put("agentRunId", b.agentRunId() != null ? b.agentRunId() : "");
            node.put("changeSetId", b.changeSetId() != null ? b.changeSetId() : "");
            node.put("kind", b.kind());
            node.put("command", b.command() != null ? b.command() : "");
            node.put("cwd", b.cwd() != null ? b.cwd() : "");
            node.put("outcome", b.outcome());
            node.put("exitCode", b.exitCode() != null ? b.exitCode() : 0);
            node.put("startedAt", b.startedAt().toString());
            node.put("completedAt", b.completedAt() != null ? b.completedAt().toString() : "");
        }
        return ok(array);
    }

    /** Records a human-acceptance experience item when a review is approved. */
    private void recordAcceptanceExperience(String sessionId, String approver) {
        var experience = experienceSupplier.get();
        if (experience == null) {
            return;
        }
        try {
            experience.record(new eu.kalafatic.evocode.core.model.Experience(
                    UUID.randomUUID().toString(),
                    eu.kalafatic.evocode.core.model.Experience.SUCCESS_PATTERN,
                    "session " + sessionId, "Human-approved engineering result",
                    "approved by " + (approver == null ? "user" : approver),
                    true, true, sessionId, Instant.now(), 0.5,
                    eu.kalafatic.evocode.core.model.Experience.ACCEPTANCE));
        } catch (RuntimeException e) {
            // acceptance learning is best-effort
        }
    }

    /** Durable delegated sub-agent executions of a session. */
    private String delegations(String sessionId) {
        var service = delegationSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Delegation store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var d : service.listBySession(sessionId)) {
            ObjectNode node = array.addObject();
            node.put("id", d.id());
            node.put("sessionId", d.sessionId());
            node.put("parentAgentRunId", d.parentAgentRunId() != null
                    ? d.parentAgentRunId() : "");
            node.put("role", d.role() != null ? d.role() : "");
            node.put("task", d.task() != null ? d.task() : "");
            node.put("providerId", d.providerId() != null ? d.providerId() : "");
            node.put("modelId", d.modelId() != null ? d.modelId() : "");
            node.put("state", d.state());
            node.put("dependencies", d.dependencies() != null ? d.dependencies() : "");
            node.put("ownedResources", d.ownedResources() != null ? d.ownedResources() : "");
            node.put("result", d.result() != null ? d.result() : "");
            node.put("error", d.error() != null ? d.error() : "");
            node.put("startedAt", d.startedAt() != null ? d.startedAt().toString() : "");
            node.put("completedAt", d.completedAt() != null ? d.completedAt().toString() : "");
        }
        return ok(array);
    }

    /** Durable interventions of a session. */
    private String interventions(String sessionId) {
        var service = interventionSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Intervention store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var i : service.listBySession(sessionId)) {
            array.add(interventionNode(i));
        }
        return ok(array);
    }

    /** Durable evolutionary candidates of a session. */
    private String candidates(String sessionId) {
        var service = candidateSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Candidate store is not available");
        }
        ArrayNode array = mapper.createArrayNode();
        for (var c : service.listBySession(sessionId)) {
            array.add(candidateNode(c));
        }
        return ok(array);
    }

    /** Consistent candidate serialization shared by /candidates and /intelligence. */
    private ObjectNode candidateNode(eu.kalafatic.evocode.core.model.Candidate c) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", c.id());
        node.put("sessionId", c.sessionId());
        node.put("processId", c.processId() != null ? c.processId() : "");
        node.put("round", c.round());
        node.put("parentCandidateId", c.parentCandidateId() != null
                ? c.parentCandidateId() : "");
        node.put("strategyId", c.strategyId() != null ? c.strategyId() : "");
        node.put("title", c.title() != null ? c.title() : "");
        node.put("approach", c.approach() != null ? c.approach() : "");
        node.put("worktreeRoot", c.worktreeRoot() != null ? c.worktreeRoot() : "");
        node.put("state", c.state());
        node.put("evaluation", c.evaluation() != null ? c.evaluation() : "");
        node.put("baselineRef", c.baselineRef() != null ? c.baselineRef() : "");
        node.put("generation", c.generation());
        node.put("acceptanceStatus", c.acceptanceStatus() != null
                ? c.acceptanceStatus() : "");
        node.set("parentCandidateIds", parseJsonOrString(c.parentCandidateIdsJson()));
        node.set("genome", parseJsonOrString(c.genomeJson()));
        node.set("lineage", parseJsonOrString(c.lineageHistoryJson()));
        node.set("experimentConfig", parseJsonOrString(c.experimentConfigJson()));
        node.set("resourceConsumption", parseJsonOrString(c.resourceConsumptionJson()));
        node.set("fitness", parseJsonOrString(c.fitnessJson()));
        node.put("genomeJson", c.genomeJson() != null ? c.genomeJson() : "{}");
        node.put("lineageHistoryJson", c.lineageHistoryJson() != null
                ? c.lineageHistoryJson() : "[]");
        node.put("fitnessJson", c.fitnessJson() != null ? c.fitnessJson() : "{}");
        if (c.createdAt() != null) {
            node.put("createdAt", c.createdAt().toString());
        } else {
            node.putNull("createdAt");
        }
        if (c.updatedAt() != null) {
            node.put("updatedAt", c.updatedAt().toString());
        } else {
            node.putNull("updatedAt");
        }
        return node;
    }

    private com.fasterxml.jackson.databind.JsonNode parseJsonOrString(String raw) {
        if (raw == null || raw.isBlank()) {
            return mapper.nullNode();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode parsed = mapper.readTree(raw);
            return parsed == null ? mapper.nullNode() : parsed;
        } catch (Exception e) {
            return mapper.getNodeFactory().textNode(raw);
        }
    }

    /** Submits and processes one intervention during active execution. */
    private String submitIntervention(String sessionId, NanoHTTPD.IHTTPSession session)
            throws IOException {
        requireSession(sessionSupplier.get(), sessionId);
        var service = interventionSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Intervention store is not available");
        }
        JsonNode body = parseBody(session);
        String kind = body.path("kind").asText("COMMENT");
        String content = body.path("content").asText(null);
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Field 'content' is required");
        }
        eu.kalafatic.evocode.core.model.Intervention intervention =
                new eu.kalafatic.evocode.core.model.Intervention(UUID.randomUUID().toString(),
                        sessionId, kind, content,
                        body.path("sourceReference").asText(null),
                        body.path("targetCandidateId").asText(null),
                        body.path("targetChangeSetId").asText(null),
                        eu.kalafatic.evocode.core.model.Intervention.RECEIVED, null, null,
                        Instant.now(), null);
        intervention = service.record(intervention);
        var processor = interventionProcessorSupplier.get();
        if (processor != null) {
            intervention = processor.process(intervention);
        }
        return ok(interventionNode(intervention));
    }

    private ObjectNode interventionNode(eu.kalafatic.evocode.core.model.Intervention i) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", i.id());
        node.put("sessionId", i.sessionId());
        node.put("kind", i.kind());
        node.put("content", i.content());
        node.put("sourceReference", i.sourceReference() != null ? i.sourceReference() : "");
        node.put("targetCandidateId", i.targetCandidateId() != null
                ? i.targetCandidateId() : "");
        node.put("targetChangeSetId", i.targetChangeSetId() != null
                ? i.targetChangeSetId() : "");
        node.put("status", i.status());
        node.put("decision", i.decision() != null ? i.decision() : "");
        node.put("response", i.response() != null ? i.response() : "");
        node.put("createdAt", i.createdAt().toString());
        node.put("decidedAt", i.decidedAt() != null ? i.decidedAt().toString() : "");
        return node;
    }

    /**
     * Ingests a reconstructed platform context (EVO Cognitive Services) for
     * a session. Persisted as a SYSTEM message with the context id and
     * sections, so it survives restart and participates in history assembly.
     * Transport-neutral: no EVO classes are referenced.
     */
    private String ingestPlatformContext(SessionService sessions, String sessionId,
                                         NanoHTTPD.IHTTPSession session) throws IOException {
        requireSession(sessions, sessionId);
        JsonNode body = parseBody(session);
        String contextId = body.path("contextId").asText(null);
        if (contextId == null || contextId.isBlank()) {
            throw new IllegalArgumentException("Field 'contextId' is required");
        }
        String schemaVersion = body.path("schemaVersion").asText("1.0");
        JsonNode sections = body.path("sections");
        if (sections == null || sections.isMissingNode() || sections.isNull()) {
            throw new IllegalArgumentException("Field 'sections' is required");
        }
        long tokenEstimate = body.path("tokenEstimate").asLong(0);
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("source", "EVO_COGNITIVE_SERVICES");
        envelope.put("contextId", contextId);
        envelope.put("schemaVersion", schemaVersion);
        envelope.put("tokenEstimate", tokenEstimate);
        envelope.set("sections", sections);
        var message = sessions.appendMessage(sessionId, MessageRole.SYSTEM, envelope.toString());
        ObjectNode node = mapper.createObjectNode();
        node.put("accepted", true);
        node.put("messageId", message.id());
        node.put("contextId", contextId);
        node.put("tokenEstimate", tokenEstimate);
        return ok(node);
    }

    // ---- reviews ----

    private String handleReviews(String method, String[] parts,
                                 NanoHTTPD.IHTTPSession session) throws IOException {
        if (parts.length == 4 && (parts[3].equals("approve") || parts[3].equals("reject"))) {
            if (!method.equals("POST")) {
                throw new NotFoundException("Use POST");
            }
            ReviewService reviews = reviewSupplier.get();
            JsonNode body = parseBody(session);
            String approver = body.path("approverId").asText("web");
            String comment = body.path("comment").asText(null);
            var review = parts[3].equals("approve")
                    ? reviews.approve(parts[2], approver, comment)
                    : reviews.reject(parts[2], approver, comment);
            SessionService sessions = sessionSupplier.get();
            if (parts[3].equals("approve")) {
                // Single authoritative completion decision: approval is a necessary
                // input, not a direct completion.
                sessions.evaluateCompletion(review.sessionId());
                recordAcceptanceExperience(review.sessionId(), approver);
            } else {
                // Rejection sends the session back for rework (new agent run + change-set
                // version), preserving the rejected review for audit.
                eu.kalafatic.evocode.core.model.Session target =
                        sessions.getSession(review.sessionId()).orElse(null);
                if (target != null
                        && target.getState()
                                == eu.kalafatic.evocode.core.model.SessionState.WAITING_FOR_APPROVAL) {
                    sessions.transition(review.sessionId(),
                            eu.kalafatic.evocode.core.model.SessionState.RUNNING);
                }
            }
            return ok(reviewNode(review));
        }
        if (parts.length == 3 && method.equals("GET")) {
            var review = reviewSupplier.get().find(parts[2])
                    .orElseThrow(() -> new NotFoundException("Unknown review"));
            return ok(reviewNode(review));
        }
        throw new NotFoundException("Unknown route segment");
    }



    // ---- repository git operations (user-initiated, policy-enforced) ----

    private String repositoryOperation(WorkspaceService workspaces, String workspaceId,
                                       String repositoryId, String operation, String method,
                                       NanoHTTPD.IHTTPSession session) {
        var workspace = workspaces.getWorkspace(workspaceId)
                .orElseThrow(() -> new NotFoundException("Unknown workspace"));
        RepositoryRef repository = null;
        for (RepositoryRef candidate : workspace.repositories()) {
            if (candidate.id().equals(repositoryId)) {
                repository = candidate;
            }
        }
        if (repository == null) {
            throw new NotFoundException("Unknown repository: " + repositoryId);
        }
        var repositories = repositoryOperationsSupplier.get();
        if (repositories == null) {
            throw new IllegalStateException("Repository engine is not available");
        }
        switch (operation) {
            case "status" -> {
                if (!method.equals("GET")) {
                    throw new NotFoundException("Use GET");
                }
                var info = repositories.info(workspace, repository);
                var changed = repositories.changedFiles(workspace, repository);
                ObjectNode node = mapper.createObjectNode();
                node.put("name", repository.name());
                node.put("branch", info.branch());
                node.put("remoteUrl", info.remoteUrl() != null ? info.remoteUrl() : "");
                node.put("clean", info.clean());
                node.put("commitCount", info.commitCount());
                node.put("accessPolicy", repository.accessPolicy().name());
                ArrayNode files = node.putArray("changedFiles");
                changed.forEach(files::add);
                node.put("changedCount", changed.size());
                return ok(node);
            }
            case "diff" -> {
                if (!method.equals("GET")) {
                    throw new NotFoundException("Use GET");
                }
                ObjectNode node = mapper.createObjectNode();
                node.put("name", repository.name());
                node.put("diff", repositories.diff(workspace, repository));
                return ok(node);
            }
            case "commit" -> {
                if (!method.equals("POST")) {
                    throw new NotFoundException("Use POST");
                }
                JsonNode body;
                try {
                    body = parseBody(session);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("Cannot parse request body: "
                            + e.getMessage());
                }
                String message = body.path("message").asText(null);
                if (message == null || message.isBlank()) {
                    throw new IllegalArgumentException("Field 'message' is required");
                }
                String authorName = "EVO-Code RCP";
                String authorEmail = "rcp@evo-code.local";
                var gitAccounts = gitAccountsSupplier.get();
                String accountId = body.path("accountId").asText(null);
                if (accountId != null && gitAccounts != null) {
                    var account = gitAccounts.find(accountId);
                    if (account.isPresent()) {
                        var identity = gitAccounts.commitIdentity(accountId);
                        authorName = identity.userName();
                        authorEmail = identity.userEmail();
                    }
                }
                try {
                    String hash = repositories.commit(workspace, repository, message,
                            authorName, authorEmail);
                    ObjectNode node = mapper.createObjectNode();
                    node.put("name", repository.name());
                    node.put("commit", hash);
                    return ok(node);
                } catch (eu.kalafatic.evocode.repositories.service.RepositoryAccessException e) {
                    throw new IllegalStateException(e.getMessage());
                }
            }
            case "pull", "push" -> {
                if (!method.equals("POST")) {
                    throw new NotFoundException("Use POST");
                }
                try {
                    if (operation.equals("pull")) {
                        repositories.pull(workspace, repository);
                    } else {
                        repositories.push(workspace, repository);
                    }
                    ObjectNode node = mapper.createObjectNode();
                    node.put("name", repository.name());
                    node.put("operation", operation);
                    node.put("done", true);
                    return ok(node);
                } catch (eu.kalafatic.evocode.repositories.service.RepositoryAccessException e) {
                    throw new IllegalStateException(e.getMessage());
                }
            }
            default -> throw new NotFoundException("Unknown repository operation: "
                    + operation);
        }
    }

    // ---- workspace file browsing (read-only, server-side containment) ----

    private String tree(WorkspaceService workspaces, String workspaceId,
                        NanoHTTPD.IHTTPSession session) {
        var workspace = workspaces.getWorkspace(workspaceId)
                .orElseThrow(() -> new NotFoundException("Unknown workspace"));
        String rootPath = workspace.rootPath();
        if (rootPath == null || rootPath.isBlank()) {
            throw new IllegalStateException("Workspace has no root path");
        }
        java.nio.file.Path root = java.nio.file.Path.of(rootPath);
        String relative = session.getParms().getOrDefault("path", "");
        int depth = Math.min(parseInt(session.getParms().getOrDefault("depth", "2"), 2), 6);
        java.nio.file.Path base;
        try {
            base = relative.isBlank() ? root
                    : eu.kalafatic.evocode.harness.tool.ToolEngine.resolveContained(root, relative);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid path: " + e.getMessage());
        }
        if (!java.nio.file.Files.isDirectory(base)) {
            throw new NotFoundException("Not a directory: " + relative);
        }
        ObjectNode node = mapper.createObjectNode();
        node.put("workspaceId", workspaceId);
        node.put("path", relative);
        ArrayNode entries = node.putArray("entries");
        java.util.List<String[]> listing = new java.util.ArrayList<>();
        collectTree(base, base, depth, listing);
        listing.sort(java.util.Comparator.comparing(a -> (a[1].equals("dir") ? "0" : "1")
                + a[0]));
        for (String[] entry : listing) {
            ObjectNode entryNode = entries.addObject();
            entryNode.put("name", entry[0]);
            entryNode.put("path", entry[2]);
            entryNode.put("type", entry[1]);
            entryNode.put("size", Long.parseLong(entry[3]));
        }
        node.put("entryCount", entries.size());
        return ok(node);
    }

    private void collectTree(java.nio.file.Path base, java.nio.file.Path dir, int depth,
                             java.util.List<String[]> out) {
        if (out.size() >= 500) {
            return;
        }
        try (var stream = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path child : stream.sorted().toList()) {
                if (out.size() >= 500) {
                    return;
                }
                String name = child.getFileName().toString();
                boolean isDirectory = java.nio.file.Files.isDirectory(child);
                if (isDirectory && isSkippedDirectory(name)) {
                    continue;
                }
                String rel = base.relativize(child).toString();
                long size = 0;
                try {
                    size = isDirectory ? 0 : java.nio.file.Files.size(child);
                } catch (Exception ignored) {
                    // unreadable entry: report size 0
                }
                out.add(new String[]{name, isDirectory ? "dir" : "file", rel,
                        String.valueOf(size)});
                if (isDirectory && depth > 1) {
                    collectTree(base, child, depth - 1, out);
                }
            }
        } catch (Exception ignored) {
            // unreadable directory: skip
        }
    }

    private static boolean isSkippedDirectory(String name) {
        return name.equals(".git") || name.equals("target") || name.equals("build")
                || name.equals("node_modules") || name.equals(".mvn") || name.equals("bin")
                || name.equals("out") || name.equals(".settings");
    }

    private String readFile(WorkspaceService workspaces, String workspaceId,
                            NanoHTTPD.IHTTPSession session) {
        var workspace = workspaces.getWorkspace(workspaceId)
                .orElseThrow(() -> new NotFoundException("Unknown workspace"));
        String rootPath = workspace.rootPath();
        if (rootPath == null || rootPath.isBlank()) {
            throw new IllegalStateException("Workspace has no root path");
        }
        String relative = session.getParms().get("path");
        if (relative == null || relative.isBlank()) {
            throw new IllegalArgumentException("Query parameter 'path' is required");
        }
        java.nio.file.Path file;
        try {
            file = eu.kalafatic.evocode.harness.tool.ToolEngine.resolveContained(
                    java.nio.file.Path.of(rootPath), relative);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid path: " + e.getMessage());
        }
        if (!java.nio.file.Files.isRegularFile(file)) {
            throw new NotFoundException("No such file: " + relative);
        }
        try {
            long size = java.nio.file.Files.size(file);
            if (size > MAX_FILE_READ_BYTES) {
                throw new IllegalStateException("File too large to view (" + size
                        + " bytes, limit " + MAX_FILE_READ_BYTES + ")");
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("workspaceId", workspaceId);
            node.put("path", relative);
            node.put("size", size);
            node.put("content", java.nio.file.Files.readString(file));
            return ok(node);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot read file: " + e.getMessage());
        }
    }

    private static final long MAX_FILE_READ_BYTES = 512 * 1024;

    // ---- tool execution through the single ToolEngine ----

    private String executeTool(String toolName, NanoHTTPD.IHTTPSession session) {
        var toolEngine = toolEngineSupplier.get();
        if (toolEngine == null) {
            throw new IllegalStateException("Tool engine is not available");
        }
        var tool = toolRegistry.find(toolName)
                .orElseThrow(() -> new NotFoundException("Unknown tool: " + toolName));
        JsonNode body;
        try {
            body = parseBody(session);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot parse request body: " + e.getMessage());
        }
        String sessionId = body.path("sessionId").asText(null);
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("Field 'sessionId' is required");
        }
        SessionService sessions = sessionSupplier.get();
        boolean mutating = !tool.definition().readOnly();
        final eu.kalafatic.evocode.core.model.Session[] sessionHolder =
                new eu.kalafatic.evocode.core.model.Session[1];
        if (mutating) {
            // The session lock is held ONLY for the state transition. Tool execution
            // (including delegation and child agents appending messages to this session)
            // must run outside it; otherwise a child blocks on the parent's monitor.
            sessionHolder[0] = sessions.withSessionLock(sessionId, () -> {
                var current = requireSession(sessions, sessionId);
                SessionToolActivity activity = toolActivities.computeIfAbsent(sessionId,
                        key -> new SessionToolActivity());
                if (activity.active == 0) {
                    var state = current.getState();
                    switch (state) {
                        case CREATED, SUSPENDED, WAITING_FOR_APPROVAL -> {
                            current = sessions.transition(sessionId,
                                    eu.kalafatic.evocode.core.model.SessionState.RUNNING);
                            activity.returnsToSuspended = true;
                        }
                        case RUNNING -> activity.returnsToSuspended = false;
                        default -> throw new IllegalStateException(
                                "Session " + sessionId + " is " + state
                                        + "; mutating tools require a resumable session");
                    }
                }
                activity.active++;
                return current;
            });
        } else {
            sessionHolder[0] = requireSession(sessions, sessionId);
        }
        var evoCodeSession = sessionHolder[0];
        var workspace = workspaceSupplier.get().getWorkspace(evoCodeSession.getWorkspaceId())
                .orElseThrow(() -> new NotFoundException("Workspace of session not found"));
        if (workspace.rootPath() == null || workspace.rootPath().isBlank()) {
            if (mutating) {
                releaseToolActivity(sessions, sessionId);
            }
            throw new IllegalStateException("Workspace has no root path");
        }
        var repositories = repositoryOperationsSupplier.get();
        var gitAccounts = gitAccountsSupplier.get();

        java.util.Map<String, Object> arguments = new java.util.LinkedHashMap<>();
        body.fields().forEachRemaining(entry -> {
            if (!entry.getKey().equals("sessionId")) {
                arguments.put(entry.getKey(), toPlainValue(entry.getValue()));
            }
        });

        boolean readOnlyRole = evoCodeSession.getAgentRole() == AgentRole.TESTER
                || evoCodeSession.getAgentRole() == AgentRole.REVIEWER
                || evoCodeSession.getAgentRole() == AgentRole.ARCHITECT;
        boolean delegationAllowedRole = !readOnlyRole;
        var toolContext = new eu.kalafatic.evocode.harness.tool.ToolContext(
                evoCodeSession, workspace, java.nio.file.Path.of(workspace.rootPath()),
                repositories, gitAccounts, () -> false,
                message -> sessions.appendMessage(sessionId,
                        eu.kalafatic.evocode.core.model.MessageRole.SYSTEM, message),
                null, evoCodeSession.getAgentRole() == null ? null
                        : evoCodeSession.getAgentRole().name(), readOnlyRole, 0,
                delegationAllowedRole);
        eu.kalafatic.evocode.core.model.ToolCall call;
        try {
            call = toolEngine.execute(toolContext, toolName, arguments);
        } finally {
            if (mutating) {
                releaseToolActivity(sessions, sessionId);
            }
        }

        ObjectNode node = mapper.createObjectNode();
        ObjectNode toolCall = node.putObject("toolCall");
        toolCall.put("id", call.id());
        toolCall.put("toolName", call.toolName());
        toolCall.put("state", call.state().name());
        toolCall.put("errorMessage", call.errorMessage() != null ? call.errorMessage() : "");
        toolCall.put("startedAt", call.startedAt().toString());
        toolCall.put("completedAt", call.completedAt() != null
                ? call.completedAt().toString() : "");
        node.put("output", call.resultJson() != null ? call.resultJson() : "");
        ObjectNode result = mapper.createObjectNode();
        try {
            JsonNode wrapper = call.resultJson() != null && !call.resultJson().isBlank()
                    ? mapper.readTree(call.resultJson()) : mapper.createObjectNode();
            result.put("success", wrapper.path("success").asBoolean(false));
            result.put("error", wrapper.path("error").asText(""));
            // structured tools return their payload as a nested JSON string; unwrap it
            // so API clients (the web UI) can consume structured fields directly.
            JsonNode output = wrapper.path("output");
            if (output.isTextual()) {
                String outputText = output.asText();
                try {
                    result.set("output", outputText.isBlank()
                            ? mapper.createObjectNode() : mapper.readTree(outputText));
                } catch (Exception parseFailure) {
                    result.put("output", outputText);
                }
            } else {
                result.set("output", output);
            }
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", String.valueOf(e.getMessage()));
        }
        node.set("result", result);
        return ok(node);
    }

    /**
     * Releases one in-flight mutating tool activity for a session. Only when the last
     * concurrent tool of the batch finishes does a RUNNING state created by the API
     * return to SUSPENDED (and the state transition runs under the session lock).
     */
    private void releaseToolActivity(SessionService sessions, String sessionId) {
        sessions.withSessionLock(sessionId, () -> {
            SessionToolActivity activity = toolActivities.get(sessionId);
            if (activity == null) {
                return null;
            }
            activity.active--;
            if (activity.active > 0) {
                return null;
            }
            toolActivities.remove(sessionId, activity);
            if (activity.returnsToSuspended
                    && sessions.getSession(sessionId).orElse(null) != null
                    && sessions.getSession(sessionId).get().getState()
                            == eu.kalafatic.evocode.core.model.SessionState.RUNNING) {
                sessions.transition(sessionId,
                        eu.kalafatic.evocode.core.model.SessionState.SUSPENDED);
            }
            return null;
        });
    }

    private static Object toPlainValue(JsonNode value) {
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isInt()) {
            return value.asInt();
        }
        if (value.isLong()) {
            return value.asLong();
        }
        if (value.isDouble() || value.isFloat()) {
            return value.asDouble();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        return value.toString();
    }

    // ---- live per-repository changes + diffs ----

    private String changes(SessionService sessions, String sessionId) {
        var evoCodeSession = requireSession(sessions, sessionId);
        var workspace = workspaceSupplier.get().getWorkspace(evoCodeSession.getWorkspaceId())
                .orElseThrow(() -> new NotFoundException("Workspace of session not found"));
        var repositories = repositoryOperationsSupplier.get();
        if (repositories == null) {
            throw new IllegalStateException("Repository engine is not available");
        }
        ObjectNode node = mapper.createObjectNode();
        node.put("sessionId", sessionId);
        node.put("state", evoCodeSession.getState().name());
        ArrayNode repositoryNodes = node.putArray("repositories");
        for (var repository : workspace.repositories()) {
            try {
                var info = repositories.info(workspace, repository);
                // Review payloads must describe source changes, not build output.
                List<String> changed = new ArrayList<>();
                StringBuilder filteredDiff = new StringBuilder();
                for (var change : repositories.changes(workspace, repository)) {
                    if (isBuildArtifact(change.path())) {
                        continue;
                    }
                    changed.add(change.path());
                    if (change.diff() != null && !change.diff().isBlank()) {
                        filteredDiff.append(change.diff());
                        if (!change.diff().endsWith("\n")) {
                            filteredDiff.append('\n');
                        }
                    }
                }
                ObjectNode repositoryNode = repositoryNodes.addObject();
                repositoryNode.put("name", repository.name());
                repositoryNode.put("branch", info.branch());
                repositoryNode.put("accessPolicy", repository.accessPolicy().name());
                repositoryNode.put("clean", info.clean());
                ArrayNode files = repositoryNode.putArray("changedFiles");
                changed.forEach(files::add);
                repositoryNode.put("changedCount", changed.size());
                repositoryNode.put("diff", filteredDiff.toString());
            } catch (Exception e) {
                // Plain-folder workspaces (no .git) or broken repositories: report the
                // session's own tool-call record — the files the engine really wrote —
                // with a synthesized diff, instead of an empty error entry.
                var toolEngine = toolEngineSupplier.get();
                List<String> files = eu.kalafatic.evocode.harness.change.ChangeManager
                        .sessionToolFiles(toolEngine, sessionId);
                ObjectNode repositoryNode = repositoryNodes.addObject();
                repositoryNode.put("name", repository.name());
                repositoryNode.put("branch", "");
                repositoryNode.put("accessPolicy", repository.accessPolicy().name());
                repositoryNode.put("clean", true);
                ArrayNode fileNodes = repositoryNode.putArray("changedFiles");
                files.forEach(fileNodes::add);
                repositoryNode.put("changedCount", files.size());
                repositoryNode.put("diff", toolDiff(toolEngine, sessionId));
                repositoryNode.put("source", "session-tool-record");
            }
        }
        return ok(node);
    }

    /** Build outputs never belong in a source review payload. */
    private static boolean isBuildArtifact(String path) {
        if (path == null) {
            return true;
        }
        String normalized = path.replace('\\', '/');
        return normalized.startsWith("target/") || normalized.contains("/target/")
                || normalized.endsWith(".class") || normalized.endsWith(".lst")
                || normalized.endsWith(".jar") || normalized.endsWith(".classpath")
                || normalized.startsWith(".settings/");
    }

    /** Synthesized unified diff from the session's write_file tool calls. */
    private String toolDiff(eu.kalafatic.evocode.harness.tool.ToolEngine toolEngine,
                            String sessionId) {
        if (toolEngine == null) {
            return "";
        }
        StringBuilder diff = new StringBuilder();
        for (eu.kalafatic.evocode.core.model.ToolCall call : toolEngine.callsOf(sessionId)) {
            if (!"write_file".equals(call.toolName())) {
                continue;
            }
            try {
                JsonNode arguments = mapper.readTree(call.argumentsJson());
                String path = arguments.path("path").asText("");
                String content = arguments.path("content").asText("");
                if (path.isBlank()) {
                    continue;
                }
                diff.append("--- /dev/null\n+++ b/").append(path).append('\n');
                for (String line : content.split("\n", -1)) {
                    diff.append('+').append(line).append('\n');
                }
            } catch (Exception ignored) {
                // unparseable tool call: skip
            }
        }
        return diff.toString();
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    // ---- providers / runtimes / models / tools ----

    /**
     * Provider listing, runtime-backed when a runtime registry is present (the
     * production wiring). The response keeps the legacy fields (id/name/baseUrl/local)
     * for existing web clients and adds runtime management fields.
     */
    private String handleProviders(String method, String[] parts,
                                   NanoHTTPD.IHTTPSession session) {
        if (parts.length == 2 && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            if (runtimes != null) {
                for (RuntimeInfo info : runtimes.runtimes()) {
                    array.add(runtimeNode(info));
                }
            } else {
                for (var provider : providerRegistry.providers()) {
                    ObjectNode node = array.addObject();
                    node.put("id", provider.providerId());
                    node.put("name", provider.displayName());
                    node.put("baseUrl", provider.baseUrl());
                    node.put("local", provider.isLocal());
                }
            }
            return ok(array);
        }
        if (parts.length == 4 && parts[3].equals("test") && method.equals("POST")) {
            ConnectionTestResult result = runtimes != null
                    ? runtimes.testConnection(parts[2])
                    : providerRegistry.testConnection(parts[2]);
            ObjectNode node = mapper.createObjectNode();
            node.put("providerId", parts[2]);
            node.put("success", result.success());
            node.put("message", result.message());
            return ok(node);
        }
        throw new NotFoundException("Unknown route segment");
    }

    // ---- runtime management ----

    private String handleRuntimes(String method, String[] parts,
                                  NanoHTTPD.IHTTPSession session) throws IOException {
        requireRuntimes();
        if (parts.length == 3 && parts[2].equals("preflight") && method.equals("POST")) {
            return preflightRuntime(session);
        }
        if (parts.length == 3 && parts[2].equals("scan") && method.equals("POST")) {
            return scanRuntimes(session);
        }
        if (parts.length == 2 && method.equals("GET")) {
            if (runtimes instanceof eu.kalafatic.evocode.config.runtime.RuntimeManager manager) {
                manager.refreshAvailabilityIfStale();
            }
            ArrayNode array = mapper.createArrayNode();
            for (RuntimeInfo info : runtimes.runtimes()) {
                array.add(runtimeNode(info));
            }
            return ok(array);
        }
        if (parts.length == 2 && method.equals("POST")) {
            JsonNode body = parseBody(session);
            RuntimeType type = RuntimeType.fromWire(body.path("type").asText(null));
            String endpoint = body.path("endpoint").asText(null);
            if (endpoint == null || endpoint.isBlank()) {
                throw new IllegalArgumentException("Field 'endpoint' is required");
            }
            validateEndpoint(endpoint);
            String id = body.path("id").asText(null);
            if (id == null || id.isBlank()) {
                id = UUID.randomUUID().toString();
            }
            if (runtimes.isRegistered(id)) {
                throw new IllegalArgumentException("Runtime already registered: " + id);
            }
            String name = body.path("name").asText(null);
            RuntimeRegistration registration = new RuntimeRegistration(id,
                    name != null && !name.isBlank() ? name : type.displayName(),
                    type, endpoint, body.path("enabled").asBoolean(true),
                    body.path("default").asBoolean(false),
                    stringMap(body.path("configuration")));
            if (runtimes instanceof eu.kalafatic.evocode.config.runtime.RuntimeManager manager) {
                manager.register(registration, body.path("authToken").asText(null),
                        body.path("apiKey").asText(null));
            } else {
                runtimes.register(registration);
            }
            return ok(runtimeNode(runtimes.info(id).orElseThrow()));
        }
        if (parts.length >= 3) {
            String id = parts[2];
            if (parts.length == 3 && method.equals("GET")) {
                ObjectNode node = runtimeNode(requireRuntime(id));
                node.set("models", modelArray(runtimes.listModels(id)));
                return ok(node);
            }
            if (parts.length == 3 && method.equals("DELETE")) {
                runtimes.unregister(id);
                ObjectNode node = mapper.createObjectNode();
                node.put("id", id);
                node.put("removed", true);
                node.put("note", "Registration removed; external runtime data untouched");
                return ok(node);
            }
            if (parts.length == 3 && method.equals("POST")) {
                JsonNode body = parseBody(session);
                RuntimeInfo current = requireRuntime(id);
                String endpoint = body.path("endpoint").asText(current.endpoint());
                if (body.hasNonNull("endpoint")) {
                    validateEndpoint(endpoint);
                }
                RuntimeRegistration registration = new RuntimeRegistration(
                        current.id(),
                        body.path("name").asText(current.name()),
                        current.type(),
                        endpoint,
                        body.path("enabled").asBoolean(current.enabled()),
                        body.path("default").asBoolean(current.defaultRuntime()),
                        mergeConfiguration(current.configuration(),
                                body.path("configuration")));
                if (runtimes instanceof eu.kalafatic.evocode.config.runtime.RuntimeManager manager) {
                    manager.update(registration, body.path("authToken").asText(null),
                            body.path("apiKey").asText(null));
                } else {
                    runtimes.update(registration);
                }
                return ok(runtimeNode(runtimes.info(id).orElseThrow()));
            }
            if (parts.length == 4 && method.equals("POST")) {
                JsonNode body = parseBody(session);
                switch (parts[3]) {
                    case "test" -> {
                        ConnectionTestResult result = runtimes.testConnection(id);
                        ObjectNode node = mapper.createObjectNode();
                        node.put("id", id);
                        node.put("success", result.success());
                        node.put("message", result.message());
                        return ok(node);
                    }
                    case "enable" -> {
                        runtimes.setEnabled(id, true);
                        return ok(runtimeNode(requireRuntime(id)));
                    }
                    case "disable" -> {
                        runtimes.setEnabled(id, false);
                        return ok(runtimeNode(requireRuntime(id)));
                    }
                    case "default" -> {
                        runtimes.setDefault(id, body.path("modelId").asText(null));
                        return ok(runtimeNode(requireRuntime(id)));
                    }
                    case "status" -> {
                        var status = runtimes.runtimeStatus(id);
                        ObjectNode node = mapper.createObjectNode();
                        node.put("id", id);
                        node.put("reachable", status.reachable());
                        node.put("healthy", status.healthy());
                        node.put("message", status.message());
                        node.put("checkedAt", status.checkedAt().toString());
                        return ok(node);
                    }
                    default -> {
                    }
                }
            }
            if (parts.length == 4 && parts[3].equals("models") && method.equals("GET")) {
                return ok(modelArray(runtimes.listModels(id)));
            }
            if (parts.length == 6 && parts[3].equals("models") && method.equals("POST")) {
                String modelId = java.net.URLDecoder.decode(parts[4],
                        java.nio.charset.StandardCharsets.UTF_8);
                return switch (parts[5]) {
                    case "load" -> ok(modelNode(runtimes.loadModel(id, modelId)));
                    case "unload" -> ok(modelNode(runtimes.unloadModel(id, modelId)));
                    case "pull" -> ok(modelNode(runtimes.pullModel(id, modelId)));
                    default -> throw new NotFoundException("Unknown model operation: "
                            + parts[5]);
                };
            }
        }
        throw new NotFoundException("Unknown route segment");
    }

    // ---- unified model management (shared ENR infrastructure) ----

    private final ModelManagementClient modelManagementClient;

    /**
     * Parses a raw JSON document returned by the shared model management
     * client (Jackson types never cross the OSGi bundle boundary; each
     * bundle parses with its own mapper).
     */
    private JsonNode parseUpstream(String json) {
        try {
            return json == null || json.isBlank() ? mapper.createObjectNode() : mapper.readTree(json);
        } catch (IOException e) {
            throw new ProviderException("ENR model management returned invalid JSON", e);
        }
    }

    /**
     * /api/v1/models — runtime model listing (unchanged), plus the unified
     * model management surface consumed from the shared ENR service:
     * providers, per-provider installed/available models, pull jobs with
     * progress, cancellation and removal. No model management state or job
     * tracking lives in EVO-Code.
     */
    private String handleModels(String method, String[] parts,
                                NanoHTTPD.IHTTPSession session) throws IOException {
        if (parts.length == 2) {
            return requireGet(method, models(session.getParms().get("runtimeId")));
        }
        String sub = parts[2];
        switch (sub) {
            case "providers" -> {
                if (parts.length == 3 && method.equals("GET")) {
                    return ok(parseUpstream(modelManagementClient.providersJson()));
                }
            }
            case "jobs" -> {
                if (parts.length == 3 && method.equals("GET")) {
                    return ok(parseUpstream(modelManagementClient.downloadsJson()));
                }
                if (parts.length == 4) {
                    String jobId = java.net.URLDecoder.decode(parts[3],
                            java.nio.charset.StandardCharsets.UTF_8);
                    switch (method) {
                        case "GET" -> {
                            return ok(parseUpstream(modelManagementClient.statusJson(jobId)));
                        }
                        case "DELETE" -> {
                            return ok(parseUpstream(modelManagementClient.cancelJson(jobId)));
                        }
                        default -> {
                        }
                    }
                }
            }
            default -> {
                String provider = java.net.URLDecoder.decode(sub,
                        java.nio.charset.StandardCharsets.UTF_8);
                if (parts.length == 4) {
                    String action = parts[3];
                    switch (action) {
                        case "installed" -> {
                            return requireGet(method,
                                    ok(parseUpstream(modelManagementClient.installedJson(provider))));
                        }
                        case "available" -> {
                            return requireGet(method,
                                    ok(parseUpstream(modelManagementClient.availableJson(provider))));
                        }
                        case "pull" -> {
                            if (!method.equals("POST")) {
                                throw new NotFoundException("POST expected for model pull");
                            }
                            JsonNode body = parseBody(session);
                            String model = body.path("model").asText("");
                            if (model.isBlank()) {
                                throw new IllegalArgumentException("Field 'model' is required");
                            }
                            return ok(parseUpstream(modelManagementClient.pullJson(provider, model)));
                        }
                        default -> {
                            if (method.equals("DELETE")) {
                                String modelId = java.net.URLDecoder.decode(action,
                                        java.nio.charset.StandardCharsets.UTF_8);
                                return ok(parseUpstream(
                                        modelManagementClient.removeJson(provider, modelId)));
                            }
                        }
                    }
                }
            }
        }
        throw new NotFoundException("Unknown model management route");
    }

    // ---- direct inference chat (no coding task involved) ----

    // ---- Engineering Task Orchestration (ETO) ----

    private String handleEto(String method, String[] parts, NanoHTTPD.IHTTPSession session)
            throws IOException {
        EtoOrchestrator eto = etoSupplier.get();
        if (eto == null) {
            throw new IllegalStateException("ETO service is unavailable");
        }
        if (parts.length == 3 && "workflows".equals(parts[2])) {
            if ("GET".equals(method)) {
                ArrayNode array = mapper.createArrayNode();
                for (EtoWorkflow wf : eto.listWorkflows()) {
                    array.add(etoWorkflowNode(eto, wf, false));
                }
                return ok(array);
            }
            if ("POST".equals(method)) {
                JsonNode body = parseBody(session);
                String assignment = body.path("assignment").asText(
                        body.path("task").asText(""));
                String title = body.path("title").asText(null);
                String workspaceId = body.path("workspaceId").asText(
                        body.path("workspace").asText(""));
                String providerId = body.path("providerId").asText("");
                String modelId = body.path("modelId").asText("");
                boolean autoRun = body.path("autoRun").asBoolean(true);
                Integer pressure = parseIntOrNull(body.path("evolutionPressure"));
                EtoWorkflow wf = eto.createWorkflow(title, assignment, workspaceId,
                        providerId, modelId, autoRun,
                        pressure == null ? 0 : Math.max(0, Math.min(100, pressure)));
                return ok(etoWorkflowNode(eto, wf, true));
            }
            throw new IllegalArgumentException("Only GET/POST supported for /api/v1/eto/workflows");
        }
        if (parts.length >= 4 && "workflows".equals(parts[2])) {
            String id = parts[3];
            EtoWorkflow wf = eto.getWorkflow(id)
                    .orElseThrow(() -> new NotFoundException("Unknown ETO workflow: " + id));
            if (parts.length == 4 && "GET".equals(method)) {
                return ok(etoWorkflowNode(eto, wf, true));
            }
            if (parts.length == 5 && "GET".equals(method)) {
                switch (parts[4]) {
                    case "requirements" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (EtoRequirement r : eto.requirements(id)) {
                            ObjectNode n = a.addObject();
                            n.put("id", r.id());
                            n.put("workflowId", r.workflowId());
                            n.put("description", r.description());
                            n.put("classification", r.classification());
                            n.put("acceptanceCriterion", r.acceptanceCriterion());
                            n.put("clarificationStatus", r.clarificationStatus());
                            n.put("traceability", r.traceability());
                        }
                        return ok(a);
                    }
                    case "tasks" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (EtoTask t : eto.tasks(id)) {
                            a.add(etoTaskNode(t));
                        }
                        return ok(a);
                    }
                    case "tests" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (EtoTestPlanItem t : eto.tests(id)) {
                            a.add(etoTestNode(t));
                        }
                        return ok(a);
                    }
                    case "resources" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (EtoResourceLease l : eto.resourceLeases(id)) {
                            a.add(etoLeaseNode(l));
                        }
                        return ok(a);
                    }
                    case "acceptance" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (EtoAcceptanceCriterion c : eto.acceptance(id)) {
                            a.add(etoAcceptanceNode(c));
                        }
                        return ok(a);
                    }
                    case "events" -> {
                        ArrayNode a = mapper.createArrayNode();
                        for (String e : eto.events(id)) {
                            try { a.add(mapper.readTree(e)); }
                            catch (Exception ex) { a.add(e); }
                        }
                        return ok(a);
                    }
                    case "report" -> {
                        ObjectNode n = mapper.createObjectNode();
                        n.put("workflowId", id);
                        n.put("state", wf.state());
                        n.put("completionStatus", wf.completionStatus());
                        n.put("report", wf.report());
                        return ok(n);
                    }
                    default -> throw new NotFoundException("Unknown ETO route: " + parts[4]);
                }
            }
            if (parts.length == 5 && "POST".equals(method)) {
                switch (parts[4]) {
                    case "pause" -> {
                        return ok(etoWorkflowNode(eto, eto.pause(id), true));
                    }
                    case "resume" -> {
                        EtoWorkflow resumed = eto.resume(id);
                        eto.startAsync(id);
                        return ok(etoWorkflowNode(eto, resumed, true));
                    }
                    case "cancel" -> {
                        return ok(etoWorkflowNode(eto, eto.cancel(id), true));
                    }
                    case "run" -> {
                        eto.startAsync(id);
                        return ok(etoWorkflowNode(eto, wf, true));
                    }
                    default -> throw new NotFoundException("Unknown ETO action: " + parts[4]);
                }
            }
            if (parts.length == 7 && "clarifications".equals(parts[4])
                    && "answer".equals(parts[6]) && "POST".equals(method)) {
                JsonNode body = parseBody(session);
                String answer = body.path("answer").asText("");
                EtoWorkflow answered = eto.answerClarification(id, parts[5], answer);
                boolean autoRun = body.path("autoRun").asBoolean(true);
                if (autoRun && answered.stateEnum()
                        != eu.kalafatic.evocode.core.eto.EtoState.WAITING_FOR_USER) {
                    eto.startAsync(id);
                }
                return ok(etoWorkflowNode(eto, answered, true));
            }
        }
        throw new NotFoundException("Unknown ETO route");
    }

    private ObjectNode etoWorkflowNode(EtoOrchestrator eto, EtoWorkflow wf, boolean detail) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", wf.id());
        node.put("title", wf.title());
        node.put("assignment", wf.assignment());
        node.put("workspaceId", wf.workspaceId());
        node.put("sessionId", wf.sessionId());
        node.put("providerId", wf.providerId());
        node.put("modelId", wf.modelId());
        node.put("state", wf.state());
        node.put("stage", wf.stage());
        node.put("cycle", wf.cycle());
        node.put("completionStatus", wf.completionStatus());
        node.put("blocker", wf.blocker());
        node.put("lastError", wf.lastError());
        node.put("currentTaskId", wf.currentTaskId());
        node.put("createdAt", wf.createdAt().toString());
        node.put("updatedAt", wf.updatedAt().toString());
        if (!detail) {
            node.put("requirements", eto.requirements(wf.id()).size());
            List<EtoTask> tasks = eto.tasks(wf.id());
            node.put("tasks", tasks.size());
            node.put("tasksCompleted", tasks.stream()
                    .filter(t -> "COMPLETED".equals(t.status())).count());
            List<EtoClarification> clar = eto.clarifications(wf.id());
            node.put("openQuestions", clar.stream().filter(c -> c.blocking()
                    && EtoClarification.OPEN.equals(c.status())).count());
            return node;
        }
        node.put("report", wf.report());
        node.put("businessAnalysis", wf.businessAnalysis());
        node.put("technicalDesign", wf.technicalDesign());
        node.set("discovery", parseJsonOrText(wf.discoveryJson()));
        node.set("plan", parseJsonOrText(wf.planJson()));
        node.set("resourcePlan", parseJsonOrText(wf.resourcePlanJson()));
        ArrayNode reqs = node.putArray("requirementsDetail");
        for (EtoRequirement r : eto.requirements(wf.id())) {
            ObjectNode n = reqs.addObject();
            n.put("id", r.id());
            n.put("description", r.description());
            n.put("classification", r.classification());
            n.put("acceptanceCriterion", r.acceptanceCriterion());
            n.put("clarificationStatus", r.clarificationStatus());
            n.put("traceability", r.traceability());
        }
        ArrayNode clar = node.putArray("clarifications");
        for (EtoClarification c : eto.clarifications(wf.id())) {
            ObjectNode n = clar.addObject();
            n.put("id", c.id());
            n.put("kind", c.kind());
            n.put("blocking", c.blocking());
            n.put("question", c.question());
            n.put("reason", c.reason());
            n.put("answer", c.answer());
            n.put("status", c.status());
        }
        ArrayNode tasks = node.putArray("tasksDetail");
        for (EtoTask t : eto.tasks(wf.id())) tasks.add(etoTaskNode(t));
        ArrayNode tests = node.putArray("tests");
        for (EtoTestPlanItem t : eto.tests(wf.id())) tests.add(etoTestNode(t));
        ArrayNode leases = node.putArray("resourceLeases");
        for (EtoResourceLease l : eto.resourceLeases(wf.id())) leases.add(etoLeaseNode(l));
        ArrayNode acc = node.putArray("acceptance");
        for (EtoAcceptanceCriterion c : eto.acceptance(wf.id())) acc.add(etoAcceptanceNode(c));
        ArrayNode events = node.putArray("events");
        for (String e : eto.events(wf.id())) events.add(parseJsonOrText(e));
        return node;
    }

    private JsonNode parseJsonOrText(String value) {
        try {
            return mapper.readTree(value == null || value.isBlank() ? "{}" : value);
        } catch (Exception e) {
            return mapper.getNodeFactory().textNode(value);
        }
    }

    private ObjectNode etoTaskNode(EtoTask t) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", t.id());
        n.put("parentTaskId", t.parentTaskId());
        n.put("title", t.title());
        n.put("description", t.description());
        n.put("role", t.role());
        n.set("dependencies", mapper.valueToTree(t.dependencies()));
        n.set("requirementIds", mapper.valueToTree(t.requirementIds()));
        n.put("affectedRepository", t.affectedRepository());
        n.set("affectedModules", mapper.valueToTree(t.affectedModules()));
        n.put("complexity", t.complexity());
        n.put("risk", t.risk());
        n.put("status", t.status());
        n.put("attempts", t.attempts());
        n.put("evidence", t.evidence());
        n.put("error", t.error());
        n.put("verificationProcedure", t.verificationProcedure());
        n.put("acceptanceCriteria", t.acceptanceCriteria());
        return n;
    }

    private ObjectNode etoTestNode(EtoTestPlanItem t) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", t.id());
        n.put("requirementId", t.requirementId());
        n.put("taskId", t.taskId());
        n.put("testType", t.testType());
        n.put("description", t.description());
        n.put("command", t.command());
        n.put("expected", t.expected());
        n.put("status", t.status());
        n.put("evidence", t.evidence());
        n.put("attempts", t.attempts());
        return n;
    }

    private ObjectNode etoLeaseNode(EtoResourceLease l) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", l.id());
        n.put("taskId", l.taskId());
        n.put("resourceType", l.resourceType());
        n.put("requested", l.requested());
        n.put("granted", l.granted());
        n.put("unit", l.unit());
        n.put("state", l.state());
        n.put("details", l.details());
        if (l.leaseExpiresAt() != null) n.put("leaseExpiresAt", l.leaseExpiresAt().toString());
        if (l.releasedAt() != null) n.put("releasedAt", l.releasedAt().toString());
        return n;
    }

    private ObjectNode etoAcceptanceNode(EtoAcceptanceCriterion c) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", c.id());
        n.put("requirementId", c.requirementId());
        n.put("criterion", c.criterion());
        n.put("mandatory", c.mandatory());
        n.put("status", c.status());
        n.put("evidence", c.evidence());
        return n;
    }

    private String handleInference(String method, String[] parts,
                                   NanoHTTPD.IHTTPSession session) throws IOException {
        requireRuntimes();
        if (parts.length >= 3 && parts[2].equals("cancel") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String requestId = body.path("requestId").asText(null);
            if (requestId == null || requestId.isBlank()) {
                throw new IllegalArgumentException("Field 'requestId' is required");
            }
            boolean cancelled = inferenceStreams != null
                    && inferenceStreams.cancel(requestId);
            ObjectNode node = mapper.createObjectNode();
            node.put("requestId", requestId);
            node.put("cancelled", cancelled);
            return ok(node);
        }
        if (parts.length >= 3 && parts[2].equals("chat") && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String runtimeId = resolveRuntimeId(body);
            ChatRequest request = parseChatRequest(body);
            if (!runtimes.isRegistered(runtimeId)) {
                throw new NotFoundException("Unknown runtime: " + runtimeId);
            }
            if (!runtimes.isEnabled(runtimeId)) {
                throw new IllegalStateException("Runtime '" + runtimeId + "' is disabled");
            }
            try {
                ChatResponse response = runtimes.complete(runtimeId, request);
                ObjectNode node = mapper.createObjectNode();
                node.put("runtimeId", runtimeId);
                node.put("model", request.model());
                node.put("content", response.content());
                node.put("finishReason", response.finishReason() != null
                        ? response.finishReason() : "");
                node.put("promptTokens", response.promptTokens());
                node.put("completionTokens", response.completionTokens());
                return ok(node);
            } catch (ProviderException e) {
                throw new IllegalStateException("Inference failed on runtime '"
                        + runtimeId + "': " + e.getMessage());
            }
        }
        throw new NotFoundException("Unknown route segment");
    }

    /**
     * Opens the SSE stream for {@code POST /api/v1/inference/chat/stream}. Parsing and
     * validation happen here; the HTTP server serves the returned stream.
     */
    public InputStream openInferenceStream(String body) {
        requireRuntimes();
        try {
            JsonNode parsed = mapper.readTree(body == null || body.isBlank()
                    ? "{}" : body);
            String runtimeId = resolveRuntimeId(parsed);
            if (!runtimes.isRegistered(runtimeId)) {
                throw new IllegalArgumentException("Unknown runtime: " + runtimeId);
            }
            if (!runtimes.isEnabled(runtimeId)) {
                throw new IllegalArgumentException("Runtime '" + runtimeId
                        + "' is disabled");
            }
            String sessionId = parsed.path("sessionId").asText(null);
            if (sessionId != null && sessionId.isBlank()) {
                sessionId = null;
            }
            boolean[] assistantPersistence = {false};
            ChatRequest request = parseChatRequest(parsed);
            StructuredInput resolved = null;
            if (hasContextFields(parsed)) {
                StructuredInput input = StructuredInputJson.parse(parsed.toString());
                resolved = new StructuredInput(input.text(),
                        resolveAttachments(input.attachments(), sessionId),
                        input.quotes(), input.comments());
                if (resolved.isEmpty()) {
                    throw new IllegalArgumentException("The submission is empty: enter a "
                            + "prompt or add a quote, comment or attachment");
                }
                String rendered = StructuredInputAssembler.render(resolved);
                List<ChatMessage> messages = new ArrayList<>(request.messages());
                List<String> images = resolveImages(resolved.attachments());
                // The client sends the conversation history before the new turn. Avoid
                // duplicating the turn when a client already appended it.
                boolean alreadyLast = !messages.isEmpty()
                        && messages.get(messages.size() - 1).content().equals(rendered);
                if (!alreadyLast) {
                    messages.add(images.isEmpty()
                            ? ChatMessage.user(rendered)
                            : ChatMessage.user(rendered, images));
                }
                request = new ChatRequest(request.model(), messages,
                        request.temperature(), request.maxTokens());
            } else {
                String text = parsed.path("text").asText("");
                if (!text.isBlank()) {
                    List<ChatMessage> messages = new ArrayList<>(request.messages());
                    boolean alreadyLast = !messages.isEmpty()
                            && messages.get(messages.size() - 1).content().equals(text);
                    if (!alreadyLast) {
                        messages.add(ChatMessage.user(text));
                    }
                    request = new ChatRequest(request.model(), messages,
                            request.temperature(), request.maxTokens());
                }
            }
            String projectContext = buildProjectContext(parsed, sessionId);
            if (projectContext != null && !projectContext.isBlank()) {
                List<ChatMessage> contextMessages = new ArrayList<>(request.messages());
                contextMessages.add(0, ChatMessage.system(projectContext));
                request = new ChatRequest(request.model(), contextMessages,
                        request.temperature(), request.maxTokens());
            }
            SessionService sessions = sessionId != null ? sessionSupplier.get() : null;
            if (sessions != null && sessions.getSession(sessionId).isEmpty()) {
                throw new IllegalArgumentException("Unknown session: " + sessionId);
            }
            if (!inferenceStreams.hasCapacity()) {
                throw new IllegalStateException("Too many active inference streams");
            }
            // Persist the user turn before the provider starts: a synchronous adapter may
            // complete inside start(), and the assistant turn must then be persisted too.
            if (sessions != null) {
                String content = resolved != null
                        ? StructuredInputAssembler.render(resolved)
                        : lastUserContent(request);
                String metadata = resolved != null
                        ? StructuredInputJson.writeString(resolved) : "";
                sessions.appendMessage(sessionId, MessageRole.USER, content, metadata);
                assistantPersistence[0] = true;
            }
            InferenceStreamHub.StreamLifecycleListener lifecycle =
                    persistenceListener(sessionId, assistantPersistence);
            var started = inferenceStreams.start(runtimeId, request, lifecycle);
            return started.stream();
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid request body: " + e.getMessage());
        }
    }

    /**
     * Builds a bounded project-context system message for direct chat from the session
     * setup (selected workspace and optional repository). Only relative names, a bounded
     * top-level listing and a README excerpt are sent to the model; absolute server paths
     * are never included. Returns null when no workspace is selected/resolvable.
     */
    private String buildProjectContext(JsonNode parsed, String sessionId) {
        WorkspaceService workspaces = workspaceSupplier.get();
        if (workspaces == null) {
            return null;
        }
        String workspaceId = parsed.path("workspaceId").asText("");
        if (workspaceId.isBlank() && sessionId != null) {
            SessionService sessions = sessionSupplier.get();
            if (sessions != null) {
                workspaceId = sessions.getSession(sessionId)
                        .map(eu.kalafatic.evocode.core.model.Session::getWorkspaceId)
                        .orElse("");
            }
        }
        if (workspaceId.isBlank()) {
            return null;
        }
        var workspace = workspaces.getWorkspace(workspaceId).orElse(null);
        if (workspace == null) {
            return null;
        }
        String repositoryId = parsed.path("repositoryId").asText("");
        RepositoryRef repository = null;
        if (!repositoryId.isBlank()) {
            for (RepositoryRef candidate : workspace.repositories()) {
                if (repositoryId.equals(candidate.id())
                        || repositoryId.equals(candidate.name())) {
                    repository = candidate;
                    break;
                }
            }
        }
        StringBuilder out = new StringBuilder();
        out.append("[EVO-CODE PROJECT CONTEXT]\n")
                .append("The user selected the following session setup in EVO-Code. ")
                .append("Use this project context when answering about the project; do not ")
                .append("say that no project was mentioned when a workspace/repository is ")
                .append("provided here.\n")
                .append("Workspace: ").append(workspace.name()).append("\n");
        if (!workspace.repositories().isEmpty()) {
            List<String> names = new ArrayList<>();
            for (RepositoryRef ref : workspace.repositories()) {
                names.add(ref.name());
            }
            out.append("Repositories: ").append(String.join(", ", names)).append("\n");
        } else {
            out.append("Repositories: (none registered — the workspace root is the project)\n");
        }
        if (repository != null) {
            out.append("Selected repository: ").append(repository.name()).append("\n");
        }
        String rootPath = workspace.rootPath();
        if (rootPath == null || rootPath.isBlank()) {
            return out.toString();
        }
        Path root;
        try {
            root = Path.of(rootPath).normalize();
        } catch (RuntimeException e) {
            return out.toString();
        }
        Path base = root;
        if (repository != null && repository.localPath() != null
                && !repository.localPath().isBlank()) {
            try {
                Path repoPath = Path.of(repository.localPath()).normalize();
                if (!repoPath.isAbsolute()) {
                    repoPath = root.resolve(repoPath).normalize();
                }
                if (repoPath.startsWith(root) && Files.isDirectory(repoPath)) {
                    base = repoPath;
                }
            } catch (RuntimeException ignored) {
                // keep workspace root as the bounded project base
            }
        }
        if (!Files.isDirectory(base)) {
            out.append("Repository path: (directory is not present on this server)\n");
            return out.toString();
        }
        try {
            String relative = root.relativize(base).toString();
            if (repository != null) {
                out.append("Selected repository path (relative to workspace): ")
                        .append(relative.isBlank() ? "." : relative).append("\n");
            }
            List<String> entries = new ArrayList<>();
            try (var stream = Files.list(base)) {
                stream.sorted().forEach(child -> {
                    if (entries.size() >= 60) {
                        return;
                    }
                    String name = child.getFileName().toString();
                    if (name.startsWith(".") || isSkippedDirectory(name)) {
                        return;
                    }
                    entries.add(Files.isDirectory(child) ? name + "/" : name);
                });
            }
            if (!entries.isEmpty()) {
                out.append("Top-level entries: ").append(String.join(", ", entries))
                        .append("\n");
            }
            Path readme = null;
            for (String candidate : List.of("README.md", "README.txt", "readme.md",
                    "README")) {
                Path file = base.resolve(candidate);
                if (Files.isRegularFile(file)) {
                    readme = file;
                    break;
                }
            }
            if (readme != null) {
                try {
                    if (Files.size(readme) <= 512 * 1024) {
                        String text = Files.readString(readme);
                        if (text.length() > 4000) {
                            text = text.substring(0, 4000) + "\n…(truncated)";
                        }
                        out.append("README.md excerpt:\n").append(text).append("\n");
                    }
                } catch (IOException ignored) {
                    // README unreadable: omit excerpt
                }
            }
        } catch (IOException ignored) {
            // directory listing failed: keep the name-only context
        }
        return out.toString();
    }

    /**
     * Persists the assistant answer of a direct chat when the request is bound to a
     * session. The user turn is persisted by {@link #openInferenceStream(String)}; this
     * listener completes the turn without ever fabricating content on failure.
     */
    private InferenceStreamHub.StreamLifecycleListener persistenceListener(String sessionId,
                                                                          boolean[] enabled) {
        if (sessionId == null) {
            return null;
        }
        SessionService sessions = sessionSupplier.get();
        return new InferenceStreamHub.StreamLifecycleListener() {
            @Override
            public String onComplete(StreamResult result) {
                if (!enabled[0]) {
                    return null;
                }
                String content = result.response().content();
                if (content != null && !content.isBlank()) {
                    return sessions.appendMessage(sessionId, MessageRole.ASSISTANT, content).id();
                }
                return null;
            }

            @Override
            public void onError(ProviderException error) {
                // No assistant content was produced; the user turn remains durable so
                // the submission is never lost. The error is delivered over SSE.
            }
        };
    }

    /** Cancels a streamed direct inference generation by request id. */
    public boolean cancelInference(String requestId) {
        return inferenceStreams != null && inferenceStreams.cancel(requestId);
    }

    /** Last user message of a plain direct-chat request (persistence for bound chats). */
    private static String lastUserContent(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role() == MessageRole.USER) {
                return messages.get(i).content();
            }
        }
        return "";
    }

    private String resolveRuntimeId(JsonNode body) {        String runtimeId = body.path("runtimeId").asText(null);
        if (runtimeId == null || runtimeId.isBlank()) {
            var defaultRuntime = runtimes.defaultRuntime();
            if (defaultRuntime.isEmpty()) {
                throw new IllegalArgumentException(
                        "No runtimeId given and no default runtime configured");
            }
            runtimeId = defaultRuntime.get().id();
        }
        return runtimeId;
    }

    /** Parses a chat request from an inference API body. */
    public ChatRequest parseChatRequest(JsonNode body) {
        String model = body.path("model").asText(null);
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("Field 'model' is required");
        }
        List<ChatMessage> messages = new ArrayList<>();
        JsonNode messageNodes = body.path("messages");
        if (messageNodes.isArray()) {
            for (JsonNode node : messageNodes) {
                String role = node.path("role").asText("user").toLowerCase();
                String content = node.path("content").asText("");
                switch (role) {
                    case "system" -> messages.add(ChatMessage.system(content));
                    case "assistant" -> messages.add(ChatMessage.assistant(content));
                    default -> messages.add(ChatMessage.user(content));
                }
            }
        }
        double temperature = body.path("temperature").asDouble(0.0);
        int maxTokens = body.path("maxTokens").asInt(body.path("max_tokens").asInt(0));
        if (maxTokens <= 0) {
            maxTokens = DEFAULT_DIRECT_MAX_TOKENS;
        }
        return new ChatRequest(model, messages, temperature, maxTokens);
    }

    /**
     * Scans local endpoints for inference services (EVO-Code, ENR, Ollama,
     * OpenAI-compatible). One shared implementation for the RCP and Web IDEs.
     */
    private String scanRuntimes(NanoHTTPD.IHTTPSession session) throws IOException {
        JsonNode body = parseBody(session);
        List<String> endpoints = new ArrayList<>();
        JsonNode list = body.path("endpoints");
        if (list.isArray()) {
            for (JsonNode entry : list) {
                String endpoint = entry.asText("");
                if (!endpoint.isBlank()) {
                    endpoints.add(endpoint);
                }
            }
        }
        eu.kalafatic.evocode.config.runtime.RuntimeScanner scanner =
                new eu.kalafatic.evocode.config.runtime.RuntimeScanner();
        List<eu.kalafatic.evocode.config.runtime.RuntimeScanner.Finding> findings =
                endpoints.isEmpty() ? scanner.scanLocal() : scanner.scan(endpoints);
        ArrayNode array = mapper.createArrayNode();
        for (var finding : findings) {
            ObjectNode node = array.addObject();
            node.put("endpoint", finding.endpoint());
            node.put("kind", finding.kind());
            node.put("name", finding.name());
            node.put("description", finding.description());
            node.put("reachable", finding.reachable());
            node.put("modelCount", finding.modelCount());
            ArrayNode samples = node.putArray("sampleModels");
            finding.sampleModels().forEach(samples::add);
            node.put("type", finding.runtimeType() != null
                    ? finding.runtimeType().wireName() : "");
            boolean registered = runtimes.runtimes().stream()
                    .anyMatch(info -> info.endpoint().equals(finding.endpoint()));
            node.put("registered", registered);
        }
        return ok(array);
    }

    private RuntimeInfo requireRuntime(String id) {
        return runtimes.info(id)
                .orElseThrow(() -> new NotFoundException("Unknown runtime: " + id));
    }

    /**
     * Connection preflight for a runtime that is not saved yet: builds a temporary
     * adapter with the supplied credentials (never stored) and probes the endpoint.
     */
    private String preflightRuntime(NanoHTTPD.IHTTPSession session) throws IOException {
        JsonNode body = parseBody(session);
        RuntimeType type = RuntimeType.fromWire(body.path("type").asText(null));
        String endpoint = body.path("endpoint").asText(null);
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("Field 'endpoint' is required");
        }
        validateEndpoint(endpoint);
        String authToken = body.path("authToken").asText(null);
        String apiKey = body.path("apiKey").asText(null);
        RuntimeRegistration probe = new RuntimeRegistration("preflight",
                type.displayName(), type, endpoint, true, false, Map.of());
        var adapter = new eu.kalafatic.evocode.config.runtime.RuntimeAdapterFactory()
                .create(probe,
                        () -> authToken != null && !authToken.isBlank() ? authToken : null,
                        () -> apiKey != null && !apiKey.isBlank() ? apiKey : null);
        ConnectionTestResult result = adapter.testConnection();
        ObjectNode node = mapper.createObjectNode();
        node.put("success", result.success());
        node.put("message", result.message());
        ArrayNode models = node.putArray("models");
        try {
            for (ModelDefinition model : adapter.listModels()) {
                models.add(modelNode(model));
            }
        } catch (ProviderException ignored) {
            // model discovery unsupported or failed: the connection result stands
        }
        return ok(node);
    }

    private void requireRuntimes() {
        if (runtimes == null) {
            throw new IllegalStateException("Runtime management is not available");
        }
    }

    private static void validateEndpoint(String endpoint) {
        try {
            java.net.URI uri = java.net.URI.create(endpoint);
            if (!"http".equalsIgnoreCase(uri.getScheme())
                    && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException(
                        "Endpoint must be an http(s) URL: " + endpoint);
            }
        } catch (java.lang.IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid endpoint URL: " + endpoint);
        }
    }

    private Map<String, String> stringMap(JsonNode node) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(entry ->
                    result.put(entry.getKey(), entry.getValue().asText("")));
        }
        return result;
    }

    private Map<String, String> mergeConfiguration(Map<String, String> current,
                                                   JsonNode patch) {
        Map<String, String> merged = new java.util.LinkedHashMap<>(current);
        if (patch != null && patch.isObject()) {
            patch.fields().forEachRemaining(entry ->
                    merged.put(entry.getKey(), entry.getValue().asText("")));
        }
        return merged;
    }

    private ObjectNode runtimeNode(RuntimeInfo info) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", info.id());
        node.put("name", info.name());
        node.put("type", info.type().wireName());
        node.put("typeDisplayName", info.type().displayName());
        node.put("baseUrl", info.endpoint());
        node.put("endpoint", info.endpoint());
        node.put("local", info.local());
        node.put("enabled", info.enabled());
        node.put("default", info.defaultRuntime());
        if (info.defaultRuntime()) {
            node.put("defaultModel", runtimes.defaultModel().orElse(""));
        }
        node.put("modelCount", info.modelCount());
        ObjectNode capabilities = node.putObject("capabilities");
        capabilities.put("modelDiscovery", info.capabilities().modelDiscovery());
        capabilities.put("streaming", info.capabilities().streaming());
        capabilities.put("cancellation", info.capabilities().cancellation());
        capabilities.put("modelLoad", info.capabilities().modelLoad());
        capabilities.put("modelUnload", info.capabilities().modelUnload());
        capabilities.put("modelPull", info.capabilities().modelPull());
        capabilities.put("health", info.capabilities().health());
        capabilities.put("runtimeStatus", info.capabilities().runtimeStatus());
        ArrayNode reported = capabilities.putArray("reported");
        info.capabilities().reported().forEach(reported::add);
        ObjectNode status = node.putObject("status");
        status.put("reachable", info.status().reachable());
        status.put("healthy", info.status().healthy());
        status.put("message", info.status().message());
        status.put("checkedAt", info.status().checkedAt().toString());
        ObjectNode credentials = node.putObject("credentials");
        Map<String, String> credentialState = runtimes != null
                ? runtimes.credentialState(info.id()) : Map.of();
        credentialState.forEach((key, value) -> credentials.put(key,
                value == null || value.isBlank() ? "" : "***"));
        ObjectNode configuration = node.putObject("configuration");
        info.configuration().forEach(configuration::put);
        return node;
    }

    private ArrayNode modelArray(List<ModelDefinition> models) {
        ArrayNode array = mapper.createArrayNode();
        for (ModelDefinition model : models) {
            array.add(modelNode(model));
        }
        return array;
    }

    private ObjectNode modelNode(ModelDefinition model) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", model.id());
        node.put("name", model.name());
        node.put("providerId", model.providerId());
        node.put("runtimeId", model.providerId());
        node.put("contextWindowTokens", model.contextWindowTokens());
        node.put("sizeBytes", model.sizeBytes());
        node.put("quantization", model.quantization());
        node.put("available", model.available());
        node.put("loaded", model.loaded());
        ArrayNode capabilities = node.putArray("capabilities");
        model.capabilities().forEach(capabilities::add);
        return node;
    }

    private String models(String runtimeIdFilter) {
        List<ModelDefinition> models = runtimeIdFilter != null
                && !runtimeIdFilter.isBlank()
                ? providerRegistry.listModels(runtimeIdFilter)
                : providerRegistry.listAllModels();
        return ok(modelArray(models));
    }

    /** Read-only desktop capability/status/screenshot/tree endpoints for WYSIWYG views. */
    private String desktop(String[] parts, NanoHTTPD.IHTTPSession session) {
        var service = desktopSupplier.get();
        if (service == null) {
            throw new IllegalStateException("Desktop automation service is not available");
        }
        String sub = parts.length > 2 ? parts[2] : "";
        Map<String, String> params = session.getParms();
        String sessionId = params.get("sessionId");
        if (sessionId != null && sessionId.isBlank()) {
            sessionId = null;
        }
        return switch (sub) {
            case "status" -> ok(mapper.valueToTree(service.statusSnapshot(sessionId)));
            case "capabilities" -> ok(mapper.valueToTree(service.capabilities()));
            case "screenshot" -> {
                Integer maxWidth = parseIntParam(params.get("maxWidth"), 1200);
                Integer maxHeight = parseIntParam(params.get("maxHeight"), 800);
                var result = service.screenshot(sessionId,
                        new eu.kalafatic.evocode.harness.desktop.DesktopAutomationService
                                .ScreenshotRequest(null, null, maxWidth, maxHeight, true),
                        () -> false);
                if (!result.success()) {
                    throw new IllegalStateException(result.error() == null
                            ? "Screenshot failed" : result.error());
                }
                yield ok(mapper.valueToTree(result.data()));
            }
            case "tree" -> {
                var selector = new eu.kalafatic.evocode.harness.desktop
                        .AtspiAccessibilityProvider.ScopeSelector(
                        blankToNull(params.get("windowId")),
                        blankToNull(params.get("application")),
                        parseIntParamNullable(params.get("pid")),
                        blankToNull(params.get("title")));
                var request = new eu.kalafatic.evocode.harness.desktop
                        .DesktopAutomationService.TreeRequest(selector,
                        parseIntParam(params.get("maxDepth"), 20),
                        parseIntParam(params.get("maxNodes"), 600),
                        parseIntParam(params.get("maxValueChars"), 200));
                yield ok(mapper.valueToTree(service.accessibilityTree(sessionId, request,
                        () -> false)));
            }
            default -> throw new NotFoundException("Unknown desktop route: " + sub);
        };
    }

    private static Integer parseIntParam(String value, int fallback) {
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Integer parseIntParamNullable(String value) {
        try {
            return value == null || value.isBlank() ? null : Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private String tools() {
        ArrayNode array = mapper.createArrayNode();
        for (var definition : toolRegistry.definitions()) {
            ObjectNode node = array.addObject();
            node.put("name", definition.name());
            node.put("description", definition.description());
            node.put("readOnly", definition.readOnly());
            node.put("scope", definition.scope().name());
            node.put("parameters", definition.parametersJson());
        }
        return ok(array);
    }

    private String health() {
        ObjectNode node = mapper.createObjectNode();
        node.put("application", "EVO-CODE");
        node.put("version", "2.6.12");
        // Must match web/js/api.js EVO_CODE_FRONTEND_BUILD (FrontendDeliveryTest).
        node.put("frontendVersion", FRONTEND_VERSION);
        // Diagnostic only — never selects a serving path or implementation.
        node.put("resourceSource", "osgi-bundle");
        node.put("executionMode",
                System.getProperty("eclipse.pde.launch") != null ? "pde" : "product");
        node.put("ready", lifecycle.isReady());
        node.put("status", lifecycle.isReady() ? "UP" : "DEGRADED");
        node.put("timestamp", Instant.now().toString());
        ObjectNode stages = node.putObject("stages");
        for (eu.kalafatic.evocode.core.lifecycle.LifecycleStage stage
                : eu.kalafatic.evocode.core.lifecycle.LifecycleStage.values()) {
            stages.put(stage.name(), lifecycle.getStageState(stage).name());
        }
        return ok(node);
    }

    private String status() {
        ObjectNode node = mapper.createObjectNode();
        node.put("ready", lifecycle.isReady());
        ObjectNode stages = node.putObject("stages");
        for (eu.kalafatic.evocode.core.lifecycle.LifecycleStage stage
                : eu.kalafatic.evocode.core.lifecycle.LifecycleStage.values()) {
            stages.put(stage.name(), lifecycle.getStageState(stage).name());
        }
        return ok(node);
    }

    /**
     * Port & network status of the EVO-Code services: expected family port, actual
     * bound port, bind address, protocol, runtime state and conflict diagnostics
     * (including the occupying process where the OS allows identification).
     */
    private String ports() {
        String bindAddress = configuration.getConfiguration().bindAddress();
        ArrayNode array = mapper.createArrayNode();
        array.add(portNode("http", "EVO-Code HTTP API (REST + SSE + web UI)",
                eu.kalafatic.evocode.core.port.EvoCodePorts.HTTP, httpPortActual,
                httpPortBindAddress.isBlank() ? bindAddress : httpPortBindAddress,
                "HTTP", httpPortActual > 0, bindAddress));
        array.add(portNode("management", "Management server (reserved)",
                eu.kalafatic.evocode.core.port.EvoCodePorts.MANAGEMENT, 0, bindAddress,
                "HTTP", false, bindAddress));
        array.add(portNode("auxiliary", "Auxiliary services (reserved)",
                eu.kalafatic.evocode.core.port.EvoCodePorts.AUX, 0, bindAddress,
                "HTTP", false, bindAddress));
        return ok(array);
    }

    private ObjectNode portNode(String id, String name, int expectedPort, int actualPort,
                                String bindAddress, String protocol, boolean listening,
                                String configuredBind) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", id);
        node.put("name", name);
        node.put("expectedPort", expectedPort);
        node.put("actualPort", actualPort);
        node.put("bindAddress", bindAddress);
        node.put("protocol", protocol);
        node.put("state", listening ? "LISTENING" : "STOPPED");
        node.put("listening", listening);
        if (!listening && expectedPort > 0
                && !eu.kalafatic.evocode.core.port.PortInspector.available(expectedPort)) {
            node.put("conflict", true);
            var occupant = eu.kalafatic.evocode.core.port.PortInspector.occupant(
                    expectedPort);
            if (occupant.isPresent()) {
                node.put("occupantPid", occupant.get().pid());
                node.put("occupantProcess", occupant.get().command());
            }
        } else {
            node.put("conflict", false);
        }
        return node;
    }

    /**
     * Binds an agent profile to a freshly created session: the profile instructions
     * are stored as a dedicated SYSTEM message rendered by the harness as part of the
     * system prompt. An explicitly requested agent wins; otherwise the registered
     * default agent is bound.
     */
    private void bindAgent(eu.kalafatic.evocode.core.model.Session created,
                           String agentId) {
        eu.kalafatic.evocode.config.agent.AgentRegistry registry = agentSupplier.get();
        if (registry == null) {
            return;
        }
        eu.kalafatic.evocode.config.agent.AgentDefinition agent = null;
        if (agentId != null && !agentId.isBlank()) {
            agent = registry.find(agentId).orElse(null);
        }
        if (agent == null) {
            agent = registry.defaultAgent().orElse(null);
        }
        if (agent == null) {
            return;
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("source", "EVO_CODE_AGENT_PROFILE");
        envelope.put("agentId", agent.id());
        envelope.put("agentName", agent.name());
        envelope.put("instructions", agent.systemInstructions());
        sessionSupplier.get().appendMessage(created.getId(), MessageRole.SYSTEM,
                envelope.toString());
    }

    /**
     * Binds a conversation profile to a freshly created session: the profile
     * instructions are stored as a dedicated SYSTEM message rendered by the harness
     * as part of the system prompt. An explicitly requested profile wins; otherwise
     * the registered default profile is bound.
     */
    private void bindProfile(eu.kalafatic.evocode.core.model.Session created,
                             String profileId) {
        eu.kalafatic.evocode.config.profile.ProfileRegistry registry = profileSupplier.get();
        if (registry == null) {
            return;
        }
        eu.kalafatic.evocode.config.profile.ConversationProfile profile = null;
        if (profileId != null && !profileId.isBlank()) {
            profile = registry.find(profileId).orElse(null);
        }
        if (profile == null) {
            profile = registry.defaultProfile().orElse(null);
        }
        if (profile == null) {
            return;
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("source", "EVO_CODE_CONVERSATION_PROFILE");
        envelope.put("profileId", profile.id());
        envelope.put("name", profile.name());
        envelope.put("instructions", profile.systemInstructions());
        sessionSupplier.get().appendMessage(created.getId(), MessageRole.SYSTEM,
                envelope.toString());
    }

    /** Binds an agent only when it differs from the most recent bound agent. */
    private void bindAgentIfChanged(eu.kalafatic.evocode.core.model.Session session,
                                    String agentId) {
        eu.kalafatic.evocode.config.agent.AgentRegistry registry = agentSupplier.get();
        if (registry == null) {
            return;
        }
        eu.kalafatic.evocode.config.agent.AgentDefinition agent = null;
        if (agentId != null && !agentId.isBlank()) {
            agent = registry.find(agentId).orElse(null);
        }
        if (agent == null) {
            agent = registry.defaultAgent().orElse(null);
        }
        if (agent == null) {
            return;
        }
        if (agent.id().equals(lastEnvelopeId(session.getId(), "EVO_CODE_AGENT_PROFILE",
                "agentId"))) {
            return;
        }
        bindAgent(session, agent.id());
    }

    /** Binds a profile only when it differs from the most recent bound profile. */
    private void bindProfileIfChanged(eu.kalafatic.evocode.core.model.Session session,
                                      String profileId) {
        eu.kalafatic.evocode.config.profile.ProfileRegistry registry = profileSupplier.get();
        if (registry == null) {
            return;
        }
        eu.kalafatic.evocode.config.profile.ConversationProfile profile = null;
        if (profileId != null && !profileId.isBlank()) {
            profile = registry.find(profileId).orElse(null);
        }
        if (profile == null) {
            profile = registry.defaultProfile().orElse(null);
        }
        if (profile == null) {
            return;
        }
        if (profile.id().equals(lastEnvelopeId(session.getId(),
                "EVO_CODE_CONVERSATION_PROFILE", "profileId"))) {
            return;
        }
        bindProfile(session, profile.id());
    }

    /** Id of the most recent bound envelope of the given source, or "". */
    private String lastEnvelopeId(String sessionId, String source, String idField) {
        List<eu.kalafatic.evocode.core.model.Message> messages =
                sessionSupplier.get().listMessages(sessionId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            eu.kalafatic.evocode.core.model.Message message = messages.get(i);
            if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"" + source + "\"")) {
                try {
                    JsonNode envelope = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(message.content());
                    return envelope.path(idField).asText("");
                } catch (Exception ignored) {
                    return "";
                }
            }
        }
        return "";
    }

    private String handleProfiles(String method, String[] parts,
                                  NanoHTTPD.IHTTPSession session) throws IOException {
        eu.kalafatic.evocode.config.profile.ProfileRegistry registry = profileSupplier.get();
        if (registry == null) {
            throw new IllegalStateException("Profile registry is not available");
        }
        if (parts.length == 2 && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            for (var profile : registry.profiles()) {
                array.add(profileNode(profile));
            }
            return ok(array);
        }
        if (parts.length == 2 && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String id = body.path("id").asText(null);
            if (id == null || id.isBlank()) {
                id = UUID.randomUUID().toString();
            }
            if (registry.find(id).isPresent() && registry.find(id).get().builtin()) {
                throw new IllegalArgumentException("Built-in profiles are immutable");
            }
            var profile = new eu.kalafatic.evocode.config.profile.ConversationProfile(id,
                    body.path("name").asText(id),
                    body.path("description").asText(""),
                    body.path("systemInstructions").asText(""),
                    false);
            return ok(profileNode(registry.register(profile)));
        }
        if (parts.length == 3 && method.equals("DELETE")) {
            registry.unregister(parts[2]);
            ObjectNode node = mapper.createObjectNode();
            node.put("id", parts[2]);
            node.put("removed", true);
            return ok(node);
        }
        if (parts.length == 4 && parts[3].equals("default") && method.equals("POST")) {
            registry.setDefaultProfile(parts[2]);
            return ok(profileNode(registry.find(parts[2]).orElseThrow()));
        }
        throw new NotFoundException("Unknown route segment");
    }

    private ObjectNode profileNode(eu.kalafatic.evocode.config.profile.ConversationProfile profile) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", profile.id());
        node.put("name", profile.name());
        node.put("description", profile.description());
        node.put("systemInstructions", profile.systemInstructions());
        node.put("builtin", profile.builtin());
        boolean isDefault = profileSupplier.get() != null
                && profileSupplier.get().defaultProfile().map(
                        eu.kalafatic.evocode.config.profile.ConversationProfile::id)
                .orElse("").equals(profile.id());
        node.put("default", isDefault);
        return node;
    }

    private String handleAgents(String method, String[] parts,
                                NanoHTTPD.IHTTPSession session) throws IOException {
        eu.kalafatic.evocode.config.agent.AgentRegistry registry = agentSupplier.get();
        if (registry == null) {
            throw new IllegalStateException("Agent registry is not available");
        }
        if (parts.length == 2 && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            for (var agent : registry.agents()) {
                array.add(agentNode(agent));
            }
            return ok(array);
        }
        if (parts.length == 2 && method.equals("POST")) {
            JsonNode body = parseBody(session);
            String id = body.path("id").asText(null);
            if (id == null || id.isBlank()) {
                id = UUID.randomUUID().toString();
            }
            var agent = new eu.kalafatic.evocode.config.agent.AgentDefinition(id,
                    body.path("name").asText(id),
                    body.path("description").asText(""),
                    body.path("role").asText("MAIN"),
                    body.path("systemInstructions").asText(""),
                    stringList(body.path("toolPermissions")),
                    stringList(body.path("restrictions")),
                    body.path("preferredRuntimeId").asText(""),
                    body.path("preferredModel").asText(""),
                    false);
            if (registry.find(id).isPresent() && registry.find(id).get().builtin()) {
                throw new IllegalArgumentException("Built-in agents are immutable");
            }
            return ok(agentNode(registry.register(agent)));
        }
        if (parts.length == 3 && method.equals("DELETE")) {
            registry.unregister(parts[2]);
            ObjectNode node = mapper.createObjectNode();
            node.put("id", parts[2]);
            node.put("removed", true);
            return ok(node);
        }
        if (parts.length == 4 && parts[3].equals("default") && method.equals("POST")) {
            registry.setDefaultAgent(parts[2]);
            return ok(agentNode(registry.find(parts[2]).orElseThrow()));
        }
        throw new NotFoundException("Unknown route segment");
    }

    private ObjectNode agentNode(eu.kalafatic.evocode.config.agent.AgentDefinition agent) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", agent.id());
        node.put("name", agent.name());
        node.put("description", agent.description());
        node.put("role", agent.role());
        node.put("systemInstructions", agent.systemInstructions());
        node.put("preferredRuntimeId", agent.preferredRuntimeId());
        node.put("preferredModel", agent.preferredModel());
        node.put("builtin", agent.builtin());
        ArrayNode permissions = node.putArray("toolPermissions");
        agent.toolPermissions().forEach(permissions::add);
        ArrayNode restrictions = node.putArray("restrictions");
        agent.restrictions().forEach(restrictions::add);
        boolean isDefault = agentSupplier.get() != null
                && agentSupplier.get().defaultAgent().map(
                        eu.kalafatic.evocode.config.agent.AgentDefinition::id)
                .orElse("").equals(agent.id());
        node.put("default", isDefault);
        return node;
    }

    private List<String> stringList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(entry -> result.add(entry.asText("")));
        }
        return result;
    }

    private String handleHarnesses(String method, String[] parts,
                                   NanoHTTPD.IHTTPSession session) {
        eu.kalafatic.evocode.harness.registry.HarnessRegistry registry =
                harnessSupplier.get();
        if (registry == null) {
            registry = new eu.kalafatic.evocode.harness.registry.DefaultHarnessRegistry();
        }
        if (parts.length == 2 && method.equals("GET")) {
            ArrayNode array = mapper.createArrayNode();
            String selected = registry.defaultHarnessId().orElse("");
            for (var harness : registry.harnesses()) {
                array.add(harnessNode(harness, registry, selected));
            }
            return ok(array);
        }
        if (parts.length == 4 && method.equals("POST")) {
            switch (parts[3]) {
                case "default" -> registry.selectDefaultHarness(parts[2]);
                case "enable" -> registry.setHarnessEnabled(parts[2], true);
                case "disable" -> registry.setHarnessEnabled(parts[2], false);
                default -> throw new NotFoundException("Unknown route segment");
            }
            return ok(harnessNode(registry.find(parts[2]).orElseThrow(), registry,
                    registry.defaultHarnessId().orElse("")));
        }
        throw new NotFoundException("Unknown route segment");
    }

    private ObjectNode harnessNode(
            eu.kalafatic.evocode.harness.registry.HarnessDescriptor harness,
            eu.kalafatic.evocode.harness.registry.HarnessRegistry registry,
            String selected) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", harness.id());
        node.put("name", harness.name());
        node.put("description", harness.description());
        node.put("integrated", harness.integrated());
        node.put("available", harness.available());
        boolean enabled = registry.isEnabled(harness.id());
        node.put("enabled", enabled);
        node.put("usable", harness.usable() && enabled);
        node.put("default", harness.id().equals(selected));
        ArrayNode capabilities = node.putArray("capabilities");
        harness.capabilities().forEach(capabilities::add);
        return node;
    }

    // ---- helpers ----

    private static final String API = "/api/v1";

    private static String requireGet(String method, String payload) {
        if (!method.equals("GET")) {
            throw new NotFoundException("Use GET");
        }
        return payload;
    }

    private JsonNode parseBody(NanoHTTPD.IHTTPSession session) throws IOException {
        String body = EvoCodeHttpServer.readBody(session);
        if (body == null || body.isBlank()) {
            return mapper.createObjectNode();
        }
        return mapper.readTree(body);
    }

    private eu.kalafatic.evocode.core.model.Session requireSession(SessionService sessions,
                                                                 String id) {
        return sessions.getSession(id)
                .orElseThrow(() -> new NotFoundException("Unknown session: " + id));
    }

    private ObjectNode workspaceNode(eu.kalafatic.evocode.core.model.Workspace ws) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", ws.id());
        node.put("name", ws.name());
        node.put("mode", ws.mode().name());
        node.put("rootPath", ws.rootPath() != null ? ws.rootPath() : "");
        node.put("createdAt", ws.createdAt().toString());
        ArrayNode repositories = node.putArray("repositories");
        for (RepositoryRef repo : ws.repositories()) {
            ObjectNode repoNode = repositories.addObject();
            repoNode.put("id", repo.id());
            repoNode.put("name", repo.name());
            repoNode.put("localPath", repo.localPath());
            repoNode.put("remoteUrl", repo.remoteUrl() != null ? repo.remoteUrl() : "");
            repoNode.put("branch", repo.branch());
            repoNode.put("accessPolicy", repo.accessPolicy().name());
        }
        return node;
    }

    private static Integer parseIntOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asInt();
        }
        try {
            String text = node.asText("").trim();
            return text.isBlank() ? null : Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int sessionPressure(eu.kalafatic.evocode.core.model.Session s) {
        if (s == null || s.getMetadata() == null) {
            return 0;
        }
        String raw = s.getMetadata().get("evolution.pressure");
        if (raw == null || raw.isBlank()) {
            raw = s.getMetadata().get("evolutionPressure");
        }
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Math.min(100, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String intelligence(String sessionId) {
        var intelligence = intelligenceSupplier.get();
        if (intelligence == null) {
            throw new IllegalStateException("Adaptive intelligence service is unavailable");
        }
        ObjectNode root = mapper.createObjectNode();
        root.put("sessionId", sessionId);
        intelligence.latestIntent(sessionId).ifPresent(v -> root.set("intent", mapper.valueToTree(v)));
        root.set("strategyDecisions", mapper.valueToTree(intelligence.strategyDecisions(sessionId)));
        root.set("opportunities", mapper.valueToTree(intelligence.opportunities(sessionId)));
        intelligence.latestBudget(sessionId).ifPresent(v -> root.set("explorationBudget",
                mapper.valueToTree(v)));
        root.set("progress", mapper.valueToTree(intelligence.progress(sessionId)));
        root.set("hypotheses", mapper.valueToTree(intelligence.hypotheses(sessionId)));
        root.set("contextSnapshots", mapper.valueToTree(intelligence.contextSnapshots(sessionId)));
        root.set("planRevisions", mapper.valueToTree(intelligence.planRevisions(sessionId)));
        var candidateService = candidateSupplier.get();
        if (candidateService != null) {
            List<eu.kalafatic.evocode.core.model.Candidate> stored =
                    candidateService.listBySession(sessionId);
            ArrayNode candidates = mapper.createArrayNode();
            for (var candidate : stored) {
                candidates.add(candidateNode(candidate));
            }
            root.set("candidates", candidates);
            root.set("generations", generationsNode(stored));
            root.set("lineageEdges", lineageEdgesNode(stored));
            stored.stream()
                    .filter(c -> eu.kalafatic.evocode.core.model.Candidate.SELECTED
                            .equals(c.state())
                            || eu.kalafatic.evocode.core.model.Candidate.INTEGRATED
                                    .equals(c.state()))
                    .findFirst()
                    .ifPresent(c -> root.put("selectedCandidateId", c.id()));
        }
        return ok(root);
    }

    /** Per-generation evolutionary summary for trajectory reconstruction. */
    private ArrayNode generationsNode(
            List<eu.kalafatic.evocode.core.model.Candidate> candidates) {
        ArrayNode generations = mapper.createArrayNode();
        int maxGeneration = 0;
        for (var candidate : candidates) {
            maxGeneration = Math.max(maxGeneration, candidate.generation());
        }
        for (int generation = 1; generation <= maxGeneration; generation++) {
            final int gen = generation;
            List<eu.kalafatic.evocode.core.model.Candidate> group = candidates.stream()
                    .filter(c -> c.generation() == gen).toList();
            if (group.isEmpty()) {
                continue;
            }
            ObjectNode node = generations.addObject();
            node.put("generation", generation);
            node.put("candidateCount", group.size());
            node.put("acceptedCount", group.stream()
                    .filter(c -> "ACCEPTED".equals(c.acceptanceStatus())).count());
            node.put("selected", group.stream().anyMatch(c ->
                    eu.kalafatic.evocode.core.model.Candidate.SELECTED.equals(c.state())
                            || eu.kalafatic.evocode.core.model.Candidate.INTEGRATED
                                    .equals(c.state())));
            double bestScore = 0.0;
            String bestCandidateId = "";
            ArrayNode states = mapper.createArrayNode();
            for (var candidate : group) {
                states.add(candidate.state());
                try {
                    JsonNode fitness = mapper.readTree(candidate.fitnessJson());
                    double score = fitness.path("score").asDouble(0.0);
                    if (score >= bestScore) {
                        bestScore = score;
                        bestCandidateId = candidate.id();
                    }
                } catch (Exception ignored) {
                    // malformed fitness metadata does not break observability
                }
            }
            node.put("bestScore", bestScore);
            node.put("bestCandidateId", bestCandidateId);
            node.set("states", states);
        }
        return generations;
    }

    /** Parent-to-descendant lineage edges across generations. */
    private ArrayNode lineageEdgesNode(
            List<eu.kalafatic.evocode.core.model.Candidate> candidates) {
        ArrayNode edges = mapper.createArrayNode();
        for (var candidate : candidates) {
            JsonNode parents = parseJsonOrString(candidate.parentCandidateIdsJson());
            String mutation = "";
            try {
                JsonNode config = mapper.readTree(candidate.experimentConfigJson());
                mutation = config.path("mutationType").asText("");
            } catch (Exception ignored) {
                // mutation type is optional metadata
            }
            if (parents != null && parents.isArray() && parents.size() > 0) {
                for (JsonNode parent : parents) {
                    ObjectNode edge = edges.addObject();
                    edge.put("parentId", parent.asText());
                    edge.put("childId", candidate.id());
                    edge.put("generation", candidate.generation());
                    edge.put("mutation", mutation);
                    edge.put("state", candidate.state());
                }
            } else if (candidate.parentCandidateId() != null
                    && !candidate.parentCandidateId().isBlank()) {
                ObjectNode edge = edges.addObject();
                edge.put("parentId", candidate.parentCandidateId());
                edge.put("childId", candidate.id());
                edge.put("generation", candidate.generation());
                edge.put("mutation", mutation);
                edge.put("state", candidate.state());
            }
        }
        return edges;
    }

    private ObjectNode sessionNode(eu.kalafatic.evocode.core.model.Session s) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", s.getId());
        node.put("title", s.getTitle());
        node.put("workspaceId", s.getWorkspaceId());
        node.put("state", s.getState().name());
        node.put("createdAt", s.getCreatedAt().toString());
        node.put("updatedAt", s.getUpdatedAt().toString());
        node.put("providerId", s.getProviderId() != null ? s.getProviderId() : "");
        node.put("modelId", s.getModelId() != null ? s.getModelId() : "");
        node.put("agentRole", s.getAgentRole().name());
        node.put("engineeringOutcome", s.getEngineeringOutcome().name());
        node.put("orchestrationOutcome", s.getOrchestrationOutcome().name());
        node.put("evolutionPressure", sessionPressure(s));
        if (!s.getMetadata().isEmpty()) {
            ObjectNode meta = node.putObject("metadata");
            s.getMetadata().forEach(meta::put);
        }
        return node;
    }

    private ObjectNode reviewNode(ReviewService.Review review) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", review.id());
        node.put("sessionId", review.sessionId());
        node.put("changeSetId", review.changeSetId());
        node.put("status", review.status().name());
        node.put("approverId", review.approverId() != null ? review.approverId() : "");
        node.put("comment", review.comment() != null ? review.comment() : "");
        node.put("createdAt", review.createdAt().toString());
        if (review.decidedAt() != null) {
            node.put("decidedAt", review.decidedAt().toString());
        }
        return node;
    }

    private ObjectNode statusNode(String status, String message) {
        ObjectNode node = mapper.createObjectNode();
        node.put("status", status);
        node.put("message", message);
        return node;
    }

    /**
     * Minimal lifecycle surface: {@code POST /api/v1/server/shutdown} triggers a graceful
     * shutdown of the owning runtime. Loopback-bound; a server token (when configured)
     * still gates it like every other route.
     */
    private String handleServer(String method, String[] parts) {
        if (parts.length == 3 && parts[2].equals("shutdown") && method.equals("POST")) {
            return ok(serverShutdown());
        }
        throw new NotFoundException("Unknown route: /api/v1/server");
    }

    private JsonNode serverShutdown() {
        ObjectNode node = mapper.createObjectNode();
        Runnable action = shutdownAction;
        node.put("status", "shutting_down");
        node.put("scheduled", action != null);
        if (action != null) {
            // Acknowledge first, then stop after the response has been flushed.
            Thread shutdown = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                action.run();
            }, "evo-code-api-shutdown");
            shutdown.setDaemon(true);
            shutdown.start();
        }
        return node;
    }

    String ok(JsonNode node) {
        return node.toString();
    }

    private ApiPayload payload(String body) {
        return new ApiPayload(200, body);
    }

    private ApiPayload errorPayload(int status, String code, String message, boolean retryable) {
        return new ApiPayload(status, error(code, message, null, retryable));
    }

    /** Top-level error envelope (family TEIP error model shape). */
    public String error(String code, String message, String requestId, boolean retryable) {
        ObjectNode node = mapper.createObjectNode();
        node.put("code", code);
        node.put("message", message != null ? message : "");
        node.put("retryable", retryable);
        node.put("timestamp", Instant.now().toString());
        return node.toString();
    }

    /** 404 inside dispatch. */
    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }
}
