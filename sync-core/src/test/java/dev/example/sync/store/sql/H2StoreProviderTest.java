package dev.example.sync.store.sql;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.StoreRegistry;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncStore;

class H2StoreProviderTest {

    private static final EntrySchema SCHEMA
            = EntrySchema.builder("things", "id").build();

    private static StoreSettings settings(Path dir, String file) {
        return StoreSettings.fromFlat(Map.of(
                "database-type", "h2",
                "data-directory", dir.toString(),
                "h2.file", file
        ));
    }

    @Test
    void migratesLegacyDefaultWithoutOverwriting() throws Exception {
        Path dir = Files.createTempDirectory("h2-migration");
        Path legacy = dir.resolve("shared_bans.mv.db");
        Path target = dir.resolve("data/bansync.mv.db");
        StoreRegistry registry = StoreRegistry.withDefaults();
        StoreSettings config = settings(dir, "shared_bans").with("h2.auto-server", false);

        try (SyncStore store = registry.create(settings(dir, "original")
                .with("h2.auto-server", false), SCHEMA)) {
            store.initialize();
        }
        Files.move(dir.resolve("original.mv.db"), legacy);
        try (SyncStore store = registry.create(config, SCHEMA)) {
            assertTrue(Files.notExists(legacy));
            assertTrue(Files.exists(target));
            store.initialize();
        }

        Files.createFile(legacy);
        assertThrows(StoreException.class, () -> registry.create(config, SCHEMA));
        assertTrue(Files.size(target) > 0);
    }

    @Test
    void relativePathsResolveInsideTheDataDirectory() throws Exception {
        Path dir = Files.createTempDirectory("h2-provider");

        try (SyncStore store = StoreRegistry.withDefaults()
                .create(settings(dir, "sub/db"), SCHEMA)) {
            store.initialize();
        }

        assertTrue(Files.exists(dir.resolve("sub").resolve("db.mv.db")));
    }

    @Test
    void absolutePathsAreUsedAsIs() throws Exception {
        Path dir = Files.createTempDirectory("h2-provider");
        Path elsewhere = Files.createTempDirectory("h2-elsewhere");

        try (SyncStore store = StoreRegistry.withDefaults().create(
                settings(dir, elsewhere.resolve("abs").toString()),
                SCHEMA
        )) {
            store.initialize();
        }

        assertTrue(Files.exists(elsewhere.resolve("abs.mv.db")));
    }

    @Test
    void rejectsPathsThatCouldInjectConnectionSettings() throws Exception {
        Path dir = Files.createTempDirectory("h2-provider");

        assertThrows(
                StoreException.class,
                () -> StoreRegistry.withDefaults()
                        .create(settings(dir, "db;TRACE_LEVEL_FILE=3"), SCHEMA)
        );
    }
}
