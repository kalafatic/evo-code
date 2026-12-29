package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.Candidate;
import eu.kalafatic.evocode.core.service.CandidateService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed candidate store for evolutionary engineering execution. */
public final class SqliteCandidateService implements CandidateService {

    private final SqliteDatabaseManager database;

    public SqliteCandidateService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public Candidate record(Candidate candidate) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO candidates(id, session_id, process_id, round,"
                            + " parent_candidate_id, strategy_id, title, approach,"
                            + " worktree_root, state, evaluation, created_at, updated_at,"
                            + " baseline_ref)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, candidate.id());
                s.setString(2, candidate.sessionId());
                s.setString(3, candidate.processId());
                s.setInt(4, candidate.round());
                s.setString(5, candidate.parentCandidateId());
                s.setString(6, candidate.strategyId());
                s.setString(7, candidate.title());
                s.setString(8, candidate.approach());
                s.setString(9, candidate.worktreeRoot());
                s.setString(10, candidate.state());
                s.setString(11, candidate.evaluation());
                s.setString(12, candidate.createdAt().toString());
                s.setString(13, candidate.updatedAt().toString());
                s.setString(14, candidate.baselineRef());
                s.executeUpdate();
            }
        });
        return candidate;
    }

    @Override
    public Candidate update(String id, String state, String evaluation) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE candidates SET state = ?, evaluation = ?, updated_at = ?"
                            + " WHERE id = ?")) {
                s.setString(1, state);
                s.setString(2, evaluation);
                s.setString(3, Instant.now().toString());
                s.setString(4, id);
                s.executeUpdate();
            }
        });
        return get(id).orElse(null);
    }

    @Override
    public Optional<Candidate> get(String id) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM candidates WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<Candidate>empty();
                }
            }
        });
    }

    @Override
    public List<Candidate> listBySession(String sessionId) {
        return database.query(connection -> {
            List<Candidate> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM candidates WHERE session_id = ? ORDER BY round ASC,"
                            + " created_at ASC")) {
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
    public List<Candidate> listByRound(String sessionId, int round) {
        return database.query(connection -> {
            List<Candidate> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM candidates WHERE session_id = ? AND round = ?"
                            + " ORDER BY created_at ASC")) {
                s.setString(1, sessionId);
                s.setInt(2, round);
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
    public int latestRound(String sessionId) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT COALESCE(MAX(round), 0) FROM candidates WHERE session_id = ?")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    private static Candidate map(ResultSet rs) throws java.sql.SQLException {
        return new Candidate(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("process_id"),
                rs.getInt("round"),
                rs.getString("parent_candidate_id"),
                rs.getString("strategy_id"),
                rs.getString("title"),
                rs.getString("approach"),
                rs.getString("worktree_root"),
                rs.getString("state"),
                rs.getString("evaluation"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")),
                rs.getString("baseline_ref"));
    }
}
