package eu.kalafatic.evocode.harness.eto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoRequirementClass;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Deterministic business/design/planning/test-plan/acceptance builders for ETO. */
public final class EtoPlanner {

    private final ObjectMapper mapper = new ObjectMapper();

    public record PlanResult(List<EtoTask> tasks, List<EtoTestPlanItem> tests,
                             List<EtoAcceptanceCriterion> acceptance) { }

    public String businessAnalysis(EtoWorkflow workflow, List<EtoRequirement> requirements,
                                   List<String> assumptions, String discoveryJson) {
        JsonNode discovery = read(discoveryJson);
        StringBuilder out = new StringBuilder();
        out.append("# Business Analysis\n\n");
        out.append("## Objective\n").append(workflow.assignment()).append("\n\n");
        String workspaceName = discovery.path("workspaceName").asText("");
        if (workspaceName.isBlank()) workspaceName = "target";
        out.append("## Stakeholders and users\n")
                .append("Engineering maintainers and operators of the EVO-Code workspace ")
                .append(workspaceName).append(".\n\n");
        out.append("## Current state\n")
                .append("Repository: ").append(discovery.path("repository").asText("(unspecified)"))
                .append("; Java files discovered: ").append(discovery.path("javaFiles").asInt())
                .append("; existing modules: ").append(discovery.path("modules").size())
                .append(". Discovery evidence: ")
                .append(discovery.path("evidence")).append("\n\n");
        out.append("## Target state\n")
                .append("All mandatory requirements are implemented and verified with "
                        + "observable evidence; excluded constraints remain untouched.\n\n");
        out.append("## Business rules and acceptance expectations\n");
        for (EtoRequirement req : requirements) {
            out.append("- ").append(req.id()).append(" [").append(req.classification())
                    .append("]: ").append(req.description()).append('\n');
        }
        if (!assumptions.isEmpty()) {
            out.append("\n## Assumptions\n");
            assumptions.forEach(a -> out.append("- ").append(a).append('\n'));
        }
        out.append("\n## Out of scope\n");
        boolean anyExcluded = false;
        for (EtoRequirement req : requirements) {
            if (EtoRequirementClass.EXCLUDED.name().equals(req.classification())) {
                out.append("- ").append(req.id()).append(": ").append(req.description())
                        .append('\n');
                anyExcluded = true;
            }
        }
        if (!anyExcluded) out.append("- No explicit exclusions were provided.\n");
        out.append("\n## Risks and success metrics\n")
                .append("- Success metric: every mandatory requirement has completed implementation "
                        + "and passing verification evidence.\n")
                .append("- Risks: ").append(discovery.path("risks")).append('\n');
        return out.toString();
    }

    public String technicalDesign(EtoWorkflow workflow, List<EtoRequirement> requirements,
                                  String discoveryJson) {
        JsonNode d = read(discoveryJson);
        StringBuilder out = new StringBuilder();
        out.append("# Technical Design\n\n");
        out.append("## Existing architecture and reuse\n")
                .append("- Repository: ").append(d.path("repository").asText("(none)")).append('\n')
                .append("- Build files: ").append(d.path("buildFiles")).append('\n')
                .append("- Build command: `").append(d.path("buildCommand").asText()).append("`\n")
                .append("- Test command: `").append(d.path("testCommand").asText()).append("`\n")
                .append("- Existing capabilities: ").append(d.path("existingCapabilities")).append('\n')
                .append("- Available tools: ").append(d.path("tools")).append('\n')
                .append("- Recommended boundary: ")
                .append(d.path("recommendedImplementationBoundary").asText()).append("\n\n");
        out.append("## Affected components and interfaces\n");
        Set<String> modules = new LinkedHashSet<>();
        d.path("modules").forEach(n -> modules.add(n.asText()));
        if (modules.isEmpty()) modules.add("repository root");
        for (String module : modules) {
            out.append("- Module `").append(module).append("`: extend existing extension points; "
                    + "no parallel runtime or duplicate engine.\n");
        }
        out.append("\n## Requirement-to-design mapping\n");
        for (EtoRequirement req : requirements) {
            out.append("- ").append(req.id()).append(" -> ").append(req.description())
                    .append(" | verification: ").append(req.acceptanceCriterion()).append('\n');
        }
        out.append("\n## Persistence, API, UI, security and compatibility\n")
                .append("- Persistence: existing SQLite persistence and forward-only migrations; "
                        + "ETO state is durable and restart-recoverable.\n")
                .append("- API/UI: extend the existing EVO-Code HTTP API and shared web frontend; "
                        + "workflow state, questions, tasks, resources and acceptance are visible.\n")
                .append("- Permissions: reuse existing ToolEngine/sandbox/permission checks and "
                        + "approval gates; never bypass role policies.\n")
                .append("- Recovery: classified failures, bounded retries, stale lease release, "
                        + "safe resume; completed work is preserved.\n")
                .append("- Backward compatibility: simple chat/task paths remain lightweight; ETO "
                        + "is used only for orchestrated engineering workflows.\n\n");
        out.append("## Alternatives considered\n")
                .append("- New standalone orchestrator runtime: rejected (duplicate runtime).\n")
                .append("- Extend existing harness/core/persistence/server bundles: selected "
                        + "(single runtime, single ToolEngine/SessionExecutor, shared EventBus).\n");
        return out.toString();
    }

