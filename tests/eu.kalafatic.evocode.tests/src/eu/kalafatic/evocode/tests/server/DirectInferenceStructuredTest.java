package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.runtime.DefaultRuntimeRegistry;
import eu.kalafatic.evocode.config.runtime.RuntimeAdapter;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistration;
import eu.kalafatic.evocode.config.runtime.RuntimeType;
import eu.kalafatic.evocode.core.config.CoreConfiguration;
import eu.kalafatic.evocode.core.config.InMemoryConfigurationService;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.lifecycle.DefaultEvoCodeLifecycle;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.StructuredInputJson;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.server.EvoCodeApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct inference (the chat tab) accepts the structured contract, delivers the
 * canonical context to the actual runtime adapter, and persists both turns when the
 * request is bound to a session.
 */
class DirectInferenceStructuredTest {

    @TempDir
    Path temp;

    private InMemorySessionService sessions;
    private InMemoryWorkspaceService workspaces;
    private EvoCodeApi api;
    private CapturingRuntime runtime;
    private String workspaceId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        workspaces = new InMemoryWorkspaceService(bus);
        var workspace = workspaces.createWorkspace("chat", WorkspaceMode.LOCAL,
                temp.resolve("ws").toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("r1", "repo",
                temp.resolve("repo").toString(), null, "master",
                RepositoryAccessPolicy.READ_WRITE, Instant.now()));
        sessions = new InMemorySessionService(bus, workspaces);

        DefaultRuntimeRegistry runtimes = new DefaultRuntimeRegistry();
        runtime = new CapturingRuntime("fake", false);
        runtimes.register(RuntimeRegistration.of("fake", "Fake", RuntimeType.OLLAMA,
                "http://fake.local"), runtime);
        runtimes.register(RuntimeRegistration.of("empty", "Empty", RuntimeType.OLLAMA,
                "http://empty.local"), new CapturingRuntime("empty", true));
        runtimes.register(RuntimeRegistration.of("length", "Length", RuntimeType.OLLAMA,
                "http://length.local"), new CapturingRuntime("length", true, "length"));
        runtimes.setDefault("fake", "fake-model");

