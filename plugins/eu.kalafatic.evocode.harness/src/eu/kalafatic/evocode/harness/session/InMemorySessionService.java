package eu.kalafatic.evocode.harness.session;

import eu.kalafatic.evocode.core.event.EvoCodeEventType;
import eu.kalafatic.evocode.core.event.EventBus;
import eu.kalafatic.evocode.core.event.StandardEvent;
import eu.kalafatic.evocode.core.model.Message;
import eu.kalafatic.evocode.core.model.MessageRole;
import eu.kalafatic.evocode.core.model.Session;
import eu.kalafatic.evocode.core.model.SessionState;
import eu.kalafatic.evocode.core.service.InvalidStateTransitionException;
import eu.kalafatic.evocode.core.service.SessionService;
import eu.kalafatic.evocode.core.service.WorkspaceService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory session service (WP5.5). The SQLite-backed implementation replaces it in
 * WP5.7 without changing the {@link SessionService} contract.
 *
 * <p>State transitions are validated exclusively through the session state machine;
 * persistence is the responsibility of the WP5.7 implementation. Events are published
 * after state changes are applied.</p>
 */
public final class InMemorySessionService implements SessionService {

    private final EventBus eventBus;
    private final java.util.function.Supplier<WorkspaceService> workspaceSupplier;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Message>> messages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> sequences = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

    public InMemorySessionService(EventBus eventBus, WorkspaceService workspaceService) {
        this(eventBus, () -> workspaceService);
    }

