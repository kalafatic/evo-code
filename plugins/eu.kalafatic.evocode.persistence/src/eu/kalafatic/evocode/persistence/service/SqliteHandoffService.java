package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.Handoff;
import eu.kalafatic.evocode.core.service.HandoffService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed structured handoff store (append-only checkpoints). */
public final class SqliteHandoffService implements HandoffService {

    private final SqliteDatabaseManager database;

    public SqliteHandoffService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public Handoff record(Handoff handoff) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO handoffs(id, session_id, process_id, agent_run_id, objective,"
                            + " state, completed_work, remaining_work, decisions, modified_files,"
                            + " known_problems, constraints, recommended_next_action, created_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, handoff.id());
                s.setString(2, handoff.sessionId());
                s.setString(3, handoff.processId());
                s.setString(4, handoff.agentRunId());
                s.setString(5, handoff.objective());
                s.setString(6, handoff.state());
                s.setString(7, handoff.completedWork());
                s.setString(8, handoff.remainingWork());
                s.setString(9, handoff.decisions());
                s.setString(10, handoff.modifiedFiles());
                s.setString(11, handoff.knownProblems());
                s.setString(12, handoff.constraints());
                s.setString(13, handoff.recommendedNextAction());
                s.setString(14, handoff.createdAt().toString());
                s.executeUpdate();
            }
        });
        return handoff;
    }

    @Override
    public Optional<Handoff> latest(String sessionId) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM handoffs WHERE session_id = ? ORDER BY created_at DESC LIMIT 1")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Handoff> listBySession(String sessionId) {
        return database.query(connection -> {
            List<Handoff> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM handoffs WHERE session_id = ? ORDER BY created_at ASC")) {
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

    private static Handoff map(ResultSet rs) throws java.sql.SQLException {
        return new Handoff(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("process_id"),
                rs.getString("agent_run_id"),
                rs.getString("objective"),
                rs.getString("state"),
                rs.getString("completed_work"),
                rs.getString("remaining_work"),
                rs.getString("decisions"),
                rs.getString("modified_files"),
                rs.getString("known_problems"),
                rs.getString("constraints"),
                rs.getString("recommended_next_action"),
                Instant.parse(rs.getString("created_at")));
    }
}
