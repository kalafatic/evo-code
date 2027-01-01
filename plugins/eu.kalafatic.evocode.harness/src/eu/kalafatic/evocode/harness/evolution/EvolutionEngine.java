package eu.kalafatic.evocode.harness.evolution;

import eu.kalafatic.evocode.config.routing.ModelSelection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.AgentRun;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.harness.intelligence.AdaptiveHarnessCoordinator;
import eu.kalafatic.evocode.harness.intelligence.ExplorationBudgetTracker;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.CandidateService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import eu.kalafatic.evocode.harness.memory.ExperienceMemory;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Evolutionary engineering execution: one evolution round develops multiple independent
 * candidate solutions in isolated environments, independently evaluates each against real
 * evidence, and selects the strongest valid candidate (or none). This is the coordinating
 * authority for candidate generation/selection; it reuses the existing agent loop, evaluator,
 * change manager and candidate persistence — it is not a second execution engine.
 */
public final class EvolutionEngine {

    /** One evolution request. */
    public record EvolutionRequest(
            String sessionId,
            String processId,
            String task,
            Workspace baselineWorkspace,
            Path baselineRepoDir,
            List<String> approaches,
            String providerId,
            String modelId,
            AgentRole role,
            int maxCandidates,
            int evolutionPressure,
            ExplorationBudget explorationBudget,
            ExplorationBudgetTracker budgetTracker,
            BooleanSupplier cancelled
    ) {
        /** Backward-compatible constructor without pressure/budget metadata. */
        public EvolutionRequest(String sessionId, String processId, String task,
                                Workspace baselineWorkspace, Path baselineRepoDir,
                                List<String> approaches, String providerId, String modelId,
                                AgentRole role, int maxCandidates) {
            this(sessionId, processId, task, baselineWorkspace, baselineRepoDir, approaches,
                    providerId, modelId, role, maxCandidates, 0, null, null, () -> false);
        }

        /** Backward-compatible constructor without a live budget tracker. */
        public EvolutionRequest(String sessionId, String processId, String task,
                                Workspace baselineWorkspace, Path baselineRepoDir,
                                List<String> approaches, String providerId, String modelId,
                                AgentRole role, int maxCandidates, int evolutionPressure,
                                ExplorationBudget explorationBudget) {
            this(sessionId, processId, task, baselineWorkspace, baselineRepoDir, approaches,
                    providerId, modelId, role, maxCandidates, evolutionPressure,
                    explorationBudget, null, () -> false);
        }

        /** Backward-compatible constructor without a cancellation probe. */
        public EvolutionRequest(String sessionId, String processId, String task,
                                Workspace baselineWorkspace, Path baselineRepoDir,
                                List<String> approaches, String providerId, String modelId,
                                AgentRole role, int maxCandidates, int evolutionPressure,
                                ExplorationBudget explorationBudget,
                                ExplorationBudgetTracker budgetTracker) {
            this(sessionId, processId, task, baselineWorkspace, baselineRepoDir, approaches,
                    providerId, modelId, role, maxCandidates, evolutionPressure,
                    explorationBudget, budgetTracker, () -> false);
        }
    }

    /** One candidate's outcome within a round. */
    public record CandidateOutcome(Candidate candidate,
                                   EvaluationEngine.Evaluation evaluation,
                                   int changeCount) {
    }

    private final ToolCallingAgentLoop loop;
    private final EvaluationEngine evaluator;
    private final AgentEngine agentEngine;
    private final ChangeManager changeManager;
    private final EventBus eventBus;
    private final Supplier<CandidateService> candidateSupplier;
    private final Supplier<SessionService> sessionSupplier;
    private final Supplier<WorkspaceService> workspaceSupplier;
    private final RepositoryOperations repositoryOperations;
    private final CandidateIsolation isolation;
    private final Path isolationRoot;
    private final JGitEngine git;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExperienceMemory experienceMemory;
    private Supplier<ToolEngine> toolEngineSupplier = () -> null;
    private Supplier<BuildResultService> buildResultServiceSupplier = () -> null;

    /** Injects the experience memory for evolutionary learning (winner/rejected feedback). */
    public void setExperienceMemory(ExperienceMemory experienceMemory) {
        this.experienceMemory = experienceMemory;
    }

    /** Injects the shared ToolEngine for deterministic candidate build/test evidence. */
    public void setToolEngineSupplier(Supplier<ToolEngine> supplier) {
        this.toolEngineSupplier = supplier == null ? () -> null : supplier;
    }

    /** Injects the durable build/test evidence store for candidate evaluation. */
    public void setBuildResultServiceSupplier(Supplier<BuildResultService> supplier) {
        this.buildResultServiceSupplier = supplier == null ? () -> null : supplier;
    }

    public EvolutionEngine(ToolCallingAgentLoop loop, EvaluationEngine evaluator,
                           AgentEngine agentEngine, EventBus eventBus,
                           Supplier<CandidateService> candidateSupplier,
                           Supplier<SessionService> sessionSupplier,
                           Supplier<WorkspaceService> workspaceSupplier,
                           JGitEngine git, Path isolationRoot) {
        this.loop = Objects.requireNonNull(loop, "loop");
        this.evaluator = Objects.requireNonNull(evaluator, "evaluator");
        this.agentEngine = Objects.requireNonNull(agentEngine, "agentEngine");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.candidateSupplier = candidateSupplier == null ? () -> null : candidateSupplier;
        this.sessionSupplier = Objects.requireNonNull(sessionSupplier, "sessionSupplier");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        this.repositoryOperations = new RepositoryOperations(git, wm::repositoryDir);
        this.changeManager = new ChangeManager(this.repositoryOperations);
        this.isolation = new CandidateIsolation(git);
        this.isolationRoot = isolationRoot;
        this.git = git;
    }

    /** Internal state of one candidate attempt during a multi-generation run. */
    private static final class Attempt {
        Candidate candidate;
        EvaluationEngine.Evaluation evaluation;
        int changeCount;
        CandidateDiversityAnalyzer.Snapshot snapshot;
        ArchitecturalProfileAnalyzer.Profile profile;
        double score;
        boolean accepted;
        boolean duplicate;
        boolean noImprovement;
        boolean budgetExhausted;
        boolean interrupted;
        boolean modelFailure;
        String rejectionReason = "";
        double evaluationQuality;
        double buildPass;
        double testPass;
        double artifactCompleteness;
        long createdOrder;

        Attempt(Candidate candidate, EvaluationEngine.Evaluation evaluation, int changeCount,
                CandidateDiversityAnalyzer.Snapshot snapshot,
                ArchitecturalProfileAnalyzer.Profile profile, double score,
                boolean accepted) {
            this.candidate = candidate;
            this.evaluation = evaluation;
            this.changeCount = changeCount;
            this.snapshot = snapshot;
            this.profile = profile;
            this.score = score;
            this.accepted = accepted;
        }
    }

    /** Computed fitness evidence and parent-relative improvement for one candidate. */
    private record FitnessResult(String json, double score, double evaluationQuality,
                                 double buildPass, double testPass,
                                 double artifactCompleteness, boolean improved,
                                 String improvements) {
    }

