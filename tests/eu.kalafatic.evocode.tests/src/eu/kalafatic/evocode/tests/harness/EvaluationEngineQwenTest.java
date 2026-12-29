package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ConnectionTestResult;
import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.provider.LlmProvider;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Workstream D: evaluator request compatibility and structured machine-readable results. */
class EvaluationEngineQwenTest {

    private static final class CapturingProvider implements LlmProvider {
        private final String response;
        private final boolean fail;
        final List<ChatRequest> requests = new ArrayList<>();

        CapturingProvider(String response, boolean fail) {
            this.response = response;
            this.fail = fail;
        }
        @Override public String providerId() { return "fake"; }
        @Override public String displayName() { return "Capture"; }
        @Override public String baseUrl() { return "fake://capture"; }
        @Override public boolean isLocal() { return true; }
        @Override public List<ModelDefinition> listModels() {
            return List.of(new ModelDefinition("fake-model", "Fake", "fake", 32768, true));
        }
        @Override public ConnectionTestResult testConnection() {
            return ConnectionTestResult.ok("ok");
        }
        @Override public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            if (fail) {
                throw new ProviderException("simulated failure",
                        ProviderException.Category.PROVIDER_UNAVAILABLE);
            }
            return new ChatResponse(response, "stop", 10, 10);
        }
    }

    private EvaluationEngine.Evidence evidence() {
        return new EvaluationEngine.Evidence(
                "implement greeting", "wrote greeting", "diff --git a/Greeter.java b/Greeter.java",
                "mvn test: 4 tests passed", "task-1", "ws-1", "PASS", "PASS", "PASS",
                List.of("sandbox: PASS"), List.of("src/Greeter.java"), List.of(),
                List.of(), List.of("build-log-1", "test-log-1"));
    }

    @Test
    void evaluatorRequestHasSystemAndUserTurnsAndNoTools() {
        CapturingProvider provider = new CapturingProvider(
                "{\"verdict\":\"PASS\",\"findings\":\"good\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"none\"}", false);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        EvaluationEngine engine = new EvaluationEngine(providers, new DefaultModelRouter());
        var evaluation = engine.evaluateWith(evidence(), new ModelSelection("fake", "fake-model"));
        assertTrue(evaluation.accepted());
        ChatRequest request = provider.requests.get(0);
        assertTrue(request.messages().size() >= 2,
                "Qwen3.8 requires a user turn; system-only requests fail");
        assertEquals(MessageRole.SYSTEM, request.messages().get(0).role());
        assertEquals(MessageRole.USER, request.messages().get(1).role());
        assertTrue(request.messages().get(1).content().contains("Evaluate"));
        assertTrue(request.tools().isEmpty(), "evaluator must not receive tool access");
    }

    @Test
    void evaluationReturnsMachineReadableStructuredDetails() {
        CapturingProvider provider = new CapturingProvider(
                "{\"verdict\":\"PASS_WITH_LIMITATIONS\",\"findings\":\"minor gap\","
                        + "\"confidence\":\"medium\",\"recommendedAction\":\"document\"}", false);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(provider);
        EvaluationEngine engine = new EvaluationEngine(providers, new DefaultModelRouter());
        var evaluation = engine.evaluateWith(evidence(), new ModelSelection("fake", "fake-model"));
        assertNotNull(evaluation.structured());
        var s = evaluation.structured();
        assertEquals("task-1", s.taskId());
        assertEquals("ws-1", s.workspaceId());
        assertEquals("PASS", s.buildResult());
        assertEquals("PASS", s.testResult());
        assertEquals("PASS", s.hiddenTestResult());
        assertEquals(List.of("sandbox: PASS"), s.securityChecks());
        assertEquals(List.of("src/Greeter.java"), s.changedFiles());
        assertEquals(List.of("build-log-1", "test-log-1"), s.evidenceReferences());
        assertTrue(s.accepted());
        String json = s.toJson();
        assertTrue(json.contains("\"taskId\":\"task-1\""));
        assertTrue(json.contains("\"acceptanceDecision\":\"PASS_WITH_LIMITATIONS\""));
    }

    @Test
    void malformedAndProviderFailureResponsesAreInconclusiveWithFailureReasons() {
        CapturingProvider malformed = new CapturingProvider("not json at all", false);
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(malformed);
        EvaluationEngine engine = new EvaluationEngine(providers, new DefaultModelRouter());
        var result = engine.evaluateWith(evidence(), new ModelSelection("fake", "fake-model"));
        assertEquals(EvaluationEngine.Verdict.INCONCLUSIVE, result.verdict());
        assertFalse(result.accepted());
        assertTrue(result.structured().failureReasons().stream()
                .anyMatch(r -> r.contains("malformed")));

        CapturingProvider failing = new CapturingProvider("", true);
        DefaultProviderRegistry providers2 = new DefaultProviderRegistry();
        providers2.register(failing);
        EvaluationEngine engine2 = new EvaluationEngine(providers2, new DefaultModelRouter());
        var result2 = engine2.evaluateWith(evidence(), new ModelSelection("fake", "fake-model"));
        assertEquals(EvaluationEngine.Verdict.INCONCLUSIVE, result2.verdict());
        assertTrue(result2.structured().failureReasons().stream()
                .anyMatch(r -> r.contains("provider_error")));
    }
}
