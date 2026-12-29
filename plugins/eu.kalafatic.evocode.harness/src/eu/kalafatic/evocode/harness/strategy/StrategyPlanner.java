package eu.kalafatic.evocode.harness.strategy;

import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.Decision;
import eu.kalafatic.evocode.core.model.Strategy;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.core.service.ProcessService;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Genuine strategy evolution: when an approach fails or stagnates, this planner generates
 * materially different alternative approaches, scores them against explicit criteria, and
 * selects the most promising one. Failed and rejected branches are retained (never erased);
 * the selected strategy materially changes the rework prompt, so strategies influence
 * actual execution rather than being recorded metadata.
 */
public final class StrategyPlanner {

    /** One candidate approach with a name and a concrete execution instruction. */
    public record Approach(String name, String instruction, String[] keywords) {
    }

    /** The planning outcome: a selected strategy, rejected alternatives and instructions. */
    public record Plan(
            Strategy selected,
            List<Strategy> rejected,
            String approachInstruction,
            List<String> rejectedNames
    ) {
    }

    /** Deterministic catalog of materially different engineering approaches. */
    private static final List<Approach> CATALOG = List.of(
            new Approach("Split into smaller verified steps",
                    "Decompose the task into independently verifiable steps and implement "
                            + "them one at a time, verifying each before continuing.",
                    new String[]{"split", "decompose", "steps", "smaller", "subtasks"}),
            new Approach("Write tests first",
                    "Add failing tests that encode the expected behavior, then implement "
                            + "the minimal change that satisfies them.",
                    new String[]{"test", "tdd", "tests"}),
            new Approach("Narrow the scope",
                    "Reduce the change to the smallest slice that addresses the findings, "
                            + "and make any remaining gap explicit.",
                    new String[]{"narrow", "scope", "minimal", "smallest"}),
            new Approach("Re-examine the relevant code",
                    "Re-read the surrounding code, its callers and dependencies to find the "
                            + "root cause before changing anything.",
                    new String[]{"re-read", "read", "examine", "inspect", "understand", "root"}),
            new Approach("Instrument and verify",
                    "Add explicit build/test verification of the change and fix exactly what "
                            + "that verification reports.",
                    new String[]{"verify", "build", "instrument", "evidence", "test"}),
            new Approach("Replace the approach",
                    "Abandon the current implementation and take a structurally different "
                            + "route to the same goal.",
                    new String[]{"replace", "different", "alternative", "rewrite", "rearchitect"})
    );

    private final Supplier<ProcessService> processSupplier;
    private final Supplier<ExperienceService> experienceSupplier;
    private final EventBus eventBus;
    private Supplier<StrategyProposer> proposerSupplier = () -> null;

    public StrategyPlanner(Supplier<ProcessService> processSupplier, EventBus eventBus) {
        this(processSupplier, () -> null, eventBus);
    }

    public StrategyPlanner(Supplier<ProcessService> processSupplier,
                           Supplier<ExperienceService> experienceSupplier,
                           EventBus eventBus) {
        this.processSupplier = processSupplier == null ? () -> null : processSupplier;
        this.experienceSupplier = experienceSupplier == null ? () -> null : experienceSupplier;
        this.eventBus = eventBus;
    }

    /**
     * Injects a context-driven strategy proposer (e.g. a model). When absent, or when the
     * proposer returns no approaches, the deterministic catalog remains the baseline.
     */
    public void setProposer(Supplier<StrategyProposer> proposerSupplier) {
        this.proposerSupplier = proposerSupplier == null ? () -> null : proposerSupplier;
    }

    /**
     * Generates materially different alternatives to the given failed {@code parent}
     * strategy, selects the most promising, persists the lineage and returns the plan.
     * When the process store is unavailable the selection still produces a materially
     * different instruction (persistence is then skipped).
     */
    public Plan plan(String sessionId, Strategy parent,
                     EvaluationEngine.Evaluation evaluation) {
        ProcessService processes = processSupplier.get();
        List<String> usedNames = priorStrategyNames(processes, parent);
        StrategyProposer.ProposalContext context = new StrategyProposer.ProposalContext(
                goalOf(processes, sessionId),
                parent != null ? parent.name() + ": " + (parent.outcome() == null ? ""
                        : parent.outcome()) : "",
                evaluation.findings(), evaluation.recommendedAction(),
                experienceSummary());
        List<Approach> ranked = rankCandidates(evaluation, usedNames, context);
        Approach selectedApproach = ranked.isEmpty() ? CATALOG.get(0) : ranked.get(0);
        List<Approach> rejectedApproaches = ranked.isEmpty() ? List.of()
                : ranked.subList(1, ranked.size());

        if (processes != null && parent != null) {
            Strategy selected = processes.recordStrategy(parent.processId(), parent.id(),
                    selectedApproach.name(), selectedApproach.instruction(),
                    Strategy.EXECUTING);
            List<Strategy> rejected = new ArrayList<>();
            for (Approach approach : rejectedApproaches) {
                Strategy rejectedStrategy = processes.recordStrategy(parent.processId(),
                        parent.id(), approach.name(), approach.instruction(),
                        Strategy.REJECTED);
                rejected.add(rejectedStrategy);
                if (eventBus != null) {
                    eventBus.publish(StandardEvent.of(EvoCodeEventType.STRATEGY_REJECTED,
                            sessionId, "{\"strategyId\":\"" + rejectedStrategy.id()
                                    + "\",\"name\":\"" + escapeJson(rejectedStrategy.name())
                                    + "\"}"));
                }
            }
            recordDecision(processes, sessionId, parent, selectedApproach, rejectedApproaches);
            publish(selected, sessionId);
            return new Plan(selected, rejected, selectedApproach.instruction(),
                    rejected.stream().map(Strategy::name).toList());
        }
        return new Plan(null, List.of(), selectedApproach.instruction(),
                rejectedApproaches.stream().map(Approach::name).toList());
    }

