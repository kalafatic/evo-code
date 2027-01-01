package eu.kalafatic.evocode.config.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.config.model.ModelDefinition;
import eu.kalafatic.evocode.config.runtime.RuntimeAdapter;
import eu.kalafatic.evocode.config.runtime.RuntimeCapabilities;
import eu.kalafatic.evocode.config.runtime.RuntimeType;
import eu.kalafatic.evocode.config.runtime.StreamHandle;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Generic OpenAI-compatible chat-completions adapter ({@code /chat/completions},
 * blocking and SSE streaming).
 *
 * <p>Serves hosted providers such as DeepSeek and custom OpenAI-compatible endpoints.
 * The API key is fetched at request time from the supplied supplier (typically the
 * credential vault) and is never stored in this instance's visible state. Model
 * discovery is attempted through {@code /models}; endpoints that do not implement it
 * fail with a clear error instead of inventing models.</p>
 *
 * <p>Native function calling is negotiated when the request carries a tool schema
 * ({@link ChatRequest#hasTools()}) and the runtime configuration does not disable it
 * ({@code nativeToolCalling=false}). Responses are normalized into
 * {@link ToolCallSpec}s in both the blocking and streaming paths, with call ids and
 * argument fragments preserved across delta chunks.</p>
 */
public final class OpenAiCompatibleProvider implements RuntimeAdapter {

    private final String providerId;
    private final String displayName;
    private final String baseUrl;
    private final Supplier<String> apiKeySupplier;
    private final Duration timeout;
    private final HttpLlmSupport http;
    private final Map<String, String> configuration;

    public OpenAiCompatibleProvider(String providerId, String displayName, String baseUrl,
                                    Supplier<String> apiKeySupplier, Duration timeout) {
        this.providerId = Objects.requireNonNull(providerId, "providerId");
        this.displayName = displayName != null ? displayName : providerId;
        this.baseUrl = stripTrailingSlash(Objects.requireNonNull(baseUrl, "baseUrl"));
        this.apiKeySupplier = apiKeySupplier;
        this.timeout = timeout != null ? timeout : Duration.ofMinutes(5);
        this.http = new HttpLlmSupport(apiKeySupplier, this.timeout);
        this.configuration = new java.util.concurrent.ConcurrentHashMap<>();
    }

    @Override
    public String id() {
        return providerId;
    }

    @Override
    public RuntimeType type() {
        return RuntimeType.OPENAI_COMPATIBLE;
    }

    @Override
    public String endpoint() {
        return baseUrl;
    }

    @Override
    public String providerId() {
        return providerId;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public RuntimeCapabilities capabilities() {
        return new RuntimeCapabilities(true, true, true, false, false, false,
                false, false, Set.of("OPENAI_CHAT_COMPLETIONS",
                "OPENAI_STREAMING", "OPENAI_MODEL_DISCOVERY"));
    }

    /** Whether native function calling is enabled for this runtime (default true). */
    private boolean nativeToolCallingEnabled() {
        String value = configuration.get("nativeToolCalling");
        return value == null || !value.equalsIgnoreCase("false");
    }

    @Override
    public List<ModelDefinition> listModels() {
        JsonNode root = http.getJson(baseUrl + "/models", Duration.ofSeconds(30));
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw new ProviderException(providerId + " response has no models array");
        }
        List<ModelDefinition> result = new ArrayList<>();
        long configuredContext = configuredContextLength();
        for (JsonNode entry : data) {
            String id = entry.path("id").asText("");
            if (id.isBlank()) {
                continue;
            }
            long contextLength = configuredContext > 0
                    ? configuredContext : contextLength(entry);
            result.add(new ModelDefinition(id, id, providerId, contextLength, true));
        }
        return result;
    }

    /**
     * Resolves the model context window published by an OpenAI-compatible runtime.
     * llama.cpp publishes the effective runtime window in {@code meta.n_ctx} alongside
     * the training window in {@code meta.n_ctx_train}; using the runtime value is
     * essential because a server started with a smaller {@code --ctx-size} silently
     * rejects or truncates prompts above it. Other servers commonly expose
     * {@code context_length}/{@code context_window}/{@code max_model_len}.
     */
    private static long contextLength(JsonNode entry) {
        if (entry == null || !entry.isObject()) {
            return 0;
        }
        JsonNode meta = entry.path("meta");
        long value = firstPositive(
                meta.path("n_ctx"),
                entry.path("context_length"),
                entry.path("context_window"),
                entry.path("max_context_length"),
                entry.path("max_model_len"),
                entry.path("n_ctx"),
                entry.path("details").path("context_length"),
                meta.path("n_ctx_train"));
        if (value > 0) {
            return value;
        }
        JsonNode info = entry.path("model_info");
        if (info.isObject()) {
            java.util.Iterator<String> names = info.fieldNames();
            while (names.hasNext()) {
                String field = names.next();
                if (field.endsWith(".context_length")) {
                    long parsed = positiveLong(info.path(field));
                    if (parsed > 0) {
                        return parsed;
                    }
                }
            }
        }
        return 0;
    }

    private static long firstPositive(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            long parsed = positiveLong(candidate);
            if (parsed > 0) {
                return parsed;
            }
        }
        return 0;
    }

    private static long positiveLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return 0;
        }
        long parsed = node.isNumber() ? node.asLong(0) : 0;
        if (parsed <= 0 && node.isTextual()) {
            try {
                parsed = Long.parseLong(node.asText("").strip());
            } catch (NumberFormatException ignored) {
                parsed = 0;
            }
        }
        return Math.max(0, parsed);
    }

    /**
     * Explicit context-window override from runtime configuration (same keys as the
     * Ollama adapter: num_ctx/numCtx/contextLength/context/contextWindow/contextWindowTokens).
     * Empty when unconfigured so published model metadata remains authoritative.
     */
    private long configuredContextLength() {
        for (Map.Entry<String, String> entry : configuration.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue().isBlank()) {
                continue;
            }
            String key = entry.getKey().strip().toLowerCase(java.util.Locale.ROOT)
                    .replace("_", "").replace("-", "");
            if (!key.equals("numctx") && !key.equals("contextlength")
                    && !key.equals("context") && !key.equals("contextwindow")
                    && !key.equals("contextwindowtokens") && !key.equals("nctx")) {
                continue;
            }
            try {
                long parsed = Long.parseLong(entry.getValue().strip());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // invalid configured value: fall back to published model metadata
            }
        }
        return 0;
    }

    @Override
    public ConnectionTestResult testConnection() {
        try {
            List<ModelDefinition> models = listModels();
            return ConnectionTestResult.ok(displayName + " reachable, " + models.size()
                    + " model(s) published");
        } catch (ProviderException e) {
            return ConnectionTestResult.error(e.getMessage());
        }
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        ObjectNode body = writeValue(request);
        body.put("stream", false);

        JsonNode response = http.postJson(baseUrl + "/chat/completions",
                http.write(body), timeout);
        JsonNode choices = response.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new ProviderException(providerId + " response has no choices",
                    ProviderException.Category.RESPONSE_EMPTY);
        }
        JsonNode message = choices.get(0).path("message");
        String content = message.path("content").asText("");
        String finish = choices.get(0).path("finish_reason").asText(null);
        List<ToolCallSpec> toolCalls = parseToolCalls(message.path("tool_calls"));
        int promptTokens = response.path("usage").path("prompt_tokens").asInt(0);
        int completionTokens = response.path("usage").path("completion_tokens").asInt(0);
        int reasoning = reasoningTokens(response, message);
        boolean incomplete = (finish == null || finish.isBlank())
                && content.isBlank() && toolCalls.isEmpty();
        return new ChatResponse(content, finish, promptTokens, completionTokens,
                reasoning, incomplete, toolCalls);
    }

    @Override
    public StreamHandle stream(ChatRequest request, StreamListener listener) {
        ObjectNode body = writeValue(request);
        body.put("stream", true);
        StringBuilder content = new StringBuilder();
        return http.streamSse(baseUrl + "/chat/completions", http.write(body), timeout,
                new HttpLlmSupport.SseHandler() {
                    private String finishReason;
                    private int promptTokens;
                    private int completionTokens;
                    private int reasoningTokens;
                    private final List<ToolCallAccumulator> toolCallAccumulators =
                            new ArrayList<>();

                    @Override
                    public void onEvent(HttpLlmSupport.SseEvent event) {
                        String data = event.data().strip();
                        if (data.equals("[DONE]")) {
                            return;
                        }
                        try {
                            JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                                    .readTree(data);
                            JsonNode choices = node.path("choices");
                            if (choices.isArray() && !choices.isEmpty()) {
                                JsonNode delta = choices.get(0).path("delta");
                                String chunk = delta.path("content").asText("");
                                if (!chunk.isEmpty()) {
                                    content.append(chunk);
                                    listener.onToken(chunk);
                                }
                                if (hasNonBlank(delta, "reasoning_content", "reasoning")) {
                                    reasoningTokens++;
                                }
                                if (delta.path("tool_calls").isArray()) {
                                    for (JsonNode call : delta.path("tool_calls")) {
                                        accumulateToolCall(call);
                                    }
                                }
                                String reason = choices.get(0).path("finish_reason")
                                        .asText(null);
                                if (reason != null && !reason.isBlank()) {
                                    finishReason = reason;
                                }
                            }
                            JsonNode usage = node.path("usage");
                            if (usage.isObject()) {
                                promptTokens = usage.path("prompt_tokens").asInt(0);
                                completionTokens = usage.path("completion_tokens")
                                        .asInt(0);
                                int reportedReasoning = usage.path(
                                        "completion_tokens_details").path(
                                        "reasoning_tokens").asInt(-1);
                                if (reportedReasoning >= 0) {
                                    reasoningTokens = reportedReasoning;
                                }
                            }
                        } catch (Exception ignored) {
                            // non-JSON frame: ignore
                        }
                    }

                    /** Merges one streaming tool-call delta into the indexed accumulator. */
                    private void accumulateToolCall(JsonNode call) {
                        int index = call.path("index").asInt(0);
                        while (toolCallAccumulators.size() <= index) {
                            toolCallAccumulators.add(new ToolCallAccumulator());
                        }
                        ToolCallAccumulator accumulator = toolCallAccumulators.get(index);
                        String id = call.path("id").asText(null);
                        if (id != null && !id.isBlank()) {
                            accumulator.id = id;
                        }
                        String name = call.path("function").path("name").asText(null);
                        if (name != null && !name.isBlank()) {
                            accumulator.name = name;
                        }
                        String arguments = call.path("function").path("arguments")
                                .asText(null);
                        if (arguments != null) {
                            accumulator.arguments.append(arguments);
                        }
                    }

                    @Override
                    public void onFinished() {
                        List<ToolCallSpec> toolCalls = new ArrayList<>();
                        for (ToolCallAccumulator accumulator : toolCallAccumulators) {
                            if (accumulator.name != null) {
                                toolCalls.add(new ToolCallSpec(accumulator.id,
                                        accumulator.name, accumulator.arguments.toString()));
                            }
                        }
                        boolean incomplete = finishReason == null
                                && content.isEmpty() && toolCalls.isEmpty();
                        listener.onComplete(new StreamResult(new ChatResponse(
                                content.toString(), finishReason != null ? finishReason
                                : "stop", promptTokens, completionTokens, reasoningTokens,
                                incomplete, toolCalls), false, null));
                    }

                    @Override
                    public void onCancelled() {
                        listener.onComplete(StreamResult.cancelled(content.toString()));
                    }

                    @Override
                    public void onFailure(ProviderException error) {
                        listener.onError(error);
                    }
                });
    }

    private ObjectNode writeValue(ChatRequest request) {
        ObjectNode body = new ObjectNode(
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance);
        body.put("model", request.model());
        ArrayNode messages = body.putArray("messages");
        // OpenAI-compatible runtimes such as llama.cpp with Qwen3.8 Jinja templates
        // require exactly one system message at the beginning; merge all system
        // sections in content order and keep non-system messages untouched.
        for (ChatMessage message : SystemMessageNormalizer.normalize(request.messages())) {
            ObjectNode entry = messages.addObject();
            entry.put("role", message.role().name().toLowerCase());
            if (message.role().name().equalsIgnoreCase("tool")) {
                // Native tool result: bind to the originating call id.
                if (message.toolCallId() != null) {
                    entry.put("tool_call_id", message.toolCallId());
                }
                entry.put("content", message.content());
            } else if (message.hasImages()) {
                ArrayNode content = entry.putArray("content");
                content.addObject().put("type", "text").put("text", message.content());
                for (String image : message.images()) {
                    content.addObject().put("type", "image_url")
                            .putObject("image_url").put("url", image);
                }
            } else {
                entry.put("content", message.content());
            }
            if (message.hasToolCalls()) {
                ArrayNode toolCalls = entry.putArray("tool_calls");
                for (ToolCallSpec call : message.toolCalls()) {
                    ObjectNode callNode = toolCalls.addObject();
                    if (call.id() != null) {
                        callNode.put("id", call.id());
                    }
                    callNode.put("type", "function");
                    callNode.putObject("function")
                            .put("name", call.name())
                            .put("arguments", call.argumentsJson());
                }
            }
        }
        if (request.temperature() > 0) {
            body.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            body.put("max_tokens", request.maxTokens());
        }
        if (request.hasTools() && nativeToolCallingEnabled()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSchema schema : request.tools()) {
                ObjectNode tool = tools.addObject();
                tool.put("type", "function");
                ObjectNode function = tool.putObject("function");
                function.put("name", schema.name());
                function.put("description", schema.description());
                try {
                    function.set("parameters",
                            new com.fasterxml.jackson.databind.ObjectMapper()
                                    .readTree(schema.parametersJson()));
                } catch (Exception e) {
                    function.putObject("parameters").put("type", "object");
                }
            }
            body.put("tool_choice", "auto");
        }
        ReasoningConfig.applyOpenAiCompatible(body, configuration);
        return body;
    }

    /** Parses a complete (non-streaming) {@code tool_calls} array into normalized calls. */
    private static List<ToolCallSpec> parseToolCalls(JsonNode toolCalls) {
        List<ToolCallSpec> result = new ArrayList<>();
        if (!toolCalls.isArray()) {
            return result;
        }
        for (JsonNode call : toolCalls) {
            String name = call.path("function").path("name").asText(null);
            if (name == null || name.isBlank()) {
                continue;
            }
            String arguments = call.path("function").path("arguments").asText("{}");
            result.add(new ToolCallSpec(call.path("id").asText(null), name, arguments));
        }
        return result;
    }

    @Override
    public void updateConfiguration(Map<String, String> config) {
        configuration.clear();
        if (config != null) {
            config.forEach((k, v) -> {
                if (v != null && !isSecretKey(k)) {
                    configuration.put(k, v);
                }
            });
        }
    }

    @Override
    public Map<String, String> getConfiguration() {
        return Map.copyOf(configuration);
    }

    private static boolean isSecretKey(String key) {
        return key != null && key.toLowerCase().contains("key");
    }

    /** Reasoning-token count: the API's reported count, else presence of reasoning text. */
    private static int reasoningTokens(JsonNode response, JsonNode message) {
        int reported = response.path("usage").path("completion_tokens_details")
                .path("reasoning_tokens").asInt(-1);
        if (reported >= 0) {
            return reported;
        }
        return hasNonBlank(message, "reasoning_content", "reasoning") ? 1 : 0;
    }

    private static boolean hasNonBlank(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (value.isTextual() && !value.asText("").isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** Accumulates one streaming tool call across delta fragments (id/name/arguments). */
    private static final class ToolCallAccumulator {
        String id;
        String name;
        final StringBuilder arguments = new StringBuilder();
    }
}