    public PlanResult plan(EtoWorkflow workflow, List<EtoRequirement> requirements,
                           List<String> acceptanceCriteriaLines, String discoveryJson,
                           List<String> resourceHints) {
        JsonNode d = read(discoveryJson);
        String testCommand = d.path("testCommand").asText("");
        String buildCommand = d.path("buildCommand").asText("");
        String repository = d.path("repository").asText("");
        List<String> modules = new ArrayList<>();
        d.path("modules").forEach(n -> modules.add(n.asText()));
        List<EtoTask> tasks = new ArrayList<>();
        List<EtoTestPlanItem> tests = new ArrayList<>();
        List<EtoAcceptanceCriterion> acceptance = new ArrayList<>();
        Instant now = Instant.now();
        int implIndex = 1;
        int testIndex = 1;
        int accIndex = 1;
        Set<String> mandatoryWithTest = new LinkedHashSet<>();
        List<String> previousTaskIds = new ArrayList<>();
        String lastId = null;
        List<EtoRequirement> mandatory = requirements.stream().filter(r ->
                EtoRequirementClass.MANDATORY.name().equals(r.classification())).toList();
        if (mandatory.isEmpty()) {
            // Excluded, informational and optional requirements are never turned into
            // implementation work. Only explicit conditional requirements may serve as
            // a fallback when no unconditional mandatory requirement exists.
            mandatory = requirements.stream().filter(r ->
                    EtoRequirementClass.CONDITIONAL.name().equals(r.classification()))
                    .toList();
        }
        for (EtoRequirement req : mandatory) {
            String taskId = String.format(Locale.ROOT, "ETO-IMPL-%03d", implIndex++);
            List<String> deps = new ArrayList<>();
            if (lastId != null) deps.add(lastId);
            List<String> resources = new ArrayList<>();
            boolean gpuRelated = req.description().toLowerCase(Locale.ROOT).contains("gpu")
                    || req.description().toLowerCase(Locale.ROOT).contains("inference")
                    || req.description().toLowerCase(Locale.ROOT).contains("model");
            if (gpuRelated) {
                resources.addAll(resourceHints == null ? List.of() : resourceHints);
            }
            List<String> tools = new ArrayList<>();
            if (gpuRelated) tools.add("shell");
            else tools.add("shell");
            tasks.add(new EtoTask(taskId, workflow.id(), null,
                    "Implement " + req.id() + ": " + shorten(req.description(), 90),
                    "Implement the requirement: " + req.description(),
                    "BUILD", deps, List.of(req.id()), repository, modules,
                    "Implement requirement " + req.id() + " according to the technical design.",
                    tools, List.of("java-25"), resources, "MEDIUM",
                    "MEDIUM", "Incremental implementation in the existing repository; verify "
                    + "before and after changes.",
                    req.acceptanceCriterion(), req.acceptanceCriterion(),
                    List.of("Source/configuration changes for " + req.id(),
                            "Verification evidence for " + req.id()),
                    "PENDING", 0, "", "", null, null, now, now));
            lastId = taskId;
            previousTaskIds.add(taskId);
            String testId = String.format(Locale.ROOT, "ETO-TEST-%03d", testIndex++);
            tests.add(new EtoTestPlanItem(testId, workflow.id(), req.id(), taskId,
                    "VERIFICATION", "Verify " + req.id() + ": " + req.acceptanceCriterion(),
                    testCommand, "exit code 0 and evidence for " + req.id(),
                    "NOT_EXECUTED", "", 0, now, now));
            mandatoryWithTest.add(req.id());
            String accId = String.format(Locale.ROOT, "ACC-%03d", accIndex++);
            acceptance.add(new EtoAcceptanceCriterion(accId, workflow.id(), req.id(),
                    req.acceptanceCriterion(), true, EtoAcceptanceCriterion.PENDING,
                    "", null));
        }
        // Explicit acceptance criteria not already identical become additional mandatory criteria.
        for (String line : acceptanceCriteriaLines == null ? List.<String>of()
                : acceptanceCriteriaLines) {
            String trimmed = line == null ? "" : line.trim();
            if (trimmed.isBlank()) continue;
            boolean duplicate = acceptance.stream().anyMatch(a ->
                    a.criterion().equalsIgnoreCase(trimmed));
            if (duplicate) continue;
            String reqId = mandatory.isEmpty() ? "" : mandatory.get(0).id();
            acceptance.add(new EtoAcceptanceCriterion(
                    String.format(Locale.ROOT, "ACC-%03d", accIndex++), workflow.id(),
                    reqId, trimmed, true, EtoAcceptanceCriterion.PENDING, "", null));
        }
        return new PlanResult(tasks, tests, acceptance);
    }

    public boolean hasDependencyCycle(List<EtoTask> tasks) {
        Set<String> ids = new LinkedHashSet<>();
        for (EtoTask t : tasks) ids.add(t.id());
        java.util.Map<String, Integer> state = new java.util.HashMap<>();
        for (EtoTask t : tasks) {
            if (dfs(t, tasks, state)) return true;
        }
        return false;
    }

    private boolean dfs(EtoTask t, List<EtoTask> all, java.util.Map<String, Integer> state) {
        Integer s = state.get(t.id());
        if (s != null) return s == 1;
        state.put(t.id(), 1);
        for (String dep : t.dependencies()) {
            EtoTask d = all.stream().filter(x -> x.id().equals(dep)).findFirst().orElse(null);
            if (d != null && dfs(d, all, state)) return true;
        }
        state.put(t.id(), 2);
        return false;
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json == null || json.isBlank() ? "{}" : json);
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    private static String shorten(String text, int max) {
        String s = text == null ? "" : text.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
