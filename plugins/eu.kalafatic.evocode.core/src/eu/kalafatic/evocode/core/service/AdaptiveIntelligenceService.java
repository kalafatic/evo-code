package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.intelligence.ContextSnapshot;
import eu.kalafatic.evocode.core.intelligence.EvolutionOpportunity;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.HypothesisRecord;
import eu.kalafatic.evocode.core.intelligence.IntentSpec;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.intelligence.StrategyDecision;

import java.util.List;
import java.util.Optional;

/**
 * Durable store for unified adaptive-harness intelligence artifacts: intent, strategy
 * decisions, opportunity/budget assessment, progress snapshots, hypotheses, context
 * provenance and plan revisions. This is a persistence contract only; it does not own
 * execution, planning, evaluation or memory authority.
 */
public interface AdaptiveIntelligenceService {

    IntentSpec saveIntent(IntentSpec intent);
    Optional<IntentSpec> latestIntent(String sessionId);

    StrategyDecision saveStrategyDecision(StrategyDecision decision);
    List<StrategyDecision> strategyDecisions(String sessionId);

    EvolutionOpportunity saveOpportunity(EvolutionOpportunity opportunity);
    List<EvolutionOpportunity> opportunities(String sessionId);

    ExplorationBudget saveBudget(ExplorationBudget budget);
    Optional<ExplorationBudget> latestBudget(String sessionId);

    ProgressSnapshot saveProgress(ProgressSnapshot snapshot);
    List<ProgressSnapshot> progress(String sessionId);

    HypothesisRecord saveHypothesis(HypothesisRecord hypothesis);
    List<HypothesisRecord> hypotheses(String sessionId);

    ContextSnapshot saveContextSnapshot(ContextSnapshot snapshot);
    List<ContextSnapshot> contextSnapshots(String sessionId);

    PlanRevision savePlanRevision(PlanRevision revision);
    List<PlanRevision> planRevisions(String sessionId);
}
