package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.Experience;
import eu.kalafatic.evocode.core.service.ExperienceService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** SQLite-backed experience memory store. */
public final class SqliteExperienceService implements ExperienceService {

    private final SqliteDatabaseManager database;

    public SqliteExperienceService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public Experience record(Experience experience) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO experiences(id, kind, key, content, evidence, success,"
                            + " verified, session_id, created_at, confidence, provenance)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, experience.id());
                s.setString(2, experience.kind());
                s.setString(3, experience.key());
                s.setString(4, experience.content());
                s.setString(5, experience.evidence());
                s.setInt(6, experience.success() ? 1 : 0);
                s.setInt(7, experience.verified() ? 1 : 0);
                s.setString(8, experience.sessionId());
                s.setString(9, experience.createdAt().toString());
                s.setDouble(10, experience.confidence());
                s.setString(11, experience.provenance());
                s.executeUpdate();
            }
        });
        return experience;
    }

    @Override
    public List<Experience> list(String kind) {
        return database.query(connection -> {
            List<Experience> result = new ArrayList<>();
            String sql = kind == null ? "SELECT * FROM experiences ORDER BY created_at ASC"
                    : "SELECT * FROM experiences WHERE kind = ? ORDER BY created_at ASC";
            try (PreparedStatement s = connection.prepareStatement(sql)) {
                if (kind != null) {
                    s.setString(1, kind);
                }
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
    public List<Experience> search(String term, int limit) {
        return database.query(connection -> {
            List<Experience> result = new ArrayList<>();
            String like = "%" + term.toLowerCase() + "%";
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM experiences WHERE LOWER(key) LIKE ? OR LOWER(content) LIKE ?"
                            + " ORDER BY created_at DESC LIMIT ?")) {
                s.setString(1, like);
                s.setString(2, like);
                s.setInt(3, Math.min(Math.max(limit, 1), 100));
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
    public java.util.Optional<Experience> get(String id) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM experiences WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? java.util.Optional.of(map(rs))
                            : java.util.Optional.<Experience>empty();
                }
            }
        });
    }

    @Override
    public Experience recordOutcome(String id, boolean improved) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE experiences SET confidence = MIN(1.0, MAX(0.0, confidence + ?))"
                            + " WHERE id = ?")) {
                s.setDouble(1, improved ? 0.1 : -0.1);
                s.setString(2, id);
                s.executeUpdate();
            }
        });
        return get(id).orElse(null);
    }

    private static Experience map(ResultSet rs) throws java.sql.SQLException {
        return new Experience(
                rs.getString("id"),
                rs.getString("kind"),
                rs.getString("key"),
                rs.getString("content"),
                rs.getString("evidence"),
                rs.getInt("success") == 1,
                rs.getInt("verified") == 1,
                rs.getString("session_id"),
                Instant.parse(rs.getString("created_at")),
                rs.getDouble("confidence"),
                rs.getString("provenance"));
    }
}
