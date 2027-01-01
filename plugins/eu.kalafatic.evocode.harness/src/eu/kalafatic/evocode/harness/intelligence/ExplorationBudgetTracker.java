package eu.kalafatic.evocode.harness.intelligence;

import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;

import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Live resource governor and accounting for one exploratory round. It is the single
 * authoritative accounting point for the optional {@link ExplorationBudget}: candidate
 * start attempts, each model request attempt (including retries), reported token usage and
 * elapsed time. It is passed to the agent loop and evaluator so budgets are checked before
 * new work and actual consumption is persisted rather than estimated.
 */
public final class ExplorationBudgetTracker {

    public static final String SERVICES_KEY = "explorationBudgetTracker";

    public static final String STOP_ELAPSED = "ELAPSED_BUDGET_EXHAUSTED";
    public static final String STOP_MODEL_REQUESTS = "MODEL_REQUEST_BUDGET_EXHAUSTED";
    public static final String STOP_TOKENS = "TOKEN_BUDGET_EXHAUSTED";
    public static final String STOP_CANDIDATES = "CANDIDATE_BUDGET_EXHAUSTED";
    public static final String STOP_GENERATIONS = "GENERATION_BUDGET_EXHAUSTED";
    public static final String STOP_CONVERGED = "CONVERGED";
    public static final String STOP_NO_IMPROVEMENT = "CONVERGED_NO_IMPROVEMENT";
    public static final String STOP_NO_PARENT = "NO_PARENT_AVAILABLE";
    public static final String STOP_MODEL_FAILURE = "MODEL_FAILURE";
    public static final String STOP_EVALUATION_FAILURE = "EVALUATION_FAILURE";

    private final ExplorationBudget initial;
    private final LongSupplier clock;
    private final long startedAtMs;
    private long usedCandidates;
    private long usedGenerations;
    private long usedModelRequests;
    private long usedPromptTokens;
    private long usedCompletionTokens;
    private long usedReasoningTokens;
    private long lastElapsedSeconds;
    private long endedAtMs;
    private String stopReason;
    private String terminalStatus;

    public ExplorationBudgetTracker(ExplorationBudget initial) {
        this(initial, System::currentTimeMillis);
    }

    public ExplorationBudgetTracker(ExplorationBudget initial, LongSupplier clock) {
        this.initial = initial;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.startedAtMs = this.clock.getAsLong();
        this.stopReason = "";
        this.terminalStatus = "";
    }

    public boolean active() {
        return initial != null && ExplorationBudget.STATUS_ACTIVE.equals(initial.status());
    }

    public ExplorationBudget initial() {
        return initial;
    }

    public synchronized long usedCandidates() {
        return usedCandidates;
    }

    public synchronized long usedGenerations() {
        return usedGenerations;
    }

    public synchronized long usedModelRequests() {
        return usedModelRequests;
    }

    public synchronized long usedPromptTokens() {
        return usedPromptTokens;
    }

    public synchronized long usedCompletionTokens() {
        return usedCompletionTokens;
    }

    public synchronized long usedReasoningTokens() {
        return usedReasoningTokens;
    }

    public synchronized long usedTokens() {
        return usedPromptTokens + usedCompletionTokens;
    }

    public synchronized String stopReason() {
        return stopReason == null ? "" : stopReason;
    }

    /** True when a limit is currently met or an explicit stop has been recorded. */
    public synchronized boolean isExhausted() {
        return !checkLimit().isEmpty();
    }

    /** True when the exploration run was explicitly cancelled (caller or timeout). */
    public synchronized boolean isCancelled() {
        return ExplorationBudget.STATUS_CANCELLED.equals(terminalStatus);
    }

    /** True when the agent loop must stop: cancelled or a resource limit is exhausted. */
    public synchronized boolean isStopped() {
        return isCancelled() || isExhausted();
    }

    /**
     * Checks all configured limits without starting work. Returns the stop reason when
     * exhausted, otherwise an empty string. The first recorded reason is preserved.
     */
    public synchronized String checkLimit() {
        if (initial == null) {
            return stopReason == null ? "" : stopReason;
        }
        if (!stopReason.isEmpty() && isLimitReason(stopReason)) {
            return stopReason;
        }
        if (ExplorationBudget.STATUS_COMPLETED.equals(terminalStatus)
                || ExplorationBudget.STATUS_CANCELLED.equals(terminalStatus)) {
            return "";
        }
        long elapsed = elapsedSecondsLocked();
        String reason = "";
        if (initial.maxElapsedSeconds() > 0 && elapsed >= initial.maxElapsedSeconds()) {
            reason = STOP_ELAPSED;
        } else if (initial.maxModelRequests() > 0
                && usedModelRequests >= initial.maxModelRequests()) {
            reason = STOP_MODEL_REQUESTS;
        } else if (initial.maxTokens() > 0 && usedTokens() >= initial.maxTokens()) {
            reason = STOP_TOKENS;
        }
        if (!reason.isEmpty()) {
            recordStopReasonLocked(reason);
        }
        return reason;
    }

    /**
     * Checks whether another candidate may start; returns false when a runtime limit or the
     * candidate/generation quota is met. Candidate quota is checked only here so the
     * currently running last allowed candidate is not cancelled merely because its start
     * incremented the counter.
     */
    public synchronized boolean tryStartCandidate() {
        if (initial == null) {
            usedCandidates++;
            usedGenerations = Math.max(1, usedGenerations);
            return true;
        }
        String checked = checkLimit();
        if (!checked.isEmpty()) {
            return false;
        }
        if (initial.maxCandidates() > 0 && usedCandidates >= initial.maxCandidates()) {
            recordStopReasonLocked(STOP_CANDIDATES);
            return false;
        }
        // Candidate executions across all generations are bounded by maxCandidates;
        // generation count is charged separately by beginGeneration().
        usedCandidates++;
        return true;
    }

