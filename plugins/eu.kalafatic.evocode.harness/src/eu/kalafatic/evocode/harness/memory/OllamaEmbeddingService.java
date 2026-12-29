package eu.kalafatic.evocode.harness.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Ollama embedding service: calls {@code POST /api/embed} of a local (or remote) Ollama
 * instance. Self-contained over {@code java.net.http.HttpClient} (Java 25); no extra
 * dependencies. Throws on any failure so the embedding retriever can fall back to lexical.
 */
public final class OllamaEmbeddingService implements EmbeddingService {

    private final String endpoint;
    private final String model;
    private final HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();

    public OllamaEmbeddingService(String endpoint, String model) {
        this.endpoint = endpoint == null || endpoint.isBlank()
                ? "http://127.0.0.1:11434/api/embed" : endpoint;
        this.model = model;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public float[] embed(String text) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("input", text == null ? "" : text);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> response = client.send(request,
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Ollama embed returned "
                        + response.statusCode());
            }
            JsonNode json = mapper.readTree(response.body());
            JsonNode embeddings = json.path("embeddings");
            if (!embeddings.isArray() || embeddings.isEmpty()) {
                throw new IllegalStateException("No embedding returned");
            }
            JsonNode vector = embeddings.get(0);
            float[] result = new float[vector.size()];
            for (int i = 0; i < vector.size(); i++) {
                result[i] = (float) vector.get(i).asDouble();
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("embed interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("embed failed: " + e.getMessage(), e);
        }
    }
}
