package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.Delegation;

import java.util.List;
import java.util.Optional;

/**
 * Durable store for delegated sub-agent executions. Delegations are append-only records of
 * the multi-agent execution graph: parent/child relationships (via {@code parentAgentRunId}),
 * dependencies and owned resources are persisted so results can be reconciled after restart.
 */
public interface DelegationService {

    /** Persists one delegation. */
    Delegation record(Delegation delegation);

    /** Updates state/result/error and completed-at for one delegation. */
    Delegation update(String id, String state, String result, String error);

    /**
     * Updates state/result/error, completed-at and the owning agent-run id for one
     * delegation. Implementations that do not persist the run id fall back to the
     * existing four-argument update contract.
     */
    default Delegation update(String id, String state, String result, String error,
                              String agentRunId) {
        return update(id, state, result, error);
    }

    Optional<Delegation> get(String id);

    /** All delegations of one session, oldest first. */
    List<Delegation> listBySession(String sessionId);

    /** All delegations spawned by one parent agent run, oldest first. */
    List<Delegation> listByParent(String parentAgentRunId);
}
