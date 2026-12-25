package dev.example.bansync;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.FieldType;
import dev.example.sync.store.SyncEntry;

/**
 * One ban, as compared between this server and the shared database.
 */
record BanRecord(
        String key,
        String type,
        String target,
        String uuid,
        String reason,
        String source,
        Long expiresAt
        ) {

    static final String PLAYER = "PLAYER";
    static final String IP = "IP";

    static final EntrySchema SCHEMA = EntrySchema.builder("shared_bans", "key")
            .field("type", FieldType.SHORT_TEXT)
            .field("target", FieldType.SHORT_TEXT)
            .field("uuid", FieldType.SHORT_TEXT)
            .field("reason", FieldType.LONG_TEXT)
            .field("source", FieldType.LONG_TEXT)
            .field("expiresAt", FieldType.EPOCH_MILLIS)
            .build();

    String signature() {
        return type
                + "|"
                + (type.equals(PLAYER) ? uuid : target)
                + "|"
                + reason
                + "|"
                + source
                + "|"
                + expiresAt;
    }

    boolean isExpired(long now) {
        return expiresAt != null && expiresAt <= now;
    }

    Map<String, Object> fields() {
        Map<String, Object> fields = new LinkedHashMap<>();

        fields.put("type", type);
        fields.put("target", target);
        fields.put("uuid", uuid);
        fields.put("reason", reason);
        fields.put("source", source);
        fields.put("expiresAt", expiresAt);

        return fields;
    }

    SyncEntry toEntry() {
        return new SyncEntry(key, fields());
    }

    /**
     * Rebuilds a record from a stored entry; missing text becomes empty.
     */
    static BanRecord fromEntry(SyncEntry entry) {
        return new BanRecord(
                entry.key(),
                entry.getString("type"),
                entry.getString("target"),
                nullToEmpty(entry.getString("uuid")),
                nullToEmpty(entry.getString("reason")),
                nullToEmpty(entry.getString("source")),
                entry.getLong("expiresAt")
        );
    }

    /**
     * Whether Paper accepts this as a profile name: 1 to 16 printable
     * characters without spaces.
     */
    static boolean isPlayerName(String name) {
        return name != null && name.matches("[!-~]{1,16}");
    }

    /**
     * The UUID in {@code text}, or {@code null} when it is not one. A shared
     * row with a bad UUID must be skipped, not allowed to fail the whole batch.
     */
    static UUID parseUuid(String text) {
        if (text == null) {
            return null;
        }

        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
