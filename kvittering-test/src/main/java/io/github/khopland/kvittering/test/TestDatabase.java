package io.github.khopland.kvittering.test;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.khopland.kvittering.KvitteringSchema;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated Postgres database for a test, cloned via {@code TEMPLATE ... STRATEGY FILE_COPY} from an
 * embedded Postgres instance shared across the test JVM.
 */
public final class TestDatabase implements AutoCloseable {

    private static final AtomicInteger COUNT = new AtomicInteger();
    private static final String TEMPLATE = "kvittering_template";

    private static final class Server {
        static final EmbeddedPostgres POSTGRES = start();

        private static EmbeddedPostgres start() {
            try {
                EmbeddedPostgres postgres = EmbeddedPostgres.builder()
                        .setServerConfig("max_connections", "300")
                        .setServerConfig("fsync", "off")
                        .setServerConfig("full_page_writes", "off")
                        .start();
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        postgres.close();
                    } catch (IOException ignored) {
                        // JVM shutting down
                    }
                }, "kvittering-test-postgres"));
                execute(postgres, "CREATE DATABASE " + TEMPLATE);
                try (HikariDataSource pool = pool(postgres, TEMPLATE, 1)) {
                    KvitteringSchema.migrate(pool, KvitteringSchema.DEFAULT_NAME);
                }
                return postgres;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to start embedded Postgres", e);
            }
        }
    }

    private final String name;
    private final HikariDataSource dataSource;
    private final List<HikariDataSource> pools = new CopyOnWriteArrayList<>();

    private TestDatabase(String name) {
        this.name = name;
        this.dataSource = newPool(20);
    }

    public static TestDatabase create() {
        return create("TEMPLATE " + TEMPLATE + " STRATEGY FILE_COPY");
    }

    public static TestDatabase empty() {
        return create("");
    }

    private static TestDatabase create(String clause) {
        String name = "kvittering_" + COUNT.incrementAndGet();
        execute(Server.POSTGRES, "CREATE DATABASE " + name + " " + clause);
        return new TestDatabase(name);
    }

    public HikariDataSource dataSource() {
        return dataSource;
    }

    public String jdbcUrl() {
        return url(Server.POSTGRES, name);
    }

    /** Creates an additional connection pool pointing at the same database (e.g. to simulate a second node). */
    public HikariDataSource newPool(int size) {
        HikariDataSource pool = pool(Server.POSTGRES, name, size);
        pools.add(pool);
        return pool;
    }

    private static HikariDataSource pool(EmbeddedPostgres postgres, String database, int size) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(postgres, database));
        config.setUsername("postgres");
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(5_000);
        config.setPoolName(database);
        return new HikariDataSource(config);
    }

    private static String url(EmbeddedPostgres postgres, String database) {
        return "jdbc:postgresql://localhost:" + postgres.getPort() + "/" + database;
    }

    private static void execute(EmbeddedPostgres postgres, String sql) {
        try (Connection conn = DriverManager.getConnection(url(postgres, "postgres"), "postgres", "");
                Statement statement = conn.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to run " + sql, e);
        }
    }

    @Override
    public void close() {
        pools.forEach(HikariDataSource::close);
        execute(Server.POSTGRES, "DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
    }
}
