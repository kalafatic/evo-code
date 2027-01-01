package eu.kalafatic.evocode.harness.agent;

import eu.kalafatic.evocode.config.git.GitAccountManager;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.service.DelegationService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Genuine dynamic multi-agent runtime: coordinates multiple concurrent sub-agent executions
 * within a single parent session. Each delegated subtask runs through the native
 * {@link ToolCallingAgentLoop} under its own {@link eu.kalafatic.evocode.core.model.AgentRun}
 * identity (parent/child relationship via {@code parentAgentRunId}), and is durably recorded
 * as a {@link Delegation}.
 *
 * <p>The runtime is the single authority for delegated execution:
 * <ul>
 *   <li>dynamic agent instantiation — each subtask is a distinct role/model instance;</li>
 *   <li>independent execution contexts — each subtask has its own agent run and services map;</li>
 *   <li>asynchronous + concurrent execution — a bounded worker pool runs independent subtasks
 *       in parallel;</li>
 *   <li>dependency management — a subtask only runs once its declared dependencies complete,
 *       and is blocked when a dependency fails;</li>
 *   <li>task ownership + conflict detection — declared file ownership is checked up-front and
 *       conflicting subtasks are failed with a conflict event, never allowed to race;</li>
 *   <li>agent lifecycle + cancellation propagation — cancelling the parent cancels children;</li>
 *   <li>failure handling + result collection — every outcome is collected and returned;</li>
 *   <li>resource limits — {@link #setMaxConcurrent(int)} caps concurrent subagents.</li>
 * </ul>
 */
public final class MultiAgentRuntime {

    /** One delegated subtask specification. */
    public record SubTask(
            String id,
            String task,
            AgentRole role,
            String providerId,
            String modelId,
            List<String> dependencies,
            List<String> ownsFiles
    ) {
        public SubTask {
            Objects.requireNonNull(task, "task");
            role = role == null ? AgentRole.ANALYZER : role;
            dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
            ownsFiles = ownsFiles == null ? List.of() : List.copyOf(ownsFiles);
        }
    }

    /** Result of one delegated subtask. */
    public record DelegationResult(
            String id,
            boolean success,
            AgentRole role,
            String runId,
            String modelId,
            String summary,
            String error,
            int toolCalls,
            int iterations,
            String state
    ) {
    }

    /** The parent execution context a delegation runs within. */
    public interface Context {
        Session session();

        Workspace workspace();

        RepositoryOperations repositories();

        GitAccountManager gitAccounts();

        BooleanSupplier cancellationRequested();

        String parentRunId();

        default int delegationDepth() {
            return 0;
        }

        default boolean delegationAllowed() {
            return true;
        }
    }

    private final ProviderRegistry providers;
    private final ModelRouter modelRouter;
    private final ToolCallingAgentLoop loop;
    private final AgentEngine agentEngine;
    private final EventBus eventBus;
    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<DelegationService> delegationSupplier;
    private final Supplier<ToolEngine> toolEngineSupplier;
    private volatile Supplier<eu.kalafatic.evocode.core.service.AttachmentService>
            attachmentSupplier = () -> null;
    private volatile int maxConcurrent = 4;
    /** Per-child hard timeout in seconds (default 600s; property override supported); 0 disables a deadline. */
    private volatile long childTimeoutSeconds = Math.max(0L,
            Long.getLong("evo-code.delegation.childTimeoutSeconds", 600L));
    /** Maximum nested delegation depth (root=0). */
    private volatile int maxDelegationDepth = Math.max(1,
            Integer.getInteger("evo-code.delegation.maxDepth", 2));
    /** Duplicate-delegation guard: keys of delegations currently executing in this runtime. */
    private final Set<String> activeDelegateKeys = ConcurrentHashMap.newKeySet();
    /** Serializes insert/update persistence per delegation id. */
    private final ConcurrentHashMap<String, Object> persistLocks = new ConcurrentHashMap<>();

    /** Read-only roles: mutating tools are blocked and OS isolation is read-only. */
    public static boolean isReadOnlyRole(AgentRole role) {
        return role == AgentRole.TESTER || role == AgentRole.REVIEWER
                || role == AgentRole.ARCHITECT;
    }

    public MultiAgentRuntime(ProviderRegistry providers, ModelRouter modelRouter,
                             ToolCallingAgentLoop loop, AgentEngine agentEngine,
                             EventBus eventBus, Supplier<SessionService> sessionSupplier,
                             Supplier<DelegationService> delegationSupplier) {
        this(providers, modelRouter, loop, agentEngine, eventBus, sessionSupplier,
                delegationSupplier, () -> null);
    }

    public MultiAgentRuntime(ProviderRegistry providers, ModelRouter modelRouter,
                             ToolCallingAgentLoop loop, AgentEngine agentEngine,
                             EventBus eventBus, Supplier<SessionService> sessionSupplier,
                             Supplier<DelegationService> delegationSupplier,
                             Supplier<ToolEngine> toolEngineSupplier) {
        this.providers = Objects.requireNonNull(providers, "providers");
        this.modelRouter = Objects.requireNonNull(modelRouter, "modelRouter");
        this.loop = Objects.requireNonNull(loop, "loop");
        this.agentEngine = Objects.requireNonNull(agentEngine, "agentEngine");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier");
        this.delegationSupplier = delegationSupplier == null ? () -> null : delegationSupplier;
        this.toolEngineSupplier = toolEngineSupplier == null ? () -> null : toolEngineSupplier;
    }

    /** Bounds concurrent sub-agent execution (resource limit). */
    public void setMaxConcurrent(int maxConcurrent) {
        this.maxConcurrent = Math.max(1, maxConcurrent);
    }

    /** Sets the per-child execution timeout in seconds (0 = unbounded). */
    public void setChildTimeoutSeconds(long childTimeoutSeconds) {
        this.childTimeoutSeconds = Math.max(0, childTimeoutSeconds);
    }

    public long childTimeoutSeconds() {
        return childTimeoutSeconds;
    }

    public void setMaxDelegationDepth(int maxDelegationDepth) {
        this.maxDelegationDepth = Math.max(1, maxDelegationDepth);
    }

    /** Injects attachment service supplier for vision-enabled delegated agents. */
    public void setAttachmentSupplier(
            Supplier<eu.kalafatic.evocode.core.service.AttachmentService> supplier) {
        this.attachmentSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * Latest structured user-turn metadata of the parent session. Delegated agents
     * receive it as machine-readable context so quote/comment/attachment associations
     * survive delegation and replanning.
     */
    private String latestStructuredMetadata(String sessionId) {
        SessionService service = sessionSupplier.get();
        if (service == null) {
            return null;
        }
        try {
            java.util.List<eu.kalafatic.evocode.core.model.Message> messages =
                    service.listMessages(sessionId);
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).hasMetadata()) {
                    return messages.get(i).metadataJson();
                }
            }
        } catch (RuntimeException e) {
            // Metadata propagation is best-effort; it must never fail delegation.
        }
        return null;
    }

    /**
     * Runs the given subtasks concurrently (respecting dependencies and the concurrency
     * bound), collects their results and returns them in submission order.
     */
    public List<DelegationResult> run(List<SubTask> tasks, Context context) {
        if (tasks == null || tasks.isEmpty()) {
            return List.of();
        }
        if (!context.delegationAllowed()
                || context.delegationDepth() >= maxDelegationDepth) {
            String message = !context.delegationAllowed()
                    ? "Delegation is not permitted for this agent role"
                    : "Maximum delegation depth exceeded (" + maxDelegationDepth + ")";
            List<DelegationResult> denied = new ArrayList<>();
            for (SubTask task : tasks) {
                if (task != null) {
                    denied.add(new DelegationResult(task.id(), false, task.role(), null,
                            task.modelId(), null, message, 0, 0, Delegation.FAILED));
                }
            }
            return denied;
        }
        Map<String, SubTask> byId = new LinkedHashMap<>();
        for (SubTask task : tasks) {
            byId.put(task.id() != null ? task.id() : UUID.randomUUID().toString(), task);
        }

        // Conflict detection: declared file ownership must be unique among the batch.
        Map<String, String> owner = new HashMap<>();
        Map<String, String> conflicts = new HashMap<>();
        for (Map.Entry<String, SubTask> entry : byId.entrySet()) {
            for (String file : entry.getValue().ownsFiles()) {
                String existing = owner.get(file);
                if (existing != null && !existing.equals(entry.getKey())) {
                    conflicts.putIfAbsent(entry.getKey(),
                            "Resource conflict: '" + file + "' is also owned by subtask "
                                    + existing);
                } else if (existing == null) {
                    owner.put(file, entry.getKey());
                }
            }
        }

        // Durably record every delegation up-front (conflicting ones fail immediately).
        // Duplicate delegation is prevented both within this process (active keys) and
        // across restarts (a completed delegation of the same parent/role/task is reused
        // instead of executed again).
        Map<String, DelegationResult> done = new LinkedHashMap<>();
        List<Delegation> existing = List.of();
        DelegationService delegationService = delegationSupplier.get();
        if (delegationService != null) {
            try {
                existing = delegationService.listBySession(context.session().getId());
            } catch (RuntimeException ignored) {
                // duplicate lookup is best-effort; execution still proceeds
            }
        }
        Set<String> acquiredKeys = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, SubTask> entry : byId.entrySet()) {
            String id = entry.getKey();
            SubTask task = entry.getValue();
            boolean conflict = conflicts.containsKey(id);
            if (conflict) {
                persist(id, task, context, Delegation.FAILED, null,
                        conflicts.get(id), null);
                eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_CONFLICT,
                        context.session().getId(),
                        "{\"delegationId\":\"" + id + "\",\"error\":\""
                                + escapeJson(conflicts.get(id)) + "\"}"));
                continue;
            }
            Delegation prior = findCompletedPrior(existing, context, task);
            if (prior != null) {
                done.put(id, new DelegationResult(id, true, task.role(),
                        prior.agentRunId(), prior.modelId(), prior.result(), null, 0, 0,
                        Delegation.COMPLETED));
                continue;
            }
            String dedupeKey = duplicateKey(context, task);
            if (!activeDelegateKeys.add(dedupeKey)) {
                String message = "Duplicate delegation already in progress for role "
                        + task.role() + ": " + abbreviate(task.task());
                done.put(id, new DelegationResult(id, false, task.role(), null,
                        task.modelId(), null, message, 0, 0, Delegation.FAILED));
                continue;
            }
            acquiredKeys.add(dedupeKey);
            persist(id, task, context, Delegation.QUEUED, null, null, null);
        }

        Map<String, Future<DelegationResult>> running = new LinkedHashMap<>();
        List<String> remaining = new ArrayList<>();
        for (String id : byId.keySet()) {
            if (!done.containsKey(id)) {
                remaining.add(id);
            }
        }
        Map<String, String> fileOwners = new ConcurrentHashMap<>();
        Map<String, String> runIds = new ConcurrentHashMap<>();
        Map<String, Long> startedAt = new ConcurrentHashMap<>();
        Set<String> aborted = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(maxConcurrent, r -> {
            Thread t = new Thread(r, "evo-code-subagent");
            t.setDaemon(true);
            return t;
        });
        try {
            while (!remaining.isEmpty() || !running.isEmpty()) {
                drain(running, done);
                // Hard per-child deadline: abort a child that does not finish in time
                // and propagate a structured failure to the parent.
                long timeout = childTimeoutSeconds;
                if (timeout > 0 && !running.isEmpty()) {
                    long now = System.currentTimeMillis();
                    var deadlineIterator = running.entrySet().iterator();
                    while (deadlineIterator.hasNext()) {
                        var entry = deadlineIterator.next();
                        String id = entry.getKey();
                        long start = startedAt.getOrDefault(id, now);
                        if (!entry.getValue().isDone()
                                && now - start > timeout * 1000L) {
                            aborted.add(id);
                            entry.getValue().cancel(true);
                            String runId = runIds.get(id);
                            SubTask task = byId.get(id);
                            String message = "Child delegation timed out after "
                                    + timeout + "s";
                            if (runId != null) {
                                try {
                                    agentEngine.finishRun(runId, ExecutionState.FAILED,
                                            message);
                                } catch (RuntimeException ignored) {
                                    // run already terminal
                                }
                            }
                            persist(id, task, context, Delegation.FAILED, null, message,
                                    runId);
                            eventBus.publish(StandardEvent.of(
                                    EvoCodeEventType.DELEGATION_COMPLETED,
                                    context.session().getId(),
                                    "{\"delegationId\":\"" + id
                                            + "\",\"state\":\"FAILED\",\"reason\":\"TIMEOUT\","
                                            + "\"error\":\"" + escapeJson(message) + "\"}"));
                            done.put(id, new DelegationResult(id, false, task.role(), runId,
                                    task.modelId(), null, message, 0, 0, Delegation.FAILED));
                            deadlineIterator.remove();
                        }
                    }
                }
                if (context.cancellationRequested().getAsBoolean()) {
                    for (String id : remaining) {
                        if (!done.containsKey(id) && !conflicts.containsKey(id)) {
                            done.put(id, cancel(id, byId.get(id), context));
                        }
                    }
                    remaining.clear();
                    // Wait for already-running sub-agents to observe cancellation and
                    // finish, so their CANCELLED results are collected rather than lost.
                    while (!running.isEmpty()) {
                        drain(running, done);
                        if (!running.isEmpty()) {
                            try {
                                Thread.sleep(10);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                    break;
                }
                List<String> stillRemaining = new ArrayList<>();
                boolean progress = false;
                for (String id : remaining) {
                    if (done.containsKey(id)) {
                        continue;
                    }
                    SubTask task = byId.get(id);
                    if (conflicts.containsKey(id)) {
                        done.put(id, conflict(id, task, conflicts.get(id)));
                        progress = true;
                        continue;
                    }
                    Resolution resolution = resolveDependencies(id, task, done, existing,
                            byId);
                    if (resolution.isBlocked()) {
                        done.put(id, blocked(id, task, context));
                        progress = true;
                        continue;
                    }
                    if (resolution.isReady() && running.size() < maxConcurrent) {
                        startedAt.put(id, System.currentTimeMillis());
                        running.put(id, pool.submit(() -> execute(id, task, context,
                                fileOwners, runIds, aborted)));
                        progress = true;
                    } else {
                        stillRemaining.add(id);
                    }
                }
                remaining = stillRemaining;
                if (running.isEmpty() && remaining.isEmpty()) {
                    break;
                }
                if (running.isEmpty() && !progress) {
                    // No runnable task (dependency cycle): block everything still pending.
                    for (String id : remaining) {
                        if (!done.containsKey(id)) {
                            done.put(id, blocked(id, byId.get(id), context));
                        }
                    }
                    break;
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            drain(running, done);
        } finally {
            pool.shutdownNow();
            activeDelegateKeys.removeAll(acquiredKeys);
        }

        List<DelegationResult> results = new ArrayList<>();
        for (String id : byId.keySet()) {
            DelegationResult result = done.get(id);
            if (result != null) {
                results.add(result);
            }
        }
        return results;
    }

    private void drain(Map<String, Future<DelegationResult>> running,
                       Map<String, DelegationResult> done) {
        var iterator = running.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getValue().isDone()) {
                try {
                    done.put(entry.getKey(), entry.getValue().get());
                } catch (Exception e) {
                    done.put(entry.getKey(), new DelegationResult(entry.getKey(), false,
                            null, null, null, null, e.getMessage(), 0, 0,
                            Delegation.FAILED));
                }
                iterator.remove();
            }
        }
    }

    private record Resolution(boolean isReady, boolean isBlocked) {
        static Resolution ready() {
            return new Resolution(true, false);
        }

        static Resolution blocked() {
            return new Resolution(false, true);
        }

        static Resolution waiting() {
            return new Resolution(false, false);
        }
    }

    private Resolution resolveDependencies(String id, SubTask task,
                                           Map<String, DelegationResult> done,
                                           List<Delegation> existing,
                                           Map<String, SubTask> currentTasks) {
        boolean allDone = true;
        for (String dep : task.dependencies()) {
            if (currentTasks.containsKey(dep)) {
                DelegationResult depResult = done.get(dep);
                if (depResult == null) {
                    allDone = false;
                    continue;
                }
                if (!depResult.success()) {
                    return Resolution.blocked();
                }
                continue;
            }
            // Dependency from an earlier delegate_task call in the same session:
            // resolve against its persisted delegation record so sequential parent/child
            // orchestration (ARCHITECT -> BUILD then TESTER -> REVIEWER) works.
            Delegation prior = null;
            for (Delegation candidate : existing) {
                if (dep.equals(candidate.id())) {
                    prior = candidate;
                }
            }
            if (prior == null) {
                allDone = false;
                continue;
            }
            if (Delegation.COMPLETED.equals(prior.state())) {
                continue;
            }
            if (Delegation.FAILED.equals(prior.state())
                    || Delegation.CANCELLED.equals(prior.state())
                    || Delegation.BLOCKED.equals(prior.state())
                    || Delegation.INTERRUPTED.equals(prior.state())) {
                return Resolution.blocked();
            }
            allDone = false;
        }
        return allDone ? Resolution.ready() : Resolution.waiting();
    }

    private DelegationResult execute(String id, SubTask task, Context context,
                                    Map<String, String> fileOwners,
                                    Map<String, String> runIds,
                                    Set<String> aborted) {
        ModelSelection selection = resolveModel(task.role(), task.providerId(), task.modelId());
        String sessionId = context.session().getId();
        var run = agentEngine.startRun(sessionId, task.role(), selection.providerId(),
                selection.modelId());
        runIds.put(id, run.id());
        eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_STARTED, sessionId,
                "{\"delegationId\":\"" + id + "\",\"runId\":\"" + run.id()
                        + "\",\"parentRunId\":\"" + context.parentRunId() + "\"}"));
        persist(id, task, context, Delegation.RUNNING, null, null, run.id());

        Map<String, Object> services = new HashMap<>();
        services.put("repositoryOperations", context.repositories());
        if (context.gitAccounts() != null) {
            services.put("gitAccounts", context.gitAccounts());
        }
        services.put("sessionService", sessionSupplier.get());
        services.put("eventBus", eventBus);
        services.put("attachmentService", attachmentSupplier);
        services.put("agentRunId", run.id());
        // TESTER/REVIEWER/ARCHITECT are read-only roles: mutating tools are blocked and
        // shell/build/test processes run under OS read-only workspace isolation.
        boolean readOnly = isReadOnlyRole(task.role());
        services.put("readOnly", readOnly);
        services.put("isolatedContext", true);
        String permissionBrief = readOnly
                ? "Read-only role: do not modify source or workspace; delegate_task is disabled."
                : "Writable role: modify only within the delegated task scope; coordinate "
                + "file ownership and preserve unrelated user changes.";
        services.put("isolatedContextBrief", "Role: " + task.role().name() + "\n"
                + "Delegated task: " + task.task() + "\n"
                + "Permissions: " + permissionBrief + "\n"
                + "Output contract: return a concise summary and verification evidence; "
                + "parent will independently integrate and validate results.");
        services.put("delegationDepth", context.delegationDepth() + 1);
        // Read-only roles (ARCHITECT, TESTER, REVIEWER) may never delegate: a child
        // could otherwise bypass the parent's read-only boundary by running a writable
        // role (MAIN/BUILD) on the shared workspace.
        services.put("delegationAllowed", !readOnly);
        String structured = latestStructuredMetadata(sessionId);
        if (structured != null && !structured.isBlank()) {
            services.put("structuredInputJson", structured);
        }

        long timeout = childTimeoutSeconds;
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout * 1000L
                : Long.MAX_VALUE;
        BooleanSupplier effectiveCancellation = () ->
                context.cancellationRequested().getAsBoolean()
                        || (timeout > 0 && System.currentTimeMillis() > deadline);

        ToolCallingAgentLoop.Outcome outcome;
        try {
            outcome = loop.run(context.workspace(), context.session(),
                    "DELEGATED TASK (" + task.role() + "):\n" + task.task(),
                    selection.providerId(), selection.modelId(), services,
                    effectiveCancellation);
        } catch (RuntimeException e) {
            if (aborted.contains(id)) {
                return new DelegationResult(id, false, task.role(), run.id(),
                        selection.modelId(), null, "Child delegation timed out after "
                                + timeout + "s", 0, 0, Delegation.FAILED);
            }
            agentEngine.finishRun(run.id(), ExecutionState.FAILED, e.getMessage());
            persist(id, task, context, Delegation.FAILED, null, e.getMessage(), run.id());
            eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_COMPLETED, sessionId,
                    "{\"delegationId\":\"" + id + "\",\"state\":\"FAILED\",\"error\":\""
                            + escapeJson(e.getMessage()) + "\"}"));
            return new DelegationResult(id, false, task.role(), run.id(),
                    selection.modelId(), null, e.getMessage(), 0, 0, Delegation.FAILED);
        }
        if (aborted.contains(id)) {
            // The parent already recorded the timeout and finished the run; never
            // overwrite the timeout result with a late child outcome.
            return new DelegationResult(id, false, task.role(), run.id(),
                    selection.modelId(), null, "Child delegation timed out after "
                            + timeout + "s", outcome.toolCalls(), outcome.iterations(),
                    Delegation.FAILED);
        }

        boolean parentCancelled = context.cancellationRequested().getAsBoolean();
        boolean timedOut = !parentCancelled && timeout > 0
                && System.currentTimeMillis() > deadline;
        boolean cancelled = parentCancelled && !timedOut;
        boolean mutatingFailure = outcome.mutatingToolFailed();
        List<String> produced = (cancelled || timedOut) ? List.of()
                : producedFiles(sessionId, run.id());
        // Align with SessionExecutor: a recovered tool error with real produced changes is
        // not a failed task; a mutating failure with no produced change is.
        boolean success = outcome.success() && !cancelled && !timedOut
                && !(mutatingFailure && produced.isEmpty());

        // Continuous ownership enforcement: as each sub-agent finishes, register the files it
        // actually produced. A second sub-agent writing a file already owned by another is a
        // conflict detected DURING execution (not only after the whole batch completes).
        String conflictMessage = null;
        if (success) {
            for (String file : produced) {
                String previous = fileOwners.putIfAbsent(file, run.id());
                if (previous != null && !previous.equals(run.id())) {
                    conflictMessage = "Resource conflict: '" + file
                            + "' also written by agent run " + previous;
                    break;
                }
            }
        }
        if (conflictMessage != null) {
            agentEngine.finishRun(run.id(), ExecutionState.FAILED, conflictMessage);
            persist(id, task, context, Delegation.FAILED, null, conflictMessage, run.id());
            eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_CONFLICT, sessionId,
                    "{\"delegationId\":\"" + id + "\",\"error\":\""
                            + escapeJson(conflictMessage) + "\"}"));
            return new DelegationResult(id, false, task.role(), run.id(),
                    selection.modelId(), null, conflictMessage, outcome.toolCalls(),
                    outcome.iterations(), Delegation.FAILED);
        }

        String error = success ? null
                : timedOut
                        ? "Child delegation timed out after " + timeout + "s"
                        : cancelled ? "cancelled"
                        : outcome.error() != null ? outcome.error()
                        : mutatingFailure
                                ? "A state-changing operation failed during the delegated task"
                                : null;
        String summary = timedOut ? null : outcome.summary();
        ExecutionState runState = success ? ExecutionState.COMPLETED
                : (cancelled ? ExecutionState.CANCELLED : ExecutionState.FAILED);
        String delegationState = success ? Delegation.COMPLETED
                : (cancelled ? Delegation.CANCELLED : Delegation.FAILED);
        agentEngine.finishRun(run.id(), runState, summary != null ? summary : error);
        persist(id, task, context, delegationState, summary, error, run.id());
        eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_COMPLETED, sessionId,
                "{\"delegationId\":\"" + id + "\",\"state\":\"" + delegationState
                        + "\",\"error\":\"" + escapeJson(error == null ? "" : error) + "\"}"));
        return new DelegationResult(id, success, task.role(), run.id(), selection.modelId(),
                summary, error, outcome.toolCalls(), outcome.iterations(),
                delegationState);
    }

    /**
     * File paths a specific agent run (including any nested descendant runs it
     * delegated) mutated via write_file/edit_file tool calls.
     */
    private List<String> producedFiles(String sessionId, String runId) {
        ToolEngine engine = toolEngineSupplier.get();
        if (engine == null) {
            return List.of();
        }
        java.util.Set<String> runIds = descendantRunIds(sessionId, runId);
        List<String> files = new ArrayList<>();
        for (ToolCall call : engine.callsOf(sessionId)) {
            if (!MUTATING_TOOLS.contains(call.toolName())
                    || call.state() != ExecutionState.COMPLETED
                    || call.agentRunId() == null
                    || !runIds.contains(call.agentRunId())) {
                continue;
            }
            String path = extractPath(call.argumentsJson());
            if (!path.isBlank()) {
                files.add(path);
            }
        }
        return files;
    }

    /**
     * Resolves the agent run id plus every descendant run id created through the
     * durable delegation store (parentAgentRunId → agentRunId hierarchy).
     */
    private java.util.Set<String> descendantRunIds(String sessionId, String rootRunId) {
        java.util.Set<String> runIds = new java.util.LinkedHashSet<>();
        if (rootRunId != null && !rootRunId.isBlank()) {
            runIds.add(rootRunId);
        }
        DelegationService service = delegationSupplier.get();
        if (service == null) {
            return runIds;
        }
        List<Delegation> delegations;
        try {
            delegations = service.listBySession(sessionId);
        } catch (RuntimeException e) {
            return runIds;
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Delegation delegation : delegations) {
                String childRunId = delegation.agentRunId();
                if (childRunId == null || childRunId.isBlank()
                        || runIds.contains(childRunId)) {
                    continue;
                }
                if (runIds.contains(delegation.parentAgentRunId())) {
                    runIds.add(childRunId);
                    changed = true;
                }
            }
        }
        return runIds;
    }

    private static final Set<String> MUTATING_TOOLS = Set.of("write_file", "edit_file");

    private static String extractPath(String argumentsJson) {
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(argumentsJson == null ? "{}" : argumentsJson);
            return node.path("path").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private DelegationResult cancel(String id, SubTask task, Context context) {
        persist(id, task, context, Delegation.CANCELLED, null, "cancelled", null);
        eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_COMPLETED,
                context.session().getId(), "{\"delegationId\":\"" + id
                        + "\",\"state\":\"CANCELLED\",\"reason\":\"CANCELLED\","
                        + "\"error\":\"cancelled\"}"));
        return new DelegationResult(id, false, task.role(), null, null, null, "cancelled",
                0, 0, Delegation.CANCELLED);
    }

    private DelegationResult conflict(String id, SubTask task, String message) {
        return new DelegationResult(id, false, task.role(), null, null, null, message, 0, 0,
                Delegation.FAILED);
    }

    private DelegationResult blocked(String id, SubTask task, Context context) {
        String message = "blocked by failed or unresolved dependency";
        persist(id, task, context, Delegation.BLOCKED, null, message, null);
        return new DelegationResult(id, false, task.role(), null, null, null, message, 0, 0,
                Delegation.BLOCKED);
    }

    private void persist(String id, SubTask task, Context context, String state,
                         String result, String error, String agentRunId) {
        DelegationService service = delegationSupplier.get();
        if (service == null) {
            return;
        }
        Object lock = persistLocks.computeIfAbsent(id, key -> new Object());
        synchronized (lock) {
            try {
                boolean exists = service.get(id).isPresent();
                if (!exists) {
                    boolean terminal = isTerminalState(state);
                    try {
                        service.record(new Delegation(id, context.session().getId(),
                                context.parentRunId(), task.role().name(), task.task(),
                                task.providerId(), task.modelId(), state,
                                String.join(",", task.dependencies()),
                                String.join(",", task.ownsFiles()), result, error,
                                java.time.Instant.now(),
                                terminal ? java.time.Instant.now() : null,
                                agentRunId));
                        if (terminal) {
                            persistLocks.remove(id, lock);
                        }
                        return;
                    } catch (RuntimeException insertFailure) {
                        // Another writer may have inserted the same id; update if so.
                        if (service.get(id).isEmpty()) {
                            return;
                        }
                    }
                }
                service.update(id, state, result, error, agentRunId);
                if (isTerminalState(state)) {
                    persistLocks.remove(id, lock);
                }
            } catch (RuntimeException e) {
                // delegation persistence is best-effort; never break execution
            }
        }
    }

    private static boolean isTerminalState(String state) {
        return Delegation.COMPLETED.equals(state) || Delegation.FAILED.equals(state)
                || Delegation.CANCELLED.equals(state) || Delegation.BLOCKED.equals(state)
                || Delegation.INTERRUPTED.equals(state);
    }

    private static String duplicateKey(Context context, SubTask task) {
        return context.session().getId() + "|"
                + (context.parentRunId() == null ? "" : context.parentRunId()) + "|"
                + task.role().name() + "|"
                + (task.providerId() == null ? "" : task.providerId()) + "|"
                + (task.modelId() == null ? "" : task.modelId()) + "|"
                + task.task().trim();
    }

    private static Delegation findCompletedPrior(List<Delegation> existing,
                                                 Context context, SubTask task) {
        Delegation match = null;
        for (Delegation candidate : existing) {
            if (!Delegation.COMPLETED.equals(candidate.state())) {
                continue;
            }
            if (!Objects.equals(candidate.parentAgentRunId(), context.parentRunId())
                    || !Objects.equals(candidate.role(), task.role().name())
                    || candidate.task() == null
                    || !candidate.task().trim().equals(task.task().trim())) {
                continue;
            }
            if (task.providerId() != null && candidate.providerId() != null
                    && !task.providerId().equals(candidate.providerId())) {
                continue;
            }
            if (task.modelId() != null && candidate.modelId() != null
                    && !task.modelId().equals(candidate.modelId())) {
                continue;
            }
            match = candidate;
        }
        return match;
    }

    private static String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.strip().replaceAll("\\s+", " ");
        return normalized.length() <= 160 ? normalized
                : normalized.substring(0, 157) + "...";
    }

    private ModelSelection resolveModel(AgentRole role, String providerId, String modelId) {
        if (providerId != null && !providerId.isBlank()) {
            return new ModelSelection(providerId, modelId);
        }
        try {
            return modelRouter.resolve(role);
        } catch (RuntimeException e) {
            return modelRouter.defaultModel();
        }
    }

    private static String escapeJson(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
