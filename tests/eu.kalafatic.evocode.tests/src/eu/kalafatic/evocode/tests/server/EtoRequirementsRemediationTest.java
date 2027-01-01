package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoRequirementClass;
import eu.kalafatic.evocode.core.eto.EtoState;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.Message;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.eto.EtoOrchestrator;
import eu.kalafatic.evocode.harness.eto.EtoPlanner;
import eu.kalafatic.evocode.harness.eto.EtoRequirementsEngine;
import eu.kalafatic.evocode.harness.eto.EtoResourceManager;
import eu.kalafatic.evocode.harness.eto.EtoTaskExecutor;
import eu.kalafatic.evocode.harness.eto.EtoVerificationRunner;
import eu.kalafatic.evocode.harness.eto.SessionEtoTaskExecutor;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteEtoWorkflowService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the Qwen3.8 ETO requirements-classification and
 * session-isolation defects: imperative requirements with conditional clauses stay
 * mandatory, excluded/optional/informational lines never become implementation work,
 * and every ETO task executes in its own isolated session.
 */
class EtoRequirementsRemediationTest {

    @TempDir
    Path temp;

    private final EtoRequirementsEngine engine = new EtoRequirementsEngine();
    private final EtoPlanner planner = new EtoPlanner();

    private static final String DISCOVERY = "{\"repository\":\"repo\","
            + "\"buildCommand\":\"mvn -B compile\",\"testCommand\":\"mvn -B test\","
            + "\"modules\":[],\"tools\":[\"shell\"]}";

    private static final String MULTI_REQUIREMENT = """
            Fix NumberUtils.sumInclusive in src/main/java/bench/NumberUtils.java so it returns
            the sum of every integer from start through end inclusive and returns 0 when start > end.
            Do not modify existing test files.
            Acceptance criteria:
            - mvn test passes with the existing tests unchanged.
            - sumInclusive returns the correct inclusive sum for positive, negative and single-value ranges.
            """;

    private static EtoWorkflow workflow(String assignment, String workspaceId) {
        EtoWorkflow wf = new EtoWorkflow(null, "requirements", assignment, workspaceId, "", null,
                null, EtoState.RECEIVED.name(), null, 0, "", "", "", "", "{}", "{}", "{}",
                "", "", "", null, null);
        return new EtoWorkflow("wf-req-test", wf.title(), wf.assignment(), wf.workspaceId(),
                wf.sessionId(), wf.providerId(), wf.modelId(), wf.state(), wf.stage(),
                wf.cycle(), wf.completionStatus(), wf.report(), wf.businessAnalysis(),
                wf.technicalDesign(), wf.discoveryJson(), wf.planJson(), wf.resourcePlanJson(),
                wf.currentTaskId(), wf.blocker(), wf.lastError(), wf.createdAt(),
                wf.updatedAt());
    }

    @Test
    void imperativeRequirementContainingWhenClauseStaysMandatory() {
        var result = engine.analyze("wf-1", MULTI_REQUIREMENT, "ws-1");
        EtoRequirement first = result.requirements().get(0);
        assertEquals(EtoRequirementClass.MANDATORY.name(), first.classification(),
                "an imperative fix line with a 'when start > end' clause is mandatory");
        assertFalse(first.acceptanceCriterion().isBlank());
    }

    @Test
    void leadingWhenRequirementRemainsConditional() {
        var result = engine.analyze("wf-2",
                "When the cache is configured, emit a debug counter.\n"
                        + "Acceptance criteria:\n- counter appears", "ws-1");
        assertEquals(EtoRequirementClass.CONDITIONAL.name(),
                result.requirements().get(0).classification());
    }

    @Test
    void leadingIfRequirementRemainsConditional() {
        var result = engine.analyze("wf-3",
                "If the feature flag is enabled, write the audit record.\n"
                        + "Acceptance criteria:\n- audit record exists", "ws-1");
        assertEquals(EtoRequirementClass.CONDITIONAL.name(),
                result.requirements().get(0).classification());
    }

