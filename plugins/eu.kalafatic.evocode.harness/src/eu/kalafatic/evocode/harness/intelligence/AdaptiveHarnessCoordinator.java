package eu.kalafatic.evocode.harness.intelligence;

import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.intelligence.AssumptionSpec;
import eu.kalafatic.evocode.core.intelligence.EvolutionOpportunity;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.IntentSpec;
import eu.kalafatic.evocode.core.intelligence.OpenQuestionSpec;
import eu.kalafatic.evocode.core.intelligence.RequirementSpec;
import eu.kalafatic.evocode.core.intelligence.StrategyDecision;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.harness.eto.EtoRequirementsEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Unified adaptive-harness intelligence coordinator. It deterministically assesses task
 * intent, task class, complexity, ambiguity, evolution opportunity and budget, selects a
 * strategy (DIRECT / PLANNED / ITERATIVE / EXPLORATORY / RECOVERY) and persists the
 * decision. It is a stateless helper over existing services; it never runs tools, agents
 * or a second execution runtime.
 *
 * <p>Standard path guarantee: at Evolution Pressure 0 no exploratory strategy is selected
 * and no candidate/evolution work is launched. Assessment is deterministic and performs
 * no additional model request in the normal path.</p>
 */
public final class AdaptiveHarnessCoordinator {

    public static final String PRESSURE_KEY = "evolution.pressure";
    public static final String PRESSURE_KEY_ALT = "evolutionPressure";
    public static final int DEFAULT_PRESSURE = 0;

    /** Complete result of one adaptive assessment. */
    public record Assessment(IntentSpec intent, EvolutionOpportunity opportunity,
                             StrategyDecision decision, ExplorationBudget budget,
                             List<String> explorationApproaches, String planGuidance) {
    }

    private final Supplier<AdaptiveIntelligenceService> intelligenceSupplier;
    private final Supplier<ExperienceService> experienceSupplier;
    private final EtoRequirementsEngine requirementsEngine = new EtoRequirementsEngine();

    public AdaptiveHarnessCoordinator(Supplier<AdaptiveIntelligenceService> intelligenceSupplier,
                                      Supplier<ExperienceService> experienceSupplier) {
        this.intelligenceSupplier = intelligenceSupplier == null ? () -> null : intelligenceSupplier;
        this.experienceSupplier = experienceSupplier == null ? () -> null : experienceSupplier;
    }

    /** Assesses a fresh task and persists intent/opportunity/budget/strategy decision. */
    public Assessment assess(Session session, String task, Workspace workspace) {
        long now = System.currentTimeMillis();
        String sessionId = session == null ? "" : session.getId();
        String workspaceId = workspace == null ? "" : workspace.id();
        IntentSpec intent = analyzeIntent(sessionId, task, workspaceId, now);
        int pressure = evolutionPressure(session);
        EvolutionOpportunity opportunity = assessOpportunity(sessionId, task, intent, pressure,
                now);
        boolean exploratory = shouldExplore(pressure, opportunity, intent);
        ExecutionStrategy strategy = selectStrategy(intent, exploratory);
        List<String> approaches = exploratory
                ? explorationApproaches(task, intent) : List.of();
        ExplorationBudget budget = buildBudget(sessionId, pressure, opportunity, exploratory,
                intent, strategy, now);
        String planGuidance = strategy == ExecutionStrategy.DIRECT ? ""
                : planGuidance(task, intent, strategy);
        String reason = strategyReason(intent, pressure, opportunity, exploratory);
        StrategyDecision decision = new StrategyDecision(UUID.randomUUID().toString(),
                sessionId, strategy, intent.taskClass(), intent.complexity(),
                intent.ambiguity(), pressure, opportunity.score(), reason,
                planGuidance, now);
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        if (store != null) {
            store.saveIntent(intent);
            store.saveOpportunity(opportunity);
            store.saveStrategyDecision(decision);
            store.saveBudget(budget);
        }
        return new Assessment(intent, opportunity, decision, budget, approaches, planGuidance);
    }

