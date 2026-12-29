package eu.kalafatic.evocode.core.event;

import java.time.Instant;
import java.util.Objects;

/** Standard immutable event value. */
public record StandardEvent(
        EvoCodeEventType type,
        String sessionId,
        Instant timestamp,
        String dataJson
) implements EvoCodeEvent {

    public StandardEvent {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(timestamp, "timestamp");
        dataJson = dataJson == null ? "" : dataJson;
    }

    public static StandardEvent of(EvoCodeEventType type, String sessionId, String dataJson) {
        return new StandardEvent(type, sessionId, Instant.now(), dataJson);
    }

    public static StandardEvent system(EvoCodeEventType type, String dataJson) {
        return new StandardEvent(type, null, Instant.now(), dataJson);
    }
}