    @Test
    void architectureDecisionAndRefactorImperativesRemainMandatory() {
        String assignment = "Compare at least two architectural alternatives, record the "
                + "trade-offs and chosen decision in docs/architecture-decision.md, then refactor "
                + "the duplicated calculation into one shared helper while preserving the public APIs.\n"
                + "Do not change existing tests or add dependencies.\n"
                + "Acceptance criteria:\n"
                + "- mvn test passes with existing tests unchanged.\n"
                + "- docs/architecture-decision.md compares at least two alternatives.\n";
        var analyzed = engine.analyze("wf-arch", assignment, "ws-1");
        assertEquals(EtoRequirementClass.MANDATORY.name(),
                analyzed.requirements().get(0).classification(), analyzed.requirements().toString());
        var plan = planner.plan(workflow(assignment, "ws-1"), analyzed.requirements(),
                analyzed.acceptanceCriteria(), DISCOVERY, List.of());
        assertEquals(1, plan.tasks().size(),
                "an imperative architecture/refactor assignment must produce an implementation task");
        assertEquals(List.of("REQ-001"), plan.tasks().get(0).requirementIds());
    }

    @Test
    void excludedConstraintIsNotPlannedAsImplementationTask() {
        var analyzed = engine.analyze("wf-4", MULTI_REQUIREMENT, "ws-1");
        EtoRequirement excluded = analyzed.requirements().stream()
                .filter(r -> r.description().contains("Do not modify"))
                .findFirst().orElseThrow();
        assertEquals(EtoRequirementClass.EXCLUDED.name(), excluded.classification());

        EtoWorkflow wf = workflow(MULTI_REQUIREMENT, "ws-1");
        var plan = planner.plan(wf, analyzed.requirements(), analyzed.acceptanceCriteria(),
                DISCOVERY, List.of());
        assertEquals(1, plan.tasks().size(), "only REQ-001 is implementable");
        assertEquals(List.of("REQ-001"), plan.tasks().get(0).requirementIds());
        assertFalse(plan.tasks().stream().anyMatch(t -> t.requirementIds().contains(excluded.id())));
        assertFalse(plan.tests().stream().anyMatch(t -> t.requirementId().equals(excluded.id())));
        assertFalse(plan.acceptance().stream().anyMatch(a -> a.requirementId().equals(excluded.id())));
    }

    @Test
    void multiRequirementPlanCreatesOnlyMandatoryTasksInOrder() {
        String assignment = """
                Fix the inclusive range calculation in NumberUtils.
                Add a deterministic test for the inclusive range boundary.
                Do not modify existing test files.
                Acceptance criteria:
                - mvn test passes
                """;
        var analyzed = engine.analyze("wf-5", assignment, "ws-1");
        List<EtoRequirement> mandatory = analyzed.requirements().stream()
                .filter(r -> EtoRequirementClass.MANDATORY.name().equals(r.classification()))
                .toList();
        assertEquals(2, mandatory.size(), analyzed.requirements().toString());

        var plan = planner.plan(workflow(assignment, "ws-1"), analyzed.requirements(),
                analyzed.acceptanceCriteria(), DISCOVERY, List.of());
        assertEquals(2, plan.tasks().size());
        assertEquals("ETO-IMPL-001", plan.tasks().get(0).id());
        assertEquals("ETO-IMPL-002", plan.tasks().get(1).id());
        assertTrue(plan.tasks().get(0).dependencies().isEmpty());
        assertEquals(List.of("ETO-IMPL-001"), plan.tasks().get(1).dependencies());
        assertEquals(List.of("REQ-001"), plan.tasks().get(0).requirementIds());
        assertEquals(List.of("REQ-002"), plan.tasks().get(1).requirementIds());
        assertEquals(2, plan.tests().size());
        assertEquals(2, plan.acceptance().size());
    }

    @Test
    void excludedOptionalInformationalAreClassifiedAndNeverPlanned() {
        String assignment = """
                Implement the new report exporter.
                Optional: add a pretty-print flag.
                Note: this module is maintained by the platform team.
                Do not touch the legacy importer.
                Acceptance criteria:
                - mvn test passes
                """;
        var analyzed = engine.analyze("wf-6", assignment, "ws-1");
        assertEquals(EtoRequirementClass.MANDATORY.name(), analyzed.requirements().get(0).classification());
        assertEquals(EtoRequirementClass.OPTIONAL.name(), analyzed.requirements().get(1).classification());
        assertEquals(EtoRequirementClass.INFORMATIONAL.name(), analyzed.requirements().get(2).classification());
        assertEquals(EtoRequirementClass.EXCLUDED.name(), analyzed.requirements().get(3).classification());

        var plan = planner.plan(workflow(assignment, "ws-1"), analyzed.requirements(),
                analyzed.acceptanceCriteria(), DISCOVERY, List.of());
        assertEquals(1, plan.tasks().size());
        assertEquals(List.of("REQ-001"), plan.tasks().get(0).requirementIds());
    }

