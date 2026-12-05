package eu.kalafatic.dcode.tests.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.kalafatic.dcode.core.model.BuildResult;
import eu.kalafatic.dcode.core.service.BuildResultService;
import eu.kalafatic.dcode.harness.evaluation.DeterministicVerifier;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Deterministic completion evidence from recorded build/test executions. */
class DeterministicVerifierTest {

    private static final class Store implements BuildResultService {
        private final List<BuildResult> results = new ArrayList<>();

        @Override
        public BuildResult record(BuildResult result) {
            results.add(result);
            return result;
        }

        @Override
        public List<BuildResult> listBySession(String sessionId) {
            return results.stream().filter(r -> sessionId.equals(r.sessionId())).toList();
        }

        @Override
        public Optional<BuildResult> latest(String sessionId, String repositoryId, String kind) {
            return results.stream().filter(r -> sessionId.equals(r.sessionId())
                    && repositoryId.equals(r.repositoryId()) && kind.equals(r.kind()))
                    .reduce((a, b) -> b);
        }

        void add(String sessionId, String kind, String outcome, int exit) {
            results.add(new BuildResult(UUID.randomUUID().toString(), sessionId, "repo",
                    "run", null, kind, "mvn test", "/tmp", outcome, exit, null, null,
                    null, "", Instant.now(), Instant.now()));
        }
    }

    @Test
    void successfulBuildAndTestsPass() {
        Store store = new Store();
        store.add("s1", BuildResult.KIND_BUILD, BuildResult.OUTCOME_SUCCESS, 0);
        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_SUCCESS, 0);
        var result = new DeterministicVerifier().verify(store, "s1", List.of("change"));
        assertEquals(DeterministicVerifier.Outcome.PASS, result.outcome());
    }

    @Test
    void failedTestFailsVerification() {
        Store store = new Store();
        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_FAILED, 1);
        var result = new DeterministicVerifier().verify(store, "s1", List.of("change"));
        assertEquals(DeterministicVerifier.Outcome.FAIL, result.outcome());
    }

    @Test
    void changesWithoutVerificationAreInconclusiveNotSuccess() {
        var result = new DeterministicVerifier().verify(new Store(), "s1", List.of("change"));
        assertEquals(DeterministicVerifier.Outcome.INCONCLUSIVE, result.outcome());
    }

    @Test
    void noChangesNeedsNoBuild() {
        var result = new DeterministicVerifier().verify(new Store(), "s1", List.of());
        assertEquals(DeterministicVerifier.Outcome.PASS, result.outcome());
    }
}
