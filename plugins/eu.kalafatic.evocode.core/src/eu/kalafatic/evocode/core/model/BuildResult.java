package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Result of one build or test execution for a repository, persisted as verification
 * evidence. Recorded by the build/test tools through the shared {@code ExecutionService};
 * the evaluator and the deterministic completion authority consume these records so that
 * a build or test is never treated as successful unless the underlying command actually
 * ran and exited 0.
 *
 * @param kind "BUILD" or "TEST"
 * @param outcome "SUCCESS", "FAILED", "TIMED_OUT" or "CANCELLED"
 * @param outputRef retained tail of the captured output (or an artifact reference)
 */
public record BuildResult(
        String id,
        String sessionId,
        String repositoryId,
        String agentRunId,
        String changeSetId,
        String kind,
        String command,
        String cwd,
        String outcome,
        Integer exitCode,
        Integer testsRun,
        Integer testsFailed,
        Integer testsSkipped,
        String outputRef,
        Instant startedAt,
        Instant completedAt
) {
    public static final String KIND_BUILD = "BUILD";
    public static final String KIND_TEST = "TEST";

    public static final String OUTCOME_SUCCESS = "SUCCESS";
    public static final String OUTCOME_FAILED = "FAILED";
    public static final String OUTCOME_TIMED_OUT = "TIMED_OUT";
    public static final String OUTCOME_CANCELLED = "CANCELLED";

    public BuildResult {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(repositoryId, "repositoryId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(outcome, "outcome");
    }

    public boolean succeeded() {
        return OUTCOME_SUCCESS.equals(outcome);
    }
}
