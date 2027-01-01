package eu.kalafatic.evocode.harness.execution;

import eu.kalafatic.evocode.config.git.GitAccountManager;
import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.AdaptiveModelSelector;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import java.util.ArrayList;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.AgentRun;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.EngineeringOutcome;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.ModelPerformance;
import eu.kalafatic.evocode.core.model.Process;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.StructuredInput;
import eu.kalafatic.evocode.core.model.StructuredInputAssembler;
import eu.kalafatic.evocode.core.model.Strategy;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.HypothesisRecord;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.core.service.InterventionService;
import eu.kalafatic.evocode.harness.evolution.EvolutionEngine;
import eu.kalafatic.evocode.harness.intelligence.AdaptiveHarnessCoordinator;
import eu.kalafatic.evocode.harness.intelligence.ExplorationBudgetTracker;
import eu.kalafatic.evocode.harness.intelligence.ProgressTracker;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import eu.kalafatic.evocode.core.service.ProcessService;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.core.service.HandoffService;
import eu.kalafatic.evocode.core.service.ModelPerformanceService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.VerificationService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.core.service.ReviewService;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.memory.ExperienceMemory;
import eu.kalafatic.evocode.harness.memory.ExperienceRetriever;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.strategy.StrategyPlanner;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Session execution engine: submits agent runs for sessions, tracks runtime execution
 * state separately from persisted session state, and enforces cancellation and timeouts.
 *
 * <p>Dependencies are resolved per submission through suppliers so that the durable
 * (SQLite) services are used whenever present, regardless of bundle start order.
 * Long-running work never blocks caller threads.</p>
 *
 * <p>Inference runtime selection follows the explicit chain: per-task override, then
 * per-session selection, then the router default. A missing or disabled runtime fails
 * the task with a clear error — never a silent switch to another runtime.</p>
 */
public final class SessionExecutor {

    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final Supplier<ReviewService> reviewSupplier;
    private final ProviderRegistry providerRegistry;
    private final ModelRouter modelRouter;
    private final RepositoryOperations repositoryOperations;
    private final GitAccountManager gitAccounts;
    private final AgentEngine agentEngine;
    private final ToolCallingAgentLoop agentLoop;
    private final ChangeManager changeManager;
    private final EventBus eventBus;