    /**
     * Starts one candidate generation and charges the generation quota. Candidate count
     * within a generation remains bounded by {@link #tryStartCandidate()}.
     */
    public synchronized boolean beginGeneration() {
        if (initial == null) {
            usedGenerations++;
            return true;
        }
        String checked = checkLimit();
        if (!checked.isEmpty()) {
            return false;
        }
        if (initial.maxGenerations() > 0 && usedGenerations >= initial.maxGenerations()) {
            recordStopReasonLocked(STOP_GENERATIONS);
            return false;
        }
        usedGenerations++;
        return true;
    }

    /** Accounts for one provider request attempt, including failed/retried attempts. */
    public synchronized void beginModelAttempt() {
        usedModelRequests++;
    }

    /** Accounts for provider-reported token usage of one completed response. */
    public synchronized void recordModelUsage(long promptTokens, long completionTokens,
                                              long reasoningTokens) {
        usedPromptTokens += Math.max(0L, promptTokens);
        usedCompletionTokens += Math.max(0L, completionTokens);
        usedReasoningTokens += Math.max(0L, reasoningTokens);
    }

    /** Records an explicit non-limit stop decision (converged, duplicate, no winner...). */
    public synchronized void stop(String reason) {
        if (reason == null || reason.isBlank()) {
            return;
        }
        if (stopReason == null || stopReason.isBlank()) {
            stopReason = reason;
        }
        if ((terminalStatus == null || terminalStatus.isBlank())
                && !isLimitReason(stopReason)) {
            terminalStatus = ExplorationBudget.STATUS_COMPLETED;
        }
    }

    /** Marks the round exhausted with a limit reason, preserving the first cause. */
    public synchronized void markExhausted(String reason) {
        recordStopReasonLocked(reason == null || reason.isBlank() ? STOP_ELAPSED : reason);
    }

    public synchronized void markCancelled(String reason) {
        terminalStatus = ExplorationBudget.STATUS_CANCELLED;
        if (reason != null && !reason.isBlank()
                && (stopReason == null || stopReason.isBlank())) {
            stopReason = reason;
        }
    }

    public synchronized long elapsedSeconds() {
        return elapsedSecondsLocked();
    }

    private long elapsedSecondsLocked() {
        long end = endedAtMs > 0 ? endedAtMs : clock.getAsLong();
        long elapsed = Math.max(0L, (end - startedAtMs) / 1000L);
        if (elapsed > lastElapsedSeconds) {
            lastElapsedSeconds = elapsed;
        }
        return lastElapsedSeconds;
    }

    private void recordStopReasonLocked(String reason) {
        if (stopReason == null || stopReason.isBlank()) {
            stopReason = reason;
        }
        if (terminalStatus == null || terminalStatus.isBlank()) {
            terminalStatus = ExplorationBudget.STATUS_EXHAUSTED;
        }
    }

    private static boolean isLimitReason(String reason) {
        return STOP_ELAPSED.equals(reason) || STOP_MODEL_REQUESTS.equals(reason)
                || STOP_TOKENS.equals(reason) || STOP_CANDIDATES.equals(reason)
                || STOP_GENERATIONS.equals(reason);
    }

    /**
     * Produces the durable budget snapshot with actual measured usage. Inactive/absent
     * budgets remain inactive; active rounds become COMPLETED or EXHAUSTED.
     */
    public synchronized ExplorationBudget snapshot() {
        if (initial == null) {
            return null;
        }
        if (!ExplorationBudget.STATUS_ACTIVE.equals(initial.status())) {
            return initial;
        }
        long elapsed = elapsedSecondsLocked();
        String status = terminalStatus;
        if (status == null || status.isBlank()) {
            String limit = checkLimit();
            status = limit.isEmpty() ? ExplorationBudget.STATUS_COMPLETED
                    : ExplorationBudget.STATUS_EXHAUSTED;
        }
        String reason = stopReason == null ? "" : stopReason;
        if (reason.isBlank() && ExplorationBudget.STATUS_COMPLETED.equals(status)) {
            reason = "COMPLETED";
        }
        if (reason.isBlank() && ExplorationBudget.STATUS_EXHAUSTED.equals(status)) {
            reason = checkLimit();
        }
        return new ExplorationBudget(initial.id(), initial.sessionId(),
                initial.evolutionPressure(), initial.maxCandidates(),
                initial.maxGenerations(), initial.maxParallelAgents(),
                initial.maxModelRequests(), initial.maxTokens(),
                initial.maxElapsedSeconds(), initial.maxCpuPercent(),
                initial.maxGpuMemoryMb(), initial.maxHostMemoryMb(),
                (int) Math.min(Integer.MAX_VALUE, usedCandidates),
                (int) Math.min(Integer.MAX_VALUE, usedGenerations), 0,
                (int) Math.min(Integer.MAX_VALUE, usedModelRequests), usedTokens(),
                elapsed, usedPromptTokens, usedCompletionTokens, usedReasoningTokens,
                status, reason, initial.createdAtEpochMs(), clock.getAsLong());
    }

    /** Compact JSON snapshot of actual resource consumption for candidate evidence. */
    public synchronized String resourceJson() {
        return String.format(Locale.ROOT,
                "{\"elapsedSeconds\":%d,\"modelRequests\":%d,\"promptTokens\":%d,"
                        + "\"completionTokens\":%d,\"reasoningTokens\":%d,\"totalTokens\":%d,"
                        + "\"candidates\":%d,\"generations\":%d}",
                elapsedSecondsLocked(), usedModelRequests, usedPromptTokens,
                usedCompletionTokens, usedReasoningTokens, usedTokens(),
                usedCandidates, usedGenerations);
    }
}
