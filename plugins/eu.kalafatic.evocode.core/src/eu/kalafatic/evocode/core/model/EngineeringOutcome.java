package eu.kalafatic.evocode.core.model;

/**
 * Engineering result of a session, independent of the orchestration/execution lifecycle
 * ({@link SessionState}). Persisted in session metadata under {@link #KEY} so the existing
 * session store and APIs remain authoritative; no second state store is introduced.
 *
 * <p>A correct implementation followed by a model/provider/orchestration failure is
 * represented as {@link #IMPLEMENTATION_COMPLETED}/{@link #VERIFICATION_PASSED} rather
 * than silently erased by an orchestration {@code FAILED} state. Acceptance requires
 * independent verification evidence.</p>
 */
public enum EngineeringOutcome {
    NOT_STARTED,
    IN_PROGRESS,
    IMPLEMENTATION_COMPLETED,
    IMPLEMENTATION_FAILED,
    VERIFICATION_PASSED,
    VERIFICATION_FAILED,
    ACCEPTED,
    REJECTED;

    /** Session metadata key holding the persisted engineering outcome. */
    public static final String KEY = "engineering.outcome";

    /** Returns true when moving from {@code from} to {@code to} is meaningful/valid. */
    public static boolean isValidTransition(EngineeringOutcome from, EngineeringOutcome to) {
        if (from == null || to == null || from == to) {
            return false;
        }
        return switch (from) {
            case NOT_STARTED -> to == IN_PROGRESS || to == IMPLEMENTATION_COMPLETED
                    || to == IMPLEMENTATION_FAILED;
            case IN_PROGRESS -> to == IMPLEMENTATION_COMPLETED
                    || to == IMPLEMENTATION_FAILED || to == VERIFICATION_PASSED
                    || to == VERIFICATION_FAILED || to == REJECTED;
            case IMPLEMENTATION_COMPLETED -> to == VERIFICATION_PASSED
                    || to == VERIFICATION_FAILED || to == IMPLEMENTATION_FAILED
                    || to == IN_PROGRESS;
            case VERIFICATION_PASSED -> to == ACCEPTED || to == REJECTED
                    || to == VERIFICATION_FAILED;
            case VERIFICATION_FAILED -> to == REJECTED || to == IN_PROGRESS
                    || to == IMPLEMENTATION_FAILED;
            case ACCEPTED -> to == IN_PROGRESS;
            case REJECTED -> to == IN_PROGRESS;
            case IMPLEMENTATION_FAILED -> to == IN_PROGRESS || to == VERIFICATION_FAILED;
        };
    }

    /** Parses a metadata value; unknown/blank values map to {@link #NOT_STARTED}. */
    public static EngineeringOutcome parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return NOT_STARTED;
        }
        try {
            return valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return NOT_STARTED;
        }
    }
}
