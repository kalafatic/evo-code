package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.BuildResult;
import eu.kalafatic.evocode.core.service.BuildResultService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed build/test result store (verification evidence). */
public final class SqliteBuildResultService implements BuildResultService {

    private final SqliteDatabaseManager database;

    public SqliteBuildResultService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public BuildResult record(BuildResult result) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO build_results(id, session_id, repository_id, agent_run_id,"
                            + " change_set_id, kind, command, cwd, outcome, exit_code,"
                            + " tests_run, tests_failed, tests_skipped, output_ref,"
                            + " started_at, ended_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, result.id());
                s.setString(2, result.sessionId());
                s.setString(3, result.repositoryId());
                s.setString(4, result.agentRunId());
                s.setString(5, result.changeSetId());
                s.setString(6, result.kind());
                s.setString(7, result.command());
                s.setString(8, result.cwd());
                s.setString(9, result.outcome());
                if (result.exitCode() == null) {
                    s.setNull(10, java.sql.Types.INTEGER);
                } else {
                    s.setInt(10, result.exitCode());
                }
                setNullableInt(s, 11, result.testsRun());
                setNullableInt(s, 12, result.testsFailed());
                setNullableInt(s, 13, result.testsSkipped());
                s.setString(14, result.outputRef());
                s.setString(15, result.startedAt().toString());
                s.setString(16, result.completedAt() == null ? null
                        : result.completedAt().toString());
                s.executeUpdate();
            }
        });
        return result;
    }

    @Override
    public List<BuildResult> listBySession(String sessionId) {
        return database.query(connection -> {
            List<BuildResult> results = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM build_results WHERE session_id = ? ORDER BY started_at ASC")) {
                s.setString(1, sessionId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        results.add(map(rs));
                    }
                }
            }
            return results;
        });
    }

    @Override
    public Optional<BuildResult> latest(String sessionId, String repositoryId, String kind) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM build_results WHERE session_id = ? AND repository_id = ?"
                            + " AND kind = ? ORDER BY started_at DESC LIMIT 1")) {
                s.setString(1, sessionId);
                s.setString(2, repositoryId);
                s.setString(3, kind);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.empty();
                }
            }
        });
    }

    private static void setNullableInt(PreparedStatement s, int index, Integer value)
            throws java.sql.SQLException {
        if (value == null) {
            s.setNull(index, java.sql.Types.INTEGER);
        } else {
            s.setInt(index, value);
        }
    }

    private static BuildResult map(ResultSet rs) throws java.sql.SQLException {
        return new BuildResult(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("repository_id"),
                rs.getString("agent_run_id"),
                rs.getString("change_set_id"),
                rs.getString("kind"),
                rs.getString("command"),
                rs.getString("cwd"),
                rs.getString("outcome"),
                (Integer) rs.getObject("exit_code"),
                (Integer) rs.getObject("tests_run"),
                (Integer) rs.getObject("tests_failed"),
                (Integer) rs.getObject("tests_skipped"),
                rs.getString("output_ref"),
                Instant.parse(rs.getString("started_at")),
                rs.getString("ended_at") == null ? null
                        : Instant.parse(rs.getString("ended_at")));
    }
}
