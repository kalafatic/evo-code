package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.model.RepositoryAccessPolicy;
import eu.kalafatic.evocode.core.model.RepositoryRef;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.model.WorkspaceMode;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.orchestration.ToolCallingAgentLoop;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import eu.kalafatic.evocode.harness.tool.DefaultToolRegistry;
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.harness.tools.ReadFileTool;
import eu.kalafatic.evocode.harness.tools.WriteFileTool;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the ETO + llama.cpp non-progress tool-loop root cause:
 * provider context metadata, context compaction protocol integrity, tool-call/result
 * association, repeated-read semantics and loop/cancellation recovery.
 */
class ToolLoopContextRecoveryRemediationTest {

    @TempDir
    Path temp;

    private record Setup(InMemorySessionService sessions, Workspace workspace,
                         RepositoryOperations ops, DefaultProviderRegistry providers,
                         ToolEngine toolEngine, DefaultToolRegistry registry,
                         ContextEngine contextEngine, InMemoryEventBus bus) {
    }

    private Setup setup() throws Exception {
        Path root = temp.resolve("ws");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("a.txt"), "ALPHA\n");
        Files.writeString(repoDir.resolve("b.txt"), "BETA\n");
        git.commit(repoDir, "seed", "T", "t@example.org");

        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("w", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new ReadFileTool());
        registry.register(new WriteFileTool());
        registry.register(new RangeTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        ContextEngine contextEngine = new ContextEngine(ops);
        return new Setup(sessions, workspace, ops, providers, toolEngine, registry,
                contextEngine, bus);
    }

    private ToolCallingAgentLoop loop(Setup s) {
        return new ToolCallingAgentLoop(s.providers(), s.toolEngine(), s.registry(),
                s.contextEngine(), s.sessions());
    }

    private String session(Setup s) {
        var created = s.sessions().createSession(new SessionService.CreateSessionRequest(
                "loop", s.workspace().id(), null, null, null, null));
        s.sessions().transition(created.getId(), SessionState.RUNNING);
        return created.getId();
    }

    private static ChatResponse nativeCalls(ToolCallSpec... calls) {
        return ChatResponse.toolCalls("", "tool_calls", 0, 0, List.of(calls));
    }

    private static ChatResponse finalText(String text) {
        return new ChatResponse("{\"final\":\"" + text + "\"}", "stop", 0, 0);
    }

    @Test
    void nativeToolResultIsRetainedAndDeliveredUnderTightContextBudget() throws Exception {
        Setup s = setup();
        ScriptedNativeProvider provider = new ScriptedNativeProvider(2048,
                nativeCalls(new ToolCallSpec("call-a", "read_file",
                        "{\"path\":\"project/a.txt\"}")),
                finalText("read complete"));
        s.providers().register(provider);
        String sid = session(s);
        // A large task plus small context budget reproduces the original llama.cpp
        // pressure where the previous tool exchange used to be dropped.
        String task = "Inspect project/a.txt and report content. " + "context ".repeat(400);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                task, "native-fake", "fake-model", Map.of(), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(2, provider.requests().size());
        List<ChatMessage> second = provider.requests().get(1).messages();
        int assistantIndex = -1;
        int toolIndex = -1;
        for (int i = 0; i < second.size(); i++) {
            ChatMessage m = second.get(i);
            if (m.role() == eu.kalafatic.evocode.core.model.MessageRole.ASSISTANT
                    && m.hasToolCalls() && "call-a".equals(m.toolCalls().get(0).id())) {
                assistantIndex = i;
            }
            if (m.role() == eu.kalafatic.evocode.core.model.MessageRole.TOOL
                    && "call-a".equals(m.toolCallId())) {
                toolIndex = i;
            }
        }
        assertTrue(assistantIndex >= 0,
                "assistant tool-call message with call id must reach the model: " + second);
        assertTrue(toolIndex > assistantIndex,
                "tool result must follow its assistant call: " + second);
        assertTrue(second.get(toolIndex).content().contains("ALPHA"),
                "tool result content must be returned to the model: "
                        + second.get(toolIndex).content());
        // The request must stay inside the model prompt budget including tool schemas.
        ContextEngine.ContextBudget budget = ContextEngine.ContextBudget.forModel(2048, 4096);
        int schemaTokens = ContextEngine.estimateToolSchemas(
                provider.requests().get(1).tools(), new ContextEngine.Accounting());
        int estimated = second.stream().mapToInt(ContextEngine::estimateTokens).sum();
        assertTrue(estimated <= budget.maxPromptTokens() - schemaTokens,
                "estimated=" + estimated + " budget=" + (budget.maxPromptTokens() - schemaTokens));
    }

