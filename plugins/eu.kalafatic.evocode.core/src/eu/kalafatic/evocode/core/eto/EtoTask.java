package eu.kalafatic.evocode.core.eto;

import java.time.Instant;
import java.util.List;

/** Dependency-aware implementation task in the ETO plan. */
public record EtoTask(
        String id,
        String workflowId,
        String parentTaskId,
        String title,
        String description,
        String role,
        List<String> dependencies,
        List<String> requirementIds,
        String affectedRepository,
        List<String> affectedModules,
        String expectedChanges,
        List<String> requiredTools,
        List<String> requiredSkills,
        List<String> requiredResources,
        String complexity,
        String risk,
        String implementationStrategy,
        String verificationProcedure,
        String acceptanceCriteria,
        List<String> deliverables,
        String status,
        int attempts,
        String evidence,
        String error,
        Instant startedAt,
        Instant completedAt,
        Instant createdAt,
        Instant updatedAt
) {
    public EtoTask {
        dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        requirementIds = requirementIds == null ? List.of() : List.copyOf(requirementIds);
        affectedModules = affectedModules == null ? List.of() : List.copyOf(affectedModules);
        requiredTools = requiredTools == null ? List.of() : List.copyOf(requiredTools);
        requiredSkills = requiredSkills == null ? List.of() : List.copyOf(requiredSkills);
        requiredResources = requiredResources == null ? List.of() : List.copyOf(requiredResources);
        deliverables = deliverables == null ? List.of() : List.copyOf(deliverables);
        role = role == null ? "BUILD" : role;
        status = status == null ? "PENDING" : status;
        evidence = evidence == null ? "" : evidence;
        error = error == null ? "" : error;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    public EtoTask withStatus(String newStatus, String newError, String newEvidence) {
        Instant now = Instant.now();
        boolean running = "RUNNING".equals(newStatus);
        boolean terminal = List.of("COMPLETED", "FAILED", "BLOCKED", "CANCELLED", "SKIPPED")
                .contains(newStatus);
        return new EtoTask(id, workflowId, parentTaskId, title, description, role,
                dependencies, requirementIds, affectedRepository, affectedModules,
                expectedChanges, requiredTools, requiredSkills, requiredResources, complexity,
                risk, implementationStrategy, verificationProcedure, acceptanceCriteria,
                deliverables, newStatus, attempts, newEvidence == null ? evidence : newEvidence,
                newError == null ? "" : newError, running && startedAt == null ? now : startedAt,
                terminal ? now : completedAt, createdAt, now);
    }

    public EtoTask withAttemptStarted() {
        Instant now = Instant.now();
        return new EtoTask(id, workflowId, parentTaskId, title, description, role,
                dependencies, requirementIds, affectedRepository, affectedModules,
                expectedChanges, requiredTools, requiredSkills, requiredResources, complexity,
                risk, implementationStrategy, verificationProcedure, acceptanceCriteria,
                deliverables, "RUNNING", attempts + 1, evidence, "",
                startedAt == null ? now : startedAt, null, createdAt, now);
    }
}
