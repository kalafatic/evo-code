package eu.kalafatic.dcode.harness.agent;

import eu.kalafatic.dcode.config.git.GitAccountManager;
import eu.kalafatic.dcode.config.provider.ProviderRegistry;
import eu.kalafatic.dcode.config.routing.ModelRouter;
import eu.kalafatic.dcode.config.routing.ModelSelection;
import eu.kalafatic.dcode.core.event.DCodeEventType;
import eu.kalafatic.dcode.core.event.EventBus;
import eu.kalafatic.dcode.core.event.StandardEvent;
import eu.kalafatic.dcode.core.model.AgentRole;
import eu.kalafatic.dcode.core.model.Delegation;
import eu.kalafatic.dcode.core.model.ExecutionState;
import eu.kalafatic.dcode.core.model.Session;
import eu.kalafatic.dcode.core.model.ToolCall;
import eu.kalafatic.dcode.core.model.Workspace;
import eu.kalafatic.dcode.core.service.DelegationService;
import eu.kalafatic.dcode.core.service.SessionService;
import eu.kalafatic.dcode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.dcode.harness.tool.ToolEngine;
import eu.kalafatic.dcode.repositories.service.RepositoryOperations;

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
 * {@link ToolCallingAgentLoop} under its own {@link eu.kalafatic.dcode.core.model.AgentRun}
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
    }

    private final ProviderRegistry providers;
    private final ModelRouter modelRouter;
    private final ToolCallingAgentLoop loop;
    private final AgentEngine agentEngine;
    private final EventBus eventBus;
    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<DelegationService> delegationSupplier;
    private final Supplier<ToolEngine> toolEngineSupplier;
    private volatile int maxConcurrent = 4;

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
            java.util.List<eu.kalafatic.dcode.core.model.Message> messages =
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
        for (Map.Entry<String, SubTask> entry : byId.entrySet()) {
            SubTask task = entry.getValue();
            boolean conflict = conflicts.containsKey(entry.getKey());
            persist(entry.getKey(), task, context, conflict ? Delegation.FAILED : Delegation.QUEUED,
                    null, conflicts.get(entry.getKey()), null);
            if (conflict) {
                eventBus.publish(StandardEvent.of(DCodeEventType.DELEGATION_CONFLICT,
                        context.session().getId(),
                        "{\"delegationId\":\"" + entry.getKey() + "\",\"error\":\""
                                + escapeJson(conflicts.get(entry.getKey())) + "\"}"));
            }
        }

        Map<String, DelegationResult> done = new LinkedHashMap<>();
        Map<String, Future<DelegationResult>> running = new LinkedHashMap<>();
        List<String> remaining = new ArrayList<>(byId.keySet());
        Map<String, String> fileOwners = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(maxConcurrent, r -> {
            Thread t = new Thread(r, "dcode-subagent");
            t.setDaemon(true);
            return t;
        });
        try {
            while (!remaining.isEmpty() || !running.isEmpty()) {
                drain(running, done);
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
                    Resolution resolution = resolveDependencies(id, task, done);
                    if (resolution.isBlocked()) {
                        done.put(id, blocked(id, task, context));
                        progress = true;
                        continue;
                    }
                    if (resolution.isReady() && running.size() < maxConcurrent) {
                        running.put(id, pool.submit(() -> execute(id, task, context,
                                fileOwners)));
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
                                           Map<String, DelegationResult> done) {
        boolean allDone = true;
        for (String dep : task.dependencies()) {
            DelegationResult depResult = done.get(dep);
            if (depResult == null) {
                allDone = false;
                break;
            }
            if (!depResult.success()) {
                return Resolution.blocked();
            }
        }
        return allDone ? Resolution.ready() : Resolution.waiting();
    }

    private DelegationResult execute(String id, SubTask task, Context context,
                                    Map<String, String> fileOwners) {
        ModelSelection selection = resolveModel(task.role(), task.providerId(), task.modelId());
        String sessionId = context.session().getId();
        var run = agentEngine.startRun(sessionId, task.role(), selection.providerId(),
                selection.modelId());
        eventBus.publish(StandardEvent.of(DCodeEventType.DELEGATION_STARTED, sessionId,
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
        services.put("agentRunId", run.id());
        String structured = latestStructuredMetadata(sessionId);
        if (structured != null && !structured.isBlank()) {
            services.put("structuredInputJson", structured);
        }

        ToolCallingAgentLoop.Outcome outcome;
        try {
            outcome = loop.run(context.workspace(), context.session(),
                    "DELEGATED TASK (" + task.role() + "):\n" + task.task(),
                    selection.providerId(), selection.modelId(), services,
                    context.cancellationRequested());
        } catch (RuntimeException e) {
            agentEngine.finishRun(run.id(), ExecutionState.FAILED, e.getMessage());
            persist(id, task, context, Delegation.FAILED, null, e.getMessage(), run.id());
            eventBus.publish(StandardEvent.of(DCodeEventType.DELEGATION_COMPLETED, sessionId,
                    "{\"delegationId\":\"" + id + "\",\"state\":\"FAILED\"}"));
            return new DelegationResult(id, false, task.role(), run.id(),
                    selection.modelId(), null, e.getMessage(), 0, 0, Delegation.FAILED);
        }

        boolean cancelled = context.cancellationRequested().getAsBoolean();
        boolean success = outcome.success() && !cancelled;

        // Continuous ownership enforcement: as each sub-agent finishes, register the files it
        // actually produced. A second sub-agent writing a file already owned by another is a
        // conflict detected DURING execution (not only after the whole batch completes).
        String conflictMessage = null;
        if (success) {
            for (String file : producedFiles(sessionId, run.id())) {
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
            eventBus.publish(StandardEvent.of(DCodeEventType.DELEGATION_CONFLICT, sessionId,
                    "{\"delegationId\":\"" + id + "\",\"error\":\""
                            + escapeJson(conflictMessage) + "\"}"));
            return new DelegationResult(id, false, task.role(), run.id(),
                    selection.modelId(), null, conflictMessage, outcome.toolCalls(),
                    outcome.iterations(), Delegation.FAILED);
        }

        ExecutionState runState = success ? ExecutionState.COMPLETED
                : (cancelled ? ExecutionState.CANCELLED : ExecutionState.FAILED);
        String delegationState = success ? Delegation.COMPLETED
                : (cancelled ? Delegation.CANCELLED : Delegation.FAILED);
        agentEngine.finishRun(run.id(), runState, outcome.summary());
        persist(id, task, context, delegationState, outcome.summary(), outcome.error(), run.id());
        eventBus.publish(StandardEvent.of(DCodeEventType.DELEGATION_COMPLETED, sessionId,
                "{\"delegationId\":\"" + id + "\",\"state\":\"" + delegationState + "\"}"));
        return new DelegationResult(id, success, task.role(), run.id(), selection.modelId(),
                outcome.summary(), outcome.error(), outcome.toolCalls(), outcome.iterations(),
                delegationState);
    }

    /** File paths a specific agent run mutated via write_file/edit_file tool calls. */
    private List<String> producedFiles(String sessionId, String runId) {
        ToolEngine engine = toolEngineSupplier.get();
        if (engine == null) {
            return List.of();
        }
        List<String> files = new ArrayList<>();
        for (ToolCall call : engine.callsOf(sessionId)) {
            if (!MUTATING_TOOLS.contains(call.toolName())
                    || !runId.equals(call.agentRunId())) {
                continue;
            }
            String path = extractPath(call.argumentsJson());
            if (!path.isBlank()) {
                files.add(path);
            }
        }
        return files;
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
        try {
            service.record(new Delegation(id, context.session().getId(),
                    context.parentRunId(), task.role().name(), task.task(),
                    task.providerId(), task.modelId(), state,
                    String.join(",", task.dependencies()),
                    String.join(",", task.ownsFiles()), result, error,
                    java.time.Instant.now(),
                    Delegation.COMPLETED.equals(state) || Delegation.FAILED.equals(state)
                            || Delegation.CANCELLED.equals(state)
                            || Delegation.BLOCKED.equals(state)
                            ? java.time.Instant.now() : null,
                    agentRunId));
        } catch (RuntimeException e) {
            // delegation persistence is best-effort; never break execution
        }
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
