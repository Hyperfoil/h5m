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
            return;
        }
        String mode = toastCompression == null ? "" : toastCompression.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || "off".equals(mode) || "none".equals(mode)) {
            return;
        }
        String alterSql = switch (mode) {
            case "lz4" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION lz4";
            case "pglz" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION pglz";
            case "default" -> "ALTER TABLE value ALTER COLUMN data SET COMPRESSION default";
            default -> {
                Log.warnf("Unsupported h5m.postgres.toast-compression value '%s' (expected lz4, pglz, default, or none); skipping", toastCompression);
                yield null;
            }
        };
        if (alterSql == null) {
            return;
        }

        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            if (!"PostgreSQL".equalsIgnoreCase(meta.getDatabaseProductName())) {
                return;
            }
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

            try (Statement stmt = conn.createStatement()) {
                stmt.execute(alterSql);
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
            Log.infof("Configured PostgreSQL TOAST compression on value.data to %s", mode);
        } catch (SQLException e) {
            Log.warnf("Could not configure PostgreSQL TOAST compression on value.data to %s (%s); continuing with database default",
                    mode, e.getMessage());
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
