package eu.kalafatic.evocode.server;

import eu.kalafatic.evocode.core.event.EvoCodeEvent;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.log.EvoCodeLog;
import eu.kalafatic.evocode.persistence.events.EventLog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Server-Sent Events hub: bridges the EVO-Code event bus to HTTP streaming clients.
 *
 * <p>Each connection gets a bounded queue; slow clients drop events rather than block
 * the event bus. When a durable {@link EventLog} is available, SSE {@code id} fields use the
 * durable per-session sequence, enabling standard {@code Last-Event-ID} reconnection: the
 * reconnected client replays the events it missed before resuming the live stream.</p>
 */
public final class SseHub {

    private static final int QUEUE_CAPACITY = 256;
    private static final int MAX_CONNECTIONS = 64;

    private final EventBus eventBus;
    private final EventBus.Subscription subscription;
    private final Map<BlockingQueue<String>, String> connections = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong eventSequence =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.function.Supplier<EventLog> eventLogSupplier;

    public SseHub(EventBus eventBus) {
        this(eventBus, () -> null);
    }

    public SseHub(EventBus eventBus, java.util.function.Supplier<EventLog> eventLogSupplier) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.eventLogSupplier = eventLogSupplier == null ? () -> null : eventLogSupplier;
        this.subscription = eventBus.subscribe(e -> true, this::broadcast);
    }

    /** Opens an SSE stream for one session (all events when sessionId is null). */
    public InputStream open(String sessionId) {
        return open(sessionId, 0);
    }

    /**
     * Opens an SSE stream, first replaying durable events after {@code lastEventId} (standard
     * SSE {@code Last-Event-ID} reconnection), then continuing with the live stream.
     */
    public InputStream open(String sessionId, long lastEventId) {
        if (lastEventId > 0 && eventLogSupplier != null) {
            EventLog log = eventLogSupplier.get();
            if (log != null) {
                List<EventLog.PersistedEvent> replayed = log.replay(sessionId, lastEventId, 500);
                if (!replayed.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (EventLog.PersistedEvent event : replayed) {
                        sb.append(frame(event.sequence(), event.type(), event.dataJson()));
                    }
                    byte[] prefix = sb.toString().getBytes(StandardCharsets.UTF_8);
                    InputStream live = openLive(sessionId);
                    if (live == null) {
                        return new java.io.ByteArrayInputStream(prefix);
                    }
                    return new java.io.SequenceInputStream(
                            new java.io.ByteArrayInputStream(prefix), live);
                }
            }
        }
        return openLive(sessionId);
    }

    private InputStream openLive(String sessionId) {
        if (connections.size() >= MAX_CONNECTIONS) {
            return null;
        }
        BlockingQueue<String> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
        connections.put(queue, sessionId);
        return new SseInputStream(queue, sessionId, connections);
    }

    private void broadcast(EvoCodeEvent event) {
        // Monotonic ids across connections: clients can dedupe on reconnect overlap.
        long eventId = resolveEventId(event);
        for (Map.Entry<BlockingQueue<String>, String> entry : connections.entrySet()) {
            String sessionId = entry.getValue();
            if (sessionId != null && !sessionId.equals(event.sessionId())) {
                continue;
            }
            String frame = frame(eventId, event.type().name(), event.dataJson());
            if (!entry.getKey().offer(frame)) {
                entry.getKey().poll(); // drop oldest; slow client
            }
        }
    }

    private long resolveEventId(EvoCodeEvent event) {
        if (event.sessionId() != null && eventLogSupplier != null) {
            EventLog log = eventLogSupplier.get();
            if (log != null) {
                return log.lastSequence(event.sessionId());
            }
        }
        return eventSequence.incrementAndGet();
    }

    private static String frame(long id, String type, String data) {
        return "id: " + id + "\n"
                + "event: " + type + "\n"
                + "data: " + (data == null ? "" : data.replace("\n", "\\n")) + "\n\n";
    }

    public void close() {
        subscription.unsubscribe();
        for (BlockingQueue<String> queue : connections.keySet()) {
            queue.offer("event: shutdown\ndata: server shutting down\n\n");
        }
    }

    /** InputStream that reads SSE frames from a queue; terminates when the queue is done. */
    private static final class SseInputStream extends InputStream {

        private final BlockingQueue<String> queue;
        private final Map<BlockingQueue<String>, String> connections;
        private byte[] buffer = new byte[0];
        private int position;
        private boolean closed;

        SseInputStream(BlockingQueue<String> queue, String sessionId,
                       Map<BlockingQueue<String>, String> connections) {
            this.queue = queue;
            this.connections = connections;
            this.queue.offer("event: connected\ndata: {\"sessionId\":\""
                    + (sessionId == null ? "" : sessionId) + "\"}\n\n");
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (closed) {
                return -1;
            }
            while (position >= buffer.length) {
                String frame;
                try {
                    frame = queue.poll(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                if (frame == null) {
                    // keep-alive comment so proxies do not drop the connection
                    frame = ": keep-alive\n\n";
                }
                buffer = frame.getBytes(StandardCharsets.UTF_8);
                position = 0;
            }
            int available = buffer.length - position;
            int toCopy = Math.min(available, length);
            System.arraycopy(buffer, position, bytes, offset, toCopy);
            position += toCopy;
            return toCopy;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            connections.remove(queue);
        }
    }
}
