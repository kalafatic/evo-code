package eu.kalafatic.evocode.harness.memory;

/**
 * Text embedding provider: turns text into a fixed-size float vector. Implementations may be
 * local (e.g. Ollama {@code /api/embed}) or remote; the embedding retriever treats it as an
 * opaque function and falls back to lexical retrieval on any failure.
 */
public interface EmbeddingService {

    /** Embeds one text into a vector. Implementations throw on failure. */
    float[] embed(String text);
}
