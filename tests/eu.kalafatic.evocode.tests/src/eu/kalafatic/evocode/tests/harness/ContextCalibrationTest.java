package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ToolSchema;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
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
import eu.kalafatic.evocode.harness.tool.Tool;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolDefinition;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolResult;
import eu.kalafatic.evocode.harness.tool.ToolScope;
import eu.kalafatic.evocode.repositories.git.JGitEngine;
import eu.kalafatic.evocode.repositories.service.InMemoryWorkspaceService;
import eu.kalafatic.evocode.repositories.service.RepositoryOperations;
import eu.kalafatic.evocode.repositories.workspace.RepositoryWorkspaceManager;
import eu.kalafatic.evocode.harness.session.InMemorySessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Workstream B: provider-aware calibration, tool-schema accounting and compaction. */
class ContextCalibrationTest {

    @TempDir
    Path temp;

    @Test
    void calibratedEstimateIsWithinFivePercentAfterProviderFeedback() {
        ContextEngine.Accounting accounting = new ContextEngine.Accounting();
        // Simulate the two real Qwen3.8 discrepancies observed in Phase 4.
        for (int[] sample : new int[][]{{8700, 5406}, {7780, 11538}, {9305, 5895}}) {
            ContextEngine.Accounting perSample = new ContextEngine.Accounting();
            // Find text whose base estimate equals the simulated estimate.
            String text = "x".repeat(sample[1] * 4);
            perSample.recordProviderUsage(sample[0], sample[1]);
            int calibrated = ContextEngine.estimateTokens(text, perSample);
            double error = Math.abs(calibrated - sample[0]) / (double) sample[0];
            assertTrue(error <= 0.05, "error=" + error + " actual=" + sample[0]
                    + " calibrated=" + calibrated);
        }
        accounting.recordProviderUsage(8700, 5406);
        assertTrue(accounting.safetyFactor() > 1.0);
        assertTrue(accounting.samples() == 1);
    }

