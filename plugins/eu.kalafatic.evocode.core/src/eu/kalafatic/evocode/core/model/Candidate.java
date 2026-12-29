package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One independently developed engineering candidate solution within an evolution round.
 *
 * <p>A candidate is the unit of evolutionary competition: it has an isolated working
 * environment ({@code worktreeRoot}), its own source modifications, its own evaluation
 * evidence, and lineage back to its parent candidate and the strategy that produced it.
 * Candidates are compared against each other within a round; the strongest valid candidate
 * is {@link #SELECTED} and the rest {@link #REJECTED}. A candidate is distinct from an
 * {@link Agent} (a worker), a {@link Strategy} (an approach), and a {@link ChangeSet} (a
 * concrete set of modifications).</p>
 */
public record Candidate(
        String id,
        String sessionId,
        String processId,
        int round,
        String parentCandidateId,
        String strategyId,
        String title,
        String approach,
        String worktreeRoot,
        String state,
        String evaluation,
        Instant createdAt,
        Instant updatedAt,
        String baselineRef
) {
    public Candidate {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        state = state == null || state.isBlank() ? PROPOSED : state;
        approach = approach == null ? "" : approach;
        evaluation = evaluation == null ? "" : evaluation;
    }

    /** Convenience constructor without an explicit baseline revision. */
    public Candidate(String id, String sessionId, String processId, int round,
                     String parentCandidateId, String strategyId, String title,
                     String approach, String worktreeRoot, String state, String evaluation,
                     Instant createdAt, Instant updatedAt) {
        this(id, sessionId, processId, round, parentCandidateId, strategyId, title, approach,
                worktreeRoot, state, evaluation, createdAt, updatedAt, null);
    }

    /** Candidate lifecycle states. */
    public static final String PROPOSED = "PROPOSED";
    public static final String IMPLEMENTING = "IMPLEMENTING";
    public static final String IMPLEMENTED = "IMPLEMENTED";
    public static final String EVALUATED = "EVALUATED";
    public static final String SELECTED = "SELECTED";
    public static final String REJECTED = "REJECTED";
    public static final String INTEGRATED = "INTEGRATED";
    /** Interrupted at restart while the candidate was in flight. */
    public static final String INTERRUPTED = "INTERRUPTED";
}
