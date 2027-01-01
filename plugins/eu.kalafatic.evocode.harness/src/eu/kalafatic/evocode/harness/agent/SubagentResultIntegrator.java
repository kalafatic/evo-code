package eu.kalafatic.evocode.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.core.service.DelegationService;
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
    private final Supplier<DelegationService> delegationSupplier;

    public SubagentResultIntegrator(Supplier<ToolEngine> toolEngineSupplier,
                                    EventBus eventBus) {
        this(toolEngineSupplier, eventBus, () -> null);
    }

    public SubagentResultIntegrator(Supplier<ToolEngine> toolEngineSupplier,
                                    EventBus eventBus,
                                    Supplier<DelegationService> delegationSupplier) {
        this.toolEngineSupplier = toolEngineSupplier == null ? () -> null : toolEngineSupplier;
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.delegationSupplier = delegationSupplier == null ? () -> null : delegationSupplier;
    }

    /**
     * Reconciles the file changes produced by the given sub-agent runs (including changes
     * made by nested descendant runs they delegated) and returns an integration report.
     * Conflicts (the same file mutated by more than one top-level sub-agent) are reported
     * and published as {@code DELEGATION_CONFLICT} events.
     */
    public IntegrationReport integrate(String sessionId,
                                       List<MultiAgentRuntime.DelegationResult> results) {
        Map<String, OwnerRef> ownerByRun = new LinkedHashMap<>();
        for (MultiAgentRuntime.DelegationResult result : results) {
            if (result.runId() != null) {
                ownerByRun.put(result.runId(), new OwnerRef(result.runId(), result.role()));
            }
        }
        if (!ownerByRun.isEmpty()) {
            attributeDescendants(sessionId, ownerByRun);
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
                OwnerRef owner = runId == null ? null : ownerByRun.get(runId);
                if (owner == null) {
                    continue;
                }
                String path = extractPath(call.argumentsJson());
                if (path.isBlank()) {
                    continue;
                }
                String rootRunId = owner.runId();
                List<OwnerRef> owners = files.computeIfAbsent(path, k -> new ArrayList<>());
                if (owners.stream().noneMatch(o -> o.runId().equals(rootRunId))) {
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

    /**
     * Maps descendant agent runs (grandchildren created through delegate_task) to the
     * top-level owner run/role that spawned them, using the durable delegation hierarchy.
     */
    private void attributeDescendants(String sessionId, Map<String, OwnerRef> ownerByRun) {
        DelegationService service = delegationSupplier.get();
        if (service == null) {
            return;
        }
        List<Delegation> delegations;
        try {
            delegations = service.listBySession(sessionId);
        } catch (RuntimeException e) {
            return;
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Delegation delegation : delegations) {
                String childRunId = delegation.agentRunId();
                if (childRunId == null || childRunId.isBlank()
                        || ownerByRun.containsKey(childRunId)) {
                    continue;
                }
                OwnerRef parentOwner = ownerByRun.get(delegation.parentAgentRunId());
                if (parentOwner != null) {
                    ownerByRun.put(childRunId, parentOwner);
                    changed = true;
                }
            }
        }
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
