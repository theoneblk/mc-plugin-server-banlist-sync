package dev.example.sync.store.mongo;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;

import org.bson.Document;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.StoreProvider;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncStore;

/**
 * MongoDB provider. Reads {@code mongodb.uri, database, collection,
 * connect-timeout-ms, server-selection-timeout-ms} and any
 * {@code mongodb.properties.*} entries.
 */
public final class MongoStoreProvider implements StoreProvider {

    private static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    @Override
    public String type() {
        return "mongodb";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("mongo");
    }

    @Override
    public SyncStore create(StoreSettings settings, EntrySchema schema)
            throws StoreException {
        String uri = settings.getString("uri", "");

        if (uri.isEmpty() || uri.contains("CHANGE_ME")) {
            throw new StoreException("Set mongodb.uri in config.yml first.");
        }

        String collectionName = settings.getString(
                "collection",
                schema.defaultName()
        );

        try {
            EntrySchema.requireValidStoreName(collectionName);
        } catch (IllegalArgumentException exception) {
            throw new StoreException(
                    "mongodb.collection: " + exception.getMessage(),
                    exception
            );
        }

        int connectTimeout = Math.max(
                1000,
                settings.getInt("connect-timeout-ms", 5000)
        );

        int selectionTimeout = Math.max(
                1000,
                settings.getInt("server-selection-timeout-ms", 5000)
        );

        MongoClient client = null;

        try {
            String connectionString = withProperties(
                    uri,
                    settings.getStringMap("properties")
            );

            client = MongoClients.create(clientSettings(
                    connectionString,
                    connectTimeout,
                    selectionTimeout
            ));

            // A cycle reads back what it has just written. A secondary chosen
            // by the URI could still be behind, and the missing entry would be
            // taken for a removal.
            MongoCollection<Document> collection = client
                    .getDatabase(settings.getString("database", "minecraft"))
                    .getCollection(collectionName)
                    .withReadPreference(ReadPreference.primary());

            return new MongoSyncStore(client, collection, schema);
        } catch (RuntimeException exception) {
            if (client != null) {
                client.close();
            }

            throw new StoreException(
                    "mongodb: invalid configuration: "
                    + exception.getMessage(),
                    exception
            );
        }
    }

    static MongoClientSettings clientSettings(
            String uri,
            int connectTimeoutMs,
            int selectionTimeoutMs
    ) {
        ConnectionString connectionString = new ConnectionString(uri);

        return MongoClientSettings.builder()
                .applyConnectionString(connectionString)
                .applyToSocketSettings(builder -> {
                    builder.connectTimeout(
                            connectTimeoutMs,
                            TimeUnit.MILLISECONDS
                    );

                    // The driver waits forever by default, so a connection
                    // that died silently would stop syncing altogether.
                    if (connectionString.getSocketTimeout() == null
                            && connectionString.getTimeout() == null) {
                        builder.readTimeout(
                                DEFAULT_READ_TIMEOUT_MS,
                                TimeUnit.MILLISECONDS
                        );
                    }
                })
                .applyToClusterSettings(builder
                        -> builder.serverSelectionTimeout(
                                selectionTimeoutMs,
                                TimeUnit.MILLISECONDS
                        )
                )
                .build();
    }

    static String withProperties(
            String uri,
            Map<String, String> properties
    ) {
        if (properties.isEmpty()) {
            return uri;
        }

        String separator = uri.indexOf('?') < 0
                ? "?"
                : uri.endsWith("?") || uri.endsWith("&") ? "" : "&";

        return uri + separator + properties.entrySet().stream()
                .map(entry -> encode(entry.getKey())
                        + "=" + encode(entry.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
