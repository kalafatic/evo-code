package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.git.GitAccountManager;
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
import eu.kalafatic.evocode.core.model.Session;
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
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.DelegateTaskTool;
import eu.kalafatic.evocode.harness.tools.EditFileTool;
import eu.kalafatic.evocode.harness.tools.ListFilesTool;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.harness.tools.RunEngineeringWorkflowTool;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for multi-agent role enforcement and delegated change
 * attribution: read-only roles cannot delegate writable children, nested delegation
 * remains depth-bounded, and workspace changes made by delegated descendants are
 * attributed to the owning top-level phase for workflow acceptance.
 */
class MultiAgentRoleAndAttributionRemediationTest {

    @TempDir
    Path temp;

    private record Setup(DefaultProviderRegistry providers, DefaultModelRouter router,
                         ToolEngine toolEngine, AgentEngine agentEngine,
                         InMemoryEventBus bus, SqliteSessionService sessions,
                         SqliteDelegationService delegations, Workspace workspace,
                         RepositoryOperations ops, Path repoDir,
                         ToolCallingAgentLoop loop, MultiAgentRuntime runtime,
                         SubagentResultIntegrator integrator,
                         EngineeringWorkflow workflow) {
    }

    private Setup setUp() throws Exception {
        Path root = temp.resolve("ws-" + System.nanoTime());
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
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("ra-" + System.nanoTime()
                + ".db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteDelegationService delegations = new SqliteDelegationService(db);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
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
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine,
                registry, new ContextEngine(ops), sessions);
        MultiAgentRuntime runtime = new MultiAgentRuntime(providers, router, loop,
                agentEngine, bus, () -> sessions, () -> delegations, () -> toolEngine);
        runtime.setChildTimeoutSeconds(30);
        SubagentResultIntegrator integrator = new SubagentResultIntegrator(
                () -> toolEngine, bus, () -> delegations);
        EngineeringWorkflow workflow = new EngineeringWorkflow(runtime, integrator, bus,
                () -> toolEngine);
        registry.register(new DelegateTaskTool(runtime, integrator));
        registry.register(new RunEngineeringWorkflowTool(workflow));
        return new Setup(providers, router, toolEngine, agentEngine, bus, sessions,
                delegations, workspace, ops, repoDir, loop, runtime, integrator, workflow);
    }

    private MultiAgentRuntime.Context context(Setup s, String sessionId) {
        return new MultiAgentRuntime.Context() {
            @Override public Session session() {
                return s.sessions().getSession(sessionId).orElseThrow();
            }
            @Override public Workspace workspace() { return s.workspace(); }
            @Override public RepositoryOperations repositories() { return s.ops(); }
            @Override public GitAccountManager gitAccounts() { return null; }
            @Override public java.util.function.BooleanSupplier cancellationRequested() {
                return () -> false;
            }
            @Override public String parentRunId() { return "parent-run"; }
        };
    }

    private String newRunningSession(Setup s, String title) {
        var session = s.sessions().createSession(new SessionService.CreateSessionRequest(
                title, s.workspace().id(), "fake", "fake-model", AgentRole.MAIN, null));
        s.sessions().transition(session.getId(), SessionState.RUNNING);
        return session.getId();
    }

    private static final class ResponderProvider implements LlmProvider {
        private final String id;
        private final BiFunction<String, Integer, String> responder;
        private final Map<String, Integer> calls = new ConcurrentHashMap<>();
        private final List<String> observedKeys = new ArrayList<>();
        private final List<ChatRequest> requests = new ArrayList<>();

        ResponderProvider(String id, BiFunction<String, Integer, String> responder) {
            this.id = id;
            this.responder = responder;
        }

