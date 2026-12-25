package dev.example.bansync;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides which bans to publish and which to apply locally. Kept free of
 * Bukkit types so it can be unit tested.
 */
final class BanReconciler {

    /**
     * A local change to publish. A {@code null} record is a removal, published
     * as a tombstone.
     */
    record Change(String key, BanRecord record) {
    }

    /**
     * Ban records to add or update locally ({@code toApply}) and ban keys to
     * remove locally ({@code toRemove}).
     */
    record Plan(List<BanRecord> toApply, List<String> toRemove) {
    }

    private BanReconciler() {
    }

    /**
     * A ban that ran out is not a change: Paper drops it by itself, and
     * publishing that as an unban would also lift a ban that another server
     * has extended in the meantime, or whose clock is behind.
     *
     * @param baseline the shared bans applied by the last completed cycle
     * @param snapshot local bans when the cycle started
     * @param now current epoch millis, read after the snapshot was taken
     * @return the local changes since the baseline, in key order
     */
    static List<Change> localChanges(
            Map<String, BanRecord> baseline,
            Map<String, BanRecord> snapshot,
            long now
    ) {
        Set<String> keys = new TreeSet<>(baseline.keySet());
        keys.addAll(snapshot.keySet());

        List<Change> changes = new ArrayList<>();

        for (String key : keys) {
            if (differs(key, baseline, snapshot, now)) {
                changes.add(new Change(key, unexpired(snapshot, key, now)));
            }
        }

        return changes;
    }

    /**
     * @param shared the active shared bans fetched this cycle
     * @param localAtStart local bans when the cycle started, which the publish
     * step worked from
     * @param localNow local bans now, on the main thread, after the database
     * round trip
     * @param now current epoch millis, read after {@code localNow} was taken
     * @return the changes to apply. A ban that was added, removed or changed
     * here during the round trip is left alone; the next cycle publishes it.
     */
    static Plan plan(
            Map<String, BanRecord> shared,
            Map<String, BanRecord> localAtStart,
            Map<String, BanRecord> localNow,
            long now
    ) {
        List<BanRecord> toApply = new ArrayList<>();
        List<String> toRemove = new ArrayList<>();

        for (String key : shared.keySet()) {
            BanRecord sharedRecord = unexpired(shared, key, now);

            if (sharedRecord != null
                    && !differs(key, localAtStart, localNow, now)
                    && differs(key, shared, localNow, now)) {
                toApply.add(sharedRecord);
            }
        }

        for (String key : localNow.keySet()) {
            if (!shared.containsKey(key)
                    && !differs(key, localAtStart, localNow, now)) {
                toRemove.add(key);
            }
        }

        return new Plan(toApply, toRemove);
    }

    private static boolean differs(
            String key,
            Map<String, BanRecord> left,
            Map<String, BanRecord> right,
            long now
    ) {
        return !Objects.equals(
                signatureOf(unexpired(left, key, now)),
                signatureOf(unexpired(right, key, now))
        );
    }

    /**
     * @return the ban, or {@code null} if there is none or it has run out
     */
    private static BanRecord unexpired(
            Map<String, BanRecord> bans,
            String key,
            long now
    ) {
        BanRecord record = bans.get(key);

        return record == null || record.isExpired(now) ? null : record;
    }

    private static String signatureOf(BanRecord record) {
        return record == null ? null : record.signature();
    }
}
