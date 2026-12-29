package eu.kalafatic.evocode.harness.memory;

import eu.kalafatic.evocode.core.model.Experience;

import java.util.List;

/**
 * Pluggable experience retrieval strategy. The deterministic lexical retriever is the
 * default; a semantic (embedding-based) retriever can be substituted for higher-quality
 * relevance ranking without changing the memory service or its persistence.
 */
public interface ExperienceRetriever {

    /** One ranked candidate. */
    record Ranked(Experience experience, double score) {
    }

    /** Ranks the given candidates by relevance to the query, returning at most {@code limit}. */
    List<Ranked> retrieve(String query, List<Experience> candidates, int limit);
}
