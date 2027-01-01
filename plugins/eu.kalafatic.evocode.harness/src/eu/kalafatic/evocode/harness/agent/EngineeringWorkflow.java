package eu.kalafatic.evocode.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime.Context;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime.DelegationResult;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime.SubTask;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Bounded engineering workflow coordinator over the existing
 * {@link MultiAgentRuntime} / {@link SubagentResultIntegrator} / delegation store:
 * {@code ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT}.
 *
 * <p>The coordinator does not create another agent runtime or session manager. Each phase
 * is a real delegated child run persisted in the existing {@link eu.kalafatic.evocode.core.core.service.DelegationService}
 * (via MultiAgentRuntime), with read-only role enforcement for ARCHITECT/TESTER/REVIEWER
 * and workspace conflict integration. Acceptance requires a produced BUILD change,
 * successful TESTER execution, explicit REVIEWER acceptance and ARCHITECT final decision;
 * a child that merely queued or failed is never counted as accepted. REVIEWER rejection
 * or ARCHITECT rework triggers a bounded BUILD correction cycle.</p>
 */
public final class EngineeringWorkflow {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One phase outcome with durable delegation/run identities. */
    public record PhaseResult(String phase, AgentRole role, String delegationId,
                              boolean success, String state, String runId, String summary,
                              String error) {
    }

    /** Final workflow result; accepted only when every gate passed. */
    public record Result(boolean accepted, int cycles, String decision,
                         List<PhaseResult> phases, List<String> producedFiles,
                         List<String> conflicts, String report, String error) {
    }

    private final MultiAgentRuntime runtime;
    private final SubagentResultIntegrator integrator;
    private final EventBus eventBus;
    private final Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier;

