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

    /**
     * Scoped retrieval: active experiences applicable to the workspace/task class plus
     * verified global patterns. Default filters {@link #list(String)} for in-memory
     * implementations; SQLite implementations override with indexed filtering.
     */
    default List<Experience> listScoped(String workspaceId, String taskClass, String kind,
                                        int limit) {
        List<Experience> all = list(kind);
        java.util.ArrayList<Experience> out = new java.util.ArrayList<>();
        for (Experience e : all) {
            if (!Experience.STATUS_ACTIVE.equals(e.status())) {
                continue;
            }
            boolean scopeMatch = Experience.SCOPE_GLOBAL.equals(e.scope())
                    || (workspaceId != null && !workspaceId.isBlank()
                        && workspaceId.equals(e.workspaceId()))
                    || (taskClass != null && !taskClass.isBlank()
                        && taskClass.equals(e.taskClass())
                        && (e.workspaceId() == null || e.workspaceId().isBlank()));
            if (!scopeMatch) {
                continue;
            }
            if (taskClass != null && !taskClass.isBlank()
                    && e.taskClass() != null && !e.taskClass().isBlank()
                    && !taskClass.equals(e.taskClass())
                    && !Experience.SCOPE_GLOBAL.equals(e.scope())) {
                continue;
            }
            out.add(e);
            if (limit > 0 && out.size() >= limit) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /** Marks an experience stale/invalidated and returns the updated item (or null). */
    default Experience invalidate(String id, String status) {
        return get(id).orElse(null);
    }
}
