package eu.kalafatic.dcode.tests.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.kalafatic.dcode.config.provider.DefaultProviderRegistry;
import eu.kalafatic.dcode.config.routing.DefaultModelRouter;
import eu.kalafatic.dcode.config.routing.ModelSelection;
import eu.kalafatic.dcode.harness.evaluation.EvaluationEngine;
import org.junit.jupiter.api.Test;

/**
 * Evaluator model selection: the session's model is used unless an EVALUATOR override is
 * explicitly configured; an unusable model produces an explicit INCONCLUSIVE verdict and
 * is never silently substituted.
 */
class EvaluationModelSelectionTest {

    private EvaluationEngine engine(DefaultModelRouter router) {
        DefaultProviderRegistry providers = new DefaultProviderRegistry();
        providers.register(FakeLlmProvider.withId("session-runtime",
                "{\"verdict\":\"PASS\",\"findings\":\"ok\",\"confidence\":\"high\","
                        + "\"recommendedAction\":\"\"}"));
        return new EvaluationEngine(providers, router);
    }

    @Test
    void sessionSelectionIsUsedWhenNoEvaluatorOverrideExists() {
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("other-runtime", "other-model");
        ModelSelection session = new ModelSelection("session-runtime", "fake-model");
        assertEquals(session, engine(router).resolveModel(session),
                "evaluator must use the session model, not the router default");
    }

    @Test
    void incompatibleEvaluatorModelIsInconclusiveNotSubstituted() {
        DefaultModelRouter router = new DefaultModelRouter();
        router.setDefaultModel("other-runtime", "other-model");
        EvaluationEngine engine = engine(router);
        EvaluationEngine.Evaluation evaluation = engine.evaluateWith(
                new EvaluationEngine.Evidence("goal", "summary", "changes", "build"),
                new ModelSelection("session-runtime", "missing-model"));
        assertEquals(EvaluationEngine.Verdict.INCONCLUSIVE, evaluation.verdict());
        assertTrue(evaluation.findings().contains("not available"), evaluation.findings());
        assertEquals("session-runtime", evaluation.providerId());
        assertEquals("missing-model", evaluation.modelId());
    }
}