        CoreConfiguration configuration = CoreConfiguration.defaults(temp.resolve("home"));
        api = new EvoCodeApi(() -> sessions, () -> workspaces,
                () -> new eu.kalafatic.evocode.harness.change.InMemoryReviewService(),
                runtimes, runtimes, new DefaultToolRegistry(), null,
                new DefaultEvoCodeLifecycle(),
                new InMemoryConfigurationService(configuration), bus);
        workspaceId = workspace.id();
        sessionId = sessions.createSession(new SessionService.CreateSessionRequest(
                "chat", workspace.id(), "fake", "fake-model", null, null)).getId();
    }

    @Test
    void structuredDirectChatReachesProviderAndPersistsBothTurns() throws Exception {
        String body = """
                {"runtimeId":"fake","model":"fake-model","sessionId":"%s",
                 "messages":[],
                 "text":"Review the implementation",
                 "quotes":[{"id":"q1","text":"quoted evidence","sourceType":"assistant",
                   "sourceMessageId":"m1","startOffset":1,"endOffset":16}],
                 "comments":[{"id":"c1","text":"explain this","quoteId":"q1",
                   "sourceMessageId":"m1","selectedText":"quoted evidence"}]}
                """.formatted(sessionId);

        String sse = readStream(api.openInferenceStream(body));

        String modelFacing = runtime.lastRequest.messages().stream()
                .map(message -> message.content())
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(modelFacing.contains("USER REQUEST:"));
        assertTrue(modelFacing.contains("Review the implementation"));
        assertTrue(modelFacing.contains("QUOTED CONTEXT (1):"));
        assertTrue(modelFacing.contains("Quote ID: q1"));
        assertTrue(modelFacing.contains("USER COMMENTS (1):"));
        assertTrue(modelFacing.contains("Comment ID: c1 (on quote q1)"));
        assertTrue(sse.contains("event: done"), sse);
        assertTrue(sse.contains("\"messageId\""),
                "the done frame must echo the durable assistant message id");

        var messages = sessions.listMessages(sessionId);
        var user = messages.stream().filter(message -> message.role() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertTrue(user.hasMetadata());
        var persisted = StructuredInputJson.parseMetadata(user.metadataJson());
        assertEquals("q1", persisted.quotes().get(0).id());
        assertEquals("c1", persisted.comments().get(0).id());
        assertEquals("Review the implementation", persisted.text());
        var assistant = messages.stream()
                .filter(message -> message.role() == MessageRole.ASSISTANT)
                .findFirst().orElseThrow();
        assertEquals("fake answer", assistant.content());
        assertEquals(EvoCodeApi.DEFAULT_DIRECT_MAX_TOKENS, runtime.lastRequest.maxTokens(),
                "direct chat must pass a bounded output budget to the runtime adapter");
    }

    @Test
    void directChatTokenLimitIsBoundedByDefaultAndExplicitOverrideIsHonored() throws Exception {
        readStream(api.openInferenceStream("""
                {"runtimeId":"fake","model":"fake-model","messages":[],"text":"default budget"}
                """));
        assertEquals(EvoCodeApi.DEFAULT_DIRECT_MAX_TOKENS, runtime.lastRequest.maxTokens());

        readStream(api.openInferenceStream("""
                {"runtimeId":"fake","model":"fake-model","messages":[],"text":"explicit budget",
                 "maxTokens":128}
                """));
        assertEquals(128, runtime.lastRequest.maxTokens(),
                "explicit maxTokens must override the direct-chat default");
    }

    @Test
    void emptyResponseCausedByLengthLimitReportsActionableError() throws Exception {
        String body = """
                {"runtimeId":"length","model":"fake-model","text":"hello"}
                """;
        String sse = readStream(api.openInferenceStream(body));
        assertTrue(sse.contains("event: error"), sse);
        assertTrue(sse.contains("OUTPUT_TOKEN_LIMIT"), sse);
        assertTrue(sse.contains("Increase maxTokens"), sse);
        assertFalse(sse.contains("Choose another model"), sse);
    }

    @Test
    void plainDirectChatStillPersistsWithoutStructuredMetadata() throws Exception {
        String body = """
                {"runtimeId":"fake","model":"fake-model","sessionId":"%s",
                 "messages":[],"text":"hello"}
                """.formatted(sessionId);
        readStream(api.openInferenceStream(body));

        var user = sessions.listMessages(sessionId).stream()
                .filter(message -> message.role() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertEquals("hello", user.content());
        assertEquals("", user.metadataJson());
        assertFalse(user.hasMetadata());
        assertTrue(runtime.lastRequest.messages().stream()
                .anyMatch(message -> message.content().contains("hello")));
    }

    @Test
    void selectedWorkspaceAndRepositoryAreSentAsProjectContext() throws Exception {
        Files.createDirectories(temp.resolve("ws"));
        Files.writeString(temp.resolve("ws").resolve("README.md"),
                "# Demo Project\nThis project explains scheduling.\n");
        String body = """
                {"runtimeId":"fake","model":"fake-model","sessionId":"%s",
                 "workspaceId":"%s","repositoryId":"r1",
                 "messages":[],"text":"Explain what this project does"}
                """.formatted(sessionId, workspaceId);
        readStream(api.openInferenceStream(body));

        String modelFacing = runtime.lastRequest.messages().stream()
                .map(message -> message.content())
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(modelFacing.contains("[EVO-CODE PROJECT CONTEXT]"), modelFacing);
        assertTrue(modelFacing.contains("Workspace: chat"), modelFacing);
        assertTrue(modelFacing.contains("Selected repository: repo"), modelFacing);
        assertTrue(modelFacing.contains("README.md"), modelFacing);
        assertTrue(modelFacing.contains("# Demo Project"), modelFacing);
        assertFalse(modelFacing.contains(temp.toString()),
                "absolute server paths must not be sent to the model");
        assertTrue(modelFacing.contains("Explain what this project does"), modelFacing);
    }

    @Test
    void emptyResponseIsReportedAsAnError() throws Exception {
        String body = """
                {"runtimeId":"empty","model":"fake-model","text":"hello"}
                """;
        String sse = readStream(api.openInferenceStream(body));
        assertTrue(sse.contains("event: error"), sse);
        assertTrue(sse.contains("empty response"), sse);
        assertTrue(sse.contains("Choose another model or runtime"), sse);
    }

    private static String readStream(InputStream stream) throws Exception {
        try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Runtime adapter capturing the exact model-facing request. */
    private static final class CapturingRuntime implements RuntimeAdapter {
        private final String id;
        private final boolean empty;
        private final String finishReason;
        private volatile ChatRequest lastRequest;

        CapturingRuntime(String id, boolean empty) {
            this(id, empty, "stop");
        }

        CapturingRuntime(String id, boolean empty, String finishReason) {
            this.id = id;
            this.empty = empty;
            this.finishReason = finishReason;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public RuntimeType type() {
            return RuntimeType.OLLAMA;
        }

        @Override
        public String endpoint() {
            return "http://" + id + ".local";
        }

        @Override
        public String displayName() {
            return "Fake runtime " + id;
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", id, 4096, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("fake runtime " + id);
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            this.lastRequest = request;
            return new ChatResponse(empty ? "" : "fake answer", finishReason, 1, 1);
        }
    }
}
