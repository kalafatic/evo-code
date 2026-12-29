package eu.kalafatic.evocode.harness.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.model.AgentRole;

import java.util.ArrayList;
import java.util.List;

/**
 * Model-backed strategy proposer: asks the planner model to generate materially different
 * alternative approaches from the failure context. Any failure (unavailable model, malformed
 * output) yields an empty list so the deterministic catalog remains the fallback.
 */
public final class ModelStrategyProposer implements StrategyProposer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ProviderRegistry providers;
    private final ModelRouter modelRouter;

    public ModelStrategyProposer(ProviderRegistry providers, ModelRouter modelRouter) {
        this.providers = providers;
        this.modelRouter = modelRouter;
    }

    @Override
    public List<StrategyPlanner.Approach> propose(ProposalContext context) {
        ModelSelection selection = resolve();
        if (selection == null) {
            return List.of();
        }
        try {
            String content = providers.complete(selection.providerId(),
                    new ChatRequest(selection.modelId(),
                            List.of(ChatMessage.system(buildPrompt(context))), 0.4, 1024))
                    .content().strip();
            return parse(content);
        } catch (Exception e) {
            return List.of();
        }
    }

    private ModelSelection resolve() {
        try {
            return modelRouter.resolve(AgentRole.PLANNER);
        } catch (Exception e) {
            try {
                return modelRouter.defaultModel();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private String buildPrompt(ProposalContext context) {
        return "You are an engineering strategy planner. Propose 2 to 3 materially "
                + "DIFFERENT alternative approaches to the goal below, given the failed "
                + "attempt and the evaluator findings. Do not repeat the failed approach.\n\n"
                + "## Goal\n" + context.goal() + "\n\n"
                + "## Previous (failed) attempt\n" + context.previousAttempt() + "\n\n"
                + "## Evaluator findings\n" + context.findings() + "\n\n"
                + "## Recommended action\n" + context.recommendedAction() + "\n\n"
                + "## Relevant prior experience\n" + context.experienceSummary() + "\n\n"
                + "Respond with exactly one JSON array of objects, nothing else:\n"
                + "[{\"name\":\"short unique name\",\"instruction\":\"concrete execution "
                + "instruction\"}]";
    }

    private List<StrategyPlanner.Approach> parse(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        JsonNode node = extractJson(content);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<StrategyPlanner.Approach> result = new ArrayList<>();
        for (JsonNode item : node) {
            String name = item.path("name").asText("").strip();
            String instruction = item.path("instruction").asText("").strip();
            if (name.isBlank() || instruction.isBlank()) {
                continue;
            }
            result.add(new StrategyPlanner.Approach(name, instruction, new String[0]));
        }
        return result;
    }

    private static JsonNode extractJson(String content) {
        String trimmed = content.strip();
        int start = trimmed.indexOf('[');
        int end = trimmed.lastIndexOf(']');
        if (start >= 0 && end > start) {
            trimmed = trimmed.substring(start, end + 1);
        }
        try {
            return MAPPER.readTree(trimmed);
        } catch (Exception e) {
            return null;
        }
    }
}
