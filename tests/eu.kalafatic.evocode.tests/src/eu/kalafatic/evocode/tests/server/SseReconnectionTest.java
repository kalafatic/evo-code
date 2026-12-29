package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.InMemoryEventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.persistence.db.SchemaMigrationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;
import eu.kalafatic.evocode.persistence.events.EventLog;
import eu.kalafatic.evocode.server.SseHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSE {@code Last-Event-ID} reconnection: a reconnecting client replays the durable events it
 * missed (by durable sequence) before the live stream resumes.
 */
class SseReconnectionTest {

    @TempDir
    Path temp;

    @Test
    void reconnectionReplaysMissedEventsByDurableSequence() throws Exception {
        SqliteDatabaseManager db = new SqliteDatabaseManager(temp.resolve("sse.db"));
        new SchemaMigrationService(db).migrate();
        InMemoryEventBus bus = new InMemoryEventBus(null, t -> {}); // synchronous
        EventLog log = new EventLog(db, bus);
        SseHub hub = new SseHub(bus, () -> log);

        bus.publish(StandardEvent.of(EvoCodeEventType.SESSION_CREATED, "s1", "{}"));
        bus.publish(StandardEvent.of(EvoCodeEventType.MESSAGE_APPENDED, "s1", "{}"));
        bus.publish(StandardEvent.of(EvoCodeEventType.SESSION_STATE_CHANGED, "s1", "{}"));

        // Reconnect with Last-Event-ID = 1: replay events 2 and 3, then go live.
        InputStream stream = hub.open("s1", 1);
        assertTrue(stream != null);
        String frames = readFrames(stream, 2);

        assertTrue(frames.contains("id: 2"), frames);
        assertTrue(frames.contains("id: 3"), frames);
        assertFalse(frames.contains("id: 1"), "already-seen event must not be replayed");
        stream.close();
        log.close();
    }

    private static String readFrames(InputStream stream, int frameCount) throws Exception {
        StringBuilder out = new StringBuilder();
        int separators = 0;
        while (separators < frameCount && out.length() < 1_000_000) {
            int b = stream.read();
            if (b < 0) {
                break;
            }
            out.append((char) b);
            if (out.length() >= 2
                    && out.charAt(out.length() - 1) == '\n'
                    && out.charAt(out.length() - 2) == '\n') {
                separators++;
            }
        }
        return out.toString();
    }
}
