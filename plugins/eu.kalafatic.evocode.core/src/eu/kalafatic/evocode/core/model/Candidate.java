package eu.kalafatic.evocode.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One independently developed engineering candidate solution within an evolution round.
 *
 * <p>A candidate is the unit of evolutionary competition: it has an isolated working
 * environment ({@code worktreeRoot}), its own source modifications, its own evaluation
 * evidence, and lineage back to its parent candidate and the strategy that produced it.
 * Candidates are compared against each other within a round; strong verified candidates
 * may survive as {@link #SURVIVOR}, the strongest selected candidate is {@link #SELECTED},
 * dominated/failed candidates are {@link #REJECTED} and integrated winners become
 * {@link #INTEGRATED}. A candidate is distinct from an {@link Agent} (a worker), a
 * {@link Strategy} (an approach), and a {@link ChangeSet} (a concrete set of
 * modifications).</p>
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
        String baselineRef,
        String genomeJson,
        String parentCandidateIdsJson,
        int generation,
        String experimentConfigJson,
        String resourceConsumptionJson,
        String fitnessJson,
        String acceptanceStatus,
        String lineageHistoryJson
) {
    public Candidate {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sessionId, "sessionId");
        state = state == null || state.isBlank() ? PROPOSED : state;
        title = title == null ? "" : title;
        approach = approach == null ? "" : approach;
        evaluation = evaluation == null ? "" : evaluation;
        genomeJson = genomeJson == null ? "{}" : genomeJson;
        parentCandidateIdsJson = parentCandidateIdsJson == null ? "[]" : parentCandidateIdsJson;
        generation = Math.max(0, generation);
        experimentConfigJson = experimentConfigJson == null ? "{}" : experimentConfigJson;
        resourceConsumptionJson = resourceConsumptionJson == null ? "{}" : resourceConsumptionJson;
        fitnessJson = fitnessJson == null ? "{}" : fitnessJson;
        acceptanceStatus = acceptanceStatus == null || acceptanceStatus.isBlank()
                ? "UNKNOWN" : acceptanceStatus;
        lineageHistoryJson = lineageHistoryJson == null ? "[]" : lineageHistoryJson;
    }

    /** Backward-compatible constructor without extended candidate intelligence fields. */
    public Candidate(String id, String sessionId, String processId, int round,
                     String parentCandidateId, String strategyId, String title,
                     String approach, String worktreeRoot, String state, String evaluation,
                     Instant createdAt, Instant updatedAt) {
        this(id, sessionId, processId, round, parentCandidateId, strategyId, title,
                approach, worktreeRoot, state, evaluation, createdAt, updatedAt, null,
                "{}", "[]", 0, "{}", "{}", "{}", "UNKNOWN", "[]");
    }

    /** Backward-compatible constructor with explicit baseline revision. */
    public Candidate(String id, String sessionId, String processId, int round,
                     String parentCandidateId, String strategyId, String title,
                     String approach, String worktreeRoot, String state, String evaluation,
                     Instant createdAt, Instant updatedAt, String baselineRef) {
        this(id, sessionId, processId, round, parentCandidateId, strategyId, title,
                approach, worktreeRoot, state, evaluation, createdAt, updatedAt, baselineRef,
                "{}", "[]", 0, "{}", "{}", "{}", "UNKNOWN", "[]");
    }

    /** Candidate lifecycle states. */
    public static final String PROPOSED = "PROPOSED";
    public static final String IMPLEMENTING = "IMPLEMENTING";
    public static final String IMPLEMENTED = "IMPLEMENTED";
    public static final String EVALUATED = "EVALUATED";
    public static final String SURVIVOR = "SURVIVOR";
    public static final String SELECTED = "SELECTED";
    public static final String REJECTED = "REJECTED";
    public static final String INTEGRATED = "INTEGRATED";
    /** Interrupted at restart while the candidate was in flight. */
    public static final String INTERRUPTED = "INTERRUPTED";
    /** Candidate could not be completed within exploration budget. */
    public static final String BUDGET_EXHAUSTED = "BUDGET_EXHAUSTED";

    /** Returns a copy with updated state/evaluation preserving extended intelligence fields. */
    public Candidate withStateEvaluation(String newState, String newEvaluation) {
        return new Candidate(id, sessionId, processId, round, parentCandidateId, strategyId,
                title, approach, worktreeRoot, newState, newEvaluation, createdAt, Instant.now(),
                baselineRef, genomeJson, parentCandidateIdsJson, generation,
                experimentConfigJson, resourceConsumptionJson, fitnessJson,
                acceptanceStatus, lineageHistoryJson);
    }

    /** Returns a copy with updated evaluation metadata preserving lineage/workspace. */
    public Candidate withIntelligence(String newEvaluation, String newGenomeJson,
                                     String newParentIdsJson, int newGeneration,
                                     String newExperimentConfigJson,
                                     String newResourceConsumptionJson,
                                     String newFitnessJson, String newAcceptanceStatus,
                                     String newLineageHistoryJson) {
        return new Candidate(id, sessionId, processId, round, parentCandidateId, strategyId,
                title, approach, worktreeRoot, state, newEvaluation, createdAt, Instant.now(),
                baselineRef, newGenomeJson, newParentIdsJson, newGeneration,
                newExperimentConfigJson, newResourceConsumptionJson, newFitnessJson,
                newAcceptanceStatus, newLineageHistoryJson);
    }
}