    @Test
    void plannerFallsBackToConditionalOnlyWhenNoMandatoryExists() {
        String assignment = "If the cache is enabled, log the cache hit ratio.\n"
                + "Do not modify the cache implementation.\nAcceptance criteria:\n- log entry exists";
        var analyzed = engine.analyze("wf-7", assignment, "ws-1");
        var plan = planner.plan(workflow(assignment, "ws-8"), analyzed.requirements(),
                analyzed.acceptanceCriteria(), DISCOVERY, List.of());
        assertEquals(1, plan.tasks().size(), plan.tasks().toString());
        assertEquals(List.of("REQ-001"), plan.tasks().get(0).requirementIds());
        assertFalse(plan.tasks().get(0).requirementIds().contains("REQ-002"));
    }

    @Test
    void excludedRequirementProducesNoAcceptanceCriterionOrTraceability() {
        var analyzed = engine.analyze("wf-9", MULTI_REQUIREMENT, "ws-1");
        var plan = planner.plan(workflow(MULTI_REQUIREMENT, "ws-1"), analyzed.requirements(),
                analyzed.acceptanceCriteria(), DISCOVERY, List.of());
        EtoAcceptanceCriterion criterion = plan.acceptance().stream()
                .filter(a -> a.requirementId().equals("REQ-002")).findFirst().orElse(null);
        assertEquals(null, criterion);
        EtoTestPlanItem test = plan.tests().stream()
                .filter(t -> t.requirementId().equals("REQ-002")).findFirst().orElse(null);
        assertEquals(null, test);
        assertTrue(plan.tasks().stream().allMatch(t -> !t.id().equals("ETO-IMPL-002")));
    }

    @Test
    void sessionTaskExecutorNeverReusesWorkflowSessionId() throws Exception {
        SessionFixture f = new SessionFixture(temp);
        EtoTask task1 = task("ETO-IMPL-001", "REQ-001", "first bounded task");
        EtoTask task2 = task("ETO-IMPL-002", "REQ-002", "second bounded task");
        EtoWorkflow wf = newWorkflow("session", "assignment", f.workspace.id());
        var first = f.taskExecutor.execute(wf, task1, List.of(task1, task2));
        assertTrue(first.success(), first.error());
        assertFalse(first.sessionId().isBlank());
        // Simulate a workflow already carrying the first session id.
        EtoWorkflow reused = new EtoWorkflow(wf.id(), wf.title(), wf.assignment(),
                wf.workspaceId(), first.sessionId(), wf.providerId(), wf.modelId(),
                wf.state(), wf.stage(), wf.cycle(), wf.completionStatus(), wf.report(),
                wf.businessAnalysis(), wf.technicalDesign(), wf.discoveryJson(),
                wf.planJson(), wf.resourcePlanJson(), wf.currentTaskId(), wf.blocker(),
                wf.lastError(), wf.createdAt(), wf.updatedAt());
        var second = f.taskExecutor.execute(reused, task2, List.of(task1, task2));
        assertTrue(second.success(), second.error());
        assertFalse(first.sessionId().equals(second.sessionId()),
                "a second ETO task must not reuse the first task session");
        assertEquals(2, f.sessions.listSessions(f.workspace.id()).size());
    }

    @Test
    void concurrentTasksGetDistinctIsolatedSessions() throws Exception {
        SessionFixture f = new SessionFixture(temp);
        EtoTask task1 = task("ETO-IMPL-001", "REQ-001", "concurrent task one");
        EtoTask task2 = task("ETO-IMPL-002", "REQ-002", "concurrent task two");
        EtoWorkflow wf = newWorkflow("concurrent", "assignment", f.workspace.id());
        CompletableFuture<EtoTaskExecutor.ExecutionResult> a = CompletableFuture.supplyAsync(
                () -> f.taskExecutor.execute(wf, task1, List.of(task1, task2)));
        CompletableFuture<EtoTaskExecutor.ExecutionResult> b = CompletableFuture.supplyAsync(
                () -> f.taskExecutor.execute(wf, task2, List.of(task1, task2)));
        var r1 = a.join();
        var r2 = b.join();
        assertTrue(r1.success(), r1.error());
        assertTrue(r2.success(), r2.error());
        assertFalse(r1.sessionId().equals(r2.sessionId()));
        assertEquals(2, f.sessions.listSessions(f.workspace.id()).size());
    }

