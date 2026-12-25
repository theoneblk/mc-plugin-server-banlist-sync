package dev.example.sync.store.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncStore;

/**
 * Validates network SQL settings without opening a connection: stores connect
 * lazily, so creating one needs no running database.
 */
class SqlStoreProviderTest {

    private static final EntrySchema SCHEMA
            = EntrySchema.builder("shared_whitelist", "uuid").build();

    private static SqlStoreProvider provider() {
        return new SqlStoreProvider(new MariaDbDialect(), Set.of("mysql"));
    }

    private static StoreSettings settings(Map<String, Object> raw) {
        Map<String, Object> values = new HashMap<>(Map.of(
                "mariadb.host", "db.example",
                "mariadb.port", 3306,
                "mariadb.database", "minecraft",
                "mariadb.username", "whitelistsync_user",
                "mariadb.password", "secret",
                "mariadb.table", "shared_whitelist"
        ));

        values.putAll(raw);

        return StoreSettings.fromFlat(values).section("mariadb");
    }

    @Test
    void createsStoreWithoutConnecting() throws Exception {
        try (SyncStore store = provider().create(settings(Map.of()), SCHEMA)) {
            assertEquals("mariadb", store.type());
        }
    }

    @Test
    void rejectsMissingUsername() {
        StoreSettings missing = settings(Map.of("mariadb.username", ""));

        assertThrows(StoreException.class,
                () -> provider().create(missing, SCHEMA));
    }

    @Test
    void rejectsPlaceholderPassword() {
        StoreSettings placeholder = settings(
                Map.of("mariadb.password", "CHANGE_ME")
        );

        assertThrows(StoreException.class,
                () -> provider().create(placeholder, SCHEMA));
    }

    @Test
    void rejectsEmptyHost() {
        StoreSettings noHost = settings(Map.of("mariadb.host", ""));

        assertThrows(StoreException.class,
                () -> provider().create(noHost, SCHEMA));
    }

    @Test
    void rejectsEmptyDatabase() {
        StoreSettings noDatabase = settings(Map.of("mariadb.database", ""));

        assertThrows(StoreException.class,
                () -> provider().create(noDatabase, SCHEMA));
    }

    @Test
    void rejectsPortOutOfRange() {
        StoreSettings zero = settings(Map.of("mariadb.port", 0));
        StoreSettings tooHigh = settings(Map.of("mariadb.port", 65536));

        assertThrows(StoreException.class,
                () -> provider().create(zero, SCHEMA));
        assertThrows(StoreException.class,
                () -> provider().create(tooHigh, SCHEMA));
    }

    @Test
    void rejectsInvalidTableName() {
        StoreSettings hyphenated = settings(
                Map.of("mariadb.table", "shared-whitelist")
        );

        assertThrows(StoreException.class,
                () -> provider().create(hyphenated, SCHEMA));
    }
}
