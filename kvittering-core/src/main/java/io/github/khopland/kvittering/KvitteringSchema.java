package io.github.khopland.kvittering;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * Manages the Postgres schema for Kvittering. All migration scripts are idempotent and safe to run on
 * every startup across multiple nodes.
 */
public final class KvitteringSchema {

    public static final String DEFAULT_NAME = "kvittering";

    private static final Pattern SCHEMA_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final List<String> MIGRATIONS = List.of("schema/001_initial.sql");

    private KvitteringSchema() {}

    public static String requireValidSchema(String schema) {
        Objects.requireNonNull(schema, "schema");
        if (!SCHEMA_NAME.matcher(schema).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Postgres schema name (must match " + SCHEMA_NAME + "): " + schema);
        }
        return schema;
    }

    public static void migrate(DataSource dataSource) {
        migrate(dataSource, DEFAULT_NAME);
    }

    public static void migrate(DataSource dataSource, String schema) {
        Objects.requireNonNull(dataSource, "dataSource");
        String validSchema = requireValidSchema(schema);
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(false);
                try (Statement stmt = conn.createStatement()) {
                    for (String script : MIGRATIONS) {
                        String sql = SqlLoader.load(script, validSchema);
                        stmt.execute(sql);
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    e.addSuppressed(suppressed);
                }
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is closing
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to migrate Kvittering schema '" + validSchema + "'", e);
        }
    }
}
