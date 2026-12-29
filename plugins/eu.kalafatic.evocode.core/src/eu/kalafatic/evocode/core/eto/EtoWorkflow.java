package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** Durable ETO workflow aggregate root. */
public record EtoWorkflow(
        String id,
        String title,
        String assignment,
        String workspaceId,
        String sessionId,
        String providerId,
        String modelId,
        String state,
        String stage,
        int cycle,
        String completionStatus,
        String report,
        String businessAnalysis,
        String technicalDesign,
        String discoveryJson,
        String planJson,
        String resourcePlanJson,
        String currentTaskId,
        String blocker,
        String lastError,
        Instant createdAt,
        Instant updatedAt
) {
    public EtoWorkflow {
        state = state == null ? EtoState.RECEIVED.name() : state;
        stage = stage == null ? EtoStage.REQUIREMENTS.name() : stage;
        completionStatus = completionStatus == null ? "" : completionStatus;
        report = report == null ? "" : report;
        businessAnalysis = businessAnalysis == null ? "" : businessAnalysis;
        technicalDesign = technicalDesign == null ? "" : technicalDesign;
        discoveryJson = discoveryJson == null ? "{}" : discoveryJson;
        planJson = planJson == null ? "{}" : planJson;
        resourcePlanJson = resourcePlanJson == null ? "{}" : resourcePlanJson;
        currentTaskId = currentTaskId == null ? "" : currentTaskId;
        blocker = blocker == null ? "" : blocker;
        lastError = lastError == null ? "" : lastError;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    public EtoState stateEnum() {
        return EtoState.parse(state);
    }

    public EtoStage stageEnum() {
        return EtoStage.parse(stage);
    }

    public EtoWorkflow withState(EtoState next, EtoStage nextStage, String reason) {
        return new EtoWorkflow(id, title, assignment, workspaceId, sessionId, providerId,
                modelId, next.name(), nextStage == null ? stage : nextStage.name(), cycle,
                completionStatus, report, businessAnalysis, technicalDesign, discoveryJson,
                planJson, resourcePlanJson, currentTaskId, blocker,
                reason == null || reason.isBlank() ? lastError : reason, createdAt,
                Instant.now());
    }

    public EtoWorkflow withStage(EtoStage nextStage, EtoState nextState) {
        return new EtoWorkflow(id, title, assignment, workspaceId, sessionId, providerId,
                modelId, nextState == null ? state : nextState.name(),
                nextStage == null ? stage : nextStage.name(), cycle, completionStatus, report,
                businessAnalysis, technicalDesign, discoveryJson, planJson, resourcePlanJson,
                currentTaskId, blocker, lastError, createdAt, Instant.now());
    }
}
