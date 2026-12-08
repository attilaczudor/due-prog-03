package hu.due.rewear.config;

import hu.due.rewear.dao.DaoException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Manages embedded SQLite JDBC connections with foreign key enforcement and transaction helpers.
 * <p>
 * <b>Journal mode note:</b> SQLite's default rollback journal mode (DELETE) is intentionally kept
 * instead of WAL mode so that {@link hu.due.rewear.service.BackupService} can safely back up and
 * restore the database as a single self-contained {@code .db} file without risking orphaned
 * {@code -wal}/{@code -shm} sidecar files. Callers executing inside
 * {@link #executeInTransaction(SqlFunction)} / {@link #runInTransaction(SqlConsumer)} MUST reuse
 * the supplied {@link Connection} for all reads and writes to avoid {@code SQLITE_BUSY} lock
 * contention.
 */
public final class DatabaseManager {

    public static final Path DEFAULT_DB_PATH = AppPaths.defaultDatabasePath();

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection conn) throws SQLException;
    }

    @FunctionalInterface
    public interface SqlConsumer {
        void accept(Connection conn) throws SQLException;
    }

    private final Path databasePath;
    private final String jdbcUrl;

    public DatabaseManager() {
        this(DEFAULT_DB_PATH);
    }

    public DatabaseManager(Path databasePath) {
        this.databasePath = Objects.requireNonNull(databasePath, "databasePath").toAbsolutePath();
        this.jdbcUrl = "jdbc:sqlite:" + this.databasePath;
        ensureParentDirectory();
    }

    private void ensureParentDirectory() {
        Path parent = databasePath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new DaoException("Could not create database directory: " + parent, e);
            }
        }
    }

    public Path getDatabasePath() {
        return databasePath;
    }

    public String getJdbcUrl() {
        return jdbcUrl;
    }

    public Connection getConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON;");
            stmt.execute("PRAGMA busy_timeout = 5000;");
        }
        return conn;
    }

    public <T> T executeInTransaction(SqlFunction<T> action) {
        return executeInTransaction(action, false);
    }

    /** Reserve the SQLite writer before reading values that determine the write. */
    public <T> T executeInImmediateTransaction(SqlFunction<T> action) {
        return executeInTransaction(action, true);
    }

    private <T> T executeInTransaction(SqlFunction<T> action, boolean immediate) {
        try (Connection conn = getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            beginTransaction(conn, immediate);
            try {
                T result = action.apply(conn);
                conn.commit();
                return result;
            } catch (Error error) {
                // An Error is not caught below, and restoring auto-commit in the finally block would then
                // commit whatever the action had already written. Roll it back first, then let it go.
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    error.addSuppressed(suppressed);
                }
                throw error;
            } catch (Exception ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                if (ex instanceof DaoException daoEx) {
                    throw daoEx;
                }
                if (ex instanceof IllegalStateException || ex instanceof IllegalArgumentException) {
                    throw (RuntimeException) ex;
                }
                throw new DaoException("Transaction failed: " + ex.getMessage(), ex);
            } finally {
                try {
                    conn.setAutoCommit(previousAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is closing
                }
            }
        } catch (SQLException e) {
            throw new DaoException("Database connection error: " + e.getMessage(), e);
        }
    }

    private static void beginTransaction(Connection conn, boolean immediate) throws SQLException {
        if (!immediate) {
            conn.setAutoCommit(false);
            return;
        }
        var config = conn.unwrap(SQLiteConnection.class).getConnectionConfig();
        var previous = config.getTransactionMode();
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        try {
            conn.setAutoCommit(false);
        } finally {
            // The driver starts another transaction after commit or rollback. Leave that one deferred
            // so it does not acquire a new writer lock after the application has completed its work.
            config.setTransactionMode(previous);
        }
    }

    public void runInTransaction(SqlConsumer action) {
        executeInTransaction(conn -> {
            action.accept(conn);
            return null;
        });
    }
}