    /** Reassesses after failure/stagnation; may transition strategy while preserving history. */
    public Assessment reassess(Session session, String task, Workspace workspace,
                               String reason, boolean failure, boolean noProgress) {
        long now = System.currentTimeMillis();
        String sessionId = session == null ? "" : session.getId();
        String workspaceId = workspace == null ? "" : workspace.id();
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        IntentSpec previous = store == null ? null
                : store.latestIntent(sessionId).orElse(null);
        IntentSpec intent;
        if (previous == null) {
            IntentSpec analyzed = analyzeIntent(sessionId, task, workspaceId, now);
            intent = new IntentSpec(analyzed.id(), analyzed.sessionId(), analyzed.task(),
                    analyzed.objective(), analyzed.expectedOutcome(), analyzed.taskClass(),
                    Math.max(analyzed.complexity(), 2), analyzed.ambiguity(),
                    Math.max(0.1, analyzed.confidence() - (failure ? 0.15 : 0.05)),
                    failure ? "RECOVERY_REQUESTED" : analyzed.status(),
                    analyzed.requirements(), analyzed.assumptions(), analyzed.openQuestions(),
                    analyzed.provenance(), analyzed.createdAtEpochMs(), now);
        } else {
            intent = new IntentSpec(previous.id(), previous.sessionId(), previous.task(),
                    previous.objective(), previous.expectedOutcome(), previous.taskClass(),
                    Math.max(previous.complexity(), 2), previous.ambiguity(),
                    Math.max(0.1, previous.confidence() - (failure ? 0.15 : 0.05)),
                    failure ? "RECOVERY_REQUESTED" : previous.status(),
                    previous.requirements(), previous.assumptions(),
                    previous.openQuestions(), previous.provenance(),
                    previous.createdAtEpochMs(), now);
        }
        int pressure = evolutionPressure(session);
        EvolutionOpportunity opportunity = assessOpportunity(sessionId, task, intent, pressure,
                now);
        boolean exploratory = shouldExplore(pressure, opportunity, intent);
        ExecutionStrategy strategy;
        if (failure || noProgress) {
            if (exploratory) {
                strategy = ExecutionStrategy.EXPLORATORY;
            } else if (intent.complexity() >= 3 || intent.requirements().size() > 1) {
                strategy = ExecutionStrategy.RECOVERY;
            } else {
                strategy = ExecutionStrategy.ITERATIVE;
            }
        } else {
            strategy = selectStrategy(intent, exploratory);
        }
        List<String> approaches = strategy == ExecutionStrategy.EXPLORATORY
                ? explorationApproaches(task, intent) : List.of();
        ExplorationBudget budget = buildBudget(sessionId, pressure, opportunity, exploratory,
                intent, strategy, now);
        String planGuidance = strategy == ExecutionStrategy.DIRECT ? ""
                : planGuidance(task, intent, strategy);
        String fullReason = (reason == null || reason.isBlank() ? "" : reason + "; ")
                + strategyReason(intent, pressure, opportunity, exploratory);
        StrategyDecision decision = new StrategyDecision(UUID.randomUUID().toString(),
                sessionId, strategy, intent.taskClass(), intent.complexity(),
                intent.ambiguity(), pressure, opportunity.score(), fullReason,
                planGuidance, now);
        if (store != null) {
            store.saveIntent(intent);
            store.saveOpportunity(opportunity);
            store.saveStrategyDecision(decision);
            store.saveBudget(budget);
        }
        return new Assessment(intent, opportunity, decision, budget, approaches, planGuidance);
    }

