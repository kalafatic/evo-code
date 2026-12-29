package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.AgentRun;
import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.model.ExecutionState;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.DelegationRecoveryService;
import eu.kalafatic.evocode.persistence.recovery.SessionRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteDelegationService;
import eu.kalafatic.evocode.persistence.service.SqliteExecutionAuditService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Delegation recovery (Priority 2): interrupted delegations are reconciled against their
 * persisted agent runs on restart — completed runs finalize their delegation, orphaned
 * RUNNING delegations become INTERRUPTED and orphaned runs become FAILED, and completed
 * delegations are preserved.
 */
class DelegationRecoveryTest {

    @TempDir
    Path temp;

    private Delegation delegation(String id, String sessionId, String state,
                                  String agentRunId, String result) {
        return new Delegation(id, sessionId, "parent-run", AgentRole.ANALYZER.name(),
                "subtask", "fake", "fake-model", state, "", "", result, null,
                Instant.now(), state.equals(Delegation.COMPLETED) ? Instant.now() : null,
                agentRunId);
    }

    private AgentRun run(String id, String sessionId, ExecutionState state, String summary) {
        return new AgentRun(id, sessionId, AgentRole.ANALYZER, "fake", "fake-model", state,
                summary, Instant.now(), state.isTerminal() ? Instant.now() : null);
    }

    @Test
    void reconcilesInterruptedDelegationsOnRestart() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("dr.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
        SqliteExecutionAuditService audit = new SqliteExecutionAuditService(db);

        var ws = workspaces.createWorkspace("rec", WorkspaceMode.LOCAL, null);
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        String sessionId = session.getId();
        sessions.transition(sessionId, SessionState.RUNNING);

        // Agent runs: one still RUNNING (orphaned), one COMPLETED.
        audit.recordAgentRun(run("run-running", sessionId, ExecutionState.RUNNING, null));
        audit.recordAgentRun(run("run-completed", sessionId, ExecutionState.COMPLETED,
                "delegated work done"));

        // Delegations: in-flight with a running run; in-flight whose run completed;
        // in-flight with no run (orphan); a queued delegation that never started; and a
        // preserved completed delegation.
        delegations.record(delegation("d-running", sessionId, Delegation.RUNNING,
                "run-running", null));
        delegations.record(delegation("d-reconcile", sessionId, Delegation.RUNNING,
                "run-completed", null));
        delegations.record(delegation("d-orphan", sessionId, Delegation.RUNNING, null, null));
        delegations.record(delegation("d-queued", sessionId, Delegation.QUEUED, null, null));
        delegations.record(delegation("d-completed", sessionId, Delegation.COMPLETED,
                "run-completed", "done"));

        int reconciled = new DelegationRecoveryService(sessions, workspaces, delegations,
                audit).recover();
        assertEquals(4, reconciled, "four in-flight delegations must be reconciled");

        assertEquals(Delegation.INTERRUPTED, delegations.get("d-running").orElseThrow().state());
        assertEquals(Delegation.COMPLETED, delegations.get("d-reconcile").orElseThrow().state());
        assertEquals("delegated work done",
                delegations.get("d-reconcile").orElseThrow().result(),
                "a completed agent run must finalize its delegation with the run summary");
        assertEquals(Delegation.INTERRUPTED, delegations.get("d-orphan").orElseThrow().state());
        assertEquals(Delegation.INTERRUPTED, delegations.get("d-queued").orElseThrow().state(),
                "a QUEUED delegation without an execution must not survive as QUEUED or success");
        assertEquals(Delegation.COMPLETED, delegations.get("d-completed").orElseThrow().state(),
                "completed delegations must be preserved");

        // The orphaned RUNNING agent run is failed by recovery (never left RUNNING).
        var runRunning = audit.runsOf(sessionId).stream()
                .filter(r -> r.id().equals("run-running")).findFirst().orElseThrow();
        assertEquals(ExecutionState.FAILED, runRunning.state());
        assertNotNull(runRunning.summary());
    }

    @Test
    void restartRecoveryLeavesNoActiveSessionOrDelegationAndPreservesCompletedWork() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("dr2.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
        SqliteExecutionAuditService audit = new SqliteExecutionAuditService(db);
        var ws = workspaces.createWorkspace("rec2", WorkspaceMode.LOCAL, null);
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "active", ws.id(), null, null, null, null));
        String sessionId = session.getId();
        sessions.transition(sessionId, SessionState.RUNNING);
        audit.recordAgentRun(run("active-run", sessionId, ExecutionState.RUNNING, null));
        audit.recordAgentRun(run("done-run", sessionId, ExecutionState.COMPLETED, "done"));
        delegations.record(delegation("active-queued", sessionId, Delegation.QUEUED,
                null, null));
        delegations.record(delegation("active-running", sessionId, Delegation.RUNNING,
                "active-run", null));
        delegations.record(delegation("done", sessionId, Delegation.COMPLETED,
                "done-run", "completed result"));

        new SessionRecoveryService(sessions, workspaces).recover();
        new DelegationRecoveryService(sessions, workspaces, delegations, audit).recover();

        assertEquals(SessionState.FAILED,
                sessions.getSession(sessionId).orElseThrow().getState());
        assertTrue(sessions.listMessages(sessionId).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("Runtime restarted")),
                "restart failure reason must be durable");
        var all = delegations.listBySession(sessionId);
        assertEquals(3, all.size());
        assertTrue(all.stream().noneMatch(d -> Delegation.QUEUED.equals(d.state())
                        || Delegation.RUNNING.equals(d.state())),
                "no QUEUED/RUNNING delegation may survive recovery: " + all);
        assertEquals(Delegation.COMPLETED,
                delegations.get("done").orElseThrow().state());
        assertEquals("completed result",
                delegations.get("done").orElseThrow().result());
        assertNotNull(delegations.get("active-queued").orElseThrow().error());
        assertNotNull(delegations.get("active-running").orElseThrow().error());
    }
}