    /** Renders rejected alternative names for logging/decision records. */
    public static String alternativesText(List<Approach> rejected) {
        if (rejected == null || rejected.isEmpty()) {
            return "";
        }
        return String.join("; ", rejected.stream().map(Approach::name).toList());
    }

    private List<Approach> rankCandidates(EvaluationEngine.Evaluation evaluation,
                                          List<String> usedNames,
                                          StrategyProposer.ProposalContext context) {
        List<String> failedTerms = failedApproachTerms();
        List<Scored> scored = new ArrayList<>();
        // Baseline deterministic catalog.
        for (Approach approach : CATALOG) {
            scored.add(new Scored(approach, score(approach, evaluation, usedNames,
                    failedTerms, false)));
        }
        // Context-driven proposals (when available) are ranked alongside the baseline.
        StrategyProposer proposer = proposerSupplier.get();
        List<Approach> proposed = proposer == null ? List.of() : proposer.propose(context);
        for (Approach approach : proposed) {
            scored.add(new Scored(approach, score(approach, evaluation, usedNames,
                    failedTerms, true)));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));
        List<Approach> result = new ArrayList<>();
        for (Scored s : scored) {
            result.add(s.approach());
        }
        return result;
    }

    private static int score(Approach approach, EvaluationEngine.Evaluation evaluation,
                             List<String> usedNames, List<String> failedTerms,
                             boolean contextDriven) {
        int score = 0;
        if (usedNames.contains(approach.name())) {
            score -= 100; // never repeat an approach already tried
        }
        String action = evaluation.recommendedAction() == null
                ? "" : evaluation.recommendedAction().toLowerCase();
        for (String keyword : approach.keywords()) {
            if (action.contains(keyword)) {
                score += 3;
            }
        }
        if (failedTerms.stream().anyMatch(term -> approach.name().toLowerCase()
                .contains(term) || approach.instruction().toLowerCase().contains(term))) {
            score -= 2; // avoid approaches previously observed to fail
        }
        if (contextDriven) {
            score += 1; // context-driven proposals are preferred over an untested baseline
        }
        return score;
    }

    private String goalOf(ProcessService processes, String sessionId) {
        if (processes == null) {
            return "";
        }
        try {
            return processes.getProcess(sessionId)
                    .map(eu.kalafatic.evocode.core.model.Process::goal).orElse("");
        } catch (RuntimeException e) {
            return "";
        }
    }

    private String experienceSummary() {
        ExperienceService experience = experienceSupplier.get();
        if (experience == null) {
            return "(none)";
        }
        try {
            StringBuilder out = new StringBuilder();
            for (var item : experience.list(null)) {
                out.append("- [").append(item.verified() ? "verified" : "unverified")
                        .append("] ").append(item.kind()).append(": ").append(item.content())
                        .append('\n');
            }
            return out.length() == 0 ? "(none)" : out.toString();
        } catch (RuntimeException e) {
            return "(none)";
        }
    }

    private List<String> priorStrategyNames(ProcessService processes, Strategy parent) {
        if (processes == null || parent == null) {
            return List.of();
        }
        try {
            List<String> names = new ArrayList<>();
            for (Strategy strategy : processes.strategiesOf(parent.processId())) {
                if (strategy.name() != null) {
                    names.add(strategy.name());
                }
            }
            return names;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private List<String> failedApproachTerms() {
        ExperienceService experience = experienceSupplier.get();
        if (experience == null) {
            return List.of();
        }
        try {
            List<String> terms = new ArrayList<>();
            for (var item : experience.list(eu.kalafatic.evocode.core.model.Experience.FAILED_APPROACH)) {
                terms.add(item.content().toLowerCase());
            }
            return terms;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private void recordDecision(ProcessService processes, String sessionId, Strategy parent,
                                Approach selected, List<Approach> rejected) {
        try {
            processes.recordDecision(parent.processId(), sessionId, "STRATEGY_SELECTED",
                    "Selected alternative '" + selected.name() + "' after '"
                            + parent.name() + "' failed",
                    "Failure analysis: " + parent.outcome(),
                    "Rejected alternatives: " + alternativesText(rejected));
        } catch (RuntimeException e) {
            // decision persistence is best-effort
        }
    }

    private void publish(Strategy selected, String sessionId) {
        if (eventBus != null && selected != null) {
            eventBus.publish(StandardEvent.of(EvoCodeEventType.STRATEGY_SELECTED, sessionId,
                    "{\"strategyId\":\"" + selected.id() + "\",\"name\":\""
                            + escapeJson(selected.name()) + "\"}"));
        }
    }

    private static String escapeJson(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private record Scored(Approach approach, int score) {
    }
}
