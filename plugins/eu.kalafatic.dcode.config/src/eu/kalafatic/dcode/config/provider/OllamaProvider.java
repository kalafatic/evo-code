package eu.kalafatic.dcode.config.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.dcode.config.model.ModelDefinition;
import eu.kalafatic.dcode.config.runtime.RuntimeAdapter;
import eu.kalafatic.dcode.config.runtime.RuntimeCapabilities;
import eu.kalafatic.dcode.config.runtime.RuntimeStatus;
import eu.kalafatic.dcode.config.runtime.RuntimeType;
import eu.kalafatic.dcode.config.runtime.StreamHandle;
import eu.kalafatic.dcode.config.runtime.StreamListener;
import eu.kalafatic.dcode.config.runtime.StreamResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Ollama adapter ({@code /api/chat} chat API incl. SSE streaming, {@code /api/tags}
 * model discovery, {@code /api/pull} model download, {@code /api/version} runtime
 * status). Local inference endpoint by default; the endpoint is configurable.
 *
 * <p>Ollama loads models lazily; the adapter does not falsely advertise explicit
 * load/unload operations.</p>
 */
public final class OllamaProvider implements RuntimeAdapter {

    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:11434";

    private final String providerId;
    private final String displayName;
    private final String baseUrl;
    private final Duration timeout;
    private final HttpLlmSupport http;

    public OllamaProvider(String providerId, String displayName, String baseUrl,
                          Duration timeout) {
        this.providerId = java.util.Objects.requireNonNull(providerId, "providerId");
        this.displayName = displayName != null ? displayName : "Ollama";
        this.baseUrl = baseUrl != null && !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL;
        this.timeout = timeout != null ? timeout : Duration.ofMinutes(5);
        this.http = new HttpLlmSupport(null, this.timeout);
    }

    public static OllamaProvider localDefault() {
        return new OllamaProvider("ollama", "Ollama", DEFAULT_BASE_URL, null);
    }

    @Override
    public String id() {
        return providerId;
    }

    @Override
    public RuntimeType type() {
        return RuntimeType.OLLAMA;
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
        return true;
    }

    @Override
    public RuntimeCapabilities capabilities() {
        // No explicit load/unload API: Ollama loads models lazily on first request.
        return new RuntimeCapabilities(true, true, true, false, false, true, true, true,
                Set.of("OLLAMA_CHAT", "OLLAMA_STREAMING", "OLLAMA_MODEL_DISCOVERY",
                        "OLLAMA_MODEL_PULL"));
    }

    @Override
    public List<ModelDefinition> listModels() {
        JsonNode root = http.getJson(baseUrl + "/api/tags", Duration.ofSeconds(20));
        JsonNode models = root.path("models");
        if (!models.isArray()) {
            throw new ProviderException("Ollama response has no models array");
        }
        Set<String> loaded = loadedModelNames();
        List<ModelDefinition> result = new ArrayList<>();
        for (JsonNode model : models) {
            String name = model.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            boolean chatCapable = isChatCapable(model);
            long sizeBytes = model.path("size").asLong(0);
            JsonNode details = model.path("details");
            String quantization = details.path("quantization_level").asText("");
            String family = details.path("family").asText("");
            long tagContextLength = details.path("context_length").asLong(0);
            long contextLength = effectiveContextLength(name, tagContextLength);
            Set<String> capabilities = modelCapabilities(model);
            boolean isLoaded = loaded.contains(normalizeModelName(name))
                    || loaded.contains(name);
            result.add(new ModelDefinition(name, name, providerId, contextLength,
                    chatCapable, sizeBytes, quantization, isLoaded, capabilities));
        }
        return result;
    }

