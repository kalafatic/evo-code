package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoStage;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.InvalidStateTransitionException;
import eu.kalafatic.evocode.harness.eto.EtoOrchestrator;
import eu.kalafatic.evocode.harness.eto.EtoResourceManager;
import eu.kalafatic.evocode.harness.eto.EtoTaskExecutor;
import eu.kalafatic.evocode.harness.eto.EtoVerificationRunner;
import eu.kalafatic.evocode.harness.eto.ProcessEtoVerificationRunner;
import eu.kalafatic.evocode.harness.eto.SessionEtoTaskExecutor;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.recovery.EtoRecoveryService;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteEtoWorkflowService;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ETO end-to-end scenarios: workflow lifecycle, clarification gates, discovery,
 * resources, planning, verification, recovery, restart, parallel safety, acceptance.
 */
class EtoOrchestrationTest {

    @TempDir
    Path temp;

    private final class Fixture {
        final Path dataDir;
        final Path root;
        final SqliteDatabaseManager db;
        final SqliteEtoWorkflowService store;
        final InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
        final InMemoryWorkspaceService workspaces;
        final DefaultToolRegistry tools = new DefaultToolRegistry();
        final ExecutionService executions = new ExecutionService();
        final EtoResourceManager resources;
        final Workspace workspace;

        Fixture(String name) throws Exception {
            dataDir = temp.resolve(name + "-data");
            root = temp.resolve(name + "-workspace");
            Files.createDirectories(dataDir);
            Files.createDirectories(root);
            db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
            new SchemaMigrationService(db).migrate();
            store = new SqliteEtoWorkflowService(db);
            workspaces = new InMemoryWorkspaceService(bus);
            workspace = workspaces.createWorkspace(name, WorkspaceMode.LOCAL, root.toString());
            resources = new EtoResourceManager(store, () -> tools, () -> executions, dataDir,
                    900);
        }

        void script(String body) throws Exception {
            Path script = root.resolve("run-tests.sh");
            Files.writeString(script, "#!/bin/bash\nset -e\n" + body + "\n");
            script.toFile().setExecutable(true, false);
        }

        EtoOrchestrator orchestrator(EtoTaskExecutor executor,
                                     EtoVerificationRunner verification) {
            return new EtoOrchestrator(store, () -> workspaces, () -> null, () -> null, bus,
                    resources, executor, verification == null
                    ? new ProcessEtoVerificationRunner(() -> executions, 30) : verification);
        }

        EtoOrchestrator orchestrator(EtoTaskExecutor executor) {
            return orchestrator(executor, null);
        }
    }

    private EtoTaskExecutor writingExecutor(Path root, String file, String content) {
        return (wf, task, plan) -> {
            try {
                Files.writeString(root.resolve(file), content);
                return EtoTaskExecutor.ExecutionResult.ok("wrote " + file, "session-test");
            } catch (Exception e) {
                return EtoTaskExecutor.ExecutionResult.failed(e.toString());
            }
        };
    }