    public IntentSpec analyzeIntent(String sessionId, String task, String workspaceId, long now) {
        String text = task == null ? "" : task;
        EtoRequirementsEngine.Result result = requirementsEngine.analyze(
                "intent-" + (sessionId == null ? "session" : sessionId), text, workspaceId);
        List<RequirementSpec> requirements = new ArrayList<>();
        for (EtoRequirement r : result.requirements()) {
            requirements.add(new RequirementSpec(r.id(), r.description(), r.classification(),
                    r.acceptanceCriterion(), "USER_OR_DERIVED", 0.85, "OPEN"));
        }
        List<AssumptionSpec> assumptions = new ArrayList<>();
        int ai = 0;
        for (String a : result.assumptions()) {
            if (a == null || a.isBlank()) {
                continue;
            }
            assumptions.add(new AssumptionSpec("A-" + (++ai), a,
                    "Recorded by deterministic intent analysis; user may correct it.",
                    "INTENT_ANALYSIS", 0.6, "PROPOSED"));
            if (assumptions.size() >= 6) {
                break;
            }
        }
        List<OpenQuestionSpec> questions = new ArrayList<>();
        int qi = 0;
        for (EtoClarification c : result.clarifications()) {
            if (c == null || c.question() == null || c.question().isBlank()) {
                continue;
            }
            questions.add(new OpenQuestionSpec("Q-" + (++qi), c.question(), c.reason(),
                    c.blocking(), false, c.status(),
                    c.answer() == null ? "" : c.answer()));
        }
        String taskClass = classifyTask(text);
        int complexity = complexity(text, requirements, taskClass);
        double ambiguity = ambiguity(text, questions);
        double confidence = Math.max(0.1, Math.min(0.98,
                0.95 - 0.55 * ambiguity - 0.05 * Math.max(0, requirements.size() - 1)));
        String objective = objective(text);
        String expected = expectedOutcome(taskClass, text);
        return new IntentSpec(UUID.randomUUID().toString(),
                sessionId == null ? "" : sessionId, text, objective, expected,
                taskClass, complexity, ambiguity, confidence,
                questions.stream().anyMatch(q -> q.blocking()) ? "NEEDS_CLARIFICATION"
                        : "ANALYZED", List.copyOf(requirements), List.copyOf(assumptions),
                List.copyOf(questions), "DETERMINISTIC_INTENT_ANALYSIS", now, now);
    }