    @Test
    void multiRequirementWorkflowRunsTwoTasksInIsolatedSessionsAndCompletes() throws Exception {
        SessionFixture f = new SessionFixture(temp);
        String assignment = """
                Fix the inclusive range calculation in NumberUtils.
                Add a deterministic test for the inclusive range boundary.
                Do not modify existing test files.
                Acceptance criteria:
                - mvn test passes
                """;
        EtoWorkflow created = f.orchestrator.createWorkflow("multi", assignment,
                f.workspace.id(), "fake", "fake-model", false);
        EtoWorkflow done = f.orchestrator.run(created.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(),
                done.blocker() + " / " + done.lastError());
        List<EtoTask> tasks = f.store.tasks(created.id());
        assertEquals(2, tasks.size(), tasks.toString());
        assertTrue(tasks.stream().allMatch(t -> "COMPLETED".equals(t.status())), tasks.toString());

        List<Session> sessions = f.sessions.listSessions(f.workspace.id());
        assertEquals(2, sessions.size(), "each ETO task must have its own session");
        Set<String> sessionIds = sessions.stream().map(Session::getId).collect(Collectors.toSet());
        assertTrue(sessionIds.contains(done.sessionId()),
                "workflow must reference a real task session: " + sessionIds);
        for (Session session : sessions) {
            List<Message> userMessages = f.sessions.listMessages(session.getId()).stream()
                    .filter(m -> m.role() == MessageRole.USER).toList();
            assertEquals(1, userMessages.size(), "session must contain only its own task prompt");
            String prompt = userMessages.get(0).content();
            assertTrue(prompt.contains("ETO-IMPL-001") || prompt.contains("ETO-IMPL-002"));
            assertFalse(prompt.contains("ETO-IMPL-001") && prompt.contains("ETO-IMPL-002"),
                    "task prompt must not be contaminated with another task");
        }
    }

    @Test
    void workflowSessionIdIsUpdatedToTheLatestRealTaskSession() throws Exception {
        SessionFixture f = new SessionFixture(temp);
        EtoWorkflow created = f.orchestrator.createWorkflow("session-ref",
                MULTI_REQUIREMENT, f.workspace.id(), "fake", "fake-model", false);
        EtoWorkflow done = f.orchestrator.run(created.id(), 200);
        assertEquals(EtoState.COMPLETED.name(), done.state(), done.blocker());
        Session referenced = f.sessions.getSession(done.sessionId()).orElse(null);
        assertNotNull(referenced, "workflow session id must resolve to a real session");
        assertTrue(f.sessions.listMessages(referenced.getId()).stream()
                .anyMatch(m -> m.role() == MessageRole.USER
                        && m.content().contains("ETO ENGINEERING TASK")));
    }

    @Test
    void taskSessionsAreScopedByTaskMetadataAndHaveNoSharedHistory() throws Exception {
        SessionFixture f = new SessionFixture(temp);
        EtoTask task1 = task("ETO-IMPL-001", "REQ-001", "metadata task one");
        EtoWorkflow wf = newWorkflow("metadata", "assignment", f.workspace.id());
        var first = f.taskExecutor.execute(wf, task1, List.of(task1));
        assertTrue(first.success(), first.error());
        Session session = f.sessions.getSession(first.sessionId()).orElseThrow();
        assertEquals(wf.id(), session.getMetadata().get("etoWorkflowId"));
        assertEquals("ETO-IMPL-001", session.getMetadata().get("etoTaskId"));
        assertEquals("task-isolated", session.getMetadata().get("etoSessionScope"));
        assertTrue(session.getTitle().contains("ETO-IMPL-001"));
    }

    private static EtoWorkflow newWorkflow(String title, String assignment,
                                           String workspaceId) {
        return new EtoWorkflow("wf-" + title, title, assignment, workspaceId, "", "fake",
                "fake-model", EtoState.IMPLEMENTING.name(), null, 0, "", "", "", "", "{}",
                "{}", "{}", "", "", "", null, null);
    }

    private static EtoTask task(String id, String reqId, String description) {
        return new EtoTask(id, "wf-session-test", null, "Task " + id, description, "BUILD",
                List.of(), List.of(reqId), "repo", List.of(), description, List.of("shell"),
                List.of("java-25"), List.of(), "MEDIUM", "MEDIUM",
                "Incremental implementation", "mvn -B test", "mvn -B test passes",
                List.of("Source change"), "PENDING", 0, "", "", null, null, null, null);
    }

