package eu.kalafatic.evocode.harness.memory;

import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.service.ExperienceService;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Persistent experience memory that influences future execution. Retrieval ranks stored
 * experience by lexical overlap with the current task/goal and prefers verified items, so
 * validated success patterns are reused and failed approaches are avoided. Confirmed facts
 * ({@code verified=true}) are always rendered distinctly from unverified, model-generated
 * content.
 */
public final class ExperienceMemory {

    private final Supplier<ExperienceService> supplier;
    private final EventBus eventBus;
    private Supplier<ExperienceRetriever> retrieverSupplier = () -> new LexicalExperienceRetriever();

    public ExperienceMemory(Supplier<ExperienceService> supplier, EventBus eventBus) {
        this.supplier = supplier == null ? () -> null : supplier;
        this.eventBus = eventBus;
    }

    /** Injects a retrieval strategy (lexical default; semantic/embedding optional). */
    public void setRetriever(Supplier<ExperienceRetriever> retrieverSupplier) {
        if (retrieverSupplier != null) {
            this.retrieverSupplier = retrieverSupplier;
        }
    }

    /**
     * Ranks relevant prior experience for the given task, or an empty list when no store is
     * present or nothing is relevant.
     */
    public List<ExperienceRetriever.Ranked> retrieve(String task, int limit) {
        return retrieve(task, "", "", limit);
    }

