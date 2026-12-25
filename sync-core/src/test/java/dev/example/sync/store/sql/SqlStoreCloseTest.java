package dev.example.sync.store.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.StoreException;

class SqlStoreCloseTest {

    /** The server can stop while the worker thread is still connecting. */
    @Test
    void closingWhileConnectingDoesNotLeakTheConnection() {
        SqlStore[] store = new SqlStore[1];
        List<String> calls = new ArrayList<>();

        Connection connection = proxy(Connection.class, method -> {
            calls.add(method);
            return null;
        });
        Driver driver = proxy(Driver.class, method -> {
            store[0].close();
            return connection;
        });
        SqlDialect dialect = proxy(SqlDialect.class, method
                -> method.equals("driver") ? driver : "test");

        store[0] = new SqlStore(
                dialect,
                new SqlTable("t", EntrySchema.builder("t", "key").build()),
                "jdbc:test",
                new Properties()
        );

        assertThrows(StoreException.class, () -> store[0].ping());
        assertEquals("close", calls.getLast());
    }

    private interface Handler {
        Object call(String method);
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (self, method, args) -> handler.call(method.getName())
        ));
    }
}
