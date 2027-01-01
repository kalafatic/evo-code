package eu.kalafatic.evocode.harness.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.routing.ModelRouter;
import eu.kalafatic.evocode.config.routing.ModelSelection;
import eu.kalafatic.evocode.core.model.AgentRole;
import eu.kalafatic.evocode.harness.context.ContextEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Independent evaluation: an evidence-based verdict produced by a separate model
 * (the {@link AgentRole#EVALUATOR} role) rather than the implementing agent. The evaluator
 * reasons over actual evidence (the goal, the change sets, the implementer's summary) and
 * returns a structured verdict that drives acceptance, rework or rejection.
 *
 * <p>This is a single reasoning completion, deliberately distinct from the coding-agent
 * tool loop: the evaluator assesses evidence rather than performing work, so it has no
 * tool access and cannot modify the workspace.</p>
 */
public final class EvaluationEngine {

    /** Structured evaluation verdicts. */
    public enum Verdict {
        PASS,
        PASS_WITH_LIMITATIONS,
        NEEDS_REWORK,
        FAIL,
        BLOCKED,
        INCONCLUSIVE
    }

    /**
     * Machine-readable evaluation details. Fields that a caller does not supply are
     * explicitly "NOT_PROVIDED"/empty rather than fabricated.
     */
    public record StructuredEvaluation(
            String taskId,
            String workspaceId,
            String verdict,
            boolean accepted,
            String buildResult,
            String testResult,
            String hiddenTestResult,
            List<String> securityChecks,
            List<String> changedFiles,
            List<String> unexpectedFiles,
            List<String> architecturalViolations,
            String acceptanceDecision,
            List<String> evidenceReferences,
            List<String> failureReasons,
            String findings,
            String confidence,
            String recommendedAction
    ) {
        public StructuredEvaluation {
            securityChecks = securityChecks == null ? List.of() : List.copyOf(securityChecks);
            changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
            unexpectedFiles = unexpectedFiles == null ? List.of() : List.copyOf(unexpectedFiles);
            architecturalViolations = architecturalViolations == null
                    ? List.of() : List.copyOf(architecturalViolations);
            evidenceReferences = evidenceReferences == null ? List.of() : List.copyOf(evidenceReferences);
            failureReasons = failureReasons == null ? List.of() : List.copyOf(failureReasons);
            taskId = taskId == null ? "" : taskId;
            workspaceId = workspaceId == null ? "" : workspaceId;
            buildResult = buildResult == null ? "NOT_PROVIDED" : buildResult;
            testResult = testResult == null ? "NOT_PROVIDED" : testResult;
            hiddenTestResult = hiddenTestResult == null ? "NOT_PROVIDED" : hiddenTestResult;
        }

        public String toJson() {
            try {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("taskId", taskId);
                map.put("workspaceId", workspaceId);
                map.put("verdict", verdict);
                map.put("accepted", accepted);
                map.put("buildResult", buildResult);
                map.put("testResult", testResult);
                map.put("hiddenTestResult", hiddenTestResult);
                map.put("securityChecks", securityChecks);
                map.put("changedFiles", changedFiles);
                map.put("unexpectedFiles", unexpectedFiles);
                map.put("architecturalViolations", architecturalViolations);
                map.put("acceptanceDecision", acceptanceDecision);
                map.put("evidenceReferences", evidenceReferences);
                map.put("failureReasons", failureReasons);
                map.put("findings", findings);
                map.put("confidence", confidence);
                map.put("recommendedAction", recommendedAction);
                return new ObjectMapper().writeValueAsString(map);
            } catch (Exception e) {
                return "{}";
            }
        }
    }

    /** One evaluation result with its provenance and optional structured details. */
    public record Evaluation(
            Verdict verdict,
            String findings,
            String confidence,
            String recommendedAction,
            String providerId,
            String modelId,
            String summary,
            StructuredEvaluation structured
    ) {
        /** Backward-compatible constructor for callers that only need the core fields. */
        public Evaluation(Verdict verdict, String findings, String confidence,
                          String recommendedAction, String providerId, String modelId,
                          String summary) {
            this(verdict, findings, confidence, recommendedAction, providerId, modelId,
                    summary, null);
        }

        public boolean accepted() {
            return verdict == Verdict.PASS || verdict == Verdict.PASS_WITH_LIMITATIONS;
        }

        public boolean needsRework() {
            return verdict == Verdict.NEEDS_REWORK;
        }
    }

    /**
     * The evidence package the evaluator reasons over. The original four fields remain
     * supported; optional structured fields carry task/workspace identity and explicit
     * verification/security/architecture evidence so the result is machine-readable.
     */
    public record Evidence(
            String goal,
            String implementerSummary,
            String changeSummary,
            String buildTestEvidence,
            String taskId,
            String workspaceId,
            String buildResult,
            String testResult,
            String hiddenTestResult,
            List<String> securityChecks,
            List<String> changedFiles,
            List<String> unexpectedFiles,
            List<String> architecturalViolations,
            List<String> evidenceReferences
    ) {
        public Evidence {
            goal = goal == null ? "" : goal;
            implementerSummary = implementerSummary == null ? "" : implementerSummary;
            changeSummary = changeSummary == null ? "" : changeSummary;
            buildTestEvidence = buildTestEvidence == null ? "" : buildTestEvidence;
            taskId = taskId == null ? "" : taskId;
            workspaceId = workspaceId == null ? "" : workspaceId;
            buildResult = buildResult == null ? "NOT_PROVIDED" : buildResult;
            testResult = testResult == null ? "NOT_PROVIDED" : testResult;
            hiddenTestResult = hiddenTestResult == null ? "NOT_PROVIDED" : hiddenTestResult;
            securityChecks = securityChecks == null ? List.of() : List.copyOf(securityChecks);
            changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
            unexpectedFiles = unexpectedFiles == null ? List.of() : List.copyOf(unexpectedFiles);
            architecturalViolations = architecturalViolations == null
                    ? List.of() : List.copyOf(architecturalViolations);
            evidenceReferences = evidenceReferences == null ? List.of() : List.copyOf(evidenceReferences);
        }

        /** Original four-field evidence constructor (backward compatible). */
        public Evidence(String goal, String implementerSummary, String changeSummary,
                        String buildTestEvidence) {
            this(goal, implementerSummary, changeSummary, buildTestEvidence,
                    "", "", "NOT_PROVIDED", "NOT_PROVIDED", "NOT_PROVIDED",
                    List.of(), List.of(), List.of(), List.of(), List.of());
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ProviderRegistry providers;
    private final ModelRouter modelRouter;

    public EvaluationEngine(ProviderRegistry providers, ModelRouter modelRouter) {
        this.providers = providers;
        this.modelRouter = modelRouter;
    }

    /**
     * Produces an independent verdict for the given evidence. The evaluator model is the
     * {@link AgentRole#EVALUATOR} role override when configured, otherwise the given
     * fallback selection (the implementing agent's model).
     */
    public Evaluation evaluate(Evidence evidence, ModelSelection fallback) {
        return evaluateWith(evidence, resolveModel(fallback));
    }

    /**
     * Runs the evaluation with an explicitly resolved model. The model must exist on its
     * runtime: an incompatible or missing evaluator model produces an explicit
     * INCONCLUSIVE verdict instead of a silent substitution.
     */
    public Evaluation evaluateWith(Evidence evidence, ModelSelection selection) {
        return evaluateWith(evidence, selection, null);
    }

    /**
     * Evaluation overload that reports provider-reported usage to an optional observer so
     * exploratory budget accounting includes actual evaluation requests/tokens.
     */
    public Evaluation evaluateWith(Evidence evidence, ModelSelection selection,
                                   java.util.function.Consumer<ChatResponse> responseObserver) {
        Evidence safeEvidence = evidence == null
                ? new Evidence("", "", "", "") : evidence;
        String unavailable = incompatibility(selection);
        if (unavailable != null) {
            return inconclusive(safeEvidence, selection,
                    "Independent evaluation could not run: " + unavailable,
                    "unknown", "Configure a compatible evaluator provider/model",
                    List.of(unavailable));
        }
        String prompt = buildBoundedPrompt(safeEvidence, selection);
        String content;
        try {
            ChatResponse response = providers.complete(selection.providerId(),
                    new ChatRequest(selection.modelId(),
                            List.of(ChatMessage.system(prompt),
                                    ChatMessage.user(EVALUATION_USER_TURN)),
                            0.2, 2048));
            if (responseObserver != null && response != null) {
                responseObserver.accept(response);
            }
            content = response == null || response.content() == null
                    ? "" : response.content().strip();
        } catch (ProviderException e) {
            // A failed evaluator must not corrupt the process: degrade to an
            // inconclusive verdict that keeps the task answerable rather than claiming
            // success or silently failing the implementation.
            return inconclusive(safeEvidence, selection,
                    "Independent evaluation could not run: " + e.getMessage(),
                    "unknown", "Re-run evaluation after restoring the evaluator model",
                    List.of("provider_error: " + e.getMessage()));
        }
        Evaluation parsed = parse(content, selection, safeEvidence);
        return applyHardGates(safeEvidence, parsed);
    }

    /**
     * Deterministic hard gates cannot be overridden by model self-assessment. A recorded
     * build/test/hidden/security/architecture failure forces FAIL even if the semantic
     * evaluator returned PASS/PASS_WITH_LIMITATIONS. When evidence is NOT_PROVIDED, the
     * existing evaluator path is preserved (explicit limitation, never fabricated).
     */
    private Evaluation applyHardGates(Evidence evidence, Evaluation evaluation) {
        List<String> gates = new ArrayList<>();
        if (failedEvidence(evidence.buildResult())) {
            gates.add("build=" + evidence.buildResult());
        }
        if (failedEvidence(evidence.testResult())) {
            gates.add("test=" + evidence.testResult());
        }
        if (failedEvidence(evidence.hiddenTestResult())) {
            gates.add("hidden=" + evidence.hiddenTestResult());
        }
        for (String check : evidence.securityChecks()) {
            String lower = check == null ? "" : check.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("fail") || lower.contains("denied") || lower.contains("violation")) {
                gates.add("security=" + check);
            }
        }
        if (!evidence.architecturalViolations().isEmpty()) {
            gates.add("architecture=" + evidence.architecturalViolations());
        }
        if (!evidence.unexpectedFiles().isEmpty()) {
            gates.add("unexpectedFiles=" + evidence.unexpectedFiles());
        }
        if (gates.isEmpty()) {
            return evaluation;
        }
        String gateText = String.join("; ", gates);
        if (evaluation.accepted() || evaluation.verdict() == Verdict.INCONCLUSIVE
                || evaluation.verdict() == Verdict.NEEDS_REWORK) {
            String findings = "Deterministic hard gate failed: " + gateText
                    + ". Model verdict '" + evaluation.verdict()
                    + "' cannot override deterministic evidence."
                    + (evaluation.findings() == null || evaluation.findings().isBlank()
                        ? "" : " Original findings: " + evaluation.findings());
            StructuredEvaluation structured = new StructuredEvaluation(
                    evidence.taskId(), evidence.workspaceId(), Verdict.FAIL.name(), false,
                    evidence.buildResult(), evidence.testResult(),
                    evidence.hiddenTestResult(), evidence.securityChecks(),
                    evidence.changedFiles(), evidence.unexpectedFiles(),
                    evidence.architecturalViolations(), Verdict.FAIL.name(),
                    evidence.evidenceReferences(), List.of(gateText), findings,
                    "high", "Fix deterministic failure before re-evaluation");
            return new Evaluation(Verdict.FAIL, findings, "high",
                    "Fix deterministic failure before re-evaluation",
                    evaluation.providerId(), evaluation.modelId(), evaluation.summary(),
                    structured);
        }
        return evaluation;
    }

    private static boolean failedEvidence(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.isBlank() || normalized.equals("NOT_PROVIDED")
                || normalized.startsWith("PASS") || normalized.equals("SUCCESS")) {
            return false;
        }
        return normalized.startsWith("FAIL") || normalized.contains(": FAILED")
                || normalized.contains(" BUILD FAILED") || normalized.contains(" TEST FAILED")
                || normalized.contains("TIMED_OUT") || normalized.contains("TIMEOUT")
                || normalized.contains("CANCELLED") || normalized.contains("EXIT CODE: 1")
                || normalized.contains("BUILD FAILURE");
    }

    /** Bounded user turn required by chat templates (e.g. Qwen3.8) that reject system-only requests. */
    public static final String EVALUATION_USER_TURN =
            "Evaluate the provided evidence now. Return the JSON verdict object only.";

    private Evaluation inconclusive(Evidence evidence, ModelSelection selection,
                                    String findings, String confidence,
                                    String recommendedAction, List<String> reasons) {
        String providerId = selection == null ? "" : selection.providerId();
        String modelId = selection == null ? "" : selection.modelId();
        StructuredEvaluation structured = new StructuredEvaluation(
                evidence.taskId(), evidence.workspaceId(), Verdict.INCONCLUSIVE.name(),
                false, evidence.buildResult(), evidence.testResult(),
                evidence.hiddenTestResult(), evidence.securityChecks(),
                evidence.changedFiles(), evidence.unexpectedFiles(),
                evidence.architecturalViolations(), "INCONCLUSIVE",
                evidence.evidenceReferences(), reasons, findings, confidence,
                recommendedAction);
        return new Evaluation(Verdict.INCONCLUSIVE, findings, confidence,
                recommendedAction, providerId, modelId, "", structured);
    }

    /**
     * Resolves the evaluator model. Priority: an explicitly configured EVALUATOR role
     * override, otherwise the session's selection (the fallback). The router default is
     * only consulted when there is no session selection. Never invents a model.
     */
    public ModelSelection resolveModel(ModelSelection fallback) {
        if (fallback != null && fallback.providerId() != null
                && !fallback.providerId().isBlank()
                && fallback.modelId() != null && !fallback.modelId().isBlank()) {
            // An explicit evaluator override takes precedence; without one the session
            // selection is the authoritative evaluator model.
            if (modelRouter.overriddenRoles().contains(AgentRole.EVALUATOR)) {
                return modelRouter.resolve(AgentRole.EVALUATOR);
            }
            return fallback;
        }
        try {
            return modelRouter.resolve(AgentRole.EVALUATOR);
        } catch (ProviderException e) {
            return fallback;
        }
    }

    /** Returns null when the selection is usable, otherwise a precise reason. */
    private String incompatibility(ModelSelection selection) {
        if (selection == null || selection.providerId() == null
                || selection.providerId().isBlank() || selection.modelId() == null
                || selection.modelId().isBlank()) {
            return "no evaluator provider/model is configured";
        }
        if (providers.find(selection.providerId()).isEmpty()) {
            return "provider '" + selection.providerId() + "' is not registered";
        }
        try {
            boolean available = providers.listModels(selection.providerId()).stream()
                    .anyMatch(model -> selection.modelId().equals(model.id()));
            if (!available) {
                return "model '" + selection.modelId() + "' is not available on provider '"
                        + selection.providerId() + "'";
            }
        } catch (RuntimeException e) {
            return "model discovery failed for provider '" + selection.providerId()
                    + "': " + e.getMessage();
        }
        return null;
    }

    /**
     * Builds the evaluator prompt within the selected model's prompt-token budget.
     * Evidence sections are truncated proportionally so a large diff/build log cannot
     * overflow a small context window or push the output contract out of the prompt.
     */
    private String buildBoundedPrompt(Evidence evidence, ModelSelection selection) {
        int maxPromptTokens = promptBudget(selection)
                - ContextEngine.estimateTokens(EVALUATION_USER_TURN) - 8;
        String prompt = buildPrompt(evidence);
        if (ContextEngine.estimateTokens(prompt) <= maxPromptTokens) {
            return prompt;
        }
        ContextEngine context = new ContextEngine(null);
        String emptyTemplate = buildPrompt(new Evidence("", "", "", ""));
        int available = Math.max(384, maxPromptTokens
                - ContextEngine.estimateTokens(emptyTemplate));
        int goalBudget = Math.max(64, available / 10);
        int summaryBudget = Math.max(96, available * 2 / 10);
        int changesBudget = Math.max(128, available * 3 / 10);
        int buildBudget = Math.max(128, available - goalBudget - summaryBudget
                - changesBudget);
        Evidence bounded = new Evidence(
                context.truncateToTokens(evidence.goal(), goalBudget),
                context.truncateToTokens(evidence.implementerSummary(), summaryBudget),
                context.truncateToTokens(evidence.changeSummary(), changesBudget),
                context.truncateToTokens(evidence.buildTestEvidence(), buildBudget),
                evidence.taskId(), evidence.workspaceId(), evidence.buildResult(),
                evidence.testResult(), evidence.hiddenTestResult(),
                evidence.securityChecks(), evidence.changedFiles(),
                evidence.unexpectedFiles(), evidence.architecturalViolations(),
                evidence.evidenceReferences());
        String boundedPrompt = buildPrompt(bounded);
        if (ContextEngine.estimateTokens(boundedPrompt) <= maxPromptTokens) {
            return boundedPrompt;
        }
        // Template overhead estimate can differ slightly with content; trim evidence
        // further while preserving the output contract.
        int excess = ContextEngine.estimateTokens(boundedPrompt) - maxPromptTokens + 32;
        int targetBuild = Math.max(64, buildBudget - excess);
        bounded = new Evidence(bounded.goal(), bounded.implementerSummary(),
                bounded.changeSummary(),
                context.truncateToTokens(bounded.buildTestEvidence(), targetBuild),
                evidence.taskId(), evidence.workspaceId(), evidence.buildResult(),
                evidence.testResult(), evidence.hiddenTestResult(),
                evidence.securityChecks(), evidence.changedFiles(),
                evidence.unexpectedFiles(), evidence.architecturalViolations(),
                evidence.evidenceReferences());
        return buildPrompt(bounded);
    }

    private int promptBudget(ModelSelection selection) {
        long contextWindow = 0;
        try {
            if (selection != null && selection.providerId() != null) {
                for (ModelDefinition model : providers.listModels(selection.providerId())) {
                    if (selection.modelId() != null && selection.modelId().equals(model.id())
                            && model.contextWindowTokens() > 0) {
                        contextWindow = model.contextWindowTokens();
                        break;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // model discovery unavailable: use conservative fallback budget
        }
        return ContextEngine.ContextBudget.forModel(contextWindow, 2048).maxPromptTokens();
    }

    private String buildPrompt(Evidence evidence) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are an independent engineering evaluator. Assess whether the "
                + "implementation actually achieves the goal, using only the evidence "
                + "provided. You cannot modify the workspace.\n\n");
        prompt.append("## Goal\n").append(evidence.goal()).append("\n\n");
        prompt.append("## Implementer summary\n")
                .append(evidence.implementerSummary()).append("\n\n");
        prompt.append("## Actual changes\n").append(evidence.changeSummary()).append("\n\n");
        prompt.append("## Build and test evidence\n")
                .append(evidence.buildTestEvidence()).append("\n\n");
        prompt.append("## Structured evidence\n");
        prompt.append("- taskId: ").append(evidence.taskId()).append('\n');
        prompt.append("- workspaceId: ").append(evidence.workspaceId()).append('\n');
        prompt.append("- buildResult: ").append(evidence.buildResult()).append('\n');
        prompt.append("- testResult: ").append(evidence.testResult()).append('\n');
        prompt.append("- hiddenTestResult: ").append(evidence.hiddenTestResult()).append('\n');
        prompt.append("- securityChecks: ").append(evidence.securityChecks()).append('\n');
        prompt.append("- changedFiles: ").append(evidence.changedFiles()).append('\n');
        prompt.append("- unexpectedFiles: ").append(evidence.unexpectedFiles()).append('\n');
        prompt.append("- architecturalViolations: ")
                .append(evidence.architecturalViolations()).append('\n');
        prompt.append("- evidenceReferences: ").append(evidence.evidenceReferences())
                .append("\n\n");
        prompt.append("## Evaluation criteria\n");
        prompt.append("- Is the goal actually achieved, or only claimed?\n");
        prompt.append("- Are requirements met, and are any gaps explicit?\n");
        prompt.append("- Is the change correct, minimal and consistent with the codebase?\n");
        prompt.append("- Is verification evidence (build/test) present and plausible?\n\n");
        prompt.append("## Output contract\n");
        prompt.append("Respond with exactly one JSON object and nothing else:\n");
        prompt.append("{\"verdict\":\"PASS|PASS_WITH_LIMITATIONS|NEEDS_REWORK|FAIL|BLOCKED|"
                + "INCONCLUSIVE\",\"findings\":\"...\",\"confidence\":\"high|medium|low\","
                + "\"recommendedAction\":\"...\"}\n");
        prompt.append("- PASS: goal achieved with adequate evidence.\n");
        prompt.append("- PASS_WITH_LIMITATIONS: achieved, with explicit remaining limitations.\n");
        prompt.append("- NEEDS_REWORK: close but specific defects must be fixed.\n");
        prompt.append("- FAIL: the implementation does not achieve the goal.\n");
        prompt.append("- BLOCKED: a genuine blocker prevents completion.\n");
        prompt.append("- INCONCLUSIVE: insufficient evidence to decide.\n");
        return prompt.toString();
    }

    private Evaluation parse(String content, ModelSelection selection, Evidence evidence) {
        JsonNode node = extractJson(content);
        Verdict verdict = Verdict.INCONCLUSIVE;
        String findings = content;
        String confidence = "unknown";
        String recommendedAction = "";
        List<String> failureReasons = new ArrayList<>();
        if (node != null && node.isObject()) {
            verdict = parseVerdict(node.path("verdict").asText(""));
            findings = node.path("findings").asText(content);
            confidence = node.path("confidence").asText("unknown");
            recommendedAction = node.path("recommendedAction").asText("");
            if (verdict == Verdict.INCONCLUSIVE) {
                failureReasons.add("evaluator returned INCONCLUSIVE or unparseable verdict");
            } else if (verdict == Verdict.FAIL || verdict == Verdict.BLOCKED
                    || verdict == Verdict.NEEDS_REWORK) {
                failureReasons.add(findings);
            }
        } else {
            failureReasons.add("malformed evaluation response (no JSON object)");
        }
        StructuredEvaluation structured = new StructuredEvaluation(
                evidence.taskId(), evidence.workspaceId(), verdict.name(),
                verdict == Verdict.PASS || verdict == Verdict.PASS_WITH_LIMITATIONS,
                evidence.buildResult(), evidence.testResult(),
                evidence.hiddenTestResult(), evidence.securityChecks(),
                evidence.changedFiles(), evidence.unexpectedFiles(),
                evidence.architecturalViolations(), verdict.name(),
                evidence.evidenceReferences(), failureReasons, findings, confidence,
                recommendedAction);
        return new Evaluation(verdict, findings, confidence, recommendedAction,
                selection.providerId(), selection.modelId(), content, structured);
    }

    /** Extracts the first JSON object from the response (tolerates surrounding text). */
    private static JsonNode extractJson(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String trimmed = content.strip();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            trimmed = trimmed.substring(start, end + 1);
        }
        try {
            JsonNode node = MAPPER.readTree(trimmed);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Verdict parseVerdict(String raw) {
        if (raw == null || raw.isBlank()) {
            return Verdict.INCONCLUSIVE;
        }
        try {
            return Verdict.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return Verdict.INCONCLUSIVE;
        }
    }
}
