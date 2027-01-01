package io.github.khopland.kvittering.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringException;
import io.github.khopland.kvittering.KvitteringSchema;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.StoredResponse;
import io.github.khopland.kvittering.test.TestDatabase;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import javax.xml.parsers.DocumentBuilderFactory;
import liquibase.Scope;
import liquibase.changelog.ChangeLogParameters;
import liquibase.command.CommandScope;
import liquibase.command.core.UpdateCommandStep;
import liquibase.command.core.helpers.DatabaseChangelogCommandStep;
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.api.migration.JavaMigration;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Verifies that the built-in migrator, Flyway, and Liquibase all create the exact same PostgreSQL schema
 * (for both the default {@code kvittering} schema and a custom schema) and work with {@code autoMigrate=false}.
 */
class KvitteringSchemaMigrationTest {

    @Test
    void builtInMigratorWorksOnDefaultAndCustomSchemaAndIsIdempotent() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            KvitteringSchema.migrate(db.dataSource());
            KvitteringSchema.migrate(db.dataSource()); // idempotent re-run
            assertSchemaContents(db.dataSource(), "kvittering");
            assertRoundTripWorks(db.dataSource(), "kvittering");
        }

        try (TestDatabase db = TestDatabase.empty()) {
            KvitteringSchema.migrate(db.dataSource(), "orders_idem");
            KvitteringSchema.migrate(db.dataSource(), "orders_idem");
            assertSchemaContents(db.dataSource(), "orders_idem");
            assertRoundTripWorks(db.dataSource(), "orders_idem");
        }
    }

    @Test
    void flywayMigratesDefaultSchemaViaClasspathLocation() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            Flyway.configure()
                    .dataSource(db.dataSource())
                    .locations(KvitteringSchema.FLYWAY_LOCATION)
                    .load()
                    .migrate();

            assertSchemaContents(db.dataSource(), "kvittering");
            assertRoundTripWorks(db.dataSource(), "kvittering");
        }
    }

    @Test
    void flywayMigratesCustomSchemaViaJavaMigrations() throws Exception {
        String customSchema = "payments_idem";
        try (TestDatabase db = TestDatabase.empty()) {
            JavaMigration[] migrations = KvitteringSchema.scripts(customSchema).stream()
                    .map(script -> new JavaMigration() {
                        @Override
                        public MigrationVersion getVersion() {
                            return MigrationVersion.fromVersion(String.valueOf(script.version()));
                        }

                        @Override
                        public String getDescription() {
                            return script.description();
                        }

                        @Override
                        public Integer getChecksum() {
                            return script.sql().hashCode();
                        }

                        @Override
                        public boolean canExecuteInTransaction() {
                            return true;
                        }

                        @Override
                        public void migrate(Context context) throws Exception {
                            try (Statement st = context.getConnection().createStatement()) {
                                st.execute(script.sql());
                            }
                        }
                    })
                    .toArray(JavaMigration[]::new);

            Flyway.configure()
                    .dataSource(db.dataSource())
                    .locations(new String[0])
                    .javaMigrations(migrations)
                    .load()
                    .migrate();

            assertSchemaContents(db.dataSource(), customSchema);
            assertRoundTripWorks(db.dataSource(), customSchema);
        }
    }

    @Test
    void liquibaseMigratesDefaultSchema() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            runLiquibase(db.dataSource(), null);
            assertSchemaContents(db.dataSource(), "kvittering");
            assertRoundTripWorks(db.dataSource(), "kvittering");
        }
    }

    @Test
    void liquibaseMigratesCustomSchemaViaParameter() throws Exception {
        String customSchema = "billing_idem";
        try (TestDatabase db = TestDatabase.empty()) {
            runLiquibase(db.dataSource(), customSchema);
            assertSchemaContents(db.dataSource(), customSchema);
            assertRoundTripWorks(db.dataSource(), customSchema);
        }
    }

    @Test
    void verifySchemaFailsFastWhenAutoMigrateDisabledOnEmptyDatabase() {
        try (TestDatabase db = TestDatabase.empty();
                Kvittering kv = Kvittering.builder(db.dataSource())
                        .autoMigrate(false)
                        .verifySchema(true)
                        .sweepInterval(Duration.ZERO)
                        .build()) {
            assertThatThrownBy(kv::start)
                    .isInstanceOf(KvitteringException.class)
                    .hasMessageContaining("is not initialized");
        }
    }

    @Test
    void everySqlScriptHasMatchingLiquibaseChangeset() throws Exception {
        for (String script : KvitteringSchema.scriptNames()) {
            String changelog = "/io/github/khopland/kvittering/db/liquibase/changes/" + script.replace(".sql", ".xml");
            try (InputStream in = KvitteringSchema.class.getResourceAsStream(changelog)) {
                assertThat(in).as("Liquibase changelog %s", changelog).isNotNull();
                var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
                NodeList changeSets = doc.getElementsByTagName("changeSet");
                assertThat(changeSets.getLength()).isEqualTo(1);
                String prefix = "kvittering-" + script.substring(1, script.indexOf("__")) + "-";
                assertThat(((Element) changeSets.item(0)).getAttribute("id")).startsWith(prefix);

                NodeList sqlFiles = doc.getElementsByTagName("sqlFile");
                assertThat(sqlFiles.getLength()).isEqualTo(1);
                Element sqlFile = (Element) sqlFiles.item(0);
                assertThat(sqlFile.getAttribute("path")).isEqualTo("../../" + script);
                assertThat(sqlFile.getAttribute("relativeToChangelogFile")).isEqualTo("true");
                assertThat(sqlFile.getAttribute("splitStatements")).isEqualTo("false");
            }
        }
    }

    private static void runLiquibase(DataSource dataSource, String customSchema) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(conn));
            ChangeLogParameters params = new ChangeLogParameters(database);
            if (customSchema != null) {
                params.set("kvittering.schema", customSchema);
            }
            Scope.child(
                    Scope.Attr.resourceAccessor,
                    new ClassLoaderResourceAccessor(KvitteringSchema.class.getClassLoader()),
                    () -> new CommandScope(UpdateCommandStep.COMMAND_NAME)
                            .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
                            .addArgumentValue(
                                    DatabaseChangelogCommandStep.CHANGELOG_FILE_ARG,
                                    KvitteringSchema.LIQUIBASE_CHANGELOG)
                            .addArgumentValue(DatabaseChangelogCommandStep.CHANGELOG_PARAMETERS, params)
                            .execute());
        }
    }

    private static void assertSchemaContents(DataSource dataSource, String schema) throws Exception {
        assertThat(queryStrings(
                        dataSource,
                        "SELECT table_name FROM information_schema.tables "
                                + "WHERE table_schema = '"
                                + schema
                                + "' AND table_type = 'BASE TABLE' ORDER BY table_name"))
                .containsExactly("record", "schema_version");

        assertThat(queryStrings(
                        dataSource,
                        "SELECT indexname FROM pg_indexes WHERE schemaname = '"
                                + schema
                                + "' ORDER BY indexname"))
                .contains("idx_kvittering_record_expires", "idx_kvittering_record_in_progress");

        assertThat(queryStrings(dataSource, "SELECT version::text FROM " + schema + ".schema_version ORDER BY version"))
                .containsExactly("1");
    }

    private static void assertRoundTripWorks(DataSource dataSource, String schema) {
        try (Kvittering kv = Kvittering.builder(dataSource)
                .schema(schema)
                .autoMigrate(false)
                .verifySchema(true)
                .sweepInterval(Duration.ZERO)
                .build()) {
            kv.start();
            IdempotencyKey key = IdempotencyKey.of("test:POST:/orders", "mig-1");
            RequestFingerprint fp = RequestFingerprint.ofPayload("hello");
            ClaimResult.Claimed claimed = (ClaimResult.Claimed) kv.claim(key, fp);
            kv.complete(key, claimed.fenceToken(), StoredResponse.okJson("{\"ok\":true}"), Duration.ofHours(1));
            assertThat(kv.claim(key, fp)).isInstanceOf(ClaimResult.Completed.class);
        }
    }

    private static List<String> queryStrings(DataSource ds, String sql) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }
}