    public EvolutionOpportunity assessOpportunity(String sessionId, String task,
                                                   IntentSpec intent, int pressure, long now) {
        String lower = task == null ? "" : task.toLowerCase(Locale.ROOT);
        String cls = intent.taskClass();
        double uncertainty = Math.max(intent.ambiguity(),
                intent.requirements().isEmpty() ? 0.4 : 0.1);
        int alternativeCount = alternativeCount(task, intent, cls);
        double expectedImprovement = switch (cls) {
            case "PERFORMANCE" -> 0.92;
            case "ARCHITECTURE" -> 0.72;
            case "REFACTOR" -> 0.68;
            case "FEATURE", "MULTIMODULE" -> 0.58;
            case "BUGFIX" -> 0.42;
            case "TESTGEN" -> 0.38;
            case "ANALYSIS" -> 0.25;
            default -> 0.18;
        };
        if (lower.contains("optimize") || lower.contains("performance")
                || lower.contains("latency") || lower.contains("throughput")) {
            expectedImprovement = Math.max(expectedImprovement, 0.9);
        }
        double experimentCost = switch (cls) {
            case "PERFORMANCE", "ARCHITECTURE", "REFACTOR" -> 0.25;
            case "FEATURE", "MULTIMODULE" -> 0.42;
            case "BUGFIX", "TESTGEN" -> 0.55;
            case "ANALYSIS" -> 0.7;
            default -> 0.82;
        };
        double measurability = switch (cls) {
            case "PERFORMANCE" -> 1.0;
            case "TESTGEN" -> 0.9;
            case "BUGFIX", "FEATURE", "MULTIMODULE", "REFACTOR" -> 0.8;
            case "ARCHITECTURE" -> 0.85;
            case "ANALYSIS" -> 0.45;
            default -> 0.25;
        };
        double wrongChoiceRisk = switch (cls) {
            case "ARCHITECTURE", "PERFORMANCE" -> 0.82;
            case "REFACTOR", "MULTIMODULE" -> 0.68;
            case "FEATURE", "BUGFIX" -> 0.5;
            default -> 0.25;
        };
        if (lower.contains("public api") || lower.contains("security")
                || lower.contains("irreversible") || lower.contains("migrate")) {
            wrongChoiceRisk = Math.min(1.0, wrongChoiceRisk + 0.15);
        }
        double resources = 0.85;
        ExperienceSignal signal = historicalSignal(intent.taskClass(),
                experienceSupplier.get());
        double historical = signal.score();
        double altScore = Math.min(1.0, alternativeCount / 3.0);
        double score = 0.15 * uncertainty + 0.15 * altScore + 0.20 * expectedImprovement
                + 0.10 * measurability + 0.15 * wrongChoiceRisk + 0.10 * resources
                + 0.15 * historical - 0.20 * experimentCost;
        score = Math.max(0.0, Math.min(1.0, score));
        List<String> reasons = new ArrayList<>();
        reasons.add("taskClass=" + cls);
        reasons.add("complexity=" + intent.complexity());
        reasons.add("ambiguity=" + String.format(Locale.ROOT, "%.2f", intent.ambiguity()));
        reasons.add("alternatives=" + alternativeCount);
        reasons.add("expectedImprovement=" + String.format(Locale.ROOT, "%.2f", expectedImprovement));
        reasons.add("measurability=" + String.format(Locale.ROOT, "%.2f", measurability));
        reasons.add("experimentCost=" + String.format(Locale.ROOT, "%.2f", experimentCost));
        reasons.add("wrongChoiceRisk=" + String.format(Locale.ROOT, "%.2f", wrongChoiceRisk));
        reasons.add("historicalSuccesses=" + signal.successes()
                + "; historicalFailures=" + signal.failures());
        return new EvolutionOpportunity(UUID.randomUUID().toString(),
                sessionId == null ? "" : sessionId, score, uncertainty, alternativeCount,
                expectedImprovement, experimentCost, measurability, wrongChoiceRisk,
                resources, historical, List.copyOf(reasons), now);
    }

    /** Pressure 0 always declines exploration; otherwise threshold depends on pressure band. */
    public boolean shouldExplore(int pressure, EvolutionOpportunity opportunity, IntentSpec intent) {
        if (pressure <= 0 || opportunity == null || intent == null) {
            return false;
        }
        if (opportunity.alternativeCount() < 2 || opportunity.expectedImprovement() < 0.35) {
            return false;
        }
        return opportunity.score() >= explorationThreshold(pressure);
    }

    /** Opportunity threshold per pressure band; higher pressure lowers it, never removes it. */
    public static double explorationThreshold(int pressure) {
        if (pressure <= 25) {
            return 0.78;      // explore only unusually strong opportunities
        }
        if (pressure <= 50) {
            return 0.60;      // meaningful alternatives in uncertain tasks
        }
        if (pressure <= 75) {
            return 0.45;      // more active candidate exploration
        }
        return 0.35;          // high willingness, still opportunity-gated
    }

    public int evolutionPressure(Session session) {
        if (session != null && session.getMetadata() != null) {
            String raw = session.getMetadata().get(PRESSURE_KEY);
            if (raw == null || raw.isBlank()) {
                raw = session.getMetadata().get(PRESSURE_KEY_ALT);
            }
            if (raw != null && !raw.isBlank()) {
                try {
                    return Math.max(0, Math.min(100, Integer.parseInt(raw.trim())));
                } catch (NumberFormatException ignored) {
                    // ignore invalid persisted value and use default/system fallback
                }
            }
        }
        String property = System.getProperty("evo-code.evolution.pressure");
        if (property == null || property.isBlank()) {
            property = System.getenv("EVO_CODE_EVOLUTION_PRESSURE");
        }
        if (property != null && !property.isBlank()) {
            try {
                return Math.max(0, Math.min(100, Integer.parseInt(property.trim())));
            } catch (NumberFormatException ignored) {
                return DEFAULT_PRESSURE;
            }
        }
        return DEFAULT_PRESSURE;
    }

