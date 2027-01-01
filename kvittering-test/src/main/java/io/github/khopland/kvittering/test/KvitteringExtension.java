package io.github.khopland.kvittering.test;

import io.github.khopland.kvittering.Kvittering;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * JUnit 6 extension that provisions an isolated embedded Postgres database, a {@link MutableClock},
 * and a started {@link Kvittering} instance for each test.
 */
public final class KvitteringExtension implements BeforeEachCallback, AfterEachCallback {

    private @Nullable TestDatabase database;
    private @Nullable MutableClock clock;
    private @Nullable Kvittering kvittering;

    @Override
    public void beforeEach(ExtensionContext context) {
        TestDatabase db = TestDatabase.create();
        MutableClock testClock = MutableClock.fixedUtc();
        Kvittering instance = Kvittering.builder(db.dataSource())
                .clock(testClock)
                .autoMigrate(false) // already migrated in template
                .sweepInterval(Duration.ZERO)
                .build();
        instance.start();
        this.database = db;
        this.clock = testClock;
        this.kvittering = instance;
    }

    @Override
    public void afterEach(ExtensionContext context) {
        Kvittering instance = this.kvittering;
        this.kvittering = null;
        if (instance != null) {
            instance.close();
        }
        TestDatabase db = this.database;
        this.database = null;
        if (db != null) {
            db.close();
        }
        this.clock = null;
    }

    public TestDatabase database() {
        TestDatabase db = this.database;
        if (db == null) {
            throw new IllegalStateException("KvitteringExtension has not been initialized");
        }
        return db;
    }

    public MutableClock clock() {
        MutableClock c = this.clock;
        if (c == null) {
            throw new IllegalStateException("KvitteringExtension has not been initialized");
        }
        return c;
    }

    public Kvittering kvittering() {
        Kvittering k = this.kvittering;
        if (k == null) {
            throw new IllegalStateException("KvitteringExtension has not been initialized");
        }
        return k;
    }

    public void advanceClock(Duration delta) {
        clock().advance(delta);
    }
}
