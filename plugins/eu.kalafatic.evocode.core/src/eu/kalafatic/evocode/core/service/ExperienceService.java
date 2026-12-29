package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.Experience;

import java.util.List;

/**
 * Durable experience memory: the persistent store of validated success patterns, failed
 * approaches and project/task/agent knowledge. Retrieved before strategy selection so past
 * outcomes influence future execution. Retrieval ranking is a harness concern; this contract
 * only provides typed storage and lookup primitives.
 */
public interface ExperienceService {

    /** Persists one experience item. */
    Experience record(Experience experience);

    /** All experience items, oldest first (optionally filtered by kind). */
    List<Experience> list(String kind);

    /** Experience items whose key or content contains the given term (case-insensitive). */
    List<Experience> search(String term, int limit);

    /** One experience item by id. */
    java.util.Optional<Experience> get(String id);

    /**
     * Records the observed outcome of using this experience: confidence rises on a good
     * outcome and falls on a bad one (bounded to [0,1]). Returns the updated item.
     */
    Experience recordOutcome(String id, boolean improved);
}
