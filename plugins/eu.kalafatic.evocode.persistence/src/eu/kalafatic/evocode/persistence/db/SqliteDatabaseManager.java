package eu.kalafatic.evocode.persistence.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * SQLite connection manager: single database file, WAL journal, foreign keys, busy
 * timeout. Connections are short-lived; no connection is held across long operations.
 */
public final class SqliteDatabaseManager implements AutoCloseable {

    static {
        // In OSGi the JDBC DriverManager service-loader lookup does not work; the
        // sqlite driver must be loaded explicitly.
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final String url;

    public SqliteDatabaseManager(java.nio.file.Path databaseFile) {
        Objects.requireNonNull(databaseFile, "databaseFile");
        this.url = "jdbc:sqlite:" + databaseFile.toAbsolutePath();
    }

    private static final long BUSY_TIMEOUT_MS = 5000L;
    private static final int TRANSACTION_MAX_ATTEMPTS = 3;
    private volatile boolean walConfigured;

    /**
     * Opens a new connection with the standard pragmas applied. {@code busy_timeout} is
     * configured before any mode pragma so a concurrent writer waits instead of failing
     * immediately with SQLITE_BUSY while the database is already in WAL mode.
     */
    public Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
            statement.execute("PRAGMA foreign_keys=ON");
        }
        ensureWalMode(connection);
        return connection;
    }

    private void ensureWalMode(Connection connection) throws SQLException {
        if (walConfigured) {
            return;
        }
        synchronized (this) {
            if (walConfigured) {
                return;
            }
            try (Statement statement = connection.createStatement();
                 java.sql.ResultSet rs = statement.executeQuery("PRAGMA journal_mode")) {
                String mode = rs.next() ? rs.getString(1) : "";
                if (!"wal".equalsIgnoreCase(mode)) {
                    statement.execute("PRAGMA journal_mode=WAL");
                }
            }
            walConfigured = true;
        }
    }

    /**
     * Runs a single write transaction. Commits on success, rolls back on failure.
     * Callers must not hold the connection beyond the operation. Transient SQLite
     * busy/locked failures are retried with bounded backoff; the original cause is
     * always preserved in the diagnostic exception.
     */
    public void inTransaction(SqlRunnable operation) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= TRANSACTION_MAX_ATTEMPTS; attempt++) {
            try {
                try (Connection connection = open()) {
                    connection.setAutoCommit(false);
                    try {
                        operation.run(connection);
                        connection.commit();
                        return;
                    } catch (Exception e) {
                        try {
                            connection.rollback();
                        } catch (SQLException ignored) {
                            // rollback failure must not hide the original transaction cause
                        }
                        if (e instanceof RuntimeException runtimeException) {
                            throw runtimeException;
                        }
                        throw new IllegalStateException("Database transaction failed: "
                                + describe(e), e);
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("Database access failed: "
                            + describe(e), e);
                }
            } catch (RuntimeException e) {
                lastFailure = e;
                if (!isBusy(e) || attempt >= TRANSACTION_MAX_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(50L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw lastFailure == null ? new IllegalStateException("Database transaction failed")
                : lastFailure;
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
    }

    private static boolean isBusy(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql) {
                int code = sql.getErrorCode();
                if (code == 5 || code == 6) { // SQLITE_BUSY / SQLITE_LOCKED
                    return true;
                }
            }
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("sqlite_busy") || lower.contains("database is locked")
                        || lower.contains("sqlite_locked")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /** Runs a single read operation on a fresh connection. */
    public <T> T query(SqlFunction<T> operation) {
        try (Connection connection = open()) {
            return operation.apply(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("Database query failed", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Database query failed", e);
        }
    }

    @FunctionalInterface
    public interface SqlRunnable {
        void run(Connection connection) throws Exception;
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws Exception;
    }

    @Override
    public void close() {
        // Connections are created per operation; nothing to close globally.
    }
}
