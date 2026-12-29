package eu.kalafatic.evocode.core.model;

/**
 * Lifecycle state of a EVO-Code coding session.
 *
 * <p>State transitions are validated exclusively by
 * {@link SessionState#isValidTransition(SessionState, SessionState)}; services must never
 * mutate session state without going through that validation.</p>
 */
public enum SessionState {

    /** Session created, never started. */
    CREATED,

    /** Session is actively executing. */
    RUNNING,

    /** Explicitly suspended by the user; resumable. */
    SUSPENDED,

    /** Execution finished; a human decision (approve/reject/commit) is pending. */
    WAITING_FOR_APPROVAL,

    /** Completed successfully. May be explicitly continued or retried in the same session. */
    COMPLETED,

    /** Failed; diagnostics are recorded in the session events. May be explicitly retried. */
    FAILED,

    /** Cancelled by user or policy. May be explicitly retried in the same session. */
    CANCELLED,

    /** Terminal: archived for retention. Cannot be continued. */
    ARCHIVED;

    /**
     * Returns true when the transition {@code from -> to} is permitted.
     */
    public static boolean isValidTransition(SessionState from, SessionState to) {
        if (from == to) {
            return false;
        }
        return switch (from) {
            case CREATED -> to == SessionState.RUNNING || to == SessionState.CANCELLED
                    || to == SessionState.ARCHIVED || to == SessionState.FAILED;
            case RUNNING -> to == SessionState.SUSPENDED || to == SessionState.WAITING_FOR_APPROVAL
                    || to == SessionState.COMPLETED || to == SessionState.FAILED
                    || to == SessionState.CANCELLED;
            case SUSPENDED -> to == SessionState.RUNNING || to == SessionState.CANCELLED
                    || to == SessionState.FAILED || to == SessionState.ARCHIVED;
            case WAITING_FOR_APPROVAL -> to == SessionState.COMPLETED || to == SessionState.RUNNING
                    || to == SessionState.FAILED || to == SessionState.CANCELLED
                    || to == SessionState.ARCHIVED;
            // Explicit continuation/retry semantics: COMPLETED/FAILED/CANCELLED sessions
            // may be re-entered (RUNNING) by an explicit continuation operation, or
            // archived. ARCHIVED remains terminal.
            case COMPLETED, FAILED, CANCELLED -> to == SessionState.ARCHIVED
                    || to == SessionState.RUNNING;
            case ARCHIVED -> false;
        };
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED || this == ARCHIVED;
    }

    /** True when an explicit continuation/retry may re-enter RUNNING. */
    public boolean isContinuable() {
        return this == CREATED || this == SUSPENDED || this == WAITING_FOR_APPROVAL
                || this == COMPLETED || this == FAILED || this == CANCELLED;
    }

    public boolean isActive() {
        return this == RUNNING || this == WAITING_FOR_APPROVAL;
    }
}
