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
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Verifies built-in migration, Flyway (including alongside an app's own V1__ and real Spring Boot boot order),
 * and Liquibase (including real Spring Boot boot order) on default and custom schemas.
 */
class KvitteringSchemaMigrationTest {

    @Test
    void builtInMigratorWorksOnDefaultAndCustomSchemaAndIsIdempotent() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            KvitteringSchema.migrate(db.dataSource());
            KvitteringSchema.migrate(db.dataSource());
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
    void flywayMigratesAlongsideAppV1WithoutVersionClash() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            Flyway.configure()
                    .dataSource(db.dataSource())
                    .locations("classpath:db/app-migration", KvitteringSchema.FLYWAY_LOCATION)
                    .load()
                    .migrate();

            assertSchemaContents(db.dataSource(), "kvittering");
            assertThat(queryStrings(
                            db.dataSource(),
                            "SELECT table_name FROM information_schema.tables "
                                    + "WHERE table_schema = 'public' AND table_name = 'app_items'"))
                    .containsExactly("app_items");
            assertRoundTripWorks(db.dataSource(), "kvittering");
        }
    }

    @Test
    void flywayMigratesCustomSchemaViaRepeatableJavaMigrations() throws Exception {
        String customSchema = "payments_idem";
        try (TestDatabase db = TestDatabase.empty()) {
            JavaMigration[] migrations = KvitteringSchema.scripts(customSchema).stream()
                    .map(script -> new JavaMigration() {
                        @Override
                        public MigrationVersion getVersion() {
                            return null; // repeatable: never clashes with app V1__
                        }

                        @Override
                        public String getDescription() {
                            return "kvittering_" + script.version() + "_" + customSchema;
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
                    .locations("classpath:db/app-migration")
                    .javaMigrations(migrations)
                    .load()
                    .migrate();

            assertSchemaContents(db.dataSource(), customSchema);
            assertRoundTripWorks(db.dataSource(), customSchema);
        }
    }

    @Test
    void springBootStartsCleanlyWithFlywayAndAutoMigrateFalse() throws Exception {
        // C8 regression: @DependsOnDatabaseInitialization guarantees Flyway runs before Kvittering.start()
        try (TestDatabase db = TestDatabase.empty()) {
            SpringApplication app = new SpringApplication(EmptyDbBootApp.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", db.dataSource()));
            try (ConfigurableApplicationContext ctx = app.run(
                    "--kvittering.auto-migrate=false",
                    "--kvittering.sweep-interval=0s",
                    "--spring.flyway.enabled=true",
                    "--spring.flyway.locations=classpath:db/app-migration," + KvitteringSchema.FLYWAY_LOCATION,
                    "--spring.liquibase.enabled=false")) {
                assertThat(ctx.getBean(Kvittering.class)).isNotNull();
                assertSchemaContents(db.dataSource(), "kvittering");
            }
        }
    }

    @Test
    void springBootStartsCleanlyWithLiquibaseAndCustomSchemaAndAutoMigrateFalse() throws Exception {
        // C8 regression: @DependsOnDatabaseInitialization guarantees Liquibase runs before Kvittering.start()
        try (TestDatabase db = TestDatabase.empty()) {
            SpringApplication app = new SpringApplication(EmptyDbBootApp.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", db.dataSource()));
            try (ConfigurableApplicationContext ctx = app.run(
                    "--kvittering.auto-migrate=false",
                    "--kvittering.schema=billing_idem",
                    "--kvittering.sweep-interval=0s",
                    "--spring.flyway.enabled=false",
                    "--spring.liquibase.enabled=true",
                    "--spring.liquibase.change-log=classpath:" + KvitteringSchema.LIQUIBASE_CHANGELOG,
                    "--spring.liquibase.parameters.kvittering.schema=billing_idem")) {
                assertThat(ctx.getBean(Kvittering.class)).isNotNull();
                assertSchemaContents(db.dataSource(), "billing_idem");
            }
        }
    }

    @Test
    void liquibaseMigratesDefaultAndCustomSchemaDirectly() throws Exception {
        try (TestDatabase db = TestDatabase.empty()) {
            runLiquibase(db.dataSource(), null);
            assertSchemaContents(db.dataSource(), "kvittering");
            assertRoundTripWorks(db.dataSource(), "kvittering");
        }
        try (TestDatabase db = TestDatabase.empty()) {
            runLiquibase(db.dataSource(), "custom_idem");
            assertSchemaContents(db.dataSource(), "custom_idem");
            assertRoundTripWorks(db.dataSource(), "custom_idem");
        }
    }

    @Test
    void verifySchemaFailsFastWhenAutoMigrateDisabledOnEmptyDatabase() {
        try (TestDatabase db = TestDatabase.empty();
                Kvittering kv = Kvittering.builder(db.dataSource())
                        .autoMigrate(false)
                        .sweepInterval(Duration.ZERO)
                        .build()) {
            assertThatThrownBy(kv::start)
                    .isInstanceOf(KvitteringException.class)
                    .hasMessageContaining("is not initialized");
        }
    }

    @Test
    void liquibaseChangelogHasExplicitLogicalFilePathAndReferencesSqlScript() throws Exception {
        String path = "/" + KvitteringSchema.LIQUIBASE_CHANGELOG;
        try (InputStream in = KvitteringSchema.class.getResourceAsStream(path)) {
            assertThat(in).isNotNull();
            var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
            Element root = doc.getDocumentElement();
            assertThat(root.getAttribute("logicalFilePath")).isEqualTo(KvitteringSchema.LIQUIBASE_CHANGELOG);
            NodeList sqlFiles = doc.getElementsByTagName("sqlFile");
            assertThat(sqlFiles.getLength()).isEqualTo(1);
            Element sqlFile = (Element) sqlFiles.item(0);
            assertThat(sqlFile.getAttribute("path")).isEqualTo("../R__kvittering_001_schema.sql");
            assertThat(sqlFile.getAttribute("relativeToChangelogFile")).isEqualTo("true");
            assertThat(sqlFile.getAttribute("splitStatements")).isEqualTo("false");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class EmptyDbBootApp {
        @Bean
        String marker() {
            return "ok";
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