    public InMemorySessionService(EventBus eventBus,
                                  java.util.function.Supplier<WorkspaceService> workspaceSupplier) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
    }

    @Override
    public Session createSession(CreateSessionRequest request) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(request.workspaceId(), "workspaceId");
        WorkspaceService workspaceService = workspaceSupplier.get();
        if (workspaceService == null || workspaceService.getWorkspace(request.workspaceId()).isEmpty()) {
            throw new IllegalArgumentException(
                    "Unknown workspace: " + request.workspaceId());
        }
        String id = UUID.randomUUID().toString();
        Session session = Session.builder()
                .id(id)
                .title(request.title() != null && !request.title().isBlank()
                        ? request.title() : "Untitled session")
                .workspaceId(request.workspaceId())
                .state(SessionState.CREATED)
                .providerId(request.providerId())
                .modelId(request.modelId())
                .agentRole(request.agentRole() != null ? request.agentRole()
                        : eu.kalafatic.evocode.core.model.AgentRole.MAIN)
                .metadata(request.metadata())
                .build();
        sessions.put(id, session);
        messages.put(id, new ArrayList<>());
        sequences.put(id, new AtomicLong());
        eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_CREATED, id,
                "{\"sessionId\":\"" + id + "\"}"));
        return session;
    }

    @Override
    public Optional<Session> getSession(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    @Override
    public List<Session> listSessions(String workspaceId) {
        List<Session> result = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (session.getWorkspaceId().equals(workspaceId)) {
                result.add(session);
            }
        }
        result.sort((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()));
        return result;
    }

    @Override
    public <T> T withSessionLock(String sessionId, java.util.function.Supplier<T> operation) {
        Objects.requireNonNull(operation, "operation");
        Object lock = sessionLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            return operation.get();
        }
    }

    @Override
    public Session transition(String sessionId, SessionState target) {
        return sessions.compute(sessionId, (id, current) -> {
            if (current == null) {
                throw new IllegalArgumentException("Unknown session: " + sessionId);
            }
            if (!SessionState.isValidTransition(current.getState(), target)) {
                throw new InvalidStateTransitionException("Invalid session transition "
                        + current.getState() + " -> " + target + " for session " + sessionId);
            }
            Session updated = current.withState(target);
            eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_STATE_CHANGED, sessionId,
                    "{\"from\":\"" + current.getState() + "\",\"to\":\"" + target + "\"}"));
            return updated;
        });
    }

    @Override
    public Message appendMessage(String sessionId, MessageRole role, String content) {
        return appendMessage(sessionId, role, content, "");
    }

    @Override
    public Message appendMessage(String sessionId, MessageRole role, String content,
                                 String metadataJson) {
        Objects.requireNonNull(role, "role");
        if (!sessions.containsKey(sessionId)) {
            throw new IllegalArgumentException("Unknown session: " + sessionId);
        }
        List<Message> history = messages.computeIfAbsent(sessionId, k -> new ArrayList<>());
        long sequence = sequences.computeIfAbsent(sessionId, k -> new AtomicLong())
                .incrementAndGet();
        Message message = new Message(UUID.randomUUID().toString(), sessionId, role,
                content, sequence, Instant.now(), metadataJson);
        synchronized (history) {
            history.add(message);
        }
        eventBus.publish(StandardEvent.of(EvoCodeEventType.MESSAGE_APPENDED, sessionId,
                "{\"messageId\":\"" + message.id() + "\",\"role\":\"" + role + "\"}"));
        return message;
    }

    @Override
    public Session renameSession(String sessionId, String newTitle) {
        if (newTitle == null || newTitle.isBlank()) {
            throw new IllegalArgumentException("Session title must not be blank");
        }
        Session updated = sessions.compute(sessionId, (id, current) -> {
            if (current == null) {
                throw new IllegalArgumentException("Unknown session: " + sessionId);
            }
            return Session.builder()
                    .id(current.getId())
                    .title(newTitle)
                    .workspaceId(current.getWorkspaceId())
                    .state(current.getState())
                    .providerId(current.getProviderId())
                    .modelId(current.getModelId())
                    .agentRole(current.getAgentRole())
                    .metadata(current.getMetadata())
                    .createdAt(current.getCreatedAt())
                    .updatedAt(Instant.now())
                    .build();
        });
        eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_RENAMED, sessionId,
                "{\"title\":\"" + newTitle.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\"}"));
        return updated;
    }

    @Override
    public Session updateMetadata(String sessionId, Map<String, String> updates) {
        Objects.requireNonNull(updates, "updates");
        Object lock = sessionLocks.computeIfAbsent(sessionId, k -> new Object());
        synchronized (lock) {
            Session current = sessions.get(sessionId);
            if (current == null) {
                throw new IllegalArgumentException("Unknown session: " + sessionId);
            }
            Map<String, String> merged = new java.util.LinkedHashMap<>(current.getMetadata());
            String oldOutcome = merged.get(
                    eu.kalafatic.evocode.core.model.EngineeringOutcome.KEY);
            for (Map.Entry<String, String> entry : updates.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                if (entry.getValue() == null) {
                    merged.remove(entry.getKey());
                } else {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }
            String newOutcome = merged.get(
                    eu.kalafatic.evocode.core.model.EngineeringOutcome.KEY);
            boolean engineeringChanged = !Objects.equals(oldOutcome, newOutcome);
            Session updated = current.withMetadata(merged);
            sessions.put(sessionId, updated);
            eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_METADATA_UPDATED,
                    sessionId, "{\"keys\":" + jsonArray(updates.keySet()) + "}"));
            if (engineeringChanged) {
                eventBus.publish(StandardEvent.of(
                        EvoCodeEventType.ENGINEERING_OUTCOME_RECORDED, sessionId,
                        "{\"outcome\":\"" + (newOutcome == null ? "" : newOutcome)
                                + "\",\"orchestration\":\""
                                + updated.getOrchestrationOutcome() + "\"}"));
            }
            return updated;
        }
    }

    private static String jsonArray(java.util.Collection<String> values) {
        StringBuilder out = new StringBuilder("[");
        boolean first = true;
        for (String value : values) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append('"').append(value == null ? "" : value.replace("\\", "\\\\")
                    .replace("\"", "\\\"")).append('"');
        }
        return out.append(']').toString();
    }

    @Override
    public void deleteSession(String sessionId) {
        Session removed = sessions.remove(sessionId);
        if (removed == null) {
            return; // idempotent
        }
        messages.remove(sessionId);
        sequences.remove(sessionId);
        eventBus.publish(StandardEvent.of(EvoCodeEventType.SESSION_DELETED, sessionId,
                "{\"sessionId\":\"" + sessionId + "\"}"));
    }

    @Override
    public List<Message> listMessages(String sessionId) {
        List<Message> history = messages.get(sessionId);
        if (history == null) {
            return List.of();
        }
        synchronized (history) {
            return List.copyOf(history);
        }
    }
}
