package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.Candidate;

import java.util.List;
import java.util.Optional;

/**
 * Durable candidate store: the persistence contract for the evolutionary engineering
 * organization. Candidates are recorded per evolution round with lineage, isolated
 * environment paths, states and evaluation results; the winner of a round is selected
 * here so the selection decision survives restart.
 */
public interface CandidateService {

    /** Persists one candidate. */
    Candidate record(Candidate candidate);

    /** Updates a candidate's state and evaluation (and its updated-at). */
    Candidate update(String id, String state, String evaluation);

    /**
     * Persists the complete extended candidate record (state/evaluation, genome, lineage,
     * fitness, resources and acceptance). Default implementation preserves backward
     * compatibility for stores that only support state/evaluation.
     */
    default Candidate updateDetails(Candidate candidate) {
        return update(candidate.id(), candidate.state(), candidate.evaluation());
    }

    Optional<Candidate> get(String id);

    /** All candidates of one session, ordered by round then creation. */
    List<Candidate> listBySession(String sessionId);

    /** Candidates of one round of one session. */
    List<Candidate> listByRound(String sessionId, int round);

    /** The highest evolution round reached for a session (0 when none). */
    int latestRound(String sessionId);
}