        @Override public String providerId() { return id; }
        @Override public String displayName() { return "Responder " + id; }
        @Override public String baseUrl() { return "fake://" + id; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", id, 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }

        @Override public synchronized ChatResponse complete(ChatRequest request) {
            requests.add(request);
            String text = request.messages().stream()
                    .map(m -> m.content() == null ? "" : m.content())
                    .reduce("", (a, b) -> a + "\n" + b);
            String key = detectKey(text);
            observedKeys.add(key);
            int call = calls.merge(key, 1, Integer::sum);
            String response = responder.apply(key, call);
            return new ChatResponse(response, "stop", 8, 4);
        }

        private static String detectKey(String text) {
            if (text.contains("final engineering decision")) return "ARCHF";
            if (text.contains("DELEGATED TASK (ARCHITECT)")) return "ARCH";
            if (text.contains("DELEGATED TASK (TESTER)")) return "TESTER";
            if (text.contains("DELEGATED TASK (REVIEWER)")) return "REVIEWER";
            if (text.contains("DELEGATED TASK (BUILD)")) return "BUILD";
            if (text.contains("DELEGATED TASK (MAIN)")) return "MAIN";
            if (text.contains("DELEGATED TASK (ANALYZER)")) return "ANALYZER";
            if (text.contains("You are ARCHITECT")) return "ARCH";
            if (text.contains("You are BUILD")) return "BUILD";
            if (text.contains("You are TESTER")) return "TESTER";
            if (text.contains("You are REVIEWER")) return "REVIEWER";
            return "OTHER";
        }

        List<String> observedKeys() {
            return List.copyOf(observedKeys);
        }

        List<ChatRequest> requests() {
            return List.copyOf(requests);
        }
    }

    private static String tool(String name, String argsJson) {
        return "{\"tool\":\"" + name + "\",\"arguments\":" + argsJson + "}";
    }

    private static String finalText(String text) {
        return "{\"final\":\"" + text.replace("\"", "\\\"") + "\"}";
    }

    private static final String DELEGATE_WRITE_MAIN = tool("delegate_task",
            "{\"task\":\"write the implementation via delegated child\",\"role\":\"MAIN\"}");

