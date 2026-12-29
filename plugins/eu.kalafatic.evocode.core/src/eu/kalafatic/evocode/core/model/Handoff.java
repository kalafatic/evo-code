package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A durable, structured handoff: the continuation artifact recorded when an agent run
 * finishes, so a subsequent agent (after rework, replacement, context reset or restart)
 * can continue without reconstructing the entire conversation. Persisted as a checkpoint
 * of the engineering process at an execution boundary.
 */
public record Handoff(
        String id,
        String sessionId,
        String processId,
        String agentRunId,
        String objective,
        String state,
        String completedWork,
        String remainingWork,
        String decisions,
        String modifiedFiles,
        String knownProblems,
        String constraints,
        String recommendedNextAction,
        Instant createdAt
) {
    public Handoff {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        objective = objective == null ? "" : objective;
        completedWork = completedWork == null ? "" : completedWork;
        modifiedFiles = modifiedFiles == null ? "" : modifiedFiles;
        recommendedNextAction = recommendedNextAction == null ? "" : recommendedNextAction;
    }
}
