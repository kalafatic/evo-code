package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.ToolCall;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.agent.EngineeringWorkflow;
import eu.kalafatic.evocode.harness.agent.MultiAgentRuntime;
import eu.kalafatic.evocode.harness.agent.SubagentResultIntegrator;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.EditFileTool;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteDelegationService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Workstream E: bounded ARCHITECT -> BUILD -> TESTER -> REVIEWER -> ARCHITECT coordinator
 * with correction cycles, durable delegation evidence, read-only verification roles and
 * no acceptance of failed/empty builds.
 */
class EngineeringWorkflowTest {

    @TempDir
    Path temp;

    private static final class PhaseProvider implements LlmProvider {
        final List<String> phases = new ArrayList<>();
        final Map<String, Integer> calls = new HashMap<>();
        final boolean rejectFirstReview;
        final boolean buildProducesChanges;
        private String lastPhase = "";
        private int phaseCalls;

        PhaseProvider(boolean rejectFirstReview, boolean buildProducesChanges) {
            this.rejectFirstReview = rejectFirstReview;
            this.buildProducesChanges = buildProducesChanges;
        }

        @Override public String providerId() { return "fake"; }
        @Override public String displayName() { return "Phase"; }
        @Override public String baseUrl() { return "fake://phase"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override public ChatResponse complete(ChatRequest request) {
            String text = request.messages().stream()
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + "\n" + b);
            String phase;
            if (text.contains("final engineering decision")) {
                phase = "ARCHITECT-final";
            } else if (text.contains("You are ARCHITECT")) {
                phase = "ARCHITECT-plan";
            } else if (text.contains("You are BUILD")) {
                phase = "BUILD";
            } else if (text.contains("You are TESTER")) {
                phase = "TESTER";
            } else if (text.contains("You are REVIEWER")) {
                phase = "REVIEWER";
            } else {
                phase = "OTHER";
            }
            phases.add(phase);
            if (!phase.equals(lastPhase)) {
                lastPhase = phase;
                phaseCalls = 0;
            }
            int phaseIndex = ++phaseCalls;
            int totalCalls = calls.merge(phase, 1, Integer::sum);
            boolean correctionCycle = text.contains("Correction cycle");
            String response;
            switch (phase) {
                case "ARCHITECT-plan" -> response =
                        "{\"final\":\"PLAN: update project/src/Main.java and add test\"}";
                case "BUILD" -> {
                    if (!buildProducesChanges) {
                        response = "{\"final\":\"nothing changed\"}";
                    } else if (phaseIndex == 1) {
                        String content = correctionCycle
                                ? "package bench; public class Main { "
                                        + "public static int add(int a,int b){return a+b;} "
                                        + "public static int subtract(int a,int b){return a + (-b);} }"
                                : "package bench; public class Main { "
                                        + "public static int add(int a,int b){return a+b;} "
                                        + "public static int subtract(int a,int b){return a-b;} }";
                        response = "{\"tool\":\"write_file\",\"arguments\":{"
                                + "\"path\":\"project/src/Main.java\","
                                + "\"content\":\"" + content + "\"}}";
                    } else {
                        response = correctionCycle
                                ? "{\"final\":\"corrected subtract after review\"}"
                                : "{\"final\":\"implemented subtract with tests\"}";
                    }
                }
                case "TESTER" -> response = "{\"final\":\"TESTS PASS: build and tests succeeded\"}";
                case "REVIEWER" -> {
                    if (rejectFirstReview && totalCalls == 1) {
                        response = "{\"final\":\"{\\\"decision\\\":\\\"REJECT\\\","
                                + "\\\"findings\\\":\\\"missing verification evidence\\\"}\"}";
                    } else {
                        response = "{\"final\":\"{\\\"decision\\\":\\\"ACCEPT\\\","
                                + "\\\"findings\\\":\\\"review accepted\\\"}\"}";
                    }
                }
                case "ARCHITECT-final" -> response =
                        "{\"final\":\"{\\\"decision\\\":\\\"ACCEPT\\\","
                                + "\\\"report\\\":\\\"final acceptance\\\"}\"}";
                default -> response = "{\"final\":\"unexpected phase\"}";
            }
            return new ChatResponse(response, "stop", 16, 4);
        }
    }

    private record Harness(EngineeringWorkflow workflow, SqliteSessionService sessions,
                           SqliteDelegationService delegations, Workspace workspace,
                           Path repoDir, ToolEngine toolEngine, MultiAgentRuntime.Context context,
                           String sessionId) {
    }

