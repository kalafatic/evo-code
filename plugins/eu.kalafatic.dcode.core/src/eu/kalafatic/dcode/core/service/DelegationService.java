package eu.kalafatic.dcode.core.service;

import eu.kalafatic.dcode.core.model.Delegation;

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

    Optional<Delegation> get(String id);

    /** All delegations of one session, oldest first. */
    List<Delegation> listBySession(String sessionId);

    /** All delegations spawned by one parent agent run, oldest first. */
    List<Delegation> listByParent(String parentAgentRunId);
}
