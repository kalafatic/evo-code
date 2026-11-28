package eu.kalafatic.dcode.tests.persistence;

import eu.kalafatic.dcode.core.event.InMemoryEventBus;
import eu.kalafatic.dcode.core.model.AgentRole;
import eu.kalafatic.dcode.core.model.AgentRun;
import eu.kalafatic.dcode.core.model.Delegation;
import eu.kalafatic.dcode.core.model.ExecutionState;
import eu.kalafatic.dcode.core.model.SessionState;
import eu.kalafatic.dcode.core.model.WorkspaceMode;
import eu.kalafatic.dcode.core.service.SessionService;
import eu.kalafatic.dcode.persistence.db.SchemaMigrationService;
import eu.kalafatic.dcode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.dcode.persistence.recovery.DelegationRecoveryService;
import eu.kalafatic.dcode.persistence.service.SqliteDelegationService;
import eu.kalafatic.dcode.persistence.service.SqliteExecutionAuditService;
import eu.kalafatic.dcode.persistence.service.SqliteSessionService;
import eu.kalafatic.dcode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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
        // in-flight with no run (orphan); and a preserved completed delegation.
        delegations.record(delegation("d-running", sessionId, Delegation.RUNNING,
                "run-running", null));
        delegations.record(delegation("d-reconcile", sessionId, Delegation.RUNNING,
                "run-completed", null));
        delegations.record(delegation("d-orphan", sessionId, Delegation.RUNNING, null, null));
        delegations.record(delegation("d-completed", sessionId, Delegation.COMPLETED,
                "run-completed", "done"));

        int reconciled = new DelegationRecoveryService(sessions, workspaces, delegations,
                audit).recover();
        assertEquals(3, reconciled, "three in-flight delegations must be reconciled");

        assertEquals(Delegation.INTERRUPTED, delegations.get("d-running").orElseThrow().state());
        assertEquals(Delegation.COMPLETED, delegations.get("d-reconcile").orElseThrow().state());
        assertEquals("delegated work done",
                delegations.get("d-reconcile").orElseThrow().result(),
                "a completed agent run must finalize its delegation with the run summary");
        assertEquals(Delegation.INTERRUPTED, delegations.get("d-orphan").orElseThrow().state());
        assertEquals(Delegation.COMPLETED, delegations.get("d-completed").orElseThrow().state(),
                "completed delegations must be preserved");

        // The orphaned RUNNING agent run is failed by recovery (never left RUNNING).
        var runRunning = audit.runsOf(sessionId).stream()
                .filter(r -> r.id().equals("run-running")).findFirst().orElseThrow();
        assertEquals(ExecutionState.FAILED, runRunning.state());
        assertNotNull(runRunning.summary());
    }
}