    @Test
    void e2e01ClearAssignmentRunsFullLifecycleAndProducesVerifiedReport() throws Exception {
        Fixture f = new Fixture("e2e01");
        f.script("test -f done.txt && grep -q ok done.txt");
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "done.txt", "ok\n"));
        EtoWorkflow wf = eto.createWorkflow("clear", """
                Implement done.txt containing ok.
                Acceptance criteria:
                - run-tests.sh passes with done.txt containing ok
                """, f.workspace.id(), "", "", false);
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.lastError() + " / "
                + done.blocker());
        assertEquals("COMPLETED", done.completionStatus());
        assertEquals(EtoStage.DELIVERY.name(), done.stage());
        List<EtoRequirement> reqs = eto.requirements(wf.id());
        assertFalse(reqs.isEmpty());
        assertTrue(reqs.stream().anyMatch(r -> "REQ-001".equals(r.id())
                && "MANDATORY".equals(r.classification())));
        List<EtoTask> tasks = eto.tasks(wf.id());
        assertTrue(tasks.stream().anyMatch(t -> "COMPLETED".equals(t.status())));
        assertTrue(tasks.stream().allMatch(t -> !t.dependencies().isEmpty()
                || t.id().equals(tasks.get(0).id())));
        List<EtoTestPlanItem> tests = eto.tests(wf.id());
        assertTrue(tests.stream().anyMatch(t -> "PASSED".equals(t.status())));
        assertTrue(eto.acceptance(wf.id()).stream().allMatch(a ->
                "PASSED".equals(a.status())));
        assertTrue(done.report().contains("Original objective"));
        assertTrue(done.report().contains("Acceptance criteria and evidence"));
        assertTrue(done.report().contains("Resource usage"));
        assertTrue(eto.events(wf.id()).stream().anyMatch(e -> e.contains("STAGE_TRANSITION")));
        assertTrue(eto.resourceLeases(wf.id()).stream().noneMatch(l ->
                EtoResourceLease.ACTIVE.equals(l.state())));
    }

    @Test
    void e2e02BlockingAmbiguityPausesUntilAnsweredThenResumes() throws Exception {
        Fixture f = new Fixture("e2e02");
        f.script("test -f done.txt");
        AtomicInteger calls = new AtomicInteger();
        EtoOrchestrator eto = f.orchestrator((wf, task, plan) -> {
            calls.incrementAndGet();
            try { Files.writeString(f.root.resolve("done.txt"), "ok"); } catch (Exception e) { }
            return EtoTaskExecutor.ExecutionResult.ok("done", "s");
        });
        EtoWorkflow wf = eto.createWorkflow("ambiguous", """
                Implement either REST or GraphQL API.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow paused = eto.run(wf.id(), 50);
        assertEquals(EtoState.WAITING_FOR_USER.name(), paused.state());
        assertEquals(0, calls.get());
        assertTrue(eto.tasks(wf.id()).isEmpty());
        List<EtoClarification> questions = eto.clarifications(wf.id()).stream()
                .filter(c -> c.blocking() && EtoClarification.OPEN.equals(c.status())).toList();
        assertFalse(questions.isEmpty());
        int reqCount = eto.requirements(wf.id()).size();
        EtoWorkflow afterAnswer = eto.answerClarification(wf.id(), questions.get(0).id(),
                "REST");
        assertEquals(EtoState.DISCOVERY.name(), afterAnswer.state());
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        assertEquals(reqCount, eto.requirements(wf.id()).size(), "analysis must be preserved");
        assertEquals(1, calls.get());
    }

    @Test
    void e2e03NonBlockingAmbiguityRecordsAssumptionWithoutInterrupting() throws Exception {
        Fixture f = new Fixture("e2e03");
        f.script("test -f done.txt");
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "done.txt", "ok"));
        EtoWorkflow wf = eto.createWorkflow("nonblocking", """
                Implement internal helper; class name and formatting are unspecified.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        assertTrue(eto.clarifications(wf.id()).stream().anyMatch(c ->
                EtoClarification.KIND_ASSUMPTION.equals(c.kind())
                        && !c.blocking()));
        assertFalse(eto.clarifications(wf.id()).stream().anyMatch(c -> c.blocking()
                && EtoClarification.OPEN.equals(c.status())));
    }

    @Test
    void e2e04ResourceShortageDoesNotFalseAllocateAndIsRecoverable() throws Exception {
        Fixture f = new Fixture("e2e04");
        f.script("test -f done.txt");
        AtomicInteger calls = new AtomicInteger();
        EtoOrchestrator eto = f.orchestrator((wf, task, plan) -> {
            calls.incrementAndGet();
            try { Files.writeString(f.root.resolve("done.txt"), "ok"); } catch (Exception e) { }
            return EtoTaskExecutor.ExecutionResult.ok("done", "s");
        });
        EtoWorkflow wf = eto.createWorkflow("gpu-shortage", """
                Implement GPU inference output.
                Resource: gpu_vram_mb:999999
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow waiting = eto.run(wf.id(), 100);
        assertEquals(EtoState.WAITING_FOR_RESOURCES.name(), waiting.state(), waiting.blocker());
        assertEquals(0, calls.get());
        assertTrue(eto.tasks(wf.id()).isEmpty());
        List<EtoResourceLease> leases = eto.resourceLeases(wf.id());
        assertTrue(leases.stream().anyMatch(l -> EtoResourceLease.DENIED.equals(l.state())
                && l.granted() == 0d && "gpu_vram_mb".equals(l.resourceType())));
        EtoClarification q = eto.clarifications(wf.id()).stream()
                .filter(c -> c.blocking() && EtoClarification.OPEN.equals(c.status()))
                .findFirst().orElseThrow();
        EtoWorkflow answered = eto.answerClarification(wf.id(), q.id(),
                "approve CPU fallback alternative");
        assertEquals(EtoState.RESOURCE_PLANNING.name(), answered.state());
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        assertEquals(1, calls.get());
        assertTrue(eto.resourceLeases(wf.id()).stream().noneMatch(l ->
                "gpu_vram_mb".equals(l.resourceType())
                        && EtoResourceLease.ACTIVE.equals(l.state())));
    }

    @Test
    void e2e05UnavailableToolIsReportedWithoutExecution() throws Exception {
        Fixture f = new Fixture("e2e05");
        f.script("test -f done.txt");
        AtomicInteger calls = new AtomicInteger();
        EtoOrchestrator eto = f.orchestrator((wf, task, plan) -> {
            calls.incrementAndGet();
            return EtoTaskExecutor.ExecutionResult.ok("unexpected", "s");
        });
        EtoWorkflow wf = eto.createWorkflow("missing-tool", """
                Implement tool-based action using tool:definitely_missing_tool.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow waiting = eto.run(wf.id(), 100);
        assertEquals(EtoState.WAITING_FOR_RESOURCES.name(), waiting.state());
        assertEquals(0, calls.get());
        assertTrue(eto.resourceLeases(wf.id()).stream().anyMatch(l ->
                EtoResourceLease.DENIED.equals(l.state())
                        && "tool".equals(l.resourceType())
                        && l.details().contains("definitely_missing_tool")));
        assertTrue(eto.tasks(wf.id()).isEmpty());
    }

    @Test
    void e2e06VerificationFailureCreatesRepairTaskAndCompletesAfterFix() throws Exception {
        Fixture f = new Fixture("e2e06");
        f.script("test -f fixed.txt && grep -q fixed fixed.txt");
        AtomicInteger attempts = new AtomicInteger();
        EtoOrchestrator eto = f.orchestrator((wf, task, plan) -> {
            attempts.incrementAndGet();
            try {
                if (task.id().startsWith("ETO-REPAIR")) {
                    Files.writeString(f.root.resolve("fixed.txt"), "fixed\n");
                } else {
                    Files.writeString(f.root.resolve("wrong.txt"), "wrong\n");
                }
            } catch (Exception e) { return EtoTaskExecutor.ExecutionResult.failed(e.toString()); }
            return EtoTaskExecutor.ExecutionResult.ok("implemented " + task.id(), "s");
        });
        EtoWorkflow wf = eto.createWorkflow("repair", """
                Implement fixed.txt.
                Acceptance criteria:
                - run-tests.sh passes with fixed.txt containing fixed
                """, f.workspace.id(), "", "", false);
        EtoWorkflow done = eto.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        assertTrue(eto.tasks(wf.id()).stream().anyMatch(t -> t.id().startsWith("ETO-REPAIR")
                && "COMPLETED".equals(t.status())));
        assertTrue(eto.tests(wf.id()).stream().anyMatch(t -> "PASSED".equals(t.status())));
        assertTrue(eto.events(wf.id()).stream().anyMatch(e -> e.contains("RECOVERY")));
        assertTrue(eto.acceptance(wf.id()).stream().allMatch(a ->
                EtoAcceptanceCriterion.PASSED.equals(a.status())));
    }

    @Test
    void e2e07WorkflowContinuesAcrossMultipleInvocationsWithoutRepeatingWork()
            throws Exception {
        Fixture f = new Fixture("e2e07");
        f.script("test -f done.txt");
        AtomicInteger calls = new AtomicInteger();
        EtoTaskExecutor executor = (wf, task, plan) -> {
            calls.incrementAndGet();
            try { Files.writeString(f.root.resolve("done.txt"), "ok"); } catch (Exception e) { }
            return EtoTaskExecutor.ExecutionResult.ok("done", "s");
        };
        EtoOrchestrator first = f.orchestrator(executor);
        EtoWorkflow wf = first.createWorkflow("multi-invocation", """
                Implement done.txt.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow partial = first.run(wf.id(), 2);
        assertFalse(EtoState.COMPLETED.name().equals(partial.state()));
        assertTrue(f.store.getWorkflow(wf.id()).isPresent());
        // New orchestrator invocation restores persisted context and continues.
        EtoOrchestrator second = f.orchestrator(executor);
        EtoWorkflow done = second.run(wf.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        assertEquals(1, calls.get(), "completed work must not be repeated");
    }

    @Test
    void e2e08ProcessRestartRecoversWorkflowAndResumesSafeTasks() throws Exception {
        Fixture f = new Fixture("e2e08");
        f.script("test -f a.txt && test -f b.txt");
        AtomicInteger calls = new AtomicInteger();
        EtoTaskExecutor executor = (wf, task, plan) -> {
            calls.incrementAndGet();
            try {
                if (task.id().equals("ETO-IMPL-001")) {
                    Files.writeString(f.root.resolve("a.txt"), "a");
                } else {
                    Files.writeString(f.root.resolve("b.txt"), "b");
                }
            } catch (Exception e) { return EtoTaskExecutor.ExecutionResult.failed(e.toString()); }
            return EtoTaskExecutor.ExecutionResult.ok("done " + task.id(), "s");
        };
        EtoOrchestrator eto = f.orchestrator(executor);
        EtoWorkflow wf = eto.createWorkflow("restart", """
                Implement feature A file.
                Implement feature B file.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow mid = eto.run(wf.id(), 9);
        assertEquals(EtoState.IMPLEMENTING.name(), mid.state(), "expected mid-implementation: "
                + mid.state());
        assertTrue(eto.tasks(wf.id()).stream().anyMatch(t -> "ETO-IMPL-001".equals(t.id())
                && "COMPLETED".equals(t.status())));
        int recovered = new EtoRecoveryService(f.store).recover();
        assertEquals(1, recovered);
        EtoWorkflow paused = f.store.getWorkflow(wf.id()).orElseThrow();
        assertEquals(EtoState.PAUSED.name(), paused.state());
        // New orchestrator after restart resumes safely; completed task is not repeated.
        EtoOrchestrator restarted = f.orchestrator(executor);
        EtoWorkflow done = restarted.resumeAndRun(wf.id());
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        EtoTask first = eto.tasks(wf.id()).stream()
                .filter(t -> "ETO-IMPL-001".equals(t.id())).findFirst().orElseThrow();
        assertEquals(1, first.attempts());
        assertEquals(2, calls.get());
    }

    @Test
    void e2e09ParallelSafeTasksRunConcurrentlyAndConflictingTasksSerialize() throws Exception {
        Fixture f = new Fixture("e2e09");
        f.script("test -f a.txt && test -f b.txt");
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        long[] finishTimes = new long[2];
        AtomicInteger idx = new AtomicInteger();
        EtoTaskExecutor executor = (wf, task, plan) -> {
            if (task.id().startsWith("ETO-PAR")) {
                int active = concurrent.incrementAndGet();
                maxConcurrent.accumulateAndGet(active, Math::max);
                bothStarted.countDown();
                try {
                    bothStarted.await(5, TimeUnit.SECONDS);
                    Files.writeString(f.root.resolve(
                            task.id().endsWith("1") ? "a.txt" : "b.txt"), "ok");
                } catch (Exception e) {
                    return EtoTaskExecutor.ExecutionResult.failed(e.toString());
                } finally {
                    concurrent.decrementAndGet();
                    finishTimes[idx.getAndIncrement()] = System.currentTimeMillis();
                }
                return EtoTaskExecutor.ExecutionResult.ok("parallel " + task.id(), "s");
            }
            return EtoTaskExecutor.ExecutionResult.failed("unexpected task " + task.id());
        };
        EtoOrchestrator eto = f.orchestrator(executor);
        EtoWorkflow wf = eto.createWorkflow("parallel", """
                Implement feature A output.
                Implement feature B output.
                Acceptance criteria:
                - run-tests.sh passes
                """, f.workspace.id(), "", "", false);
        EtoWorkflow ready = eto.run(wf.id(), 7);
        assertEquals(EtoState.READY_FOR_IMPLEMENTATION.name(), ready.state(),
                "state=" + ready.state() + " stage=" + ready.stage());
        List<EtoTask> existing = eto.tasks(wf.id());
        List<String> reqIds = eto.requirements(wf.id()).stream()
                .filter(r -> "MANDATORY".equals(r.classification()))
                .map(EtoRequirement::id).toList();
        List<EtoTask> parallel = new ArrayList<>();
        parallel.add(new EtoTask("ETO-PAR-1", wf.id(), null, "Parallel A", "modA", "BUILD",
                List.of(), List.of(reqIds.get(0)), "repo", List.of("module-a"), "a",
                List.of(), List.of(), List.of(), "LOW", "LOW", "parallel safe", "", "a",
                List.of(), "PENDING", 0, "", "", null, null, Instant.now(), Instant.now()));
        parallel.add(new EtoTask("ETO-PAR-2", wf.id(), null, "Parallel B", "modB", "BUILD",
                List.of(), List.of(reqIds.get(1)), "repo", List.of("module-b"), "b",
                List.of(), List.of(), List.of(), "LOW", "LOW", "parallel safe", "", "b",
                List.of(), "PENDING", 0, "", "", null, null, Instant.now(), Instant.now()));
        assertTrue(eto.canRunInParallel(parallel.get(0), parallel.get(1)));
        EtoTask conflictA = new EtoTask("C1", wf.id(), null, "C1", "", "BUILD", List.of(),
                List.of(), "repo", List.of("shared"), "", List.of(), List.of(), List.of(),
                "LOW", "LOW", "", "", "", List.of(), "PENDING", 0, "", "", null, null,
                Instant.now(), Instant.now());
        EtoTask conflictB = new EtoTask("C2", wf.id(), null, "C2", "", "BUILD", List.of(),
                List.of(), "repo", List.of("shared"), "", List.of(), List.of(), List.of(),
                "LOW", "LOW", "", "", "", List.of(), "PENDING", 0, "", "", null, null,
                Instant.now(), Instant.now());
        assertFalse(eto.canRunInParallel(conflictA, conflictB));
        f.store.replaceTasks(wf.id(), parallel);
        EtoWorkflow running = eto.run(wf.id(), 1);
        assertEquals(EtoState.IMPLEMENTING.name(), running.state());
        // Both tasks execute in the same engine step; they must overlap in time.
        EtoWorkflow verifying = eto.run(wf.id(), 1);
        assertEquals(EtoState.VERIFYING.name(), verifying.state(), verifying.lastError());
        assertEquals(2, maxConcurrent.get());
        EtoWorkflow done = eto.run(wf.id(), 200);
        // Existing tests from the original planner were updated to point at new tasks only
        // if requirement matched; both test items verify run-tests.sh and pass.
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
    }

    @Test
    void invalidStateTransitionsAreRejectedAndTransitionsSurviveNewStore() throws Exception {
        Fixture f = new Fixture("transitions");
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "done.txt", "ok"));
        EtoWorkflow wf = eto.createWorkflow("state-machine", "Implement something.",
                f.workspace.id(), "", "", false);
        // New service instance on the same database sees the persisted workflow.
        SqliteEtoWorkflowService reopened = new SqliteEtoWorkflowService(f.db);
        assertEquals(EtoState.RECEIVED.name(),
                reopened.getWorkflow(wf.id()).orElseThrow().state());
        assertThrows(InvalidStateTransitionException.class, () ->
                reopened.transitionWorkflow(wf.id(), EtoState.COMPLETED, EtoStage.DELIVERY,
                        "invalid direct transition"));
        EtoWorkflow analyzing = reopened.transitionWorkflow(wf.id(),
                EtoState.REQUIREMENTS_ANALYSIS, EtoStage.REQUIREMENTS, "valid transition");
        assertEquals(EtoState.REQUIREMENTS_ANALYSIS.name(), analyzing.state());
        assertTrue(reopened.events(wf.id()).stream().anyMatch(e -> e.contains("STAGE_TRANSITION")));
        assertFalse(EtoState.isValidTransition("COMPLETED", "IMPLEMENTING"));
        assertTrue(EtoState.isValidTransition("RECEIVED", "REQUIREMENTS_ANALYSIS"));
    }

    @Test
    void resourceLeasesAreTrackedConflictedReleasedAndExpiredSafely() throws Exception {
        Fixture f = new Fixture("resources");
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "done.txt", "ok"));
        EtoWorkflow wf = eto.createWorkflow("leases", "Implement something.",
                f.workspace.id(), "", "", false);
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        EtoTask first = new EtoTask("T1", wf.id(), null, "T1", "", "BUILD", List.of(),
                List.of(), "repo", List.of(), "", List.of(), List.of(), List.of(), "LOW",
                "LOW", "", "", "", List.of(), "PENDING", 0, "", "", null, null,
                Instant.now(), Instant.now());
        EtoTask second = new EtoTask("T2", wf.id(), null, "T2", "", "BUILD", List.of(),
                List.of(), "repo", List.of(), "", List.of(), List.of(), List.of(), "LOW",
                "LOW", "", "", "", List.of(), "PENDING", 0, "", "", null, null,
                Instant.now(), Instant.now());
        EtoResourceManager.AllocationResult a = f.resources.allocate(wf, first,
                List.of("cpu:" + cores));
        assertTrue(a.granted(), a.error());
        EtoResourceManager.AllocationResult b = f.resources.allocate(wf, second,
                List.of("cpu:1"));
        assertFalse(b.granted(), "competing workflow must not overcommit CPU");
        assertTrue(eto.resourceLeases(wf.id()).stream().anyMatch(l ->
                EtoResourceLease.DENIED.equals(l.state())));
        f.resources.releaseTaskLeases(wf.id(), "T1");
        EtoResourceManager.AllocationResult c = f.resources.allocate(wf, second,
                List.of("cpu:1"));
        assertTrue(c.granted(), c.error());
        f.resources.releaseTaskLeases(wf.id(), "T2");
        EtoResourceLease expired = new EtoResourceLease("lease-expired", wf.id(), "T3",
                "ram_mb", 1, 1, "MB", EtoResourceLease.ACTIVE,
                Instant.now().minusSeconds(60), Instant.now(), null, "manual expiry fixture");
        f.store.recordLease(expired);
        assertTrue(f.resources.recoverExpiredLeases() >= 1);
        assertTrue(eto.resourceLeases(wf.id()).stream().anyMatch(l ->
                "lease-expired".equals(l.id()) && EtoResourceLease.EXPIRED.equals(l.state())));
    }

    @Test
    void e2e10IncompleteImplementationNeverClaimsCompleted() throws Exception {
        Fixture f = new Fixture("e2e10");
        f.script("test -f never.txt");
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "other.txt", "x"));
        EtoWorkflow wf = eto.createWorkflow("incomplete", """
                Implement never.txt output.
                Acceptance criteria:
                - run-tests.sh passes with never.txt
                """, f.workspace.id(), "", "", false);
        EtoWorkflow ended = eto.run(wf.id(), 300);
        assertFalse(EtoState.COMPLETED.name().equals(ended.state()));
        assertEquals("PARTIALLY_COMPLETED", ended.completionStatus());
        assertEquals(EtoState.BLOCKED.name(), ended.state());
        assertTrue(eto.acceptance(wf.id()).stream().anyMatch(a ->
                EtoAcceptanceCriterion.FAILED.equals(a.status())));
        assertTrue(ended.report().contains("PARTIALLY_COMPLETED"));
        assertTrue(ended.report().contains("Recommended next action"));
    }

    @Test
    void workflowPressureAndPlanRevisionsArePersistedAndPreserveHistory() throws Exception {
        Fixture f = new Fixture("adaptive-eto");
        var intelligence = new SqliteAdaptiveIntelligenceService(f.db);
        EtoOrchestrator eto = f.orchestrator(writingExecutor(f.root, "done.txt", "ok"),
                (wf, task, test, ws) -> new EtoVerificationRunner.VerificationResult(
                        "PASSED", true, "verified"));
        eto.setIntelligenceSupplier(() -> intelligence);
        EtoWorkflow wf = eto.createWorkflow("adaptive-eto", """
                Implement the verified greeting output.
                Acceptance criteria:
                - the verified output exists
                """, f.workspace.id(), "", "", false, 100);
        assertTrue(wf.planJson().contains("\"evolutionPressure\":100"), wf.planJson());
        EtoWorkflow done = eto.run(wf.id(), 100);
        assertEquals(EtoState.COMPLETED.name(), done.state(),
                done.blocker() + " / " + done.lastError());
        var revisions = intelligence.planRevisions(wf.id());
        assertFalse(revisions.isEmpty(), "ETO plan revision must be persisted");
        assertEquals("INITIAL", revisions.get(0).reason());
        assertFalse(revisions.get(0).taskIds().isEmpty());
        assertTrue(done.planJson().contains("planRevision"), done.planJson());
        assertTrue(done.planJson().contains("planTasks"), done.planJson());
    }
}
