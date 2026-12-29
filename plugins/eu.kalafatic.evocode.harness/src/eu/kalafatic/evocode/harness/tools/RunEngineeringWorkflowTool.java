package eu.kalafatic.evocode.harness.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.harness.agent.EngineeringWorkflow;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool adapter exposing the bounded ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT
 * engineering workflow over the existing MultiAgentRuntime. Intended for a top-level
 * session agent (or direct HTTP tool invocation with session context); nested delegation
 * is rejected to prevent recursive orchestration.
 */
public final class RunEngineeringWorkflowTool implements Tool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final EngineeringWorkflow workflow;

    public RunEngineeringWorkflowTool(EngineeringWorkflow workflow) {
        this.workflow = workflow;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("engineering_workflow",
                "Run the bounded multi-agent engineering workflow "
                        + "(ARCHITECT plan -> BUILD -> TESTER -> REVIEWER -> ARCHITECT final "
                        + "decision, with up to maxCycles correction cycles). Reuses the "
                        + "shared agent runtime, read-only role policy, durable delegations "
                        + "and workspace conflict integration. Returns a structured report; "
                        + "accepted only when implementation, tests, review and final "
                        + "architecture decision all pass.",
                "{\"type\":\"object\",\"properties\":{"
                        + "\"task\":{\"type\":\"string\",\"description\":\"bounded engineering task\"},"
                        + "\"maxCycles\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":3,"
                        + "\"description\":\"correction cycles (default 2)\"}},"
                        + "\"required\":[\"task\"]}",
                false, ToolScope.WORKSPACE);
    }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        if (context.readOnly()) {
            return ToolResult.failure("engineering_workflow is blocked for read-only roles");
        }
        if (context.delegationDepth() > 0) {
            return ToolResult.failure("engineering_workflow may only be invoked by a "
                    + "top-level session agent (nested workflow delegation is not allowed)");
        }
        String task = ToolArgs.string(arguments, "task", null);
        if (task == null || task.isBlank()) {
            return ToolResult.failure("Argument 'task' is required");
        }
        int maxCycles = 2;
        Object rawCycles = arguments.get("maxCycles");
        if (rawCycles instanceof Number number) {
            maxCycles = number.intValue();
        } else if (rawCycles instanceof String text && !text.isBlank()) {
            try {
                maxCycles = Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                return ToolResult.failure("Argument 'maxCycles' must be an integer 1..3");
            }
        }
        if (maxCycles < 1 || maxCycles > 3) {
            return ToolResult.failure("Argument 'maxCycles' must be in range 1..3");
        }
        MultiAgentRuntime.Context runtimeContext = new MultiAgentRuntime.Context() {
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
                return context.agentRunId();
            }
            @Override public int delegationDepth() {
                return context.delegationDepth();
            }
            @Override public boolean delegationAllowed() {
                return true;
            }
        };
        EngineeringWorkflow.Result result = workflow.run(runtimeContext, task, maxCycles);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accepted", result.accepted());
        payload.put("cycles", result.cycles());
        payload.put("decision", result.decision());
        payload.put("producedFiles", result.producedFiles());
        payload.put("conflicts", result.conflicts());
        payload.put("report", result.report());
        payload.put("error", result.error());
        List<Map<String, Object>> phases = new java.util.ArrayList<>();
        for (EngineeringWorkflow.PhaseResult phase : result.phases()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("phase", phase.phase());
            item.put("role", phase.role().name());
            item.put("delegationId", phase.delegationId());
            item.put("success", phase.success());
            item.put("state", phase.state());
            item.put("runId", phase.runId());
            item.put("summary", phase.summary());
            item.put("error", phase.error());
            phases.add(item);
        }
        payload.put("phases", phases);
        String json;
        try {
            json = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return ToolResult.failure("Failed to serialize workflow result: " + e.getMessage());
        }
        context.log("engineering_workflow: accepted=" + result.accepted()
                + " cycles=" + result.cycles());
        if (result.accepted()) {
            return ToolResult.ok(json);
        }
        return new ToolResult(false, json,
                result.error() == null ? "workflow rejected" : result.error());
    }
}
