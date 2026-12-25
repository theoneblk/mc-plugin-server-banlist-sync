package dev.example.bansync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class BanReconcilerTest {

    private static final String UUID_A = "123e4567-e89b-12d3-a456-426614174000";
    private static final String UUID_B = "123e4567-e89b-12d3-a456-426614174001";

    private static final long NOW = 1_000_000L;

    private static BanRecord player(String uuid, String reason) {
        return player(uuid, reason, null);
    }

    private static BanRecord player(String uuid, String reason, Long expiry) {
        return new BanRecord(
                "PLAYER:" + uuid, "PLAYER", "ExamplePlayer", uuid,
                reason, "Moderator", expiry
        );
    }

    private static BanRecord ip(String address) {
        return new BanRecord(
                "IP:" + address, "IP", address, "", "spam", "console", null
        );
    }

    private static Map<String, BanRecord> bans(BanRecord... records) {
        Map<String, BanRecord> result = new HashMap<>();

        for (BanRecord record : records) {
            result.put(record.key(), record);
        }

        return result;
    }

    @Test
    void appliesSharedBansMissingOrDifferentLocally() {
        BanRecord a = player(UUID_A, "griefing");
        BanRecord b = ip("10.0.0.1");

        BanRecord older = player(UUID_A, "older reason");

        BanReconciler.Plan plan = BanReconciler.plan(
                bans(a, b),
                bans(older),
                bans(older),
                NOW
        );

        assertEquals(2, plan.toApply().size());
        assertEquals(Set.of(a, b), Set.copyOf(plan.toApply()));
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void removesLocalBansThatAreNoLongerShared() {
        BanReconciler.Plan plan = BanReconciler.plan(
                bans(),
                bans(player(UUID_A, "griefing")),
                bans(player(UUID_A, "griefing")),
                NOW
        );

        assertEquals(List.of(), plan.toApply());
        assertEquals(List.of("PLAYER:" + UUID_A), plan.toRemove());
    }

    @Test
    void doesNotRevertAnUnbanMadeDuringTheRoundTrip() {
        // The ban was present when the cycle started and is still shared. The
        // admin unbanned it while the database call was running.
        BanRecord a = player(UUID_A, "griefing");

        BanReconciler.Plan plan = BanReconciler.plan(
                bans(a),
                bans(a),
                bans(),
                NOW
        );

        assertEquals(List.of(), plan.toApply());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void doesNotUndoABanAddedDuringTheRoundTrip() {
        // The admin banned B while the database call was running. It is not
        // shared yet, so it must survive until the next cycle publishes it.
        BanRecord b = ip("10.0.0.1");

        BanReconciler.Plan plan = BanReconciler.plan(
                bans(),
                bans(),
                bans(b),
                NOW
        );

        assertEquals(List.of(), plan.toApply());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void doesNotOverwriteAReasonChangedDuringTheRoundTrip() {
        BanRecord shared = player(UUID_A, "shared reason");

        BanReconciler.Plan plan = BanReconciler.plan(
                bans(shared),
                bans(player(UUID_A, "old reason")),
                bans(player(UUID_A, "edited by admin")),
                NOW
        );

        assertEquals(List.of(), plan.toApply());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void localChangesPublishAdditionsRemovalsAndChanges() {
        BanRecord a = player(UUID_A, "griefing");
        BanRecord b = ip("10.0.0.1");

        List<BanReconciler.Change> changes = BanReconciler.localChanges(
                Map.of(
                        "PLAYER:" + UUID_A, a,
                        "IP:10.0.0.2", ip("10.0.0.2")
                ),
                bans(a, b),
                NOW
        );

        assertEquals(2, changes.size());
        assertEquals("IP:10.0.0.1", changes.get(0).key());
        assertEquals(b, changes.get(0).record());
        assertEquals("IP:10.0.0.2", changes.get(1).key());
        assertNull(changes.get(1).record());
    }

    @Test
    void localChangesIsEmptyWhenNothingChanged() {
        BanRecord a = player(UUID_A, "griefing");

        assertEquals(
                List.of(),
                BanReconciler.localChanges(
                        Map.of("PLAYER:" + UUID_A, a),
                        bans(a),
                        NOW
                )
        );
    }

    @Test
    void localChangesDetectsAChangedBan() {
        BanRecord before = player(UUID_A, "griefing");
        BanRecord after = player(UUID_A, "griefing and spam");

        List<BanReconciler.Change> changes = BanReconciler.localChanges(
                Map.of("PLAYER:" + UUID_A, before),
                bans(after),
                NOW
        );

        assertEquals(1, changes.size());
        assertEquals(after, changes.get(0).record());
    }

    @Test
    void anExpiredBanIsNotPublishedAsAnUnban() {
        BanRecord expired = player(UUID_A, "griefing", NOW);

        // Paper may or may not have dropped the entry yet.
        assertEquals(List.of(), BanReconciler.localChanges(
                bans(expired), bans(), NOW));
        assertEquals(List.of(), BanReconciler.localChanges(
                bans(expired), bans(expired), NOW));
    }

    @Test
    void liftingATemporaryBanEarlyIsPublished() {
        BanRecord running = player(UUID_A, "griefing", NOW + 1);

        assertEquals(
                List.of(new BanReconciler.Change("PLAYER:" + UUID_A, null)),
                BanReconciler.localChanges(bans(running), bans(), NOW)
        );
    }

    @Test
    void appliesAnExtensionWhenTheOldBanRanOutDuringTheRoundTrip() {
        BanRecord extended = player(UUID_A, "griefing", null);

        assertEquals(List.of(extended), BanReconciler.plan(
                bans(extended),
                bans(player(UUID_A, "griefing", NOW - 1)),
                bans(),
                NOW
        ).toApply());
    }
}
