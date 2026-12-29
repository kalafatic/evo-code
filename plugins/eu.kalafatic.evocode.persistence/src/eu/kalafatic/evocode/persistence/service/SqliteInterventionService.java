package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.Intervention;
import eu.kalafatic.evocode.core.service.InterventionService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed intervention store for interactive engineering collaboration. */
public final class SqliteInterventionService implements InterventionService {

    private final SqliteDatabaseManager database;

    public SqliteInterventionService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public Intervention record(Intervention intervention) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO interventions(id, session_id, kind, content, source_reference,"
                            + " target_candidate_id, target_change_set_id, status, decision,"
                            + " response, created_at, decided_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, intervention.id());
                s.setString(2, intervention.sessionId());
                s.setString(3, intervention.kind());
                s.setString(4, intervention.content());
                s.setString(5, intervention.sourceReference());
                s.setString(6, intervention.targetCandidateId());
                s.setString(7, intervention.targetChangeSetId());
                s.setString(8, intervention.status());
                s.setString(9, intervention.decision());
                s.setString(10, intervention.response());
                s.setString(11, intervention.createdAt().toString());
                s.setString(12, intervention.decidedAt() != null
                        ? intervention.decidedAt().toString() : null);
                s.executeUpdate();
            }
        });
        return intervention;
    }

    @Override
    public Intervention update(String id, String status, String decision, String response) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE interventions SET status = ?, decision = ?, response = ?,"
                            + " decided_at = ? WHERE id = ?")) {
                s.setString(1, status);
                s.setString(2, decision);
                s.setString(3, response);
                s.setString(4, Instant.now().toString());
                s.setString(5, id);
                s.executeUpdate();
            }
        });
        return get(id).orElse(null);
    }

    @Override
    public Optional<Intervention> get(String id) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM interventions WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<Intervention>empty();
                }
            }
        });
    }

    @Override
    public List<Intervention> listBySession(String sessionId) {
        return database.query(connection -> {
            List<Intervention> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM interventions WHERE session_id = ? ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(map(rs));
                    }
                }
            }
            return result;
        });
    }

    @Override
    public List<Intervention> listPending(String sessionId) {
        return database.query(connection -> {
            List<Intervention> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM interventions WHERE session_id = ? AND status IN"
                            + " ('RECEIVED','ANALYZED') ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(map(rs));
                    }
                }
            }
            return result;
        });
    }

    private static Intervention map(ResultSet rs) throws java.sql.SQLException {
        return new Intervention(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("kind"),
                rs.getString("content"),
                rs.getString("source_reference"),
                rs.getString("target_candidate_id"),
                rs.getString("target_change_set_id"),
                rs.getString("status"),
                rs.getString("decision"),
                rs.getString("response"),
                Instant.parse(rs.getString("created_at")),
                rs.getString("decided_at") != null
                        ? Instant.parse(rs.getString("decided_at")) : null);
    }
}
