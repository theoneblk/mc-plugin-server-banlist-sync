package dev.example.sync.store.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.FieldDef;
import dev.example.sync.store.FieldType;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.SyncEntry;
import dev.example.sync.store.SyncStore;

/**
 * {@link SyncStore} for any JDBC database, parameterised by a
 * {@link SqlDialect}.
 *
 * <p>
 * Holds a single connection that is validated before each operation and
 * transparently re-opened after a failure. This is sufficient because the
 * plugins issue all database work from one worker thread.
 */
public final class SqlStore implements SyncStore {

    private static final int VALIDATION_TIMEOUT_SECONDS = 2;

    private final SqlDialect dialect;
    private final SqlTable table;
    private final EntrySchema schema;
    private final String url;
    private final Properties properties;

    private volatile Connection connection;
    private volatile boolean closed;

    public SqlStore(
            SqlDialect dialect,
            SqlTable table,
            String url,
            Properties properties
    ) {
        this.dialect = dialect;
        this.table = table;
        this.schema = table.schema();
        this.url = url;
        this.properties = properties;
    }

    @Override
    public String type() {
        return dialect.name();
    }

    @Override
    public void initialize() throws StoreException {
        int attempts = dialect.schemaCreationRetryCount() + 1;

        for (int attempt = 0; attempt < attempts; attempt++) {
            Connection conn = null;

            try {
                conn = connection();

                String lock = dialect.schemaLockStatement(table);

                if (lock != null) {
                    conn.setAutoCommit(false);
                }

                try (Statement statement = conn.createStatement()) {
                    if (lock != null) {
                        statement.execute(lock);
                    }

                    for (String sql : dialect.createSchemaStatements(table)) {
                        statement.execute(sql);
                    }
                }

                if (lock != null) {
                    conn.commit();
                    conn.setAutoCommit(true);
                }

                return;
            } catch (SQLException exception) {
                rollbackQuietly(conn);

                if (attempt + 1 < attempts
                        && dialect.isConcurrentSchemaCreationException(
                                exception
                        )) {
                    continue;
                }

                throw failure("initialize schema", exception);
            }
        }
    }

    @Override
    public void ping() throws StoreException {
        try {
            Connection conn = connection();

            try (Statement statement = conn.createStatement(); ResultSet rs
                    = statement.executeQuery("SELECT 1")) {
                rs.next();
            }
        } catch (SQLException exception) {
            throw failure("ping", exception);
        }
    }