    @Test
    void multipleNativeToolCallsInOneResponsePreserveIdsAndResults() throws Exception {
        Setup s = setup();
        ScriptedNativeProvider provider = new ScriptedNativeProvider(32768,
                nativeCalls(
                        new ToolCallSpec("call-1", "read_file",
                                "{\"path\":\"project/a.txt\"}"),
                        new ToolCallSpec("call-2", "read_file",
                                "{\"path\":\"project/b.txt\"}")),
                finalText("both read"));
        s.providers().register(provider);
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "read both", "native-fake", "fake-model", Map.of(), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(2, outcome.toolCalls());
        List<ChatMessage> second = provider.requests().get(1).messages();
        List<ChatMessage> tools = second.stream()
                .filter(m -> m.role() == eu.kalafatic.evocode.core.model.MessageRole.TOOL)
                .toList();
        assertEquals(2, tools.size());
        assertEquals("call-1", tools.get(0).toolCallId());
        assertEquals("call-2", tools.get(1).toolCallId());
        assertTrue(tools.get(0).content().contains("ALPHA"));
        assertTrue(tools.get(1).content().contains("BETA"));
        assertTrue(second.stream().anyMatch(m -> m.hasToolCalls()
                && m.toolCalls().size() == 2));
    }

    @Test
    void repeatedReadsOfDifferentFilesSucceedWithoutLoopTermination() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/a.txt\"}}",
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/b.txt\"}}",
                "{\"final\":\"read both files\"}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "read a and b", "fake", "fake-model",
                Map.of("loopMaxRepeats", 2, "loopWindowSize", 4), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(2, outcome.toolCalls());
        assertTrue(s.sessions().listMessages(sid).stream()
                .anyMatch(m -> "TOOL".equals(m.role().name())
                        && m.content().contains("ALPHA")));
        assertTrue(s.sessions().listMessages(sid).stream()
                .anyMatch(m -> "TOOL".equals(m.role().name())
                        && m.content().contains("BETA")));
    }

    @Test
    void repeatedReadsOfDifferentRangesSucceed() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"read_range\",\"arguments\":{\"path\":\"project/a.txt\","
                        + "\"start\":0,\"end\":2}}",
                "{\"tool\":\"read_range\",\"arguments\":{\"path\":\"project/a.txt\","
                        + "\"start\":2,\"end\":4}}",
                "{\"final\":\"read ranges\"}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "read two ranges", "fake", "fake-model",
                Map.of("loopMaxRepeats", 2, "loopWindowSize", 4), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(2, outcome.toolCalls());
        List<String> toolMessages = s.sessions().listMessages(sid).stream()
                .filter(m -> "TOOL".equals(m.role().name()))
                .map(m -> m.content()).toList();
        assertTrue(toolMessages.get(0).contains("range project/a.txt:0-2"));
        assertTrue(toolMessages.get(1).contains("range project/a.txt:2-4"));
    }

    @Test
    void identicalReadWithoutNewInformationWarnsThenStops() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/a.txt\"}}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "same read", "fake", "fake-model",
                Map.of("loopMaxRepeats", 2, "loopWindowSize", 4), () -> false);
        assertFalse(outcome.success());
        assertTrue(outcome.error() != null
                && outcome.error().contains("Tool loop detected"), String.valueOf(outcome.error()));
        assertTrue(s.sessions().listMessages(sid).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("Repeated equivalent tool call")));
        assertTrue(outcome.toolCalls() <= 4, "loop must be bounded, calls=" + outcome.toolCalls());
    }

    @Test
    void toolFailureIsReturnedToModelAndRecoverySucceeds() throws Exception {
        Setup s = setup();
        ScriptedNativeProvider provider = new ScriptedNativeProvider(32768,
                nativeCalls(new ToolCallSpec("call-missing", "read_file",
                        "{\"path\":\"project/missing.txt\"}")),
                nativeCalls(new ToolCallSpec("call-ok", "read_file",
                        "{\"path\":\"project/a.txt\"}")),
                finalText("recovered after failure"));
        s.providers().register(provider);
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "recover from missing file", "native-fake", "fake-model", Map.of(),
                () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        List<ChatMessage> second = provider.requests().get(1).messages();
        assertTrue(second.stream().anyMatch(m -> m.role()
                == eu.kalafatic.evocode.core.model.MessageRole.TOOL
                && "call-missing".equals(m.toolCallId())
                && m.content().contains("No such file")),
                "tool failure must be surfaced to the model: " + second);
    }

    @Test
    void legitimateRepeatedReadAfterWorkspaceChangeSucceeds() throws Exception {
        Setup s = setup();
        ScriptedNativeProvider provider = new ScriptedNativeProvider(32768,
                nativeCalls(new ToolCallSpec("r1", "read_file",
                        "{\"path\":\"project/a.txt\"}")),
                nativeCalls(new ToolCallSpec("w1", "write_file",
                        "{\"path\":\"project/a.txt\",\"content\":\"CHANGED\\n\"}")),
                nativeCalls(new ToolCallSpec("r2", "read_file",
                        "{\"path\":\"project/a.txt\"}")),
                finalText("re-read after change"));
        s.providers().register(provider);
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "read, change, re-read", "native-fake", "fake-model",
                Map.of("loopMaxRepeats", 2, "loopWindowSize", 4), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(3, outcome.toolCalls());
        List<ChatMessage> last = provider.requests().get(3).messages();
        List<ChatMessage> tools = last.stream()
                .filter(m -> m.role() == eu.kalafatic.evocode.core.model.MessageRole.TOOL)
                .toList();
        assertEquals(3, tools.size());
        assertTrue(tools.get(0).content().contains("ALPHA"));
        assertTrue(tools.get(2).content().contains("CHANGED"));
    }

    @Test
    void recoveryAfterDetectedNonProgressLoopCompletesWhenApproachChanges() throws Exception {
        Setup s = setup();
        s.providers().register(new FakeLlmProvider(
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/a.txt\"}}",
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/a.txt\"}}",
                "{\"tool\":\"read_file\",\"arguments\":{\"path\":\"project/b.txt\"}}",
                "{\"final\":\"changed approach\"}"));
        String sid = session(s);
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "warn then recover", "fake", "fake-model",
                Map.of("loopMaxRepeats", 2, "loopWindowSize", 4), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertEquals(3, outcome.toolCalls());
        assertTrue(s.sessions().listMessages(sid).stream()
                .anyMatch(m -> m.content() != null
                        && m.content().contains("Repeated equivalent tool call")));
    }

    @Test
    void cancellationDuringToolLoopTerminatesPromptly() throws Exception {
        Setup s = setup();
        ScriptedNativeProvider provider = new ScriptedNativeProvider(32768,
                nativeCalls(new ToolCallSpec("c1", "read_file",
                        "{\"path\":\"project/a.txt\"}")),
                finalText("should not be reached"));
        s.providers().register(provider);
        String sid = session(s);
        // Cancel after the first assistant response has been processed and the tool ran.
        var outcome = loop(s).run(s.workspace(), s.sessions().getSession(sid).orElseThrow(),
                "cancel loop", "native-fake", "fake-model", Map.of(),
                () -> provider.requests().size() >= 1);
        assertFalse(outcome.success());
        assertTrue(outcome.summary().contains("Cancelled by user"), outcome.summary());
        assertEquals(1, outcome.toolCalls());
        assertEquals(1, provider.requests().size());
    }

    @Test
    void compactionKeepsCompleteToolExchangeAndCheckpointsOlderHistory() {
        ContextEngine engine = new ContextEngine(null);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("PRIMARY SYSTEM " + "s".repeat(2000)));
        messages.add(ChatMessage.user("Task: implement " + "t".repeat(2000)));
        messages.add(ChatMessage.assistant("", List.of(
                new ToolCallSpec("old-1", "read_file", "{\"path\":\"old\"}"))));
        messages.add(ChatMessage.tool("old-1", "OLD-RESULT " + "o".repeat(1400)));
        messages.add(ChatMessage.assistant("", List.of(
                new ToolCallSpec("new-2", "read_file", "{\"path\":\"new\"}"))));
        messages.add(ChatMessage.tool("new-2",
                "HEAD-NEW " + "n".repeat(500) + " TAIL-NEW"));
        var fit = engine.compactToBudget(messages, 300, new ContextEngine.Accounting());
        assertTrue(fit.estimatedTokens() <= 300, "estimated=" + fit.estimatedTokens());
        long assistantNew = fit.messages().stream()
                .filter(m -> m.hasToolCalls() && m.toolCalls().stream()
                        .anyMatch(c -> "new-2".equals(c.id())))
                .count();
        long toolNew = fit.messages().stream()
                .filter(m -> m.role() == eu.kalafatic.evocode.core.model.MessageRole.TOOL
                        && "new-2".equals(m.toolCallId()))
                .count();
        assertEquals(1, assistantNew, "assistant tool call must be kept with its result");
        assertEquals(1, toolNew, "newest tool result must not be dropped");
        assertTrue(fit.messages().stream().anyMatch(m -> "new-2".equals(m.toolCallId())
                && m.content().contains("HEAD-NEW") && m.content().contains("TAIL-NEW")));
        assertFalse(fit.messages().stream().anyMatch(m -> m.role()
                == eu.kalafatic.evocode.core.model.MessageRole.TOOL
                && "old-1".equals(m.toolCallId())), "older exchange may be dropped");
        assertFalse(fit.messages().stream().anyMatch(m -> m.hasToolCalls() && m.toolCalls()
                .stream().anyMatch(c -> "old-1".equals(c.id()))),
                "dropped tool result must not leave a dangling call id");
        assertTrue(fit.messages().stream().anyMatch(m -> m.content().contains("[Context checkpoint]")));
        assertTrue(fit.truncatedMessages() > 0);
        assertTrue(fit.droppedMessages() > 0);
    }

    @Test
    void compactionNeverLeavesDanglingToolCallOrOrphanResult() {
        ContextEngine engine = new ContextEngine(null);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("SYSTEM"));
        messages.add(ChatMessage.user("Task: fix"));
        messages.add(ChatMessage.assistant("", List.of(
                new ToolCallSpec("m1", "read_file", "{\"path\":\"a\"}"),
                new ToolCallSpec("m2", "read_file", "{\"path\":\"b\"}"),
                new ToolCallSpec("m3", "read_file", "{\"path\":\"c\"}"),
                new ToolCallSpec("m4", "read_file", "{\"path\":\"d\"}"),
                new ToolCallSpec("m5", "read_file", "{\"path\":\"e\"}"))));
        for (int i = 1; i <= 5; i++) {
            messages.add(ChatMessage.tool("m" + i, "RESULT-" + i + " " + "r".repeat(900)));
        }
        // A 256-token budget leaves room for the pinned messages but not the huge unit.
        var fit = engine.compactToBudget(messages, 256, new ContextEngine.Accounting());
        assertTrue(fit.estimatedTokens() <= 256, "estimated=" + fit.estimatedTokens());
        boolean hasAssistant = fit.messages().stream().anyMatch(ChatMessage::hasToolCalls);
        long toolCount = fit.messages().stream()
                .filter(m -> m.role() == eu.kalafatic.evocode.core.model.MessageRole.TOOL)
                .count();
        if (hasAssistant) {
            assertEquals(5, toolCount, "kept tool call batch must retain every result id");
        } else {
            assertEquals(0, toolCount, "dropped tool call batch must not leave orphan results");
        }
    }

    /** Read-only tool with explicit range arguments (different args = different operation). */
    private static final class RangeTool implements Tool {
        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("read_range",
                    "Read a bounded range from a workspace file.",
                    "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},"
                            + "\"start\":{\"type\":\"integer\"},\"end\":{\"type\":\"integer\"}},"
                            + "\"required\":[\"path\",\"start\",\"end\"]}",
                    true, ToolScope.WORKSPACE);
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return ToolResult.ok("range " + arguments.get("path") + ":"
                    + arguments.get("start") + "-" + arguments.get("end"));
        }
    }

    /** Scripted provider returning native tool calls and recording complete requests. */
    private static final class ScriptedNativeProvider implements LlmProvider {
        private final Deque<ChatResponse> responses = new ArrayDeque<>();
        private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        private final long contextWindow;

        ScriptedNativeProvider(long contextWindow, ChatResponse... script) {
            this.contextWindow = contextWindow;
            for (ChatResponse response : script) {
                responses.addLast(response);
            }
        }

        @Override
        public String providerId() {
            return "native-fake";
        }

        @Override
        public String displayName() {
            return "Native Scripted Provider";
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
        public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "native-fake",
                    contextWindow, true));
        }

        @Override
        public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("fake");
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            ChatResponse next = responses.size() > 1
                    ? responses.removeFirst() : responses.peekFirst();
            return next == null ? new ChatResponse("{\"final\":\"done\"}", "stop", 0, 0)
                    : next;
        }

        @Override
        public Map<String, String> getConfiguration() {
            return Map.of();
        }

        List<ChatRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
