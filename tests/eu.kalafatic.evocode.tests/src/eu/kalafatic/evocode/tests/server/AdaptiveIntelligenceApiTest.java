package eu.kalafatic.evocode.tests.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.intelligence.ExecutionStrategy;
import eu.kalafatic.evocode.core.intelligence.ExplorationBudget;
import eu.kalafatic.evocode.core.intelligence.PlanRevision;
import eu.kalafatic.evocode.core.intelligence.StrategyDecision;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.port.PortAllocator;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.service.SqliteAdaptiveIntelligenceService;
import eu.kalafatic.evocode.persistence.service.SqliteCandidateService;
import eu.kalafatic.evocode.persistence.service.SqliteSessionService;
import eu.kalafatic.evocode.persistence.service.SqliteWorkspaceService;
import eu.kalafatic.evocode.server.ControlRoomService;
import eu.kalafatic.evocode.server.EvoCodeApi;
import eu.kalafatic.evocode.server.EvoCodeHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Adaptive intelligence API: Evolution Pressure is accepted at session creation (default 0)
 * and the durable strategy/opportunity/budget/plan records are exposed for inspection.
 */
@SuppressWarnings("restriction")
class AdaptiveIntelligenceApiTest {

    @TempDir
    Path temp;

    private EvoCodeHttpServer server;
    private String baseUrl;
    private HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private SqliteAdaptiveIntelligenceService intelligence;
    private SqliteDatabaseManager db;
    private String workspaceId;

    @BeforeEach
    void setUp() throws Exception {
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        db = new SqliteDatabaseManager(temp.resolve("adaptive-api.db"));
        new SchemaMigrationService(db).migrate();
        SqliteWorkspaceService workspaces = new SqliteWorkspaceService(db, bus);
        SqliteSessionService sessions = new SqliteSessionService(db, bus, workspaces);
        workspaceId = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString()).id();
        intelligence = new SqliteAdaptiveIntelligenceService(db);

        DefaultEvoCodeLifecycle lifecycle = new DefaultEvoCodeLifecycle();
        lifecycle.startAll();
        InMemoryConfigurationService configuration =
                new InMemoryConfigurationService(CoreConfiguration.defaults(temp));
        EvoCodeApi api = new EvoCodeApi(() -> sessions, () -> workspaces,
                InMemoryReviewService::new, new DefaultProviderRegistry(),
                new DefaultToolRegistry(), null, lifecycle, configuration, bus);
        api.setIntelligenceSupplier(() -> intelligence);
        // Fresh store per request simulates database reload and proves persistence serialization.
        api.setCandidateSupplier(() -> new SqliteCandidateService(db));
        ControlRoomService controlRoom = new ControlRoomService(() -> sessions,
                () -> workspaces, () -> null, () -> null,
                () -> new SqliteCandidateService(db), () -> null, () -> null,
                () -> null, new DefaultProviderRegistry());
        controlRoom.setIntelligenceSupplier(() -> intelligence);
        api.setControlRoom(controlRoom);

