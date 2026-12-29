package eu.kalafatic.evocode.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.harness.tool.ToolEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Controlled integration and verification of independently produced sub-agent changes.
 *
 * <p>After the {@link MultiAgentRuntime} runs one or more delegations, this integrator
 * reconciles the actual file mutations those sub-agents performed (attributed to their agent
 * runs via the tool-call audit trail), reports per-file ownership and detects conflicting
 * ownership of the same file by two sub-agents. It is a verification layer over the shared
 * session/workspace — it never creates a parallel execution or session architecture.</p>
 */
public final class SubagentResultIntegrator {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> MUTATING_TOOLS = Set.of("write_file", "edit_file");

    /** The owning sub-agent of a produced file. */
    public record OwnerRef(String runId, AgentRole role) {
    }

    /** The integration report: per-file ownership, conflicts, and a clean flag. */
    public record IntegrationReport(
            Map<String, List<OwnerRef>> producedFiles,
            List<String> conflicts,
            int changeCount,
            boolean clean
    ) {
    }

    private final Supplier<ToolEngine> toolEngineSupplier;
    private final EventBus eventBus;

    public SubagentResultIntegrator(Supplier<ToolEngine> toolEngineSupplier,
                                    EventBus eventBus) {
        this.toolEngineSupplier = toolEngineSupplier == null ? () -> null : toolEngineSupplier;
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
    }

    /**
     * Reconciles the file changes produced by the given sub-agent runs and returns an
     * integration report. Conflicts (the same file mutated by more than one sub-agent) are
     * reported and published as {@code DELEGATION_CONFLICT} events.
     */
    public IntegrationReport integrate(String sessionId,
                                       List<MultiAgentRuntime.DelegationResult> results) {
        Map<String, AgentRole> roleByRun = new LinkedHashMap<>();
        for (MultiAgentRuntime.DelegationResult result : results) {
            if (result.runId() != null) {
                roleByRun.put(result.runId(), result.role());
            }
        }
        Map<String, List<OwnerRef>> files = new LinkedHashMap<>();
        ToolEngine engine = toolEngineSupplier.get();
        if (engine != null) {
            for (ToolCall call : engine.callsOf(sessionId)) {
                if (!MUTATING_TOOLS.contains(call.toolName())
                        || call.state() != eu.kalafatic.evocode.core.model.ExecutionState.COMPLETED) {
                    continue;
                }
                String runId = call.agentRunId();
                if (runId == null || !roleByRun.containsKey(runId)) {
                    continue;
                }
                String path = extractPath(call.argumentsJson());
                if (path.isBlank()) {
                    continue;
                }
                OwnerRef owner = new OwnerRef(runId, roleByRun.get(runId));
                List<OwnerRef> owners = files.computeIfAbsent(path, k -> new ArrayList<>());
                if (owners.stream().noneMatch(o -> o.runId().equals(runId))) {
                    owners.add(owner);
                }
            }
        }
        List<String> conflicts = new ArrayList<>();
        for (Map.Entry<String, List<OwnerRef>> entry : files.entrySet()) {
            if (entry.getValue().size() > 1) {
                conflicts.add(entry.getKey());
                eventBus.publish(StandardEvent.of(EvoCodeEventType.DELEGATION_CONFLICT,
                        sessionId, "{\"file\":\"" + escapeJson(entry.getKey())
                                + "\",\"owners\":" + entry.getValue().size() + "}"));
            }
        }
        return new IntegrationReport(files, List.copyOf(conflicts), files.size(),
                conflicts.isEmpty());
    }

    private static String extractPath(String argumentsJson) {
        try {
            JsonNode arguments = MAPPER.readTree(argumentsJson == null ? "{}" : argumentsJson);
            return arguments.path("path").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static String escapeJson(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
