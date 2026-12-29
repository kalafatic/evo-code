package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.BuildResult;

import java.util.List;
import java.util.Optional;

/**
 * Durable store for build/test execution evidence. Build and test tools record results
 * here; the evaluator and the completion authority read them so completion can never be
 * inferred from an unexecuted or failed verification.
 */
public interface BuildResultService {

    /** Persists one build/test result. */
    BuildResult record(BuildResult result);

    /** All build/test results of a session, oldest first. */
    List<BuildResult> listBySession(String sessionId);

    /** The most recent result of a given kind for a repository, if any. */
    Optional<BuildResult> latest(String sessionId, String repositoryId, String kind);
}
