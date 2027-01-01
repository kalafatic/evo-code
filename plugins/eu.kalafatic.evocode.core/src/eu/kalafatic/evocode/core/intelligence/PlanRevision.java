package eu.kalafatic.evocode.core.intelligence;

import java.util.List;

/** Versioned adaptive plan snapshot; revisions preserve completed task identities. */
public record PlanRevision(
        String id,
        String sessionId,
        String workflowId,
        int revision,
        String reason,
        List<String> preservedTaskIds,
        List<String> taskIds,
        String planJson,
        long createdAtEpochMs
) {
    public PlanRevision {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        workflowId = workflowId == null ? "" : workflowId;
        revision = Math.max(1, revision);
        reason = reason == null ? "INITIAL" : reason;
        preservedTaskIds = preservedTaskIds == null ? List.of() : List.copyOf(preservedTaskIds);
        taskIds = taskIds == null ? List.of() : List.copyOf(taskIds);
        planJson = planJson == null ? "{}" : planJson;
    }
}
