package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Workstream C: repeated successful no-op mutations and finalization sentinels are bounded. */
class ToolLoopProgressTest {

    @TempDir
    Path temp;

    private record Setup(SqliteSessionService sessions, Workspace workspace,
                         RepositoryOperations ops, Path repoDir, ToolEngine toolEngine,
                         DefaultToolRegistry registry, DefaultProviderRegistry providers) {
    }

    private Setup setup() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("progress.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new WriteFileTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        return new Setup(sessions, workspace, ops, repoDir, toolEngine, registry, providers);
    }

    private String session(Setup s) {
        var created = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "loop", s.workspace().id(), null, null, null, null));
        s.sessions().transition(created.getId(), SessionState.RUNNING);
        return created.getId();
    }

    private ToolCallingAgentLoop loop(Setup s) {
        return new ToolCallingAgentLoop(s.providers(), s.toolEngine(), s.registry(),
                new ContextEngine(s.ops()), s.sessions());
    }

    @Test
    void repeatedIdenticalSuccessfulWriteIsDetectedAsNoProgressLoop() throws Exception {
        Setup s = setup();
        String write = "{\"tool\":\"write_file\",\"arguments\":{"
                + "\"path\":\"project/src/Same.java\",\"content\":\"public class Same {}\"}}";
        s.providers().register(new FakeLlmProvider(write));
        String sid = session(s);
        Map<String, Object> services = new HashMap<>();
        services.put("loopMaxRepeats", 3);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "repeated write", "fake", "fake-model", services, () -> false);
        assertFalse(outcome.success());
        assertTrue(outcome.summary().contains("Tool loop detected"), outcome.summary());
        assertTrue(Files.exists(s.repoDir().resolve("src/Same.java")),
                "workspace change must be preserved even when the loop is stopped");
        assertTrue(outcome.toolCalls() <= 6, "loop must be bounded, calls=" + outcome.toolCalls());
    }

    @Test
    void distinctSuccessfulWritesAreProgressAndNotLoops() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"write_file\",\"arguments\":{"
                        + "\"path\":\"project/src/Progress.java\",\"content\":\"v1\"}}",
                "{\"tool\":\"write_file\",\"arguments\":{"
                        + "\"path\":\"project/src/Progress.java\",\"content\":\"v2\"}}",
                "{\"final\":\"wrote v2\"}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "progress", "fake", "fake-model", Map.of("loopMaxRepeats", 3), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(2, outcome.toolCalls());
        assertEquals("v2", Files.readString(s.repoDir().resolve("src/Progress.java")));
    }

    @Test
    void delegateTaskFinalSentinelIsRejectedWithoutExecutingChild() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"delegate_task\",\"arguments\":{\"task\":\"final\"}}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "finish", "fake", "fake-model", Map.of(), () -> false);
        assertFalse(outcome.success());
        assertTrue(outcome.error() != null
                && outcome.error().contains("FINALIZATION_REQUESTED"), String.valueOf(outcome.error()));
        assertEquals(0, outcome.toolCalls(), "fake delegation must not execute");
        assertTrue(s.sessions().listMessages(sid).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("delegate_task(task='final')")));
    }

    @Test
    void transientProviderFailureIsRetriedWithBoundedAuditAndSuccess() throws Exception {
        Setup s = setup();
        s.providers().register(new FlakyProvider(
                new Object[]{"FAIL_RETRYABLE", "FAIL_RETRYABLE", "{\"final\":\"recovered\"}"}));
        String sid = session(s);
        List<String> usage = new java.util.concurrent.CopyOnWriteArrayList<>();
        s.sessions().getSession(sid); // session exists
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "recover provider", "fake", "fake-model",
                Map.of("providerMaxRetries", 2), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertTrue(outcome.summary().contains("recovered"));
        assertTrue(s.sessions().listMessages(sid).stream()
                        .anyMatch(m -> m.content() != null
                                && m.content().contains("retry 2/2")),
                "retries must be auditable");
    }

    @Test
    void nonRetryableProviderFailureFailsFastWithoutRetry() throws Exception {
        Setup s = setup();
        FlakyProvider provider = new FlakyProvider(new Object[]{"FAIL_AUTH"});
        s.providers().register(provider);
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(),
                s.sessions().getSession(sid).orElseThrow(),
                "auth fail", "fake", "fake-model",
                Map.of("providerMaxRetries", 3), () -> false);
        assertFalse(outcome.success(), "non-retryable provider error must surface");
        assertTrue(String.valueOf(outcome.error()).contains("simulated auth failure"),
                String.valueOf(outcome.error()));
        assertEquals(1, provider.calls,
                "authentication failure must fail fast without retry");
    }

    @Test
    void retryBudgetIsBoundedAndExhaustionSurfaces() throws Exception {
        Setup s = setup();
        FlakyProvider provider = new FlakyProvider(
                new Object[]{"FAIL_RETRYABLE", "FAIL_RETRYABLE", "FAIL_RETRYABLE",
                        "FAIL_RETRYABLE"});
        s.providers().register(provider);
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(),
                s.sessions().getSession(sid).orElseThrow(),
                "exhaust", "fake", "fake-model",
                Map.of("providerMaxRetries", 2), () -> false);
        assertFalse(outcome.success(), "exhausted retry budget must fail");
        assertTrue(String.valueOf(outcome.error()).contains("simulated transient failure"),
                String.valueOf(outcome.error()));
        assertEquals(3, provider.calls, "initial attempt + 2 bounded retries only");
    }

    /** Provider scripting retryable/non-retryable failures and successful responses. */
    static final class FlakyProvider extends FakeLlmProvider {
        private final java.util.Deque<Object> script = new java.util.ArrayDeque<>();
        int calls;

        FlakyProvider(Object[] entries) {
            super();
            for (Object entry : entries) {
                script.addLast(entry);
            }
        }

        @Override
        public List<eu.kalafatic.evocode.config.model.ModelDefinition> listModels() {
            return List.of(new eu.kalafatic.evocode.config.model.ModelDefinition(
                    "fake-model", "Fake", "fake", 32768, true));
        }

        @Override
        public eu.kalafatic.evocode.config.provider.ChatResponse complete(
                eu.kalafatic.evocode.config.provider.ChatRequest request) {
            calls++;
            Object next = script.size() > 1 ? script.removeFirst() : script.peekFirst();
            if ("FAIL_RETRYABLE".equals(next)) {
                throw new eu.kalafatic.evocode.config.provider.ProviderException(
                        "simulated transient failure",
                        eu.kalafatic.evocode.config.provider.ProviderException.Category.PROVIDER_UNAVAILABLE);
            }
            if ("FAIL_AUTH".equals(next)) {
                throw new eu.kalafatic.evocode.config.provider.ProviderException(
                        "simulated auth failure",
                        eu.kalafatic.evocode.config.provider.ProviderException.Category.AUTHENTICATION_FAILED);
            }
            return new eu.kalafatic.evocode.config.provider.ChatResponse(
                    String.valueOf(next), "stop", 8, 4);
        }
    }

}