    /** Minimal real SessionExecutor/ETO wiring with a deterministic fake provider. */
    private static final class SessionFixture {
        final InMemoryWorkspaceService workspaces;
        final InMemorySessionService sessions;
        final Workspace workspace;
        final SqliteEtoWorkflowService store;
        final SessionEtoTaskExecutor taskExecutor;
        final EtoOrchestrator orchestrator;

        SessionFixture(Path temp) throws Exception {
            Path dataDir = temp.resolve("eto-data-" + System.nanoTime());
            Path root = temp.resolve("eto-ws-" + System.nanoTime());
            Files.createDirectories(dataDir);
            Files.createDirectories(root);
            Files.writeString(root.resolve("README.md"), "# ETO remediation\n");
            SqliteDatabaseManager db = new SqliteDatabaseManager(dataDir.resolve("evo-code.db"));
            new SchemaMigrationService(db).migrate();
            store = new SqliteEtoWorkflowService(db);
            InMemoryEventBus bus = new InMemoryEventBus(null, t -> { });
            workspaces = new InMemoryWorkspaceService(bus);
            workspace = workspaces.createWorkspace("eto-remediation", WorkspaceMode.LOCAL,
                    root.toString());
            JGitEngine git = new JGitEngine();
            RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
            RepositoryOperations operations = new RepositoryOperations(git, wm::repositoryDir);
            sessions = new InMemorySessionService(bus, workspaces);
            DefaultToolRegistry registry = new DefaultToolRegistry();
            ToolEngine toolEngine = new ToolEngine(registry, bus);
            FakeProviderRegistry providers = new FakeProviderRegistry();
            ExecutionService executions = new ExecutionService();
            AgentEngine agentEngine = new AgentEngine(bus);
            ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                    registry, new ContextEngine(operations), sessions);
            ChangeManager changes = new ChangeManager(operations, toolEngine);
            SessionExecutor executor = new SessionExecutor(() -> sessions, () -> workspaces,
                    () -> new InMemoryReviewService(), providers, new DefaultModelRouter(),
                    operations, null, agentEngine, loop, changes, bus);
            EtoResourceManager resources = new EtoResourceManager(store, () -> registry,
                    () -> executions, dataDir, 900);
            taskExecutor = new SessionEtoTaskExecutor(() -> sessions, () -> executor, 30);
            EtoVerificationRunner verification = (wf, task, test, ws) ->
                    new EtoVerificationRunner.VerificationResult("PASSED", true,
                            "independent verification passed");
            orchestrator = new EtoOrchestrator(store, () -> workspaces, () -> sessions,
                    () -> executor, bus, resources, taskExecutor, verification);
        }
    }

    private static final class FakeProviderRegistry implements ProviderRegistry {
        private final AtomicInteger calls = new AtomicInteger();
        private final LlmProvider provider = new LlmProvider() {
            @Override public String providerId() { return "fake"; }
            @Override public String displayName() { return "Fake"; }
            @Override public String baseUrl() { return "fake://eto"; }
            @Override public boolean isLocal() { return true; }
            @Override public List<ModelDefinition> listModels() {
                return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true,
                        0, "", true, Set.of("completion")));
            }
            @Override public ConnectionTestResult testConnection() {
                return ConnectionTestResult.ok("fake");
            }
            @Override public ChatResponse complete(ChatRequest request) {
                calls.incrementAndGet();
                return new ChatResponse("eto task completed " + calls.get(), "stop", 4, 3);
            }
        };

        @Override public void register(LlmProvider p) { }
        @Override public void unregister(String providerId) { }
        @Override public List<LlmProvider> providers() { return List.of(provider); }
        @Override public Optional<LlmProvider> find(String providerId) {
            return "fake".equals(providerId) ? Optional.of(provider) : Optional.empty();
        }
        @Override public List<ModelDefinition> listModels(String providerId) {
            return provider.listModels();
        }
        @Override public List<ModelDefinition> listAllModels() { return provider.listModels(); }
        @Override public ConnectionTestResult testConnection(String providerId) {
            return ConnectionTestResult.ok("fake");
        }
        @Override public ChatResponse complete(String providerId, ChatRequest request) {
            return provider.complete(request);
        }
    }
}