    public static String classifyTask(String task) {
        String lower = task == null ? "" : task.toLowerCase(Locale.ROOT);
        if (lower.isBlank()) {
            return "GENERIC";
        }
        // Classification follows the requested deliverable and intent, not incidental
        // vocabulary. An architecture/design deliverable stays ARCHITECTURE even when the
        // prompt mentions latency, performance constraints or the word "benchmark"; a pure
        // performance task is recognized by explicit optimization intent or performance
        // vocabulary only when no architecture deliverable is requested.
        boolean strongArchitecture = lower.contains("architecture")
                || lower.contains("architectural")
                || lower.contains("design decision")
                || lower.contains("decision record")
                || lower.contains("design record")
                || lower.contains("system design")
                || lower.contains("design document")
                || lower.contains("component boundar")
                || lower.contains("component decomposition")
                || lower.contains("module boundar")
                || lower.contains("responsibility allocation")
                || lower.contains("dependency model")
                || lower.contains("propose an architecture")
                || lower.contains("design the architecture");
        boolean explicitOptimization = lower.contains("optimize")
                || lower.contains("optimiz")
                || lower.contains("speed up")
                || lower.contains("reduce latency")
                || lower.contains("latency reduction")
                || lower.contains("throughput improvement")
                || lower.contains("improve performance")
                || lower.contains("performance improvement")
                || lower.contains("performance optimization");
        boolean performanceSignal = explicitOptimization
                || lower.contains("performance")
                || lower.contains("latency")
                || lower.contains("throughput")
                || (lower.contains("benchmark") && explicitOptimization);
        boolean secondaryArchitecture = lower.contains("trade-off")
                || lower.contains("compare at least two")
                || lower.contains("compare at least three")
                || lower.contains("alternatives");
        if (strongArchitecture) {
            return "ARCHITECTURE";
        }
        if (performanceSignal) {
            return "PERFORMANCE";
        }
        if (secondaryArchitecture && !explicitOptimization) {
            return "ARCHITECTURE";
        }
        if (lower.contains("refactor") || lower.contains("deduplicat")
                || lower.contains("duplicate") || lower.contains("extract") && lower.contains("helper")) {
            return "REFACTOR";
        }
        if (lower.contains("unit test") || lower.contains("test generation")
                || lower.contains("generate tests") || lower.contains("write tests")
                || lower.contains("add tests") || lower.contains("mutation")) {
            return "TESTGEN";
        }
        if (lower.contains("bug") || lower.contains("fix ") || lower.contains("defect")
                || lower.contains("failing test") || lower.contains("regression")) {
            return "BUGFIX";
        }
        if (lower.contains("multi-module") || lower.contains("multimodule")
                || lower.contains("multi module") || lower.contains("multiple modules")) {
            return "MULTIMODULE";
        }
        if (lower.contains("feature") || lower.contains("implement") || lower.contains("add ")
                || lower.contains("support ") || lower.contains("create ")) {
            return "FEATURE";
        }
        if (lower.contains("analyze") || lower.contains("assess") || lower.contains("review")
                || lower.contains("explain") || lower.contains("research")) {
            return "ANALYSIS";
        }
        if (lower.contains("hello") || lower.contains("hi ") || lower.length() < 12) {
            return "GENERIC";
        }
        return "CODE";
    }

    private static int complexity(String task, List<RequirementSpec> requirements, String taskClass) {
        int c = 1;
        if (task != null && task.length() > 180) c++;
        if (task != null && task.length() > 600) c++;
        if (requirements != null && requirements.size() >= 2) c++;
        if (requirements != null && requirements.size() >= 4) c++;
        if (List.of("ARCHITECTURE", "REFACTOR", "PERFORMANCE", "MULTIMODULE")
                .contains(taskClass)) c++;
        return Math.max(1, Math.min(5, c));
    }

