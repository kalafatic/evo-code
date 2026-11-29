package eu.kalafatic.dcode.tests.server;

import eu.kalafatic.dcode.config.model.ModelDefinition;
import eu.kalafatic.dcode.config.provider.ChatRequest;
import eu.kalafatic.dcode.config.provider.ChatResponse;
import eu.kalafatic.dcode.config.provider.ConnectionTestResult;
import eu.kalafatic.dcode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.dcode.config.provider.LlmProvider;
import eu.kalafatic.dcode.core.event.InMemoryEventBus;
import eu.kalafatic.dcode.core.model.AgentRun;
import eu.kalafatic.dcode.core.model.BuildResult;
import eu.kalafatic.dcode.core.model.Delegation;
import eu.kalafatic.dcode.core.model.ExecutionState;
import eu.kalafatic.dcode.core.model.ModelPerformance;
import eu.kalafatic.dcode.core.model.SessionState;
import eu.kalafatic.dcode.core.model.WorkspaceMode;
import eu.kalafatic.dcode.core.service.SessionService;
import eu.kalafatic.dcode.persistence.db.SchemaMigrationService;
import eu.kalafatic.dcode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.dcode.persistence.service.SqliteBuildResultService;
import eu.kalafatic.dcode.persistence.service.SqliteDelegationService;
import eu.kalafatic.dcode.persistence.service.SqliteExecutionAuditService;
import eu.kalafatic.dcode.persistence.service.SqliteModelPerformanceService;
import eu.kalafatic.dcode.persistence.service.SqliteSessionService;
import eu.kalafatic.dcode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.dcode.server.ControlRoomService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Control Room observability: health state and bottleneck detection are derived from actual
 * runtime evidence (provider reachability, persisted session/performance records), never from
 * placeholder data.
 */
class ControlRoomServiceTest {

    @TempDir
    Path temp;

    private static final class UnreachableProvider implements LlmProvider {
        @Override
        public String providerId() {
            return "down";
        }

        @Override
        public String displayName() {
            return "down";
        }

        @Override
        public String baseUrl() {
            return "fake://down";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("m", "m", "down", 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.error("unreachable");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    private record Fixture(SqliteSessionService sessions, SqliteWorkspaceService workspaces) {
    }

    private Fixture fixture() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("cr.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        return new Fixture(sessions, workspaces);
    }

    private ControlRoomService service(Fixture f, DefaultProviderRegistry providers) {
        return new ControlRoomService(() -> f.sessions(), () -> f.workspaces(), () -> null,
                () -> null, () -> null, () -> null, () -> null, () -> null, providers);
    }

    @Test
    void healthyWhenProviderReachableAndNoFailures() {
        Fixture f = fixture();
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new eu.kalafatic.dcode.tests.harness.FakeLlmProvider("{}"));
        var health = service(f, providers).health();
        assertEquals(ControlRoomService.HEALTHY, health.state());
        assertEquals(1, health.usableProviders());
        assertTrue(health.explanations().isEmpty(), health.explanations().toString());
    }

    @Test
    void offlineWhenNoProviderReachable() {
        Fixture f = fixture();
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new UnreachableProvider());
        var health = service(f, providers).health();
        assertEquals(ControlRoomService.OFFLINE, health.state());
        assertEquals(0, health.usableProviders());
    }

    @Test
    void degradedWhenSessionsFailed() {
        Fixture f = fixture();
        var ws = f.workspaces().createWorkspace("w", WorkspaceMode.LOCAL, null);
        var s = f.sessions().createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        f.sessions().transition(s.getId(), SessionState.RUNNING);
        f.sessions().transition(s.getId(), SessionState.FAILED);

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new eu.kalafatic.dcode.tests.harness.FakeLlmProvider("{}"));
        var health = service(f, providers).health();
        assertEquals(ControlRoomService.DEGRADED, health.state());
        assertEquals(1, health.failedSessions());
        assertTrue(health.explanations().stream().anyMatch(e -> e.contains("failed")),
                health.explanations().toString());
    }