    /**
     * Effective context window for prompt budgeting. {@code /api/tags} exposes the
     * model's native context length, while Ollama modelfiles/aliases can override
     * {@code num_ctx} via {@code /api/show} parameters (e.g. 16384 vs native 262144).
     * Falls back to the tags value when metadata is unavailable.
     */
    private long effectiveContextLength(String modelName, long fallback) {
        try {
            JsonNode show = http.postJson(baseUrl + "/api/show",
                    http.write(java.util.Map.of("name", modelName)),
                    Duration.ofSeconds(5));
            String parameters = show.path("parameters").asText("");
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("(?m)^\\s*num_ctx\\s+(\\d+)\\s*$").matcher(parameters);
            if (matcher.find()) {
                try {
                    long parsed = Long.parseLong(matcher.group(1));
                    if (parsed > 0) {
                        return parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
            JsonNode info = show.path("model_info");
            if (info.isObject()) {
                java.util.Iterator<String> names = info.fieldNames();
                while (names.hasNext()) {
                    String field = names.next();
                    if (field.endsWith(".context_length")) {
                        long parsed = info.path(field).asLong(0);
                        if (parsed > 0) {
                            return parsed;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // metadata endpoint unavailable: use the tags value
        }
        return fallback;
    }

    /** Currently loaded model names from {@code /api/ps}; empty when unsupported. */
    private Set<String> loadedModelNames() {
        try {
            JsonNode root = http.getJson(baseUrl + "/api/ps", Duration.ofSeconds(5));
            JsonNode models = root.path("models");
            Set<String> names = new LinkedHashSet<>();
            if (models.isArray()) {
                for (JsonNode model : models) {
                    String name = model.path("name").asText("");
                    if (name.isBlank()) {
                        name = model.path("model").asText("");
                    }
                    if (!name.isBlank()) {
                        names.add(name);
                        names.add(normalizeModelName(name));
                    }
                }
            }
            return names;
        } catch (ProviderException e) {
            return Set.of();
        }
    }

    private static String normalizeModelName(String name) {
        return name.endsWith(":latest")
                ? name.substring(0, name.length() - ":latest".length()) : name;
    }

    /**
     * Capability detection: Ollama publishes per-model capabilities from the set
     * {@code completion, tools, insert, vision, thinking}. A model is chat-capable when
     * {@code completion} is present (or when no capability list is published by older
     * servers). Broken models may still fail at execution time; that is a model defect,
     * not a discovery concern.
     */
    private static boolean isChatCapable(JsonNode model) {
        JsonNode capabilities = model.path("capabilities");
        if (!capabilities.isArray() || capabilities.isEmpty()) {
            return true;
        }
        for (JsonNode capability : capabilities) {
            if ("completion".equals(capability.asText(""))) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> modelCapabilities(JsonNode model) {
        Set<String> result = new LinkedHashSet<>();
        JsonNode capabilities = model.path("capabilities");
        if (capabilities.isArray()) {
            for (JsonNode capability : capabilities) {
                if (!capability.asText("").isBlank()) {
                    result.add(capability.asText(""));
                }
            }
        }
        return result;
    }

    @Override
    public ConnectionTestResult testConnection() {
        try {
            List<ModelDefinition> models = listModels();
            return ConnectionTestResult.ok("Ollama reachable, " + models.size()
                    + " model(s) published");
        } catch (ProviderException e) {
            return ConnectionTestResult.error(e.getMessage());
        }
    }

    @Override
    public RuntimeStatus runtimeStatus() {
        try {
            JsonNode version = http.getJson(baseUrl + "/api/version", Duration.ofSeconds(10));
            String versionText = version.path("version").asText("");
            return RuntimeStatus.ok(versionText.isBlank() ? "reachable"
                    : "version " + versionText);
        } catch (ProviderException e) {
            return RuntimeStatus.failed(e.getMessage());
        }
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        ObjectNode body = writeValue(request);
        body.put("stream", false);
        ObjectNode options = body.putObject("options");
        if (request.temperature() > 0) {
            options.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            options.put("num_predict", request.maxTokens());
        }
        JsonNode response = http.postJson(baseUrl + "/api/chat", http.write(body), timeout);
        JsonNode message = response.path("message");
        String content = message.path("content").asText("");
        String finish = response.path("done_reason").asText(null);
        int promptTokens = response.path("prompt_eval_count").asInt(0);
        int completionTokens = response.path("eval_count").asInt(0);
        int reasoning = reasoningChunks(message);
        boolean incomplete = (finish == null || finish.isBlank()) && content.isBlank();
        return new ChatResponse(content, finish, promptTokens, completionTokens,
                reasoning, incomplete);
    }

    /** Presence of a thinking/reasoning block (its text is never retained or logged). */
    private static int reasoningChunks(JsonNode message) {
        for (String field : new String[]{"thinking", "reasoning_content", "reasoning"}) {
            JsonNode value = message.path(field);
            if (value.isTextual() && !value.asText("").isBlank()) {
                return 1;
            }
        }
        return 0;
    }

    @Override
    public StreamHandle stream(ChatRequest request, StreamListener listener) {
        ObjectNode body = writeValue(request);
        body.put("stream", true);
        ObjectNode options = body.putObject("options");
        if (request.temperature() > 0) {
            options.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            options.put("num_predict", request.maxTokens());
        }
        StringBuilder content = new StringBuilder();
        return http.streamLines(baseUrl + "/api/chat", http.write(body), timeout,
                new HttpLlmSupport.LineHandler() {
                    private String finishReason;
                    private int promptTokens;
                    private int completionTokens;
                    private int reasoningTokens;

                    @Override
                    public void onLine(String line) {
                        try {
                            JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                                    .readTree(line);
                            JsonNode message = node.path("message");
                            if (message.isMissingNode() || message.isNull()) {
                                return;
                            }
                            String chunk = message.path("content").asText("");
                            if (!chunk.isEmpty()) {
                                content.append(chunk);
                                listener.onToken(chunk);
                            }
                            if (reasoningChunks(message) > 0) {
                                reasoningTokens++;
                            }
                            if (node.path("done").asBoolean(false)) {
                                finishReason = node.path("done_reason").asText(null);
                                promptTokens = node.path("prompt_eval_count").asInt(0);
                                completionTokens = node.path("eval_count").asInt(0);
                            }
                        } catch (Exception ignored) {
                            // non-JSON line: ignore
                        }
                    }

                    @Override
                    public void onFinished() {
                        if (content.length() == 0 && finishReason == null) {
                            // An empty 200 stream hides the real cause (some runtime shims,
                            // e.g. ENR's Ollama-compatible surface, return HTTP 200 with no
                            // body when a model fails to load). Probe the blocking endpoint
                            // once to surface the provider's actual error instead of a vague
                            // "no content" message.
                            ProviderException diagnostic = diagnoseEmptyStream(request);
                            if (diagnostic != null) {
                                listener.onError(diagnostic);
                                return;
                            }
                            listener.onError(new ProviderException("Runtime '"
                                    + displayName + "' returned no content for model '"
                                    + request.model() + "'. The model may not be loadable "
                                    + "by this runtime or may have failed to load.",
                                    ProviderException.Category.RESPONSE_EMPTY));
                            return;
                        }
                        boolean incomplete = finishReason == null;
                        listener.onComplete(new StreamResult(new ChatResponse(
                                content.toString(), finishReason != null ? finishReason
                                : "stop", promptTokens, completionTokens, reasoningTokens,
                                incomplete), false, null));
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

    /**
     * Probes the blocking {@code /api/chat} endpoint after an empty streaming response so
     * the real provider error (e.g. "model failed to load") can be reported instead of a
     * generic "no content" message. Returns {@code null} when the blocking call succeeds
     * (the model genuinely produced an empty answer) or fails without a usable message.
     */
    private ProviderException diagnoseEmptyStream(ChatRequest request) {
        try {
            complete(request);
            return null;
        } catch (ProviderException e) {
            String message = e.getMessage() == null ? "" : e.getMessage().trim();
            if (message.isEmpty()) {
                return null;
            }
            ProviderException.Category category = e.category();
            if (category == ProviderException.Category.PROVIDER_UNAVAILABLE) {
                // The blocking probe already classified a 5xx; a model-load failure is
                // non-retryable, so reclassify when the message indicates one.
                String lowered = message.toLowerCase();
                if (lowered.contains("failed to load") || lowered.contains("not installed")
                        || lowered.contains("not found") || lowered.contains("loadable")) {
                    category = ProviderException.Category.INVALID_MODEL;
                }
            }
            return new ProviderException(message, category);
        }
    }

    @Override
    public ModelDefinition pullModel(String modelId) {
        // Unified model management: pulls run through the shared ENR model
        // management service (family infrastructure), never through a private
        // Ollama implementation. ENR's "ollama" provider targets the same
        // localhost:11434 endpoint by default and is configurable in enr.yaml.
        new ModelManagementClient().pullAndWait("ollama", modelId, 500, 0);
        return findModel(modelId).orElseGet(() -> new ModelDefinition(modelId, modelId,
                providerId, 0, true));
    }

    private java.util.Optional<ModelDefinition> findModel(String modelId) {
        try {
            return listModels().stream().filter(m -> m.id().equals(modelId)).findFirst();
        } catch (ProviderException e) {
            return java.util.Optional.empty();
        }
    }

    private ObjectNode writeValue(ChatRequest request) {
        ObjectNode body = new ObjectNode(
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance);
        body.put("model", request.model());
        ArrayNode messages = body.putArray("messages");
        for (ChatMessage message : request.messages()) {
            ObjectNode entry = messages.addObject();
            entry.put("role", message.role().name().toLowerCase());
            entry.put("content", message.content());
            if (message.hasImages()) {
                ArrayNode images = entry.putArray("images");
                message.images().forEach(images::add);
            }
        }
        return body;
    }
}
