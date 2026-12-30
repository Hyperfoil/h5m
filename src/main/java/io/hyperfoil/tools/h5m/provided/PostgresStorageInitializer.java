package io.hyperfoil.tools.h5m.provided;

import io.agroal.api.AgroalDataSource;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Configures PostgreSQL-specific storage settings at startup.
 * <p>
 * Sets {@code LZ4} TOAST compression on {@code value.data} (PostgreSQL 14+) to
 * cut CPU and latency on large JSON root-value inserts compared to the default
 * {@code pglz} algorithm. Existing rows remain transparently readable, SQLite
 * deployments are skipped, and PostgreSQL builds without LZ4 support fall back
 * cleanly to the database default.
 */
@ApplicationScoped
public class PostgresStorageInitializer {

    @Inject
    AgroalDataSource dataSource;

    @Inject
    DatabaseEngine db;

    @ConfigProperty(name = "h5m.postgres.toast-compression", defaultValue = "lz4")
    String toastCompression;

    void onStart(@Observes @Priority(1) StartupEvent ev) {
        if (db.isSQLite()) {
            configureSqlitePartialFolderIndex();
            return;
        }
        String mode = toastCompression == null ? "" : toastCompression.trim().toLowerCase(Locale.ROOT);
        String alterSql = switch (mode) {
            case "", "off", "none" -> null;
            case "lz4" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION lz4";
            case "pglz" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION pglz";
            case "default" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION default";
            default -> {
                Log.warnf("Unsupported h5m.postgres.toast-compression value '%s' (expected lz4, pglz, default, or none); skipping", toastCompression);
                yield null;
            }
        };
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            if (!"PostgreSQL".equalsIgnoreCase(meta.getDatabaseProductName())) {
                return;
            }

            configureValueToastCompression(conn, meta, mode, alterSql);
            configureUploadPayloadExternalStorage(conn);
            configurePostgresPartialFolderIndex(conn);
        } catch (SQLException e) {
            Log.warnf("Could not configure PostgreSQL storage settings (%s); continuing with database defaults",
                    e.getMessage());
        }
    }

    private void configureValueToastCompression(Connection conn, DatabaseMetaData meta, String mode, String alterSql) {
        if (alterSql == null) {
            return;
        }
        try {
            if (meta.getDatabaseMajorVersion() < 14) {
                Log.debugf("PostgreSQL %d.%d does not support per-column TOAST compression; skipping",
                        meta.getDatabaseMajorVersion(), meta.getDatabaseMinorVersion());
                return;
            }

            String current = null;
            boolean columnFound = false;
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                         "SELECT attcompression FROM pg_attribute " +
                         "WHERE attrelid = to_regclass('value') AND attname = 'data' AND NOT attisdropped")) {
                if (rs.next()) {
                    columnFound = true;
                    current = rs.getString(1);
                }
            }
            if (!columnFound) {
                Log.debug("Table 'value' column 'data' not found; skipping TOAST compression setup");
                return;
            }
            if (matchesCompression(current, mode)) {
                Log.debugf("PostgreSQL TOAST compression on value.data is already '%s'", mode);
                return;
            }

            executeDdl(conn, alterSql);
            Log.infof("Configured PostgreSQL TOAST compression on value.data to %s", mode);
        } catch (SQLException e) {
            Log.warnf("Could not configure PostgreSQL TOAST compression on value.data to %s (%s); continuing with database default",
                    mode, e.getMessage());
        }
    }

    /**
     * Configures {@code upload_payload.payload} to {@code STORAGE EXTERNAL} so PostgreSQL
     * skips redundant TOAST compression attempts on already Zstd-compressed upload blobs.
     */
    private void configureUploadPayloadExternalStorage(Connection conn) {
        try {
            String current = null;
            boolean columnFound = false;
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                         "SELECT attstorage FROM pg_attribute " +
                         "WHERE attrelid = to_regclass('upload_payload') AND attname = 'payload' AND NOT attisdropped")) {
                if (rs.next()) {
                    columnFound = true;
                    current = rs.getString(1);
                }
            }
            if (!columnFound) {
                Log.debug("Table 'upload_payload' column 'payload' not found; skipping EXTERNAL storage setup");
                return;
            }
            if (current != null && !current.isEmpty() && current.charAt(0) == 'e') {
                Log.debug("PostgreSQL TOAST storage on upload_payload.payload is already EXTERNAL");
                return;
            }
            executeDdl(conn, "ALTER TABLE upload_payload ALTER COLUMN payload SET STORAGE EXTERNAL");
            Log.info("Configured PostgreSQL TOAST storage on upload_payload.payload to EXTERNAL");
        } catch (SQLException e) {
            Log.warnf("Could not configure PostgreSQL STORAGE EXTERNAL on upload_payload.payload (%s); continuing with database default",
                    e.getMessage());
        }
    }

    /**
     * Ensures {@code idx_value_folder_id} is a partial index ({@code WHERE folder_id IS NOT NULL}).
     * Over 98% of {@code value} rows are derived values with {@code folder_id IS NULL}, so a partial
     * index eliminates nearly all index maintenance overhead while keeping folder lookups and deletes fast.
     */
    private void configurePostgresPartialFolderIndex(Connection conn) {
        try {
            boolean tableExists = false;
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT to_regclass('value')")) {
                if (rs.next()) {
                    tableExists = rs.getObject(1) != null;
                }
            }
            if (!tableExists) {
                return;
            }
            String existingDef = null;
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                         "SELECT indexdef FROM pg_indexes " +
                         "WHERE schemaname = current_schema() AND tablename = 'value' AND indexname = 'idx_value_folder_id'")) {
                if (rs.next()) {
                    existingDef = rs.getString(1);
                }
            }
            if (existingDef != null) {
                if (existingDef.toUpperCase(Locale.ROOT).contains("WHERE (FOLDER_ID IS NOT NULL)")
                        || existingDef.toUpperCase(Locale.ROOT).contains("WHERE FOLDER_ID IS NOT NULL")) {
                    Log.debug("PostgreSQL partial index idx_value_folder_id is already configured");
                    return;
                }
                executeDdl(conn, "DROP INDEX IF EXISTS idx_value_folder_id");
            }
            executeDdl(conn, "CREATE INDEX IF NOT EXISTS idx_value_folder_id ON value (folder_id) WHERE folder_id IS NOT NULL");
            Log.info("Configured PostgreSQL partial index idx_value_folder_id (WHERE folder_id IS NOT NULL)");
        } catch (SQLException e) {
            Log.warnf("Could not configure partial index idx_value_folder_id on value (%s)", e.getMessage());
        }
    }

    private void configureSqlitePartialFolderIndex() {
        try (Connection conn = dataSource.getConnection()) {
            boolean tableExists = false;
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                         "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'value'")) {
                tableExists = rs.next();
            }
            if (!tableExists) {
                return;
            }
            executeDdl(conn, "CREATE INDEX IF NOT EXISTS idx_value_folder_id ON value (folder_id) WHERE folder_id IS NOT NULL");
        } catch (SQLException e) {
            Log.warnf("Could not configure SQLite partial index idx_value_folder_id on value (%s)", e.getMessage());
        }
    }

    private static void executeDdl(Connection conn, String ddl) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(ddl);
            if (!conn.getAutoCommit()) {
                conn.commit();
            }
        } catch (SQLException e) {
            if (!conn.getAutoCommit()) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
            }
            throw e;
        }
    }

    static boolean matchesCompression(String attcompression, String desiredMode) {
        char code = (attcompression == null || attcompression.isEmpty()) ? '\0' : attcompression.charAt(0);
        return switch (desiredMode) {
            case "lz4" -> code == 'l';
            case "pglz" -> code == 'p';
            case "default" -> code == '\0' || code == ' ';
            default -> false;
        };
    }
}