    private static double ambiguity(String task, List<OpenQuestionSpec> questions) {
        String lower = task == null ? "" : task.toLowerCase(Locale.ROOT);
        double a = 0.0;
        if (lower.contains("tbd") || lower.contains("unclear")
                || lower.contains("ambiguous") || lower.contains("not specified")
                || lower.contains("maybe") || lower.contains("somehow")) {
            a += 0.35;
        }
        if (lower.contains("either") && lower.contains(" or ")) {
            a += 0.35;
        }
        if (lower.contains("improve") || lower.contains("make it better")
                || lower.contains("as expected")) {
            a += 0.15;
        }
        if (questions != null) {
            for (OpenQuestionSpec q : questions) {
                if (q.blocking()) {
                    a += 0.25;
                }
            }
        }
        return Math.max(0.0, Math.min(1.0, a));
    }

    private static String objective(String text) {
        if (text == null) return "";
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) return "";
        int dot = normalized.indexOf(". ");
        String first = dot > 20 ? normalized.substring(0, dot + 1) : normalized;
        return first.length() > 240 ? first.substring(0, 240) + "…" : first;
    }

    private static String expectedOutcome(String taskClass, String text) {
        return switch (taskClass) {
            case "PERFORMANCE" -> "Verified measurable improvement with preserved correctness and no regression.";
            case "ARCHITECTURE" -> "Explicit alternatives/decision evidence and verified implementation consistent with constraints.";
            case "REFACTOR" -> "Behavior-preserving simplification with verified build/tests and public API preservation.";
            case "TESTGEN" -> "Generated tests that compile, pass and detect meaningful defects.";
            case "BUGFIX" -> "Defect corrected with passing verification and no unintended changes.";
            case "FEATURE", "MULTIMODULE" -> "Requested functionality implemented and verified by build/tests/acceptance.";
            case "ANALYSIS" -> "Evidence-based analysis with provenance and explicit uncertainty.";
            default -> "Requested task completed and independently verified where possible.";
        };
    }

    private static int alternativeCount(String task, IntentSpec intent, String cls) {
        String lower = task == null ? "" : task.toLowerCase(Locale.ROOT);
        int n = switch (cls) {
            case "PERFORMANCE", "ARCHITECTURE", "REFACTOR" -> 3;
            case "FEATURE", "MULTIMODULE" -> 2;
            default -> 1;
        };
        if (lower.contains("alternative") || lower.contains("compare")
                || lower.contains("option") || lower.contains("trade-off")) {
            n = Math.max(n, 3);
        }
        if (intent.requirements() != null && intent.requirements().size() >= 2) {
            n = Math.min(3, n + 1);
        }
        return Math.max(1, Math.min(3, n));
    }

    private record ExperienceSignal(double score, int successes, int failures) {
    }

    /**
     * Historical evidence is based on verified successful experiences for the task class;
     * failed experiments are counted for diagnostics but do not inflate the opportunity
     * score (they should not be treated as reusable success evidence).
     */
    private ExperienceSignal historicalSignal(String taskClass, ExperienceService service) {
        if (service == null) {
            return new ExperienceSignal(0.0, 0, 0);
        }
        try {
            List<Experience> items = service.listScoped("", taskClass, null, 20);
            int successes = 0;
            int failures = 0;
            for (Experience item : items) {
                if (item == null || !Experience.STATUS_ACTIVE.equals(item.status())) {
                    continue;
                }
                if (item.success() && item.verified()) {
                    successes++;
                } else if (!item.success()) {
                    failures++;
                }
            }
            return new ExperienceSignal(Math.min(1.0, successes / 5.0), successes, failures);
        } catch (RuntimeException e) {
            return new ExperienceSignal(0.0, 0, 0);
        }
    }

    private ExecutionStrategy selectStrategy(IntentSpec intent, boolean exploratory) {
        if (exploratory) {
            return ExecutionStrategy.EXPLORATORY;
        }
        boolean multipleRequirements = intent.requirements().size() >= 2;
        boolean complexClass = List.of("ARCHITECTURE", "REFACTOR", "PERFORMANCE",
                "MULTIMODULE").contains(intent.taskClass());
        // A single-requirement deterministic task keeps the direct path even when its
        // class is PERFORMANCE: class alone is not a reason to add planning overhead.
        if (intent.complexity() >= 4 || multipleRequirements) {
            return intent.complexity() >= 4 || intent.ambiguity() > 0.15
                    ? ExecutionStrategy.ITERATIVE : ExecutionStrategy.PLANNED;
        }
        if (complexClass && intent.complexity() >= 3
                && (intent.ambiguity() > 0.15 || multipleRequirements)) {
            return ExecutionStrategy.PLANNED;
        }
        return ExecutionStrategy.DIRECT;
    }

    private ExplorationBudget buildBudget(String sessionId, int pressure,
                                          EvolutionOpportunity opportunity,
                                          boolean exploratory, IntentSpec intent,
                                          ExecutionStrategy strategy, long now) {
        if (!exploratory) {
            String reason = pressure <= 0 ? "PRESSURE_ZERO"
                    : opportunity.alternativeCount() < 2 ? "NO_MEANINGFUL_ALTERNATIVES"
                    : opportunity.expectedImprovement() < 0.35 ? "EXPECTED_IMPROVEMENT_TOO_LOW"
                    : opportunity.score() < explorationThreshold(pressure)
                            ? "OPPORTUNITY_BELOW_THRESHOLD"
                    : "STANDARD_PATH_SELECTED";
            return new ExplorationBudget(UUID.randomUUID().toString(), sessionId, pressure,
                    0, 0, 1, 0, 0, 0, 100, 0, 0,
                    0, 0, 0, 0, 0, 0, ExplorationBudget.STATUS_INACTIVE, reason, now, now);
        }
        int candidates = Math.max(2, Math.min(3, 1 + pressure / 40));
        int generations = pressure >= 76 ? 2 : 1;
        int parallel = pressure >= 60 ? 2 : 1;
        int maxRequests = pressure >= 76 ? 24 : 16;
        long maxTokens = pressure >= 76 ? 120_000L : 80_000L;
        long maxElapsed = pressure >= 76 ? 900L : 600L;
        return new ExplorationBudget(UUID.randomUUID().toString(), sessionId, pressure,
                candidates, generations, parallel, maxRequests, maxTokens, maxElapsed,
                85.0, 0, 0, 0, 0, 0, 0, 0, 0,
                ExplorationBudget.STATUS_ACTIVE, "", now, now);
    }

    private List<String> explorationApproaches(String task, IntentSpec intent) {
        List<String> approaches = new ArrayList<>();
        String base = objective(task);
        String diversityRule = " Produce a materially different engineering approach, not a "
                + "rephrasing or cosmetic variant of another candidate.";
        switch (intent.taskClass()) {
            case "ARCHITECTURE" -> {
                approaches.add("Shared helper/cohesive boundary: extract the shared "
                        + "responsibility into one cohesive component while preserving public "
                        + "APIs, behavior and existing tests; document trade-offs." + diversityRule
                        + " Objective: " + base);
                approaches.add("Strategy/policy abstraction: introduce an explicit "
                        + "policy/strategy boundary so callers depend on an abstraction rather "
                        + "than duplicated logic; document alternatives, risks and migration."
                        + diversityRule + " Objective: " + base);
                approaches.add("Dependency/ownership refactor: move ownership and dependency "
                        + "direction between existing components while preserving externally "
                        + "observed behavior; explain why this boundary is preferable."
                        + diversityRule + " Objective: " + base);
            }
            case "REFACTOR" -> {
                approaches.add("Extract shared helper: deduplicate into a single cohesive helper "
                        + "with unchanged public APIs and verification." + diversityRule
                        + " Objective: " + base);
                approaches.add("Policy/strategy boundary: encapsulate varying behavior behind "
                        + "a policy or strategy abstraction while preserving behavior."
                        + diversityRule + " Objective: " + base);
                approaches.add("Responsibility consolidation: move duplicated logic into the "
                        + "existing owning component and simplify callers without changing "
                        + "public contracts." + diversityRule + " Objective: " + base);
            }
            case "PERFORMANCE" -> {
                approaches.add("Minimal in-place optimization: improve the existing "
                        + "implementation with the smallest correct diff, preserving structure, "
                        + "APIs and tests; justify the complexity improvement." + diversityRule
                        + " Objective: " + base);
                approaches.add("Algorithmic/data-structure replacement: replace the core "
                        + "algorithm or data structure with a materially different approach "
                        + "(e.g. different asymptotic complexity or computation strategy) and "
                        + "prove behavior with build/tests." + diversityRule
                        + " Objective: " + base);
                approaches.add("Compatibility-first simplification: prioritize edge-case "
                        + "correctness, minimal operational risk and API preservation; only "
                        + "optimize when justified and verified." + diversityRule
                        + " Objective: " + base);
            }
            default -> {
                approaches.add("Minimal verified implementation: make the smallest correct "
                        + "change while preserving existing APIs and tests." + diversityRule
                        + " Objective: " + base);
                approaches.add("Alternative decomposition: solve the task by a different "
                        + "component boundary or execution strategy with explicit trade-offs "
                        + "and verification." + diversityRule + " Objective: " + base);
                approaches.add("Defensive/edge-case-first implementation: enumerate failure "
                        + "modes and constraints first, then implement and verify each."
                        + diversityRule + " Objective: " + base);
            }
        }
        return List.copyOf(approaches);
    }

    private String strategyReason(IntentSpec intent, int pressure,
                                  EvolutionOpportunity opportunity, boolean exploratory) {
        String pressureText = "pressure=" + pressure;
        if (exploratory) {
            return "Exploratory strategy selected (" + pressureText + ", opportunity="
                    + String.format(Locale.ROOT, "%.2f", opportunity.score())
                    + ", alternatives=" + opportunity.alternativeCount()
                    + "): meaningful measurable alternatives justify bounded candidate evaluation.";
        }
        if (pressure <= 0) {
            return "Standard strategy selected (" + pressureText + "): evolution disabled by default; "
                    + "no candidate/exploration overhead.";
        }
        return "Standard strategy selected (" + pressureText + ", opportunity="
                + String.format(Locale.ROOT, "%.2f", opportunity.score())
                + "): opportunity/cost/risk does not justify exploration.";
    }

    private String planGuidance(String task, IntentSpec intent, ExecutionStrategy strategy) {
        StringBuilder out = new StringBuilder();
        out.append("Adaptive plan (").append(strategy).append(", revision 1):\n");
        List<RequirementSpec> mandatory = intent.requirements().stream()
                .filter(r -> RequirementSpec.MANDATORY.equals(r.classification())).toList();
        int step = 1;
        if (List.of("ARCHITECTURE", "REFACTOR", "PERFORMANCE").contains(intent.taskClass())) {
            out.append(step++).append(". Inspect relevant code, constraints and alternatives.\n");
        } else {
            out.append(step++).append(". Inspect the target repository and existing tests.\n");
        }
        if (mandatory.isEmpty()) {
            out.append(step++).append(". Implement the objective: ").append(objective(task)).append("\n");
        } else {
            for (RequirementSpec r : mandatory) {
                out.append(step++).append(". Satisfy ").append(r.id()).append(": ")
                        .append(r.description()).append("\n");
            }
        }
        out.append(step).append(". Verify with build/tests and report evidence; revise the plan "
                + "only when evidence invalidates an assumption.");
        return out.toString();
    }
}
