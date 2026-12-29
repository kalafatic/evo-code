package eu.kalafatic.evocode.persistence.recovery;

import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.model.AgentRun;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.service.DelegationService;
import eu.kalafatic.evocode.core.service.ExecutionAuditService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;

import java.time.Instant;

/**
 * Restart recovery for delegated sub-agent executions.
 *
 * <p>After a restart, a delegation left {@code RUNNING} (or {@code QUEUED}) no longer has a
 * runtime executing it. This pass reconciles each in-flight delegation against its persisted
 * agent run:
 * <ul>
 *   <li>a delegation whose agent run finished {@code COMPLETED} is finalized as
 *       {@code COMPLETED} (its result is preserved);</li>
 *   <li>a delegation whose agent run is {@code FAILED}/{@code CANCELLED} is mapped to that
 *       terminal state;</li>
 *   <li>an orphaned in-flight delegation (no run, or a run still {@code RUNNING}) is marked
 *       {@code INTERRUPTED} and the orphaned run is marked {@code FAILED}.</li>
 * </ul>
 * Completed/terminal delegations are never modified. This prevents duplicate execution of
 * already-completed delegated work while never re-running unrecoverable partial work.</p>
 */
public final class DelegationRecoveryService {

    private final SessionService sessionService;
    private final WorkspaceService workspaceService;
    private final DelegationService delegationService;
    private final ExecutionAuditService audit;

    public DelegationRecoveryService(SessionService sessionService,
                                     WorkspaceService workspaceService,
                                     DelegationService delegationService,
                                     ExecutionAuditService audit) {
        this.sessionService = sessionService;
        this.workspaceService = workspaceService;
        this.delegationService = delegationService;
        this.audit = audit;
    }

    /** Runs the reconciliation pass and returns the number of delegations reconciled. */
    public int recover() {
        int reconciled = 0;
        for (var workspace : workspaceService.listWorkspaces()) {
            for (Session session : sessionService.listSessions(workspace.id())) {
                for (Delegation delegation : delegationService.listBySession(session.getId())) {
                    if (!isInFlight(delegation.state())) {
                        continue;
                    }
                    reconcile(delegation);
                    reconciled++;
                }
            }
        }
        EvoCodeLog.info("recovery", "Delegation recovery complete (" + reconciled
                + " delegation(s) reconciled)");
        return reconciled;
    }

    private static boolean isInFlight(String state) {
        return Delegation.RUNNING.equals(state) || Delegation.QUEUED.equals(state);
    }

    private void reconcile(Delegation delegation) {
        AgentRun run = findRun(delegation);
        if (run == null) {
            delegationService.update(delegation.id(), Delegation.INTERRUPTED, null,
                    "interrupted at restart (no agent run recorded)");
            return;
        }
        switch (run.state()) {
            case COMPLETED -> delegationService.update(delegation.id(), Delegation.COMPLETED,
                    run.summary(), null);
            case FAILED -> delegationService.update(delegation.id(), Delegation.FAILED,
                    run.summary(), "agent run failed");
            case CANCELLED -> delegationService.update(delegation.id(), Delegation.CANCELLED,
                    run.summary(), "agent run cancelled");
            default -> {
                delegationService.update(delegation.id(), Delegation.INTERRUPTED, null,
                        "interrupted at restart");
                if (audit != null) {
                    audit.recordAgentRun(new AgentRun(run.id(), run.sessionId(), run.role(),
                            run.providerId(), run.modelId(), ExecutionState.FAILED,
                            "interrupted at restart", run.startedAt(), Instant.now()));
                }
            }
        }
    }

    private AgentRun findRun(Delegation delegation) {
        String runId = delegation.agentRunId();
        if (runId == null || audit == null) {
            return null;
        }
        for (AgentRun run : audit.runsOf(delegation.sessionId())) {
            if (run.id().equals(runId)) {
                return run;
            }
        }
        return null;
    }
}
