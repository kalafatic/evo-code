package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.Handoff;

import java.util.List;
import java.util.Optional;

/**
 * Durable store for structured agent handoffs. Each handoff is an append-only checkpoint
 * of the engineering process at an execution boundary; the most recent one is the
 * authoritative continuation artifact for the next agent.
 */
public interface HandoffService {

    /** Persists one handoff (append-only). */
    Handoff record(Handoff handoff);

    /** The most recent handoff for a session, if any. */
    Optional<Handoff> latest(String sessionId);

    /** All handoffs of a session, oldest first. */
    List<Handoff> listBySession(String sessionId);
}
