package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** Durable resource allocation/lease owned by an ETO workflow task. */
public record EtoResourceLease(
        String id,
        String workflowId,
        String taskId,
        String resourceType,
        double requested,
        double granted,
        String unit,
        String state,
        Instant leaseExpiresAt,
        Instant createdAt,
        Instant releasedAt,
        String details
) {
    public static final String ACTIVE = "ACTIVE";
    public static final String RELEASED = "RELEASED";
    public static final String EXPIRED = "EXPIRED";
    public static final String DENIED = "DENIED";

    public EtoResourceLease {
        unit = unit == null ? "" : unit;
        state = state == null ? ACTIVE : state;
        details = details == null ? "" : details;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }
}
