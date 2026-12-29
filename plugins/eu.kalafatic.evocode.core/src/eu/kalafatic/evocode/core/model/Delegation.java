package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One delegated engineering subtask executed by a sub-agent within a parent session.
 *
 * <p>This is the durable, first-class representation of multi-agent execution: a parent
 * agent run spawns one or more delegations, each with its own role/model, execution
 * identity (agent run), dependency constraints and owned resources. Delegations are
 * persisted so their state, ownership and results survive restarts and can be reconciled
 * with the parent process. They are never a new session.</p>
 */
public record Delegation(
        String id,
        String sessionId,
        String parentAgentRunId,
        String role,
        String task,
        String providerId,
        String modelId,
        String state,
        String dependencies,
        String ownedResources,
        String result,
        String error,
        Instant startedAt,
        Instant completedAt,
        String agentRunId
) {
    public Delegation {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        state = state == null || state.isBlank() ? QUEUED : state;
        dependencies = dependencies == null ? "" : dependencies;
        ownedResources = ownedResources == null ? "" : ownedResources;
    }

    /** Convenience constructor without the owning agent-run id (pre-execution records). */
    public Delegation(String id, String sessionId, String parentAgentRunId, String role,
                      String task, String providerId, String modelId, String state,
                      String dependencies, String ownedResources, String result, String error,
                      Instant startedAt, Instant completedAt) {
        this(id, sessionId, parentAgentRunId, role, task, providerId, modelId, state,
                dependencies, ownedResources, result, error, startedAt, completedAt, null);
    }

    /** Delegation lifecycle states. */
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    public static final String BLOCKED = "BLOCKED";
    /** Interrupted at restart: the delegation was in flight when the runtime stopped. */
    public static final String INTERRUPTED = "INTERRUPTED";
}
