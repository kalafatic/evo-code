package eu.kalafatic.evocode.harness.intervention;

import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.service.InterventionService;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Intervention lifecycle: classifies and decides a persisted intervention, distinguishing
 * discussion (COMMENT/QUESTION/SUGGESTION) from instructions that authorize source
 * modification (CHANGE_REQUEST/CORRECTION/REJECTION/ALTERNATIVE_REQUEST/PRIORITY_CHANGE/
 * DIRECTION_CHANGE). The decision is durably recorded; accepted instructions carry a REPLAN
 * decision so affected work can be adjusted without stopping unrelated activity.
 */
public final class InterventionProcessor {

    private final Supplier<InterventionService> interventionSupplier;
    private final EventBus eventBus;

    public InterventionProcessor(Supplier<InterventionService> interventionSupplier,
                                 EventBus eventBus) {
        this.interventionSupplier = interventionSupplier == null ? () -> null : interventionSupplier;
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
    }

    /** Analyzes and decides one intervention, updating its persisted lifecycle. */
    public Intervention process(Intervention intervention) {
        InterventionService service = interventionSupplier.get();
        if (service == null) {
            return intervention;
        }
        Analysis analysis = analyze(intervention);
        Intervention updated = service.update(intervention.id(), analysis.status(),
                analysis.decision(), analysis.response());
        eventBus.publish(StandardEvent.of(EvoCodeEventType.INTERVENTION_DECIDED,
                intervention.sessionId(),
                "{\"interventionId\":\"" + intervention.id() + "\",\"kind\":\""
                        + intervention.kind() + "\",\"decision\":\""
                        + analysis.decision() + "\"}"));
        return updated;
    }

    private Analysis analyze(Intervention intervention) {
        return switch (intervention.kind()) {
            case Intervention.COMMENT, Intervention.QUESTION -> new Analysis(
                    Intervention.ANALYZED, "NO_SOURCE_CHANGE",
                    "Recorded for the engineering discussion; no source modification "
                            + "authorized.");
            case Intervention.SUGGESTION -> new Analysis(Intervention.ANALYZED, "EVALUATE",
                    "Suggestion recorded; it will be evaluated before any change is made.");
            case Intervention.APPROVAL -> new Analysis(Intervention.ACCEPTED, "APPROVED",
                    "Approval recorded for the referenced work.");
            case Intervention.CHANGE_REQUEST, Intervention.CORRECTION,
                    Intervention.REJECTION, Intervention.ALTERNATIVE_REQUEST,
                    Intervention.PRIORITY_CHANGE, Intervention.DIRECTION_CHANGE ->
                    new Analysis(Intervention.ACCEPTED, "REPLAN",
                            "Accepted; affected work will be replanned and re-verified.");
            default -> new Analysis(Intervention.ANALYZED, "RECORDED", "Recorded.");
        };
    }

    private record Analysis(String status, String decision, String response) {
    }
}