    public EngineeringWorkflow(MultiAgentRuntime runtime,
                               SubagentResultIntegrator integrator,
                               EventBus eventBus,
                               Supplier<eu.kalafatic.evocode.harness.tool.ToolEngine> toolEngineSupplier) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.integrator = integrator == null ? null : integrator;
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.toolEngineSupplier = toolEngineSupplier == null ? () -> null : toolEngineSupplier;
    }

    /**
     * Runs the bounded multi-agent engineering workflow for one task.
     *
     * @param context existing runtime context (session/workspace/repositories/cancellation)
     * @param task bounded engineering task
     * @param maxCycles maximum BUILD/TESTER/REVIEWER correction cycles (1..3)
     */
    public Result run(Context context, String task, int maxCycles) {
        int cyclesLimit = Math.max(1, Math.min(3, maxCycles));
        String sessionId = context.session().getId();
        String parentRunId = context.parentRunId() == null || context.parentRunId().isBlank()
                ? "workflow-" + UUID.randomUUID() : context.parentRunId();
        String prefix = "wf-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        String repositoryHint = repositoryHint(context);
        List<PhaseResult> phases = new ArrayList<>();
        List<String> allProduced = new ArrayList<>();
        List<String> allConflicts = new ArrayList<>();
        String previousFindings = "";
        String planSummary = "";
        String buildSummary = "";
        String testerSummary = "";
        String reviewerSummary = "";
        String architectSummary = "";
        List<String> producedFiles = List.of();
        int cyclesRun = 0;
        String error = null;
        String decision = "REJECT";

        try {
            // Phase 1: ARCHITECT plan (read-only).
            if (context.cancellationRequested().getAsBoolean()) {
                return cancelled(phases, producedFiles, allConflicts);
            }
            DelegationResult plan = runPhase(context, parentRunId, prefix + "plan",
                    new SubTask(prefix + "plan", architecturePrompt(task, repositoryHint),
                            AgentRole.ARCHITECT, null, null, List.of(), List.of()));
            phases.add(phase("ARCHITECT-plan", AgentRole.ARCHITECT, plan));
            if (!plan.success()) {
                return finish(false, 0, "REJECT", phases, producedFiles, allConflicts,
                        "ARCHITECT planning failed: " + safe(plan.error(), plan.summary()),
                        "ARCHITECT_PLAN_FAILED", context, task);
            }
            planSummary = safe(plan.summary(), "(plan completed without summary)");

            for (int cycle = 1; cycle <= cyclesLimit; cycle++) {
                cyclesRun = cycle;
                if (context.cancellationRequested().getAsBoolean()) {
                    return cancelled(phases, producedFiles, allConflicts);
                }

                // Phase 2: BUILD implementation (writable).
                String buildTask = buildPrompt(task, planSummary, previousFindings, cycle,
                        repositoryHint);
                DelegationResult build = runPhase(context, parentRunId,
                        prefix + "build-" + cycle,
                        new SubTask(prefix + "build-" + cycle, buildTask,
                                AgentRole.BUILD, null, null, List.of(), List.of()));
                phases.add(phase("BUILD-" + cycle, AgentRole.BUILD, build));
                buildSummary = safe(build.summary(), "(build completed without summary)");

                var integration = integrator == null ? null
                        : integrator.integrate(sessionId, List.of(build));
                producedFiles = integration == null ? List.of()
                        : new ArrayList<>(integration.producedFiles().keySet());
                if (integration != null && !integration.clean()) {
                    allConflicts.addAll(integration.conflicts());
                }
                if (!producedFiles.isEmpty()) {
                    for (String file : producedFiles) {
                        if (!allProduced.contains(file)) {
                            allProduced.add(file);
                        }
                    }
                }
                if (!build.success() && producedFiles.isEmpty()) {
                    return finish(false, cycle, "REJECT", phases, allProduced, allConflicts,
                            "BUILD failed without producing changes: "
                                    + safe(build.error(), buildSummary),
                            "BUILD_FAILED", context, task);
                }
                if (producedFiles.isEmpty()) {
                    return finish(false, cycle, "REJECT", phases, allProduced, allConflicts,
                            "BUILD produced no workspace changes; implementation cannot be "
                                    + "accepted", "NO_CHANGES", context, task);
                }

                // Phase 3: TESTER independent verification (read-only role).
                DelegationResult tester = runPhase(context, parentRunId,
                        prefix + "test-" + cycle,
                        new SubTask(prefix + "test-" + cycle,
                                testerPrompt(task, buildSummary, producedFiles,
                                        repositoryHint),
                                AgentRole.TESTER, null, null, List.of(), List.of()));
                phases.add(phase("TESTER-" + cycle, AgentRole.TESTER, tester));
                testerSummary = safe(tester.summary(), "(tester completed without summary)");
                if (!tester.success()) {
                    previousFindings = "TESTER failed: " + safe(tester.error(), testerSummary);
                    if (cycle < cyclesLimit) {
                        continue;
                    }
                    return finish(false, cycle, "REJECT", phases, allProduced, allConflicts,
                            previousFindings, "TESTER_FAILED", context, task);
                }

                // Phase 4: REVIEWER independent source review (read-only role).
                DelegationResult reviewer = runPhase(context, parentRunId,
                        prefix + "review-" + cycle,
                        new SubTask(prefix + "review-" + cycle,
                                reviewerPrompt(task, buildSummary, testerSummary, producedFiles,
                                        repositoryHint),
                                AgentRole.REVIEWER, null, null, List.of(), List.of()));
                phases.add(phase("REVIEWER-" + cycle, AgentRole.REVIEWER, reviewer));
                reviewerSummary = safe(reviewer.summary(), "(reviewer completed without summary)");
                boolean reviewerAccepted = reviewer.success() && explicitAccept(reviewerSummary)
                        && !explicitReject(reviewerSummary);
                if (!reviewerAccepted) {
                    previousFindings = "REVIEWER rejected/failed: "
                            + safe(reviewer.error(), reviewerSummary);
                    if (cycle < cyclesLimit) {
                        continue;
                    }
                    return finish(false, cycle, "REJECT", phases, allProduced, allConflicts,
                            previousFindings, "REVIEWER_REJECTED", context, task);
                }

                // Phase 5: ARCHITECT final integration / decision (read-only).
                DelegationResult architect = runPhase(context, parentRunId,
                        prefix + "accept-" + cycle,
                        new SubTask(prefix + "accept-" + cycle,
                                architectFinalPrompt(task, planSummary, buildSummary,
                                        testerSummary, reviewerSummary, producedFiles,
                                        repositoryHint),
                                AgentRole.ARCHITECT, null, null, List.of(), List.of()));
                phases.add(phase("ARCHITECT-final-" + cycle, AgentRole.ARCHITECT, architect));
                architectSummary = safe(architect.summary(),
                        "(architect completed without summary)");
                boolean architectAccepted = architect.success()
                        && explicitAccept(architectSummary) && !explicitReject(architectSummary);
                if (!architectAccepted) {
                    previousFindings = "ARCHITECT requested corrections: "
                            + safe(architect.error(), architectSummary);
                    if (cycle < cyclesLimit) {
                        continue;
                    }
                    return finish(false, cycle, "REJECT", phases, allProduced, allConflicts,
                            previousFindings, "ARCHITECT_REJECTED", context, task);
                }

                boolean clean = allConflicts.isEmpty();
                decision = clean ? "ACCEPT" : "REJECT";
                String report = buildReport(task, planSummary, buildSummary, testerSummary,
                        reviewerSummary, architectSummary, allProduced, allConflicts);
                return finish(clean, cycle, decision, phases, allProduced, allConflicts,
                        report, clean ? null : "integration conflicts: " + allConflicts,
                        context, task);
            }
            return finish(false, cyclesRun, "REJECT", phases, allProduced, allConflicts,
                    "workflow correction budget exhausted", "CYCLE_BUDGET_EXHAUSTED",
                    context, task);
        } catch (RuntimeException e) {
            error = "workflow exception: " + e.getMessage();
            return finish(false, cyclesRun, "REJECT", phases, allProduced, allConflicts,
                    error, "WORKFLOW_EXCEPTION", context, task);
        }
    }

    private DelegationResult runPhase(Context context, String parentRunId, String id,
                                      SubTask task) {
        Context phaseContext = new Context() {
            @Override public eu.kalafatic.evocode.core.model.Session session() {
                return context.session();
            }
            @Override public eu.kalafatic.evocode.core.model.Workspace workspace() {
                return context.workspace();
            }
            @Override public eu.kalafatic.evocode.repositories.service.RepositoryOperations repositories() {
                return context.repositories();
            }
            @Override public eu.kalafatic.evocode.config.git.GitAccountManager gitAccounts() {
                return context.gitAccounts();
            }
            @Override public java.util.function.BooleanSupplier cancellationRequested() {
                return context.cancellationRequested();
            }
            @Override public String parentRunId() {
                return parentRunId;
            }
            @Override public int delegationDepth() {
                return context.delegationDepth();
            }
            @Override public boolean delegationAllowed() {
                return true;
            }
        };
        List<DelegationResult> results = runtime.run(List.of(task), phaseContext);
        if (results == null || results.isEmpty()) {
            return new DelegationResult(id, false, task.role(), null, task.modelId(),
                    null, "delegation produced no result", 0, 0, "FAILED");
        }
        return results.get(0);
    }

    private Result finish(boolean accepted, int cycles, String decision,
                          List<PhaseResult> phases, List<String> producedFiles,
                          List<String> conflicts, String report, String error,
                          Context context, String task) {
        String sessionId = context.session().getId();
        try {
            com.fasterxml.jackson.databind.node.ObjectNode data = MAPPER.createObjectNode();
            data.put("accepted", accepted);
            data.put("cycles", cycles);
            data.put("decision", decision);
            data.put("phaseCount", phases.size());
            data.put("producedFiles", producedFiles.size());
            data.put("conflicts", conflicts.size());
            if (error != null) {
                data.put("error", truncate(error, 500));
            }
            eventBus.publish(StandardEvent.of(EvoCodeEventType.ENGINEERING_WORKFLOW_COMPLETED,
                    sessionId, data.toString()));
        } catch (RuntimeException ignored) {
            // telemetry best effort
        }
        return new Result(accepted, cycles, decision, List.copyOf(phases),
                List.copyOf(producedFiles), List.copyOf(conflicts), truncate(report, 12000),
                error);
    }

    private Result cancelled(List<PhaseResult> phases, List<String> producedFiles,
                             List<String> conflicts) {
        return new Result(false, 0, "REJECT", List.copyOf(phases), List.copyOf(producedFiles),
                List.copyOf(conflicts), "workflow cancelled", "CANCELLED");
    }

    private static PhaseResult phase(String label, AgentRole role, DelegationResult r) {
        return new PhaseResult(label, role, r.id(), r.success(), r.state(), r.runId(),
                r.summary(), r.error());
    }

    private static String repositoryHint(Context context) {
        if (context == null || context.workspace() == null
                || context.workspace().repositories().isEmpty()) {
            return "";
        }
        List<String> names = new ArrayList<>();
        for (var repository : context.workspace().repositories()) {
            names.add(repository.name());
        }
        return "\nWorkspace repositories: " + String.join(", ", names)
                + " (pass these exact names to run_build/run_tests/git_* tools; all file "
                + "paths are workspace-relative)\n";
    }

    private static String architecturePrompt(String task, String repositoryHint) {
        return "You are ARCHITECT for an existing codebase. This phase is strictly READ-ONLY. "
                + "Inspect the repository, identify relevant files/conventions/reusable code/"
                + "risks, and produce a concise bounded implementation plan (files to change, "
                + "tests, verification). Do NOT apply the fix in this phase. Never call "
                + "edit_file, write_file, git_commit, or a shell command that writes/modifies "
                + "files; those tools are blocked for ARCHITECT and even a failed attempt "
                + "aborts this phase. Use only read-only inspection (list_files, read_file, "
                + "search_code, git_diff, read-only analysis) and test/build tools if needed. "
                + "Task:\n" + task + repositoryHint
                + "\nFinish with a concise plan summary.";
    }

    private static String buildPrompt(String task, String plan, String findings, int cycle,
                                      String repositoryHint) {
        StringBuilder p = new StringBuilder();
        p.append("You are BUILD. Implement the engineering task in the workspace using the "
                + "ARCHITECT plan. Reuse existing code, keep changes minimal, compile and "
                + "run tests, and report exact changed files and verification results. "
                + "Do not stop at a plan.\n\nOriginal task:\n").append(task)
                .append("\n\nARCHITECT plan:\n").append(plan)
                .append(repositoryHint == null ? "" : repositoryHint);
        if (findings != null && !findings.isBlank()) {
            p.append("\n\nCorrection cycle ").append(cycle)
                    .append(" — address these findings:\n").append(findings);
        }
        p.append("\n\nWhen implementation and tests pass, reply with a final summary.");
        return p.toString();
    }

    private static String testerPrompt(String task, String buildSummary,
                                       List<String> producedFiles, String repositoryHint) {
        return "You are TESTER (read-only). This phase is strictly READ-ONLY: never call "
                + "edit_file, write_file, git_commit, or shell commands that write files; "
                + "they are blocked and a failed attempt aborts this phase. Independently "
                + "inspect the actual implementation and workspace changes, run the build and "
                + "test tools/commands, verify edge cases and regressions, and report concrete "
                + "evidence (commands, results, failures). Do not modify files. Do not rely "
                + "only on the BUILD summary.\n\n"
                + "Task:\n" + task + "\nBUILD summary:\n" + buildSummary
                + "\nChanged files: " + producedFiles
                + (repositoryHint == null ? "" : repositoryHint)
                + "\nEnd with a concise verification report and PASS/FAIL decision.";
    }

    private static String reviewerPrompt(String task, String buildSummary,
                                         String testerSummary, List<String> producedFiles,
                                         String repositoryHint) {
        return "You are REVIEWER (read-only). This phase is strictly READ-ONLY: never call "
                + "edit_file, write_file, git_commit, or shell commands that write files; "
                + "they are blocked and a failed attempt aborts this phase. Independently "
                + "review the actual changed source files for correctness, architecture "
                + "preservation, bugs, edge cases, test quality and security. Inspect "
                + "files/tools; never modify source. Review the TESTER evidence critically."
                + "\n\nTask:\n" + task
                + "\nBUILD summary:\n" + buildSummary + "\nTESTER report:\n" + testerSummary
                + "\nChanged files: " + producedFiles
                + (repositoryHint == null ? "" : repositoryHint)
                + "\nEnd with exactly one JSON object: "
                + "{\"decision\":\"ACCEPT|REJECT\",\"findings\":\"...\"}";
    }

    private static String architectFinalPrompt(String task, String plan, String build,
                                               String tester, String reviewer,
                                               List<String> producedFiles,
                                               String repositoryHint) {
        return "You are ARCHITECT making the final engineering decision (read-only). This "
                + "phase is strictly READ-ONLY: never call edit_file, write_file, git_commit, "
                + "or shell commands that write files; they are blocked and a failed attempt "
                + "aborts this phase. Inspect the final workspace and collected durable "
                + "evidence; do not claim success from child status alone. Decide ACCEPT only "
                + "if implementation, tests and review evidence are sufficient; otherwise "
                + "REJECT with corrections.\n\n"
                + "Task:\n" + task + "\nPLAN:\n" + plan + "\nBUILD:\n" + build
                + "\nTESTER:\n" + tester + "\nREVIEWER:\n" + reviewer
                + "\nChanged files: " + producedFiles
                + (repositoryHint == null ? "" : repositoryHint)
                + "\nEnd with exactly one JSON object: "
                + "{\"decision\":\"ACCEPT|REJECT\",\"report\":\"final engineering report\"}";
    }

    private static String buildReport(String task, String plan, String build, String tester,
                                      String reviewer, String architect, List<String> files,
                                      List<String> conflicts) {
        return "## Architecture plan\n" + plan + "\n\n## Implementation\n" + build
                + "\n\n## Tester verification\n" + tester + "\n\n## Reviewer decision\n"
                + reviewer + "\n\n## Architect final decision\n" + architect
                + "\n\n## Changed files\n" + String.join("\n", files)
                + "\n\n## Integration conflicts\n"
                + (conflicts.isEmpty() ? "none" : String.join("\n", conflicts));
    }

    /** Parses explicit accept/approve/pass from a reviewer/architect summary. */
    static boolean explicitAccept(String summary) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        JsonNode json = extractDecisionJson(summary);
        if (json != null && json.path("decision").isTextual()) {
            String decision = json.path("decision").asText("").trim().toUpperCase(Locale.ROOT);
            return "ACCEPT".equals(decision) || "ACCEPTED".equals(decision)
                    || "APPROVE".equals(decision) || "APPROVED".equals(decision)
                    || "PASS".equals(decision);
        }
        String lower = summary.toLowerCase(Locale.ROOT);
        return lower.matches("(?s).*\\b(accept|accepted|approve|approved|pass|passed|lgtm)"
                + "\\b.*") && !explicitReject(summary);
    }

    static boolean explicitReject(String summary) {
        if (summary == null || summary.isBlank()) {
            return false;
        }
        JsonNode json = extractDecisionJson(summary);
        if (json != null && json.path("decision").isTextual()) {
            String decision = json.path("decision").asText("").trim().toUpperCase(Locale.ROOT);
            return "REJECT".equals(decision) || "REJECTED".equals(decision)
                    || "CHANGES_REQUIRED".equals(decision) || "NEEDS_REWORK".equals(decision)
                    || "FAIL".equals(decision);
        }
        String lower = summary.toLowerCase(Locale.ROOT);
        return lower.matches("(?s).*\\b(reject|rejected|changes_required|needs_rework|"
                + "not approv|failed review)\\b.*");
    }

    private static JsonNode extractDecisionJson(String summary) {
        int start = summary.indexOf('{');
        int end = summary.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(summary.substring(start, end + 1));
            if (node != null && node.isObject() && node.has("decision")) {
                return node;
            }
        } catch (Exception ignored) {
            // prose summary; fall back to explicit keyword scan
        }
        return null;
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