    @Test
    void detectsUnreliableModelBottleneck() {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("perf.db"));
        new SchemaMigrationService(db).migrate();
        SqliteModelPerformanceService perf = new SqliteModelPerformanceService(db);
        for (int i = 0; i < 5; i++) {
            perf.record(new ModelPerformance(UUID.randomUUID().toString(), "fake",
                    "fake-model", "s1", "r", "MAIN", false, "FAIL", 200, 1, "",
                    Instant.now()));
        }
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new eu.kalafatic.dcode.tests.harness.FakeLlmProvider("{}"));
        ControlRoomService service = new ControlRoomService(() -> null, () -> null, () -> null,
                () -> null, () -> null, () -> null, () -> perf, () -> null, providers);
        var bottlenecks = service.bottlenecks();
        assertTrue(bottlenecks.stream().anyMatch(b -> b.severity().equals("HIGH")
                && b.component().contains("fake-model")), bottlenecks.toString());
    }

    @Test
    void agentsAggregateRunsAndDelegationLinks() throws Exception {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("ag.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteExecutionAuditService audit = new SqliteExecutionAuditService(db);
        SqliteDelegationService delegations = new SqliteDelegationService(db);

        var ws = workspaces.createWorkspace("w", WorkspaceMode.LOCAL, null);
        var s = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        sessions.transition(s.getId(), SessionState.RUNNING);

        audit.recordAgentRun(new AgentRun("parent", s.getId(),
                eu.kalafatic.dcode.core.model.AgentRole.MAIN, "fake", "fake-model",
                ExecutionState.RUNNING, null, Instant.now(), null));
        audit.recordAgentRun(new AgentRun("child", s.getId(),
                eu.kalafatic.dcode.core.model.AgentRole.ANALYZER, "fake", "fake-model",
                ExecutionState.RUNNING, null, Instant.now(), null));
        delegations.record(new Delegation("d1", s.getId(), "parent",
                eu.kalafatic.dcode.core.model.AgentRole.ANALYZER.name(), "subtask",
                "fake", "fake-model", Delegation.RUNNING, "", "", null, null,
                Instant.now(), null, "child"));

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new eu.kalafatic.dcode.tests.harness.FakeLlmProvider("{}"));
        ControlRoomService service = new ControlRoomService(() -> sessions, () -> workspaces,
                () -> audit, () -> delegations, () -> null, () -> null, () -> null,
                () -> null, providers);

        var root = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(service.agentsJson());
        assertEquals(2, root.get("agents").size());
        assertEquals(1, root.get("links").size());
        assertEquals("parent", root.get("links").get(0).get("parent").asText());
        assertEquals("child", root.get("links").get(0).get("child").asText());
    }

    @Test
    void qualityAggregatesBuildResults() throws Exception {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("q.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        SqliteBuildResultService builds = new eu.kalafatic.dcode.persistence.service
                .SqliteBuildResultService(db);

        var ws = workspaces.createWorkspace("w", WorkspaceMode.LOCAL, null);
        var s = sessions.createSession(new SessionService.CreateSessionRequest(
                "s", ws.id(), null, null, null, null));
        sessions.transition(s.getId(), SessionState.RUNNING);

        builds.record(new BuildResult("b1", s.getId(), "repo-1", null, null, "BUILD",
                "mvn test", null, BuildResult.OUTCOME_SUCCESS, 0, 10, 0, 0, null,
                Instant.now(), Instant.now()));
        builds.record(new BuildResult("b2", s.getId(), "repo-1", null, null, "TEST",
                "mvn test", null, BuildResult.OUTCOME_FAILED, 1, 10, 1, 0, null,
                Instant.now(), Instant.now()));

        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(new eu.kalafatic.dcode.tests.harness.FakeLlmProvider("{}"));
        ControlRoomService service = new ControlRoomService(() -> sessions, () -> workspaces,
                () -> null, () -> null, () -> null, () -> null, () -> null,
                () -> builds, providers);

        var q = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(service.qualityJson());
        assertTrue(q.get("available").asBoolean());
        assertEquals(2, q.get("total").asInt());
        assertEquals(1, q.get("passed").asInt());
        assertEquals(1, q.get("failed").asInt());
    }
}
