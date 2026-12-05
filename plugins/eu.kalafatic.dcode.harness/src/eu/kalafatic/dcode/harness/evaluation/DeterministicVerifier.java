package eu.kalafatic.dcode.harness.evaluation;

import eu.kalafatic.dcode.core.model.BuildResult;
import eu.kalafatic.dcode.core.service.BuildResultService;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic completion evidence: verifies an engineering result from recorded build
 * and test executions instead of an LLM opinion. Used when an independent LLM evaluator
 * is unavailable or inconclusive, so a missing evaluator model can never create a false
 * success.
 *
 * <p>This does not claim semantic quality. It only proves that the recorded verification
 * commands actually ran and exited successfully, and that a change-producing task has at
 * least one such success. Results are reported with explicit provenance.</p>
 */
public final class DeterministicVerifier {

    public enum Outcome {
        PASS,
        FAIL,
        INCONCLUSIVE
    }

    public record Result(Outcome outcome, String summary, List<String> evidence) {
        public static Result inconclusive(String summary) {
            return new Result(Outcome.INCONCLUSIVE, summary, List.of());
        }
    }

    /** Verifies the recorded build/test evidence of one session. */
    public Result verify(BuildResultService service, String sessionId,
                         List<?> changes) {
        if (service == null) {
            return Result.inconclusive("no build/test evidence store is available");
        }
        List<BuildResult> results;
        try {
            results = service.listBySession(sessionId);
        } catch (RuntimeException e) {
            return Result.inconclusive("build/test evidence unavailable: " + e.getMessage());
        }
        List<String> evidence = new ArrayList<>();
        List<BuildResult> failures = new ArrayList<>();
        int successes = 0;
        for (BuildResult result : results) {
            String line = result.kind() + " " + result.outcome()
                    + (result.command() == null ? "" : " (" + result.command() + ")")
                    + (result.exitCode() == null ? "" : " exit=" + result.exitCode());
            evidence.add(line);
            if (result.succeeded()) {
                successes++;
            } else {
                failures.add(result);
            }
        }
        if (!failures.isEmpty()) {
            BuildResult first = failures.get(0);
            String summary = "deterministic verification failed: " + first.kind() + " "
                    + first.outcome()
                    + (first.exitCode() == null ? "" : " (exit " + first.exitCode() + ")")
                    + (first.command() == null ? "" : " [" + first.command() + "]");
            return new Result(Outcome.FAIL, summary, evidence);
        }
        boolean hasChanges = changes != null && !changes.isEmpty();
        if (hasChanges && successes == 0) {
            return new Result(Outcome.INCONCLUSIVE,
                    "the task produced changes but no successful build or test execution "
                            + "was recorded", evidence);
        }
        if (!hasChanges) {
            return new Result(Outcome.PASS,
                    "no source changes were produced; no build/test verification was "
                            + "required", evidence);
        }
        return new Result(Outcome.PASS,
                "deterministic verification passed: " + successes
                        + " successful build/test execution(s)", evidence);
    }
}