    private final ExecutorService executor =
            Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "evo-code-session-executor");
                t.setDaemon(true);
                return t;
            });
    private final ConcurrentHashMap<String, Future<?>> running = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicBoolean> cancellations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ModelSelection> taskOverrides = new ConcurrentHashMap<>();
    /** Structured metadata of the current structured turn, per session (agent context). */
    private final ConcurrentHashMap<String, String> structuredMetadata = new ConcurrentHashMap<>();
    private static final String FINALIZATION_KEY = "finalization.status";
    private Supplier<VerificationService> verificationSupplier = () -> null;
    private Supplier<eu.kalafatic.evocode.core.service.ProcessService> processSupplier =
            () -> null;
    private EvaluationEngine evaluationEngine;
    private final eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier
            deterministicVerifier =
            new eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>>
            blockedTools = new java.util.concurrent.ConcurrentHashMap<>();
    private int maxReworkCycles = 2;
    private int stagnationThreshold = 2;
    /**
     * Optional bounded execution timeout per session run (seconds; 0 = disabled).
     * On expiry the run is cancelled through the existing cancellation supplier and
     * finalized as FAILED with an explicit durable timeout reason.
     */
    private volatile long executionTimeoutSeconds =
            Math.max(0, Long.getLong("evo-code.session.timeoutSeconds", 0L));
    private Supplier<BuildResultService> buildResultSupplier = () -> null;
    private Supplier<HandoffService> handoffSupplier = () -> null;
    private StrategyPlanner strategyPlanner;
    private Supplier<ExperienceService> experienceSupplier = () -> null;
    private ExperienceMemory experienceMemory;
    private final ConcurrentHashMap<String, List<String>> retrievedExperienceIds =
            new ConcurrentHashMap<>();
    private Supplier<ModelPerformanceService> modelPerformanceSupplier = () -> null;
    private Supplier<eu.kalafatic.evocode.core.service.AttachmentService> attachmentSupplier =
            () -> null;
    private Supplier<AdaptiveIntelligenceService> intelligenceSupplier = () -> null;
    private Supplier<InterventionService> interventionSupplier = () -> null;
    private Supplier<EvolutionEngine> evolutionSupplier = () -> null;
    private final ProgressTracker progressTracker = new ProgressTracker();
    private final ConcurrentHashMap<String, AdaptiveHarnessCoordinator.Assessment>
            activeAssessments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> planRevisionCounts =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeHypothesisIds =
            new ConcurrentHashMap<>();
    private AdaptiveModelSelector adaptiveModelSelector;

    /** Injects the durable verification store (optional; resolved lazily). */
    public void setVerificationSupplier(Supplier<VerificationService> supplier) {
        this.verificationSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable build/test result store (optional; resolved lazily). */
    public void setBuildResultSupplier(Supplier<BuildResultService> supplier) {
        this.buildResultSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable structured-handoff store (optional; resolved lazily). */
    public void setHandoffSupplier(Supplier<HandoffService> supplier) {
        this.handoffSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the strategy planner (genuine alternative generation/selection). */
    public void setStrategyPlanner(StrategyPlanner planner) {
        this.strategyPlanner = planner;
    }

    /** Injects the durable experience-memory store (optional; resolved lazily). */
    public void setExperienceSupplier(Supplier<ExperienceService> supplier) {
        this.experienceSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable model-performance store (optional; resolved lazily). */
    public void setModelPerformanceSupplier(Supplier<ModelPerformanceService> supplier) {
        this.modelPerformanceSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the adaptive model selector for quality-aware automatic routing. */
    public void setAdaptiveModelSelector(AdaptiveModelSelector selector) {
        this.adaptiveModelSelector = selector;
    }

    /** Injects the durable attachment authority (used for desktop screenshot delivery). */
    public void setAttachmentSupplier(
            Supplier<eu.kalafatic.evocode.core.service.AttachmentService> supplier) {
        this.attachmentSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable adaptive intelligence store (optional; resolved lazily). */
    public void setIntelligenceSupplier(Supplier<AdaptiveIntelligenceService> supplier) {
        this.intelligenceSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable intervention store so accepted REPLAN decisions affect runs. */
    public void setInterventionSupplier(Supplier<InterventionService> supplier) {
        this.interventionSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the existing EvolutionEngine for pressure-gated exploratory execution. */
    public void setEvolutionSupplier(Supplier<EvolutionEngine> supplier) {
        this.evolutionSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * Injects the independent evaluator. When present, a completed implementation is
     * evaluated by a separate model and, on {@code NEEDS_REWORK}, refined through a bounded
     * evolutionary rework loop before the session can complete. When absent, the previous
     * self-certified completion path is preserved (backward compatible).
     */
    public void setEvaluationEngine(EvaluationEngine engine) {
        this.evaluationEngine = engine;
    }

    /** Blocks mutating tools for one session until an approval is granted. */
    public void setBlockedTools(String sessionId, java.util.Collection<String> tools) {
        if (tools == null || tools.isEmpty()) {
            blockedTools.remove(sessionId);
            return;
        }
        blockedTools.put(sessionId, java.util.Set.copyOf(tools));
    }

    /** Sets the optional per-run execution timeout in seconds (0 = disabled). */
    public void setExecutionTimeoutSeconds(long seconds) {
        this.executionTimeoutSeconds = Math.max(0, seconds);
    }

    public long executionTimeoutSeconds() {
        return executionTimeoutSeconds;
    }

    /** Bounds the number of evolutionary rework cycles (default 2). */
    public void setMaxReworkCycles(int maxReworkCycles) {
        this.maxReworkCycles = Math.max(0, maxReworkCycles);
    }

    /**
     * Consecutive identical evaluation findings that trigger stagnation (default 2):
     * when rework repeatedly reports the same problem, the harness stops retrying the
     * same approach and fails the strategy instead of exhausting the rework budget.
     */
    public void setStagnationThreshold(int stagnationThreshold) {
        this.stagnationThreshold = Math.max(1, stagnationThreshold);
    }

    /** Injects the durable process-intelligence store (optional; resolved lazily). */
    public void setProcessSupplier(
            Supplier<eu.kalafatic.evocode.core.service.ProcessService> supplier) {
        this.processSupplier = supplier == null ? () -> null : supplier;
    }

    public SessionExecutor(Supplier<SessionService> sessionSupplier,
                           Supplier<WorkspaceService> workspaceSupplier,
                           Supplier<ReviewService> reviewSupplier,
                           ProviderRegistry providerRegistry, ModelRouter modelRouter,
                           RepositoryOperations repositoryOperations,
                           GitAccountManager gitAccounts, AgentEngine agentEngine,
                           ToolCallingAgentLoop agentLoop, ChangeManager changeManager,
                           EventBus eventBus) {
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.reviewSupplier = Objects.requireNonNull(reviewSupplier, "reviewSupplier");
        this.providerRegistry = Objects.requireNonNull(providerRegistry, "providerRegistry");
        this.modelRouter = Objects.requireNonNull(modelRouter, "modelRouter");
        this.repositoryOperations = Objects.requireNonNull(repositoryOperations,
                "repositoryOperations");
        this.gitAccounts = gitAccounts;
        this.agentEngine = Objects.requireNonNull(agentEngine, "agentEngine");
        this.agentLoop = Objects.requireNonNull(agentLoop, "agentLoop");
        this.changeManager = Objects.requireNonNull(changeManager, "changeManager");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
    }

    /** Convenience constructor for direct (non-OSGi) wiring. */
    public SessionExecutor(SessionService sessionService, WorkspaceService workspaceService,
                           ReviewService reviewService, ProviderRegistry providerRegistry,
                           ModelRouter modelRouter, RepositoryOperations repositoryOperations,
                           GitAccountManager gitAccounts, AgentEngine agentEngine,
                           ToolCallingAgentLoop agentLoop, ChangeManager changeManager,
                           EventBus eventBus) {
        this(() -> sessionService, () -> workspaceService, () -> reviewService,
                providerRegistry, modelRouter, repositoryOperations, gitAccounts, agentEngine,
                agentLoop, changeManager, eventBus);
    }

    /** Submits a task for asynchronous execution in a session. */
    public synchronized void submit(String sessionId, String task) {
        submit(sessionId, task, null, null);
    }

    /**
     * Submits one structured user turn: the main prompt plus quotes, comments and
     * attachments. The canonical model-facing text is generated by the shared assembler
     * and persisted together with the structure, so source references survive reloads,
     * retries and delegation.
     */
    public synchronized void submit(String sessionId, StructuredInput input,
                                    String providerIdOverride, String modelIdOverride) {
        if (input == null || input.isEmpty()) {
            throw new IllegalArgumentException("The submission is empty: enter a prompt "
                    + "or add a quote, comment or attachment");
        }
        String task = StructuredInputAssembler.render(input);
        String metadataJson = StructuredInputJson.writeString(input);
        submitInternal(sessionId, task, metadataJson, providerIdOverride, modelIdOverride);
    }

    /**
     * Submits a task with an optional per-task runtime/model override. The override is
     * validated and used for this run only; the session selection and the configured
     * default remain unchanged.
     */
    public synchronized void submit(String sessionId, String task,
                                    String providerIdOverride, String modelIdOverride) {
        submitInternal(sessionId, task, "", providerIdOverride, modelIdOverride);
    }

    private void submitInternal(String sessionId, String task, String metadataJson,
                                String providerIdOverride, String modelIdOverride) {
        Future<?> active = running.get(sessionId);
        if (active != null && !active.isDone()) {
            throw new IllegalStateException("Session already executing: " + sessionId);
        }
        if (active != null) {
            running.remove(sessionId, active);
        }
        SessionService sessionService = sessionSupplier.get();
        Session session = prepareContinuation(sessionService, sessionId);
        sessionService.appendMessage(sessionId, MessageRole.USER, task, metadataJson);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        cancellations.put(sessionId, cancelled);
        scheduleExecutionTimeout(sessionId, cancelled, timedOut);
        if (metadataJson != null && !metadataJson.isBlank()) {
            structuredMetadata.put(sessionId, metadataJson);
        }
        if (providerIdOverride != null && !providerIdOverride.isBlank()
                || modelIdOverride != null && !modelIdOverride.isBlank()) {
            taskOverrides.put(sessionId, new ModelSelection(providerIdOverride,
                    modelIdOverride));
        }
        Future<?> future = executor.submit(() -> execute(session, task, cancelled,
                timedOut, metadataJson));
        running.put(sessionId, future);
    }

    /** Schedules the bounded timeout for one active execution (identity-checked). */
    private void scheduleExecutionTimeout(String sessionId, AtomicBoolean cancelled,
                                          AtomicBoolean timedOut) {
        long timeout = executionTimeoutSeconds;
        if (timeout <= 0) {
            return;
        }
        java.util.concurrent.CompletableFuture.delayedExecutor(timeout,
                java.util.concurrent.TimeUnit.SECONDS).execute(() -> {
            // Only the still-current execution may be timed out; a completed run or a
            // subsequent continuation has a different token and must not be affected.
            if (cancellations.get(sessionId) == cancelled && !cancelled.get()) {
                timedOut.set(true);
                cancelled.set(true);
            }
        });
    }

    /**
     * Explicit session continuation semantics shared by submit/start:
     * <ul>
     *   <li>CREATED / SUSPENDED / WAITING_FOR_APPROVAL: normal transition to RUNNING;</li>
     *   <li>RUNNING without an active executor (interrupted/stale after restart):
     *       recovered as RUNNING through the validated SUSPENDED intermediate state with
     *       an explicit diagnostic message;</li>
     *   <li>COMPLETED / FAILED / CANCELLED: explicit continuation/retry of the same
     *       session (documented system message, validated transition to RUNNING).</li>
     * </ul>
     * ARCHIVED sessions are rejected; active sessions are rejected before this method.
     */
    private Session prepareContinuation(SessionService sessionService, String sessionId) {
        Session current = sessionService.getSession(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown session: "
                        + sessionId));
        SessionState state = current.getState();
        if (state == SessionState.ARCHIVED) {
            throw new IllegalStateException("Session " + sessionId
                    + " is ARCHIVED; continuation is not permitted");
        }
        clearFinalizationMarker(sessionService, sessionId);
        switch (state) {
            case CREATED, SUSPENDED, WAITING_FOR_APPROVAL ->
                    { return sessionService.transition(sessionId, SessionState.RUNNING); }
            case RUNNING -> {
                // No active executor owns this state: an interrupted/stale RUNNING
                // session. Recover deterministically through a validated transition.
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "Recovered interrupted RUNNING session (no active execution was "
                                + "present); continuing in the same session.");
                sessionService.transition(sessionId, SessionState.SUSPENDED);
                return sessionService.transition(sessionId, SessionState.RUNNING);
            }
            case COMPLETED, FAILED, CANCELLED -> {
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "Explicit continuation of " + state + " session: starting a new "
                                + "run in the same session.");
                return sessionService.transition(sessionId, SessionState.RUNNING);
            }
            case ARCHIVED -> throw new IllegalStateException("Session " + sessionId
                    + " is ARCHIVED; continuation is not permitted");
            default -> throw new IllegalStateException("Session " + sessionId + " is in "
                    + "unsupported state " + state + " for continuation");
        }
    }

    /** Clears a prior terminal finalization marker when a new explicit run starts. */
    private void clearFinalizationMarker(SessionService sessionService, String sessionId) {
        try {
            Session current = sessionService.getSession(sessionId).orElse(null);
            if (current == null || !current.getMetadata().containsKey(FINALIZATION_KEY)) {
                return;
            }
            java.util.Map<String, String> remove = new java.util.LinkedHashMap<>();
            remove.put(FINALIZATION_KEY, null);
            sessionService.updateMetadata(sessionId, remove);
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Could not clear finalization marker for "
                    + sessionId + ": " + e.getMessage());
        }
    }

    /** Requests cancellation of a running session. Idempotent. */
    public void cancel(String sessionId) {
        AtomicBoolean cancelled = cancellations.get(sessionId);
        if (cancelled != null) {
            cancelled.set(true);
        }
    }

    /** True while a session has runtime execution work. */
    public boolean isExecuting(String sessionId) {
        Future<?> future = running.get(sessionId);
        return future != null && !future.isDone();
    }

    private void execute(Session session, String task, AtomicBoolean cancelled,
                         AtomicBoolean timedOut, String structuredJson) {
        runExecution(session, task, cancelled, null, null, timedOut);
    }

    /**
     * Resumes an interrupted session from its latest durable handoff, in the same session
     * (never a new one). Reconstructs the process state, reconciles completed work and
     * continues with a continuation task that explicitly excludes already-completed files.
     */
    public synchronized void resume(String sessionId) {
        if (running.containsKey(sessionId)) {
            throw new IllegalStateException("Session already executing: " + sessionId);
        }
        SessionService sessionService = sessionSupplier.get();
        Session session = sessionService.getSession(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown session: " + sessionId));
        SessionState state = session.getState();
        if (state != SessionState.SUSPENDED && state != SessionState.CREATED) {
            throw new IllegalStateException("Session " + sessionId + " is " + state
                    + "; resume requires SUSPENDED or CREATED");
        }
        HandoffService handoffService = handoffSupplier.get();
        Handoff handoff = handoffService == null
                ? null : handoffService.latest(sessionId).orElse(null);
        if (handoff == null) {
            throw new IllegalStateException("No durable handoff to resume for session "
                    + sessionId);
        }
        sessionService.transition(sessionId, SessionState.RUNNING);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        cancellations.put(sessionId, cancelled);
        scheduleExecutionTimeout(sessionId, cancelled, timedOut);
        sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                "Resuming from durable handoff. Completed: " + handoff.completedWork()
                        + (handoff.remainingWork() != null
                                ? "; Remaining: " + handoff.remainingWork() : "")
                        + (handoff.modifiedFiles() != null
                                && !handoff.modifiedFiles().isBlank()
                                ? "; Files already modified: " + handoff.modifiedFiles() : ""));
        eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_RESUMED, sessionId,
                "{\"handoffId\":\"" + handoff.id() + "\"}"));
        Session resumed = sessionService.getSession(sessionId).orElse(session);
        Future<?> future = executor.submit(() ->
                runExecution(resumed, handoff.objective(), cancelled, handoff, null,
                        timedOut));
        running.put(sessionId, future);
    }

    private void runExecution(Session session, String task, AtomicBoolean cancelled,
                              Handoff resumeHandoff, String parentStrategyId,
                              AtomicBoolean timedOut) {
        String sessionId = session.getId();
        SessionService sessionService = sessionSupplier.get();
        WorkspaceService workspaceService = workspaceSupplier.get();
        ReviewService reviewService = reviewSupplier.get();
        EvoCodeLog.info("execution", "Session " + sessionId + " execution started");
        Workspace workspace = null;
        ModelSelection selection = null;
        Process process = null;
        Strategy strategy = null;
        ProcessService processService = null;
        AgentRole role = null;
        AgentRun run = null;
        try {
            workspace = workspaceService.getWorkspace(session.getWorkspaceId())
                    .orElseThrow(() -> new IllegalStateException("Workspace disappeared: "
                            + session.getWorkspaceId()));

            selection = resolveModel(session);
            AdaptiveHarnessCoordinator.Assessment assessment =
                    coordinator().assess(session, task, workspace);
            activeAssessments.put(sessionId, assessment);
            String taskClass = assessment.intent().taskClass();

            // Persistent process intelligence: the process is the authoritative
            // (non-conversation) representation of the engineering effort.
            processService = processSupplier.get();
            List<ExperienceRetriever.Ranked> retrieved = experienceMemory().retrieve(
                    task, workspace.id(), taskClass, 5);
            if (!retrieved.isEmpty()) {
                retrievedExperienceIds.put(sessionId, retrieved.stream()
                        .map(r -> r.experience().id()).toList());
            }
            String experienceSummary = experienceMemory().retrieveSummary(
                    task, sessionId, workspace.id(), taskClass, 5);
            String effectiveTask = task;
            String interventionText = "";
            if (processService != null) {
                process = processService.ensureProcess(sessionId, task);
                interventionText = applyPendingInterventions(sessionId, processService,
                        process, assessment);
                if (resumeHandoff != null) {
                    strategy = processService.recordStrategy(process.id(),
                            process.currentStrategyId(), "Resume from handoff",
                            "Resuming completed work: " + resumeHandoff.completedWork()
                                    + (resumeHandoff.remainingWork() != null
                                            ? "; remaining: " + resumeHandoff.remainingWork()
                                            : ""),
                            Strategy.EXECUTING);
                } else {
                    String rationale = "Unified adaptive strategy="
                            + assessment.decision().strategy() + ": "
                            + assessment.decision().reason();
                    if (!assessment.planGuidance().isBlank()) {
                        rationale += "\n\n" + assessment.planGuidance();
                    }
                    if (!experienceSummary.isBlank()) {
                        rationale += "\n\nPrior experience applied:\n" + experienceSummary;
                    }
                    strategy = processService.recordStrategy(process.id(), null,
                            "Initial strategy", rationale, Strategy.EXECUTING);
                }
                processService.updateProcess(sessionId, Process.ACTIVE,
                        resumeHandoff != null ? "Resuming from durable handoff"
                                : "Executing adaptive strategy "
                                        + assessment.decision().strategy(), strategy.id());
                processService.recordDecision(process.id(), sessionId, "STRATEGY_SELECTED",
                        resumeHandoff != null ? "Resumed from handoff"
                                : "Selected strategy " + assessment.decision().strategy()
                                        + ": " + assessment.decision().reason(),
                        assessment.planGuidance().isBlank()
                                ? "Task: " + task : assessment.planGuidance(), null);
                processService.recordDecision(process.id(), sessionId,
                        "ADAPTIVE_OPPORTUNITY",
                        "Opportunity score=" + String.format(java.util.Locale.ROOT, "%.2f",
                                assessment.opportunity().score())
                                + ", pressure=" + assessment.decision().evolutionPressure()
                                + ", budget=" + assessment.budget().status(),
                        String.join("; ", assessment.opportunity().reasons()),
                        assessment.decision().strategy() == ExecutionStrategy.EXPLORATORY
                                ? "Bounded candidate exploration authorized"
                                : "Standard direct/planned path selected");
                recordInitialReasoningAndPlan(sessionId, assessment.intent(), assessment.decision());
                if (!explicitSelection(session)) {
                    processService.recordDecision(process.id(), sessionId, "MODEL_SELECTED",
                            "Auto-selected model " + selection.modelId() + " on "
                                    + selection.providerId(),
                            "Adaptive performance-aware routing", null);
                }
                if (!experienceSummary.isBlank()) {
                    processService.recordDecision(process.id(), sessionId,
                            "EXPERIENCE_RETRIEVED",
                            "Retrieved prior experience before strategy selection",
                            experienceSummary, null);
                }
            }
            if (!interventionText.isBlank()) {
                effectiveTask = effectiveTask + "\n\nUser intervention (REPLAN):\n"
                        + interventionText;
            }
            if (!assessment.planGuidance().isBlank()
                    && assessment.decision().strategy() != ExecutionStrategy.EXPLORATORY) {
                effectiveTask = effectiveTask + "\n\n" + assessment.planGuidance();
            }
            if (!experienceSummary.isBlank()) {
                effectiveTask = effectiveTask + "\n\nRelevant prior experience (verified facts are "
                        + "marked; do not repeat failed approaches):\n" + experienceSummary;
            } else if (resumeHandoff != null) {
                effectiveTask = buildResumeTask(effectiveTask, resumeHandoff);
            }

            selection = ensureUsable(selection, session);
            validateRuntime(selection, sessionId);

            role = session.getAgentRole() != null ? session.getAgentRole()
                    : AgentRole.MAIN;

            if (assessment.decision().strategy() == ExecutionStrategy.EXPLORATORY
                    && !assessment.explorationApproaches().isEmpty()
                    && assessment.budget().maxCandidates() > 0) {
                boolean exploratoryHandled = tryExploratory(session, workspace, task,
                        selection, role, processService, strategy, cancelled, assessment,
                        sessionService, reviewService);
                if (exploratoryHandled) {
                    return;
                }
                effectiveTask = effectiveTask + "\n\n" + assessment.planGuidance();
            }
            recordEngineeringOutcome(sessionService, sessionId, EngineeringOutcome.IN_PROGRESS);
            run = agentEngine.startRun(sessionId, role, selection.providerId(),
                    selection.modelId());
            Map<String, Object> services = buildServices(run.id(), sessionId);
            long startMs = System.currentTimeMillis();
            var outcome = agentLoop.run(workspace, session, effectiveTask,
                    selection.providerId(), selection.modelId(), services, cancelled::get);
            recordModelPerformance(sessionId, run.id(), role, selection, outcome.success(),
                    null, System.currentTimeMillis() - startMs, outcome.toolCalls(),
                    outcome.error());

            if (timedOut.get() || cancelled.get()) {
                boolean timeout = timedOut.get();
                String reason = timeout
                        ? "Execution timed out after " + executionTimeoutSeconds + "s"
                        : "Execution cancelled";
                ExecutionState terminal = timeout ? ExecutionState.FAILED
                        : ExecutionState.CANCELLED;
                SessionState sessionTerminal = timeout ? SessionState.FAILED
                        : SessionState.CANCELLED;
                List<ChangeSet> interruptedChanges = safeCollectChanges(workspace, sessionId,
                        run.id());
                boolean preserved = !interruptedChanges.isEmpty();
                agentEngine.finishRun(run.id(), terminal, reason);
                recordProcessOutcome(sessionId, processService, strategy,
                        timeout ? Process.FAILED : Process.CANCELLED, Strategy.FAILED,
                        reason, outcome.summary());
                if (preserved) {
                    recordEngineeringOutcome(sessionService, sessionId,
                            EngineeringOutcome.IMPLEMENTATION_COMPLETED);
                    recordHandoff(sessionId, process != null ? process.id() : null, run.id(),
                            task, outcome.summary(), interruptedChanges, "resume/verify");
                    sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                            "[PRESERVED WORK] " + interruptedChanges.size()
                                    + " change set(s) produced before interruption remain in "
                                    + "the workspace and durable change/handoff evidence; "
                                    + "implementation was not discarded.");
                } else {
                    recordEngineeringOutcome(sessionService, sessionId,
                            EngineeringOutcome.IMPLEMENTATION_FAILED);
                }
                sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                        (timeout ? "[TIMEOUT] " : "[CANCELLED] ") + reason);
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "Terminal execution reason: " + reason);
                sessionService.transition(sessionId, sessionTerminal);
                eventBus.publish(StandardEvent.of(
                        timeout ? EvoCodeEventType.SYSTEM_ERROR : EvoCodeEventType.SYSTEM_INFO,
                        sessionId, "{\"code\":\""
                                + (timeout ? "EXECUTION_TIMEOUT" : "EXECUTION_CANCELLED")
                                + "\",\"message\":\"" + escape(reason) + "\"}"));
                return;
            }
            List<ChangeSet> changeSets = safeCollectChanges(workspace, sessionId, run.id());
            if (!outcome.success()) {
                agentEngine.finishRun(run.id(), ExecutionState.FAILED, outcome.summary());
                if (!changeSets.isEmpty()) {
                    // Recovery: a model/provider/tool-loop finalization failure must not
                    // erase an implementation that already changed the workspace. Verify
                    // the existing changes independently and preserve truthful state.
                    recordEngineeringOutcome(sessionService, sessionId,
                            EngineeringOutcome.IMPLEMENTATION_COMPLETED);
                    sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                            "[RECOVERY] Agent orchestration did not finish cleanly ("
                                    + outcome.summary() + "). " + changeSets.size()
                                    + " existing change set(s) were preserved; running "
                                    + "independent verification before deciding acceptance.");
                    for (var changeSet : changeSets) {
                        try {
                            reviewService.createReview(sessionId, changeSet.id());
                        } catch (RuntimeException ignored) {
                            // review persistence is best-effort; evaluation still runs
                        }
                    }
                    recordHandoff(sessionId, process != null ? process.id() : null,
                            run.id(), task, outcome.summary(), changeSets, "recover/verify");
                    completeWithEvaluation(session, workspace, task, selection, role,
                            changeSets, cancelled, processService, strategy,
                            outcome.summary(), "orchestration failure: " + outcome.summary());
                    return;
                }
                recordEngineeringOutcome(sessionService, sessionId,
                        EngineeringOutcome.IMPLEMENTATION_FAILED);
                recordProcessOutcome(sessionId, processService, strategy, Process.FAILED,
                        Strategy.FAILED, "Execution failed", outcome.summary());
                sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                        "[FAILED] " + outcome.summary());
                safeTransition(sessionService, sessionId, SessionState.FAILED);
                experienceMemory().recordFailure(task, outcome.summary(),
                        "execution failed", sessionId);
                eventBus.publish(StandardEvent.of(EvoCodeEventType.SYSTEM_ERROR, sessionId,
                        "{\"message\":\"Execution failed (runtime="
                                + escape(selection.providerId()) + "), model="
                                + escape(selection.modelId()) + "): "
                                + escape(outcome.summary()) + "\"}"));
                return;
            }

            if (outcome.mutatingToolFailed() && changeSets.isEmpty()) {
                // The agent attempted a state-changing operation, it failed, and no change
                // exists. A final message alone cannot certify this task as complete.
                String failure = "A source modification was attempted but failed and no "
                        + "change was produced; completion cannot be certified. "
                        + (outcome.error() == null ? "" : outcome.error());
                agentEngine.finishRun(run.id(), ExecutionState.FAILED, failure);
                recordProcessOutcome(sessionId, processService, strategy, Process.FAILED,
                        Strategy.FAILED, "mutation failed with no change", failure);
                recordEngineeringOutcome(sessionService, sessionId,
                        EngineeringOutcome.IMPLEMENTATION_FAILED);
                sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                        "[FAILED] " + failure);
                safeTransition(sessionService, sessionId, SessionState.FAILED);
                eventBus.publish(StandardEvent.of(EvoCodeEventType.SYSTEM_ERROR, sessionId,
                        "{\"message\":\"" + escape(failure) + "\"}"));
                return;
            }
            for (var changeSet : changeSets) {
                reviewService.createReview(sessionId, changeSet.id());
            }
            if (!changeSets.isEmpty()) {
                recordEngineeringOutcome(sessionService, sessionId,
                        EngineeringOutcome.IMPLEMENTATION_COMPLETED);
            }
            agentEngine.finishRun(run.id(), ExecutionState.COMPLETED, outcome.summary());
            recordHandoff(sessionId, process != null ? process.id() : null, run.id(), task,
                    outcome.summary(), changeSets, "evaluate");
            completeWithEvaluation(session, workspace, task, selection, role, changeSets,
                    cancelled, processService, strategy, outcome.summary(), null);
            EvoCodeLog.info("execution", "Session " + sessionId + " execution phase complete ("
                    + outcome.toolCalls() + " tool calls, " + outcome.iterations()
                    + " iterations)");
        } catch (Exception e) {
            EvoCodeLog.error("execution", "Session " + sessionId + " execution error", e);
            try {
                AgentRun activeRun = run;
                if (activeRun == null) {
                    List<AgentRun> runs = agentEngine.runsOf(sessionId);
                    if (!runs.isEmpty()) {
                        activeRun = runs.get(runs.size() - 1);
                    }
                }
                if (activeRun != null && activeRun.state() == ExecutionState.RUNNING) {
                    agentEngine.finishRun(activeRun.id(), ExecutionState.FAILED,
                            e.getMessage());
                }
                final String failure = "Execution exception: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName()
                                : e.getMessage());
                if (workspace != null && selection != null && role != null) {
                    List<ChangeSet> changes = activeRun != null
                            ? safeCollectChanges(workspace, sessionId, activeRun.id())
                            : changesFromWorkspace(workspace, sessionId);
                    if (!changes.isEmpty()) {
                        recordEngineeringOutcome(sessionService, sessionId,
                                EngineeringOutcome.IMPLEMENTATION_COMPLETED);
                        sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                                "[RECOVERY] " + failure + " after workspace changes were "
                                        + "produced; changes were preserved and independent "
                                        + "verification is running.");
                        for (var changeSet : changes) {
                            try {
                                reviewService.createReview(sessionId, changeSet.id());
                            } catch (RuntimeException ignored) {
                                // review persistence best effort
                            }
                        }
                        recordHandoff(sessionId, process != null ? process.id() : null,
                                activeRun != null ? activeRun.id() : null, task,
                                failure, changes, "recover/verify");
                        completeWithEvaluation(session, workspace, task, selection, role,
                                changes, new AtomicBoolean(false), processService,
                                strategy, failure, "provider/execution exception");
                        return;
                    }
                }
                recordEngineeringOutcome(sessionService, sessionId,
                        EngineeringOutcome.IMPLEMENTATION_FAILED);
                safeTransition(sessionService, sessionId, SessionState.FAILED);
                eventBus.publish(StandardEvent.of(EvoCodeEventType.SYSTEM_ERROR, sessionId,
                        "{\"message\":\"Execution failed: " + escape(e.getMessage())
                                + "\"}"));
            } catch (Exception transitionError) {
                EvoCodeLog.error("execution", "Failed to mark session " + sessionId
                        + " FAILED", transitionError);
            }
        } finally {
            cleanupAdaptiveState(sessionId);
            running.remove(sessionId);
            cancellations.remove(sessionId, cancelled);
            taskOverrides.remove(sessionId);
            structuredMetadata.remove(sessionId);
            blockedTools.remove(sessionId);
        }
    }

    private AdaptiveHarnessCoordinator coordinator() {
        return new AdaptiveHarnessCoordinator(intelligenceSupplier, experienceSupplier);
    }

    private void recordInitialReasoningAndPlan(String sessionId,
                                               eu.kalafatic.evocode.core.intelligence.IntentSpec intent,
                                               eu.kalafatic.evocode.core.intelligence.StrategyDecision decision) {
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        String now = decision.planSummary();
        if (store == null) {
            return;
        }
        try {
            List<String> taskIds = intent.requirements().stream().map(r -> r.id()).toList();
            int revision = planRevisionCounts.merge(sessionId, 1, Integer::sum);
            String planJson = "{\"strategy\":\"" + decision.strategy().name()
                    + "\",\"taskClass\":\"" + escape(decision.taskClass())
                    + "\",\"objective\":\"" + escape(intent.objective())
                    + "\",\"plan\":\"" + escape(now) + "\"}";
            store.savePlanRevision(new PlanRevision(java.util.UUID.randomUUID().toString(),
                    sessionId, "", revision, "INITIAL", List.of(), taskIds, planJson,
                    System.currentTimeMillis()));
            String statement = "Selected strategy " + decision.strategy() + " can satisfy the objective";
            String predictions = "Independent build/test/acceptance verification passes; no regression or unsafe change.";
            HypothesisRecord hypothesis = store.saveHypothesis(new HypothesisRecord(
                    java.util.UUID.randomUUID().toString(), sessionId, statement, predictions,
                    HypothesisRecord.UNDER_TEST, 0.6, "", "", System.currentTimeMillis(),
                    System.currentTimeMillis()));
            activeHypothesisIds.put(sessionId, hypothesis.id());
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Adaptive reasoning/plan persistence failed: "
                    + e.getMessage());
        }
    }

    private void recordPlanRevision(String sessionId, String reason,
                                    List<String> preservedTaskIds, List<String> taskIds,
                                    String planJson) {
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        if (store == null) {
            return;
        }
        try {
            int revision = planRevisionCounts.merge(sessionId, 1, Integer::sum);
            store.savePlanRevision(new PlanRevision(java.util.UUID.randomUUID().toString(),
                    sessionId, "", revision, reason, preservedTaskIds, taskIds,
                    planJson == null ? "{}" : planJson, System.currentTimeMillis()));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Plan revision persistence failed: " + e.getMessage());
        }
    }

    private void updateActiveHypothesis(String sessionId, String status, double confidence,
                                        String evidence) {
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        if (store == null) {
            return;
        }
        try {
            String id = activeHypothesisIds.get(sessionId);
            HypothesisRecord current = null;
            if (id != null) {
                for (HypothesisRecord h : store.hypotheses(sessionId)) {
                    if (h.id().equals(id)) {
                        current = h;
                        break;
                    }
                }
            }
            if (current == null) {
                List<HypothesisRecord> all = store.hypotheses(sessionId);
                if (!all.isEmpty()) {
                    current = all.get(all.size() - 1);
                }
            }
            if (current != null) {
                store.saveHypothesis(current.withResult(status, confidence, evidence));
            }
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Hypothesis update failed: " + e.getMessage());
        }
    }

    private String applyPendingInterventions(String sessionId, ProcessService processService,
                                             Process process,
                                             AdaptiveHarnessCoordinator.Assessment assessment) {
        InterventionService service = interventionSupplier.get();
        if (service == null || process == null) {
            return "";
        }
        StringBuilder applied = new StringBuilder();
        try {
            List<Intervention> interventions = service.listBySession(sessionId);
            List<String> appliedIds = new ArrayList<>();
            if (processService != null) {
                for (var decision : processService.decisionsOf(process.id())) {
                    if ("INTERVENTION_APPLIED".equals(decision.kind())
                            && decision.summary() != null) {
                        appliedIds.add(decision.summary());
                    }
                }
            }
            for (Intervention i : interventions) {
                if (!Intervention.ACCEPTED.equals(i.status())
                        || !"REPLAN".equals(i.decision())) {
                    continue;
                }
                boolean already = appliedIds.stream().anyMatch(x -> x.contains(i.id()));
                if (already) {
                    continue;
                }
                if (processService != null) {
                    processService.recordDecision(process.id(), sessionId,
                            "INTERVENTION_APPLIED",
                            "Applied REPLAN intervention " + i.id() + ": " + i.content(),
                            "Source=" + (i.sourceReference() == null ? "" : i.sourceReference()),
                            "Prior plan/strategy retained; affected work replanned.");
                }
                applied.append("- [").append(i.id()).append("] ").append(i.content());
                if (i.sourceReference() != null && !i.sourceReference().isBlank()) {
                    applied.append(" (reference: ").append(i.sourceReference()).append(")");
                }
                applied.append("\n");
                recordPlanRevision(sessionId, "INTERVENTION_REPLAN", List.of(),
                        assessment.intent().requirements().stream().map(r -> r.id()).toList(),
                        "{\"reason\":\"INTERVENTION_REPLAN\",\"interventionId\":\""
                                + escape(i.id()) + "\",\"instruction\":\""
                                + escape(i.content()) + "\"}");
            }
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Intervention processing failed: " + e.getMessage());
        }
        return applied.toString();
    }

    private Path baselineRepoDir(Workspace workspace) {
        if (workspace == null) {
            return null;
        }
        for (var repo : workspace.repositories()) {
            if (repo.isWritable() && repo.localPath() != null
                    && java.nio.file.Files.isDirectory(Path.of(repo.localPath()))) {
                return Path.of(repo.localPath());
            }
        }
        if (workspace.rootPath() != null && !workspace.rootPath().isBlank()
                && java.nio.file.Files.isDirectory(Path.of(workspace.rootPath()))) {
            return Path.of(workspace.rootPath());
        }
        return null;
    }

    /**
     * Pressure-gated exploratory execution: delegates to the existing EvolutionEngine
     * (single candidate authority), integrates only a selected verified winner into the
     * protected baseline, then runs normal independent evaluation. Returns false when no
     * verified candidate could be integrated so the caller can fall back to the standard path.
     */
    private boolean tryExploratory(Session session, Workspace workspace, String task,
                                   ModelSelection selection, AgentRole role,
                                   ProcessService processService, Strategy strategy,
                                   AtomicBoolean cancelled,
                                   AdaptiveHarnessCoordinator.Assessment assessment,
                                   SessionService sessionService,
                                   ReviewService reviewService) {
        Path baseline = baselineRepoDir(workspace);
        if (baseline == null) {
            recordPlanRevision(session.getId(), "EXPLORATION_UNAVAILABLE", List.of(),
                    List.of(), "{\"reason\":\"baseline_unavailable\"}");
            return false;
        }
        String sessionId = session.getId();
        Process process = processService == null ? null : processService.getProcess(sessionId).orElse(null);
        String processId = process == null ? null : process.id();
        ExplorationBudgetTracker tracker = new ExplorationBudgetTracker(assessment.budget());
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        EvolutionEngine engine = null;
        try {
            engine = evolutionSupplier.get();
            if (engine == null) {
                recordPlanRevision(session.getId(), "EXPLORATION_UNAVAILABLE", List.of(),
                        List.of(), "{\"reason\":\"engine_unavailable\"}");
                return false;
            }
            EvolutionEngine.EvolutionRequest request = new EvolutionEngine.EvolutionRequest(
                    sessionId, processId, task, workspace, baseline,
                    assessment.explorationApproaches(), selection.providerId(),
                    selection.modelId(), role, assessment.budget().maxCandidates(),
                    assessment.decision().evolutionPressure(), assessment.budget(), tracker,
                    cancelled::get);
            List<EvolutionEngine.CandidateOutcome> outcomes = engine.evolve(request);
            int candidateCount = outcomes == null ? 0 : outcomes.size();
            if (cancelled.get()) {
                tracker.markCancelled("CANCELLED");
                ExplorationBudget cancelledBudget = tracker.snapshot();
                if (store != null && cancelledBudget != null) {
                    store.saveBudget(cancelledBudget);
                }
                updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.2,
                        "Exploratory execution cancelled; standard path cancellation preserved.");
                recordPlanRevision(sessionId, "EXPLORATION_CANCELLED", List.of(),
                        List.of(), "{\"reason\":\"cancelled\",\"stopReason\":\""
                                + escape(tracker.stopReason()) + "\",\"usedGenerations\":"
                                + tracker.usedGenerations() + "}");
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "[EXPLORATORY CANCELLED] Exploration cancelled; preserving cancellation "
                                + "and partial candidate evidence.");
                return false;
            }
            Candidate winner = outcomes == null ? null : outcomes.stream()
                    .map(EvolutionEngine.CandidateOutcome::candidate)
                    .filter(c -> Candidate.SELECTED.equals(c.state()))
                    .findFirst().orElse(null);
            if (winner == null) {
                tracker.stop(candidateCount == 0 ? "NO_CANDIDATES_GENERATED"
                        : "NO_VERIFIED_CANDIDATE");
            } else {
                tracker.stop("SELECTED_CANDIDATE");
            }
            ExplorationBudget used = tracker.snapshot();
            if (store != null && used != null) {
                store.saveBudget(used);
            }
            if (winner == null) {
                updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.25,
                        "Exploratory round produced no verified candidate; standard path retained.");
                recordPlanRevision(sessionId, "EXPLORATION_NO_WINNER", List.of(),
                        List.of(), "{\"reason\":\"no_verified_candidate\",\"stopReason\":\""
                                + escape(tracker.stopReason()) + "\",\"usedCandidates\":"
                                + tracker.usedCandidates() + "}");
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "[EXPLORATORY FALLBACK] No verified candidate was integrated (stop reason: "
                                + tracker.stopReason() + "); standard execution path retained.");
                return false;
            }
            EvolutionEngine.IntegrationResult integration = engine.integrateWinner(
                    sessionId, winner.round(), baseline);
            if (!integration.integrated()) {
                tracker.stop("EXPLORATION_INTEGRATION_FAILED: " + integration.reason());
                ExplorationBudget failedBudget = tracker.snapshot();
                if (store != null && failedBudget != null) {
                    store.saveBudget(failedBudget);
                }
                updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.3,
                        "Exploratory winner integration refused: " + integration.reason());
                recordPlanRevision(sessionId, "EXPLORATION_INTEGRATION_FAILED", List.of(),
                        List.of(), "{\"reason\":\"" + escape(integration.reason()) + "\"}");
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "[EXPLORATORY FALLBACK] Winner integration refused ("
                                + integration.reason() + "); standard execution path retained.");
                return false;
            }
            List<ChangeSet> changes = changeManager.collectChanges(workspace, sessionId,
                    "exploratory-" + winner.id());
            for (ChangeSet changeSet : changes) {
                try {
                    reviewService.createReview(sessionId, changeSet.id());
                } catch (RuntimeException ignored) {
                    // review persistence is best-effort
                }
            }
            updateActiveHypothesis(sessionId, HypothesisRecord.SUPPORTED, 0.85,
                    "Verified candidate " + winner.id() + " selected and integrated.");
            recordPlanRevision(sessionId, "EXPLORATORY_CANDIDATE_INTEGRATED",
                    List.of(), outcomes == null ? List.of() : outcomes.stream()
                            .map(o -> o.candidate().id()).toList(),
                    "{\"winner\":\"" + escape(winner.id()) + "\",\"approaches\":"
                            + assessment.explorationApproaches().size() + ",\"stopReason\":\""
                            + escape(tracker.stopReason()) + "\"}");
            AgentRun parentRun = agentEngine.startRun(sessionId, role,
                    selection.providerId(), selection.modelId());
            agentEngine.finishRun(parentRun.id(), ExecutionState.COMPLETED,
                    "Exploratory winner integrated: " + winner.id());
            sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                    "[EXPLORATORY] Selected verified candidate " + winner.id()
                            + " using approach: " + winner.approach()
                            + " (stop reason: " + tracker.stopReason() + ")");
            completeWithEvaluation(session, workspace, task, selection, role, changes,
                    cancelled, processService, strategy,
                    "Exploratory verified candidate selected: " + winner.id(), null);
            return true;
        } catch (RuntimeException e) {
            String failure = describeFailure(e);
            EvoCodeLog.warn("execution", "Exploratory execution failed; falling back to standard path: "
                    + failure);
            tracker.markExhausted("EXPLORATION_FAILED: " + failure);
            ExplorationBudget failedBudget = tracker.snapshot();
            if (store != null && failedBudget != null) {
                store.saveBudget(failedBudget);
            }
            try {
                if (engine != null) {
                    engine.reconcileFailedRound(sessionId, failure);
                }
            } catch (RuntimeException reconcileError) {
                EvoCodeLog.warn("execution", "Candidate reconciliation failed: "
                        + reconcileError.getMessage());
            }
            updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.25,
                    "Exploratory execution failed: " + failure);
            recordPlanRevision(sessionId, "EXPLORATION_FAILED_FALLBACK", List.of(),
                    List.of(), "{\"reason\":\"" + escape(failure)
                            + "\",\"recovery\":\"standard_path\",\"stopReason\":\""
                            + escape(tracker.stopReason()) + "\"}");
            try {
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "[EXPLORATORY FALLBACK] Exploratory execution failed ("
                                + failure + "); candidate and budget state reconciled; "
                                + "standard execution path retained.");
            } catch (RuntimeException ignored) {
                // fallback remains durable through plan revision and budget
            }
            return false;
        }
    }

    private String describeFailure(Throwable error) {
        StringBuilder out = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 4) {
            if (out.length() > 0) {
                out.append(" <- ");
            }
            out.append(current.getClass().getSimpleName()).append(": ");
            out.append(current.getMessage() == null ? "(no message)" : current.getMessage());
            current = current.getCause();
            depth++;
        }
        return out.toString();
    }

    private String workspaceIdOf(Session session) {
        return session == null || session.getWorkspaceId() == null ? "" : session.getWorkspaceId();
    }

    private String taskClassOf(Session session) {
        AdaptiveHarnessCoordinator.Assessment assessment = session == null ? null
                : activeAssessments.get(session.getId());
        return assessment == null ? "GENERIC" : assessment.intent().taskClass();
    }

    private List<String> assessmentTaskIds(String sessionId) {
        AdaptiveHarnessCoordinator.Assessment assessment = activeAssessments.get(sessionId);
        if (assessment == null) {
            return List.of();
        }
        return assessment.intent().requirements().stream().map(r -> r.id()).toList();
    }

    private ProgressSnapshot recordProgress(Session session, List<ChangeSet> changes,
                                            String evaluationVerdict, String findings,
                                            boolean accepted, boolean failure) {
        AdaptiveHarnessCoordinator.Assessment assessment = activeAssessments.get(session.getId());
        int planRevision = planRevisionCounts.getOrDefault(session.getId(), 1);
        return progressTracker.record(intelligenceSupplier.get(), session.getId(), changes,
                buildResultSupplier.get(), evaluationVerdict, findings, planRevision,
                accepted, failure, stagnationThreshold, session.getWorkspaceId());
    }

    private void cleanupAdaptiveState(String sessionId) {
        activeAssessments.remove(sessionId);
        planRevisionCounts.remove(sessionId);
        activeHypothesisIds.remove(sessionId);
    }

    /**
     * Resolves the effective provider/model pair: per-task override first, then the
     * session selection, then the router default. A partial selection (provider without
     * model) keeps the provider and falls back to the router model, preserving the
     * historical selection semantics. The router is consulted only when needed.
     */
    private ModelSelection resolveModel(Session session) {
        ModelSelection override = taskOverrides.get(session.getId());
        String sessionProvider = session.getProviderId();
        String sessionModel = session.getModelId();
        if (override != null && notBlank(override.providerId())) {
            String model = notBlank(override.modelId()) ? override.modelId()
                    : notBlank(sessionModel) ? sessionModel
                    : routeFallback(session).modelId();
            return new ModelSelection(override.providerId(), model);
        }
        if (notBlank(sessionProvider)) {
            String model = notBlank(sessionModel) ? sessionModel
                    : routeFallback(session).modelId();
            return new ModelSelection(sessionProvider, model);
        }
        if (notBlank(sessionModel)) {
            // Explicit model without an explicit runtime: resolve the runtimes that
            // actually publish it. Never replace the requested model with a default.
            List<ModelSelection> candidates = new ArrayList<>();
            for (var provider : providerRegistry.providers()) {
                try {
                    boolean available = providerRegistry.listModels(provider.providerId())
                            .stream().anyMatch(model -> sessionModel.equals(model.id()));
                    if (available) {
                        candidates.add(new ModelSelection(provider.providerId(),
                                sessionModel));
                    }
                } catch (RuntimeException e) {
                    // discovery failed on this runtime: try the next
                }
            }
            if (candidates.size() == 1) {
                return candidates.get(0);
            }
            if (candidates.size() > 1) {
                throw new ProviderException("Model '" + sessionModel + "' is available on "
                        + "multiple runtimes " + candidates.stream()
                                .map(ModelSelection::providerId).toList()
                        + "; select a runtime explicitly");
            }
            throw new ProviderException("Model '" + sessionModel + "' is not available on "
                    + "any registered runtime; select a compatible model");
        }
        return routeFallback(session);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private ModelSelection routeFallback(Session session) {
        AgentRole role = session.getAgentRole() != null ? session.getAgentRole()
                : AgentRole.MAIN;
        try {
            return modelRouter.resolve(role);
        } catch (ProviderException routerError) {
            // No explicit model configuration anywhere: resolve through the runtime
            // registry — the default runtime first, then the other enabled runtimes.
            // Models with an unknown or large enough context window are preferred so
            // the coding-agent protocol can actually run; tiny toy models are only
            // chosen when nothing better is registered.
            if (providerRegistry instanceof eu.kalafatic.evocode.config.runtime.RuntimeRegistry runtimes) {
                List<eu.kalafatic.evocode.config.runtime.RuntimeInfo> candidates =
                        new java.util.ArrayList<>();
                runtimes.defaultRuntime().ifPresent(candidates::add);
                runtimes.runtimes().stream()
                        .filter(eu.kalafatic.evocode.config.runtime.RuntimeInfo::enabled)
                        .filter(runtime -> candidates.stream().noneMatch(
                                existing -> existing.id().equals(runtime.id())))
                        .forEach(candidates::add);
                // Pass 1a: models with a KNOWN context window large enough for the
                // coding-agent protocol.
                List<ModelSelection> collected = collectAcross(runtimes, candidates,
                        ContextPreference.KNOWN_USABLE);
                if (!collected.isEmpty()) {
                    return choose(collected, "No configured model; using");
                }
                // Pass 1b: models with an unknown context window (preferred over tiny).
                collected = collectAcross(runtimes, candidates,
                        ContextPreference.UNKNOWN_CONTEXT);
                if (!collected.isEmpty()) {
                    ModelSelection chosen = choose(collected,
                            "No model with a known usable context window; using");
                    EvoCodeLog.warn("execution", "No model with a known usable context "
                            + "window; using " + chosen.modelId() + " on runtime "
                            + chosen.providerId());
                    return chosen;
                }
                // Pass 2: any available model, so execution still makes an honest attempt.
                collected = collectAcross(runtimes, candidates, ContextPreference.ANY);
                if (!collected.isEmpty()) {
                    ModelSelection chosen = choose(collected,
                            "Only a minimal-context model is available");
                    EvoCodeLog.warn("execution", "Only a minimal-context model is available ("
                            + chosen.modelId() + " on " + chosen.providerId()
                            + "); the coding-agent protocol may not fit its context window");
                    return chosen;
                }
            }
            throw routerError;
        }
    }

    /** Collects candidate models across all candidate runtimes for one preference pass. */
    private static List<ModelSelection> collectAcross(
            eu.kalafatic.evocode.config.runtime.RuntimeRegistry runtimes,
            List<eu.kalafatic.evocode.config.runtime.RuntimeInfo> candidates,
            ContextPreference preference) {
        List<ModelSelection> collected = new java.util.ArrayList<>();
        for (eu.kalafatic.evocode.config.runtime.RuntimeInfo runtime : candidates) {
            List<ModelDefinition> models;
            try {
                models = runtimes.listModels(runtime.id());
            } catch (RuntimeException e) {
                continue; // discovery failed on this runtime: try the next
            }
            String registeredDefault = candidates.get(0).id().equals(runtime.id())
                    ? runtimes.defaultModel().orElse("") : "";
            collected.addAll(collectModels(runtime.id(), models, registeredDefault,
                    preference));
        }
        return collected;
    }

    /**
     * Chooses among collected candidates: adaptive performance ranking when the selector is
     * available, otherwise the first (preserving the historical default-first behavior).
     */
    private ModelSelection choose(List<ModelSelection> collected, String logPrefix) {
        ModelSelection chosen = adaptiveModelSelector != null
                ? adaptiveModelSelector.select(collected) : collected.get(0);
        EvoCodeLog.info("execution", logPrefix + " " + chosen.modelId() + " on runtime "
                + chosen.providerId());
        return chosen;
    }

    /**
     * Context-window preference used when no model is configured anywhere:
     * {@link #KNOWN_USABLE} requires a known context window >= 4096 tokens,
     * {@link #UNKNOWN_CONTEXT} accepts unknown context windows (the model does
     * not publish its size), {@link #ANY} accepts every available model.
     */
    private enum ContextPreference {
        KNOWN_USABLE,
        UNKNOWN_CONTEXT,
        ANY
    }

    /**
     * Collects candidate models for one runtime: the registered runtime default model when
     * present, else every available model matching the given context preference.
     */
    private static List<ModelSelection> collectModels(String providerId,
            List<ModelDefinition> models, String registeredDefault,
            ContextPreference preference) {
        if (!registeredDefault.isBlank()
                && models.stream().anyMatch(model -> model.id().equals(registeredDefault))) {
            return List.of(new ModelSelection(providerId, registeredDefault));
        }
        List<ModelSelection> result = new java.util.ArrayList<>();
        for (ModelDefinition model : models) {
            if (model.available() && matches(model, preference)) {
                result.add(new ModelSelection(providerId, model.id()));
            }
        }
        return result;
    }

    private static boolean matches(ModelDefinition model, ContextPreference preference) {
        return switch (preference) {
            case KNOWN_USABLE -> model.contextWindowTokens() >= 4096;
            case UNKNOWN_CONTEXT -> model.contextWindowTokens() <= 0;
            case ANY -> true;
        };
    }

    /**
     * Pre-flight validation of the selected runtime/model. Fails fast with a clear
     * message; the selection is never silently replaced by another runtime.
     */
    private void validateRuntime(ModelSelection selection, String sessionId) {
        String providerId = selection.providerId();
        String modelId = selection.modelId();
        if (!providerRegistry.find(providerId).isPresent()) {
            throw new ProviderException("Runtime '" + providerId + "' is not registered");
        }
        if (!providerRegistry.isEnabled(providerId)) {
            throw new ProviderException("Runtime '" + providerId + "' is disabled; "
                    + "enable it or select another runtime");
        }
        List<ModelDefinition> models;
        try {
            models = providerRegistry.listModels(providerId);
        } catch (ProviderException e) {
            // Model discovery unsupported or runtime unreachable: the completion call
            // reports the definitive error.
            EvoCodeLog.warn("execution", "Model discovery on runtime '" + providerId
                    + "' failed: " + e.getMessage());
            return;
        }
        if (modelId == null || modelId.isBlank()) {
            return;
        }
        if (models.isEmpty()) {
            return;
        }
        boolean known = models.stream().anyMatch(m -> m.id().equals(modelId));
        if (!known) {
            throw new ProviderException("Model '" + modelId + "' is not available on "
                    + "runtime '" + providerId + "' (discovered: "
                    + models.stream().limit(5).map(ModelDefinition::id)
                    .collect(java.util.stream.Collectors.joining(", ")) + ")");
        }
    }

    /** Builds the per-run service map the agent loop needs (reused by rework runs). */
    private Map<String, Object> buildServices(String agentRunId, String sessionId) {
        Map<String, Object> services = new HashMap<>();
        services.put("repositoryOperations", repositoryOperations);
        if (gitAccounts != null) {
            services.put("gitAccounts", gitAccounts);
        }
        SessionService sessionService = sessionSupplier.get();
        services.put("sessionService", sessionService);
        services.put("eventBus", eventBus);
        services.put("attachmentService", attachmentSupplier);
        services.put("agentRunId", agentRunId);
        if (sessionService != null) {
            try {
                sessionService.getSession(sessionId).ifPresent(session ->
                        services.put("readOnly", session.getAgentRole() != null
                                && eu.kalafatic.evocode.harness.agent.MultiAgentRuntime
                                        .isReadOnlyRole(session.getAgentRole())));
            } catch (RuntimeException ignored) {
                // role isolation default remains false on lookup failure
            }
        }
        java.util.Set<String> blocked = blockedTools.get(sessionId);
        if (blocked != null && !blocked.isEmpty()) {
            services.put("blockedTools", blocked);
        }
        String structured = structuredMetadata.get(sessionId);
        if (structured == null || structured.isBlank()) {
            structured = latestStructuredMetadata(sessionId);
        }
        if (structured != null && !structured.isBlank()) {
            services.put("structuredInputJson", structured);
        }
        return services;
    }

    /**
     * Latest structured user-turn metadata of the session. Used when no live structured
     * submission is in flight (resume, rework, replan) so the original quote/comment/
     * attachment associations remain available to the agent.
     */
    private String latestStructuredMetadata(String sessionId) {
        SessionService service = sessionSupplier.get();
        if (service == null) {
            return null;
        }
        try {
            var messages = service.listMessages(sessionId);
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).hasMetadata()) {
                    return messages.get(i).metadataJson();
                }
            }
        } catch (RuntimeException e) {
            // best-effort: metadata propagation must never fail execution
        }
        return null;
    }

    /** Records a validated engineering outcome in existing session metadata. */
    private void recordEngineeringOutcome(SessionService sessionService, String sessionId,
                                          EngineeringOutcome target) {
        try {
            Session current = sessionService.getSession(sessionId).orElse(null);
            if (current == null) {
                return;
            }
            EngineeringOutcome from = current.getEngineeringOutcome();
            if (from == target) {
                return;
            }
            if (!EngineeringOutcome.isValidTransition(from, target)) {
                EvoCodeLog.warn("execution", "Ignoring invalid engineering outcome transition "
                        + from + " -> " + target + " for session " + sessionId);
                return;
            }
            sessionService.updateMetadata(sessionId,
                    java.util.Map.of(EngineeringOutcome.KEY, target.name()));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to record engineering outcome " + target
                    + ": " + e.getMessage());
        }
    }

    /** Records a sequence of validated engineering outcomes (best-effort). */
    private void recordEngineeringOutcomes(SessionService sessionService, String sessionId,
                                           EngineeringOutcome... targets) {
        for (EngineeringOutcome target : targets) {
            recordEngineeringOutcome(sessionService, sessionId, target);
        }
    }

    /** Safe state transition for recovery/idempotent paths (never throws). */
    private void safeTransition(SessionService sessionService, String sessionId,
                                SessionState target) {
        try {
            sessionService.withSessionLock(sessionId, () -> {
                Session current = sessionService.getSession(sessionId).orElse(null);
                if (current == null || current.getState() == target) {
                    return null;
                }
                if (SessionState.isValidTransition(current.getState(), target)) {
                    sessionService.transition(sessionId, target);
                }
                return null;
            });
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Safe transition " + target + " skipped for "
                    + sessionId + ": " + e.getMessage());
        }
    }

    /** Collects workspace change sets without failing an execution/recovery path. */
    private List<ChangeSet> safeCollectChanges(Workspace workspace, String sessionId,
                                               String runId) {
        try {
            return changeManager.collectChanges(workspace, sessionId, runId);
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to collect changes for " + sessionId + ": "
                    + e.getMessage());
            return List.of();
        }
    }

    private List<ChangeSet> changesFromWorkspace(Workspace workspace, String sessionId) {
        return safeCollectChanges(workspace, sessionId, null);
    }

    /**
     * Independent evaluation + bounded evolutionary rework. With an evaluator wired, a
     * completed implementation is assessed by a separate model; {@code NEEDS_REWORK}
     * records the failed branch, derives a successor strategy, runs a fresh rework agent
     * and re-evaluates (up to {@link #maxReworkCycles} cycles). Without an evaluator the
     * previous self-certified completion is preserved exactly.
     */
    private void completeWithEvaluation(Session session, Workspace workspace, String task,
            ModelSelection selection, AgentRole role, List<ChangeSet> initialChanges,
            AtomicBoolean cancelled,
            eu.kalafatic.evocode.core.service.ProcessService processService,
            eu.kalafatic.evocode.core.model.Strategy initialStrategy, String initialSummary,
            String orchestrationFailure) {
        String sessionId = session.getId();
        SessionService sessionService = sessionSupplier.get();
        ReviewService reviewService = reviewSupplier.get();
        List<ChangeSet> changes = initialChanges;
        eu.kalafatic.evocode.core.model.Strategy strategy = initialStrategy;
        String summary = initialSummary;

        if (evaluationEngine == null) {
            VerificationService verification = verificationSupplier.get();
            if (verification != null) {
                for (var changeSet : changes) {
                    verification.record(sessionId, changeSet.id(),
                            VerificationService.Verdict.VERIFIED_WITH_LIMITATIONS,
                            "Agent run completed; build/test evidence in tool calls and "
                                    + "process executions");
                }
            }
            if (changes.isEmpty()) {
                recordEngineeringOutcomes(sessionService, sessionId,
                        EngineeringOutcome.VERIFICATION_PASSED, EngineeringOutcome.ACCEPTED);
            } else {
                recordEngineeringOutcome(sessionService, sessionId,
                        EngineeringOutcome.IMPLEMENTATION_COMPLETED);
            }
            recordProcessOutcome(sessionId, processService, strategy,
                    changes.isEmpty() ? Process.COMPLETED : Process.EVALUATING,
                    Strategy.COMPLETED, "Execution completed", summary);
            completeAndTransition(sessionId, sessionService, changes, summary,
                    processService, strategy);
            return;
        }

        String previousFindings = null;
        int repeatCount = 0;
        for (int cycle = 0; cycle <= maxReworkCycles; cycle++) {
            EvaluationEngine.Evaluation evaluation = runEvaluation(session, task, changes,
                    summary, selection);
            if (evaluation.accepted()) {
                recordVerification(sessionId, changes, evaluation);
                recordDecision(processService, sessionId, "EVALUATION_ACCEPTED", evaluation);
                updateStrategy(processService, strategy, Strategy.COMPLETED,
                        evaluation.verdict() + ": " + evaluation.findings());
                experienceMemory().recordSuccess(task, summary, evaluation.findings(),
                        sessionId, workspaceIdOf(session), taskClassOf(session),
                        "verified by " + evaluation.verdict());
                recordExperienceOutcomes(sessionId, true);
                recordProgress(session, changes, evaluation.verdict().name(),
                        evaluation.findings(), true, false);
                updateActiveHypothesis(sessionId, HypothesisRecord.SUPPORTED, 0.85,
                        evaluation.verdict() + ": " + evaluation.findings());
                recordEngineeringOutcomes(sessionService, sessionId,
                        EngineeringOutcome.VERIFICATION_PASSED, EngineeringOutcome.ACCEPTED);
                completeAndTransition(sessionId, sessionService, changes, summary,
                        processService, strategy);
                return;
            }
            if (evaluation.verdict() == EvaluationEngine.Verdict.INCONCLUSIVE) {
                // The LLM evaluator is unavailable/inconclusive. Never complete on that
                // basis: fall back to deterministic build/test evidence, and report the
                // provenance explicitly. A missing evaluator model must not disable
                // objective verification nor create a false success.
                var deterministic = deterministicVerifier.verify(
                        buildResultSupplier.get(), sessionId, changes);
                recordDecision(processService, sessionId, "EVALUATION_INCONCLUSIVE",
                        evaluation);
                if (deterministic.outcome()
                        == eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier
                                .Outcome.PASS) {
                    recordDeterministicVerification(sessionId, changes, deterministic);
                    updateStrategy(processService, strategy, Strategy.COMPLETED,
                            "deterministic verification: " + deterministic.summary());
                    sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                            "[DETERMINISTIC VERIFICATION] " + deterministic.summary()
                                    + ". LLM evaluation unavailable: "
                                    + evaluation.findings());
                    recordProgress(session, changes, "PASS", deterministic.summary(),
                            true, false);
                    updateActiveHypothesis(sessionId, HypothesisRecord.SUPPORTED, 0.75,
                            "Deterministic verification passed: " + deterministic.summary());
                    recordEngineeringOutcomes(sessionService, sessionId,
                            EngineeringOutcome.VERIFICATION_PASSED,
                            EngineeringOutcome.ACCEPTED);
                    completeAndTransition(sessionId, sessionService, changes, summary,
                            processService, strategy);
                    return;
                }
                recordVerification(sessionId, changes, evaluation);
                updateStrategy(processService, strategy, Strategy.FAILED,
                        "inconclusive evaluation: " + evaluation.findings());
                if (deterministic.outcome()
                        == eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier
                                .Outcome.FAIL) {
                    recordDeterministicVerification(sessionId, changes, deterministic);
                    sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                            "[DETERMINISTIC VERIFICATION FAILED] " + deterministic.summary()
                                    + ". LLM evaluation unavailable: "
                                    + evaluation.findings());
                    recordEngineeringOutcomes(sessionService, sessionId,
                            EngineeringOutcome.VERIFICATION_FAILED,
                            EngineeringOutcome.REJECTED);
                    safeTransition(sessionService, sessionId, SessionState.FAILED);
                    experienceMemory().recordFailure(task, deterministic.summary(),
                            "deterministic verification failed", sessionId,
                            workspaceIdOf(session), taskClassOf(session));
                    recordProgress(session, changes, "INCONCLUSIVE",
                            deterministic.summary(), false, true);
                    updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.2,
                            "Deterministic verification failed: " + deterministic.summary());
                    return;
                }
                if (changes.isEmpty()) {
                    sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                            "[EVALUATION INCONCLUSIVE] " + evaluation.findings()
                                    + " (no changes to review; "
                                    + deterministic.summary() + ")");
                    recordEngineeringOutcomes(sessionService, sessionId,
                            EngineeringOutcome.VERIFICATION_FAILED,
                            EngineeringOutcome.REJECTED);
                    safeTransition(sessionService, sessionId, SessionState.FAILED);
                    experienceMemory().recordFailure(task, evaluation.findings(),
                            "inconclusive with no changes", sessionId);
                } else {
                    sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                            "[EVALUATION INCONCLUSIVE] " + evaluation.findings()
                                    + " (requires human review; "
                                    + deterministic.summary() + ")");
                    sessionService.transition(sessionId, SessionState.WAITING_FOR_APPROVAL);
                }
                return;
            }
            if (evaluation.needsRework() && cycle < maxReworkCycles) {
                // Stagnation detection: identical repeated findings mean the current
                // approach is no longer making progress. With a strategy planner this
                // triggers a decision to change approach; without one it stops.
                String findings = evaluation.findings();
                repeatCount = findings != null && findings.equals(previousFindings)
                        ? repeatCount + 1 : 1;
                previousFindings = findings;
                ProgressSnapshot progress = recordProgress(session, changes,
                        evaluation.verdict().name(), findings, false, true);
                updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.35,
                        "Evaluation needs rework: " + findings);
                boolean semanticStagnation = progress.noProgressCount() >= stagnationThreshold
                        && repeatCount < stagnationThreshold;
                if ((repeatCount >= stagnationThreshold || semanticStagnation)
                        && strategyPlanner != null) {
                    updateStrategy(processService, strategy, Strategy.FAILED,
                            "stagnation: " + findings);
                    recordDecision(processService, sessionId, "STAGNATION_DETECTED",
                            evaluation);
                    StrategyPlanner.Plan plan = strategyPlanner.plan(sessionId, strategy,
                            evaluation);
                    AdaptiveHarnessCoordinator.Assessment reassessed = coordinator().reassess(
                            session, task, workspace, "stagnation: " + findings, true, true);
                    activeAssessments.put(sessionId, reassessed);
                    String changedPaths = changePaths(changes);
                    recordPlanRevision(sessionId, "STAGNATION_REPLAN",
                            List.of(), assessmentTaskIds(sessionId),
                            "{\"reason\":\"STAGNATION_REPLAN\",\"strategy\":\""
                                    + reassessed.decision().strategy().name()
                                    + "\",\"plan\":\""
                                    + escape(reassessed.planGuidance()) + "\",\"changed\":\""
                                    + escape(changedPaths) + "\"}");
                    String switchInstruction = plan.approachInstruction();
                    if (!reassessed.planGuidance().isBlank()) {
                        switchInstruction = switchInstruction + "\n\n"
                                + reassessed.planGuidance();
                    }
                    Strategy switched = plan.selected() != null ? plan.selected() : strategy;
                    recordDecision(processService, sessionId, "STRATEGY_SWITCHED",
                            evaluation);
                    eventBus.publish(StandardEvent.of(EvoCodeEventType.STRATEGY_SWITCHED,
                            sessionId, "{\"approach\":\""
                                    + escape(switchInstruction) + "\"}"));
                    sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                            "[Stagnation] switching approach -> " + switchInstruction);
                    ReworkOutcome rework = rework(session, workspace, task, evaluation,
                            switchInstruction, selection, role, cancelled,
                            processService, switched, sessionId);
                    if (rework.terminal()) {
                        sessionService.transition(sessionId, rework.terminalState());
                        return;
                    }
                    changes = rework.changes();
                    strategy = rework.strategy();
                    summary = rework.summary();
                    previousFindings = null;
                    repeatCount = 0;
                    continue;
                }
                if (repeatCount >= stagnationThreshold || semanticStagnation) {
                    updateStrategy(processService, strategy, Strategy.FAILED,
                            "stagnation: " + findings);
                    recordDecision(processService, sessionId, "STAGNATION_DETECTED",
                            evaluation);
                    sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                            "[STAGNATION] " + findings + " (approach not progressing)");
                    sessionService.transition(sessionId, SessionState.FAILED);
                    experienceMemory().recordFailure(task, findings, "stagnation",
                            sessionId, workspaceIdOf(session), taskClassOf(session));
                    updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.15,
                            "Stagnation without recovery: " + findings);
                    recordPlanRevision(sessionId, "STAGNATION_STOP", List.of(),
                            assessmentTaskIds(sessionId),
                            "{\"reason\":\"STAGNATION_NO_STRATEGY_PLANNER\"}");
                    return;
                }
                updateStrategy(processService, strategy, Strategy.FAILED,
                        "rework required: " + evaluation.findings());
                Strategy next;
                String instruction = null;
                AdaptiveHarnessCoordinator.Assessment reassessed = coordinator().reassess(
                        session, task, workspace, "evaluation needs rework", true, false);
                activeAssessments.put(sessionId, reassessed);
                if (strategyPlanner != null) {
                    StrategyPlanner.Plan plan = strategyPlanner.plan(sessionId, strategy,
                            evaluation);
                    next = plan.selected() != null ? plan.selected()
                            : deriveStrategy(processService, strategy, evaluation);
                    instruction = plan.approachInstruction();
                } else {
                    next = deriveStrategy(processService, strategy, evaluation);
                }
                String combinedInstruction = instruction;
                if (!reassessed.planGuidance().isBlank()) {
                    combinedInstruction = (combinedInstruction == null ? ""
                            : combinedInstruction + "\n\n") + reassessed.planGuidance();
                }
                instruction = combinedInstruction;
                recordPlanRevision(sessionId, "EVALUATION_REWORK", List.of(),
                        assessmentTaskIds(sessionId),
                        "{\"reason\":\"EVALUATION_REWORK\",\"plan\":\""
                                + escape(reassessed.planGuidance()) + "\",\"findings\":\""
                                + escape(evaluation.findings()) + "\"}");
                recordDecision(processService, sessionId, "STRATEGY_ADAPTED", evaluation);
                sessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        "[Rework " + (cycle + 1) + "] " + evaluation.findings() + " -> "
                                + (instruction != null ? instruction
                                        : evaluation.recommendedAction()));
                ReworkOutcome rework = rework(session, workspace, task, evaluation,
                        instruction, selection, role, cancelled, processService, next,
                        sessionId);
                if (rework.terminal()) {
                    sessionService.transition(sessionId, rework.terminalState());
                    return;
                }
                changes = rework.changes();
                strategy = rework.strategy();
                summary = rework.summary();
                continue;
            }
            // FAIL / BLOCKED / INCONCLUSIVE, or the rework budget is exhausted.
            updateStrategy(processService, strategy, Strategy.FAILED,
                    evaluation.verdict() + ": " + evaluation.findings());
            recordDecision(processService, sessionId, "EVALUATION_REJECTED", evaluation);
            experienceMemory().recordFailure(task, evaluation.findings(),
                    evaluation.verdict().name(), sessionId, workspaceIdOf(session),
                    taskClassOf(session));
            recordExperienceOutcomes(sessionId, false);
            recordProgress(session, changes, evaluation.verdict().name(),
                    evaluation.findings(), false, true);
            updateActiveHypothesis(sessionId, HypothesisRecord.REFUTED, 0.2,
                    evaluation.verdict() + ": " + evaluation.findings());
            sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                    "[EVALUATION " + evaluation.verdict() + "] " + evaluation.findings());
            recordEngineeringOutcomes(sessionService, sessionId,
                    EngineeringOutcome.VERIFICATION_FAILED,
                    EngineeringOutcome.REJECTED);
            safeTransition(sessionService, sessionId, SessionState.FAILED);
            eventBus.publish(StandardEvent.of(EvoCodeEventType.SYSTEM_ERROR, sessionId,
                    "{\"message\":\"Independent evaluation rejected the result ("
                            + evaluation.verdict() + "): " + escape(evaluation.findings())
                            + "\"}"));
            return;
        }
    }

    /** Runs the independent evaluator as its own (traced) EVALUATOR agent run. */
    private EvaluationEngine.Evaluation runEvaluation(Session session, String task,
            List<ChangeSet> changes, String summary, ModelSelection fallback) {
        ModelSelection selection = evaluationEngine.resolveModel(fallback);
        var evalRun = agentEngine.startRun(session.getId(), AgentRole.EVALUATOR,
                selection.providerId(), selection.modelId());
        String buildStatus = latestOutcome(session.getId(), BuildResult.KIND_BUILD,
                "NOT_RECORDED");
        String testStatus = latestOutcome(session.getId(), BuildResult.KIND_TEST,
                "NOT_RECORDED");
        List<String> changedFiles = new ArrayList<>();
        if (changes != null) {
            for (ChangeSet cs : changes) {
                cs.files().forEach(f -> changedFiles.add(f.path()));
            }
        }
        String buildTestSummary = buildBuildTestSummary(session.getId())
                + "\nstructured: build=" + buildStatus + ", test=" + testStatus;
        EvaluationEngine.Evidence evidence = new EvaluationEngine.Evidence(task, summary,
                buildChangeSummary(changes), buildTestSummary, session.getId(),
                session.getWorkspaceId(), buildStatus, testStatus, "NOT_PROVIDED",
                List.of(), changedFiles, List.of(), List.of(),
                List.of("session:" + session.getId()));
        long startMs = System.currentTimeMillis();
        EvaluationEngine.Evaluation evaluation = evaluationEngine.evaluateWith(evidence,
                selection);
        agentEngine.finishRun(evalRun.id(), ExecutionState.COMPLETED, evaluation.summary());
        recordModelPerformance(session.getId(), evalRun.id(), AgentRole.EVALUATOR, selection,
                evaluation.accepted(), evaluation.verdict().name(),
                System.currentTimeMillis() - startMs, 0, null);
        eventBus.publish(StandardEvent.of(EvoCodeEventType.EVALUATION_COMPLETED,
                session.getId(), "{\"verdict\":\"" + evaluation.verdict() + "\"}"));
        return evaluation;
    }

    private String latestOutcome(String sessionId, String kind, String absent) {
        BuildResultService service = buildResultSupplier.get();
        if (service == null) {
            return absent;
        }
        try {
            List<BuildResult> results = service.listBySession(sessionId);
            BuildResult latest = null;
            for (BuildResult result : results) {
                if (kind.equals(result.kind()) && (latest == null
                        || result.completedAt() != null && (latest.completedAt() == null
                        || result.completedAt().isAfter(latest.completedAt())))) {
                    latest = result;
                }
            }
            if (latest == null) {
                return absent;
            }
            return latest.succeeded() ? "SUCCESS" : "FAILED";
        } catch (RuntimeException e) {
            return absent;
        }
    }

    /** Renders persisted build/test evidence for the evaluator. */
    private String buildBuildTestSummary(String sessionId) {
        BuildResultService service = buildResultSupplier.get();
        if (service == null) {
            return "(no build/test evidence recorded)";
        }
        try {
            List<BuildResult> results = service.listBySession(sessionId);
            if (results.isEmpty()) {
                return "(no build/test evidence recorded for this session)";
            }
            StringBuilder out = new StringBuilder();
            for (BuildResult result : results) {
                out.append("- ").append(result.kind()).append(" [").append(result.outcome())
                        .append("] repo=").append(result.repositoryId())
                        .append(" exit=").append(result.exitCode());
                if (result.command() != null) {
                    out.append(" cmd=").append(result.command());
                }
                out.append('\n');
            }
            return out.toString();
        } catch (RuntimeException e) {
            return "(build/test evidence unavailable: " + e.getMessage() + ")";
        }
    }

    /** Maps an independent verdict onto the persistent verification store. */
    private void recordVerification(String sessionId, List<ChangeSet> changes,
                                    EvaluationEngine.Evaluation evaluation) {
        VerificationService verification = verificationSupplier.get();
        if (verification == null) {
            return;
        }
        VerificationService.Verdict verdict = switch (evaluation.verdict()) {
            case PASS -> VerificationService.Verdict.VERIFIED;
            case PASS_WITH_LIMITATIONS -> VerificationService.Verdict.VERIFIED_WITH_LIMITATIONS;
            case INCONCLUSIVE -> VerificationService.Verdict.PENDING;
            case NEEDS_REWORK -> VerificationService.Verdict.NEEDS_REWORK;
            case FAIL -> VerificationService.Verdict.FAILED;
            case BLOCKED -> VerificationService.Verdict.BLOCKED;
        };
        for (var changeSet : changes) {
            verification.record(sessionId, changeSet.id(), verdict,
                    "Independent evaluation (" + evaluation.confidence() + "): "
                            + evaluation.findings());
        }
    }

    /**
     * Records deterministic (build/test) evidence distinctly from LLM evaluation. The
     * verdict is VERIFIED_WITH_LIMITATIONS because objective commands passed but no
     * semantic model judgement was produced.
     */
    private void recordDeterministicVerification(String sessionId,
            List<ChangeSet> changes,
            eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier.Result result) {
        VerificationService verification = verificationSupplier.get();
        if (verification == null) {
            return;
        }
        VerificationService.Verdict verdict = result.outcome()
                == eu.kalafatic.evocode.harness.evaluation.DeterministicVerifier.Outcome.PASS
                        ? VerificationService.Verdict.VERIFIED_WITH_LIMITATIONS
                        : VerificationService.Verdict.FAILED;
        String detail = "Deterministic verification: " + result.summary()
                + (result.evidence().isEmpty() ? ""
                        : " | " + String.join("; ", result.evidence()));
        for (ChangeSet changeSet : changes) {
            verification.record(sessionId, changeSet.id(), verdict, detail);
        }
    }

    /**
     * Terminal transition shared by the evaluated acceptance path. Idempotent: under the
     * per-session lock, repeated finalization calls are no-ops once the session has left
     * RUNNING or carries a finalization marker; duplicate Completed messages/transitions
     * cannot be produced.
     */
    private void completeAndTransition(String sessionId, SessionService sessionService,
                                       List<ChangeSet> changes, String summary,
                                       eu.kalafatic.evocode.core.service.ProcessService processService,
                                       eu.kalafatic.evocode.core.model.Strategy strategy) {
        sessionService.withSessionLock(sessionId, () -> {
            Session current = sessionService.getSession(sessionId).orElse(null);
            if (current == null) {
                return null;
            }
            String finalizationMarker = current.getMetadata().get(FINALIZATION_KEY);
            if (current.getState() != SessionState.RUNNING
                    || (finalizationMarker != null && !finalizationMarker.isBlank())) {
                EvoCodeLog.info("execution", "Finalization skipped (already finalized) for "
                        + sessionId + " state=" + current.getState());
                return null;
            }
            SessionState next = changes.isEmpty() ? SessionState.COMPLETED
                    : SessionState.WAITING_FOR_APPROVAL;
            sessionService.appendMessage(sessionId, MessageRole.ASSISTANT,
                    "Completed: " + summary);
            if (processService != null) {
                try {
                    processService.updateProcess(sessionId,
                            changes.isEmpty() ? Process.COMPLETED : Process.EVALUATING,
                            summary, strategy != null ? strategy.id() : null);
                } catch (RuntimeException e) {
                    EvoCodeLog.warn("execution", "Failed to update process: " + e.getMessage());
                }
            }
            eventBus.publish(StandardEvent.of(EvoCodeEventType.PROCESS_UPDATED, sessionId,
                    "{\"state\":\"" + next + "\"}"));
            if (SessionState.isValidTransition(current.getState(), next)) {
                sessionService.transition(sessionId, next);
            }
            try {
                sessionService.updateMetadata(sessionId,
                        java.util.Map.of(FINALIZATION_KEY, next.name()));
            } catch (RuntimeException e) {
                EvoCodeLog.warn("execution", "Finalization marker update failed: "
                        + e.getMessage());
            }
            EvoCodeLog.info("execution", "Session " + sessionId + " finished -> " + next);
            return null;
        });
    }

    private void updateStrategy(eu.kalafatic.evocode.core.service.ProcessService service,
                                eu.kalafatic.evocode.core.model.Strategy strategy,
                                String status, String outcome) {
        if (service == null || strategy == null) {
            return;
        }
        try {
            service.updateStrategy(strategy.id(), status, outcome);
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to update strategy: " + e.getMessage());
        }
    }

    private eu.kalafatic.evocode.core.model.Strategy deriveStrategy(
            eu.kalafatic.evocode.core.service.ProcessService service,
            eu.kalafatic.evocode.core.model.Strategy parent,
            EvaluationEngine.Evaluation evaluation) {
        if (service == null || parent == null) {
            return null;
        }
        try {
            return service.recordStrategy(parent.processId(), parent.id(),
                    "Rework after " + evaluation.verdict(), evaluation.recommendedAction(),
                    eu.kalafatic.evocode.core.model.Strategy.EXECUTING);
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to derive strategy: " + e.getMessage());
            return null;
        }
    }

    private void recordDecision(eu.kalafatic.evocode.core.service.ProcessService service,
                                String sessionId, String kind,
                                EvaluationEngine.Evaluation evaluation) {
        if (service == null) {
            return;
        }
        try {
            String processId = service.getProcess(sessionId).map(p -> p.id()).orElse(null);
            if (processId != null) {
                service.recordDecision(processId, sessionId, kind,
                        evaluation.verdict() + ": " + evaluation.findings(),
                        "Evaluation evidence: " + evaluation.findings(),
                        evaluation.recommendedAction());
                eventBus.publish(StandardEvent.of(EvoCodeEventType.DECISION_RECORDED, sessionId,
                        "{\"kind\":\"" + kind + "\"}"));
            }
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to record decision: " + e.getMessage());
        }
    }

    /** Renders the change sets (with diffs) as the evaluator's evidence. */
    private static String buildChangeSummary(List<ChangeSet> changes) {
        if (changes == null || changes.isEmpty()) {
            return "(no changes recorded)";
        }
        StringBuilder out = new StringBuilder();
        for (ChangeSet changeSet : changes) {
            out.append("- ").append(changeSet.summary()).append('\n');
            for (var file : changeSet.files()) {
                out.append("  * ").append(file.path()).append(" [").append(file.status())
                        .append("]\n");
                if (file.diff() != null && !file.diff().isBlank()) {
                    out.append(file.diff()).append('\n');
                }
            }
        }
        return out.toString();
    }

    /** Frames the rework task from the evaluator's findings and the selected approach. */
    private static String reworkTask(String task, EvaluationEngine.Evaluation evaluation,
                                     String approachInstruction) {
        return "REWORK REQUESTED. Original task:\n" + task
                + "\n\nIndependent evaluation findings:\n" + evaluation.findings()
                + "\n\nRecommended action:\n" + evaluation.recommendedAction()
                + (approachInstruction != null && !approachInstruction.isBlank()
                        ? "\n\nSelected approach:\n" + approachInstruction : "")
                + "\n\nRework the implementation to address these findings using the "
                + "selected approach, then verify.";
    }

    /** One rework/switch agent execution: runs the loop and returns the outcome. */
    private record ReworkOutcome(boolean terminal, SessionState terminalState,
                                 List<ChangeSet> changes, String summary, Strategy strategy) {
    }

    /** Runs one rework (or strategy-switch) agent and collects its changes. */
    private ReworkOutcome rework(Session session, Workspace workspace, String task,
                                 EvaluationEngine.Evaluation evaluation,
                                 String instruction, ModelSelection selection, AgentRole role,
                                 AtomicBoolean cancelled, ProcessService processService,
                                 Strategy nextStrategy, String sessionId) {
        var reworkRun = agentEngine.startRun(sessionId, role, selection.providerId(),
                selection.modelId());
        long startMs = System.currentTimeMillis();
        var outcome = agentLoop.run(workspace, session, reworkTask(task, evaluation,
                instruction), selection.providerId(), selection.modelId(),
                buildServices(reworkRun.id(), sessionId), cancelled::get);
        recordModelPerformance(sessionId, reworkRun.id(), role, selection, outcome.success(),
                null, System.currentTimeMillis() - startMs, outcome.toolCalls(),
                outcome.error());
        if (cancelled.get()) {
            agentEngine.finishRun(reworkRun.id(), ExecutionState.CANCELLED,
                    outcome.summary());
            updateStrategy(processService, nextStrategy, Strategy.FAILED, "cancelled");
            return new ReworkOutcome(true, SessionState.CANCELLED, null, null, null);
        }
        if (!outcome.success()) {
            agentEngine.finishRun(reworkRun.id(), ExecutionState.FAILED, outcome.summary());
            updateStrategy(processService, nextStrategy, Strategy.FAILED, outcome.summary());
            return new ReworkOutcome(true, SessionState.FAILED, null, null, null);
        }
        agentEngine.finishRun(reworkRun.id(), ExecutionState.COMPLETED, outcome.summary());
        List<ChangeSet> changes = changeManager.collectChanges(workspace, sessionId,
                reworkRun.id());
        for (var changeSet : changes) {
            reviewSupplier.get().createReview(sessionId, changeSet.id());
        }
        recordHandoff(sessionId, nextStrategy != null ? nextStrategy.processId() : null,
                reworkRun.id(), task, outcome.summary(), changes, "evaluate");
        return new ReworkOutcome(false, null, changes, outcome.summary(), nextStrategy);
    }

    /** Records a durable structured handoff at an agent-run boundary (best-effort). */
    private void recordHandoff(String sessionId, String processId, String agentRunId,
                               String task, String summary, List<ChangeSet> changes,
                               String recommendedNextAction) {
        HandoffService service = handoffSupplier.get();
        if (service == null) {
            return;
        }
        try {
            service.record(new Handoff(UUID.randomUUID().toString(), sessionId, processId,
                    agentRunId, task, null, summary, null, null, changePaths(changes), null,
                    null, recommendedNextAction, java.time.Instant.now()));
            eventBus.publish(StandardEvent.of(EvoCodeEventType.HANDOFF_RECORDED, sessionId,
                    "{\"agentRunId\":\"" + (agentRunId != null ? agentRunId : "") + "\"}"));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to record handoff: " + e.getMessage());
        }
    }

    /** Comma-separated changed-file paths for a handoff's modified-files summary. */
    private static String changePaths(List<ChangeSet> changes) {
        if (changes == null || changes.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (ChangeSet changeSet : changes) {
            for (var file : changeSet.files()) {
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(file.path());
            }
        }
        return out.toString();
    }

    /**
     * Persists the process/strategy outcome and a decision record. Best-effort: a
     * persistence failure must never corrupt the session's execution result.
     */
    private void recordProcessOutcome(String sessionId,
                                      eu.kalafatic.evocode.core.service.ProcessService service,
                                      eu.kalafatic.evocode.core.model.Strategy strategy,
                                      String processState, String strategyState,
                                      String decisionKind, String outcome) {
        if (service == null) {
            return;
        }
        try {
            String strategyId = strategy != null ? strategy.id() : null;
            if (strategy != null) {
                service.updateStrategy(strategy.id(), strategyState, outcome);
            }
            service.updateProcess(sessionId, processState, outcome, strategyId);
            String processId = service.getProcess(sessionId)
                    .map(p -> p.id()).orElse(null);
            service.recordDecision(processId, sessionId, decisionKind, outcome,
                    "Execution evidence: " + outcome, null);
            eventBus.publish(StandardEvent.of(EvoCodeEventType.PROCESS_UPDATED, sessionId,
                    "{\"state\":\"" + processState + "\",\"decision\":\""
                            + decisionKind + "\"}"));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("execution", "Failed to record process outcome: " + e.getMessage());
        }
    }

    /** Builds the continuation task for a durable-handoff resume (duplicate-safe). */
    private static String buildResumeTask(String task, Handoff handoff) {
        StringBuilder out = new StringBuilder("RESUME REQUESTED. Original objective:\n")
                .append(task != null && !task.isBlank() ? task : handoff.objective());
        if (handoff.completedWork() != null && !handoff.completedWork().isBlank()) {
            out.append("\n\nAlready completed (do not redo):\n").append(handoff.completedWork());
        }
        if (handoff.modifiedFiles() != null && !handoff.modifiedFiles().isBlank()) {
            out.append("\n\nFiles already modified (do not duplicate):\n")
                    .append(handoff.modifiedFiles());
        }
        if (handoff.remainingWork() != null && !handoff.remainingWork().isBlank()) {
            out.append("\n\nRemaining work:\n").append(handoff.remainingWork());
        }
        if (handoff.knownProblems() != null && !handoff.knownProblems().isBlank()) {
            out.append("\n\nKnown problems to address:\n").append(handoff.knownProblems());
        }
        if (handoff.recommendedNextAction() != null
                && !handoff.recommendedNextAction().isBlank()) {
            out.append("\n\nRecommended next action:\n").append(handoff.recommendedNextAction());
        }
        out.append("\n\nContinue the process from this checkpoint.");
        return out.toString();
    }

    /** Returns the (lazily constructed) experience memory over the injected store. */
    private ExperienceMemory experienceMemory() {
        if (experienceMemory == null) {
            experienceMemory = new ExperienceMemory(experienceSupplier, eventBus);
        }
        return experienceMemory;
    }

    /** Records whether the experience retrieved for this session improved the outcome. */
    private void recordExperienceOutcomes(String sessionId, boolean improved) {
        List<String> ids = retrievedExperienceIds.remove(sessionId);
        if (ids == null || ids.isEmpty()) {
            return;
        }
        for (String id : ids) {
            experienceMemory().recordOutcome(id, improved);
        }
    }

    /** Records one model-performance sample (best-effort). */
    private void recordModelPerformance(String sessionId, String agentRunId, AgentRole role,
                                        ModelSelection selection, boolean success,
                                        String evaluationVerdict, long durationMs,
                                        int toolCalls, String error) {
        ModelPerformanceService service = modelPerformanceSupplier.get();
        if (service == null) {
            return;
        }
        try {
            service.record(new ModelPerformance(UUID.randomUUID().toString(),
                    selection.providerId(), selection.modelId(), sessionId, agentRunId,
                    role != null ? role.name() : null, success, evaluationVerdict,
                    durationMs, toolCalls, error, Instant.now()));
            eventBus.publish(StandardEvent.of(EvoCodeEventType.MODEL_PERFORMANCE_RECORDED,
                    sessionId, "{\"providerId\":\"" + escape(selection.providerId())
                            + "\",\"modelId\":\"" + escape(selection.modelId())
                            + "\",\"success\":" + success + "}"));
        } catch (RuntimeException e) {
            // performance persistence is best-effort
        }
    }

    /** True when the session's model selection was made explicitly by a user/override. */
    private boolean explicitSelection(Session session) {
        return taskOverrides.containsKey(session.getId()) || notBlank(session.getProviderId());
    }

    /**
     * Ensures the selected model is usable. Explicit selections fail fast (never silently
     * switched). An auto-resolved selection whose provider is unreachable is substituted
     * with another enabled provider when one is available.
     */
    private ModelSelection ensureUsable(ModelSelection selection, Session session) {
        if (explicitSelection(session)) {
            return selection;
        }
        try {
            ConnectionTestResult test = providerRegistry.testConnection(selection.providerId());
            if (test.success()) {
                return selection;
            }
        } catch (RuntimeException e) {
            // unknown/unreachable provider: fall through to substitution
        }
        ModelSelection substitute = findSubstitute(selection);
        if (substitute != null) {
            recordProviderSubstituted(session.getId(), selection, substitute);
            return substitute;
        }
        return selection;
    }

    /** Finds alternative enabled providers/models with a usable context window, choosing the
     *  best by observed performance when the adaptive selector is available. */
    private ModelSelection findSubstitute(ModelSelection failed) {
        List<ModelSelection> candidates = new java.util.ArrayList<>();
        try {
            for (LlmProvider provider : providerRegistry.providers()) {
                if (provider.providerId().equals(failed.providerId())) {
                    continue;
                }
                if (!providerRegistry.isEnabled(provider.providerId())) {
                    continue;
                }
                ConnectionTestResult test;
                try {
                    test = providerRegistry.testConnection(provider.providerId());
                } catch (RuntimeException e) {
                    continue;
                }
                if (!test.success()) {
                    continue;
                }
                List<ModelDefinition> models;
                try {
                    models = providerRegistry.listModels(provider.providerId());
                } catch (RuntimeException e) {
                    continue;
                }
                Optional<ModelDefinition> usable = models.stream()
                        .filter(ModelDefinition::available)
                        .filter(model -> model.contextWindowTokens() >= 4096
                                || model.contextWindowTokens() <= 0)
                        .findFirst();
                if (usable.isPresent()) {
                    candidates.add(new ModelSelection(provider.providerId(),
                            usable.get().id()));
                }
            }
        } catch (RuntimeException e) {
            // no substitute available
        }
        if (candidates.isEmpty()) {
            return null;
        }
        if (adaptiveModelSelector != null) {
            ModelSelection best = adaptiveModelSelector.select(candidates);
            if (best != null) {
                return best;
            }
        }
        return candidates.get(0);
    }

    private void recordProviderSubstituted(String sessionId, ModelSelection from,
                                           ModelSelection to) {
        eventBus.publish(StandardEvent.of(EvoCodeEventType.PROVIDER_SUBSTITUTED, sessionId,
                "{\"from\":\"" + escape(from.providerId()) + "\",\"to\":\""
                        + escape(to.providerId()) + "\"}"));
        ProcessService service = processSupplier.get();
        if (service != null) {
            try {
                String processId = service.getProcess(sessionId).map(Process::id).orElse(null);
                if (processId != null) {
                    service.recordDecision(processId, sessionId, "PROVIDER_SUBSTITUTED",
                            "Substituted unavailable provider '" + from.providerId()
                                    + "' with '" + to.providerId() + "'",
                            "Unavailable: " + from.providerId(), to.providerId());
                }
            } catch (RuntimeException e) {
                // decision persistence is best-effort
            }
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
