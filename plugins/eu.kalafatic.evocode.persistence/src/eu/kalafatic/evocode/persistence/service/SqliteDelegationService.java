package eu.kalafatic.evocode.persistence.service;

import eu.kalafatic.evocode.core.model.Delegation;
import eu.kalafatic.evocode.core.service.DelegationService;
import eu.kalafatic.evocode.persistence.db.SqliteDatabaseManager;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** SQLite-backed delegated-sub-agent store (append-only execution graph). */
public final class SqliteDelegationService implements DelegationService {

    private final SqliteDatabaseManager database;

    public SqliteDelegationService(SqliteDatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override
    public Delegation record(Delegation delegation) {
        database.inTransaction(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "INSERT INTO delegations(id, session_id, parent_agent_run_id, role, task,"
                            + " provider_id, model_id, state, dependencies, owned_resources,"
                            + " result, error, started_at, completed_at, agent_run_id)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                s.setString(1, delegation.id());
                s.setString(2, delegation.sessionId());
                s.setString(3, delegation.parentAgentRunId());
                s.setString(4, delegation.role());
                s.setString(5, delegation.task());
                s.setString(6, delegation.providerId());
                s.setString(7, delegation.modelId());
                s.setString(8, delegation.state());
                s.setString(9, delegation.dependencies());
                s.setString(10, delegation.ownedResources());
                s.setString(11, delegation.result());
                s.setString(12, delegation.error());
                s.setString(13, delegation.startedAt() != null
                        ? delegation.startedAt().toString() : null);
                s.setString(14, delegation.completedAt() != null
                        ? delegation.completedAt().toString() : null);
                s.setString(15, delegation.agentRunId());
                s.executeUpdate();
            }
        });
        return delegation;
    }

    @Override
    public Delegation update(String id, String state, String result, String error) {
        return update(id, state, result, error, null);
    }

    @Override
    public Delegation update(String id, String state, String result, String error,
                             String agentRunId) {
        database.inTransaction(connection -> {
            String timestamp = Instant.now().toString();
            boolean terminal = isTerminal(state);
            // completed_at is only stamped for terminal states so an in-flight update
            // never makes a RUNNING delegation look finished; agent_run_id is preserved
            // unless a new run id is explicitly supplied.
            try (PreparedStatement s = connection.prepareStatement(
                    "UPDATE delegations SET state = ?, result = ?, error = ?,"
                            + " completed_at = CASE WHEN ? THEN ? ELSE completed_at END,"
                            + " agent_run_id = COALESCE(?, agent_run_id) WHERE id = ?")) {
                s.setString(1, state);
                s.setString(2, result);
                s.setString(3, error);
                s.setInt(4, terminal ? 1 : 0);
                s.setString(5, timestamp);
                s.setString(6, agentRunId == null || agentRunId.isBlank()
                        ? null : agentRunId);
                s.setString(7, id);
                s.executeUpdate();
            }
        });
        return get(id).orElse(null);
    }

    private static boolean isTerminal(String state) {
        return Delegation.COMPLETED.equals(state)
                || Delegation.FAILED.equals(state)
                || Delegation.CANCELLED.equals(state)
                || Delegation.BLOCKED.equals(state)
                || Delegation.INTERRUPTED.equals(state);
    }

    @Override
    public Optional<Delegation> get(String id) {
        return database.query(connection -> {
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM delegations WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<Delegation>empty();
                }
            }
        });
    }

    @Override
    public List<Delegation> listBySession(String sessionId) {
        return database.query(connection -> {
            List<Delegation> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM delegations WHERE session_id = ? ORDER BY started_at ASC")) {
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
    public List<Delegation> listByParent(String parentAgentRunId) {
        return database.query(connection -> {
            List<Delegation> result = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement(
                    "SELECT * FROM delegations WHERE parent_agent_run_id = ?"
                            + " ORDER BY started_at ASC")) {
                s.setString(1, parentAgentRunId);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(map(rs));
                    }
                }
            }
            return result;
        });
    }

    private static Delegation map(ResultSet rs) throws java.sql.SQLException {
        return new Delegation(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("parent_agent_run_id"),
                rs.getString("role"),
                rs.getString("task"),
                rs.getString("provider_id"),
                rs.getString("model_id"),
                rs.getString("state"),
                rs.getString("dependencies"),
                rs.getString("owned_resources"),
                rs.getString("result"),
                rs.getString("error"),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("completed_at")),
                rs.getString("agent_run_id"));
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