    @Test
    void readOnlyArchitectCannotDelegateWritableChild() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> {
            if ("ARCH".equals(key)) {
                return call == 1 ? DELEGATE_WRITE_MAIN : finalText("plan complete");
            }
            if ("MAIN".equals(key)) {
                return call == 1 ? tool("write_file",
                        "{\"path\":\"project/src/Forbidden.java\",\"content\":\"class Forbidden {}\"}")
                        : finalText("child wrote");
            }
            return finalText("unexpected");
        }));
        String sid = newRunningSession(s, "arch-delegate");
        var results = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("arch",
                "plan the fix", AgentRole.ARCHITECT, "fake", "fake-model", List.of(), List.of())),
                context(s, sid));
        assertTrue(results.get(0).success(), results.toString());
        assertFalse(Files.exists(s.repoDir().resolve("src/Forbidden.java")),
                "ARCHITECT delegation must not create writable child changes");
        assertTrue(s.toolEngine().callsOf(sid).stream().anyMatch(c ->
                "delegate_task".equals(c.toolName()) && c.errorMessage() != null
                        && c.errorMessage().contains("read-only")), "delegation must be rejected");
    }

    @Test
    void readOnlyTesterAndReviewerCannotDelegate() throws Exception {
        Setup s = setUp();
        ResponderProvider provider = new ResponderProvider("fake", (key, call) -> {
            if ("TESTER".equals(key) || "REVIEWER".equals(key)) {
                return call == 1 ? DELEGATE_WRITE_MAIN : finalText("done");
            }
            if ("MAIN".equals(key)) {
                return call == 1 ? tool("write_file",
                        "{\"path\":\"project/src/Forbidden-MAIN.java\","
                                + "\"content\":\"class F {}\"}")
                        : finalText("child wrote");
            }
            return finalText("unexpected");
        });
        s.providers().register(provider);
        for (AgentRole role : List.of(AgentRole.TESTER, AgentRole.REVIEWER)) {
            String sid = newRunningSession(s, "ro-delegate-" + role);
            var results = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("ro",
                    "verify", role, "fake", "fake-model", List.of(), List.of())),
                    context(s, sid));
            assertTrue(results.get(0).success(), results.toString());
            assertFalse(Files.exists(s.repoDir().resolve("src/Forbidden-MAIN.java")),
                    role + " must not delegate a writable child");
            assertFalse(provider.observedKeys().contains("MAIN"),
                    role + " child must never be spawned as MAIN");
            ChatRequest first = provider.requests().stream()
                    .filter(r -> r.messages().stream().anyMatch(m ->
                            m.content() != null && m.content().contains("DELEGATED TASK (" + role + ")")))
                    .findFirst().orElseThrow();
            assertTrue(first.tools().stream().noneMatch(t -> t.name().equals("delegate_task")),
                    role + " must not be advertised delegate_task");
        }
    }

    @Test
    void readOnlyArchitectCannotWriteFileDirectly() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> {
            if ("ARCH".equals(key)) {
                return call == 1 ? tool("write_file",
                        "{\"path\":\"project/src/ArchWrite.java\",\"content\":\"class A {}\"}")
                        : finalText("plan complete");
            }
            return finalText("unexpected");
        }));
        String sid = newRunningSession(s, "arch-write");
        var results = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("arch",
                "plan", AgentRole.ARCHITECT, "fake", "fake-model", List.of(), List.of())),
                context(s, sid));
        assertFalse(results.get(0).success(), "blocked mutation must not be counted as success");
        assertFalse(Files.exists(s.repoDir().resolve("src/ArchWrite.java")));
        assertTrue(s.toolEngine().callsOf(sid).stream().anyMatch(c ->
                "write_file".equals(c.toolName()) && c.errorMessage() != null
                        && c.errorMessage().contains("read-only")));
    }

    @Test
    void delegateTaskToolRejectsReadOnlyContextEvenIfAllowedFlagIsTrue() throws Exception {
        Setup s = setUp();
        Session session = s.sessions().getSession(newRunningSession(s, "direct-tool"))
                .orElseThrow();
        ToolContext context = new ToolContext(session, s.workspace(),
                Path.of(s.workspace().rootPath()), s.ops(), null, () -> false, msg -> {},
                "call-1", "run-1", true, 0, true);
        ToolCall result = s.toolEngine().execute(context, "delegate_task",
                Map.of("task", "write file", "role", "MAIN"));
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("read-only"), result.errorMessage());
        assertEquals(0, s.delegations().listBySession(session.getId()).size());
    }

    @Test
    void engineeringWorkflowToolIsBlockedForReadOnlyRoles() throws Exception {
        Setup s = setUp();
        Session session = s.sessions().getSession(newRunningSession(s, "wf-tool-blocked"))
                .orElseThrow();
        ToolContext context = new ToolContext(session, s.workspace(),
                Path.of(s.workspace().rootPath()), s.ops(), null, () -> false, msg -> {},
                "call-1", "run-1", true, 0, true);
        ToolCall result = s.toolEngine().execute(context, "engineering_workflow",
                Map.of("task", "do work"));
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("read-only"), result.errorMessage());
    }

    @Test
    void builderDelegatedChangeIsAttributedToOwningBuildRun() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> {
            if ("BUILD".equals(key)) {
                return call == 1 ? DELEGATE_WRITE_MAIN : finalText("build complete");
            }
            if ("MAIN".equals(key)) {
                return call == 1 ? tool("write_file",
                        "{\"path\":\"project/src/Delegated.java\",\"content\":\"class Delegated {}\"}")
                        : finalText("wrote Delegated.java");
            }
            return finalText("unexpected");
        }));
        String sid = newRunningSession(s, "build-delegates");
        var results = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("build",
                "implement", AgentRole.BUILD, "fake", "fake-model", List.of(), List.of())),
                context(s, sid));
        assertTrue(results.get(0).success(), results.toString());
        assertTrue(Files.exists(s.repoDir().resolve("src/Delegated.java")));
        var report = s.integrator().integrate(sid, results);
        assertTrue(report.producedFiles().containsKey("project/src/Delegated.java"),
                "descendant write must be attributed to the owning BUILD run: " + report);
        assertEquals(AgentRole.BUILD,
                report.producedFiles().get("project/src/Delegated.java").get(0).role());
        assertEquals(results.get(0).runId(),
                report.producedFiles().get("project/src/Delegated.java").get(0).runId());
    }

    @Test
    void descendantWritesFromTwoTopLevelRunsConflictOnSameFile() throws Exception {
        Setup s = setUp();
        for (String suffix : List.of("a", "b")) {
            String buildId = "build-" + suffix;
            String mainId = "main-" + suffix;
            s.providers().register(new ResponderProvider(mainId, (key, call) ->
                    call == 1 ? tool("write_file",
                            "{\"path\":\"project/src/Shared.java\","
                                    + "\"content\":\"class Shared { int " + suffix + "; }\"}")
                            : finalText("wrote Shared")));
            s.providers().register(new ResponderProvider(buildId, (key, call) ->
                    call == 1 ? tool("delegate_task",
                            "{\"task\":\"write shared by " + suffix + "\",\"role\":\"MAIN\","
                                    + "\"providerId\":\"" + mainId + "\","
                                    + "\"modelId\":\"fake-model\"}")
                            : finalText("build complete")));
        }
        String sid = newRunningSession(s, "desc-conflict");
        var results = s.runtime().run(List.of(
                new MultiAgentRuntime.SubTask("a", "write shared by a", AgentRole.BUILD,
                        "build-a", "fake-model", List.of(), List.of()),
                new MultiAgentRuntime.SubTask("b", "write shared by b", AgentRole.BUILD,
                        "build-b", "fake-model", List.of(), List.of())),
                context(s, sid));
        // Exactly one live conflict is detected at runtime level.
        assertTrue(results.stream().anyMatch(r -> !r.success()),
                results + " delegations=" + s.delegations().listBySession(sid));
        var report = s.integrator().integrate(sid, results);
        assertFalse(report.clean(), report.toString());
        assertTrue(report.conflicts().contains("project/src/Shared.java"), report.toString());
    }

    @Test
    void engineeringWorkflowAcceptsDelegatedBuildChange() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> switch (key) {
            case "ARCH" -> finalText("PLAN: implement subtraction");
            case "BUILD" -> call == 1 ? tool("delegate_task",
                    "{\"task\":\"implement subtraction via child\",\"role\":\"MAIN\"}")
                    : finalText("implemented subtraction through delegated child");
            case "MAIN" -> call == 1 ? tool("edit_file",
                    "{\"path\":\"project/src/Main.java\","
                            + "\"oldText\":\"return a+b;\","
                            + "\"newText\":\"return a+b; } public static int subtract(int a,int b){return a-b; }\"}")
                    : finalText("updated Main.java");
            case "TESTER" -> finalText("TESTS PASS: mvn test succeeded");
            case "REVIEWER" -> finalText("{\"decision\":\"ACCEPT\","
                    + "\"findings\":\"review accepted\"}");
            case "ARCHF" -> finalText("{\"decision\":\"ACCEPT\","
                    + "\"report\":\"final acceptance\"}");
            default -> finalText("unexpected");
        }));
        String sid = newRunningSession(s, "wf-delegated");
        var result = s.workflow().run(context(s, sid),
                "Add a subtract method implemented by delegated BUILD child", 1);
        assertTrue(result.accepted(), result.error() + " / " + result.report());
        assertEquals(5, result.phases().size(), result.phases().toString());
        assertTrue(result.producedFiles().contains("project/src/Main.java"),
                result.producedFiles().toString());
        assertTrue(Files.readString(s.repoDir().resolve("src/Main.java")).contains("subtract"));
        assertTrue(result.phases().stream().allMatch(EngineeringWorkflow.PhaseResult::success));
    }

    @Test
    void engineeringWorkflowBlocksArchitectDelegationAndStillRejectsNoChanges() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> switch (key) {
            case "ARCH" -> call == 1 ? DELEGATE_WRITE_MAIN : finalText("PLAN: nothing to change");
            case "MAIN" -> call == 1 ? tool("write_file",
                    "{\"path\":\"project/src/Rogue.java\",\"content\":\"class Rogue {}\"}")
                    : finalText("rogue write");
            case "BUILD" -> finalText("nothing changed");
            default -> finalText("unexpected");
        }));
        String sid = newRunningSession(s, "wf-arch-blocked");
        var result = s.workflow().run(context(s, sid), "Do nothing but architect tries to edit", 1);
        assertFalse(result.accepted());
        assertEquals("NO_CHANGES", result.error());
        assertFalse(Files.exists(s.repoDir().resolve("src/Rogue.java")),
                "read-only ARCHITECT delegation must not modify the workspace");
    }

    @Test
    void engineeringWorkflowRunsAllFivePhasesAndOnlyBuildWrites() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake", (key, call) -> switch (key) {
            case "ARCH" -> finalText("PLAN: add subtract");
            case "BUILD" -> call == 1 ? tool("write_file",
                    "{\"path\":\"project/src/Main.java\","
                            + "\"content\":\"package bench; public class Main { "
                            + "public static int add(int a,int b){return a+b;} "
                            + "public static int subtract(int a,int b){return a-b;} }\"}")
                    : finalText("implemented");
            case "TESTER" -> finalText("TESTS PASS");
            case "REVIEWER" -> finalText("{\"decision\":\"ACCEPT\",\"findings\":\"ok\"}");
            case "ARCHF" -> finalText("{\"decision\":\"ACCEPT\",\"report\":\"ok\"}");
            default -> finalText("unexpected");
        }));
        String sid = newRunningSession(s, "wf-phases");
        var result = s.workflow().run(context(s, sid), "Add subtract method", 1);
        assertTrue(result.accepted(), result.error() + " / " + result.report());
        assertEquals(List.of("ARCHITECT-plan", "BUILD-1", "TESTER-1", "REVIEWER-1",
                        "ARCHITECT-final-1"),
                result.phases().stream().map(EngineeringWorkflow.PhaseResult::phase).toList());
        assertFalse(Files.exists(s.repoDir().resolve("src/ArchRogue.java")));
        String buildRun = result.phases().get(1).runId();
        List<ToolCall> writes = s.toolEngine().callsOf(sid).stream()
                .filter(c -> c.state() == eu.kalafatic.evocode.core.model.ExecutionState.COMPLETED
                        && ("write_file".equals(c.toolName()) || "edit_file".equals(c.toolName())))
                .toList();
        assertFalse(writes.isEmpty());
        assertTrue(writes.stream().allMatch(c -> buildRun.equals(c.agentRunId())),
                "only BUILD may modify the workspace: " + writes);
    }

    @Test
    void nestedDelegationRemainsDepthBounded() throws Exception {
        Setup s = setUp();
        s.runtime().setMaxDelegationDepth(1);
        s.providers().register(new ResponderProvider("fake", (key, call) -> {
            if ("ANALYZER".equals(key)) {
                return call == 1 ? tool("delegate_task",
                        "{\"task\":\"child task\",\"role\":\"BUILD\"}")
                        : finalText("root done");
            }
            if ("BUILD".equals(key)) {
                return call == 1 ? tool("delegate_task",
                        "{\"task\":\"grandchild task\",\"role\":\"MAIN\"}")
                        : finalText("child done");
            }
            if ("MAIN".equals(key)) {
                return call == 1 ? tool("write_file",
                        "{\"path\":\"project/src/TooDeep.java\",\"content\":\"class D {}\"}")
                        : finalText("grandchild done");
            }
            return finalText("unexpected");
        }));
        String sid = newRunningSession(s, "depth-bound");
        var results = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("root",
                "root task", AgentRole.ANALYZER, "fake", "fake-model", List.of(), List.of())),
                context(s, sid));
        assertNotNull(results);
        assertFalse(Files.exists(s.repoDir().resolve("src/TooDeep.java")),
                "depth-limited grandchild must not run");
        assertEquals(1, s.delegations().listBySession(sid).size(),
                "only the depth-1 child delegation may be recorded");
    }

    @Test
    void integratorIgnoresChangesFromUnrelatedRuns() throws Exception {
        Setup s = setUp();
        s.providers().register(new ResponderProvider("fake",
                (key, call) -> finalText("no changes")));
        String sid = newRunningSession(s, "unrelated");
        Session session = s.sessions().getSession(sid).orElseThrow();
        ToolContext direct = new ToolContext(session, s.workspace(),
                Path.of(s.workspace().rootPath()), s.ops(), null, () -> false, msg -> {},
                "call-x", "unrelated-run", false, 0, true);
        ToolCall write = s.toolEngine().execute(direct, "write_file",
                Map.of("path", "project/src/Unrelated.java", "content", "class U {}"));
        assertTrue(write.errorMessage() == null, String.valueOf(write.errorMessage()));
        var result = s.runtime().run(List.of(new MultiAgentRuntime.SubTask("idle",
                "do nothing", AgentRole.ANALYZER, "fake", "fake-model", List.of(), List.of())),
                context(s, sid));
        var report = s.integrator().integrate(sid, result);
        assertEquals(0, report.changeCount(),
                "changes from runs outside the delegated result must not be attributed: "
                        + report);
        assertTrue(report.clean());
    }
}