    @Test
    void compactionPreservesCheckpointAndStaysWithinBudget() {
        ContextEngine engine = new ContextEngine(null);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system("PRIMARY SYSTEM INSTRUCTIONS"));
        messages.add(ChatMessage.user("Task: implement feature with evidence"));
        for (int i = 0; i < 8; i++) {
            messages.add(ChatMessage.user("Tool result (old-" + i + "): "
                    + "evidence path src/File" + i + ".java " + "x".repeat(600)));
        }
        messages.add(ChatMessage.user("Tool result (newest): latest-test-result PASS"));
        ContextEngine.ContextFit fit = engine.compactToBudget(messages, 500,
                new ContextEngine.Accounting());
        assertTrue(fit.estimatedTokens() <= 500, "estimated=" + fit.estimatedTokens());
        assertEquals("PRIMARY SYSTEM INSTRUCTIONS", fit.messages().get(0).content());
        assertTrue(fit.messages().stream().anyMatch(m -> m.content().startsWith("Task:")));
        assertTrue(fit.messages().stream().anyMatch(m ->
                m.content().contains("latest-test-result")));
        assertTrue(fit.messages().stream().anyMatch(m ->
                m.content().contains("[Context checkpoint]")),
                "dropped history must be folded into an explicit checkpoint");
        assertTrue(fit.droppedMessages() > 0);
    }

    @Test
    void toolSchemaTokensAreAccountedInBudget() {
        List<ToolSchema> schemas = List.of(
                new ToolSchema("read_file", "Read a workspace file",
                        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}"),
                new ToolSchema("write_file", "Write a workspace file",
                        "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},"
                                + "\"content\":{\"type\":\"string\"}}}"));
        int tokens = ContextEngine.estimateToolSchemas(schemas,
                new ContextEngine.Accounting());
        assertTrue(tokens > 30, "schema tokens=" + tokens);
    }

    @Test
    void loopFeedsProviderPromptTokensIntoNextCalibrationAndUsageTelemetry()
            throws Exception {
        Path root = temp.resolve("workspace");
        Files.createDirectories(root);
        Path repoDir = root.resolve("project");
        JGitEngine git = new JGitEngine();
        git.init(repoDir);
        Files.writeString(repoDir.resolve("README.md"), "# Project\n");
        git.commit(repoDir, "seed", "T", "t@example.org");
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {});
        InMemoryWorkspaceService workspaces = new InMemoryWorkspaceService(bus);
        Workspace workspace = workspaces.createWorkspace("cal", WorkspaceMode.LOCAL,
                root.toString());
        workspaces.addRepository(workspace.id(), new RepositoryRef("p1", "project",
                repoDir.toString(), null, "master", RepositoryAccessPolicy.READ_WRITE,
                Instant.now()));
        RepositoryWorkspaceManager wm = new RepositoryWorkspaceManager(git);
        RepositoryOperations ops = new RepositoryOperations(git, wm::repositoryDir);
        DefaultToolRegistry registry = new DefaultToolRegistry();
        registry.register(new MediumOutputTool());
        ToolEngine toolEngine = new ToolEngine(registry, bus);
        InMemorySessionService sessions = new InMemorySessionService(bus, workspaces);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        TokenReportingProvider provider = new TokenReportingProvider(
                "{\"tool\":\"medium_output\",\"arguments\":{}}", "{\"final\":\"done\"}");
        providers.register(provider);
        ToolCallingAgentLoop loop = new ToolCallingAgentLoop(providers, toolEngine, registry,
                new ContextEngine(ops), sessions);
        List<String> usage = new CopyOnWriteArrayList<>();
        bus.subscribe(e -> e.type() == EvoCodeEventType.MODEL_USAGE_RECORDED,
                e -> usage.add(e.dataJson()));
        var session = sessions.createSession(new SessionService.CreateSessionRequest(
                "cal", workspace.id(), "fake", "fake-model", null, null));
        sessions.transition(session.getId(), SessionState.RUNNING);
        var outcome = loop.run(workspace, sessions.getSession(session.getId()).orElseThrow(),
                "run calibration", "fake", "fake-model", Map.of("eventBus", bus), () -> false);
        assertTrue(outcome.success(), outcome.summary() + " / " + outcome.error());
        assertTrue(usage.size() >= 2, "expected two model usage events, got " + usage.size());
        assertTrue(usage.get(0).contains("\"providerPromptTokens\":"));
        assertTrue(usage.get(1).contains("\"calibrationSamples\":1"),
                "second iteration must use provider feedback: " + usage.get(1));
        assertTrue(sessions.getSession(session.getId()).orElseThrow().getMetadata()
                        .keySet().stream().anyMatch(k -> k.startsWith("context.calibration.")),
                "calibration factor must persist in session metadata");
    }

    static final class MediumOutputTool implements Tool {
        @Override public ToolDefinition definition() {
            return new ToolDefinition("medium_output", "Return medium diagnostic output",
                    "{\"type\":\"object\",\"properties\":{}}", true, ToolScope.WORKSPACE);
        }
        @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            return ToolResult.ok("OUT-" + "Z".repeat(3000) + "-END");
        }
    }

    /** Fake provider that reports a realistic token count (roughly 3 chars/token). */
    static final class TokenReportingProvider implements LlmProvider {
        private final List<String> script;
        private int next;

        TokenReportingProvider(String... script) {
            this.script = List.of(script);
        }

        @Override public String providerId() { return "fake"; }
        @Override public String displayName() { return "Token reporting"; }
        @Override public String baseUrl() { return "fake://tokens"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }
        @Override public ChatResponse complete(ChatRequest request) {
            int chars = 0;
            for (ChatMessage message : request.messages()) {
                chars += message.content() == null ? 0 : message.content().length();
                if (message.hasToolCalls()) {
                    for (var call : message.toolCalls()) {
                        chars += call.argumentsJson() == null ? 0 : call.argumentsJson().length();
                    }
                }
            }
            for (ToolSchema schema : request.tools()) {
                chars += schema.name().length() + schema.description().length()
                        + schema.parametersJson().length();
            }
            int actualTokens = Math.max(32, (int) Math.ceil(chars / 3.0)
                    + request.messages().size() * 6);
            String response = next < script.size() ? script.get(next++) : script.get(script.size() - 1);
            return new ChatResponse(response, "stop", actualTokens, 1);
        }
    }
}
