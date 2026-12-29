package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.agent.AgentEngine;
import eu.kalafatic.evocode.harness.change.ChangeManager;
import eu.kalafatic.evocode.harness.change.InMemoryReviewService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.execution.SessionExecutor;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.orchestration.ToolCallParser;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tool-protocol interoperability (W8/W9): every provider dialect — bare {@code <invoke>},
 * {@code <response><tool_calls><invoke>}, fullwidth {@code <｜DSML｜>}, the EVO-Code JSON
 * text protocol, and native OpenAI {@code tool_calls} — must normalize into the shared
 * action shape, execute exactly once, return results to the same session, and never
 * classify tool-shaped markup as a plain final answer.
 */
class ToolProtocolInteropTest {

    @TempDir
    Path temp;

    private SessionExecutor executor;
    private InMemorySessionService sessionService;
    private Workspace workspace;
    private DefaultProviderRegistry providers;
    private ToolEngine toolEngine;
    private ToolCallingAgentLoop loop;

    @BeforeEach
    void setUp() throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine gitEngine = new JGitEngine();
        gitEngine.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        gitEngine.commit(repoDir, "seed", "Test", "t@example.org");

        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaceService = new InMemoryWorkspaceService(bus);
        workspace = workspaceService.createWorkspace("proto", WorkspaceMode.LOCAL,
                root.toString());
        workspaceService.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));

        RepositoryWorkspaceManager workspaceManager = new RepositoryWorkspaceManager(gitEngine);
        RepositoryOperations operations = new RepositoryOperations(gitEngine,
                workspaceManager::repositoryDir);

        DefaultToolRegistry toolRegistry = new DefaultToolRegistry();
        toolRegistry.register(new WriteFileTool());
        toolRegistry.register(new CountingCalculatorTool());
        toolEngine = new ToolEngine(toolRegistry, bus);

        sessionService = new InMemorySessionService(bus, workspaceService);
        providers = new DefaultProviderRegistry();
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("fake", "fake-model");

        AgentEngine agentEngine = new AgentEngine(bus);
        ContextEngine contextEngine = new ContextEngine(operations);
        loop = new ToolCallingAgentLoop(providers, toolEngine, toolRegistry, contextEngine,
                sessionService);
        ChangeManager changeManager = new ChangeManager(operations);
        executor = new SessionExecutor(sessionService, workspaceService,
                new InMemoryReviewService(), providers, router, operations, null,
                agentEngine, loop, changeManager, bus);
    }

    // ------------------------------------------------------- parser unit tests

    @Test
    void bareInvokeIsParsed() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<invoke name=\"read_file\"><parameter name=\"path\">README.md</parameter></invoke>");
        assertEquals(1, calls.size());
        assertEquals("read_file", calls.get(0).name());
        assertEquals("{\"path\":\"README.md\"}", calls.get(0).argumentsJson());
    }

    @Test
    void responseToolCallsWrapperIsParsed() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<response><tool_calls><invoke name=\"read_file\">"
                        + "<parameter name=\"path\">README.md</parameter></invoke>"
                        + "</tool_calls></response>");
        assertEquals(1, calls.size());
        assertEquals("read_file", calls.get(0).name());
        assertEquals("{\"path\":\"README.md\"}", calls.get(0).argumentsJson());
    }

    @Test
    void fullwidthDsmlMarkerIsParsed() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<｜DSML｜ invoke name=\"read_file\"><｜DSML｜ parameter name=\"path\">"
                        + "README.md</｜DSML｜ parameter></｜DSML｜ invoke>");
        assertEquals(1, calls.size());
        assertEquals("read_file", calls.get(0).name());
        assertEquals("{\"path\":\"README.md\"}", calls.get(0).argumentsJson());
    }

    @Test
    void jsonArgumentsParameterIsParsedAsStructuredObject() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<invoke name=\"write_file\"><parameter name=\"arguments\" string=\"false\">"
                        + "{\"path\":\"a.txt\",\"content\":\"hello \\\"quoted\\\"\"}"
                        + "</parameter></invoke>");
        assertEquals(1, calls.size());
        assertEquals("write_file", calls.get(0).name());
        assertEquals("{\"path\":\"a.txt\",\"content\":\"hello \\\"quoted\\\"\"}",
                calls.get(0).argumentsJson());
    }

    @Test
    void multipleInvocationsBecomeMultiAction() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<invoke name=\"write_file\"><parameter name=\"path\">a.txt</parameter>"
                        + "<parameter name=\"content\">A</parameter></invoke>\n"
                        + "<invoke name=\"write_file\"><parameter name=\"path\">b.txt</parameter>"
                        + "<parameter name=\"content\">B</parameter></invoke>");
        assertEquals(2, calls.size());
        assertTrue(calls.get(0).argumentsJson().contains("\"path\":\"a.txt\""),
                calls.get(0).argumentsJson());
        assertTrue(calls.get(1).argumentsJson().contains("\"path\":\"b.txt\""),
                calls.get(1).argumentsJson());
    }

    @Test
    void existingJsonProtocolStillParses() {
        var parsed = loop.classifyAction(
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"a.txt\",\"content\":\"x\"}}");
        assertEquals(ToolCallingAgentLoop.ActionKind.TOOL, parsed.kind());
    }

    @Test
    void mimoToolCallFunctionParameterDialectIsParsed() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<tool_call><function=list_files><parameter=path>src/main</parameter>"
                        + "<parameter=depth>3</parameter></function></tool_call>");
        assertEquals(1, calls.size());
        assertEquals("list_files", calls.get(0).name());
        assertTrue(calls.get(0).argumentsJson().contains("\"path\":\"src/main\""),
                calls.get(0).argumentsJson());
        assertTrue(calls.get(0).argumentsJson().contains("\"depth\":\"3\""),
                calls.get(0).argumentsJson());
    }

    @Test
    void mimoToolCallFunctionJsonBodyIsParsed() {
        List<ToolCallSpec> calls = ToolCallParser.parse(
                "<tool_call><function=list_files>{\"path\": \"src/test\", \"depth\": 2}"
                        + "</function></tool_call>");
        assertEquals(1, calls.size());
        assertEquals("list_files", calls.get(0).name());
        assertEquals("{\"path\":\"src/test\",\"depth\":2}", calls.get(0).argumentsJson());
    }

    @Test
    void hybridJsonWithXmlTrailerIsParsedBounded() {
        var parsed = loop.classifyAction(
                "{\"tool\": \"write_file\", \"arguments\": {\"path\": \"hybrid.txt\", "
                        + "\"content\": \"line1\\nline2\"}</parameter></function></tool_call>");
        assertEquals(ToolCallingAgentLoop.ActionKind.TOOL, parsed.kind());
        assertTrue(parsed.normalized());
    }

    @Test
    void hybridJsonRecoveryRejectsArbitrarySurroundingContent() {
        var parsed = loop.classifyAction(
                "prefix text {\"tool\":\"write_file\",\"arguments\":{\"path\":\"x.txt\","
                        + "\"content\":\"x\"}</parameter></function></tool_call>");
        assertTrue(parsed.kind() != ToolCallingAgentLoop.ActionKind.TOOL,
                "prose-prefixed hybrid must not execute: " + parsed.kind());
    }

    @Test
    void quotedMimoToolCallInProseIsNotExecuted() {
        var parsed = loop.classifyAction(
                "You could write <tool_call><function=write_file> but I already did.");
        assertEquals(ToolCallingAgentLoop.ActionKind.PLAIN, parsed.kind());
    }

    @Test
    void prosePrefixedCompleteMimoToolCallExecutes() throws Exception {
        providers.register(new FakeLlmProvider(
                "Now I'll write the file:<tool_call><function=write_file>"
                        + "<parameter=path>prose-prefix.txt</parameter>"
                        + "<parameter=content>prefixed</parameter></function></tool_call>",
                "<tool_call><function=final><parameter=summary>done</parameter>"
                        + "</function></tool_call>"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-prose-prefix", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write prose-prefix.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals("prefixed",
                Files.readString(temp.resolve("workspace").resolve("prose-prefix.txt")));
    }

    @Test
    void incompleteMimoToolCallInProseRemainsPlain() {
        var parsed = loop.classifyAction(
                "Trying: <tool_call><function=write_file><parameter=path>x");
        assertEquals(ToolCallingAgentLoop.ActionKind.PLAIN, parsed.kind());
    }

    @Test
    void mimoJsonArgumentsBodyWithMissingOuterBraceIsCompletedSafely() {
        var parsed = loop.classifyAction(
                "<tool_call><function=write_file>{\"arguments\": {\"path\": \"mimo-missing-brace.txt\", "
                        + "\"content\": \"brace recovered\"}</function></tool_call>");
        assertEquals(ToolCallingAgentLoop.ActionKind.TOOL, parsed.kind());
    }

    @Test
    void mimoFinalFunctionIsClassifiedAsFinalNotUnknownTool() {
        var parsed = loop.classifyAction(
                "<tool_call><function=final><parameter=summary>All tests pass."
                        + "</parameter></function></tool_call>");
        assertEquals(ToolCallingAgentLoop.ActionKind.FINAL, parsed.kind());
    }

    @Test
    void mimoFinalFunctionCompletesSession() throws Exception {
        providers.register(new FakeLlmProvider(
                "<tool_call><function=write_file><parameter=path>final-mimo.txt</parameter>"
                        + "<parameter=content>ok</parameter></function></tool_call>",
                "<tool_call><function=final><parameter=summary>wrote file</parameter>"
                        + "</function></tool_call>"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-final", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write final-mimo.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertTrue(Files.exists(temp.resolve("workspace").resolve("final-mimo.txt")));
    }

    // ------------------------------------------------------- W9 parser unit tests

    @Test
    void unclosedInvokeIsToolShapedNotPlain() {
        var parsed = loop.classifyAction("<invoke name=\"read_file\"><parameter name=\"path\">x");
        assertEquals(ToolCallingAgentLoop.ActionKind.MALFORMED_TOOL, parsed.kind());
    }

    @Test
    void proseWithoutMarkupIsPlain() {
        var parsed = loop.classifyAction("The file was updated successfully.");
        assertEquals(ToolCallingAgentLoop.ActionKind.PLAIN, parsed.kind());
    }

    @Test
    void quotedExampleInProseIsNotExecuted() {
        // A literal discussion of XML must not be interpreted as a tool call.
        var parsed = loop.classifyAction(
                "You could write <invoke name=\"read_file\"> but I already did.");
        assertEquals(ToolCallingAgentLoop.ActionKind.PLAIN, parsed.kind());
    }

    // ------------------------------------------------------- loop execution (W8)

    @Test
    void bareInvokeExecutesAndCompletes() throws Exception {
        providers.register(new FakeLlmProvider(
                "<invoke name=\"write_file\"><parameter name=\"path\">out.txt</parameter>"
                        + "<parameter name=\"content\">hello</parameter></invoke>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "bare-invoke", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write out.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertTrue(Files.exists(temp.resolve("workspace").resolve("out.txt")));
        assertEquals("hello", Files.readString(temp.resolve("workspace").resolve("out.txt")));
    }

    @Test
    void responseToolCallsWrapperExecutes() throws Exception {
        providers.register(new FakeLlmProvider(
                "<response><tool_calls><invoke name=\"write_file\">"
                        + "<parameter name=\"path\">wrapped.txt</parameter>"
                        + "<parameter name=\"content\">w</parameter></invoke></tool_calls>"
                        + "</response>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "wrapped", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write wrapped.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertTrue(Files.exists(temp.resolve("workspace").resolve("wrapped.txt")));
    }

    @Test
    void nativeToolCallsExecuteExactlyOnceAndReturnResults() throws Exception {
        CountingCalculatorTool.invocations.set(0);
        providers.register(new NativeToolCallProvider(
                List.of(ToolCallSpec.of("calculator", "{\"a\":125,\"b\":37}")),
                "{\"final\":\"result is 4625\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "native", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "compute 125*37");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals(1, CountingCalculatorTool.invocations.get(),
                "native tool call must execute exactly once");
        // The tool result must be fed back into the same conversation.
        boolean resultReturned = ((NativeToolCallProvider) providers.find("fake").orElseThrow())
                .requests().stream().anyMatch(request -> request.messages().stream()
                        .anyMatch(m -> m.content().contains("4625")));
        assertTrue(resultReturned, "native tool result must be returned to the model");
    }

    // ------------------------------------------------------- loop execution (W9)

    @Test
    void malformedToolMarkupCannotCompleteSuccessfully() throws Exception {
        providers.register(new FakeLlmProvider(
                "<invoke name=\"write_file\"><parameter name=\"path\">x</parameter>"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "malformed", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write a file");
        assertEquals(SessionState.FAILED, awaitTerminal(session.getId()).getState());
        boolean diagnostic = sessionService.listMessages(session.getId()).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("PROTOCOL ERROR"));
        assertTrue(diagnostic, "protocol error must be surfaced");
    }

    @Test
    void mimoFunctionParameterDialectExecutesAndCompletes() throws Exception {
        providers.register(new FakeLlmProvider(
                "<tool_call><function=write_file><parameter=path>mimo.txt</parameter>"
                        + "<parameter=content>hello mimo</parameter></function></tool_call>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-params", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write mimo.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals("hello mimo",
                Files.readString(temp.resolve("workspace").resolve("mimo.txt")));
    }

    @Test
    void multipleMimoToolCallsExecuteInOneMessage() throws Exception {
        providers.register(new FakeLlmProvider(
                "<tool_call><function=write_file>{\"path\":\"m1.txt\",\"content\":\"one\"}"
                        + "</function></tool_call>"
                        + "<tool_call><function=write_file>{\"path\":\"m2.txt\",\"content\":\"two\"}"
                        + "</function></tool_call>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-multi", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write two files");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals("one", Files.readString(temp.resolve("workspace").resolve("m1.txt")));
        assertEquals("two", Files.readString(temp.resolve("workspace").resolve("m2.txt")));
    }

    @Test
    void hybridJsonWithXmlTrailerExecutesAndCompletes() throws Exception {
        providers.register(new FakeLlmProvider(
                "{\"tool\": \"write_file\", \"arguments\": {\"path\": \"hybrid-out.txt\", "
                        + "\"content\": \"hybrid body\"}</parameter></function></tool_call>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "hybrid", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write hybrid file");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals("hybrid body",
                Files.readString(temp.resolve("workspace").resolve("hybrid-out.txt")));
    }

    @Test
    void mimoJsonArgumentsBodyWithMissingBraceExecutes() throws Exception {
        providers.register(new FakeLlmProvider(
                "<tool_call><function=write_file>{\"arguments\": {\"path\": \"mimo-brace.txt\", "
                        + "\"content\": \"brace recovered\"}</function></tool_call>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-brace", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write mimo-brace.txt");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        assertEquals("brace recovered",
                Files.readString(temp.resolve("workspace").resolve("mimo-brace.txt")));
    }

    @Test
    void malformedMimoToolMarkupFailsExplicitly() throws Exception {
        providers.register(new FakeLlmProvider(
                "<tool_call><function=write_file><parameter=path>x.txt"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "mimo-malformed", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "write file");
        assertEquals(SessionState.FAILED, awaitTerminal(session.getId()).getState());
        assertTrue(sessionService.listMessages(session.getId()).stream()
                .anyMatch(m -> m.content() != null && m.content().contains("PROTOCOL ERROR")));
    }

    @Test
    void unknownToolInDsmlIsRejectedThenRecovered() throws Exception {
        providers.register(new FakeLlmProvider(
                "<invoke name=\"does_not_exist\"><parameter name=\"x\">y</parameter></invoke>",
                "{\"final\":\"recovered\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "unknown-dsml", workspace.id(), "fake", "fake-model", null, null));
        executor.submit(session.getId(), "do something");
        assertEquals(SessionState.COMPLETED, awaitTerminal(session.getId()).getState());
        boolean reported = sessionService.listMessages(session.getId()).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("Unknown tool 'does_not_exist'"));
        assertTrue(reported);
    }

    @Test
    void blockedToolInDsmlIsNotExecuted() throws Exception {
        CountingCalculatorTool.invocations.set(0);
        providers.register(new FakeLlmProvider(
                "<invoke name=\"calculator\"><parameter name=\"a\">1</parameter>"
                        + "<parameter name=\"b\">2</parameter></invoke>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "blocked-dsml", workspace.id(), "fake", "fake-model", null, null));
        executor.setBlockedTools(session.getId(), List.of("calculator"));
        executor.submit(session.getId(), "compute");
        awaitTerminal(session.getId());
        assertEquals(0, CountingCalculatorTool.invocations.get(),
                "a blocked tool must never execute");
    }

    @Test
    void blockedToolInMimoDialectIsNotExecuted() throws Exception {
        CountingCalculatorTool.invocations.set(0);
        providers.register(new FakeLlmProvider(
                "<tool_call><function=calculator><parameter=a>1</parameter>"
                        + "<parameter=b>2</parameter></function></tool_call>",
                "{\"final\":\"done\"}"));
        var session = sessionService.createSession(new SessionService.CreateSessionRequest(
                "blocked-mimo", workspace.id(), "fake", "fake-model", null, null));
        executor.setBlockedTools(session.getId(), List.of("calculator"));
        executor.submit(session.getId(), "compute");
        awaitTerminal(session.getId());
        assertEquals(0, CountingCalculatorTool.invocations.get(),
                "a blocked MIMO tool call must never execute");
    }

    // ------------------------------------------------------- helpers

    private eu.kalafatic.evocode.core.model.Session awaitTerminal(String sessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            var session = sessionService.getSession(sessionId).orElseThrow();
            if (session.getState().isTerminal()
                    || session.getState() == SessionState.WAITING_FOR_APPROVAL) {
                return session;
            }
            Thread.sleep(40);
        }
        return sessionService.getSession(sessionId).orElseThrow();
    }

    /** A tool that records how many times it was invoked (for exactly-once assertions). */
    public static final class CountingCalculatorTool implements Tool {
        static final AtomicInteger invocations = new AtomicInteger();

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("calculator", "Multiply two integers.",
                    "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"},"
                            + "\"b\":{\"type\":\"integer\"}},\"required\":[\"a\",\"b\"]}",
                    true, ToolScope.SYSTEM);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            invocations.incrementAndGet();
            Object a = arguments.get("a");
            Object b = arguments.get("b");
            long product = ((Number) a).longValue() * ((Number) b).longValue();
            return ToolResult.ok("{\"output\":\"" + product + "\"}");
        }
    }

    /**
     * A provider that returns scripted native tool calls (normalized {@link ToolCallSpec}s)
     * followed by a final answer, recording every request.
     */
    static final class NativeToolCallProvider implements LlmProvider {
        private final List<ToolCallSpec> calls;
        private final String finalText;
        private final List<eu.kalafatic.evocode.config.provider.ChatRequest> requests =
                new ArrayList<>();
        private boolean emittedToolCalls;

        NativeToolCallProvider(List<ToolCallSpec> calls, String finalText) {
            this.calls = calls;
            this.finalText = finalText;
        }

        @Override
        public String providerId() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "Native Tool Call Provider";
        }

        @Override
        public String baseUrl() {
            return "fake://native";
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public List<eu.kalafatic.evocode.config.model.ModelDefinition> listModels() {
            return List.of(new eu.kalafatic.evocode.config.model.ModelDefinition(
                    "fake-model", "Fake Model", "fake", 4096, true));
        }

        @Override
        public eu.kalafatic.evocode.config.provider.ConnectionTestResult testConnection() {
            return eu.kalafatic.evocode.config.provider.ConnectionTestResult.ok("fake");
        }

        @Override
        public ChatResponse complete(
                eu.kalafatic.evocode.config.provider.ChatRequest request) {
            requests.add(request);
            if (!emittedToolCalls) {
                emittedToolCalls = true;
                return ChatResponse.toolCalls("", "stop", 1, 1, calls);
            }
            return new ChatResponse(finalText, "stop", 1, 1);
        }

        List<eu.kalafatic.evocode.config.provider.ChatRequest> requests() {
            return requests;
        }
    }
}
