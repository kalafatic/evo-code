package eu.kalafatic.evocode.core.service;

import eu.kalafatic.evocode.core.model.Intervention;

import java.util.List;
import java.util.Optional;

/**
 * Durable store for engineering interventions: the persistence contract for the interactive
 * collaboration capability. Interventions are recorded against the session (and, where
 * applicable, a candidate/ChangeSet/source revision) and transitioned through their
 * lifecycle. Nothing here authorizes source modification — the harness decides that.
 */
public interface InterventionService {

    /** Persists one intervention (initially RECEIVED). */
    Intervention record(Intervention intervention);

    /** Updates an intervention's status, decision and response. */
    Intervention update(String id, String status, String decision, String response);

    Optional<Intervention> get(String id);

    /** All interventions of one session, oldest first. */
    List<Intervention> listBySession(String sessionId);

    /** Interventions of one session still awaiting a terminal decision. */
    List<Intervention> listPending(String sessionId);
}
