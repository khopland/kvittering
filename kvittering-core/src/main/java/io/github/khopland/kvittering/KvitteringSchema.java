package io.github.khopland.kvittering;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * Manages Kvittering's PostgreSQL schema for built-in startup migration, Flyway, and Liquibase.
 *
 * <p>All three paths execute the exact same idempotent SQL script under {@code io/github/khopland/kvittering/db/}:
 *
 * <ul>
 *   <li><strong>Built-in:</strong> {@link #migrate(DataSource, String)} (enabled by default).
 *   <li><strong>Flyway:</strong> point Flyway at {@link #FLYWAY_LOCATION} for the default {@code kvittering}
 *       schema (shipped as a repeatable {@code R__} migration so it never clashes with an app's {@code V1__}),
 *       or wrap {@link #scripts(String)} in repeatable Flyway {@code JavaMigration}s for a custom schema.
 *   <li><strong>Liquibase:</strong> include {@link #LIQUIBASE_CHANGELOG} from your master changelog and
 *       optionally set the {@code kvittering.schema} Liquibase property.
 * </ul>
 */
public final class KvitteringSchema {

    public static final String DEFAULT_NAME = "kvittering";
    public static final String FLYWAY_LOCATION = "classpath:io/github/khopland/kvittering/db";
    public static final String LIQUIBASE_CHANGELOG =
            "io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml";
    public static final int CURRENT_VERSION = 1;

    // Lowercase only so unquoted Postgres identifiers always match pg_namespace / information_schema.
    private static final Pattern SCHEMA_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    private static final String DB_RESOURCE_DIR = "/io/github/khopland/kvittering/db/";
    private static final long ADVISORY_LOCK_NAMESPACE = 0x6B76_6974_7465_7200L; // "kvitter\0"

    private static final List<ScriptEntry> SCRIPTS = List.of(
            new ScriptEntry(1, "R__kvittering_001_schema.sql", "Initial Kvittering schema"));

    private record ScriptEntry(int version, String fileName, String description) {}

    /** A rendered SQL migration script ready to run against a specific Postgres schema. */
    public record MigrationScript(int version, String fileName, String description, String sql) {
        public MigrationScript {
            Objects.requireNonNull(fileName, "fileName");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(sql, "sql");
        }
    }

    private KvitteringSchema() {}

    public static String requireValidSchema(String schema) {
        Objects.requireNonNull(schema, "schema");
        if (!SCHEMA_NAME.matcher(schema).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Postgres schema name (must be lowercase and match " + SCHEMA_NAME + "): " + schema);
        }
        return schema;
    }

    public static List<String> scriptNames() {
        return SCRIPTS.stream().map(ScriptEntry::fileName).toList();
    }

    public static List<MigrationScript> scripts() {
        return scripts(DEFAULT_NAME);
    }

    /** Returns every migration script rendered for {@code schema} in version order. */
    public static List<MigrationScript> scripts(String schema) {
        String validSchema = requireValidSchema(schema);
        List<MigrationScript> result = new ArrayList<>(SCRIPTS.size());
        for (ScriptEntry entry : SCRIPTS) {
            String rawSql = loadRawScript(entry.fileName());
            String rendered = renderForSchema(rawSql, validSchema);
            result.add(new MigrationScript(entry.version(), entry.fileName(), entry.description(), rendered));
        }
        return List.copyOf(result);
    }

    public static void migrate(DataSource dataSource) {
        migrate(dataSource, DEFAULT_NAME);
    }

    /**
     * Applies any unapplied migration scripts to {@code schema} under a transaction-scoped Postgres
     * advisory lock so concurrent node startups do not race on DDL.
     */
    public static void migrate(DataSource dataSource, String schema) {
        Objects.requireNonNull(dataSource, "dataSource");
        String validSchema = requireValidSchema(schema);
        List<MigrationScript> allScripts = scripts(validSchema);

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            boolean committed = false;
            try {
                conn.setAutoCommit(false);
                acquireMigrationLock(conn, validSchema);
                Set<Integer> applied = readAppliedVersions(conn, validSchema);
                try (Statement stmt = conn.createStatement()) {
                    for (MigrationScript script : allScripts) {
                        if (!applied.contains(script.version())) {
                            stmt.execute(script.sql());
                        }
                    }
                }
                conn.commit();
                committed = true;
            } finally {
                if (!committed) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {
                        // Best-effort rollback on failure
                    }
                }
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

    /**
     * Verifies that {@code schema} has been migrated (for example by Flyway or Liquibase) and is compatible
     * with this version of Kvittering.
     */
    public static void verify(DataSource dataSource, String schema) {
        Objects.requireNonNull(dataSource, "dataSource");
        String validSchema = requireValidSchema(schema);
        try (Connection conn = dataSource.getConnection()) {
            if (!schemaVersionTableExists(conn, validSchema)) {
                throw new KvitteringException(
                        "Kvittering schema '"
                                + validSchema
                                + "' is not initialized (missing "
                                + validSchema
                                + ".schema_version). Enable kvittering.auto-migrate=true or run the "
                                + "Flyway/Liquibase migrations first.");
            }
            int maxVersion = 0;
            int maxNeeds = 0;
            String sql = "SELECT version, needs FROM " + validSchema + ".schema_version";
            try (PreparedStatement ps = conn.prepareStatement(sql);
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    maxVersion = Math.max(maxVersion, rs.getInt("version"));
                    maxNeeds = Math.max(maxNeeds, rs.getInt("needs"));
                }
            }
            if (maxVersion < CURRENT_VERSION) {
                throw new KvitteringException(
                        "Kvittering schema '"
                                + validSchema
                                + "' is at version "
                                + maxVersion
                                + ", expected at least "
                                + CURRENT_VERSION
                                + ". Run pending Flyway/Liquibase migrations.");
            }
            if (maxNeeds > CURRENT_VERSION) {
                throw new KvitteringException(
                        "Kvittering schema '"
                                + validSchema
                                + "' requires library schema level "
                                + maxNeeds
                                + ", but this node only supports version "
                                + CURRENT_VERSION
                                + ".");
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to verify Kvittering schema '" + validSchema + "'", e);
        }
    }

    private static void acquireMigrationLock(Connection conn, String schema) throws SQLException {
        long lockKey = ADVISORY_LOCK_NAMESPACE ^ (schema.hashCode() & 0xFFFF_FFFFL);
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
            ps.setLong(1, lockKey);
            ps.execute();
        }
    }

    private static Set<Integer> readAppliedVersions(Connection conn, String schema) throws SQLException {
        if (!schemaVersionTableExists(conn, schema)) {
            return Set.of();
        }
        Set<Integer> versions = new HashSet<>();
        String sql = "SELECT version FROM " + schema + ".schema_version";
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                versions.add(rs.getInt("version"));
            }
        }
        return versions;
    }

    private static boolean schemaVersionTableExists(Connection conn, String schema) throws SQLException {
        String sql = """
                SELECT 1
                FROM information_schema.tables
                WHERE table_schema = ?
                  AND table_name = 'schema_version'
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String loadRawScript(String fileName) {
        String path = DB_RESOURCE_DIR + fileName;
        try (InputStream in = KvitteringSchema.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing migration script on classpath: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read migration script: " + path, e);
        }
    }

    private static String renderForSchema(String rawSql, String targetSchema) {
        if (DEFAULT_NAME.equals(targetSchema)) {
            return rawSql;
        }
        return rawSql.replace("kvittering.", targetSchema + ".")
                .replace("SCHEMA kvittering", "SCHEMA " + targetSchema)
                .replace("nspname = 'kvittering'", "nspname = '" + targetSchema + "'");
    }
}
