package eu.kalafatic.evocode.core.intelligence;

/** Explicit, inspectable budget for optional exploratory execution. */
public record ExplorationBudget(
        String id,
        String sessionId,
        int evolutionPressure,
        int maxCandidates,
        int maxGenerations,
        int maxParallelAgents,
        int maxModelRequests,
        long maxTokens,
        long maxElapsedSeconds,
        double maxCpuPercent,
        double maxGpuMemoryMb,
        double maxHostMemoryMb,
        int usedCandidates,
        int usedGenerations,
        int usedParallelAgents,
        int usedModelRequests,
        long usedTokens,
        long usedElapsedSeconds,
        long usedPromptTokens,
        long usedCompletionTokens,
        long usedReasoningTokens,
        String status,
        String stopReason,
        long createdAtEpochMs,
        long updatedAtEpochMs
) {
    public static final String STATUS_INACTIVE = "INACTIVE";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_EXHAUSTED = "EXHAUSTED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public ExplorationBudget {
        id = id == null ? "" : id;
        sessionId = sessionId == null ? "" : sessionId;
        evolutionPressure = Math.max(0, Math.min(100, evolutionPressure));
        maxCandidates = Math.max(0, maxCandidates);
        maxGenerations = Math.max(0, maxGenerations);
        maxParallelAgents = Math.max(1, maxParallelAgents);
        maxModelRequests = Math.max(0, maxModelRequests);
        maxTokens = Math.max(0L, maxTokens);
        maxElapsedSeconds = Math.max(0L, maxElapsedSeconds);
        usedCandidates = Math.max(0, usedCandidates);
        usedGenerations = Math.max(0, usedGenerations);
        usedParallelAgents = Math.max(0, usedParallelAgents);
        usedModelRequests = Math.max(0, usedModelRequests);
        usedTokens = Math.max(0L, usedTokens);
        usedElapsedSeconds = Math.max(0L, usedElapsedSeconds);
        usedPromptTokens = Math.max(0L, usedPromptTokens);
        usedCompletionTokens = Math.max(0L, usedCompletionTokens);
        usedReasoningTokens = Math.max(0L, usedReasoningTokens);
        status = status == null || status.isBlank() ? STATUS_INACTIVE : status;
        stopReason = stopReason == null ? "" : stopReason;
    }

    /** Backward-compatible constructor without token breakdown columns. */
    public ExplorationBudget(String id, String sessionId, int evolutionPressure,
                             int maxCandidates, int maxGenerations, int maxParallelAgents,
                             int maxModelRequests, long maxTokens, long maxElapsedSeconds,
                             double maxCpuPercent, double maxGpuMemoryMb,
                             double maxHostMemoryMb, int usedCandidates, int usedGenerations,
                             int usedParallelAgents, int usedModelRequests, long usedTokens,
                             long usedElapsedSeconds, String status, String stopReason,
                             long createdAtEpochMs, long updatedAtEpochMs) {
        this(id, sessionId, evolutionPressure, maxCandidates, maxGenerations,
                maxParallelAgents, maxModelRequests, maxTokens, maxElapsedSeconds,
                maxCpuPercent, maxGpuMemoryMb, maxHostMemoryMb, usedCandidates,
                usedGenerations, usedParallelAgents, usedModelRequests, usedTokens,
                usedElapsedSeconds, 0L, 0L, 0L, status, stopReason, createdAtEpochMs,
                updatedAtEpochMs);
    }

    public ExplorationBudget withUsage(int candidates, int generations, int modelRequests,
                                       long tokens, long elapsedSeconds, String newStatus,
                                       String reason) {
        return new ExplorationBudget(id, sessionId, evolutionPressure, maxCandidates,
                maxGenerations, maxParallelAgents, maxModelRequests, maxTokens,
                maxElapsedSeconds, maxCpuPercent, maxGpuMemoryMb, maxHostMemoryMb,
                usedCandidates + candidates, usedGenerations + generations,
                usedParallelAgents, usedModelRequests + modelRequests,
                usedTokens + tokens, usedElapsedSeconds + elapsedSeconds,
                usedPromptTokens, usedCompletionTokens, usedReasoningTokens,
                newStatus == null ? status : newStatus,
                reason == null ? stopReason : reason, createdAtEpochMs,
                System.currentTimeMillis());
    }

    /** Returns a copy with actual measured usage and token breakdown. */
    public ExplorationBudget withMeasuredUsage(int candidates, int generations,
                                               int modelRequests, long promptTokens,
                                               long completionTokens, long reasoningTokens,
                                               long elapsedSeconds, String newStatus,
                                               String reason) {
        return new ExplorationBudget(id, sessionId, evolutionPressure, maxCandidates,
                maxGenerations, maxParallelAgents, maxModelRequests, maxTokens,
                maxElapsedSeconds, maxCpuPercent, maxGpuMemoryMb, maxHostMemoryMb,
                candidates, generations, usedParallelAgents, modelRequests,
                promptTokens + completionTokens, elapsedSeconds,
                promptTokens, completionTokens, reasoningTokens,
                newStatus == null ? status : newStatus,
                reason == null ? stopReason : reason, createdAtEpochMs,
                System.currentTimeMillis());
    }
}