        int port = PortAllocator.allocate(49480, 100);
        server = new EvoCodeHttpServer("127.0.0.1", port, api);
        server.start(5000, false);
        baseUrl = "http://127.0.0.1:" + port;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private JsonNode send(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        HttpResponse<String> response = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), method + " " + path + " -> " + response.body());
        return mapper.readTree(response.body());
    }

    @Test
    void sessionCreateAcceptsPressureAndExposesAdaptiveIntelligence() throws Exception {
        JsonNode defaultSession = send("POST", "/api/v1/sessions",
                "{\"title\":\"default\",\"workspaceId\":\"" + workspaceId + "\"}");
        assertEquals(0, defaultSession.path("evolutionPressure").asInt(-1));

        JsonNode created = send("POST", "/api/v1/sessions",
                "{\"title\":\"adaptive\",\"workspaceId\":\"" + workspaceId
                        + "\",\"evolutionPressure\":65}");
        assertEquals(65, created.path("evolutionPressure").asInt(-1));
        String id = created.path("id").asText();

        long now = System.currentTimeMillis();
        intelligence.saveStrategyDecision(new StrategyDecision("d1", id,
                ExecutionStrategy.EXPLORATORY, "PERFORMANCE", 4, 0.1, 65, 0.72,
                "strong measurable alternatives", "investigate and compare", now));
        intelligence.saveBudget(new ExplorationBudget("b1", id, 65, 2, 1, 2, 16,
                80000L, 600L, 85.0, 0, 0, 2, 1, 0, 4, 0L, 8L,
                ExplorationBudget.STATUS_COMPLETED, "SELECTED_CANDIDATE", now, now));
        intelligence.savePlanRevision(new PlanRevision("r1", id, "", 1, "INITIAL",
                List.of(), List.of("t1"), "{\"plan\":\"initial\"}", now));

        JsonNode intelligenceNode = send("GET", "/api/v1/sessions/" + id + "/intelligence",
                null);
        assertEquals(id, intelligenceNode.path("sessionId").asText());
        assertEquals("EXPLORATORY",
                intelligenceNode.path("strategyDecisions").get(0).path("strategy").asText());
        assertEquals("SELECTED_CANDIDATE",
                intelligenceNode.path("explorationBudget").path("stopReason").asText());
        assertEquals(1, intelligenceNode.path("planRevisions").size());

        JsonNode adaptive = send("GET", "/api/v1/controlroom/adaptive", null);
        boolean found = false;
        for (JsonNode row : adaptive) {
            if (id.equals(row.path("sessionId").asText())) {
                found = true;
                assertEquals("EXPLORATORY", row.path("strategy").asText());
                assertEquals(65, row.path("evolutionPressure").asInt());
                assertEquals("SELECTED_CANDIDATE", row.path("stopReason").asText());
                assertEquals(1, row.path("planRevisions").asInt());
            }
        }
        assertTrue(found, adaptive.toString());
    }

    @Test
    void intelligenceApiSerializesPersistedCandidatesAndObservabilityFields() throws Exception {
        JsonNode created = send("POST", "/api/v1/sessions",
                "{\"title\":\"candidate-serialization\",\"workspaceId\":\""
                        + workspaceId + "\",\"evolutionPressure\":50}");
        String id = created.path("id").asText();
        long now = System.currentTimeMillis();
        intelligence.saveStrategyDecision(new StrategyDecision("d2", id,
                ExecutionStrategy.EXPLORATORY, "PERFORMANCE", 4, 0.1, 50, 0.72,
                "serialization test", "plan", now));
        intelligence.saveBudget(new ExplorationBudget("b2", id, 50, 3, 1, 2, 16,
                80000L, 600L, 85.0, 0, 0, 1, 1, 0, 5, 1200L, 12L,
                1000L, 150L, 50L,
                ExplorationBudget.STATUS_COMPLETED, "SELECTED_CANDIDATE", now, now));
        SqliteCandidateService store = new SqliteCandidateService(db);
        Instant createdAt = Instant.parse("2026-12-31T10:00:00Z");
        Instant updatedAt = Instant.parse("2026-12-31T10:01:00Z");
        Candidate rich = new Candidate("c-rich", id, "proc-1", 1, null, "strat-1",
                "Candidate 1", "minimal approach", "/tmp/worktree", Candidate.INTEGRATED,
                "PASS: verified", createdAt, updatedAt, "baseline-ref",
                "{\"approach\":\"minimal\",\"generation\":1}", "[]", 1,
                "{\"maxCandidates\":2}", "{\"modelRequests\":5}",
                "{\"score\":0.995,\"changedFiles\":1}", "ACCEPTED",
                "[{\"generation\":1,\"parentIds\":[]}]");
        Candidate withNulls = new Candidate("c-nulls", id, null, 1, null, null,
                null, "null optional fields", null, Candidate.EVALUATED, null,
                createdAt, updatedAt, null, "{}", "[]", 0, "{}", "{}", "{}",
                "UNKNOWN", "[]");
        store.record(rich);
        store.record(withNulls);

        // Real persisted candidates, store instance recreated by the supplier per request.
        JsonNode intelligenceNode = send("GET", "/api/v1/sessions/" + id + "/intelligence",
                null);
        assertEquals(2, intelligenceNode.path("candidates").size(),
                intelligenceNode.toString());
        JsonNode first = null;
        JsonNode nullCandidate = null;
        for (JsonNode candidate : intelligenceNode.path("candidates")) {
            if ("c-rich".equals(candidate.path("id").asText())) {
                first = candidate;
            } else if ("c-nulls".equals(candidate.path("id").asText())) {
                nullCandidate = candidate;
            }
        }
        assertTrue(first != null, intelligenceNode.toString());
        assertEquals("2026-12-31T10:00:00Z", first.path("createdAt").asText());
        assertEquals("ACCEPTED", first.path("acceptanceStatus").asText());
        assertEquals("minimal", first.path("genome").path("approach").asText());
        assertEquals(0.995, first.path("fitness").path("score").asDouble(), 0.0001);
        assertEquals(1, first.path("lineage").size());
        assertEquals(5, first.path("resourceConsumption").path("modelRequests").asInt());
        assertEquals(1000L, intelligenceNode.path("explorationBudget")
                .path("usedPromptTokens").asLong());
        assertEquals(150L, intelligenceNode.path("explorationBudget")
                .path("usedCompletionTokens").asLong());

        assertTrue(nullCandidate != null);
        assertTrue(nullCandidate.path("createdAt").isTextual());
        assertEquals("", nullCandidate.path("processId").asText());
        assertEquals("", nullCandidate.path("worktreeRoot").asText());
        assertEquals("", nullCandidate.path("evaluation").asText());
        assertFalse(nullCandidate.path("createdAt").isNull());

        JsonNode candidatesEndpoint = send("GET", "/api/v1/sessions/" + id + "/candidates",
                null);
        assertEquals(2, candidatesEndpoint.size());
        boolean foundRich = false;
        for (JsonNode candidate : candidatesEndpoint) {
            if ("c-rich".equals(candidate.path("id").asText())) {
                foundRich = true;
                assertEquals(first.path("fitness").path("score").asDouble(),
                        candidate.path("fitness").path("score").asDouble(), 0.0001);
                assertEquals("2026-12-31T10:00:00Z",
                        candidate.path("createdAt").asText());
                assertEquals(first.path("genome").path("approach").asText(),
                        candidate.path("genome").path("approach").asText());
            }
        }
        assertTrue(foundRich, candidatesEndpoint.toString());
    }

    @Test
    void multiGenerationLineageIsExposedThroughIntelligenceAndControlRoomApis() throws Exception {
        JsonNode created = send("POST", "/api/v1/sessions",
                "{\"title\":\"multi-generation-lineage\",\"workspaceId\":\""
                        + workspaceId + "\",\"evolutionPressure\":100}");
        String id = created.path("id").asText();
        long now = System.currentTimeMillis();
        intelligence.saveBudget(new ExplorationBudget("b3", id, 100, 3, 2, 1, 24,
                200000L, 900L, 85.0, 0, 0, 3, 2, 0, 8, 5000L, 45L,
                4000L, 800L, 200L,
                ExplorationBudget.STATUS_COMPLETED, "SELECTED_CANDIDATE", now, now));
        SqliteCandidateService store = new SqliteCandidateService(db);
        Instant t0 = Instant.parse("2026-12-31T11:00:00Z");
        Candidate parent = new Candidate("gen1-parent", id, "proc-1", 1, null, null,
                "Candidate 1", "modular design", "/tmp/parent", Candidate.SURVIVOR,
                "PASS_WITH_LIMITATIONS: minor limitation", t0, t0, "ref-1",
                "{\"generation\":1,\"approach\":\"modular design\"}", "[]", 1,
                "{\"generation\":1,\"mutationType\":\"INITIAL\"}",
                "{\"modelRequests\":3,\"totalTokens\":1500}",
                "{\"score\":0.72,\"improvement\":{\"improved\":false}}", "ACCEPTED",
                "[{\"generation\":1,\"candidateId\":\"gen1-parent\"}]");
        Candidate child = new Candidate("gen2-child", id, "proc-1", 1, "gen1-parent", null,
                "Generation 2 REFINEMENT", "resolve lifecycle limitation", "/tmp/child",
                Candidate.SELECTED, "PASS: improvement verified [selection: selected candidate]",
                t0.plusSeconds(10), t0.plusSeconds(10), "ref-1",
                "{\"generation\":2,\"parentIds\":[\"gen1-parent\"]}",
                "[\"gen1-parent\"]", 2,
                "{\"generation\":2,\"mutationType\":\"REFINEMENT\"}",
                "{\"modelRequests\":4,\"totalTokens\":2200}",
                "{\"score\":0.9,\"improvement\":{\"improved\":true,\"scoreDelta\":0.18}}",
                "ACCEPTED",
                "[{\"generation\":1,\"candidateId\":\"gen1-parent\"},"
                        + "{\"generation\":2,\"candidateId\":\"gen2-child\","
                        + "\"parentIds\":[\"gen1-parent\"]}]");
        store.record(parent);
        store.record(child);

        JsonNode intelligenceNode = send("GET", "/api/v1/sessions/" + id + "/intelligence",
                null);
        assertEquals("gen2-child", intelligenceNode.path("selectedCandidateId").asText());
        assertEquals(2, intelligenceNode.path("generations").size(),
                intelligenceNode.toString());
        JsonNode gen2 = intelligenceNode.path("generations").get(1);
        assertEquals(2, gen2.path("generation").asInt());
        assertEquals(1, gen2.path("candidateCount").asInt());
        assertEquals(true, gen2.path("selected").asBoolean());
        assertTrue(gen2.path("bestScore").asDouble() >= 0.9);
        JsonNode edges = intelligenceNode.path("lineageEdges");
        assertEquals(1, edges.size(), edges.toString());
        assertEquals("gen1-parent", edges.get(0).path("parentId").asText());
        assertEquals("gen2-child", edges.get(0).path("childId").asText());
        assertEquals(2, edges.get(0).path("generation").asInt());
        assertEquals("REFINEMENT", edges.get(0).path("mutation").asText());

        JsonNode candidatesEndpoint = send("GET", "/api/v1/sessions/" + id + "/candidates",
                null);
        boolean foundChild = false;
        for (JsonNode candidate : candidatesEndpoint) {
            if ("gen2-child".equals(candidate.path("id").asText())) {
                foundChild = true;
                assertEquals("gen1-parent",
                        candidate.path("parentCandidateIds").get(0).asText());
                assertEquals(2, candidate.path("generation").asInt());
                assertEquals(2, candidate.path("lineage").size());
                assertTrue(candidate.path("fitness").path("improvement")
                        .path("improved").asBoolean());
                assertEquals(4, candidate.path("resourceConsumption")
                        .path("modelRequests").asInt());
                assertEquals("REFINEMENT",
                        candidate.path("experimentConfig").path("mutationType").asText());
            }
        }
        assertTrue(foundChild, candidatesEndpoint.toString());

        JsonNode controlRoomCandidates = send("GET", "/api/v1/controlroom/candidates", null);
        boolean foundControlRoomChild = false;
        for (JsonNode candidate : controlRoomCandidates) {
            if ("gen2-child".equals(candidate.path("id").asText())) {
                foundControlRoomChild = true;
                assertEquals("gen1-parent",
                        candidate.path("parentCandidateIds").get(0).asText());
                assertEquals(2, candidate.path("generation").asInt());
            }
        }
        assertTrue(foundControlRoomChild, controlRoomCandidates.toString());
    }
}
