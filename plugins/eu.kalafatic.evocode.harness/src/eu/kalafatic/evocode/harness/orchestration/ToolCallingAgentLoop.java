package eu.kalafatic.evocode.harness.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.provider.ChatResponse;
import eu.kalafatic.evocode.config.provider.ProviderException;
import eu.kalafatic.evocode.config.provider.ProviderRegistry;
import eu.kalafatic.evocode.config.provider.ToolCallSpec;
import eu.kalafatic.evocode.config.provider.ToolSchema;
import eu.kalafatic.evocode.config.runtime.RuntimeRegistry;
import eu.kalafatic.evocode.config.runtime.StreamHandle;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.Workspace;
import eu.kalafatic.evocode.core.intelligence.ContextSnapshot;
import eu.kalafatic.evocode.core.service.AdaptiveIntelligenceService;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.AttachmentService;
import eu.kalafatic.evocode.core.model.ContentAttachment;
import eu.kalafatic.evocode.harness.context.ContextEngine;
import eu.kalafatic.evocode.harness.intelligence.ExplorationBudgetTracker;
import eu.kalafatic.evocode.harness.tool.ToolContext;
import eu.kalafatic.evocode.harness.tool.ToolEngine;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Native EVO-Code agent loop: plans implicitly through tool use, executes tools through the
 * tool engine, and terminates with a structured final message.
 *
 * <p>This is the native harness execution path. No external harness (OpenCode, Claude
 * Code) is involved anywhere.</p>
 */
public final class ToolCallingAgentLoop {

    /**
     * Outcome of one loop execution.
     *
     * @param mutatingToolFailed true when a state-changing tool failed during the run;
     *                           completion must then not be certified from a final
     *                           message alone
     */
    public record Outcome(boolean success, String summary, int iterations, int toolCalls,
                          String error, boolean mutatingToolFailed) {
        public Outcome(boolean success, String summary, int iterations, int toolCalls,
                       String error) {
            this(success, summary, iterations, toolCalls, error, false);
        }
    }

    /** Classification of one model message under the coding-agent protocol. */
    public enum ActionKind {
        /** A well-formed tool invocation. */
        TOOL,
        /** A well-formed final answer. */
        FINAL,
        /** Free text that is not shaped like an action (accepted as a final answer). */
        PLAIN,
        /** Shaped like a tool call but unparseable. Never treated as success. */
        MALFORMED_TOOL,
        /** Parsed JSON that is neither a valid tool call nor a valid final answer. */
        INVALID,
        /** Several valid tool calls in one message (executed sequentially). */
        MULTI
    }

    /** Result of protocol classification, preserving the original text for diagnostics. */
    public record ActionParse(ActionKind kind, JsonNode node, String error,
                              boolean normalized, List<JsonNode> actions) {
        public static ActionParse of(ActionKind kind, JsonNode node) {
            return new ActionParse(kind, node, "", false, List.of());
        }
        public static ActionParse multi(List<JsonNode> actions) {
            return new ActionParse(ActionKind.MULTI, null, "", false,
                    List.copyOf(actions));
        }
        public ActionParse(ActionKind kind, JsonNode node, String error,
                           boolean normalized) {
            this(kind, node, error, normalized, List.of());
        }
    }

    private static final int DEFAULT_MAX_ITERATIONS = 40;
    private static final int DEFAULT_MAX_TOOL_CALLS = 240;
    private static final int DEFAULT_LOOP_MAX_REPEATS = 3;
    private static final int DEFAULT_LOOP_WINDOW_SIZE = 8;
    private static final int DEFAULT_PROVIDER_MAX_RETRIES = 2;
    private static final int MAX_PROTOCOL_ERRORS = 3;
    private static final int REQUESTED_OUTPUT_TOKENS = 4096;

    private final ProviderRegistry providers;
    private final ToolEngine toolEngine;
    private final ToolRegistry toolRegistry;
    private final ContextEngine contextEngine;
    private final SessionService sessionService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final int maxIterations;
    private java.util.function.Supplier<AdaptiveIntelligenceService> intelligenceSupplier =
            () -> null;

    /** Injects optional adaptive intelligence persistence for context snapshots. */
    public void setIntelligenceSupplier(
            java.util.function.Supplier<AdaptiveIntelligenceService> supplier) {
        this.intelligenceSupplier = supplier == null ? () -> null : supplier;
    }

    public ToolCallingAgentLoop(ProviderRegistry providers, ToolEngine toolEngine,
                                ToolRegistry toolRegistry, ContextEngine contextEngine,
                                SessionService sessionService) {
        this(providers, toolEngine, toolRegistry, contextEngine, sessionService,
                DEFAULT_MAX_ITERATIONS);
    }

    public ToolCallingAgentLoop(ProviderRegistry providers, ToolEngine toolEngine,
                                ToolRegistry toolRegistry, ContextEngine contextEngine,
                                SessionService sessionService, int maxIterations) {
        this.providers = providers;
        this.toolEngine = toolEngine;
        this.toolRegistry = toolRegistry;
        this.contextEngine = contextEngine;
        this.sessionService = sessionService;
        this.maxIterations = maxIterations;
    }

