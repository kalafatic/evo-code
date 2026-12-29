package eu.kalafatic.evocode.core.model;

/**
 * Execution/orchestration outcome derived from the existing {@link SessionState} lifecycle.
 * Engineering result is tracked separately by {@link EngineeringOutcome}; both views are
 * persisted in the existing session store (state + metadata) without a second state machine.
 */
public enum OrchestrationOutcome {
    NOT_STARTED,
    RUNNING,
    WAITING_FOR_APPROVAL,
    COMPLETED,
    FAILED,
    INTERRUPTED,
    CANCELLED;

    /** Maps the authoritative session lifecycle state to the orchestration view. */
    public static OrchestrationOutcome from(SessionState state) {
        if (state == null) {
            return NOT_STARTED;
        }
        return switch (state) {
            case CREATED -> NOT_STARTED;
            case RUNNING -> RUNNING;
            case SUSPENDED -> INTERRUPTED;
            case WAITING_FOR_APPROVAL -> WAITING_FOR_APPROVAL;
            case COMPLETED -> COMPLETED;
            case FAILED -> FAILED;
            case CANCELLED -> CANCELLED;
            case ARCHIVED -> COMPLETED;
        };
    }
}
