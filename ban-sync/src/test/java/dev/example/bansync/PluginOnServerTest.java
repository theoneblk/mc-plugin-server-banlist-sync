package dev.example.bansync;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.destroystokyo.paper.profile.PlayerProfile;

import io.papermc.paper.ban.BanListType;

import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.ban.IpBanList;
import org.bukkit.ban.ProfileBanList;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.command.MessageTarget;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import dev.example.sync.store.StoreRegistry;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncEntry;
import dev.example.sync.store.SyncStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Runs the whole plugin against a real H2 database on a simulated server.
 * {@link #other} plays the part of another server sharing that database.
 */
class PluginOnServerTest {

    private static final UUID ALICE = new UUID(0L, 1L);
    private static final UUID BOB = new UUID(0L, 2L);
    private static final UUID MARKER = new UUID(0L, 3L);

    @TempDir
    Path directory;

    private ServerMock server;
    private BanSyncPlugin plugin;
    private SyncStore other;
    private String file;

    @BeforeEach
    void start() throws Exception {
        server = MockBukkit.mock(new ServerWithBanLists());
        file = directory.resolve("shared").toString();
        other = StoreRegistry.withDefaults().create(
                StoreSettings.fromFlat(Map.of(
                        "database-type", "h2",
                        "h2.file", file,
                        "h2.table", "shared_bans"
                )),
                BanRecord.SCHEMA
        );
        other.initialize();
    }

    @AfterEach
    void stop() {
        MockBukkit.unmock();
        other.close();
    }

    @Test
    void startupMergesLocalAndSharedEntries() throws Exception {
        add(ALICE);
        publishFromOther(BOB, true);

        load();

        await("both sides to have both entries", () -> has(BOB)
                && shared(ALICE));
        assertTrue(has(ALICE));
    }

    @Test
    void removalOnAnotherServerIsAppliedHere() throws Exception {
        loadWithAliceShared();

        publishFromOther(ALICE, false);

        await("the removal to arrive", () -> !has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void droppedTableIsRefilledInsteadOfClearingThisServer() throws Exception {
        loadWithAliceShared();

        sql("DROP TABLE \"shared_bans\"");

        await("the shared entry to be restored", () -> shared(ALICE));
        syncOnce();
        assertTrue(has(ALICE));
    }

    /** No query fails here, so nothing but the missing row shows the loss. */
    @Test
    void emptiedTableIsRefilledInsteadOfClearingThisServer() throws Exception {
        loadWithAliceShared();

        sql("DELETE FROM \"shared_bans\"");

        await("the shared entry to be restored", () -> shared(ALICE));
        syncOnce();
        assertTrue(has(ALICE));
    }

    @Test
    void removalMadeHereIsPublishedToAnEmptiedTable() throws Exception {
        loadWithAliceShared();

        remove(ALICE);
        sql("DELETE FROM \"shared_bans\"");
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void reloadKeepsLocalEntriesWhenTheDatabaseIsNew() throws Exception {
        loadWithAliceShared();
        reload(server.getConsoleSender());
        // No cycle starts until the next tick, so the first one sees this.
        sql("DELETE FROM \"shared_bans\"");

        await("the entry to be seeded", () -> shared(ALICE));
        assertTrue(has(ALICE));
    }

    @Test
    void unusableDatabaseLeavesLocalEntriesAlone() throws Exception {
        add(ALICE);
        load("no-such-database");

        server.getScheduler().performTicks(200);
        assertTrue(has(ALICE));
        assertFalse(shared(ALICE));

        plugin.getConfig().set("database-type", "h2");
        plugin.saveConfig();
        reload(server.getConsoleSender());
        await("syncing to recover", () -> shared(ALICE));
    }

    @Test
    void changesMadeJustBeforeShutdownArePublished() throws Exception {
        loadWithAliceShared();

        remove(ALICE);
        add(BOB);
        server.getPluginManager().disablePlugin(plugin);

        assertFalse(shared(ALICE));
        assertTrue(shared(BOB));
    }

    /**
     * The ban runs out here, but another server has made it permanent. Its
     * disappearance must not be published as an unban.
     */
    @Test
    void banExtendedElsewhereSurvivesItsOldExpiryHere() throws Exception {
        load();
        syncOnce();
        // Must arrive before it runs out: an expired ban is never applied.
        long expiry = System.currentTimeMillis() + 5_000L;
        publishBan(ALICE, expiry);
        await("the temporary ban to arrive", () -> has(ALICE));
        syncOnce();

        // No cycle runs while the scheduler is not ticked.
        Thread.sleep(Math.max(0L, expiry - System.currentTimeMillis()) + 50L);
        remove(ALICE); // what Paper does with an expired entry
        publishBan(ALICE, null);
        syncOnce();

        assertTrue(shared(ALICE));
        assertTrue(has(ALICE));
    }

    /** Another server's clock may be behind, so the ban may still run there. */
    @Test
    void expiredBanIsLiftedHereButNotUnbannedForOthers() throws Exception {
        load();
        syncOnce();
        publishBan(ALICE, System.currentTimeMillis() - 1_000L);
        syncOnce();

        assertFalse(has(ALICE));
        assertTrue(shared(ALICE));
    }

    @Test
    void longExpiredBanIsRetiredFromTheDatabase() throws Exception {
        publishBan(ALICE, System.currentTimeMillis() - 172_800_000L);
        load();
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    /**
     * Bukkit reads a file with a syntax error as the defaults, and saving a
     * generated server ID would then write those over the file.
     */
    @Test
    void reloadWithAnInvalidConfigChangesNothing() throws Exception {
        loadWithAliceShared();
        reload(server.getConsoleSender()); // leaves no cycle running
        String broken = breakConfig();
        PlayerMock admin = server.addPlayer();
        admin.setOp(true);

        // Made before the reload: published only if the baseline is kept.
        remove(ALICE);
        String reply = reload(admin);

        assertTrue(reply.contains("not valid YAML, see line"), reply);
        assertFalse(reply.contains("top-secret"), reply);
        assertEquals(broken, Files.readString(configFile()));

        syncOnce(); // still the same database
        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void startupWithAnInvalidConfigDisablesThePlugin() throws Exception {
        load();
        server.getPluginManager().disablePlugin(plugin);
        String broken = breakConfig();

        server.getPluginManager().enablePlugin(plugin);

        assertFalse(plugin.isEnabled());
        assertEquals(broken, Files.readString(configFile()));
        assertFalse(Files.exists(
                plugin.getDataFolder().toPath().resolve("data/bansync.mv.db")));
    }

    @Test
    void playerOnlineHereIsKickedUnlessTurnedOff() throws Exception {
        load();
        syncOnce();
        PlayerMock first = server.addPlayer();
        PlayerMock bystander = server.addPlayer();
        publishBan(first.getUniqueId(), null);
        await("the player to be kicked", () -> !first.isOnline());
        assertTrue(bystander.isOnline());

        plugin.getConfig().set("kick-banned-players", false);
        plugin.saveConfig();
        reload(server.getConsoleSender());
        PlayerMock second = server.addPlayer();
        publishBan(second.getUniqueId(), null);

        await("the ban to arrive", () -> has(second.getUniqueId()));
        syncOnce();
        assertTrue(second.isOnline());
    }

    @Test
    void failedConnectionIsRetriedWithoutAReloadAndLoggedOnce()
            throws Exception {
        Path obstacle = directory.resolve("obstacle");
        Files.createFile(obstacle);
        file = obstacle.resolve("shared").toString();
        add(ALICE);
        load();

        List<LogRecord> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(LogRecord entry) {
                if (entry.getLevel().intValue() >= Level.WARNING.intValue()) {
                    logged.add(entry);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        for (int i = 0; i < 20; i++) {
            server.getScheduler().performTicks(100);
            Thread.sleep(5);
        }

        assertEquals(List.of(), logged); // the reload has already logged it

        Files.delete(obstacle);
        await("the retry to create the database", () -> Files.exists(
                obstacle.resolve("shared.mv.db")));
        assertTrue(has(ALICE));
    }

    /** The cycle publishes a removal but cannot read the table back. */
    @Test
    void changeIsPublishedOnceWhenTheRestOfTheCycleFails() throws Exception {
        loadWithAliceShared();
        sql("ALTER TABLE \"shared_bans\" ALTER COLUMN \"reason\" RENAME TO \"x\"");

        remove(ALICE);
        await("the removal to be published", () -> !activeRow(ALICE));

        sql("ALTER TABLE \"shared_bans\" ALTER COLUMN \"x\" RENAME TO \"reason\"");
        publishFromOther(ALICE, true); // newer than the removal made here
        syncOnce();

        assertTrue(shared(ALICE));
        assertTrue(has(ALICE));
    }

    /** For example while the database was down when the server started. */
    @Test
    void changesMadeBeforeTheFirstSyncArePublished() throws Exception {
        publishFromOther(ALICE, true);
        publishFromOther(BOB, false);
        add(ALICE);
        load();

        remove(ALICE);
        add(BOB);
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
        assertTrue(has(BOB));
        assertTrue(shared(BOB));
    }

    @Test
    void changesMadeJustBeforeAReloadArePublished() throws Exception {
        loadWithAliceShared();

        reload(server.getConsoleSender());
        // No cycle runs now, so only the second reload can publish this.
        remove(ALICE);
        reload(server.getConsoleSender());
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void changesLostAtShutdownAreNamedInTheLog() throws Exception {
        add(ALICE);
        load("no-such-database");
        List<String> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(LogRecord entry) {
                logged.add(entry.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        remove(ALICE);
        server.getPluginManager().disablePlugin(plugin);

        assertTrue(logged.stream().anyMatch(m -> m.contains(key(ALICE))),
                logged.toString());
    }

    @Test
    void turningATypeOffAndOnDoesNotLiftItsBans() throws Exception {
        loadWithAliceShared();
        reloadWith("sync-player-bans", false);
        other.publish("IP:10.0.0.9", Map.of("type", BanRecord.IP,
                "target", "10.0.0.9"), true, "other", "test");
        await("the IP ban to arrive",
                () -> Bukkit.getBanList(BanListType.IP).isBanned("10.0.0.9"));
        assertTrue(shared(ALICE));

        remove(ALICE);
        reloadWith("sync-player-bans", true);
        syncOnce();

        assertTrue(shared(ALICE));
        assertTrue(has(ALICE));
    }

    @Test
    void unusableRowIsReportedOnce() throws Exception {
        load();
        List<String> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().setFilter(entry -> {
            logged.add(entry.getMessage());
            return true;
        });
        other.publish("IP:10.0.0.9", Map.of("type", BanRecord.IP,
                "target", "10.0.0.8"), true, "other", "test");
        syncOnce();
        syncOnce();

        assertEquals(1, logged.stream()
                .filter(m -> m.contains("IP:10.0.0.9")).count(),
                logged.toString());
        assertFalse(Bukkit.getBanList(BanListType.IP).isBanned("10.0.0.8"));
    }

    private Path configFile() {
        return plugin.getDataFolder().toPath().resolve("config.yml");
    }

    /** Leaves a quote unclosed on a line that holds a password. */
    private String breakConfig() throws Exception {
        String broken = "server-id: \"\"\nmariadb:\n"
                + "  password: \"top-secret\n  table: x\n";
        Files.writeString(configFile(), broken);

        return broken;
    }

    private void loadWithAliceShared() throws Exception {
        add(ALICE);
        load();
        await("the local entry to be shared", () -> shared(ALICE));
        syncOnce();
    }

    private void load() {
        load("h2");
    }

    private void load(String type) {
        plugin = MockBukkit.load(BanSyncPlugin.class);
        // Nothing has synced yet: the first cycle waits for the scheduler.
        plugin.getConfig().set("database-type", type);
        plugin.getConfig().set("h2.file", file);
        plugin.saveConfig();
        server.dispatchCommand(server.getConsoleSender(), "bansync reload");
    }

    /** Waits until a change published by the other server has arrived. */
    private void syncOnce() throws Exception {
        publishFromOther(MARKER, true);
        await("the marker to arrive", () -> has(MARKER));
        publishFromOther(MARKER, false);
        await("the marker to go", () -> !has(MARKER));
    }

    /**
     * Reloads and returns the reply. A reload is refused while a cycle is
     * running, so it is repeated until that cycle has finished.
     */
    private <T extends CommandSender & MessageTarget> String reload(T sender)
            throws Exception {
        String[] reply = new String[1];

        await("the reload to be accepted", () -> {
            while (sender.nextMessage() != null) {
                // drop replies to earlier commands
            }

            server.dispatchCommand(sender, "bansync reload");
            reply[0] = sender.nextMessage();
            return !reply[0].contains("wait for the current sync");
        });
        return reply[0];
    }

    private void await(String what, Callable<Boolean> condition)
            throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;

        while (!condition.call()) {
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for " + what);
            }

            server.getScheduler().performTicks(20);
            Thread.sleep(5);
        }
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + file + ";AUTO_SERVER=TRUE;WRITE_DELAY=0",
                "sa", ""); Statement s = connection.createStatement()) {
            s.execute(statement);
        }
    }

    private boolean activeRow(UUID id) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + file + ";AUTO_SERVER=TRUE;WRITE_DELAY=0",
                "sa", ""); Statement s = connection.createStatement();
                ResultSet rs = s.executeQuery("SELECT \"active\" FROM \"shared_bans\""
                        + " WHERE \"key\" = '" + key(id) + "'")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    private void reloadWith(String key, Object value) throws Exception {
        plugin.getConfig().set(key, value);
        plugin.saveConfig();
        reload(server.getConsoleSender());
    }

    private boolean shared(UUID id) {
        try {
            List<SyncEntry> active = other.fetchActive(100);
            return active.stream().anyMatch(e -> e.key().equals(key(id)));
        } catch (Exception exception) {
            return false; // the table is missing
        }
    }

    private static String key(UUID id) {
        return "PLAYER:" + id;
    }

    private void publishFromOther(UUID id, boolean active) throws Exception {
        other.publish(
                key(id),
                active
                        ? Map.of("type", BanRecord.PLAYER, "target", name(id),
                                "uuid", id.toString())
                        : Map.of(),
                active, "other", "test"
        );
    }

    private void publishBan(UUID id, Long expiresAt) throws Exception {
        BanRecord ban = new BanRecord(key(id), BanRecord.PLAYER, name(id),
                id.toString(), "reason", "test", expiresAt);

        other.publish(ban.key(), ban.fields(), true, "other", "test");
    }

    private static ProfileBanList bans() {
        return Bukkit.getBanList(BanListType.PROFILE);
    }

    private static String name(UUID id) {
        return "player" + id.getLeastSignificantBits();
    }

    private static PlayerProfile profile(UUID id) {
        return Bukkit.createProfile(id, name(id));
    }

    private void add(UUID id) {
        bans().addBan(profile(id), "reason", (Date) null, "test");
    }

    private void remove(UUID id) {
        bans().pardon(profile(id));
    }

    private boolean has(UUID id) {
        return bans().isBanned(profile(id));
    }

    /** MockBukkit does not simulate ban lists. */
    private static final class ServerWithBanLists extends ServerMock {

        private final Object profiles = banList(ProfileBanList.class);
        private final Object ips = banList(IpBanList.class);

        @Override
        @SuppressWarnings("rawtypes")
        public BanList getBanList(BanList.Type type) {
            return (BanList) (type == BanList.Type.IP ? ips : profiles);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <B extends BanList<E>, E> B getBanList(BanListType<B> type) {
            return (B) (type == BanListType.IP ? ips : profiles);
        }

        private static Object banList(Class<?> type) {
            Map<Object, BanEntry<?>> entries = new LinkedHashMap<>();

            return proxy(type, (method, args) -> switch (method) {
                case "addBan" -> {
                    entries.put(id(args[0]), entry(args));
                    yield null;
                }
                case "pardon" -> {
                    entries.remove(id(args[0]));
                    yield null;
                }
                case "isBanned" -> entries.containsKey(id(args[0]));
                case "getEntries", "getBanEntries" ->
                    Set.copyOf(entries.values());
                default -> throw new UnsupportedOperationException(method);
            });
        }

        private static Object id(Object target) {
            return target instanceof PlayerProfile profile
                    ? profile.getId() : target;
        }

        private static BanEntry<?> entry(Object[] ban) {
            Date created = new Date();

            return (BanEntry<?>) proxy(BanEntry.class,
                    (method, args) -> switch (method) {
                case "getBanTarget" -> ban[0];
                case "getTarget" -> ban[0] instanceof PlayerProfile profile
                        ? profile.getName() : ban[0];
                case "getReason" -> ban[1];
                case "getExpiration" -> ban[2];
                case "getSource" -> ban[3];
                case "getCreated" -> created;
                default -> throw new UnsupportedOperationException(method);
            });
        }

        private interface Handler {
            Object call(String method, Object[] args);
        }

        private static Object proxy(Class<?> type, Handler handler) {
            return Proxy.newProxyInstance(
                    type.getClassLoader(),
                    new Class<?>[]{type},
                    (self, method, args) -> switch (method.getName()) {
                case "hashCode" -> System.identityHashCode(self);
                case "equals" -> self == args[0];
                default -> handler.call(method.getName(), args);
            });
        }
    }
}
