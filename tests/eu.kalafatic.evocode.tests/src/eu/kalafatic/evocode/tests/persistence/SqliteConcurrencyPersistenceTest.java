package eu.kalafatic.evocode.tests.persistence;

import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.ProgressSnapshot;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteEtoWorkflowService;
import eu.kalafatic.evocode.persistence.service.SqliteExperienceService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Persistence reliability regression coverage for RC-6/RC-7: concurrent ETO workflow,
 * candidate, budget and session writes share one SQLite file; transient busy/locked errors
 * must wait/retry rather than abort exploration. Rollback must preserve the real cause.
 */
class SqliteConcurrencyPersistenceTest {

    @TempDir
    Path temp;

    @Test
    void concurrentEtoCandidateBudgetAndSessionWritesAreDurableAndConsistent() throws Exception {
        Path dbFile = temp.resolve("concurrent.db");
        SqliteDatabaseManager db = new SqliteDatabaseManager(dbFile);
        new SchemaMigrationService(db).migrate();
        // A second manager over the same file exercises cross-connection WAL/busy behavior.
        SqliteDatabaseManager dbSecond = new SqliteDatabaseManager(dbFile);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        var workspace = workspaces.createWorkspace("concurrency", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "concurrency", workspace.id(), null, null, null, null));
        String sessionId = session.getId();
        SqliteEtoWorkflowService eto = new SqliteEtoWorkflowService(db);
        String workflowId = "wf-concurrent";
        EtoWorkflow wf = eto.createWorkflow(new EtoWorkflow(workflowId, "concurrency",
                "assignment", workspace.id(), sessionId, "fake", "fake-model",
                EtoState.IMPLEMENTING.name(), EtoStage.IMPLEMENTATION.name(), 0, "", "", "",
                "", "{}", "{}", "{}", "", "", "", Instant.now(), Instant.now()));
        assertNotNull(wf);

