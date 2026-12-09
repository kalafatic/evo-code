package eu.kalafatic.dcode.harness.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.kalafatic.dcode.config.provider.ChatMessage;
import eu.kalafatic.dcode.config.provider.ChatRequest;
import eu.kalafatic.dcode.config.provider.ProviderException;
import eu.kalafatic.dcode.config.provider.ProviderRegistry;
import eu.kalafatic.dcode.config.runtime.RuntimeRegistry;
import eu.kalafatic.dcode.config.runtime.StreamHandle;
import eu.kalafatic.dcode.config.runtime.StreamListener;
import eu.kalafatic.dcode.config.runtime.StreamResult;
import eu.kalafatic.dcode.core.event.DCodeEventType;
import eu.kalafatic.dcode.core.event.EventBus;
import eu.kalafatic.dcode.core.event.StandardEvent;
import eu.kalafatic.dcode.core.model.MessageRole;
import eu.kalafatic.dcode.core.model.Session;
import eu.kalafatic.dcode.core.model.Workspace;
import eu.kalafatic.dcode.core.service.SessionService;
import eu.kalafatic.dcode.harness.context.ContextEngine;
import eu.kalafatic.dcode.harness.tool.ToolContext;
import eu.kalafatic.dcode.harness.tool.ToolEngine;
import eu.kalafatic.dcode.harness.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Native DCode agent loop: plans implicitly through tool use, executes tools through the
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
    private static final int MAX_PROTOCOL_ERRORS = 3;

    private final ProviderRegistry providers;
    private final ToolEngine toolEngine;
    private final ToolRegistry toolRegistry;
    private final ContextEngine contextEngine;
    private final SessionService sessionService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final int maxIterations;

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
        SessionService loopSessionService = (SessionService) services.get("sessionService");
        if (loopSessionService == null) {
            loopSessionService = sessionService;
        }
        final SessionService effectiveSessionService = loopSessionService;
        String systemPrompt = contextEngine.buildSystemPrompt(workspace, session, task,
                toolRegistry.definitions());
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));

        // Ingested platform context (EVO Cognitive Services) and agent profiles:
        // both are rendered as dedicated SYSTEM sections, never mixed with
        // user/assistant history.
        List<eu.kalafatic.dcode.core.model.Message> sessionMessages =
                effectiveSessionService.listMessages(session.getId());
        java.util.List<eu.kalafatic.dcode.core.model.Message> platformContexts = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.dcode.core.model.Message> agentProfiles = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.dcode.core.model.Message> conversationProfiles = new java.util.ArrayList<>();
        java.util.List<eu.kalafatic.dcode.core.model.Message> historyMessages = new java.util.ArrayList<>();
        for (eu.kalafatic.dcode.core.model.Message message : sessionMessages) {
            if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"EVO_COGNITIVE_SERVICES\"")) {
                platformContexts.add(message);
            } else if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"DCODE_AGENT_PROFILE\"")) {
                agentProfiles.add(message);
            } else if (message.role() == MessageRole.SYSTEM && message.content() != null
                    && message.content().startsWith("{\"source\":\"DCODE_CONVERSATION_PROFILE\"")) {
                conversationProfiles.add(message);
            } else {
                historyMessages.add(message);
            }
        }
        for (eu.kalafatic.dcode.core.model.Message platform : platformContexts) {
            try {
                com.fasterxml.jackson.databind.JsonNode envelope =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(platform.content());
                messages.add(ChatMessage.system("Platform context (EVO):\n"
                        + envelope.path("sections").toString()));
            } catch (Exception ignored) {
                messages.add(ChatMessage.system("Platform context (EVO):\n" + platform.content()));
            }
        }
        for (eu.kalafatic.dcode.core.model.Message profile : agentProfiles) {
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
        for (eu.kalafatic.dcode.core.model.Message profile : conversationProfiles) {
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
        String history = contextEngine.historySummary(historyMessages);
        if (!history.isBlank()) {
            messages.add(ChatMessage.system("Conversation history so far:\n" + history));
        }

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
        try {
            for (int iteration = 0; iteration < maxIterations; iteration++) {
                if (cancellationRequested.getAsBoolean()) {
                    return new Outcome(false, "Cancelled by user", iteration, toolCalls, null);
                }
                java.util.function.Supplier<String> completeText = () ->
                        providers instanceof RuntimeRegistry runtimes
                                ? streamCompletion(runtimes, providerId, modelId, messages,
                                        session.getId(), services, cancellationRequested)
                                : providers.complete(providerId, new ChatRequest(modelId,
                                        messages, 0.2, 4096)).content().strip();
                String text = completeText.get();
                if (text.isEmpty() && !cancellationRequested.getAsBoolean()) {
                    // Reasoning models can return an empty first pass (reasoning-only or a
                    // transient empty completion); retry once before failing.
                    text = completeText.get();
                }
                if (text.isEmpty()) {
                    // No usable content and no tool call: fail explicitly rather than
                    // pretending the turn completed.
                    return new Outcome(false, "Model '" + modelId + "' on runtime '"
                            + providerId + "' produced no usable content (no text and no "
                            + "tool call) after two attempts. The response may have been "
                            + "reasoning-only, empty, or an error was surfaced separately.",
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
                            if (blockedTools.contains(toolName)) {
                                String diagnostic = "Tool '" + toolName + "' is blocked by "
                                        + "the approval policy. Call eclipse_propose_edit.";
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
                            ToolContext multiContext = new ToolContext(session, workspace,
                                    java.nio.file.Path.of(workspace.rootPath()),
                                    (eu.kalafatic.dcode.repositories.service
                                            .RepositoryOperations) services.get(
                                                    "repositoryOperations"),
                                    (eu.kalafatic.dcode.config.git.GitAccountManager)
                                            services.get("gitAccounts"),
                                    cancellationRequested,
                                    message -> effectiveSessionService.appendMessage(
                                            session.getId(), MessageRole.SYSTEM, message),
                                    null, (String) services.get("agentRunId"));
                            try {
                                var multiCall = toolEngine.execute(multiContext, toolName,
                                        arguments);
                                toolCalls++;
                                String output = multiCall.errorMessage() != null
                                        ? "ERROR: " + multiCall.errorMessage()
                                        : multiCall.resultJson() != null
                                                ? extractOutput(multiCall.resultJson()) : "";
                                messages.add(ChatMessage.user("Tool result (" + toolName
                                        + "):\n" + output));
                                effectiveSessionService.appendMessage(session.getId(),
                                        MessageRole.TOOL, toolName + ": " + output);
                            } catch (RuntimeException e) {
                                if (!tool.get().definition().readOnly()) {
                                    mutatingToolFailed = true;
                                }
                                messages.add(ChatMessage.user("Tool error: " + toolName
                                        + " failed: " + e.getMessage()));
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

                if (blockedTools.contains(toolName)) {
                    // Approval policy: no source mutation may execute before approval.
                    // The model must produce a reviewable proposal instead.
                    toolErrors++;
                    String diagnostic = "Tool '" + toolName + "' is blocked by the "
                            + "approval policy. Call eclipse_propose_edit with the path, "
                            + "oldText, newText and a reason, then answer with a final "
                            + "message; the user must approve before any edit is applied.";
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
                                    .map(eu.kalafatic.dcode.harness.tool.ToolDefinition::name)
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

                ToolContext toolContext = new ToolContext(session, workspace,
                        java.nio.file.Path.of(workspace.rootPath()),
                        (eu.kalafatic.dcode.repositories.service.RepositoryOperations)
                                services.get("repositoryOperations"),
                        (eu.kalafatic.dcode.config.git.GitAccountManager)
                                services.get("gitAccounts"),
                        cancellationRequested,
                        message -> effectiveSessionService.appendMessage(session.getId(),
                                MessageRole.SYSTEM, message),
                        null,
                        (String) services.get("agentRunId"));
                eu.kalafatic.dcode.core.model.ToolCall call;
                try {
                    call = toolEngine.execute(toolContext, toolName, arguments);
                } catch (RuntimeException e) {
                    // A tool failure is a recoverable observation for the agent, never a
                    // successful completion and never a silent skip.
                    toolErrors++;
                    if (!registeredTool.get().definition().readOnly()) {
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
                        && !registeredTool.get().definition().readOnly()) {
                    mutatingToolFailed = true;
                }
                String toolOutput = call.errorMessage() != null
                        ? "ERROR: " + call.errorMessage()
                        : call.resultJson() != null ? extractOutput(call.resultJson()) : "";
                messages.add(ChatMessage.user("Tool result (" + toolName + "):\n"
                        + toolOutput));
                effectiveSessionService.appendMessage(session.getId(), MessageRole.TOOL,
                        toolName + ": " + toolOutput);
            }
            return new Outcome(false, "Iteration budget exhausted (" + maxIterations
                    + " iterations)", maxIterations, toolCalls, null);
        } catch (Exception e) {
            return new Outcome(false, "Agent loop failed: " + e.getMessage(), 0, toolCalls,
                    e.getMessage());
        }
    }

    /**
     * Streams one completion through a runtime with token-level progress events
     * ({@code MESSAGE_PARTIAL}), blocking until the terminal callback or cancellation.
     * Partial tokens are batched (>= 256 chars or >= 100 ms) to keep the event stream
     * useful without flooding it.
     */
    private String streamCompletion(RuntimeRegistry runtimes, String providerId,
                                    String modelId, List<ChatMessage> messages,
                                    String sessionId, Map<String, Object> services,
                                    BooleanSupplier cancellationRequested) {
        StringBuilder buffer = new StringBuilder();
        StringBuilder delta = new StringBuilder();
        long[] lastFlush = {System.currentTimeMillis()};
        final boolean[] terminated = {false};
        final ProviderException[] failure = {null};
        EventBus eventBus = (EventBus) services.get("eventBus");
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        StreamHandle[] handle = {StreamHandle.noop()};
        handle[0] = runtimes.stream(providerId, new ChatRequest(modelId, messages, 0.2, 4096),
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
                    public void onComplete(StreamResult result) {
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
        return buffer.toString().strip();
    }

    private static void publishPartial(EventBus eventBus, String sessionId, String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        eventBus.publish(StandardEvent.of(DCodeEventType.MESSAGE_PARTIAL, sessionId,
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
        // DeepSeek (and DeepSeek-routed) models emit tool calls in their native DSML
        // markup rather than the plain JSON the harness instructs. Normalize DSML to
        // the same {"tool": ..., "arguments": {...}} shape before JSON parsing.
        if (trimmed.contains("<｜DSML｜")) {
            JsonNode dsml = parseDsml(trimmed);
            if (dsml != null) {
                return classifyNode(dsml, false);
            }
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
                    // fall through to the explicit malformed diagnostic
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
        return trimmed.startsWith("{") || trimmed.contains("\"tool\"")
                || trimmed.contains("\"final\"");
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

    /**
     * Parses DeepSeek DSML function-call markup
     * ({@code <｜DSML｜ invoke name="tool">…<parameter name="arguments">JSON</parameter>})
     * into the harness action shape. Returns {@code null} when the text is not a
     * DSML tool invocation (e.g. a DSML thinking block or final answer).
     */
    private JsonNode parseDsml(String text) {
        String invokeMarker = "<｜DSML｜ invoke name=\"";
        int invokeStart = text.indexOf(invokeMarker);
        if (invokeStart < 0) {
            return null;
        }
        int nameStart = invokeStart + invokeMarker.length();
        int nameEnd = text.indexOf('"', nameStart);
        if (nameEnd < 0) {
            return null;
        }
        String toolName = text.substring(nameStart, nameEnd).trim();
        if (toolName.isBlank()) {
            return null;
        }
        JsonNode arguments = parseDsmlArguments(text);
        com.fasterxml.jackson.databind.node.ObjectNode node = mapper.createObjectNode();
        node.put("tool", toolName);
        node.set("arguments", arguments);
        return node;
    }

    /** Extracts the DSML {@code arguments} parameter (a JSON object) or individual params. */
    private JsonNode parseDsmlArguments(String text) {
        String marker = "<｜DSML｜ parameter name=\"arguments\"";
        int paramStart = text.indexOf(marker);
        if (paramStart >= 0) {
            int valueStart = text.indexOf('>', paramStart);
            if (valueStart >= 0) {
                int valueEnd = text.indexOf("</｜DSML｜ parameter>", valueStart);
                if (valueEnd < 0) {
                    valueEnd = text.length();
                }
                String argJson = text.substring(valueStart + 1, valueEnd).trim();
                try {
                    JsonNode node = mapper.readTree(argJson);
                    if (node != null && node.isObject()) {
                        return node;
                    }
                } catch (Exception ignored) {
                    // fall through to individual parameters
                }
            }
        }
        // Individual <parameter name="x" string="...">value</parameter> entries.
        com.fasterxml.jackson.databind.node.ObjectNode params = mapper.createObjectNode();
        int from = 0;
        String paramMarker = "<｜DSML｜ parameter name=\"";
        while ((from = text.indexOf(paramMarker, from)) >= 0) {
            int nameStart = from + paramMarker.length();
            int nameEnd = text.indexOf('"', nameStart);
            if (nameEnd < 0) {
                break;
            }
            String name = text.substring(nameStart, nameEnd);
            int valueStart = text.indexOf('>', nameEnd);
            if (valueStart < 0) {
                break;
            }
            int valueEnd = text.indexOf("</｜DSML｜ parameter>", valueStart);
            if (valueEnd < 0) {
                break;
            }
            String value = text.substring(valueStart + 1, valueEnd).trim();
            params.put(name, value);
            from = valueEnd + 1;
        }
        return params;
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
