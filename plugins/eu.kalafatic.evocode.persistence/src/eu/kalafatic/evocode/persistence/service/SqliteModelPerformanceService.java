package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.ModelPerformance;
import eu.kalafatic.evocode.core.service.ModelPerformanceService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** SQLite-backed model-performance history. */
public final class SqliteModelPerformanceService implements ModelPerformanceService {

    private final SqliteDatabaseManager database;

    public SqliteModelPerformanceService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public ModelPerformance record(ModelPerformance sample) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO model_performance(id, provider_id, model_id, session_id,"
                            + " agent_run_id, role, success, evaluation_verdict, duration_ms,"
                            + " tool_calls, error, recorded_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, sample.id());
                s.setString(2, sample.providerId());
                s.setString(3, sample.modelId());
                s.setString(4, sample.sessionId());
                s.setString(5, sample.agentRunId());
                s.setString(6, sample.role());
                s.setInt(7, sample.success() ? 1 : 0);
                s.setString(8, sample.evaluationVerdict());
                s.setLong(9, sample.durationMs());
                s.setInt(10, sample.toolCalls());
                s.setString(11, sample.error());
                s.setString(12, sample.recordedAt().toString());
                s.executeUpdate();
            }
        });
        return sample;
    }

    @Override
    public List<ModelPerformance> recent(String providerId, String modelId, int limit) {
        return database.query(connection -> {
            List<ModelPerformance> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM model_performance WHERE provider_id = ? AND model_id = ?"
                            + " ORDER BY recorded_at DESC LIMIT ?")) {
                s.setString(1, providerId);
                s.setString(2, modelId);
                s.setInt(3, Math.min(Math.max(limit, 1), 500));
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
    public List<ModelPerformance> bySession(String sessionId) {
        return database.query(connection -> {
            List<ModelPerformance> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM model_performance WHERE session_id = ?"
                            + " ORDER BY recorded_at DESC")) {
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

    private static ModelPerformance map(ResultSet rs) throws java.sql.SQLException {
        return new ModelPerformance(
                rs.getString("id"),
                rs.getString("provider_id"),
                rs.getString("model_id"),
                rs.getString("session_id"),
                rs.getString("agent_run_id"),
                rs.getString("role"),
                rs.getInt("success") == 1,
                rs.getString("evaluation_verdict"),
                rs.getLong("duration_ms"),
                rs.getInt("tool_calls"),
                rs.getString("error"),
                Instant.parse(rs.getString("recorded_at")));
    }
}
