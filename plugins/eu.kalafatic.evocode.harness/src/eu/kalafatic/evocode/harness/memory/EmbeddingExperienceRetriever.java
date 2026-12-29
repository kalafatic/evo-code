package eu.kalafatic.evocode.harness.memory;

import eu.kalafatic.evocode.core.model.Experience;

import java.util.ArrayList;
import java.util.List;

/**
 * Semantic retriever: embeds the query and each candidate, then ranks by cosine similarity.
 * Any embedding failure (model missing, network, malformed output) degrades to the given
 * lexical fallback, so retrieval is never unavailable.
 */
public final class EmbeddingExperienceRetriever implements ExperienceRetriever {

    private final EmbeddingService embeddings;
    private final ExperienceRetriever fallback;

    public EmbeddingExperienceRetriever(EmbeddingService embeddings,
                                        ExperienceRetriever fallback) {
        this.embeddings = embeddings;
        this.fallback = fallback;
    }

    @Override
    public List<Ranked> retrieve(String query, List<Experience> candidates, int limit) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        try {
            float[] queryVector = embeddings.embed(query);
            List<Ranked> ranked = new ArrayList<>();
            for (Experience item : candidates) {
                float[] vector = embeddings.embed(item.key() + " " + item.content());
                ranked.add(new Ranked(item, cosine(queryVector, vector)));
            }
            ranked.sort((a, b) -> Double.compare(b.score(), a.score()));
            return ranked.subList(0, Math.min(limit, ranked.size()));
        } catch (RuntimeException e) {
            return fallback.retrieve(query, candidates, limit);
        }
    }

    private static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0
                || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
