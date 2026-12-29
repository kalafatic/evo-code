package eu.kalafatic.evocode.persistence.recovery;

import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.core.model.EngineeringOutcome;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Process;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.service.HandoffService;
import eu.kalafatic.evocode.core.service.ProcessService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;

/**
 * Restart recovery for sessions.
 *
 * <p>Runtime execution state is separate from persisted state. After a restart, a session
 * that was RUNNING is reconciled against its durable continuation artifacts:
 * <ul>
 *   <li>with a durable handoff — transitioned to {@code SUSPENDED} (resumable) and its
 *       process marked BLOCKED, so the harness can later resume it in the same session
 *       from the handoff (never a new session, never blindly re-run);</li>
 *   <li>without a durable handoff — transitioned to FAILED with an explicit diagnostic
 *       (there is no runtime left to resume it and no checkpoint to reconstruct from).</li>
 * </ul>
 * SUSPENDED, WAITING_FOR_APPROVAL and terminal states survive restart unchanged.</p>
 */
public final class SessionRecoveryService {

    private final SessionService sessionService;
    private final WorkspaceService workspaceService;
    private final HandoffService handoffService;
    private final ProcessService processService;

    public SessionRecoveryService(SessionService sessionService,
                                  WorkspaceService workspaceService) {
        this(sessionService, workspaceService, null, null);
    }

    public SessionRecoveryService(SessionService sessionService,
                                  WorkspaceService workspaceService,
                                  HandoffService handoffService,
                                  ProcessService processService) {
        this.sessionService = sessionService;
        this.workspaceService = workspaceService;
        this.handoffService = handoffService;
        this.processService = processService;
    }

    /** Runs the recovery pass over all persisted sessions. */
    public void recover() {
        int failed = 0;
        int resumable = 0;
        for (var workspace : workspaceService.listWorkspaces()) {
            for (Session session : sessionService.listSessions(workspace.id())) {
                // Only genuinely-in-flight RUNNING work is interrupted. WAITING_FOR_APPROVAL
                // represents a durable pending human decision and must survive restart
                // unchanged; its review, change set and diff are persisted.
                if (session.getState() == SessionState.RUNNING) {
                    if (hasHandoff(session.getId())) {
                        sessionService.appendMessage(session.getId(), MessageRole.SYSTEM,
                                "Runtime restarted while this session was RUNNING; a durable "
                                        + "handoff is present, so the session is suspended "
                                        + "and can be resumed from its checkpoint.");
                        if (handoffHasModifiedFiles(session.getId())) {
                            recordOutcome(session, EngineeringOutcome.IMPLEMENTATION_COMPLETED);
                        }
                        sessionService.transition(session.getId(), SessionState.SUSPENDED);
                        markProcessBlocked(session.getId());
                        resumable++;
                        EvoCodeLog.info("recovery", "Session " + session.getId()
                                + " was RUNNING at restart -> SUSPENDED (resumable)");
                    } else {
                        sessionService.appendMessage(session.getId(), MessageRole.SYSTEM,
                                "Runtime restarted while this session was RUNNING; execution "
                                        + "state was not recoverable and the session was "
                                        + "marked FAILED.");
                        recordOutcome(session, EngineeringOutcome.IMPLEMENTATION_FAILED);
                        sessionService.transition(session.getId(), SessionState.FAILED);
                        failed++;
                        EvoCodeLog.info("recovery", "Session " + session.getId()
                                + " was RUNNING at restart -> FAILED");
                    }
                }
            }
        }
        EvoCodeLog.info("recovery", "Recovery pass complete (" + failed
                + " session(s) failed, " + resumable + " session(s) resumable)");
    }

    private boolean handoffHasModifiedFiles(String sessionId) {
        if (handoffService == null) {
            return false;
        }
        try {
            return handoffService.latest(sessionId)
                    .map(h -> h.modifiedFiles() != null && !h.modifiedFiles().isBlank())
                    .orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Records a valid engineering outcome transition on existing session metadata. */
    private void recordOutcome(Session session, EngineeringOutcome target) {
        try {
            EngineeringOutcome from = session.getEngineeringOutcome();
            if (from == target || !EngineeringOutcome.isValidTransition(from, target)) {
                return;
            }
            sessionService.updateMetadata(session.getId(),
                    java.util.Map.of(EngineeringOutcome.KEY, target.name()));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("recovery", "Could not record engineering outcome " + target
                    + " for " + session.getId() + ": " + e.getMessage());
        }
    }

    private boolean hasHandoff(String sessionId) {
        return handoffService != null
                && handoffService.latest(sessionId).isPresent();
    }

    private void markProcessBlocked(String sessionId) {
        if (processService == null) {
            return;
        }
        try {
            processService.getProcess(sessionId).ifPresent(process ->
                    processService.updateProcess(sessionId, Process.BLOCKED,
                            "Interrupted at restart; resumable from durable handoff",
                            process.currentStrategyId()));
        } catch (RuntimeException e) {
            EvoCodeLog.warn("recovery", "Failed to mark process blocked: " + e.getMessage());
        }
    }
}