    @Override
    public List<SyncEntry> fetchActive(int batchSize) throws StoreException {
        List<String> fieldColumns = table.fieldColumns();

        List<String> selected = new ArrayList<>();
        selected.add(table.keyColumn());
        selected.addAll(fieldColumns);

        String sql = "SELECT "
                + selected.stream()
                        .map(dialect::quote)
                        .collect(Collectors.joining(", "))
                + " FROM " + dialect.quote(table.name())
                + " WHERE " + dialect.quote(SqlTable.ACTIVE) + " = ?";

        try {
            Connection conn = connection();

            try (PreparedStatement statement = conn.prepareStatement(sql)) {
                statement.setBoolean(1, true);
                statement.setFetchSize(Math.max(1, batchSize));

                List<SyncEntry> result = new ArrayList<>();

                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getString(1);

                        if (key == null) {
                            continue;
                        }

                        Map<String, Object> fields = new LinkedHashMap<>();
                        int index = 2;

                        for (FieldDef field : schema.fields()) {
                            fields.put(field.name(), read(rs, index++, field));
                        }

                        result.add(new SyncEntry(key, fields));
                    }
                }

                return result;
            }
        } catch (SQLException exception) {
            throw failure("read active entries", exception);
        }
    }

    @Override
    public void publish(
            String key,
            Map<String, Object> fields,
            boolean active,
            String changedBy,
            String changeSource
    ) throws StoreException {
        List<FieldDef> defs = new ArrayList<>();
        List<String> columns = new ArrayList<>();

        for (String name : fields.keySet()) {
            FieldDef def = schema.requireField(name);

            defs.add(def);
            columns.add(SqlTable.column(name));
        }

        String sql = dialect.upsertStatement(table, columns);

        try {
            Connection conn = connection();

            try (PreparedStatement statement = conn.prepareStatement(sql)) {
                int index = 1;

                statement.setString(index++, key);

                for (FieldDef def : defs) {
                    bind(statement, index++, def, fields.get(def.name()));
                }

                bindBookkeeping(
                        statement,
                        index,
                        active,
                        changedBy,
                        changeSource
                );

                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            throw failure("publish " + key, exception);
        }
    }

    @Override
    public void seedIfAbsent(
            Collection<SyncEntry> entries,
            int batchSize,
            String changedBy,
            String changeSource
    ) throws StoreException {
        if (entries.isEmpty()) {
            return;
        }

        // Rows stay locked until the commit. Servers that start together seed
        // many of the same keys, so a common order avoids a deadlock.
        List<SyncEntry> ordered = new ArrayList<>(entries);
        ordered.sort(Comparator.comparing(SyncEntry::key));

        String sql = dialect.insertIfAbsentStatement(table);
        int flushAt = Math.max(1, batchSize);

        Connection conn = null;

        try {
            conn = connection();
            conn.setAutoCommit(false);

            try (PreparedStatement statement = conn.prepareStatement(sql)) {
                int pending = 0;

                for (SyncEntry entry : ordered) {
                    int index = 1;

                    statement.setString(index++, entry.key());

                    for (FieldDef def : schema.fields()) {
                        bind(
                                statement,
                                index++,
                                def,
                                entry.fields().get(def.name())
                        );
                    }

                    bindBookkeeping(
                            statement,
                            index,
                            true,
                            changedBy,
                            changeSource
                    );

                    statement.addBatch();

                    if (++pending >= flushAt) {
                        statement.executeBatch();
                        pending = 0;
                    }
                }

                if (pending > 0) {
                    statement.executeBatch();
                }
            }

            conn.commit();
            conn.setAutoCommit(true);
        } catch (SQLException exception) {
            rollbackQuietly(conn);

            throw failure("seed entries", exception);
        }
    }

    @Override
    public void deactivateExpired(
            String timeField,
            long cutoffMillis,
            String changedBy,
            String changeSource
    ) throws StoreException {
        FieldDef field = schema.requireField(timeField);
        String revision = dialect.quote(SqlTable.REVISION);
        String active = dialect.quote(SqlTable.ACTIVE);

        String sql = "UPDATE " + dialect.quote(table.name())
                + " SET " + active + " = ?, "
                + dialect.quote(SqlTable.CHANGED_BY) + " = ?, "
                + dialect.quote(SqlTable.CHANGE_SOURCE) + " = ?, "
                + dialect.quote(SqlTable.UPDATED_AT) + " = ?, "
                + revision + " = " + revision + " + 1"
                + " WHERE " + active + " = ? AND "
                + dialect.quote(SqlTable.column(field.name())) + " < ?";

        try {
            Connection conn = connection();

            try (PreparedStatement statement = conn.prepareStatement(sql)) {
                bindBookkeeping(statement, 1, false, changedBy, changeSource);
                statement.setBoolean(5, true);
                statement.setLong(6, cutoffMillis);
                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            throw failure("deactivate expired entries", exception);
        }
    }

    @Override
    public void close() {
        closed = true;

        Connection conn = connection;
        connection = null;

        closeQuietly(conn);
    }

    private Connection connection() throws SQLException {
        Connection existing = connection;

        if (existing != null) {
            try {
                if (!existing.isClosed()
                        && existing.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                    return existing;
                }
            } catch (SQLException ignored) {
                // Fall through and reconnect.
            }

            closeQuietly(existing);
            connection = null;
        }

        if (closed) {
            throw new SQLException("Store is closed");
        }

        Connection fresh = dialect.driver().connect(url, properties);

        if (fresh == null) {
            throw new SQLException(
                    "JDBC driver for " + dialect.name()
                    + " rejected URL " + url
            );
        }

        fresh.setAutoCommit(true);
        connection = fresh;

        // close() may have run on another thread while this one was connecting,
        // and found no connection to close.
        if (closed) {
            connection = null;
            closeQuietly(fresh);
            throw new SQLException("Store is closed");
        }

        return fresh;
    }

    private StoreException failure(String action, SQLException exception) {
        // The connection may be broken; force a fresh one next time.
        Connection broken = connection;
        connection = null;
        closeQuietly(broken);

        return new StoreException(
                dialect.name() + ": failed to " + action + ": "
                + exception.getMessage(),
                exception
        );
    }

    private static void bind(
            PreparedStatement statement,
            int index,
            FieldDef def,
            Object value
    ) throws SQLException {
        if (def.type() == FieldType.EPOCH_MILLIS) {
            if (value == null) {
                statement.setNull(index, Types.BIGINT);
            } else {
                statement.setLong(index, ((Number) value).longValue());
            }
        } else if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value.toString());
        }
    }

    private static void bindBookkeeping(
            PreparedStatement statement,
            int index,
            boolean active,
            String changedBy,
            String changeSource
    ) throws SQLException {
        statement.setBoolean(index++, active);
        statement.setString(index++, changedBy);
        statement.setString(index++, changeSource);
        statement.setLong(index, System.currentTimeMillis());
    }

    private static Object read(ResultSet rs, int index, FieldDef def)
            throws SQLException {
        if (def.type() == FieldType.EPOCH_MILLIS) {
            long value = rs.getLong(index);

            return rs.wasNull() ? null : Long.valueOf(value);
        }

        return rs.getString(index);
    }

    private static void rollbackQuietly(Connection conn) {
        if (conn == null) {
            return;
        }

        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // Connection is discarded by failure().
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn == null) {
            return;
        }

        try {
            conn.close();
        } catch (SQLException ignored) {
            // Nothing useful to do.
        }
    }
}
