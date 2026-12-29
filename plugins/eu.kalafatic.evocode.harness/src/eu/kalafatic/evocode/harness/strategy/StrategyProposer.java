package eu.kalafatic.evocode.harness.strategy;

import java.util.List;

/**
 * Context-driven generation of alternative engineering strategies. A proposer is consulted
 * (when a model is available) to produce materially different approaches from the current
 * attempt, the evaluator findings, the recommended action and prior experience. The fixed
 * deterministic catalog remains the baseline when no proposer is available or it fails.
 */
public interface StrategyProposer {

    /** The context a proposer reasons over to generate alternatives. */
    record ProposalContext(
            String goal,
            String previousAttempt,
            String findings,
            String recommendedAction,
            String experienceSummary
    ) {
    }

    /**
     * Proposes zero or more alternative approaches. Implementations must return an empty
     * list (never throw) when generation is unavailable, so the catalog baseline is used.
     */
    List<StrategyPlanner.Approach> propose(ProposalContext context);
}
