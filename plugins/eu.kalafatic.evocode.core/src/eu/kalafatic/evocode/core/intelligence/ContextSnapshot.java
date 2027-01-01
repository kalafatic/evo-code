package eu.kalafatic.evocode.core.intelligence;

import java.util.List;

/** Persistent provenance/freshness/conflict summary for one assembled context. */
public record ContextSnapshot(
        String id,
        String sessionId,
        String agentRunId,
        String scope,
        int estimatedTokens,
        int droppedMessages,
        int truncatedMessages,
        List<String> sourceSummaries,
        List<String> conflicts,
        List<String> staleItems,
        long createdAtEpochMs
) {
    public ContextSnapshot {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        agentRunId = agentRunId == null ? "" : agentRunId;
        scope = scope == null || scope.isBlank() ? "session" : scope;
        estimatedTokens = Math.max(0, estimatedTokens);
        droppedMessages = Math.max(0, droppedMessages);
        truncatedMessages = Math.max(0, truncatedMessages);
        sourceSummaries = sourceSummaries == null ? List.of() : List.copyOf(sourceSummaries);
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        staleItems = staleItems == null ? List.of() : List.copyOf(staleItems);
    }
}
