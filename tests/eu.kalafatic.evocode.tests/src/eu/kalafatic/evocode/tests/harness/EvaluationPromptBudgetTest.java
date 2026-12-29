package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.evocode.config.routing.DefaultModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.evaluation.EvaluationEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Evaluator evidence must fit the selected model context and keep the output contract. */
class EvaluationPromptBudgetTest {

    @Test
    void oversizedEvidenceIsBoundedAndOutputContractPreserved() {
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        FakeLlmProvider provider = new FakeLlmProvider(
                "{\"verdict\":\"PASS\",\"findings\":\"ok\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"none\"}");
        providers.register(provider);
        EvaluationEngine engine = new EvaluationEngine(providers, new DefaultModelRouter());
        EvaluationEngine.Evaluation evaluation = engine.evaluateWith(
                new EvaluationEngine.Evidence(
                        "goal " + "g".repeat(20000),
                        "summary " + "s".repeat(40000),
                        "changes " + "c".repeat(80000),
                        "build " + "b".repeat(80000)),
                new ModelSelection("fake", "fake-model"));
        assertEquals(EvaluationEngine.Verdict.PASS, evaluation.verdict());
        String prompt = provider.requests().get(0).messages().get(0).content();
        assertTrue(ContextEngine.estimateTokens(prompt) <= 2816,
                "prompt tokens=" + ContextEngine.estimateTokens(prompt));
        assertTrue(prompt.contains("Output contract"), "output contract must remain present");
        assertTrue(prompt.contains("verdict"), "verdict schema must remain present");
        assertTrue(prompt.contains("truncated"), "oversized evidence must be visibly truncated");
    }
}
