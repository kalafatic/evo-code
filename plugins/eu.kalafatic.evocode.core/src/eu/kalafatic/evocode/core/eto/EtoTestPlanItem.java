package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** Verification plan item traced to a requirement and optional task. */
public record EtoTestPlanItem(
        String id,
        String workflowId,
        String requirementId,
        String taskId,
        String testType,
        String description,
        String command,
        String expected,
        String status,
        String evidence,
        int attempts,
        Instant createdAt,
        Instant updatedAt
) {
    public EtoTestPlanItem {
        requirementId = requirementId == null ? "" : requirementId;
        taskId = taskId == null ? "" : taskId;
        command = command == null ? "" : command;
        expected = expected == null ? "" : expected;
        status = status == null ? "NOT_EXECUTED" : status;
        evidence = evidence == null ? "" : evidence;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    public EtoTestPlanItem withResult(String newStatus, String newEvidence) {
        return new EtoTestPlanItem(id, workflowId, requirementId, taskId, testType,
                description, command, expected, newStatus, newEvidence,
                attempts + 1, createdAt, Instant.now());
    }
}