        SqliteAdaptiveIntelligenceService intelligence =
                new SqliteAdaptiveIntelligenceService(db);
        SqliteCandidateService candidates = new SqliteCandidateService(db);
        SqliteCandidateService candidatesSecond = new SqliteCandidateService(dbSecond);
        SqliteExperienceService experiences = new SqliteExperienceService(db);
        int iterations = 40;
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        CountDownLatch ready = new CountDownLatch(5);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(5);
        ExecutorService executor = Executors.newFixedThreadPool(5);
        Runnable budgetWrites = () -> {
            ready.countDown();
            await(start);
            try {
                String budgetId = "budget-" + sessionId;
                for (int i = 1; i <= iterations; i++) {
                    intelligence.saveBudget(new ExplorationBudget(budgetId, sessionId, 50,
                            2, 1, 1, 16, 80000L, 600L, 85, 0, 0, i, 1, 0, i,
                            i * 100L, i, i * 50L, i * 40L, i * 10L,
                            ExplorationBudget.STATUS_ACTIVE, "", 1000L,
                            1000L + i));
                    intelligence.saveProgress(new ProgressSnapshot("p-" + i, sessionId, i,
                            "fp-" + i, "SUCCESS", "SUCCESS", "PASS", "fh-" + i, 1,
                            List.of("SOURCE_CHANGED"), 0, ProgressSnapshot.ACTION_CONTINUE,
                            "ok", 1000L + i));
                    intelligence.savePlanRevision(new PlanRevision(
                            "plan-" + i, sessionId, workflowId, i, "REVISION",
                            List.of("t1"), List.of("t1", "t2"), "{\"revision\":" + i + "}",
                            1000L + i));
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                done.countDown();
            }
        };
        Runnable candidateWrites = () -> {
            ready.countDown();
            await(start);
            try {
                for (int i = 1; i <= iterations; i++) {
                    String id = "cand-" + i;
                    Candidate candidate = new Candidate(id, sessionId, "proc-" + i, 1, null,
                            null, "Candidate " + i, "approach-" + i, "/tmp/wt-" + i,
                            Candidate.EVALUATED, "PASS: verified " + i, Instant.now(),
                            Instant.now(), "base", "{\"generation\":1}", "[]", 1,
                            "{\"index\":" + i + "}", "{\"modelRequests\":1}",
                            "{\"score\":0.9}", "ACCEPTED", "[]");
                    candidates.record(candidate);
                    candidates.updateDetails(candidate.withStateEvaluation(Candidate.EVALUATED,
                            "PASS: updated " + i));
                    if (i % 5 == 0) {
                        candidatesSecond.updateDetails(candidate.withStateEvaluation(
                                Candidate.EVALUATED, "PASS: second-manager " + i));
                    }
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                done.countDown();
            }
        };
        Runnable etoWrites = () -> {
            ready.countDown();
            await(start);
            try {
                EtoWorkflow current = eto.getWorkflow(workflowId).orElseThrow();
                for (int i = 1; i <= iterations; i++) {
                    current = new EtoWorkflow(workflowId, "concurrency-" + i,
                            "assignment", workspace.id(), sessionId, "fake", "fake-model",
                            EtoState.IMPLEMENTING.name(), EtoStage.IMPLEMENTATION.name(), i,
                            "", "", "", "", "{}", "{\"cycle\":" + i + "}", "{}", "", "", "",
                            current.createdAt(), Instant.now());
                    eto.updateWorkflow(current);
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                done.countDown();
            }
        };
        Runnable experienceWrites = () -> {
            ready.countDown();
            await(start);
            try {
                for (int i = 1; i <= iterations; i++) {
                    experiences.record(new Experience(UUID.randomUUID().toString(),
                            Experience.SUCCESS_PATTERN, "key-" + i, "content-" + i,
                            "evidence", true, true, sessionId, Instant.now(), 0.8,
                            Experience.EVALUATION, Experience.SCOPE_WORKSPACE,
                            workspace.id(), "ARCHITECTURE", "", Experience.STATUS_ACTIVE,
                            "", "hash-" + i, 0, null));
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                done.countDown();
            }
        };
        Runnable sessionWrites = () -> {
            ready.countDown();
            await(start);
            try {
                for (int i = 1; i <= iterations; i++) {
                    sessions.appendMessage(sessionId, MessageRole.SYSTEM, "msg-" + i);
                    sessions.updateMetadata(sessionId, java.util.Map.of("counter",
                            String.valueOf(i)));
                }
            } catch (Throwable t) {
                failures.add(t);
            } finally {
                done.countDown();
            }
        };
        executor.submit(budgetWrites);
        executor.submit(candidateWrites);
        executor.submit(etoWrites);
        executor.submit(experienceWrites);
        executor.submit(sessionWrites);
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(120, TimeUnit.SECONDS),
                "concurrent writers did not complete: " + failures);
        executor.shutdownNow();
        assertTrue(failures.isEmpty(), "concurrent writes failed: " + failures);

        // Durable, consistent state across all writers.
        ExplorationBudget latestBudget = intelligence.latestBudget(sessionId).orElseThrow();
        assertEquals(iterations, latestBudget.usedCandidates());
        assertEquals(iterations * 100L, latestBudget.usedTokens());
        assertEquals(iterations * 50L, latestBudget.usedPromptTokens());
        assertEquals(iterations * 40L, latestBudget.usedCompletionTokens());
        assertEquals(iterations * 10L, latestBudget.usedReasoningTokens());
        assertEquals(iterations, intelligence.progress(sessionId).size());
        assertEquals(iterations, intelligence.planRevisions(sessionId).size());
        assertEquals(iterations, candidates.listBySession(sessionId).size());
        assertEquals(iterations, eto.getWorkflow(workflowId).orElseThrow().cycle());
        assertEquals("concurrency-" + iterations,
                eto.getWorkflow(workflowId).orElseThrow().title());
        assertEquals(iterations, experiences.listScoped(workspace.id(), "ARCHITECTURE",
                null, 200).size());
        assertEquals(iterations, sessions.listMessages(sessionId).size());
        assertEquals(String.valueOf(iterations),
                sessions.getSession(sessionId).orElseThrow().getMetadata().get("counter"));
        dbSecond.close();
    }

    @Test
    void transactionRollbackPreservesCauseAndDoesNotPersistPartialWrites() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("rollback.db"));
        new SchemaMigrationService(db).migrate();
        IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
                db.inTransaction(connection -> {
                    try (Statement s = connection.createStatement()) {
                        s.executeUpdate("INSERT INTO intent_specs(id, session_id, created_at,"
                                + " updated_at) VALUES ('partial','s1',1,1)");
                    }
                    throw new SQLException("forced unique failure");
                }));
        assertNotNull(failure.getMessage());
        assertTrue(failure.getMessage().contains("forced unique failure"),
                "cause must be preserved in diagnostic: " + failure.getMessage());
        assertNotNull(failure.getCause());
        Integer rows = db.query(connection -> {
            try (java.sql.PreparedStatement s = connection.prepareStatement(
                    "SELECT COUNT(*) FROM intent_specs WHERE id='partial'");
                 java.sql.ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        });
        assertEquals(0, rows, "failed transaction must roll back partial insert");
        assertFalse(rows > 0);
    }

    @Test
    void writerWaitsForConcurrentTransactionInsteadOfFailingImmediately() throws Exception {
        Path file = temp.resolve("busy.db");
        SqliteDatabaseManager db = new SqliteDatabaseManager(file);
        new SchemaMigrationService(db).migrate();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (Connection connection = db.open();
                 Statement s = connection.createStatement()) {
                s.execute("BEGIN IMMEDIATE");
                locked.countDown();
                release.await(5, TimeUnit.SECONDS);
                s.execute("ROLLBACK");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        releaser.start();
        long started = System.currentTimeMillis();
        SqliteAdaptiveIntelligenceService intelligence =
                new SqliteAdaptiveIntelligenceService(db);
        intelligence.saveProgress(new ProgressSnapshot("after-lock", "s-busy", 1, "fp",
                "SUCCESS", "SUCCESS", "PASS", "fh", 1, List.of(), 0,
                ProgressSnapshot.ACTION_STOP, "ok", System.currentTimeMillis()));
        long elapsed = System.currentTimeMillis() - started;
        holder.join(5000);
        assertTrue(elapsed >= 150, "writer should wait for lock, elapsed=" + elapsed);
        assertEquals(1, intelligence.progress("s-busy").size());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
