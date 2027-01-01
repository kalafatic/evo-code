package eu.kalafatic.evocode.harness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.agent.SubagentResultIntegrator;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Dynamic delegation through the single {@link MultiAgentRuntime} authority: runs one
 * bounded sub-agent (a distinct role + model, its own execution identity) or, when a
 * {@code tasks} array is supplied, several sub-agents concurrently. Returns a structured
 * result (or an array of results) that the coordinator integrates into its own work.
 */
public final class DelegateTaskTool implements Tool {

    private final MultiAgentRuntime runtime;
    private final SubagentResultIntegrator integrator;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Backward-compatible constructor: delegation without durable persistence. */
    public DelegateTaskTool(ProviderRegistry providers, ModelRouter modelRouter,
                            ToolCallingAgentLoop loop, AgentEngine agentEngine,
                            EventBus eventBus, Supplier<SessionService> sessionSupplier) {
        this(new MultiAgentRuntime(providers, modelRouter, loop, agentEngine, eventBus,
                sessionSupplier, () -> null));
    }

    /** Wired constructor: delegates through the shared runtime (durable delegation store). */
    public DelegateTaskTool(MultiAgentRuntime runtime) {
        this(runtime, null);
    }

    /** Wired constructor with controlled result integration and verification. */
    public DelegateTaskTool(MultiAgentRuntime runtime, SubagentResultIntegrator integrator) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.integrator = integrator;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("delegate_task",
                "Delegate one or more bounded engineering subtasks to specialist sub-agents "
                        + "with distinct roles (and optionally distinct models). Supply a "
                        + "single 'task' (plus optional 'role') or a 'tasks' array of "
                        + "{\"task\",\"role\",\"providerId\",\"modelId\",\"dependencies\","
                        + "\"ownsFiles\"} to run several subtasks concurrently. Returns a "
                        + "structured result (or an array of results). Roles: ANALYZER, "
                        + "ARCHITECT, PLANNER, REVIEWER, TESTER, DOCUMENTER, MAIN.",
                "{\"type\":\"object\",\"properties\":{"
                        + "\"task\":{\"type\":\"string\"},"
                        + "\"role\":{\"type\":\"string\"},"
                        + "\"providerId\":{\"type\":\"string\"},"
                        + "\"modelId\":{\"type\":\"string\"},"
                        + "\"tasks\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                        + "\"properties\":{\"task\":{\"type\":\"string\"},"
                        + "\"role\":{\"type\":\"string\"},"
                        + "\"providerId\":{\"type\":\"string\"},"
                        + "\"modelId\":{\"type\":\"string\"},"
                        + "\"dependencies\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},"
                        + "\"ownsFiles\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}},"
                        + "\"required\":[\"task\"]}}}"
                        + "}",
                false, ToolScope.WORKSPACE);
    }

    @Override
    public boolean supportsCancellation() {
        return true;
    }

    @Override
    public boolean supportsReadOnlyExecution() {
        // Delegation itself does not modify the workspace; each child enforces its own
        // role policy (read-only TESTER/REVIEWER/ARCHITECT, writable BUILD).
        return true;
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        if (context.readOnly() || !context.delegationAllowed()) {
            return ToolResult.failure("Delegation is not permitted for read-only agent "
                    + "roles (ARCHITECT/TESTER/REVIEWER); a delegated child must never "
                    + "bypass a read-only workspace boundary");
        }
        Object rawTasks = arguments.get("tasks");
        List<?> taskList = asTaskList(rawTasks);
        if (taskList != null && !taskList.isEmpty()) {
            return runParallel(context, taskList);
        }
        String task = ToolArgs.string(arguments, "task", null);
        if (task == null || task.isBlank()) {
            return ToolResult.failure("Argument 'task' (or a non-empty 'tasks' array) is required");
        }
        AgentRole role = parseRole(ToolArgs.string(arguments, "role", "ANALYZER"));
        String providerId = ToolArgs.string(arguments, "providerId", "");
        String modelId = ToolArgs.string(arguments, "modelId", "");
        List<MultiAgentRuntime.SubTask> tasks = List.of(
                new MultiAgentRuntime.SubTask(UUID.randomUUID().toString(), task, role,
                        blank(providerId) ? null : providerId,
                        blank(modelId) ? null : modelId, List.of(), List.of()));
        List<MultiAgentRuntime.DelegationResult> results = runtime.run(tasks, of(context));
        ObjectNode node = resultNode(results.get(0));
        attachIntegration(context, results, node);
        return ToolResult.ok(node.toString());
    }

    /**
     * Normalizes a {@code tasks} argument. Models frequently encode the JSON array as a
     * JSON string; parse that bounded string into a task list instead of rejecting an
     * otherwise valid multi-task delegation.
     */
    @SuppressWarnings("unchecked")
    private List<?> asTaskList(Object rawTasks) {
        if (rawTasks instanceof List<?> list) {
            return list;
        }
        if (rawTasks instanceof String text && !text.isBlank()) {
            String trimmed = text.strip();
            if (trimmed.startsWith("[")) {
                try {
                    JsonNode node = mapper.readTree(trimmed);
                    if (node != null && node.isArray()) {
                        List<Object> converted = new ArrayList<>();
                        for (JsonNode element : node) {
                            converted.add(mapper.convertValue(element, Map.class));
                        }
                        return converted;
                    }
                } catch (Exception ignored) {
                    // not a valid JSON array string; fall through to single-task error
                }
            }
        }
        return null;
    }

    private ToolResult runParallel(ToolContext context, List<?> rawTasks) {
        List<MultiAgentRuntime.SubTask> tasks = new ArrayList<>();
        for (Object element : rawTasks) {
            if (!(element instanceof Map<?, ?> map)) {
                continue;
            }
            String task = str(map.get("task"));
            if (task == null || task.isBlank()) {
                continue;
            }
            AgentRole role = parseRole(str(map.get("role")));
            String providerId = str(map.get("providerId"));
            String modelId = str(map.get("modelId"));
            List<String> dependencies = stringList(map.get("dependencies"));
            List<String> ownsFiles = stringList(map.get("ownsFiles"));
            String id = str(map.get("id"));
            tasks.add(new MultiAgentRuntime.SubTask(
                    id == null || id.isBlank() ? UUID.randomUUID().toString() : id,
                    task, role, blank(providerId) ? null : providerId,
                    blank(modelId) ? null : modelId, dependencies, ownsFiles));
        }
        if (tasks.isEmpty()) {
            return ToolResult.failure("No valid subtasks in 'tasks'");
        }
        List<MultiAgentRuntime.DelegationResult> results = runtime.run(tasks, of(context));
        ArrayNode array = mapper.createArrayNode();
        for (MultiAgentRuntime.DelegationResult result : results) {
            array.add(resultNode(result));
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("results", array);
        envelope.put("count", results.size());
        envelope.put("success", results.stream().allMatch(MultiAgentRuntime.DelegationResult::success));
        attachIntegration(context, results, envelope);
        return ToolResult.ok(envelope.toString());
    }

    /** Reconciles sub-agent-produced file changes into a structured integration report. */
    private void attachIntegration(ToolContext context,
                                   List<MultiAgentRuntime.DelegationResult> results,
                                   ObjectNode node) {
        if (integrator == null) {
            return;
        }
        SubagentResultIntegrator.IntegrationReport report =
                integrator.integrate(context.session().getId(), results);
        ObjectNode integration = node.putObject("integration");
        integration.put("clean", report.clean());
        integration.put("changeCount", report.changeCount());
        ArrayNode conflicts = integration.putArray("conflicts");
        for (String conflict : report.conflicts()) {
            conflicts.add(conflict);
        }
        ObjectNode produced = integration.putObject("producedFiles");
        for (Map.Entry<String, List<SubagentResultIntegrator.OwnerRef>> entry
                : report.producedFiles().entrySet()) {
            ArrayNode owners = produced.putArray(entry.getKey());
            for (SubagentResultIntegrator.OwnerRef owner : entry.getValue()) {
                owners.add(owner.role() != null ? owner.role().name() : "UNKNOWN");
            }
        }
    }

    private ObjectNode resultNode(MultiAgentRuntime.DelegationResult result) {
        ObjectNode node = mapper.createObjectNode();
        node.put("success", result.success());
        node.put("role", result.role() != null ? result.role().name() : "");
        node.put("runId", result.runId() != null ? result.runId() : "");
        node.put("modelId", result.modelId() != null ? result.modelId() : "");
        node.put("summary", result.summary() != null ? result.summary() : "");
        node.put("toolCalls", result.toolCalls());
        node.put("iterations", result.iterations());
        node.put("state", result.state() != null ? result.state() : "");
        if (result.error() != null) {
            node.put("error", result.error());
        }
        return node;
    }

    private static MultiAgentRuntime.Context of(ToolContext context) {
        return new MultiAgentRuntime.Context() {
            @Override
            public eu.kalafatic.evocode.core.model.Session session() {
                return context.session();
            }

            @Override
            public eu.kalafatic.evocode.core.model.Workspace workspace() {
                return context.workspace();
            }

            @Override
            public eu.kalafatic.evocode.repositories.service.RepositoryOperations repositories() {
                return context.repositories();
            }

            @Override
            public eu.kalafatic.evocode.config.git.GitAccountManager gitAccounts() {
                return context.gitAccounts();
            }

            @Override
            public java.util.function.BooleanSupplier cancellationRequested() {
                return context.cancellationRequested();
            }

            @Override
            public String parentRunId() {
                return context.agentRunId();
            }

            @Override
            public int delegationDepth() {
                return context.delegationDepth();
            }

            @Override
            public boolean delegationAllowed() {
                return context.delegationAllowed();
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object element : list) {
            if (element != null) {
                result.add(element.toString());
            }
        }
        return result;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static AgentRole parseRole(String role) {
        try {
            return AgentRole.valueOf(role.trim().toUpperCase());
        } catch (RuntimeException e) {
            return AgentRole.ANALYZER;
        }
    }
}