    /**
     * Runs the loop for one task until the model emits a final message, the iteration
     * budget is exhausted or cancellation is requested.
     */
    public Outcome run(Workspace workspace, Session session, String task, String providerId,
                       String modelId, java.util.Map<String, Object> services,
                       BooleanSupplier cancellationRequested) {
        final ExplorationBudgetTracker budgetTracker = budgetTracker(services);
        final BooleanSupplier callerCancellation = cancellationRequested;
        final BooleanSupplier effectiveCancellation = () -> callerCancellation.getAsBoolean()
                || (budgetTracker != null && budgetTracker.isExhausted());
        SessionService loopSessionService = (SessionService) services.get("sessionService");
        if (loopSessionService == null) {
            loopSessionService = sessionService;
        }
        final SessionService effectiveSessionService = loopSessionService;
        final boolean readOnlyRole = Boolean.TRUE.equals(services.get("readOnly"));
        final int delegationDepth = intSetting(services, "delegationDepth", 0);
        final boolean delegationAllowed = !Boolean.FALSE.equals(
                services.get("delegationAllowed"));
        // Read-only roles are not advertised mutating tools that cannot execute for them;
        // the ToolEngine policy gate remains the authoritative enforcement layer.
        List<eu.kalafatic.evocode.harness.tool.ToolDefinition> availableDefinitions =
                toolRegistry.definitions().stream()
                        .filter(definition -> (!readOnlyRole || definition.readOnly()
                                || toolRegistry.find(definition.name())
                                        .map(eu.kalafatic.evocode.harness.tool.Tool
                                                ::supportsReadOnlyExecution)
                                        .orElse(false))
                                && (delegationAllowed
                                        || !definition.name().equals("delegate_task")))
                        .toList();
        ContextEngine.ContextBudget budget = ContextEngine.ContextBudget.forModel(
                resolveContextWindow(providerId, modelId), REQUESTED_OUTPUT_TOKENS);
        Object isolatedFlag = services.get("isolatedContext");
        boolean isolatedChild = Boolean.TRUE.equals(isolatedFlag)
                || "true".equalsIgnoreCase(String.valueOf(isolatedFlag));
        java.util.List<ContextEngine.InstructionSource> instructionSources =
                contextEngine.loadInstructionSources(workspace, session);
        String systemPrompt = contextEngine.buildSystemPrompt(workspace, session, task,
                availableDefinitions, instructionSources);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));

        // Ingested platform context (EVO Cognitive Services) and agent profiles:
        // both are rendered as dedicated SYSTEM sections, never mixed with
        // user/assistant history. A delegated child receives an independently
        // constructed bounded context instead of the parent's mutable history.
        List<eu.kalafatic.evocode.core.model.Message> sessionMessages = isolatedChild
                ? List.of() : effectiveSessionService.listMessages(session.getId());
        java.util.List<eu.kalafatic.evocode.core.model.Message> platformContexts = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.evocode.core.model.Message> agentProfiles = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.evocode.core.model.Message> conversationProfiles = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.evocode.core.model.Message> historyMessages = new java.util.ArrayList<>();
        for (eu.kalafatic.evocode.core.model.Message message : sessionMessages) {
            if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"EVO_COGNITIVE_SERVICES\"")) {
                platformContexts.add(message);
            } else if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"EVO_CODE_AGENT_PROFILE\"")) {
                agentProfiles.add(message);
            } else if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"EVO_CODE_CONVERSATION_PROFILE\"")) {
                conversationProfiles.add(message);
            } else {
                historyMessages.add(message);
            }
        }
        if (isolatedChild) {
            Object brief = services.get("isolatedContextBrief");
            messages.add(ChatMessage.system("Delegated child context (independent scope; do not assume "
                    + "parent conversation or sibling work):\n"
                    + (brief == null ? "(no additional brief)" : String.valueOf(brief))));
        }
        for (eu.kalafatic.evocode.core.model.Message platform : platformContexts) {
            try {
                com.fasterxml.jackson.databind.JsonNode envelope =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(platform.content());
                messages.add(ChatMessage.system("Platform context (EVO):\n"
                        + envelope.path("sections").toString()));
            } catch (Exception ignored) {
                messages.add(ChatMessage.system("Platform context (EVO):\n" + platform.content()));
            }
        }
        for (eu.kalafatic.evocode.core.model.Message profile : agentProfiles) {
            try {
                com.fasterxml.jackson.databind.JsonNode envelope =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(profile.content());
                String instructions = envelope.path("instructions").asText("");
                if (!instructions.isBlank()) {
                    messages.add(ChatMessage.system("Agent profile ("
                            + envelope.path("agentName").asText("agent")
                            + "):\n" + instructions));
                }
            } catch (Exception ignored) {
                // malformed profile: ignored, history assembly continues
            }
        }
        for (eu.kalafatic.evocode.core.model.Message profile : conversationProfiles) {
            try {
                com.fasterxml.jackson.databind.JsonNode envelope =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(profile.content());
                String instructions = envelope.path("instructions").asText("");
                if (!instructions.isBlank()) {
                    messages.add(ChatMessage.system("Conversation profile ("
                            + envelope.path("name").asText("default")
                            + "):\n" + instructions));
                }
            } catch (Exception ignored) {
                // malformed profile: ignored, history assembly continues
            }
        }
        Object structuredInput = services.get("structuredInputJson");
        if (structuredInput instanceof String json && !json.isBlank()) {
            String bounded = json.length() > 24_000
                    ? json.substring(0, 24_000) + "…(truncated)" : json;
            messages.add(ChatMessage.system(
                    "Structured user input (machine-readable JSON; associations are "
                            + "authoritative for quotes, comments and attachments):\n"
                            + bounded));
        }
        messages.add(ChatMessage.user("Task: " + task));
        String history = contextEngine.historySummary(historyMessages,
                Math.min(2000, Math.max(64, budget.maxPromptTokens() / 6)));
        if (!history.isBlank() && !isolatedChild) {
            messages.add(ChatMessage.system("Conversation history so far:\n" + history));
        }
        recordContextSnapshot(session, services, isolatedChild, instructionSources,
                systemPrompt, messages, budget);

        int toolCalls = 0;
        int protocolErrors = 0;
        int toolErrors = 0;
        boolean mutatingToolFailed = false;
        java.util.Set<String> blockedTools = java.util.Set.of();
        Object blockedService = services.get("blockedTools");
        if (blockedService instanceof java.util.Collection<?> collection) {
            java.util.Set<String> copy = new java.util.HashSet<>();
            collection.forEach(item -> copy.add(String.valueOf(item)));
            blockedTools = java.util.Set.copyOf(copy);
        }
        // Provider-independent tool schemas for native function calling. Adapters that do
        // not support native tool calling ignore them; the text protocol remains available.
        List<ToolSchema> toolSchemas = availableDefinitions.stream()
                .map(definition -> new ToolSchema(definition.name(), definition.description(),
                        definition.parametersJson()))
                .toList();
        int effectiveMaxIterations = intSetting(services, "maxIterations", maxIterations);
        int maxToolCalls = intSetting(services, "maxToolCalls", DEFAULT_MAX_TOOL_CALLS);
        boolean loopDetectionEnabled = booleanSetting(services, "loopDetectionEnabled", true);
        int loopMaxRepeats = Math.max(1, intSetting(services, "loopMaxRepeats",
                DEFAULT_LOOP_MAX_REPEATS));
        int loopWindowSize = Math.max(loopMaxRepeats, intSetting(services, "loopWindowSize",
                DEFAULT_LOOP_WINDOW_SIZE));
        int maxProviderRetries = Math.max(0, Math.min(5,
                intSetting(services, "providerMaxRetries", DEFAULT_PROVIDER_MAX_RETRIES)));
        ToolLoopGuard loopGuard = new ToolLoopGuard(loopDetectionEnabled, loopMaxRepeats,
                loopWindowSize);
        ContextEngine.Accounting accounting = initialAccounting(effectiveSessionService,
                session, providerId, modelId);
        try {
            int toolOutputTokenBudget = Math.max(128,
                    Math.min(2048, budget.maxPromptTokens() / 8));
            for (int iteration = 0; iteration < effectiveMaxIterations; iteration++) {
                if (effectiveCancellation.getAsBoolean()) {
                    return new Outcome(false, cancellationMessage(budgetTracker, callerCancellation),
                            iteration, toolCalls, null);
                }
                int schemaTokens = ContextEngine.estimateToolSchemas(toolSchemas, accounting);
                int availablePromptTokens = Math.max(512,
                        budget.maxPromptTokens() - schemaTokens);
                ContextEngine.ContextFit fit = contextEngine.compactToBudget(messages,
                        availablePromptTokens, accounting);
                if (fit.droppedMessages() > 0 || fit.truncatedMessages() > 0) {
                    messages.clear();
                    messages.addAll(fit.messages());
                }
                java.util.function.Supplier<ChatResponse> complete = () ->
                        providers instanceof RuntimeRegistry runtimes
                                ? streamCompletion(runtimes, providerId, modelId, messages,
                                        toolSchemas, session.getId(), services,
                                        effectiveCancellation, budget.maxOutputTokens())
                                : providers.complete(providerId, new ChatRequest(modelId,
                                        messages, 0.2, budget.maxOutputTokens(), toolSchemas));
                Completion completion = completeWithRetry(complete, maxProviderRetries,
                        session.getId(), services, effectiveSessionService,
                        effectiveCancellation, iteration);
                ChatResponse response = completion.response();
                publishUsage(services, session.getId(), providerId, modelId, iteration,
                        response, fit, budget, accounting, schemaTokens,
                        completion.retries());
                recordProviderUsage(accounting, effectiveSessionService, session.getId(),
                        providerId, modelId, response.promptTokens(),
                        fit.estimatedTokens() + schemaTokens);
                List<ToolCallSpec> nativeCalls = response.toolCalls();
                String text = response.content() == null ? "" : response.content().strip();

                // Native function calling: the adapter already normalized provider tool
                // calls. Execute them directly and continue the same session.
                if (!nativeCalls.isEmpty()) {
                    NativeResult nativeResult = executeNativeToolCalls(nativeCalls,
                            response.content(), workspace, session, services, messages,
                            effectiveSessionService, blockedTools, effectiveCancellation,
                            toolOutputTokenBudget, loopGuard,
                            providerId, modelId);
                    toolCalls += nativeResult.executed();
                    if (nativeResult.mutatingFailed()) {
                        mutatingToolFailed = true;
                    }
                    if (nativeResult.loopTermination() != null) {
                        return new Outcome(false, nativeResult.loopTermination(), iteration + 1,
                                toolCalls, nativeResult.loopTermination());
                    }
                    if (maxToolCalls > 0 && toolCalls > maxToolCalls) {
                        String message = "Tool-call budget exhausted (" + maxToolCalls
                                + " tool calls)";
                        return new Outcome(false, message, iteration + 1, toolCalls,
                                "TOOL_BUDGET_EXHAUSTED: " + message);
                    }
                    continue;
                }

                if (text.isEmpty() && !effectiveCancellation.getAsBoolean()) {
                    // Reasoning models can return an empty first pass (reasoning-only or a
                    // transient empty completion); retry once before failing.
                    completion = completeWithRetry(complete, maxProviderRetries,
                            session.getId(), services, effectiveSessionService,
                            effectiveCancellation, iteration);
                    response = completion.response();
                    publishUsage(services, session.getId(), providerId, modelId, iteration,
                            response, fit, budget, accounting, schemaTokens,
                            completion.retries());
                    recordProviderUsage(accounting, effectiveSessionService, session.getId(),
                            providerId, modelId, response.promptTokens(),
                            fit.estimatedTokens() + schemaTokens);
                    nativeCalls = response.toolCalls();
                    if (!nativeCalls.isEmpty()) {
                        NativeResult nativeResult = executeNativeToolCalls(nativeCalls,
                                response.content(), workspace, session, services, messages,
                                effectiveSessionService, blockedTools, effectiveCancellation,
                                toolOutputTokenBudget, loopGuard,
                            providerId, modelId);
                        toolCalls += nativeResult.executed();
                        if (nativeResult.mutatingFailed()) {
                            mutatingToolFailed = true;
                        }
                        if (nativeResult.loopTermination() != null) {
                            return new Outcome(false, nativeResult.loopTermination(),
                                    iteration + 1, toolCalls,
                                    nativeResult.loopTermination());
                        }
                        if (maxToolCalls > 0 && toolCalls > maxToolCalls) {
                            String message = "Tool-call budget exhausted (" + maxToolCalls
                                    + " tool calls)";
                            return new Outcome(false, message, iteration + 1, toolCalls,
                                    "TOOL_BUDGET_EXHAUSTED: " + message);
                        }
                        continue;
                    }
                    text = response.content() == null ? "" : response.content().strip();
                }
                if (effectiveCancellation.getAsBoolean()) {
                    return new Outcome(false, cancellationMessage(budgetTracker, callerCancellation),
                            iteration + 1, toolCalls, null);
                }
                if (text.isEmpty()) {
                    // No usable content and no tool call: fail explicitly rather than
                    // pretending the turn completed. Include response diagnostics so a
                    // reasoning-only backend response (e.g. ENR defaults) is distinguishable
                    // from an empty/unsupported provider reply.
                    String responseDiagnostic = "finishReason="
                            + (lastResponseFinishReason(response) == null ? "none"
                            : lastResponseFinishReason(response))
                            + ", reasoningTokens=" + response.reasoningTokens()
                            + ", completionTokens=" + response.completionTokens()
                            + ", incomplete=" + response.incomplete();
                    return new Outcome(false, "Model '" + modelId + "' on runtime '"
                            + providerId + "' produced no usable content (no text and no "
                            + "tool call) after two attempts (" + responseDiagnostic
                            + "). If the backend reports reasoning tokens with empty content "
                            + "(for example ENR default reasoning), configure reasoning "
                            + "disabled/low or increase the output budget.",
                            iteration + 1, toolCalls, null);
                }
                effectiveSessionService.appendMessage(session.getId(), MessageRole.ASSISTANT, text);

                ActionParse parsed = classifyAction(text);
                switch (parsed.kind()) {
                    case PLAIN -> {
                        // Not action-shaped: a genuine prose answer.
                        return new Outcome(true, text, iteration + 1, toolCalls, null,
                                mutatingToolFailed);
                    }
                    case FINAL -> {
                        return new Outcome(true, parsed.node().path("final").asText(text),
                                iteration + 1, toolCalls, null, mutatingToolFailed);
                    }
                    case MALFORMED_TOOL, INVALID -> {
                        protocolErrors++;
                        messages.add(ChatMessage.assistant(text));
                        String diagnostic = parsed.kind() == ActionKind.MALFORMED_TOOL
                                ? "PROTOCOL ERROR: the previous response was shaped like a "
                                        + "tool call but is not valid JSON (" + parsed.error()
                                        + ")."
                                : "PROTOCOL ERROR: the previous response was JSON but "
                                        + "contained neither a string 'tool' nor a string "
                                        + "'final' field.";
                        String corrective = diagnostic + " Respond with exactly one JSON "
                                + "object: {\"tool\":\"<name>\",\"arguments\":{...}} or "
                                + "{\"final\":\"<summary>\"}. Every string value must be "
                                + "valid JSON: escape newlines as \\n, quotes as \\\" and "
                                + "backslashes as \\\\. Do not wrap it in prose or code "
                                + "fences. Do not repeat an action that already succeeded.";
                        messages.add(ChatMessage.user(corrective));
                        effectiveSessionService.appendMessage(session.getId(),
                                MessageRole.SYSTEM, corrective);
                        if (protocolErrors > MAX_PROTOCOL_ERRORS) {
                            return new Outcome(false, "Agent protocol error after "
                                    + protocolErrors + " malformed responses: "
                                    + diagnostic + " | original response: "
                                    + abbreviate(text), iteration + 1, toolCalls,
                                    diagnostic);
                        }
                        continue;
                    }
                    case MULTI -> {
                        for (JsonNode action : parsed.actions()) {
                            String toolName = action.path("tool").asText("");
                            Map<String, Object> arguments = toArguments(
                                    action.get("arguments"));
                            messages.add(ChatMessage.assistant(text));
                            if (isFinalizationSentinel(toolName, arguments)) {
                                String diagnostic = "Finalization requested via "
                                        + "delegate_task(task='final'); delegate_task is for "
                                        + "bounded subtasks. Return a final message instead.";
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.SYSTEM, diagnostic);
                                return new Outcome(false, "FINALIZATION_REQUESTED: "
                                        + diagnostic, iteration + 1, toolCalls,
                                        "FINALIZATION_REQUESTED");
                            }
                            if (blockedTools.contains(toolName)) {
                                String diagnostic = blockedToolDiagnostic(toolName);
                                messages.add(ChatMessage.user("Tool error: " + diagnostic));
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.TOOL, toolName + ": ERROR: " + diagnostic);
                                continue;
                            }
                            var tool = toolRegistry.find(toolName);
                            if (tool.isEmpty()) {
                                String diagnostic = "Unknown tool '" + toolName + "'";
                                messages.add(ChatMessage.user("Tool error: " + diagnostic));
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.TOOL, toolName + ": ERROR: " + diagnostic);
                                continue;
                            }
                            ToolArgumentRepair.Result multiRepair =
                                    ToolArgumentRepair.repairMap(toolName, arguments,
                                            tool.get().definition().parametersJson());
                            if (multiRepair.failed()) {
                                String diagnostic = multiRepair.error();
                                messages.add(ChatMessage.user("Tool error: " + diagnostic));
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.TOOL, toolName + ": ERROR: " + diagnostic);
                                continue;
                            }
                            arguments = multiRepair.arguments();
                            if (multiRepair.repaired()) {
                                publishArgumentRepair(session.getId(), services, toolName,
                                        multiRepair.notes());
                            }
                            ToolContext multiContext = new ToolContext(session, workspace,
                                    java.nio.file.Path.of(workspace.rootPath()),
                                    (eu.kalafatic.evocode.repositories.service
                                            .RepositoryOperations) services.get(
                                                    "repositoryOperations"),
                                    (eu.kalafatic.evocode.config.git.GitAccountManager)
                                            services.get("gitAccounts"),
                                    effectiveCancellation,
                                    message -> effectiveSessionService.appendMessage(
                                            session.getId(), MessageRole.SYSTEM, message),
                                    null, (String) services.get("agentRunId"),
                                    readOnlyRole, delegationDepth, delegationAllowed);
                            try {
                                var multiCall = toolEngine.execute(multiContext, toolName,
                                        arguments);
                                toolCalls++;
                                String output = multiCall.errorMessage() != null
                                        ? "ERROR: " + multiCall.errorMessage()
                                        : multiCall.resultJson() != null
                                                ? extractOutput(multiCall.resultJson()) : "";
                                String modelOutput = contextEngine.truncateToTokens(output,
                                        toolOutputTokenBudget);
                                messages.add(ChatMessage.user("Tool result (" + toolName
                                        + "):\n" + modelOutput));
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.TOOL, toolName + ": " + output);
                                appendToolImages(messages, session.getId(), toolName,
                                        imageAttachmentsFrom(multiCall.resultJson()), services,
                                        effectiveSessionService, providerId, modelId);
                                boolean mutationSucceeded = multiCall.errorMessage() == null
                                        && !tool.get().definition().readOnly()
                                        && !tool.get().supportsReadOnlyExecution();
                                String loopSignal = loopGuard.record(toolName, arguments,
                                        mutationSucceeded);
                                if (loopSignal != null) {
                                    if (loopSignal.startsWith("STOP:")) {
                                        String message = loopSignal.substring(5);
                                        return new Outcome(false, message, iteration + 1,
                                                toolCalls, message);
                                    }
                                    String warning = loopSignal.substring(5);
                                    messages.add(ChatMessage.user(warning));
                                    effectiveSessionService.appendMessage(session.getId(),
                                            MessageRole.SYSTEM, warning);
                                }
                                if (maxToolCalls > 0 && toolCalls > maxToolCalls) {
                                    String message = "Tool-call budget exhausted ("
                                            + maxToolCalls + " tool calls)";
                                    return new Outcome(false, message, iteration + 1,
                                            toolCalls, "TOOL_BUDGET_EXHAUSTED: " + message);
                                }
                            } catch (RuntimeException e) {
                                if (!tool.get().definition().readOnly()
                                        && !(readOnlyRole
                                                && tool.get().supportsReadOnlyExecution())) {
                                    mutatingToolFailed = true;
                                }
                                messages.add(ChatMessage.user("Tool error: " + toolName
                                        + " failed: " + e.getMessage()));
                                String loopSignal = loopGuard.record(toolName, arguments,
                                        false);
                                if (loopSignal != null && loopSignal.startsWith("STOP:")) {
                                    String message = loopSignal.substring(5);
                                    return new Outcome(false, message, iteration + 1,
                                            toolCalls, message);
                                }
                            }
                        }
                        continue;
                    }
                    case TOOL -> {
                        // handled below
                    }
                }

                JsonNode action = parsed.node();
                String toolName = action.path("tool").asText("");
                Map<String, Object> arguments = toArguments(action.get("arguments"));
                messages.add(ChatMessage.assistant(text));

                if (isFinalizationSentinel(toolName, arguments)) {
                    String diagnostic = "Finalization requested via delegate_task(task='final'); "
                            + "delegate_task is for bounded subtasks. Return a final message "
                            + "instead.";
                    effectiveSessionService.appendMessage(session.getId(), MessageRole.SYSTEM,
                            diagnostic);
                    return new Outcome(false, "FINALIZATION_REQUESTED: " + diagnostic,
                            iteration + 1, toolCalls, "FINALIZATION_REQUESTED");
                }
                if (blockedTools.contains(toolName)) {
                    // Approval policy: no persistent/destructive action may execute before
                    // approval. The model must surface the pending action for review.
                    toolErrors++;
                    String diagnostic = blockedToolDiagnostic(toolName);
                    messages.add(ChatMessage.user("Tool error: " + diagnostic));
                    effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                            toolName + ": ERROR: " + diagnostic);
                    if (toolErrors > MAX_PROTOCOL_ERRORS) {
                        return new Outcome(false, diagnostic, iteration + 1, toolCalls,
                                diagnostic);
                    }
                    continue;
                }
                var registeredTool = toolRegistry.find(toolName);
                if (registeredTool.isEmpty()) {
                    toolErrors++;
                    String diagnostic = "Unknown tool '" + toolName + "'. Available tools: "
                            + toolRegistry.definitions().stream()
                                    .map(eu.kalafatic.evocode.harness.tool.ToolDefinition::name)
                                    .sorted().toList();
                    messages.add(ChatMessage.user("Tool error: " + diagnostic
                            + " Choose an available tool or answer with {\"final\":...}."));
                    effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                            toolName + ": ERROR: " + diagnostic);
                    if (toolErrors > MAX_PROTOCOL_ERRORS) {
                        return new Outcome(false, "Unknown tool repeated " + toolErrors
                                + " times: " + diagnostic, iteration + 1, toolCalls,
                                diagnostic);
                    }
                    continue;
                }
                ToolArgumentRepair.Result repair = ToolArgumentRepair.repairMap(toolName,
                        arguments, registeredTool.get().definition().parametersJson());
                if (repair.failed()) {
                    toolErrors++;
                    String diagnostic = repair.error();
                    messages.add(ChatMessage.user("Tool error: " + diagnostic
                            + " Provide a valid JSON argument object."));
                    effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                            toolName + ": ERROR: " + diagnostic);
                    if (toolErrors > MAX_PROTOCOL_ERRORS) {
                        return new Outcome(false, "Invalid tool arguments repeated "
                                + toolErrors + " times: " + diagnostic, iteration + 1,
                                toolCalls, diagnostic);
                    }
                    continue;
                }
                arguments = repair.arguments();
                if (repair.repaired()) {
                    publishArgumentRepair(session.getId(), services, toolName, repair.notes());
                }

                ToolContext toolContext = new ToolContext(session, workspace,
                        java.nio.file.Path.of(workspace.rootPath()),
                        (eu.kalafatic.evocode.repositories.service.RepositoryOperations)
                                services.get("repositoryOperations"),
                        (eu.kalafatic.evocode.config.git.GitAccountManager)
                                services.get("gitAccounts"),
                        effectiveCancellation,
                        message -> effectiveSessionService.appendMessage(session.getId(),
                                MessageRole.SYSTEM, message),
                        null,
                        (String) services.get("agentRunId"),
                        readOnlyRole, delegationDepth, delegationAllowed);
                eu.kalafatic.evocode.core.model.ToolCall call;
                try {
                    call = toolEngine.execute(toolContext, toolName, arguments);
                } catch (RuntimeException e) {
                    // A tool failure is a recoverable observation for the agent, never a
                    // successful completion and never a silent skip.
                    toolErrors++;
                    if (!registeredTool.get().definition().readOnly()
                            && !(readOnlyRole
                                    && registeredTool.get().supportsReadOnlyExecution())) {
                        mutatingToolFailed = true;
                    }
                    String failure = "Tool '" + toolName + "' failed: " + e.getMessage();
                    messages.add(ChatMessage.user("Tool error: " + failure));
                    effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                            toolName + ": ERROR: " + failure);
                    if (toolErrors > MAX_PROTOCOL_ERRORS) {
                        return new Outcome(false, failure, iteration + 1, toolCalls, failure);
                    }
                    continue;
                }
                toolCalls++;
                if (call.errorMessage() != null
                        && !registeredTool.get().definition().readOnly()
                        && !(readOnlyRole
                                && registeredTool.get().supportsReadOnlyExecution())) {
                    mutatingToolFailed = true;
                }
                String toolOutput = call.errorMessage() != null
                        ? "ERROR: " + call.errorMessage()
                        : call.resultJson() != null ? extractOutput(call.resultJson()) : "";
                String modelOutput = contextEngine.truncateToTokens(toolOutput,
                        toolOutputTokenBudget);
                messages.add(ChatMessage.user("Tool result (" + toolName + "):\n"
                        + modelOutput));
                effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                        toolName + ": " + toolOutput);
                appendToolImages(messages, session.getId(), toolName,
                        imageAttachmentsFrom(call.resultJson()), services,
                        effectiveSessionService, providerId, modelId);
                boolean mutationSucceeded = call.errorMessage() == null
                        && !registeredTool.get().definition().readOnly()
                        && !registeredTool.get().supportsReadOnlyExecution();
                String loopSignal = loopGuard.record(toolName, arguments,
                        mutationSucceeded);
                if (loopSignal != null) {
                    if (loopSignal.startsWith("STOP:")) {
                        String message = loopSignal.substring(5);
                        return new Outcome(false, message, iteration + 1, toolCalls,
                                message);
                    }
                    String warning = loopSignal.substring(5);
                    messages.add(ChatMessage.user(warning));
                    effectiveSessionService.appendMessage(session.getId(),
                            MessageRole.SYSTEM, warning);
                }
                if (maxToolCalls > 0 && toolCalls > maxToolCalls) {
                    String message = "Tool-call budget exhausted (" + maxToolCalls
                            + " tool calls)";
                    return new Outcome(false, message, iteration + 1, toolCalls,
                            "TOOL_BUDGET_EXHAUSTED: " + message);
                }
            }
            return new Outcome(false, "Iteration budget exhausted ("
                    + effectiveMaxIterations + " iterations)", effectiveMaxIterations,
                    toolCalls, null);
        } catch (Exception e) {
            if (budgetTracker != null && budgetTracker.isExhausted()) {
                String reason = "Exploration budget exhausted: " + budgetTracker.stopReason();
                return new Outcome(false, reason, 0, toolCalls, "BUDGET_EXHAUSTED: " + reason);
            }
            return new Outcome(false, "Agent loop failed: " + e.getMessage(), 0, toolCalls,
                    e.getMessage());
        }
    }

    private static ExplorationBudgetTracker budgetTracker(java.util.Map<String, Object> services) {
        if (services == null) {
            return null;
        }
        Object value = services.get(ExplorationBudgetTracker.SERVICES_KEY);
        return value instanceof ExplorationBudgetTracker tracker ? tracker : null;
    }

    private static String cancellationMessage(ExplorationBudgetTracker tracker,
                                              BooleanSupplier callerCancellation) {
        if (tracker != null && tracker.isExhausted()) {
            return "Exploration budget exhausted: " + tracker.stopReason();
        }
        return "Cancelled by user";
    }

    private static String lastResponseFinishReason(ChatResponse response) {
        return response == null ? null : response.finishReason();
    }

    private void recordContextSnapshot(Session session, java.util.Map<String, Object> services,
                                       boolean isolatedChild,
                                       java.util.List<ContextEngine.InstructionSource> instructionSources,
                                       String systemPrompt, List<ChatMessage> messages,
                                       ContextEngine.ContextBudget budget) {
        AdaptiveIntelligenceService store = intelligenceSupplier.get();
        if (store == null || session == null) {
            return;
        }
        try {
            java.util.List<String> summaries = new ArrayList<>();
            summaries.add("BASE_SYSTEM_PROMPT tokens=" + ContextEngine.estimateTokens(systemPrompt));
            for (ContextEngine.InstructionSource src : instructionSources) {
                summaries.add(src.kind() + " authority=" + src.authority() + " path=" + src.path()
                        + " status=" + src.status() + " tokens="
                        + ContextEngine.estimateTokens(src.content()));
            }
            if (isolatedChild) {
                summaries.add("CHILD_CONTEXT independent scope");
            } else {
                summaries.add("SESSION_HISTORY bounded messages=" + messages.size());
            }
            int estimated = messages.stream().mapToInt(ContextEngine::estimateTokens).sum();
            Object runId = services.get("agentRunId");
            ContextSnapshot snapshot = new ContextSnapshot(
                    java.util.UUID.randomUUID().toString(), session.getId(),
                    runId == null ? "" : String.valueOf(runId),
                    isolatedChild ? "child" : "session",
                    Math.max(estimated, 0), 0, 0, summaries,
                    contextEngine.detectInstructionConflicts(instructionSources),
                    List.of(), System.currentTimeMillis());
            store.saveContextSnapshot(snapshot);
        } catch (RuntimeException ignored) {
            // provenance persistence is best-effort; never break execution
        }
    }

    /** Result of executing one native tool-call batch. */
    private record NativeResult(int executed, boolean mutatingFailed,
                                String loopTermination) {
        NativeResult(int executed, boolean mutatingFailed) {
            this(executed, mutatingFailed, null);
        }
    }

    /**
     * Executes a batch of provider-normalized tool calls in order, appends the assistant
     * tool-call message and the corresponding tool results to the conversation, and
     * returns the execution accounting. Unknown, blocked and failing tools are surfaced
     * as tool results (never executed) so the model can recover; mutating failures are
     * recorded so completion is never certified from a final message alone.
     */
    private NativeResult executeNativeToolCalls(List<ToolCallSpec> calls, String assistantText,
            Workspace workspace, Session session, Map<String, Object> services,
            List<ChatMessage> messages, SessionService effectiveSessionService,
            java.util.Set<String> blockedTools, BooleanSupplier cancellationRequested,
            int toolOutputTokenBudget, ToolLoopGuard loopGuard, String providerId,
            String modelId) {
        final boolean readOnlyRole = Boolean.TRUE.equals(services.get("readOnly"));
        final int delegationDepth = intSetting(services, "delegationDepth", 0);
        final boolean delegationAllowed = !Boolean.FALSE.equals(
                services.get("delegationAllowed"));
        // One assistant message carrying the native tool calls (so providers that require
        // the assistant tool_calls message round-trip get it), then one TOOL result per
        // call, in order.
        messages.add(ChatMessage.assistant(assistantText == null ? "" : assistantText, calls));
        String sessionAssistant = assistantText != null && !assistantText.isBlank()
                ? assistantText : "[tool calls: " + calls.stream().map(ToolCallSpec::name)
                        .collect(java.util.stream.Collectors.joining(", ")) + "]";
        effectiveSessionService.appendMessage(session.getId(), MessageRole.ASSISTANT,
                sessionAssistant);
        int executed = 0;
        boolean mutatingFailed = false;
        for (ToolCallSpec call : calls) {
            String output;
            String resultJson = null;
            Map<String, Object> arguments = toArguments(call.argumentsJson());
            boolean mutationSucceeded = false;
            boolean recordProgress = false;
            if (isFinalizationSentinel(call.name(), call.argumentsJson())) {
                effectiveSessionService.appendMessage(session.getId(), MessageRole.SYSTEM,
                        "Finalization requested by delegate_task(task='final'); "
                                + "delegate_task is for bounded subtasks. Return a final "
                                + "message instead.");
                return new NativeResult(executed, mutatingFailed,
                        "FINALIZATION_REQUESTED: model requested finalization via "
                                + "delegate_task(task='final') instead of a final message");
            }
            var preTool = toolRegistry.find(call.name());
            String argumentRepairError = null;
            if (preTool.isPresent()) {
                ToolArgumentRepair.Result repair = ToolArgumentRepair.repairJson(call.name(),
                        call.argumentsJson(), preTool.get().definition().parametersJson());
                if (repair.failed()) {
                    argumentRepairError = repair.error();
                } else {
                    arguments = repair.arguments();
                    if (repair.repaired()) {
                        publishArgumentRepair(session.getId(), services, call.name(),
                                repair.notes());
                    }
                }
            }
            if (blockedTools.contains(call.name())) {
                String diagnostic = blockedToolDiagnostic(call.name());
                output = "ERROR: " + diagnostic;
            } else {
                var tool = preTool;
                if (tool.isEmpty()) {
                    output = "ERROR: Unknown tool '" + call.name() + "'. Available tools: "
                            + toolRegistry.definitions().stream()
                                    .map(eu.kalafatic.evocode.harness.tool.ToolDefinition::name)
                                    .sorted().toList();
                } else if (argumentRepairError != null) {
                    output = "ERROR: " + argumentRepairError;
                } else {
                    try {
                        ToolContext context = new ToolContext(session, workspace,
                                java.nio.file.Path.of(workspace.rootPath()),
                                (eu.kalafatic.evocode.repositories.service.RepositoryOperations)
                                        services.get("repositoryOperations"),
                                (eu.kalafatic.evocode.config.git.GitAccountManager)
                                        services.get("gitAccounts"),
                                cancellationRequested,
                                message -> effectiveSessionService.appendMessage(
                                        session.getId(), MessageRole.SYSTEM, message),
                                null, (String) services.get("agentRunId"),
                                readOnlyRole, delegationDepth, delegationAllowed);
                        var toolCall = toolEngine.execute(context, call.name(), arguments);
                        resultJson = toolCall.resultJson();
                        executed++;
                        recordProgress = true;
                        output = toolCall.errorMessage() != null
                                ? "ERROR: " + toolCall.errorMessage()
                                : toolCall.resultJson() != null
                                        ? extractOutput(toolCall.resultJson()) : "";
                        mutationSucceeded = toolCall.errorMessage() == null
                                && !tool.get().definition().readOnly()
                                && !tool.get().supportsReadOnlyExecution();
                        if (toolCall.errorMessage() != null
                                && !tool.get().definition().readOnly()
                                && !(Boolean.TRUE.equals(services.get("readOnly"))
                                        && tool.get().supportsReadOnlyExecution())) {
                            mutatingFailed = true;
                        }
                    } catch (RuntimeException e) {
                        if (!tool.get().definition().readOnly()) {
                            mutatingFailed = true;
                        }
                        recordProgress = true;
                        output = "ERROR: Tool '" + call.name() + "' failed: " + e.getMessage();
                    }
                }
            }
            messages.add(ChatMessage.tool(call.id(),
                    contextEngine.truncateToTokens(output, toolOutputTokenBudget)));
            effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                    call.name() + ": " + output);
            appendToolImages(messages, session.getId(), call.name(),
                    imageAttachmentsFrom(resultJson), services,
                    effectiveSessionService, providerId, modelId);
            if (recordProgress) {
                String loopSignal = loopGuard.record(call.name(), arguments,
                        mutationSucceeded);
                if (loopSignal != null) {
                    if (loopSignal.startsWith("STOP:")) {
                        return new NativeResult(executed, mutatingFailed,
                                loopSignal.substring(5));
                    }
                    String warning = loopSignal.substring(5);
                    messages.add(ChatMessage.user(warning));
                    effectiveSessionService.appendMessage(session.getId(),
                            MessageRole.SYSTEM, warning);
                }
            }
        }
        return new NativeResult(executed, mutatingFailed);
    }

    private static String blockedToolDiagnostic(String toolName) {
        if (toolName != null && toolName.startsWith("desktop_")) {
            return "Tool '" + toolName + "' is blocked by the approval policy. "
                    + "Request explicit user approval before performing persistent/"
                    + "destructive desktop actions; use desktop_inspect read-only inspection "
                    + "meanwhile.";
        }
        return "Tool '" + toolName + "' is blocked by the approval policy. "
                + "Call eclipse_propose_edit with the path, oldText, newText and a reason, "
                + "then answer with a final message; the user must approve before any edit "
                + "is applied.";
    }

    /** True when a parsed delegate_task call is a misused finalization sentinel. */
    private boolean isFinalizationSentinel(String toolName, Map<String, Object> arguments) {
        if (!"delegate_task".equals(toolName) || arguments == null) {
            return false;
        }
        String task = String.valueOf(arguments.get("task") == null ? ""
                : arguments.get("task")).strip().toLowerCase(java.util.Locale.ROOT);
        return task.equals("final") || task.equals("finish") || task.equals("done")
                || task.equals("complete");
    }

    /** True when a native delegate_task call is a misused finalization sentinel. */
    private boolean isFinalizationSentinel(String toolName, String argumentsJson) {
        if (!"delegate_task".equals(toolName)) {
            return false;
        }
        try {
            JsonNode node = mapper.readTree(argumentsJson == null || argumentsJson.isBlank()
                    ? "{}" : argumentsJson);
            String task = node.path("task").asText("").strip().toLowerCase(
                    java.util.Locale.ROOT);
            return task.equals("final") || task.equals("finish") || task.equals("done")
                    || task.equals("complete");
        } catch (Exception e) {
            return false;
        }
    }

    /** Publishes a bounded diagnostic when schema-driven argument repair changed a tool call. */
    private void publishArgumentRepair(String sessionId, Map<String, Object> services,
                                       String toolName, List<String> notes) {
        EventBus eventBus = services == null ? null : (EventBus) services.get("eventBus");
        if (eventBus == null) {
            return;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode data = mapper.createObjectNode();
            data.put("tool", toolName);
            com.fasterxml.jackson.databind.node.ArrayNode list = data.putArray("repairs");
            if (notes != null) {
                notes.forEach(list::add);
            }
            eventBus.publish(StandardEvent.of(EvoCodeEventType.SYSTEM_INFO, sessionId,
                    data.toString()));
        } catch (RuntimeException ignored) {
            // diagnostics must never fail execution
        }
    }

    /** Parses a JSON-arguments string into an argument map (never null). */
    private Map<String, Object> toArguments(String argumentsJson) {
        try {
            JsonNode node = mapper.readTree(argumentsJson == null || argumentsJson.isBlank()
                    ? "{}" : argumentsJson);
            return toArguments(node);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * Streams one completion through a runtime with token-level progress events
     * ({@code MESSAGE_PARTIAL}), blocking until the terminal callback or cancellation.
     * Partial tokens are batched (>= 256 chars or >= 100 ms) to keep the event stream
     * useful without flooding it.
     */
    private ChatResponse streamCompletion(RuntimeRegistry runtimes, String providerId,
                                          String modelId, List<ChatMessage> messages,
                                          List<ToolSchema> tools, String sessionId,
                                          Map<String, Object> services,
                                          BooleanSupplier cancellationRequested,
                                          int maxOutputTokens) {
        StringBuilder buffer = new StringBuilder();
        StringBuilder delta = new StringBuilder();
        long[] lastFlush = {System.currentTimeMillis()};
        final boolean[] terminated = {false};
        final ProviderException[] failure = {null};
        final ChatResponse[] result = {null};
        EventBus eventBus = (EventBus) services.get("eventBus");
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        StreamHandle[] handle = {StreamHandle.noop()};
        handle[0] = runtimes.stream(providerId, new ChatRequest(modelId, messages, 0.2,
                        maxOutputTokens, tools),
                new StreamListener() {
                    @Override
                    public void onToken(String token) {
                        if (token == null || token.isEmpty()) {
                            return;
                        }
                        synchronized (buffer) {
                            buffer.append(token);
                            delta.append(token);
                        }
                        if (eventBus != null) {
                            long now = System.currentTimeMillis();
                            synchronized (buffer) {
                                if (delta.length() >= 256 || now - lastFlush[0] >= 100) {
                                    publishPartial(eventBus, sessionId, delta.toString());
                                    delta.setLength(0);
                                    lastFlush[0] = now;
                                }
                            }
                        }
                    }

                    @Override
                    public void onComplete(StreamResult streamResult) {
                        result[0] = streamResult.response();
                        terminated[0] = true;
                        latch.countDown();
                    }

                    @Override
                    public void onError(ProviderException error) {
                        failure[0] = error;
                        terminated[0] = true;
                        latch.countDown();
                    }
                });
        try {
            while (!terminated[0]) {
                if (cancellationRequested.getAsBoolean()) {
                    handle[0].cancel();
                    if (!latch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                        break;
                    }
                    break;
                }
                if (!latch.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    continue;
                }
                break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handle[0].cancel();
        }
        synchronized (buffer) {
            if (delta.length() > 0 && eventBus != null) {
                publishPartial(eventBus, sessionId, delta.toString());
                delta.setLength(0);
            }
        }
        if (failure[0] != null) {
            throw failure[0];
        }
        if (result[0] != null) {
            // The adapter already aggregated the full response (content + native tool
            // calls + usage). Text protocol content is in the token buffer; merge it
            // while preserving usage/reasoning/finish metadata from the terminal frame.
            ChatResponse completed = result[0];
            if (completed.hasToolCalls()) {
                return completed;
            }
            String mergedContent = buffer.length() > 0 ? buffer.toString()
                    : completed.content();
            return new ChatResponse(mergedContent, completed.finishReason(),
                    completed.promptTokens(), completed.completionTokens(),
                    completed.reasoningTokens(), completed.incomplete(),
                    completed.toolCalls());
        }
        return new ChatResponse(buffer.toString(), null, 0, 0);
    }

    /** Resolves the effective model context window; 0 when discovery has no metadata. */
    private long resolveContextWindow(String providerId, String modelId) {
        if (providers == null || providerId == null || modelId == null) {
            return 0;
        }
        try {
            for (ModelDefinition model : providers.listModels(providerId)) {
                if (modelId.equals(model.id()) && model.contextWindowTokens() > 0) {
                    return model.contextWindowTokens();
                }
            }
        } catch (RuntimeException ignored) {
            // model discovery unavailable: ContextEngine uses its conservative fallback
        }
        return 0;
    }

    private static int intSetting(Map<String, Object> services, String key, int fallback) {
        Object value = services == null ? null : services.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean booleanSetting(Map<String, Object> services, String key,
                                          boolean fallback) {
        Object value = services == null ? null : services.get(key);
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text && !text.isBlank()) {
            return !List.of("false", "off", "0", "no", "disabled")
                    .contains(text.strip().toLowerCase(java.util.Locale.ROOT));
        }
        return fallback;
    }

    /**
     * Bounded tool-loop detector. Equivalent repeated calls (same tool + canonical
     * arguments) without an intervening successful state mutation are treated as a
     * loop. The first detection injects a recovery instruction; the second terminates
     * the task with an explicit reason. Different arguments or any successful
     * mutating tool call reset progress, so legitimate repeated use of one tool is not
     * interrupted.
     */
    private final class ToolLoopGuard {
        private final boolean enabled;
        private final int maxRepeats;
        private final int windowSize;
        private final java.util.ArrayDeque<String> recent = new java.util.ArrayDeque<>();
        private final java.util.Map<String, Integer> warnings = new java.util.HashMap<>();

        ToolLoopGuard(boolean enabled, int maxRepeats, int windowSize) {
            this.enabled = enabled;
            this.maxRepeats = maxRepeats;
            this.windowSize = windowSize;
        }

        String record(String toolName, Map<String, Object> arguments,
                      boolean mutationSucceeded) {
            if (!enabled) {
                return null;
            }
            String signature = canonicalCall(toolName, arguments);
            if (mutationSucceeded && !recent.contains(signature)) {
                // A new, distinct successful mutation is progress. Repeating the exact same
                // successful call (e.g. write_file with identical content) is NOT progress
                // and must be detected; previously any successful mutation cleared history,
                // allowing unbounded no-op write loops.
                recent.clear();
            }
            recent.addLast(signature);
            while (recent.size() > windowSize) {
                recent.removeFirst();
            }
            int count = 0;
            for (String entry : recent) {
                if (entry.equals(signature)) {
                    count++;
                }
            }
            if (count < maxRepeats) {
                return null;
            }
            int warned = warnings.merge(signature, 1, Integer::sum);
            recent.clear();
            if (warned == 1) {
                return "WARN:Repeated equivalent tool call detected (" + toolName
                        + " called " + count + " times without progress). Change the "
                        + "arguments or approach, or provide a final answer; repeating "
                        + "the same call will terminate the task.";
            }
            return "STOP:Tool loop detected: " + toolName + " repeated " + count
                    + " equivalent times without progress ("
                    + abbreviate(signature) + ")";
        }

        private String canonicalCall(String toolName, Map<String, Object> arguments) {
            try {
                JsonNode node = mapper.valueToTree(arguments);
                return toolName + ":" + canonicalJson(node);
            } catch (Exception e) {
                return toolName + ":" + String.valueOf(arguments);
            }
        }
    }

    private static String canonicalJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            java.util.TreeMap<String, JsonNode> sorted = new java.util.TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(),
                    entry.getValue()));
            StringBuilder builder = new StringBuilder("{");
            boolean first = true;
            for (var entry : sorted.entrySet()) {
                if (!first) {
                    builder.append(',');
                }
                first = false;
                builder.append('"').append(escapeJson(entry.getKey())).append("\":")
                        .append(canonicalJson(entry.getValue()));
            }
            return builder.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder builder = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(canonicalJson(node.get(i)));
            }
            return builder.append(']').toString();
        }
        return node.toString();
    }

    private ContextEngine.Accounting initialAccounting(SessionService sessionService,
            Session session, String providerId, String modelId) {
        double initial = 1.0;
        try {
            Session current = sessionService.getSession(session.getId()).orElse(session);
            String stored = current.getMetadata().get(calibrationKey(providerId, modelId));
            if (stored != null && !stored.isBlank()) {
                double parsed = Double.parseDouble(stored.strip());
                if (Double.isFinite(parsed) && parsed > 0) {
                    initial = parsed;
                }
            }
        } catch (RuntimeException ignored) {
            // calibration is best-effort; defaults are always safe
        }
        return new ContextEngine.Accounting(initial);
    }

    private static String calibrationKey(String providerId, String modelId) {
        return "context.calibration." + (providerId == null ? "" : providerId)
                + "." + (modelId == null ? "" : modelId);
    }

    private void recordProviderUsage(ContextEngine.Accounting accounting,
                                     SessionService sessionService, String sessionId,
                                     String providerId, String modelId,
                                     int actualPromptTokens, int estimatedPromptTokens) {
        int beforeSamples = accounting.samples();
        double beforeFactor = accounting.safetyFactor();
        accounting.recordProviderUsage(actualPromptTokens, estimatedPromptTokens);
        if (accounting.samples() == beforeSamples
                || Math.abs(accounting.safetyFactor() - beforeFactor) < 0.0001) {
            return;
        }
        try {
            sessionService.updateMetadata(sessionId, Map.of(
                    calibrationKey(providerId, modelId),
                    String.format(java.util.Locale.ROOT, "%.4f",
                            accounting.safetyFactor())));
        } catch (RuntimeException ignored) {
            // persisted calibration is an optimization; never fail the run
        }
    }

    /** Publishes per-iteration token/context telemetry for benchmark and diagnostics. */
    /** Result of a bounded provider completion attempt sequence. */
    private record Completion(ChatResponse response, int retries) {
    }

    /**
     * Runs one model completion with bounded retry for retryable provider failures
     * (unavailable/rate-limited/timeout/stream interrupted). Non-retryable failures fail
     * fast; cancellation interrupts sleeping/retry immediately. Every retry is auditable.
     */
    private Completion completeWithRetry(java.util.function.Supplier<ChatResponse> complete,
                                         int maxRetries, String sessionId,
                                         Map<String, Object> services,
                                         SessionService effectiveSessionService,
                                         BooleanSupplier cancellationRequested,
                                         int iteration) {
        int retries = 0;
        ExplorationBudgetTracker tracker = budgetTracker(services);
        while (true) {
            if (tracker != null) {
                if (tracker.isExhausted()) {
                    throw new ProviderException("Exploration budget exhausted: "
                            + tracker.stopReason(), ProviderException.Category.INVALID_REQUEST);
                }
                tracker.beginModelAttempt();
            }
            try {
                ChatResponse response = complete.get();
                if (tracker != null) {
                    tracker.recordModelUsage(response.promptTokens(),
                            response.completionTokens(), response.reasoningTokens());
                }
                return new Completion(response, retries);
            } catch (ProviderException error) {
                if (!error.isRetryable() || retries >= maxRetries
                        || cancellationRequested.getAsBoolean()) {
                    throw error;
                }
                retries++;
                long delay = Math.min(2000L, 200L * (1L << Math.min(4, retries - 1)));
                String diagnostic = "Provider error (" + error.category() + ") on iteration "
                        + iteration + ": " + error.getMessage() + "; retry " + retries
                        + "/" + maxRetries + " after " + delay + "ms";
                try {
                    if (effectiveSessionService != null) {
                        effectiveSessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                                diagnostic);
                    }
                } catch (RuntimeException ignored) {
                    // diagnostics must never block recovery
                }
                EventBus eventBus = services == null ? null : (EventBus) services.get("eventBus");
                if (eventBus != null) {
                    try {
                        eventBus.publish(StandardEvent.of(
                                EvoCodeEventType.SYSTEM_INFO, sessionId,
                                "{\"source\":\"provider_retry\",\"category\":\""
                                        + error.category() + "\",\"retry\":" + retries
                                        + ",\"maxRetries\":" + maxRetries
                                        + ",\"delayMs\":" + delay + "}"));
                    } catch (RuntimeException ignored) {
                        // telemetry best effort
                    }
                }
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
            }
        }
    }

    private void publishUsage(Map<String, Object> services, String sessionId,
                              String providerId, String modelId, int iteration,
                              ChatResponse response, ContextEngine.ContextFit fit,
                              ContextEngine.ContextBudget budget,
                              ContextEngine.Accounting accounting, int toolSchemaTokens,
                              int retryAttempts) {
        EventBus eventBus = services == null ? null : (EventBus) services.get("eventBus");
        if (eventBus == null || response == null) {
            return;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode data = mapper.createObjectNode();
            data.put("providerId", providerId == null ? "" : providerId);
            data.put("modelId", modelId == null ? "" : modelId);
            data.put("iteration", iteration);
            data.put("providerRetryAttempts", retryAttempts);
            data.put("promptTokens", response.promptTokens());
            data.put("completionTokens", response.completionTokens());
            data.put("reasoningTokens", response.reasoningTokens());
            data.put("estimatedMessagesPromptTokens", fit.estimatedTokens());
            data.put("toolSchemaTokens", toolSchemaTokens);
            data.put("estimatedPromptTokens", fit.estimatedTokens() + toolSchemaTokens);
            data.put("calibrationFactor", accounting == null ? 1.0
                    : accounting.safetyFactor());
            data.put("calibrationSamples", accounting == null ? 0
                    : accounting.samples());
            data.put("providerPromptTokens", response.promptTokens());
            data.put("contextWindowTokens", budget.contextWindowTokens());
            data.put("maxPromptTokens", budget.maxPromptTokens());
            data.put("maxOutputTokens", budget.maxOutputTokens());
            data.put("droppedMessages", fit.droppedMessages());
            data.put("truncatedMessages", fit.truncatedMessages());
            data.put("finishReason", response.finishReason() == null
                    ? "" : response.finishReason());
            data.put("incomplete", response.incomplete());
            String reasoningSetting = "provider-default";
            try {
                if (providers != null && providerId != null) {
                    var provider = providers.find(providerId);
                    if (provider.isPresent()) {
                        reasoningSetting = eu.kalafatic.evocode.config.provider.ReasoningConfig
                                .effectiveValue(provider.get().getConfiguration());
                    }
                }
            } catch (RuntimeException ignored) {
                // diagnostics must never fail inference telemetry
            }
            data.put("reasoningSetting", reasoningSetting);
            eventBus.publish(StandardEvent.of(EvoCodeEventType.MODEL_USAGE_RECORDED,
                    sessionId, data.toString()));
        } catch (RuntimeException ignored) {
            // telemetry is best-effort; execution must not fail for an event write
        }
    }

    private static void publishPartial(EventBus eventBus, String sessionId, String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        eventBus.publish(StandardEvent.of(EvoCodeEventType.MESSAGE_PARTIAL, sessionId,
                "{\"content\":\"" + escapeJson(delta) + "\"}"));
    }

    private static String escapeJson(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Classifies one model message. A message that is shaped like a tool call but cannot
     * be parsed is reported as {@link ActionKind#MALFORMED_TOOL} and must never be
     * accepted as a final answer. Only free text that is not action-shaped is accepted
     * as a plain answer.
     */
    public ActionParse classifyAction(String text) {
        String trimmed = text == null ? "" : text.strip();
        // Provider-independent DSML-style tool-call markup (fullwidth <｜DSML｜>, bare
        // <invoke>, and <response><tool_calls><invoke> wrappers). Normalize every dialect
        // to the same {"tool": ..., "arguments": {...}} action shape.
        List<ToolCallSpec> dsmlCalls = ToolCallParser.parse(trimmed);
        if (!dsmlCalls.isEmpty()) {
            if (dsmlCalls.size() == 1) {
                if ("final".equals(dsmlCalls.get(0).name())) {
                    return mimoFinalAction(dsmlCalls.get(0));
                }
                return new ActionParse(ActionKind.TOOL,
                        toActionNode(dsmlCalls.get(0)), "", false);
            }
            List<JsonNode> actions = new ArrayList<>();
            for (ToolCallSpec call : dsmlCalls) {
                if ("final".equals(call.name())) {
                    return mimoFinalAction(call);
                }
                actions.add(toActionNode(call));
            }
            return ActionParse.multi(actions);
        }
        if (actionKeyCount(trimmed) > 1) {
            // Real models frequently emit several tool calls in one message. Execute
            // them sequentially instead of dropping work or rejecting a usable plan.
            List<String> objects = splitTopLevelObjects(trimmed);
            List<JsonNode> actions = new ArrayList<>();
            boolean hasFinal = false;
            for (String object : objects) {
                try {
                    JsonNode node = mapper.readTree(object);
                    if (node == null || !node.isObject()) {
                        return new ActionParse(ActionKind.INVALID, null,
                                "one of several actions is not a JSON object", false);
                    }
                    ActionParse classified = classifyNode(node, false);
                    if (classified.kind() == ActionKind.FINAL) {
                        hasFinal = true;
                    }
                    if (classified.kind() == ActionKind.TOOL) {
                        actions.add(node);
                    }
                } catch (Exception e) {
                    return new ActionParse(ActionKind.INVALID, null,
                            "one of several actions is not valid JSON: " + e.getMessage(),
                            false);
                }
            }
            if (!actions.isEmpty() && !hasFinal) {
                return ActionParse.multi(actions);
            }
            return new ActionParse(ActionKind.INVALID, null,
                    "multiple actions were emitted in one message; send exactly one action "
                            + "per message (or tool calls without a final)", false);
        }
        String json = jsonCandidate(trimmed);
        try {
            JsonNode node = mapper.readTree(json);
            if (node == null || node.isMissingNode() || node.isNull()
                    || !node.isObject()) {
                return actionShaped(trimmed)
                        ? new ActionParse(ActionKind.MALFORMED_TOOL, null,
                                "not a JSON object", false)
                        : ActionParse.of(ActionKind.PLAIN, null);
            }
            return classifyNode(node, false);
        } catch (Exception strictFailure) {
            if (!actionShaped(trimmed)) {
                return ActionParse.of(ActionKind.PLAIN, null);
            }
            // Narrow, content-preserving normalization: escape raw control characters
            // inside JSON strings only. No structural or quote rewriting is attempted.
            String normalized = escapeRawControlCharacters(json);
            if (!normalized.equals(json)) {
                try {
                    JsonNode node = mapper.readTree(normalized);
                    if (node != null && node.isObject()) {
                        ActionParse classified = classifyNode(node, true);
                        if (classified.kind() == ActionKind.TOOL
                                || classified.kind() == ActionKind.FINAL) {
                            return classified;
                        }
                    }
                } catch (Exception ignored) {
                    // fall through to hybrid/MIMO recovery and explicit diagnostics
                }
            }
            // Observed MIMO hybrid encoding: a JSON tool object missing only outer
            // closing brace(s) and terminated by XML close tags. The parser validates the
            // complete bounded text and never extracts arbitrary JSON from prose.
            JsonNode hybrid = ToolCallParser.parseHybridJsonAction(trimmed);
            if (hybrid != null) {
                ActionParse classified = classifyNode(hybrid, true);
                if (classified.kind() == ActionKind.TOOL
                        || classified.kind() == ActionKind.FINAL
                        || classified.kind() == ActionKind.INVALID) {
                    return classified;
                }
            }
            return new ActionParse(ActionKind.MALFORMED_TOOL, null,
                    strictFailure.getMessage(), false);
        }
    }

    private ActionParse classifyNode(JsonNode node, boolean normalized) {
        JsonNode tool = node.get("tool");
        JsonNode fin = node.get("final");
        if (tool != null && tool.isTextual() && !tool.asText().isBlank()) {
            JsonNode arguments = node.get("arguments");
            if (arguments != null && !arguments.isObject() && !arguments.isNull()) {
                return new ActionParse(ActionKind.INVALID, null,
                        "'arguments' must be a JSON object", normalized);
            }
            return new ActionParse(ActionKind.TOOL, node, "", normalized);
        }
        if (fin != null && fin.isTextual()) {
            return new ActionParse(ActionKind.FINAL, node, "", normalized);
        }
        if (tool != null && !tool.isTextual()) {
            return new ActionParse(ActionKind.INVALID, null,
                    "'tool' must be a string", normalized);
        }
        if (fin != null && !fin.isTextual()) {
            return new ActionParse(ActionKind.INVALID, null,
                    "'final' must be a string", normalized);
        }
        return new ActionParse(ActionKind.INVALID, null,
                "neither a string 'tool' nor a string 'final' is present", normalized);
    }

    /** Splits concatenated top-level JSON objects at brace depth zero. */
    static List<String> splitTopLevelObjects(String text) {
        List<String> objects = new ArrayList<>();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int start = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(text.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return objects;
    }

    private static int actionKeyCount(String text) {
        if (text == null) {
            return 0;
        }
        int count = 0;
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\"(?:tool|final)\"\\s*:").matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static boolean actionShaped(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.strip();
        if (trimmed.startsWith("{") || trimmed.contains("\"tool\"")
                || trimmed.contains("\"final\"")) {
            return true;
        }
        // Tool-shaped markup that the DSML parser could not normalize (W9): an invoke
        // element whose arguments are malformed, unclosed, or otherwise unparseable must
        // still be treated as a tool attempt, never as a plain final answer.
        return ToolCallParser.toolShaped(trimmed);
    }

    /**
     * MIMO sometimes encodes the final answer as
     * {@code <tool_call><function=final><parameter=summary>...</parameter></function></tool_call>}.
     * Map that dialect onto the canonical FINAL action (never onto an unknown tool).
     */
    private ActionParse mimoFinalAction(ToolCallSpec call) {
        com.fasterxml.jackson.databind.node.ObjectNode node = mapper.createObjectNode();
        String summary = null;
        try {
            JsonNode args = mapper.readTree(call.argumentsJson());
            for (String field : new String[]{"final", "summary", "content", "text"}) {
                JsonNode value = args.path(field);
                if (value.isTextual() && !value.asText().isBlank()) {
                    summary = value.asText();
                    break;
                }
            }
        } catch (Exception ignored) {
            // fall through to raw arguments
        }
        if (summary == null) {
            summary = call.argumentsJson() == null ? "" : call.argumentsJson();
        }
        node.put("final", summary);
        return new ActionParse(ActionKind.FINAL, node, "", false);
    }

    /** Converts a normalized tool call into the internal JSON action shape. */
    private com.fasterxml.jackson.databind.node.ObjectNode toActionNode(ToolCallSpec call) {
        com.fasterxml.jackson.databind.node.ObjectNode node = mapper.createObjectNode();
        node.put("tool", call.name());
        try {
            JsonNode arguments = mapper.readTree(call.argumentsJson());
            node.set("arguments", arguments != null && arguments.isObject()
                    ? arguments : mapper.createObjectNode());
        } catch (Exception e) {
            node.set("arguments", mapper.createObjectNode());
        }
        return node;
    }

    private static String jsonCandidate(String trimmed) {
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1);
        }
        return trimmed;
    }

    /**
     * Escapes literal control characters (newlines, tabs, CR) that appear inside JSON
     * string values. Qwen3-Coder emits multi-line edit payloads this way. The rewrite is
     * limited to string contents: structural characters are never modified.
     */
    static String escapeRawControlCharacters(String json) {
        StringBuilder out = new StringBuilder(json.length() + 32);
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (!inString) {
                out.append(c);
                if (c == '"') {
                    inString = true;
                    escaped = false;
                }
                continue;
            }
            if (escaped) {
                out.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\') {
                out.append(c);
                escaped = true;
                continue;
            }
            if (c == '"') {
                out.append(c);
                inString = false;
                continue;
            }
            switch (c) {
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replace('\n', ' ').strip();
        return compact.length() <= 400 ? compact : compact.substring(0, 400) + "…";
    }

    private Map<String, Object> toArguments(JsonNode node) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return result;
        }
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(),
                toValue(entry.getValue())));
        return result;
    }

    private Object toValue(JsonNode node) {
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isInt()) {
            return node.asInt();
        }
        if (node.isLong()) {
            return node.asLong();
        }
        if (node.isDouble() || node.isFloat()) {
            return node.asDouble();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        return node.toString();
    }

    /** Reads bounded image attachment ids from a ToolEngine result wrapper. */
    private java.util.List<String> imageAttachmentsFrom(String resultJson) {
        if (resultJson == null || resultJson.isBlank()) {
            return java.util.List.of();
        }
        try {
            JsonNode node = mapper.readTree(resultJson);
            JsonNode images = node.path("imageAttachments");
            if (!images.isArray() || images.isEmpty()) {
                return java.util.List.of();
            }
            java.util.List<String> ids = new java.util.ArrayList<>();
            for (JsonNode id : images) {
                if (id.isTextual() && !id.asText().isBlank()) {
                    ids.add(id.asText());
                    if (ids.size() >= 4) {
                        break;
                    }
                }
            }
            return ids;
        } catch (Exception e) {
            return java.util.List.of();
        }
    }

    /**
     * Delivers screenshot attachments to vision-capable models using the existing
     * ChatMessage.images provider contract. When the selected model does not declare
     * image/vision input (or the attachment cannot be resolved), the limitation is
     * reported explicitly in the conversation instead of silently dropping the image.
     */
    private void appendToolImages(java.util.List<ChatMessage> messages, String sessionId,
                                  String toolName, java.util.List<String> attachmentIds,
                                  Map<String, Object> services,
                                  SessionService effectiveSessionService,
                                  String providerId, String modelId) {
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return;
        }
        String limitation;
        if (!supportsVision(providerId, modelId)) {
            limitation = "Image attachment(s) " + attachmentIds + " captured by " + toolName
                    + " but the selected model '" + modelId + "' on runtime '" + providerId
                    + "' does not declare image/vision input. Use semantic accessibility "
                    + "information or the reported coordinates; visual reasoning is "
                    + "unavailable for this model.";
            messages.add(ChatMessage.user(limitation));
            try {
                effectiveSessionService.appendMessage(sessionId, MessageRole.SYSTEM,
                        limitation);
            } catch (RuntimeException ignored) {
                // diagnostics best effort
            }
            return;
        }
        AttachmentService attachments = resolveAttachmentService(services);
        if (attachments == null) {
            limitation = "Image attachment(s) " + attachmentIds + " captured by " + toolName
                    + " but no attachment service is available to load them for the model.";
            messages.add(ChatMessage.user(limitation));
            return;
        }
        java.util.List<String> dataUrls = new java.util.ArrayList<>();
        for (String id : attachmentIds) {
            try {
                var found = attachments.findForSession(id, sessionId)
                        .or(() -> attachments.find(id));
                if (found.isEmpty()) {
                    continue;
                }
                ContentAttachment attachment = found.get();
                if (attachment.sessionId() != null && sessionId != null
                        && !attachment.sessionId().equals(sessionId)) {
                    continue; // never expose another session's screenshot
                }
                if (!attachment.available() || attachment.mimeType() == null
                        || !attachment.mimeType().startsWith("image/")
                        || attachment.storageRef().isBlank()) {
                    continue;
                }
                java.nio.file.Path path = java.nio.file.Path.of(attachment.storageRef());
                if (!java.nio.file.Files.isRegularFile(path)
                        || java.nio.file.Files.size(path) > 8L * 1024L * 1024L) {
                    continue;
                }
                byte[] bytes = java.nio.file.Files.readAllBytes(path);
                dataUrls.add("data:" + attachment.mimeType() + ";base64,"
                        + java.util.Base64.getEncoder().encodeToString(bytes));
                if (dataUrls.size() >= 2) {
                    break;
                }
            } catch (Exception ignored) {
                // unreadable attachment: reported below if none resolved
            }
        }
        if (dataUrls.isEmpty()) {
            limitation = "Image attachment(s) " + attachmentIds + " captured by " + toolName
                    + " could not be resolved to image data for the model.";
            messages.add(ChatMessage.user(limitation));
            return;
        }
        messages.add(ChatMessage.user(
                "Screenshot image(s) from " + toolName + " (attachments " + attachmentIds
                        + "). Inspect the image and verify UI state; identify the strategy "
                        + "and observations honestly.", dataUrls));
    }

    private boolean supportsVision(String providerId, String modelId) {
        if (providers == null || providerId == null || modelId == null) {
            return false;
        }
        try {
            for (ModelDefinition model : providers.listModels(providerId)) {
                if (modelId.equals(model.id())) {
                    for (String capability : model.capabilities()) {
                        if (capability != null && (capability.equalsIgnoreCase("vision")
                                || capability.equalsIgnoreCase("image")
                                || capability.equalsIgnoreCase("images"))) {
                            return true;
                        }
                    }
                    return false;
                }
            }
        } catch (RuntimeException ignored) {
            // model discovery unavailable: do not assume image support
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static AttachmentService resolveAttachmentService(Map<String, Object> services) {
        if (services == null) {
            return null;
        }
        Object raw = services.get("attachmentService");
        if (raw instanceof AttachmentService service) {
            return service;
        }
        if (raw instanceof java.util.function.Supplier<?> supplier) {
            try {
                Object supplied = supplier.get();
                if (supplied instanceof AttachmentService service) {
                    return service;
                }
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private String extractOutput(String resultJson) {
        try {
            JsonNode node = mapper.readTree(resultJson);
            if (node.hasNonNull("output")) {
                return node.get("output").asText("");
            }
            return resultJson;
        } catch (Exception e) {
            return resultJson;
        }
    }
}
