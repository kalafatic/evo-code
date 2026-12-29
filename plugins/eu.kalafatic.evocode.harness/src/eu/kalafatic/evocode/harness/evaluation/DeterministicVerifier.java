package eu.kalafatic.evocode.harness.evaluation;

import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.service.BuildResultService;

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
        // The most recent execution of each verification command is authoritative: a
        // failed test/build followed by a successful retry passes verification, while a
        // later failure supersedes an earlier success. The repository is part of the key
        // so one repository's run cannot mask another repository's failure.
        record VerificationKey(String repositoryId, String kind, String command) {
            static VerificationKey of(BuildResult result) {
                return new VerificationKey(result.repositoryId(), result.kind(),
                        result.command() == null ? "" : result.command());
            }
        }
        java.util.LinkedHashMap<VerificationKey, BuildResult> latest =
                new java.util.LinkedHashMap<>();
        for (BuildResult result : results) {
            VerificationKey key = VerificationKey.of(result);
            latest.remove(key);
            latest.put(key, result);
        }
        List<String> evidence = new ArrayList<>();
        for (BuildResult result : results) {
            evidence.add(describe(result));
        }
        List<BuildResult> failures = new ArrayList<>();
        int successes = 0;
        for (BuildResult result : latest.values()) {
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

    private static String describe(BuildResult result) {
        return result.kind() + " " + result.outcome()
                + (result.command() == null ? "" : " (" + result.command() + ")")
                + (result.exitCode() == null ? "" : " exit=" + result.exitCode());
    }
}