    /**
     * Runs genuine multi-generation evolution: generation 1 explores materially different
     * candidate approaches from the protected baseline; each later generation derives
     * descendants (refinement, alternate branch, combination) from the best evaluated
     * parent(s), inheriting the parent's isolated worktree and evaluation knowledge, and is
     * independently evaluated for measurable improvement. Exploration is bounded by the
     * live budget (candidate, generation, model request, token and elapsed limits) and
     * stops explicitly on convergence, duplicate/equivalent architecture, budget exhaustion,
     * cancellation or failure to find a verified winner.
     */
    public List<CandidateOutcome> evolve(EvolutionRequest request) {
        CandidateService candidates = candidateSupplier.get();
        int round = candidates != null ? candidates.latestRound(request.sessionId()) + 1 : 1;
        ExplorationBudget budget = request.explorationBudget();
        ExplorationBudgetTracker resolvedTracker = request.budgetTracker();
        if (resolvedTracker == null && budget != null) {
            resolvedTracker = new ExplorationBudgetTracker(budget);
        }
        final ExplorationBudgetTracker tracker = resolvedTracker;
        if (budget != null && (!ExplorationBudget.STATUS_ACTIVE.equals(budget.status())
                || budget.maxCandidates() <= 0 || budget.maxGenerations() <= 0
                || budget.maxModelRequests() <= 0)) {
            return List.of();
        }
        if (request.approaches().isEmpty()) {
            return List.of();
        }
        if (isCancelled(request, tracker)) {
            if (tracker != null) {
                tracker.markCancelled("CANCELLED");
            }
            return List.of();
        }
        int maxCandidates = Math.max(1, request.maxCandidates());
        if (budget != null && budget.maxCandidates() > 0) {
            maxCandidates = Math.min(maxCandidates, budget.maxCandidates());
        }
        int maxGenerations = budget != null && budget.maxGenerations() > 0
                ? budget.maxGenerations() : 1;
        maxGenerations = Math.max(1, Math.min(maxGenerations, maxCandidates));
        if (maxGenerations == 1) {
            maxCandidates = Math.min(maxCandidates, request.approaches().size());
        }
        int initialCount = maxGenerations == 1
                ? Math.max(1, Math.min(request.approaches().size(), maxCandidates))
                : Math.max(1, Math.min(request.approaches().size(),
                        Math.max(1, maxCandidates - (maxGenerations - 1))));
        if (maxGenerations > 1 && initialCount >= maxCandidates) {
            // At least one candidate slot must remain for a descendant generation.
            maxGenerations = 1;
        }
        String baselineRef = git.headCommit(request.baselineRepoDir());
        String taskClass = AdaptiveHarnessCoordinator.classifyTask(request.task());
        Session agentSession = session(request.sessionId());
        List<Attempt> attempts = new ArrayList<>();
        List<CandidateDiversityAnalyzer.Snapshot> priorSnapshots = new ArrayList<>();
        List<ArchitecturalProfileAnalyzer.Profile> priorProfiles = new ArrayList<>();
        List<String> priorCandidateIds = new ArrayList<>();
        boolean stopAll = false;
        boolean convergedStop = false;
        String convergenceReason = "";
        long creationOrder = 0;

        for (int generation = 1; generation <= maxGenerations && !stopAll; generation++) {
            if (isCancelled(request, tracker)) {
                if (tracker != null) {
                    tracker.markCancelled("CANCELLED");
                }
                stopAll = true;
                break;
            }
            if (tracker != null && !tracker.beginGeneration()) {
                stopAll = true;
                break;
            }
            int slots;
            if (generation == 1) {
                slots = initialCount;
            } else {
                int remaining = maxCandidates - attempts.size();
                if (remaining <= 0) {
                    break;
                }
                int reserveAfter = maxGenerations - generation;
                slots = Math.max(1, remaining - reserveAfter);
                slots = Math.min(slots, 2);
            }
            if (slots <= 0) {
                break;
            }
            Attempt primaryParent = null;
            Attempt secondParent = null;
            if (generation > 1) {
                List<Attempt> pool = parentPool(attempts);
                if (pool.isEmpty()) {
                    if (tracker != null) {
                        tracker.stop(ExplorationBudgetTracker.STOP_NO_PARENT);
                    }
                    stopAll = true;
                    break;
                }
                pool.sort(bestFirst());
                primaryParent = pool.get(0);
                for (int p = 1; p < pool.size(); p++) {
                    Attempt candidateParent = pool.get(p);
                    if (!candidateParent.candidate.id().equals(primaryParent.candidate.id())
                            && !Objects.equals(candidateParent.candidate.worktreeRoot(),
                                    primaryParent.candidate.worktreeRoot())) {
                        secondParent = candidateParent;
                        break;
                    }
                }
            }
            boolean generationImproved = generation == 1;
            boolean generationConverged = false;
            for (int slot = 0; slot < slots && !stopAll; slot++) {
                if (isCancelled(request, tracker)) {
                    if (tracker != null) {
                        tracker.markCancelled("CANCELLED");
                    }
                    stopAll = true;
                    break;
                }
                if (tracker != null && !tracker.tryStartCandidate()) {
                    stopAll = true;
                    break;
                }
                String id = UUID.randomUUID().toString();
                String approach;
                String mutationType;
                List<String> parentIds = new ArrayList<>();
                Attempt parent = generation == 1 ? null : primaryParent;
                Attempt combineSecond = null;
                if (generation == 1) {
                    approach = request.approaches().get(Math.min(slot,
                            request.approaches().size() - 1));
                    mutationType = "INITIAL";
                } else if (slot == 1 && secondParent != null) {
                    combineSecond = secondParent;
                    approach = combinationApproach(primaryParent, secondParent);
                    mutationType = "COMBINATION";
                    parentIds.add(primaryParent.candidate.id());
                    parentIds.add(secondParent.candidate.id());
                } else if (slot == 0) {
                    approach = refinementApproach(primaryParent, generation);
                    mutationType = "REFINEMENT";
                    parentIds.add(primaryParent.candidate.id());
                } else {
                    approach = alternateApproach(primaryParent, generation, slot);
                    mutationType = "ALTERNATE_BRANCH";
                    parentIds.add(primaryParent.candidate.id());
                }
                Path dir = generation == 1
                        ? isolation.isolate(request.baselineRepoDir(), isolationRoot, id)
                        : isolation.isolateDescendant(request.baselineRepoDir(),
                                Path.of(parent.candidate.worktreeRoot()), isolationRoot, id);
                Workspace candidateWorkspace = buildWorkspace(id, dir);
                String lineage = buildLineageJson(generation, id, approach, mutationType,
                        parentIds, taskClass, parent, combineSecond);
                String genome = buildGenomeJson(approach, generation, parentIds, mutationType,
                        taskClass, parent, combineSecond);
                String experimentConfig = buildExperimentConfig(request, maxCandidates,
                        maxGenerations, generation, slot, parentIds, mutationType);
                String candidateTask = buildCandidateTask(request.task(), approach, generation,
                        mutationType, parent, combineSecond);
                String title = generation == 1
                        ? "Candidate " + (slot + 1)
                        : "Generation " + generation + " " + mutationType + " of "
                                + (parent == null ? "?" : parent.candidate.title());
                Candidate candidate = new Candidate(id, request.sessionId(),
                        request.processId(), round,
                        parentIds.isEmpty() ? null : parentIds.get(0), null, title,
                        approach, dir.toString(), Candidate.IMPLEMENTING, null,
                        Instant.now(), Instant.now(), baselineRef, genome,
                        toJsonString(parentIds), generation, experimentConfig, "{}",
                        "{}", "PENDING", lineage);
                if (candidates != null) {
                    candidates.record(candidate);
                }
                eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_CREATED,
                        request.sessionId(), "{\"candidateId\":\"" + id
                                + "\",\"round\":" + round + ",\"generation\":" + generation
                                + ",\"parentIds\":" + toJsonString(parentIds) + "}"));

                long trackerRequestsBefore = tracker == null ? 0 : tracker.usedModelRequests();
                long trackerPromptBefore = tracker == null ? 0 : tracker.usedPromptTokens();
                long trackerCompletionBefore = tracker == null ? 0
                        : tracker.usedCompletionTokens();
                long trackerReasoningBefore = tracker == null ? 0
                        : tracker.usedReasoningTokens();
                long started = System.currentTimeMillis();
                var run = agentEngine.startRun(request.sessionId(), request.role(),
                        request.providerId(), request.modelId());
                String lineageBrief = buildIsolationBrief(candidate, parent, combineSecond,
                        generation, mutationType);
                var outcome = loop.run(candidateWorkspace, agentSession, candidateTask,
                        request.providerId(), request.modelId(),
                        services(run.id(), request.sessionId(), id, approach, tracker,
                                lineageBrief),
                        () -> isCancelled(request, tracker)
                                || (tracker != null && tracker.isStopped()));
                long elapsed = Math.max(0L, System.currentTimeMillis() - started);
                agentEngine.finishRun(run.id(),
                        outcome.success() ? ExecutionState.COMPLETED : ExecutionState.FAILED,
                        outcome.summary());

                if (isCancelled(request, tracker)) {
                    if (tracker != null) {
                        tracker.markCancelled("CANCELLED");
                    }
                    String evaluationText = "CANCELLED: exploration cancelled before candidate "
                            + "evaluation completed; workspace changes preserved in candidate worktree.";
                    EvaluationEngine.Evaluation evaluation = new EvaluationEngine.Evaluation(
                            EvaluationEngine.Verdict.INCONCLUSIVE, evaluationText, "high",
                            "Cancelled; preserve partial work and fall back",
                            request.providerId(), request.modelId(), outcome.summary());
                    String resourceJson = resourceJson(elapsed, outcome, tracker,
                            trackerRequestsBefore, trackerPromptBefore,
                            trackerCompletionBefore, trackerReasoningBefore);
                    Candidate interrupted = candidate.withIntelligence(evaluationText, genome,
                            toJsonString(parentIds), generation, experimentConfig, resourceJson,
                            "{\"score\":0.0,\"hardGatesPassed\":false,\"cancelled\":true,"
                                    + "\"generation\":" + generation + "}",
                            "CANCELLED", lineage)
                            .withStateEvaluation(Candidate.INTERRUPTED, evaluationText);
                    if (candidates != null) {
                        candidates.updateDetails(interrupted);
                    }
                    Attempt cancelledAttempt = new Attempt(
                            candidates != null ? candidates.get(id).orElse(interrupted)
                                    : interrupted,
                            evaluation, 0, null, null, 0.0, false);
                    cancelledAttempt.interrupted = true;
                    cancelledAttempt.rejectionReason = "cancelled";
                    cancelledAttempt.createdOrder = creationOrder++;
                    attempts.add(cancelledAttempt);
                    stopAll = true;
                    break;
                }

                if (tracker != null && tracker.isExhausted()) {
                    String reason = tracker.stopReason();
                    String evaluationText = "BUDGET_EXHAUSTED: " + reason
                            + " before independent candidate evaluation could run; "
                            + "workspace changes preserved in candidate worktree.";
                    EvaluationEngine.Evaluation evaluation = new EvaluationEngine.Evaluation(
                            EvaluationEngine.Verdict.INCONCLUSIVE, evaluationText, "high",
                            "Stop exploration and retain standard path unless a prior verified candidate exists",
                            request.providerId(), request.modelId(), outcome.summary());
                    List<ChangeSet> exhaustedChanges = safeChanges(changeManager,
                            candidateWorkspace, request.sessionId(), run.id());
                    String resourceJson = resourceJson(elapsed, outcome, tracker,
                            trackerRequestsBefore, trackerPromptBefore,
                            trackerCompletionBefore, trackerReasoningBefore);
                    String fitnessJson = budgetExhaustedFitness(taskClass, reason,
                            changedFileCount(exhaustedChanges, null), generation, parentIds);
                    Candidate exhausted = candidate.withIntelligence(evaluationText, genome,
                            toJsonString(parentIds), generation, experimentConfig, resourceJson,
                            fitnessJson, "BUDGET_EXHAUSTED", lineage)
                            .withStateEvaluation(Candidate.BUDGET_EXHAUSTED, evaluationText);
                    if (candidates != null) {
                        candidates.updateDetails(exhausted);
                    }
                    eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_EVALUATED,
                            request.sessionId(), "{\"candidateId\":\"" + id
                                    + "\",\"generation\":" + generation
                                    + ",\"verdict\":\"BUDGET_EXHAUSTED\"}"));
                    Attempt exhaustedAttempt = new Attempt(
                            candidates != null ? candidates.get(id).orElse(exhausted)
                                    : exhausted,
                            evaluation, 0, null, null, 0.0, false);
                    exhaustedAttempt.budgetExhausted = true;
                    exhaustedAttempt.rejectionReason = "budget exhausted: " + reason;
                    exhaustedAttempt.createdOrder = creationOrder++;
                    attempts.add(exhaustedAttempt);
                    stopAll = true;
                    break;
                }

                List<ChangeSet> changes = safeChanges(changeManager, candidateWorkspace,
                        request.sessionId(), run.id());
                CandidateDiversityAnalyzer.Snapshot snapshot =
                        CandidateDiversityAnalyzer.snapshot(candidateWorkspace, changes);
                ArchitecturalProfileAnalyzer.Profile profile =
                        ArchitecturalProfileAnalyzer.analyze(snapshot);

                if (generation == 1) {
                    String duplicateOf = null;
                    double duplicateSimilarity = 0.0;
                    boolean equivalentArchitecture = false;
                    for (int previous = 0; previous < priorSnapshots.size(); previous++) {
                        if (CandidateDiversityAnalyzer.isDuplicate(snapshot,
                                priorSnapshots.get(previous))) {
                            duplicateOf = priorCandidateIds.get(previous);
                            duplicateSimilarity = CandidateDiversityAnalyzer.similarity(snapshot,
                                    priorSnapshots.get(previous));
                            break;
                        }
                        if (ArchitecturalProfileAnalyzer.equivalentArchitecture(profile,
                                priorProfiles.get(previous))) {
                            duplicateOf = priorCandidateIds.get(previous);
                            equivalentArchitecture = true;
                            duplicateSimilarity =
                                    ArchitecturalProfileAnalyzer.overallSimilarity(profile,
                                            priorProfiles.get(previous));
                            break;
                        }
                    }
                    if (duplicateOf != null) {
                        String evaluationText = "REJECTED_DUPLICATE of candidate " + duplicateOf
                                + (equivalentArchitecture
                                        ? " (equivalent architectural profile, similarity "
                                        : " (token-set similarity ")
                                + String.format(Locale.ROOT, "%.2f", duplicateSimilarity)
                                + "): candidate produces an equivalent solution and is not a "
                                + "meaningful alternative; exploration stops because additional "
                                + "candidates have no demonstrated expected value.";
                        EvaluationEngine.Evaluation evaluation =
                                new EvaluationEngine.Evaluation(
                                        EvaluationEngine.Verdict.INCONCLUSIVE, evaluationText,
                                        "high", "Stop exploration and keep best verified solution",
                                        request.providerId(), request.modelId(),
                                        outcome.summary());
                        String resourceJson = resourceJson(elapsed, outcome, tracker,
                                trackerRequestsBefore, trackerPromptBefore,
                                trackerCompletionBefore, trackerReasoningBefore);
                        String fitnessJson = duplicateFitness(taskClass, duplicateOf,
                                duplicateSimilarity, snapshot, profile,
                                changedFileCount(changes, snapshot), generation, parentIds);
                        Candidate duplicate = candidate.withIntelligence(evaluationText, genome,
                                toJsonString(parentIds), generation, experimentConfig,
                                resourceJson, fitnessJson, "REJECTED_DUPLICATE", lineage)
                                .withStateEvaluation(Candidate.REJECTED, evaluationText);
                        if (candidates != null) {
                            candidates.updateDetails(duplicate);
                        }
                        eventBus.publish(StandardEvent.of(
                                EvoCodeEventType.CANDIDATE_EVALUATED, request.sessionId(),
                                "{\"candidateId\":\"" + id + "\",\"generation\":" + generation
                                        + ",\"verdict\":\"REJECTED_DUPLICATE\"}"));
                        if (tracker != null) {
                            tracker.stop("DUPLICATE_CANDIDATE_NO_ADDITIONAL_VALUE");
                        }
                        Attempt duplicateAttempt = new Attempt(
                                candidates != null ? candidates.get(id).orElse(duplicate)
                                        : duplicate,
                                evaluation, changes.size(), snapshot, profile, 0.0, false);
                        duplicateAttempt.duplicate = true;
                        duplicateAttempt.rejectionReason = "duplicate/equivalent to candidate "
                                + duplicateOf;
                        duplicateAttempt.createdOrder = creationOrder++;
                        attempts.add(duplicateAttempt);
                        stopAll = true;
                        break;
                    }
                    priorSnapshots.add(snapshot);
                    priorProfiles.add(profile);
                    priorCandidateIds.add(id);
                } else if (parent != null && sameSnapshot(parent.snapshot, snapshot)) {
                    String evaluationText = "NO_IMPROVEMENT: generation " + generation
                            + " descendant produced no workspace change relative to parent "
                            + parent.candidate.id() + "; branch converged without new useful "
                            + "evidence and is rejected.";
                    EvaluationEngine.Evaluation evaluation = new EvaluationEngine.Evaluation(
                            EvaluationEngine.Verdict.INCONCLUSIVE, evaluationText, "high",
                            "Stop this branch and retain the parent solution",
                            request.providerId(), request.modelId(), outcome.summary());
                    String resourceJson = resourceJson(elapsed, outcome, tracker,
                            trackerRequestsBefore, trackerPromptBefore,
                            trackerCompletionBefore, trackerReasoningBefore);
                    String fitnessJson = noImprovementFitness(taskClass, parent,
                            snapshot, profile, generation, parentIds);
                    Candidate noProgress = candidate.withIntelligence(evaluationText, genome,
                            toJsonString(parentIds), generation, experimentConfig, resourceJson,
                            fitnessJson, "NO_IMPROVEMENT", lineage)
                            .withStateEvaluation(Candidate.REJECTED, evaluationText);
                    if (candidates != null) {
                        candidates.updateDetails(noProgress);
                    }
                    eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_EVALUATED,
                            request.sessionId(), "{\"candidateId\":\"" + id
                                    + "\",\"generation\":" + generation
                                    + ",\"verdict\":\"NO_IMPROVEMENT\"}"));
                    Attempt noProgressAttempt = new Attempt(
                            candidates != null ? candidates.get(id).orElse(noProgress)
                                    : noProgress,
                            evaluation, changes.size(), snapshot, profile, 0.0, false);
                    noProgressAttempt.noImprovement = true;
                    noProgressAttempt.rejectionReason =
                            "no workspace progress relative to parent";
                    noProgressAttempt.createdOrder = creationOrder++;
                    attempts.add(noProgressAttempt);
                    generationConverged = true;
                    continue;
                }

                EvaluationEngine.Evaluation evaluation = evaluateCandidate(request,
                        candidate, candidateWorkspace, run, outcome, changes, taskClass,
                        tracker, snapshot);
                String buildStatus = statusFor(request.sessionId(), run.id(),
                        BuildResult.KIND_BUILD);
                String testStatus = statusFor(request.sessionId(), run.id(),
                        BuildResult.KIND_TEST);
                String resourceJson = resourceJson(elapsed, outcome, tracker,
                        trackerRequestsBefore, trackerPromptBefore,
                        trackerCompletionBefore, trackerReasoningBefore);
                FitnessResult fitness = fitness(evaluation, outcome, changes, taskClass,
                        buildStatus, testStatus, snapshot, profile, parent, generation,
                        parentIds);
                String acceptance = evaluation.accepted() ? "ACCEPTED" : "REJECTED";
                Candidate evaluated = candidate.withIntelligence(
                        evaluation.verdict() + ": " + evaluation.findings(), genome,
                        toJsonString(parentIds), generation, experimentConfig, resourceJson,
                        fitness.json(), acceptance, lineage)
                        .withStateEvaluation(Candidate.EVALUATED,
                                evaluation.verdict() + ": " + evaluation.findings());
                if (candidates != null) {
                    candidates.updateDetails(evaluated);
                }
                eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_EVALUATED,
                        request.sessionId(), "{\"candidateId\":\"" + id
                                + "\",\"generation\":" + generation + ",\"verdict\":\""
                                + evaluation.verdict() + "\"}"));
                Attempt attempt = new Attempt(
                        candidates != null ? candidates.get(id).orElse(evaluated) : evaluated,
                        evaluation, changes.size(), snapshot, profile, fitness.score(),
                        evaluation.accepted());
                attempt.evaluationQuality = fitness.evaluationQuality();
                attempt.buildPass = fitness.buildPass();
                attempt.testPass = fitness.testPass();
                attempt.artifactCompleteness = fitness.artifactCompleteness();
                attempt.modelFailure = !outcome.success() && changes.isEmpty();
                attempt.createdOrder = creationOrder++;
                if (generation > 1 && parent != null) {
                    if (!fitness.improved()) {
                        attempt.noImprovement = true;
                        attempt.rejectionReason = "no measurable improvement over parent "
                                + parent.candidate.id() + " (improvements="
                                + fitness.improvements() + ")";
                        generationConverged = true;
                    } else {
                        generationImproved = true;
                    }
                }
                attempts.add(attempt);
                if (tracker != null && tracker.isExhausted()) {
                    stopAll = true;
                    break;
                }
            }
            if (stopAll) {
                break;
            }
            if (generation > 1) {
                if (!generationImproved) {
                    convergedStop = true;
                    convergenceReason = ExplorationBudgetTracker.STOP_NO_IMPROVEMENT;
                    if (tracker != null) {
                        tracker.stop(ExplorationBudgetTracker.STOP_NO_IMPROVEMENT);
                    }
                    break;
                }
            }
        }

        return finalizeSelection(candidates, request.sessionId(), round, taskClass, tracker,
                attempts, convergedStop, convergenceReason);
    }

    private boolean isCancelled(EvolutionRequest request, ExplorationBudgetTracker tracker) {
        return (request.cancelled() != null && request.cancelled().getAsBoolean())
                || (tracker != null && tracker.isCancelled());
    }

    private List<Attempt> parentPool(List<Attempt> attempts) {
        List<Attempt> pool = new ArrayList<>();
        for (Attempt attempt : attempts) {
            if (attempt.duplicate || attempt.budgetExhausted || attempt.interrupted
                    || attempt.noImprovement || attempt.candidate == null
                    || attempt.candidate.worktreeRoot() == null
                    || attempt.candidate.worktreeRoot().isBlank()) {
                continue;
            }
            if (attempt.accepted || attempt.changeCount > 0) {
                pool.add(attempt);
            }
        }
        return pool;
    }

    private Comparator<Attempt> bestFirst() {
        return Comparator
                .comparingInt((Attempt a) -> a.accepted ? 0 : 1)
                .thenComparing(Comparator.comparingDouble((Attempt a) -> a.score).reversed())
                .thenComparingInt(a -> a.changeCount)
                .thenComparingLong(a -> toolCallsOf(a.candidate))
                .thenComparingLong(a -> a.createdOrder);
    }

    private static boolean sameSnapshot(CandidateDiversityAnalyzer.Snapshot first,
                                        CandidateDiversityAnalyzer.Snapshot second) {
        if (first == null || second == null) {
            return false;
        }
        if (first.changedPaths().isEmpty() && second.changedPaths().isEmpty()) {
            return true;
        }
        return first.signature().equals(second.signature());
    }

    private String refinementApproach(Attempt parent, int generation) {
        String action = parent.evaluation == null ? "" : parent.evaluation.recommendedAction();
        String findings = parent.evaluation == null ? "" : parent.evaluation.findings();
        String target = action != null && !action.isBlank() ? action
                : findings != null && !findings.isBlank() ? findings
                : "the parent evaluation findings";
        return "Refine generation " + parent.candidate.generation() + " candidate ("
                + parent.candidate.approach() + ") to resolve: " + truncate(target, 240)
                + ". Preserve the parent's useful verified decisions and make a measurable, "
                + "verifiable improvement without violating mandatory constraints.";
    }

    private String alternateApproach(Attempt parent, int generation, int slot) {
        return "Explore a materially different architectural direction derived from "
                + "generation " + parent.candidate.generation() + " candidate ("
                + parent.candidate.approach() + ", variant " + (slot + 1) + "): keep the "
                + "inherited verified artifacts, but change at least one key decision "
                + "(component boundary, execution model, persistence or recovery strategy), "
                + "justify trade-offs and verify.";
    }

    private String combinationApproach(Attempt first, Attempt second) {
        return "Combine compatible useful elements from generation " + first.candidate.generation()
                + " candidate (" + first.candidate.approach() + ") and generation "
                + second.candidate.generation() + " candidate (" + second.candidate.approach()
                + "): inherit the primary parent workspace, consult the secondary parent "
                + "workspace, resolve conflicts explicitly and preserve mandatory constraints.";
    }

    private String buildCandidateTask(String task, String approach, int generation,
                                      String mutationType, Attempt parent,
                                      Attempt secondParent) {
        if (generation == 1 || parent == null) {
            return task + "\n\nCandidate approach (generation 1):\n" + approach
                    + "\n\nWork ONLY inside this isolated candidate workspace; preserve "
                    + "existing APIs/tests unless the approach requires otherwise, run "
                    + "verification, and report exact changes and evidence.";
        }
        StringBuilder out = new StringBuilder(task);
        out.append("\n\nEVOLUTIONARY DESCENDANT — generation ").append(generation)
                .append(" (").append(mutationType).append(")\n");
        out.append("Parent candidate: ").append(parent.candidate.id())
                .append(" (generation ").append(parent.candidate.generation()).append(")\n");
        out.append("Parent approach: ").append(parent.candidate.approach()).append('\n');
        if (parent.evaluation != null) {
            out.append("Parent independent evaluation: ").append(parent.evaluation.verdict())
                    .append(" — ").append(parent.evaluation.findings()).append('\n');
            out.append("Parent recommended action: ")
                    .append(parent.evaluation.recommendedAction()).append('\n');
        }
        if (secondParent != null && secondParent.evaluation != null) {
            out.append("Secondary parent candidate: ").append(secondParent.candidate.id())
                    .append(" (generation ").append(secondParent.candidate.generation())
                    .append("); approach: ").append(secondParent.candidate.approach())
                    .append("; evaluation: ").append(secondParent.evaluation.verdict())
                    .append(" — ").append(secondParent.evaluation.findings())
                    .append("; workspace: ").append(secondParent.candidate.worktreeRoot())
                    .append('\n');
        }
        out.append("Inherited work: this candidate starts from the parent's completed isolated "
                + "workspace, including its source and document artifacts. Preserve every useful "
                + "verified decision; do not restart from the original baseline.\n");
        out.append("Generation objective: ").append(approach).append('\n');
        out.append("Improve on the parent's evaluated weaknesses, make a concrete verifiable "
                + "change without violating mandatory constraints, verify it, and report exact "
                + "changes and evidence.\n");
        out.append("Work ONLY inside this isolated candidate workspace; never modify the "
                + "protected baseline.");
        return out.toString();
    }

    private String buildIsolationBrief(Candidate candidate, Attempt parent, Attempt second,
                                      int generation, String mutationType) {
        StringBuilder out = new StringBuilder();
        out.append("Generation: ").append(generation).append(" (").append(mutationType)
                .append(")");
        if (parent != null) {
            out.append("\nParent candidate: ").append(parent.candidate.id())
                    .append(" (generation ").append(parent.candidate.generation())
                    .append("); parent evaluation: ")
                    .append(parent.evaluation == null ? "NOT_AVAILABLE"
                            : parent.evaluation.verdict() + " — "
                                    + truncate(parent.evaluation.findings(), 240));
            if (second != null) {
                out.append("\nSecondary parent: ").append(second.candidate.id())
                        .append("; workspace: ").append(second.candidate.worktreeRoot());
            }
            out.append("\nInherited workspace from parent; preserve verified decisions and "
                    + "improve the evaluated weaknesses.");
        }
        return out.toString();
    }

    private String buildLineageJson(int generation, String id, String approach,
                                    String mutationType, List<String> parentIds,
                                    String taskClass, Attempt parent, Attempt second) {
        try {
            ArrayNode history = mapper.createArrayNode();
            if (parent != null) {
                JsonNode previous = mapper.readTree(parent.candidate.lineageHistoryJson());
                if (previous != null && previous.isArray()) {
                    for (JsonNode entry : previous) {
                        history.add(entry);
                    }
                }
            }
            ObjectNode entry = history.addObject();
            entry.put("generation", generation);
            entry.put("candidateId", id);
            entry.put("mutation", mutationType);
            entry.put("approach", approach);
            entry.put("taskClass", taskClass);
            entry.set("parentIds", mapper.valueToTree(parentIds));
            if (parent != null && parent.evaluation != null) {
                entry.put("parentCandidateId", parent.candidate.id());
                entry.put("parentGeneration", parent.candidate.generation());
                entry.put("parentEvaluationVerdict", parent.evaluation.verdict().name());
                entry.put("parentFindings", truncate(parent.evaluation.findings(), 300));
                entry.put("parentRecommendedAction",
                        truncate(parent.evaluation.recommendedAction(), 300));
                entry.put("parentFitnessScore", round(parent.score));
            }
            if (second != null && second.evaluation != null) {
                entry.put("secondaryParentCandidateId", second.candidate.id());
                entry.put("secondaryParentEvaluationVerdict",
                        second.evaluation.verdict().name());
                entry.put("secondaryParentFindings",
                        truncate(second.evaluation.findings(), 240));
            }
            return mapper.writeValueAsString(history);
        } catch (Exception e) {
            return "[{\"generation\":" + generation + ",\"candidateId\":\"" + escape(id)
                    + "\",\"mutation\":\"" + escape(mutationType) + "\",\"parentIds\":"
                    + toJsonString(parentIds) + "}]";
        }
    }

    private String buildGenomeJson(String approach, int generation, List<String> parentIds,
                                   String mutationType, String taskClass, Attempt parent,
                                   Attempt second) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("approach", approach);
            root.put("generation", generation);
            root.put("mutation", mutationType);
            root.put("taskClass", taskClass);
            root.set("parentIds", mapper.valueToTree(parentIds));
            root.put("intendedImprovement", generation == 1
                    ? "Selected bounded exploration approach"
                    : "Resolve parent evaluation findings with measurable improvement");
            if (parent != null) {
                ArrayNode inherited = root.putArray("inheritedDecisions");
                if (parent.evaluation != null) {
                    inherited.add("verdict=" + parent.evaluation.verdict() + "; findings="
                            + truncate(parent.evaluation.findings(), 240) + "; score="
                            + round(parent.score));
                }
                inherited.add("approach=" + parent.candidate.approach());
                if (second != null) {
                    inherited.add("secondaryApproach=" + second.candidate.approach());
                    if (second.evaluation != null) {
                        inherited.add("secondaryVerdict=" + second.evaluation.verdict());
                    }
                }
            }
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"approach\":\"" + escape(approach) + "\",\"generation\":" + generation
                    + ",\"taskClass\":\"" + escape(taskClass) + "\"}";
        }
    }

    private String buildExperimentConfig(EvolutionRequest request, int maxCandidates,
                                         int maxGenerations, int generation, int slot,
                                         List<String> parentIds, String mutationType) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("maxCandidates", maxCandidates);
            root.put("maxGenerations", maxGenerations);
            root.put("generation", generation);
            root.put("slot", slot + 1);
            root.put("evolutionPressure", request.evolutionPressure());
            root.put("mutationType", mutationType);
            root.set("parentIds", mapper.valueToTree(parentIds));
            root.put("taskClass", AdaptiveHarnessCoordinator.classifyTask(request.task()));
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"maxCandidates\":" + maxCandidates + ",\"maxGenerations\":"
                    + maxGenerations + ",\"generation\":" + generation + ",\"evolutionPressure\":"
                    + request.evolutionPressure() + "}";
        }
    }

    private String toJsonString(List<String> values) {
        try {
            return mapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> parseParentIds(String json) {
        List<String> ids = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return ids;
        }
        try {
            JsonNode node = mapper.readTree(json);
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item != null && item.isTextual()) {
                        ids.add(item.asText());
                    }
                }
            }
        } catch (Exception ignored) {
            // malformed lineage metadata is treated as no parent ids
        }
        return ids;
    }

    private List<CandidateOutcome> finalizeSelection(CandidateService candidates,
                                                     String sessionId, int round,
                                                     String taskClass,
                                                     ExplorationBudgetTracker tracker,
                                                     List<Attempt> attempts,
                                                     boolean convergedStop,
                                                     String convergenceReason) {
        List<Attempt> eligible = new ArrayList<>();
        for (Attempt attempt : attempts) {
            if (attempt.accepted && !attempt.duplicate && !attempt.noImprovement
                    && !attempt.budgetExhausted && !attempt.interrupted) {
                eligible.add(attempt);
            }
        }
        Attempt winner = null;
        if (!eligible.isEmpty()) {
            eligible.sort(bestFirst());
            winner = eligible.get(0);
        }
        Set<String> usedParentIds = new HashSet<>();
        for (Attempt attempt : attempts) {
            usedParentIds.addAll(parseParentIds(
                    attempt.candidate.parentCandidateIdsJson()));
        }
        int acceptedCount = eligible.size();
        String winnerRationale = winner == null
                ? "no candidate passed mandatory hard gates"
                : "selected candidate " + winner.candidate.id() + " (fitness="
                        + String.format(Locale.ROOT, "%.3f", winner.score)
                        + ", generation=" + winner.candidate.generation()
                        + ", changedFiles=" + changedFilesOf(winner.candidate)
                        + ", toolCalls=" + toolCallsOf(winner.candidate) + ")";
        for (Attempt attempt : attempts) {
            Candidate candidate = candidates != null
                    ? candidates.get(attempt.candidate.id()).orElse(attempt.candidate)
                    : attempt.candidate;
            boolean isWinner = winner != null
                    && winner.candidate.id().equals(candidate.id());
            boolean isParent = usedParentIds.contains(candidate.id());
            boolean duplicate = attempt.duplicate
                    || "REJECTED_DUPLICATE".equals(candidate.acceptanceStatus())
                    || (candidate.evaluation() != null
                        && candidate.evaluation().startsWith("REJECTED_DUPLICATE"));
            boolean budgetExhausted = attempt.budgetExhausted
                    || Candidate.BUDGET_EXHAUSTED.equals(candidate.state())
                    || "BUDGET_EXHAUSTED".equals(candidate.acceptanceStatus())
                    || (candidate.evaluation() != null
                        && candidate.evaluation().startsWith("BUDGET_EXHAUSTED"));
            boolean interrupted = attempt.interrupted
                    || Candidate.INTERRUPTED.equals(candidate.state());
            boolean accepted = attempt.accepted && !attempt.noImprovement && !duplicate
                    && !budgetExhausted && !interrupted;
            if (isWinner) {
                String evaluation = candidate.evaluation() + " [selection: "
                        + winnerRationale + "]";
                Candidate selected = candidate.withIntelligence(evaluation,
                        candidate.genomeJson(), candidate.parentCandidateIdsJson(),
                        candidate.generation(),
                        selectionExperimentConfig(candidate, "SELECTED", winnerRationale),
                        candidate.resourceConsumptionJson(),
                        selectionFitness(candidate, "SELECTED", winnerRationale),
                        candidate.acceptanceStatus(), candidate.lineageHistoryJson())
                        .withStateEvaluation(Candidate.SELECTED, evaluation);
                if (candidates != null) {
                    candidates.updateDetails(selected);
                }
                eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_SELECTED,
                        sessionId, "{\"candidateId\":\"" + candidate.id() + "\",\"round\":"
                                + round + ",\"generation\":" + candidate.generation()
                                + ",\"rationale\":\"" + escape(winnerRationale) + "\"}"));
                if (experienceMemory != null) {
                    experienceMemory.recordSuccess(candidate.approach(), evaluation,
                            "selected in round " + round, sessionId,
                            candidateWorkspaceId(candidate), taskClass,
                            "candidate selected by evidence-based fitness: "
                                    + winnerRationale);
                }
            } else {
                boolean preserveSurvivor = accepted && isParent;
                if (!preserveSurvivor && accepted && acceptedCount > 1
                        && attempts.size() > 2 && !isParent) {
                    preserveSurvivor = true;
                }
                boolean noImprovement = attempt.noImprovement;
                String state;
                if (duplicate) {
                    state = Candidate.REJECTED;
                } else if (budgetExhausted) {
                    state = Candidate.BUDGET_EXHAUSTED;
                } else if (interrupted) {
                    state = Candidate.INTERRUPTED;
                } else if (noImprovement) {
                    state = Candidate.REJECTED;
                } else if (preserveSurvivor) {
                    state = Candidate.SURVIVOR;
                } else {
                    state = Candidate.REJECTED;
                }
                String reason;
                if (duplicate) {
                    reason = "duplicate/equivalent to an earlier candidate";
                } else if (budgetExhausted) {
                    reason = "exploration budget exhausted before independent verification";
                } else if (interrupted) {
                    reason = "interrupted during exploration";
                } else if (noImprovement) {
                    reason = attempt.rejectionReason == null
                            || attempt.rejectionReason.isBlank()
                            ? "no measurable improvement over parent"
                            : attempt.rejectionReason;
                } else if (!accepted) {
                    reason = attempt.evaluation == null
                            ? "failed mandatory hard gates or no verified evidence"
                            : "evaluation " + attempt.evaluation.verdict() + ": "
                                    + truncate(attempt.evaluation.findings(), 240);
                } else if (preserveSurvivor) {
                    reason = "retained as verified ancestor/survivor; lower rank than "
                            + winnerRationale;
                } else {
                    reason = "lower selection rank than " + winnerRationale;
                }
                String evaluation = candidate.evaluation() == null ? reason
                        : candidate.evaluation() + " [selection: "
                                + (duplicate ? "rejected - " + reason
                                        : state.toLowerCase(Locale.ROOT) + " - " + reason)
                                + "]";
                Candidate updated = candidate.withIntelligence(evaluation,
                        candidate.genomeJson(), candidate.parentCandidateIdsJson(),
                        candidate.generation(),
                        selectionExperimentConfig(candidate, state, reason),
                        candidate.resourceConsumptionJson(),
                        selectionFitness(candidate, state, reason),
                        candidate.acceptanceStatus(), candidate.lineageHistoryJson())
                        .withStateEvaluation(state, evaluation);
                if (candidates != null) {
                    candidates.updateDetails(updated);
                }
                if (experienceMemory != null) {
                    if (preserveSurvivor || (accepted && !duplicate && !noImprovement)) {
                        experienceMemory.recordSuccess(candidate.approach(), evaluation,
                                "verified survivor in round " + round, sessionId,
                                candidateWorkspaceId(candidate), taskClass,
                                "retained verified ancestor/survivor for reuse");
                    } else {
                        experienceMemory.recordFailure(candidate.approach(), evaluation,
                                "rejected in round " + round + ": " + reason, sessionId,
                                candidateWorkspaceId(candidate), taskClass);
                    }
                }
            }
        }
        if (tracker != null) {
            if (tracker.stopReason() == null || tracker.stopReason().isBlank()) {
                if (winner != null) {
                    tracker.stop(convergedStop && convergenceReason != null
                            && !convergenceReason.isBlank()
                            ? convergenceReason : "SELECTED_CANDIDATE");
                } else {
                    List<Attempt> evaluated = attempts.stream()
                            .filter(a -> !a.duplicate && !a.budgetExhausted
                                    && !a.interrupted)
                            .toList();
                    boolean allModelFailure = !evaluated.isEmpty()
                            && evaluated.stream().allMatch(a -> a.modelFailure);
                    boolean allEvaluationFailure = !evaluated.isEmpty() && evaluated.stream()
                            .allMatch(a -> a.evaluation != null
                                    && a.evaluation.verdict()
                                    == EvaluationEngine.Verdict.INCONCLUSIVE);
                    if (allModelFailure) {
                        tracker.stop(ExplorationBudgetTracker.STOP_MODEL_FAILURE);
                    } else if (allEvaluationFailure) {
                        tracker.stop(ExplorationBudgetTracker.STOP_EVALUATION_FAILURE);
                    } else {
                        tracker.stop("NO_VERIFIED_CANDIDATE");
                    }
                }
            }
        }
        List<CandidateOutcome> refreshed = new ArrayList<>(attempts.size());
        for (Attempt attempt : attempts) {
            Candidate latest = candidates != null
                    ? candidates.get(attempt.candidate.id()).orElse(attempt.candidate)
                    : attempt.candidate;
            refreshed.add(new CandidateOutcome(latest, attempt.evaluation,
                    attempt.changeCount));
        }
        return List.copyOf(refreshed);
    }

    private List<ChangeSet> safeChanges(ChangeManager manager, Workspace workspace,
                                        String sessionId, String runId) {
        try {
            return manager.collectChanges(workspace, sessionId, runId);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private String resourceJson(long elapsedMs, ToolCallingAgentLoop.Outcome outcome,
                                ExplorationBudgetTracker tracker,
                                long requestsBefore, long promptBefore,
                                long completionBefore, long reasoningBefore) {
        long requests = tracker == null ? 0
                : Math.max(0, tracker.usedModelRequests() - requestsBefore);
        long prompt = tracker == null ? 0
                : Math.max(0, tracker.usedPromptTokens() - promptBefore);
        long completion = tracker == null ? 0
                : Math.max(0, tracker.usedCompletionTokens() - completionBefore);
        long reasoning = tracker == null ? 0
                : Math.max(0, tracker.usedReasoningTokens() - reasoningBefore);
        return String.format(Locale.ROOT,
                "{\"elapsedSeconds\":%.3f,\"toolCalls\":%d,\"iterations\":%d,"
                        + "\"modelRequests\":%d,\"promptTokens\":%d,"
                        + "\"completionTokens\":%d,\"reasoningTokens\":%d,"
                        + "\"totalTokens\":%d}",
                elapsedMs / 1000.0, outcome.toolCalls(), outcome.iterations(),
                requests, prompt, completion, reasoning, prompt + completion);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.length() <= max ? compact : compact.substring(0, max) + "…";
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private boolean isSelectableCandidate(Candidate candidate) {
        if (candidate == null || candidate.evaluation() == null) {
            return false;
        }
        if ("REJECTED_DUPLICATE".equals(candidate.acceptanceStatus())
                || candidate.evaluation().startsWith("REJECTED_DUPLICATE")
                || candidate.evaluation().startsWith("BUDGET_EXHAUSTED")) {
            return false;
        }
        return candidate.evaluation().startsWith("PASS:")
                || candidate.evaluation().startsWith("PASS_WITH_LIMITATIONS:");
    }

    private int changedFilesOf(Candidate candidate) {
        try {
            return new ObjectMapper().readTree(candidate.fitnessJson() == null
                    ? "{}" : candidate.fitnessJson()).path("changedFiles").asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }

    private int toolCallsOf(Candidate candidate) {
        try {
            return new ObjectMapper().readTree(candidate.fitnessJson() == null
                    ? "{}" : candidate.fitnessJson()).path("toolCalls").asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }

    private String selectionExperimentConfig(Candidate candidate, String decision,
                                             String rationale) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode node =
                    (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                            candidate.experimentConfigJson() == null
                                    ? "{}" : candidate.experimentConfigJson());
            node.put("selectionDecision", decision);
            node.put("selectionRationale", rationale);
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return candidate.experimentConfigJson() == null ? "{}"
                    : candidate.experimentConfigJson();
        }
    }

    private String selectionFitness(Candidate candidate, String decision, String rationale) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode node =
                    (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                            candidate.fitnessJson() == null
                                    ? "{}" : candidate.fitnessJson());
            node.put("selectionDecision", decision);
            node.put("selectionRationale", rationale);
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return candidate.fitnessJson() == null ? "{}" : candidate.fitnessJson();
        }
    }

    /**
     * Reconciles a round whose exploratory execution failed before selection/integration.
     * Non-integrated candidates are marked BUDGET_EXHAUSTED with the explicit failure reason
     * so candidate and budget state cannot contradict each other.
     */
    public void reconcileFailedRound(String sessionId, String reason) {
        CandidateService candidates = candidateSupplier.get();
        if (candidates == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        int round = candidates.latestRound(sessionId);
        if (round <= 0) {
            return;
        }
        String safeReason = reason == null || reason.isBlank() ? "exploration failed" : reason;
        for (Candidate candidate : candidates.listByRound(sessionId, round)) {
            if (Candidate.INTEGRATED.equals(candidate.state())) {
                continue;
            }
            String evaluation = (candidate.evaluation() == null ? "" : candidate.evaluation())
                    + " [exploration-aborted: " + safeReason + "]";
            candidates.updateDetails(candidate.withStateEvaluation(Candidate.BUDGET_EXHAUSTED,
                    evaluation));
        }
    }

    private String candidateWorkspaceId(Candidate candidate) {
        try {
            if (candidate.worktreeRoot() == null || candidate.worktreeRoot().isBlank()) {
                return "";
            }
            return "candidate:" + candidate.id();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private double scoreOf(Candidate candidate) {
        try {
            com.fasterxml.jackson.databind.JsonNode fitness =
                    new ObjectMapper().readTree(candidate.fitnessJson() == null
                            ? "{}" : candidate.fitnessJson());
            double score = fitness.path("score").asDouble(Double.NaN);
            if (!Double.isNaN(score)) {
                return score;
            }
        } catch (Exception ignored) {
            // fall through to evaluation based score
        }
        return candidate.evaluation() != null && (candidate.evaluation().startsWith("PASS:")
                || candidate.evaluation().startsWith("PASS_WITH_LIMITATIONS:")) ? 0.5 : 0.0;
    }

    private EvaluationEngine.Evaluation evaluateCandidate(EvolutionRequest request,
                                                          Candidate candidate,
                                                          Workspace candidateWorkspace,
                                                          AgentRun run,
                                                          ToolCallingAgentLoop.Outcome outcome,
                                                          List<ChangeSet> changes,
                                                          String taskClass,
                                                          ExplorationBudgetTracker tracker,
                                                          CandidateDiversityAnalyzer.Snapshot snapshot) {
        runVerificationTools(request, candidate, candidateWorkspace, run, changes);
        String buildStatus = statusFor(request.sessionId(), run.id(),
                BuildResult.KIND_BUILD);
        String testStatus = statusFor(request.sessionId(), run.id(),
                BuildResult.KIND_TEST);
        List<String> changedFiles = new ArrayList<>();
        for (ChangeSet changeSet : changes) {
            for (var file : changeSet.files()) {
                changedFiles.add(file.path());
            }
        }
        String buildTestSummary = "build=" + buildStatus + "; test=" + testStatus
                + (changes.isEmpty() ? "; no source changes recorded" : "");
        EvaluationEngine.Evidence evidence = new EvaluationEngine.Evidence(
                request.task(), outcome.summary(), buildChangeSummary(changes),
                buildTestSummary, candidate.id(), candidateWorkspace.id(), buildStatus,
                testStatus, "NOT_PROVIDED", List.of(), changedFiles, List.of(), List.of(),
                List.of("candidate:" + candidate.id(), "run:" + run.id()));
        if (tracker != null) {
            tracker.beginModelAttempt();
        }
        return evaluator.evaluateWith(evidence,
                new ModelSelection(request.providerId(), request.modelId()),
                tracker == null ? null : response -> tracker.recordModelUsage(
                        response.promptTokens(), response.completionTokens(),
                        response.reasoningTokens()));
    }

    private void runVerificationTools(EvolutionRequest request, Candidate candidate,
                                      Workspace candidateWorkspace, AgentRun run,
                                      List<ChangeSet> changes) {
        ToolEngine engine = toolEngineSupplier.get();
        if (engine == null || changes.isEmpty() || candidateWorkspace.repositories().isEmpty()) {
            return;
        }
        String repoName = candidateWorkspace.repositories().get(0).name();
        try {
            ToolContext context = new ToolContext(session(request.sessionId()),
                    candidateWorkspace, Path.of(candidateWorkspace.rootPath()),
                    repositoryOperations, null, () -> false, message -> { }, null,
                    run.id(), false, 0, true);
            try {
                engine.execute(context, "run_build", Map.of("repository", repoName));
            } catch (RuntimeException ignored) {
                // build tool unavailable/failed is surfaced via evidence status, not fabricated
            }
            try {
                engine.execute(context, "run_tests", Map.of("repository", repoName));
            } catch (RuntimeException ignored) {
                // test tool unavailable/failed is surfaced via evidence status
            }
        } catch (RuntimeException ignored) {
            // best-effort evidence collection; evaluator evidence records NOT_PROVIDED
        }
    }

    private String statusFor(String sessionId, String runId, String kind) {
        BuildResultService service = buildResultServiceSupplier.get();
        if (service == null) {
            return "NOT_PROVIDED";
        }
        try {
            BuildResult latest = null;
            for (BuildResult result : service.listBySession(sessionId)) {
                if (kind.equals(result.kind()) && runId.equals(result.agentRunId())) {
                    if (latest == null || result.completedAt() != null
                            && (latest.completedAt() == null
                            || result.completedAt().isAfter(latest.completedAt()))) {
                        latest = result;
                    }
                }
            }
            if (latest == null) {
                return "NOT_PROVIDED";
            }
            return latest.succeeded() ? "SUCCESS" : "FAILED";
        } catch (RuntimeException e) {
            return "NOT_PROVIDED";
        }
    }

    /**
     * Evidence-based candidate fitness. Mandatory hard gates (evaluation acceptance,
     * build/test) dominate the score; among valid candidates quality is measured by
     * evaluation verdict quality, build/test evidence, artifact completeness/dimension
     * coverage and a complexity penalty for excessive change scope. Parent-relative
     * improvement is computed over the same dimensions so generation progression is
     * explicit and persisted.
     */
    private FitnessResult fitness(EvaluationEngine.Evaluation evaluation,
                                  ToolCallingAgentLoop.Outcome outcome,
                                  List<ChangeSet> changes, String taskClass,
                                  String buildStatus, String testStatus,
                                  CandidateDiversityAnalyzer.Snapshot snapshot,
                                  ArchitecturalProfileAnalyzer.Profile profile,
                                  Attempt parent, int generation,
                                  List<String> parentIds) {
        double correctness = evaluation.accepted() ? 1.0 : 0.0;
        double evaluationQuality = switch (evaluation.verdict()) {
            case PASS -> 1.0;
            case PASS_WITH_LIMITATIONS -> 0.85;
            case NEEDS_REWORK -> 0.35;
            case INCONCLUSIVE -> 0.15;
            case FAIL, BLOCKED -> 0.0;
        };
        double buildPass = "SUCCESS".equals(buildStatus) ? 1.0
                : "FAILED".equals(buildStatus) ? 0.0 : 0.5;
        double testPass = "SUCCESS".equals(testStatus) ? 1.0
                : "FAILED".equals(testStatus) ? 0.0 : 0.5;
        double artifactCompleteness = architecturalCompleteness(profile);
        int changedFiles = changedFileCount(changes, snapshot);
        double changeScopePenalty = Math.min(1.0, changedFiles / 20.0);
        double volumePenalty = snapshot == null ? 0.0
                : Math.min(1.0, Math.max(0, snapshot.tokenCount() - 6000) / 20000.0);
        double complexityPenalty = Math.min(1.0,
                0.6 * changeScopePenalty + 0.4 * volumePenalty);
        double score = 0.40 * evaluationQuality + 0.12 * buildPass + 0.12 * testPass
                + 0.10 * artifactCompleteness + 0.06 * (outcome.success() ? 1.0 : 0.0)
                + 0.20 * (1.0 - complexityPenalty);

        boolean hardGateViolated = "FAILED".equals(buildStatus)
                || "FAILED".equals(testStatus)
                || evaluation.verdict() == EvaluationEngine.Verdict.FAIL
                || evaluation.verdict() == EvaluationEngine.Verdict.BLOCKED;
        boolean improved = false;
        List<String> improvedDimensions = new ArrayList<>();
        double parentScore = parent == null ? 0.0 : parent.score;
        double scoreDelta = parent == null ? 0.0 : score - parentScore;
        if (parent != null) {
            if (evaluationQuality > parent.evaluationQuality + 1e-9) {
                improvedDimensions.add("evaluationQuality");
            }
            if (buildPass > parent.buildPass + 1e-9) {
                improvedDimensions.add("buildPass");
            }
            if (testPass > parent.testPass + 1e-9) {
                improvedDimensions.add("testPass");
            }
            if (artifactCompleteness > parent.artifactCompleteness + 0.02) {
                improvedDimensions.add("artifactCompleteness");
            }
            if (!improvedDimensions.isEmpty()) {
                improvedDimensions.add("score");
            }
            if (!hardGateViolated && !improvedDimensions.isEmpty()) {
                improved = true;
            }
        }
        String improvements = String.join(",", improvedDimensions);

        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("taskClass", taskClass);
            root.put("generation", generation);
            root.set("parentIds", mapper.valueToTree(parentIds == null
                    ? List.of() : parentIds));
            if (snapshot != null) {
                root.put("semanticSignature", snapshot.signature());
                root.set("changedPaths", mapper.valueToTree(snapshot.changedPaths()));
                root.put("semanticTokenCount", snapshot.tokenCount());
            }
            root.put("correctness", correctness);
            root.put("buildStatus", buildStatus);
            root.put("testStatus", testStatus);
            root.put("buildPass", buildPass);
            root.put("testPass", testPass);
            root.put("evaluationQuality", round(evaluationQuality));
            root.put("artifactCompleteness", round(artifactCompleteness));
            root.put("hardGatesPassed", evaluation.accepted());
            root.put("evaluationVerdict", evaluation.verdict().name());
            root.put("changedFiles", changedFiles);
            root.put("toolCalls", outcome.toolCalls());
            root.put("iterations", outcome.iterations());
            root.put("complexityPenalty", round(complexityPenalty));
            root.put("documentationVolumeTokens",
                    snapshot == null ? 0 : snapshot.tokenCount());
            root.put("score", round(score));
            root.set("architectureProfile", mapper.valueToTree(
                    ArchitecturalProfileAnalyzer.summary(profile,
                            parent == null ? null : parent.profile, snapshot)));
            ObjectNode improvement = root.putObject("improvement");
            improvement.put("improved", improved);
            improvement.put("scoreDelta", round(scoreDelta));
            improvement.set("dimensions", mapper.valueToTree(improvedDimensions));
            improvement.put("hardGateViolated", hardGateViolated);
            if (parent != null) {
                improvement.put("parentCandidateId", parent.candidate.id());
                improvement.put("parentGeneration", parent.candidate.generation());
                improvement.put("parentScore", round(parent.score));
            }
            ObjectNode metrics = mapper.createObjectNode();
            metrics.put("correctness", correctness);
            metrics.put("evaluationQuality", round(evaluationQuality));
            metrics.put("buildPass", buildPass);
            metrics.put("testPass", testPass);
            metrics.put("artifactCompleteness", round(artifactCompleteness));
            metrics.put("hardGatesPassed", evaluation.accepted() ? 1.0 : 0.0);
            metrics.put("complexity", round(complexityPenalty));
            metrics.put("resourceCost", 0.0);
            root.set("metrics", metrics);
            root.put("evidence", "evaluation=" + evaluation.verdict()
                    + "; build=" + buildStatus + "; test=" + testStatus
                    + "; changes=" + changes.size() + "; tools=" + outcome.toolCalls()
                    + (parent == null ? "" : "; improved=" + improved
                            + "; improvements=" + improvements));
            return new FitnessResult(mapper.writeValueAsString(root), score,
                    evaluationQuality, buildPass, testPass, artifactCompleteness,
                    improved, improvements);
        } catch (Exception e) {
            return new FitnessResult("{\"score\":" + score + ",\"correctness\":"
                    + correctness + "}", score, evaluationQuality, buildPass, testPass,
                    artifactCompleteness, improved, improvements);
        }
    }

    private static int changedFileCount(List<ChangeSet> changes,
                                        CandidateDiversityAnalyzer.Snapshot snapshot) {
        if (snapshot != null && !snapshot.changedPaths().isEmpty()) {
            return snapshot.changedPaths().size();
        }
        int files = 0;
        if (changes != null) {
            for (ChangeSet changeSet : changes) {
                if (changeSet != null && changeSet.files() != null) {
                    files += changeSet.files().size();
                }
            }
        }
        return files;
    }

    private static double architecturalCompleteness(
            ArchitecturalProfileAnalyzer.Profile profile) {
        if (profile == null) {
            return 0.0;
        }
        List<String> dimensions = List.of("components", "responsibilities",
                "dependencies", "interfaces", "stateOwnership", "executionModel",
                "persistence", "failureHandling", "extensionPoints", "security",
                "decisions", "tradeoffs");
        int present = 0;
        for (String dimension : dimensions) {
            if (!profile.terms(dimension).isEmpty()) {
                present++;
            }
        }
        return (double) present / dimensions.size();
    }

    private String budgetExhaustedFitness(String taskClass, String reason, int changedFiles,
                                          int generation, List<String> parentIds) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("taskClass", taskClass);
            root.put("hardGatesPassed", false);
            root.put("score", 0.0);
            root.put("budgetExhausted", true);
            root.put("stopReason", reason == null ? "" : reason);
            root.put("changedFiles", changedFiles);
            root.put("generation", generation);
            root.set("parentIds", mapper.valueToTree(parentIds == null
                    ? List.of() : parentIds));
            root.put("evidence", "exploration budget exhausted before independent evaluation: "
                    + reason);
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"score\":0.0,\"hardGatesPassed\":false}";
        }
    }

    private String duplicateFitness(String taskClass, String duplicateOf,
                                    double similarity,
                                    CandidateDiversityAnalyzer.Snapshot snapshot,
                                    ArchitecturalProfileAnalyzer.Profile profile,
                                    int changedFiles, int generation,
                                    List<String> parentIds) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("taskClass", taskClass);
            root.put("hardGatesPassed", false);
            root.put("score", 0.0);
            root.put("duplicateOf", duplicateOf == null ? "" : duplicateOf);
            root.put("semanticSimilarity", similarity);
            root.put("changedFiles", changedFiles);
            root.put("generation", generation);
            root.set("parentIds", mapper.valueToTree(parentIds == null
                    ? List.of() : parentIds));
            if (snapshot != null) {
                root.put("semanticSignature", snapshot.signature());
                root.set("changedPaths", mapper.valueToTree(snapshot.changedPaths()));
            }
            root.set("architectureProfile", mapper.valueToTree(
                    ArchitecturalProfileAnalyzer.summary(profile, null, snapshot)));
            root.put("evidence", "duplicate/equivalent candidate rejected before independent "
                    + "evaluation; similarity=" + similarity);
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"score\":0.0,\"hardGatesPassed\":false}";
        }
    }

    private String noImprovementFitness(String taskClass, Attempt parent,
                                        CandidateDiversityAnalyzer.Snapshot snapshot,
                                        ArchitecturalProfileAnalyzer.Profile profile,
                                        int generation, List<String> parentIds) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("taskClass", taskClass);
            root.put("hardGatesPassed", false);
            root.put("score", 0.0);
            root.put("noImprovement", true);
            root.put("generation", generation);
            root.set("parentIds", mapper.valueToTree(parentIds == null
                    ? List.of() : parentIds));
            if (parent != null) {
                root.put("parentCandidateId", parent.candidate.id());
                root.put("parentGeneration", parent.candidate.generation());
                root.put("parentScore", round(parent.score));
            }
            if (snapshot != null) {
                root.put("semanticSignature", snapshot.signature());
                root.set("changedPaths", mapper.valueToTree(snapshot.changedPaths()));
            }
            root.set("architectureProfile", mapper.valueToTree(
                    ArchitecturalProfileAnalyzer.summary(profile,
                            parent == null ? null : parent.profile, snapshot)));
            ObjectNode improvement = root.putObject("improvement");
            improvement.put("improved", false);
            improvement.put("scoreDelta", 0.0);
            improvement.put("dimensions", mapper.createArrayNode());
            root.put("evidence", "descendant produced no measurable improvement over parent "
                    + (parent == null ? "" : parent.candidate.id()));
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"score\":0.0,\"hardGatesPassed\":false,\"noImprovement\":true}";
        }
    }

    /** Result of integrating a selected winner into the baseline. */
    public record IntegrationResult(Candidate candidate, boolean integrated,
                                    String reason) {
    }

    /**
     * Controlled integration of the selected winner into the original project: verifies the
     * baseline has not changed since the candidate branched, copies only the winner's changed
     * files into the baseline, and marks the candidate INTEGRATED only on success. On a
     * baseline change the integration is refused (never silently overwriting newer changes).
     */
    public IntegrationResult integrateWinner(String sessionId, int round, Path baselineRepoDir) {
        CandidateService candidates = candidateSupplier.get();
        if (candidates == null) {
            return new IntegrationResult(null, false, "candidate store unavailable");
        }
        Candidate winner = candidates.listByRound(sessionId, round).stream()
                .filter(c -> Candidate.SELECTED.equals(c.state())
                        || Candidate.INTEGRATED.equals(c.state()))
                .findFirst().orElse(null);
        if (winner == null) {
            return new IntegrationResult(null, false, "no selected candidate in round " + round);
        }
        // Idempotent: a repeat integration request for an already-integrated candidate
        // succeeds without re-applying changes.
        if (Candidate.INTEGRATED.equals(winner.state())) {
            return new IntegrationResult(winner, true, "already integrated");
        }
        String currentHead = git.headCommit(baselineRepoDir);
        if (winner.baselineRef() != null && !winner.baselineRef().equals(currentHead)) {
            return fail(winner, sessionId, round,
                    "baseline changed since candidate branched (ref " + winner.baselineRef()
                            + " vs " + currentHead + ")");
        }

        List<eu.kalafatic.evocode.repositories.git.GitEngine.Change> changes =
                git.changes(Path.of(winner.worktreeRoot()));
        // Recoverable transaction: snapshot every affected baseline file before applying.
        Map<Path, byte[]> backups = backup(baselineRepoDir, changes);
        try {
            applyChanges(baselineRepoDir, Path.of(winner.worktreeRoot()), changes);
        } catch (java.io.IOException e) {
            restore(backups);
            return fail(winner, sessionId, round, "integration failed: " + e.getMessage());
        }

        // Independent structural verification: the winner's changes must be present in the
        // integrated baseline with the exact candidate content (added/modified equal,
        // deleted absent). Unrelated uncommitted baseline changes are preserved and ignored.
        if (!verifyApplied(baselineRepoDir, Path.of(winner.worktreeRoot()), changes)) {
            restore(backups);
            return fail(winner, sessionId, round,
                    "post-integration verification failed: integrated content does not match "
                            + "candidate content");
        }

        candidates.update(winner.id(), Candidate.INTEGRATED,
                (winner.evaluation() == null ? "" : winner.evaluation()) + " [integrated]");
        eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_INTEGRATED, sessionId,
                "{\"candidateId\":\"" + winner.id() + "\",\"round\":" + round + "}"));
        return new IntegrationResult(winner, true, "integrated");
    }

    private IntegrationResult fail(Candidate winner, String sessionId, int round,
                                   String reason) {
        eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_INTEGRATION_FAILED,
                sessionId, "{\"candidateId\":\""
                        + (winner != null ? winner.id() : "") + "\",\"round\":" + round
                        + ",\"reason\":\"" + escape(reason) + "\"}"));
        return new IntegrationResult(winner, false, reason);
    }

    private Map<Path, byte[]> backup(Path baseline, List<eu.kalafatic.evocode.repositories.git.GitEngine.Change> changes) {
        Map<Path, byte[]> backups = new HashMap<>();
        for (eu.kalafatic.evocode.repositories.git.GitEngine.Change change : changes) {
            collectBackup(backups, baseline, change.path());
            if (change.oldPath() != null) {
                collectBackup(backups, baseline, change.oldPath());
            }
        }
        return backups;
    }

    private static void collectBackup(Map<Path, byte[]> backups, Path baseline, String rel) {
        Path file = baseline.resolve(rel);
        try {
            backups.put(file, java.nio.file.Files.exists(file)
                    ? java.nio.file.Files.readAllBytes(file) : null);
        } catch (java.io.IOException e) {
            backups.put(file, null);
        }
    }

    private void applyChanges(Path baseline, Path worktree,
                              List<eu.kalafatic.evocode.repositories.git.GitEngine.Change> changes)
            throws java.io.IOException {
        for (eu.kalafatic.evocode.repositories.git.GitEngine.Change change : changes) {
            if ("DELETED".equals(change.status()) || "MISSING".equals(change.status())) {
                java.nio.file.Files.deleteIfExists(baseline.resolve(change.path()));
                continue;
            }
            if (change.oldPath() != null) {
                // Rename: remove the old path, then copy the new path.
                java.nio.file.Files.deleteIfExists(baseline.resolve(change.oldPath()));
            }
            Path source = worktree.resolve(change.path());
            if (java.nio.file.Files.exists(source)) {
                Path target = baseline.resolve(change.path());
                java.nio.file.Files.createDirectories(target.getParent());
                java.nio.file.Files.copy(source, target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static boolean verifyApplied(Path baseline, Path worktree,
                                         List<eu.kalafatic.evocode.repositories.git.GitEngine.Change> changes) {
        for (eu.kalafatic.evocode.repositories.git.GitEngine.Change change : changes) {
            Path target = baseline.resolve(change.path());
            if ("DELETED".equals(change.status()) || "MISSING".equals(change.status())) {
                if (java.nio.file.Files.exists(target)) {
                    return false;
                }
                continue;
            }
            Path source = worktree.resolve(change.path());
            if (!java.nio.file.Files.exists(target) || !java.nio.file.Files.exists(source)) {
                return false;
            }
            try {
                if (!java.util.Arrays.equals(java.nio.file.Files.readAllBytes(source),
                        java.nio.file.Files.readAllBytes(target))) {
                    return false;
                }
            } catch (java.io.IOException e) {
                return false;
            }
        }
        return true;
    }

    private static void restore(Map<Path, byte[]> backups) {
        for (Map.Entry<Path, byte[]> entry : backups.entrySet()) {
            try {
                if (entry.getValue() == null) {
                    java.nio.file.Files.deleteIfExists(entry.getKey());
                } else {
                    java.nio.file.Files.createDirectories(entry.getKey().getParent());
                    java.nio.file.Files.write(entry.getKey(), entry.getValue());
                }
            } catch (java.io.IOException ignored) {
                // best-effort rollback
            }
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Applies an accepted REPLAN intervention by marking affected candidates for
     * re-evolution. A candidate-specific intervention re-plans only that candidate; a
     * task-wide intervention re-plans all currently selected/integrated candidates.
     * Unrelated candidates are preserved.
     */
    public List<String> applyIntervention(Intervention intervention) {
        CandidateService candidates = candidateSupplier.get();
        if (candidates == null || intervention == null) {
            return List.of();
        }
        if (!Intervention.ACCEPTED.equals(intervention.status())
                || !"REPLAN".equals(intervention.decision())) {
            return List.of();
        }
        List<String> affected = new ArrayList<>();
        String target = intervention.targetCandidateId();
        if (target != null && !target.isBlank()) {
            candidates.update(target, Candidate.PROPOSED,
                    "replanned after intervention " + intervention.id());
            affected.add(target);
        } else {
            for (Candidate c : candidates.listBySession(intervention.sessionId())) {
                if (Candidate.SELECTED.equals(c.state())
                        || Candidate.INTEGRATED.equals(c.state())) {
                    candidates.update(c.id(), Candidate.PROPOSED,
                            "replanned after intervention " + intervention.id());
                    affected.add(c.id());
                }
            }
        }
        return affected;
    }

    private Workspace buildWorkspace(String candidateId, Path dir) {
        WorkspaceService workspaces = workspaceSupplier.get();
        Workspace workspace = workspaces.createWorkspace("candidate-" + candidateId,
                WorkspaceMode.LOCAL, dir.toString());
        return workspaces.addRepository(workspace.id(), new RepositoryRef(
                UUID.randomUUID().toString(), "project", dir.toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
    }

    private Session session(String sessionId) {
        return sessionSupplier.get().getSession(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session disappeared: " + sessionId));
    }

    private Map<String, Object> services(String agentRunId, String sessionId) {
        return services(agentRunId, sessionId, "", "", null, "");
    }

    private Map<String, Object> services(String agentRunId, String sessionId,
                                         String candidateId, String approach,
                                         ExplorationBudgetTracker tracker) {
        return services(agentRunId, sessionId, candidateId, approach, tracker, "");
    }

    private Map<String, Object> services(String agentRunId, String sessionId,
                                         String candidateId, String approach,
                                         ExplorationBudgetTracker tracker,
                                         String lineageBrief) {
        Map<String, Object> services = new HashMap<>();
        services.put("repositoryOperations", repositoryOperations);
        services.put("sessionService", sessionSupplier.get());
        services.put("eventBus", eventBus);
        services.put("agentRunId", agentRunId);
        if (tracker != null) {
            services.put(ExplorationBudgetTracker.SERVICES_KEY, tracker);
        }
        services.put("isolatedContext", true);
        services.put("isolatedContextBrief", "Candidate: " + candidateId
                + "\nApproach: " + approach
                + (lineageBrief == null || lineageBrief.isBlank() ? "" : "\n" + lineageBrief)
                + "\nWork only in the isolated candidate workspace; return a concise summary "
                + "and verification evidence; never modify the protected baseline.");
        String structured = latestStructuredMetadata(sessionId);
        if (structured != null && !structured.isBlank()) {
            services.put("structuredInputJson", structured);
        }
        return services;
    }

    /**
     * Latest structured user-turn metadata of the session, propagated to every candidate so
     * quote/comment/attachment associations survive evolutionary rounds and replanning.
     */
    private String latestStructuredMetadata(String sessionId) {
        SessionService service = sessionSupplier.get();
        if (service == null) {
            return null;
        }
        try {
            var messages = service.listMessages(sessionId);
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).hasMetadata()) {
                    return messages.get(i).metadataJson();
                }
            }
        } catch (RuntimeException e) {
            // best-effort: candidate execution must never fail on metadata propagation
        }
        return null;
    }

    private static String buildChangeSummary(List<ChangeSet> changes) {
        if (changes == null || changes.isEmpty()) {
            return "(no changes recorded)";
        }
        StringBuilder out = new StringBuilder();
        for (ChangeSet changeSet : changes) {
            out.append("- ").append(changeSet.summary()).append('\n');
            for (var file : changeSet.files()) {
                out.append("  * ").append(file.path()).append(" [").append(file.status())
                        .append("]\n");
            }
        }
        return out.toString();
    }
}
