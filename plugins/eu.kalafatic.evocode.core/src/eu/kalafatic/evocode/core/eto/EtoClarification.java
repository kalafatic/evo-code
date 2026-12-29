package eu.kalafatic.evocode.core.eto;

import java.time.Instant;

/** Blocking clarification question or recorded non-blocking assumption. */
public record EtoClarification(
        String id,
        String workflowId,
        String kind,
        boolean blocking,
        String question,
        String reason,
        String answer,
        String status,
        Instant createdAt,
        Instant answeredAt
) {
    public static final String KIND_QUESTION = "QUESTION";
    public static final String KIND_ASSUMPTION = "ASSUMPTION";
    public static final String OPEN = "OPEN";
    public static final String ANSWERED = "ANSWERED";
}