    private Harness build(PhaseProvider provider) throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.createDirectories(repoDir.resolve("src"));
        Files.writeString(repoDir.resolve("src/Main.java"),
                "package bench; public class Main { public static int add(int a,int b){return a+b;} }\n");
        git.commit(repoDir, "seed", "T", "t@example.org");
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("wf.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
        Workspace workspace = workspaces.createWorkspace("wf", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ListFilesTool());
        registry.register(new ReadFileTool());
        registry.register(new WriteFileTool());
        registry.register(new EditFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        AgentEngine agentEngine = new AgentEngine(bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        MultiAgentRuntime runtime = new MultiAgentRuntime(providers, router, loop,
                agentEngine, bus, () -> sessions, () -> delegations, () -> toolEngine);
        runtime.setChildTimeoutSeconds(30);
        SubagentResultIntegrator integrator = new SubagentResultIntegrator(
                () -> toolEngine, bus);
        EngineeringWorkflow workflow = new EngineeringWorkflow(runtime, integrator, bus,
                () -> toolEngine);
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "workflow", workspace.id(), "fake", "fake-model", AgentRole.ARCHITECT, null));
        sessions.transition(session.getId(), SessionState.RUNNING);
        String sid = session.getId();
        MultiAgentRuntime.Context context = new MultiAgentRuntime.Context() {
            @Override public eu.kalafatic.evocode.core.model.Session session() {
                return sessions.getSession(sid).orElseThrow();
            }
            @Override public Workspace workspace() { return workspace; }
            @Override public RepositoryOperations repositories() { return ops; }
            @Override public eu.kalafatic.evocode.config.git.GitAccountManager gitAccounts() {
                return null;
            }
            @Override public java.util.function.BooleanSupplier cancellationRequested() {
                return () -> false;
            }
            @Override public String parentRunId() { return "wf-parent-test"; }
        };
        return new Harness(workflow, sessions, delegations, workspace, repoDir, toolEngine,
                context, sid);
    }

    @Test
    void completeWorkflowAcceptsOnlyWithBuildTestsReviewAndArchitectEvidence() throws Exception {
        PhaseProvider provider = new PhaseProvider(false, true);
        Harness h = build(provider);
        var result = h.workflow().run(h.context(), "Add subtract and tests", 2);
        assertTrue(result.accepted(), result.error() + " / " + result.report());
        assertEquals(1, result.cycles());
        assertEquals("ACCEPT", result.decision());
        assertEquals(5, result.phases().size(), result.phases().toString());
        assertTrue(result.producedFiles().stream().anyMatch(p -> p.contains("Main.java")),
                result.producedFiles().toString());
        assertTrue(Files.readString(h.repoDir().resolve("src/Main.java"))
                .contains("subtract"));
        assertTrue(result.report().contains("Architecture plan"));
        assertTrue(result.report().contains("Tester verification"));
        assertTrue(result.report().contains("Reviewer decision"));
        var durable = h.delegations().listByParent("wf-parent-test");
        assertEquals(5, durable.size(), durable.toString());
        assertTrue(durable.stream().allMatch(d -> "COMPLETED".equals(d.state())),
                durable.toString());
        String buildRunId = result.phases().get(1).runId();
        List<ToolCall> writes = h.toolEngine().callsOf(h.sessionId()).stream()
                .filter(c -> c.toolName().equals("write_file")
                        || c.toolName().equals("edit_file"))
                .toList();
        assertFalse(writes.isEmpty());
        assertTrue(writes.stream().allMatch(c -> buildRunId.equals(c.agentRunId())),
                "only BUILD may modify the workspace");
    }

    @Test
    void reviewerRejectionTriggersBoundedCorrectionCycleThenAcceptance() throws Exception {
        PhaseProvider provider = new PhaseProvider(true, true);
        Harness h = build(provider);
        var result = h.workflow().run(h.context(), "Add subtract with review correction", 2);
        assertTrue(result.accepted(), result.error() + " / " + result.report());
        assertEquals(2, result.cycles());
        assertEquals(8, result.phases().size(), result.phases().toString());
        assertTrue(result.phases().stream().anyMatch(p ->
                p.phase().equals("REVIEWER-1") && p.success()
                        && p.summary().contains("REJECT")));
        assertTrue(result.phases().stream().anyMatch(p ->
                p.phase().equals("REVIEWER-2") && p.summary().contains("ACCEPT")));
        assertTrue(Files.readString(h.repoDir().resolve("src/Main.java"))
                .contains("return a + (-b);"), "correction must be applied");
        assertTrue(result.report().contains("Correction cycle") || result.report().contains("corrected")
                        || result.phases().stream().anyMatch(p -> p.phase().equals("ARCHITECT-final-2")));
        assertEquals(8, h.delegations().listByParent("wf-parent-test").size());
    }

    @Test
    void buildWithNoChangesIsRejectedAndNeverAccepted() throws Exception {
        PhaseProvider provider = new PhaseProvider(false, false);
        Harness h = build(provider);
        var result = h.workflow().run(h.context(), "Do nothing", 2);
        assertFalse(result.accepted());
        assertEquals("REJECT", result.decision());
        assertEquals(2, result.phases().size());
        assertTrue("NO_CHANGES".equals(result.error()), String.valueOf(result.error()));
    }
}
