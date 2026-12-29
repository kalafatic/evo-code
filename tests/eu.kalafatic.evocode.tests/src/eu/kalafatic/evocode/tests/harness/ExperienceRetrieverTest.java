package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.harness.memory.EmbeddingExperienceRetriever;
import eu.kalafatic.evocode.harness.memory.EmbeddingService;
import eu.kalafatic.evocode.harness.memory.ExperienceRetriever;
import eu.kalafatic.evocode.harness.memory.LexicalExperienceRetriever;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Extensible experience retrieval: deterministic lexical retrieval is the fallback; an
 * embedding-based semantic retriever ranks by vector similarity and degrades to lexical on
 * any embedding failure.
 */
class ExperienceRetrieverTest {

    private static Experience exp(String id, String key, String content, boolean verified) {
        return new Experience(id, Experience.TASK, key, content, "", true, verified,
                "s1", Instant.now());
    }

    @Test
    void lexicalRetrieverRanksByOverlap() {
        var retriever = new LexicalExperienceRetriever();
        var candidates = List.of(
                exp("a", "greeter", "the Greeter class", true),
                exp("b", "unrelated", "nothing to do with it", true));
        var ranked = retriever.retrieve("add a greet method to Greeter", candidates, 5);
        assertEquals(1, ranked.size(), "only the overlapping candidate is relevant");
        assertEquals("a", ranked.get(0).experience().id());
    }

    @Test
    void embeddingRetrieverRanksBySimilarity() {
        EmbeddingService embeddings = text -> {
            if (text.toLowerCase().contains("greeter")) {
                return new float[]{1f, 0f};
            }
            return new float[]{0f, 1f};
        };
        var retriever = new EmbeddingExperienceRetriever(embeddings,
                new LexicalExperienceRetriever());
        var candidates = List.of(
                exp("a", "greeter", "the Greeter class", true),
                exp("b", "other", "totally unrelated", true));
        var ranked = retriever.retrieve("greeter method", candidates, 5);
        assertEquals("a", ranked.get(0).experience().id(),
                "cosine similarity must rank the semantically closest first");
    }

    @Test
    void embeddingRetrieverFallsBackToLexicalOnFailure() {
        EmbeddingService failing = text -> {
            throw new IllegalStateException("no embeddings");
        };
        var retriever = new EmbeddingExperienceRetriever(failing,
                new LexicalExperienceRetriever());
        var candidates = List.of(exp("a", "greeter", "the Greeter class", true));
        var ranked = retriever.retrieve("greeter", candidates, 5);
        assertEquals(1, ranked.size(), "lexical fallback must still return results");
        assertEquals("a", ranked.get(0).experience().id());
    }
}
