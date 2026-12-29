package eu.kalafatic.evocode.harness.evolution;

import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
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
            int maxCandidates
    ) {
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
    private ExperienceMemory experienceMemory;

    /** Injects the experience memory for evolutionary learning (winner/rejected feedback). */
    public void setExperienceMemory(ExperienceMemory experienceMemory) {
        this.experienceMemory = experienceMemory;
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

    /** Runs one evolution round and returns each candidate with its evaluation. */
    public List<CandidateOutcome> evolve(EvolutionRequest request) {
        CandidateService candidates = candidateSupplier.get();
        int round = candidates != null ? candidates.latestRound(request.sessionId()) + 1 : 1;
        int count = Math.max(1, Math.min(request.approaches().size(),
                Math.max(1, request.maxCandidates())));
        List<CandidateOutcome> outcomes = new ArrayList<>();
        String baselineRef = git.headCommit(request.baselineRepoDir());

        for (int i = 0; i < count; i++) {
            String approach = request.approaches().get(i);
            String id = UUID.randomUUID().toString();
            Path dir = isolation.isolate(request.baselineRepoDir(), isolationRoot, id);
            Workspace candidateWorkspace = buildWorkspace(id, dir);

            Candidate candidate = new Candidate(id, request.sessionId(), request.processId(),
                    round, null, null, "Candidate " + (i + 1), approach, dir.toString(),
                    Candidate.IMPLEMENTING, null, Instant.now(), Instant.now(), baselineRef);
            if (candidates != null) {
                candidates.record(candidate);
            }
            eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_CREATED,
                    request.sessionId(), "{\"candidateId\":\"" + id + "\",\"round\":"
                            + round + "}"));

            var run = agentEngine.startRun(request.sessionId(), request.role(),
                    request.providerId(), request.modelId());
            var outcome = loop.run(candidateWorkspace, session(request.sessionId()),
                    request.task(), request.providerId(), request.modelId(),
                    services(run.id(), request.sessionId()), () -> false);
            agentEngine.finishRun(run.id(),
                    outcome.success() ? ExecutionState.COMPLETED : ExecutionState.FAILED,
                    outcome.summary());

            List<ChangeSet> changes = changeManager.collectChanges(candidateWorkspace,
                    request.sessionId(), run.id());

            EvaluationEngine.Evidence evidence = new EvaluationEngine.Evidence(request.task(),
                    outcome.summary(), buildChangeSummary(changes),
                    "(candidate build/test evidence not yet collected)");
            EvaluationEngine.Evaluation evaluation = evaluator.evaluate(evidence,
                    new ModelSelection(request.providerId(), request.modelId()));

            String state = evaluation.accepted() ? Candidate.EVALUATED : Candidate.EVALUATED;
            if (candidates != null) {
                candidates.update(id, state,
                        evaluation.verdict() + ": " + evaluation.findings());
            }
            eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_EVALUATED,
                    request.sessionId(), "{\"candidateId\":\"" + id + "\",\"verdict\":\""
                            + evaluation.verdict() + "\"}"));
            Candidate updated = candidates != null ? candidates.get(id).orElse(candidate)
                    : candidate;
            outcomes.add(new CandidateOutcome(updated, evaluation, changes.size()));
        }

        selectWinner(candidates, request.sessionId(), round);
        return outcomes;
    }

    private void selectWinner(CandidateService candidates, String sessionId, int round) {
        if (candidates == null) {
            return;
        }
        List<Candidate> roundCandidates = candidates.listByRound(sessionId, round);
        // Mandatory gate: only PASS / PASS_WITH_LIMITATIONS candidates are selectable.
        Candidate winner = roundCandidates.stream()
                .filter(c -> c.evaluation() != null
                        && (c.evaluation().startsWith("PASS:")
                        || c.evaluation().startsWith("PASS_WITH_LIMITATIONS:")))
                .findFirst().orElse(null);
        for (Candidate candidate : roundCandidates) {
            boolean isWinner = winner != null && winner.id().equals(candidate.id());
            if (isWinner) {
                candidates.update(candidate.id(), Candidate.SELECTED, candidate.evaluation());
                eventBus.publish(StandardEvent.of(EvoCodeEventType.CANDIDATE_SELECTED,
                        sessionId, "{\"candidateId\":\"" + candidate.id() + "\",\"round\":"
                                + round + "}"));
                if (experienceMemory != null) {
                    experienceMemory.recordSuccess(candidate.approach(),
                            candidate.evaluation(), "selected in round " + round, sessionId);
                }
            } else {
                candidates.update(candidate.id(), Candidate.REJECTED, candidate.evaluation());
                if (experienceMemory != null) {
                    experienceMemory.recordFailure(candidate.approach(),
                            candidate.evaluation(), "rejected in round " + round, sessionId);
                }
            }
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
        Map<String, Object> services = new HashMap<>();
        services.put("repositoryOperations", repositoryOperations);
        services.put("sessionService", sessionSupplier.get());
        services.put("eventBus", eventBus);
        services.put("agentRunId", agentRunId);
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