    /**
     * Scoped retrieval: active experiences applicable to the workspace/task class plus
     * verified global patterns. Falls back to the unfiltered store for legacy/in-memory
     * implementations whose listScoped default cannot scope records.
     */
    public List<ExperienceRetriever.Ranked> retrieve(String task, String workspaceId,
                                                     String taskClass, int limit) {
        ExperienceService service = supplier.get();
        if (service == null) {
            return List.of();
        }
        try {
            List<Experience> all = service.listScoped(workspaceId, taskClass, null, 100);
            if (all.isEmpty()) {
                return List.of();
            }
            ExperienceRetriever retriever = retrieverSupplier.get();
            if (retriever == null) {
                retriever = new LexicalExperienceRetriever();
            }
            java.util.ArrayList<Experience> active = new java.util.ArrayList<>();
            for (Experience item : all) {
                if (Experience.STATUS_ACTIVE.equals(item.status())) {
                    active.add(item);
                }
            }
            return retriever.retrieve(task, active, limit);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Returns a compact, ranked summary of relevant prior experience for the given task,
     * or an empty string when no store is present or nothing is relevant.
     */
    public String retrieveSummary(String task, String sessionId, int limit) {
        return retrieveSummary(task, sessionId, "", "", limit);
    }

    /** Scoped summary for context injection; provenance/scope are explicit. */
    public String retrieveSummary(String task, String sessionId, String workspaceId,
                                  String taskClass, int limit) {
        List<ExperienceRetriever.Ranked> ranked = retrieve(task, workspaceId, taskClass, limit);
        if (ranked.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (ExperienceRetriever.Ranked r : ranked) {
            if (count >= limit) {
                break;
            }
            Experience item = r.experience();
            out.append("- [").append(item.verified() ? "verified" : "unverified")
                    .append("] [").append(item.success() ? "success" : "failed")
                    .append("] [").append(item.scope()).append("] ")
                    .append(item.kind()).append(": ").append(item.content());
            if (!item.conditions().isBlank()) {
                out.append(" (conditions: ").append(item.conditions()).append(")");
            }
            if (!item.evidence().isBlank()) {
                out.append(" (evidence: ").append(item.evidence()).append(")");
            }
            out.append('\n');
            count++;
        }
        eventBus.publish(StandardEvent.of(EvoCodeEventType.EXPERIENCE_RETRIEVED, sessionId,
                "{\"matches\":" + count + "}"));
        return out.toString();
    }

    /** Records whether a previously retrieved experience item improved the outcome. */
    public void recordOutcome(String experienceId, boolean improved) {
        ExperienceService service = supplier.get();
        if (service == null) {
            return;
        }
        try {
            service.recordOutcome(experienceId, improved);
        } catch (RuntimeException e) {
            // feedback persistence is best-effort
        }
    }

    /** Records a validated success pattern for later reuse. */
    public void recordSuccess(String key, String content, String evidence, String sessionId) {
        record(Experience.SUCCESS_PATTERN, key, content, evidence, true, true, sessionId,
                Experience.EVALUATION, Experience.SCOPE_GLOBAL, "", "", "");
    }

    /** Records a verified success scoped to workspace/task class with applicability conditions. */
    public void recordSuccess(String key, String content, String evidence, String sessionId,
                              String workspaceId, String taskClass, String conditions) {
        record(Experience.SUCCESS_PATTERN, key, content, evidence, true, true, sessionId,
                Experience.EVALUATION, scopeFor(workspaceId, taskClass),
                workspaceId, taskClass, conditions);
    }

    /** Records a failed approach so later tasks can avoid it. */
    public void recordFailure(String key, String content, String evidence, String sessionId) {
        record(Experience.FAILED_APPROACH, key, content, evidence, false, true, sessionId,
                Experience.EVALUATION, Experience.SCOPE_GLOBAL, "", "", "");
    }

    /** Records a verified failed approach scoped to workspace/task class. */
    public void recordFailure(String key, String content, String evidence, String sessionId,
                              String workspaceId, String taskClass) {
        record(Experience.FAILED_APPROACH, key, content, evidence, false, true, sessionId,
                Experience.EVALUATION, scopeFor(workspaceId, taskClass),
                workspaceId, taskClass, "");
    }

    private static String scopeFor(String workspaceId, String taskClass) {
        if (workspaceId != null && !workspaceId.isBlank()) {
            return Experience.SCOPE_WORKSPACE;
        }
        if (taskClass != null && !taskClass.isBlank()) {
            return Experience.SCOPE_TASK;
        }
        return Experience.SCOPE_GLOBAL;
    }

    /** Invalidates an experience item whose claim was contradicted by new evidence. */
    public Experience invalidate(String experienceId, String status) {
        ExperienceService service = supplier.get();
        if (service == null) {
            return null;
        }
        try {
            Experience updated = service.invalidate(experienceId, status);
            if (updated != null) {
                eventBus.publish(StandardEvent.of(EvoCodeEventType.EXPERIENCE_RECORDED,
                        updated.sessionId(),
                        "{\"invalidated\":\"" + escape(experienceId)
                                + "\",\"status\":\"" + escape(updated.status()) + "\"}"));
            }
            return updated;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Records a human-accepted success (distinct from independently verified success). */
    public void recordAccepted(String key, String content, String evidence, String sessionId) {
        record(Experience.SUCCESS_PATTERN, key, content, evidence, true, true, sessionId,
                Experience.ACCEPTANCE, Experience.SCOPE_GLOBAL, "", "", "");
    }

    /** Records unverified task knowledge (clearly flagged as unverified on retrieval). */
    public void recordKnowledge(String key, String content, String sessionId) {
        record(Experience.TASK, key, content, "", true, false, sessionId,
                Experience.OBSERVED, Experience.SCOPE_GLOBAL, "", "", "");
    }

    private void record(String kind, String key, String content, String evidence,
                        boolean success, boolean verified, String sessionId,
                        String provenance, String scope, String workspaceId,
                        String taskClass, String conditions) {
        ExperienceService service = supplier.get();
        if (service == null) {
            return;
        }
        try {
            service.record(new Experience(UUID.randomUUID().toString(), kind, key, content,
                    evidence, success, verified, sessionId, java.time.Instant.now(), 0.5,
                    provenance, scope, workspaceId == null ? "" : workspaceId,
                    taskClass == null ? "" : taskClass,
                    conditions == null ? "" : conditions, Experience.STATUS_ACTIVE, "",
                    java.util.UUID.nameUUIDFromBytes((key + "|" + content).getBytes(
                            java.nio.charset.StandardCharsets.UTF_8)).toString(),
                    0, null));
            eventBus.publish(StandardEvent.of(EvoCodeEventType.EXPERIENCE_RECORDED, sessionId,
                    "{\"kind\":\"" + kind + "\",\"success\":" + success
                            + ",\"verified\":" + verified + ",\"provenance\":\""
                            + provenance + "\"}"));
        } catch (RuntimeException e) {
            // experience persistence is best-effort
        }
    }
    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
