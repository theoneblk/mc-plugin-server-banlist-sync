package dev.example.bansync;

import java.io.File;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.stream.Collectors;

import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.ban.ProfileBanList;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.StringUtil;

import com.destroystokyo.paper.profile.PlayerProfile;

import io.papermc.paper.ban.BanListType;

import net.kyori.adventure.text.Component;

import dev.example.sync.SyncStatus;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.StoreRegistry;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncEntry;
import dev.example.sync.store.SyncStore;

/**
 * Shares Paper's player and IP ban lists between servers through a database.
 *
 * <p>
 * Bukkit state is only touched on the main server thread. All database work
 * runs on one dedicated worker thread, through the backend-neutral
 * {@link SyncStore}; the concrete database is chosen by
 * {@code database-type} in config.yml.
 *
 * Not final only because MockBukkit subclasses it in tests.
 */
public class BanSyncPlugin extends JavaPlugin {

    private static final long FLUSH_TIMEOUT_SECONDS = 5L;

    /**
     * How long an expired ban stays in the database before it is deactivated.
     * Every server lifts it by its own clock, so this only has to be longer
     * than any clock difference between them.
     */
    private static final long EXPIRED_RETENTION_MILLIS
            = TimeUnit.DAYS.toMillis(1);

    private final AtomicBoolean cycleRunning = new AtomicBoolean(false);
    private final AtomicLong lastSuccessfulSync = new AtomicLong(0L);
    private final StoreRegistry storeRegistry = StoreRegistry.withDefaults();

    /**
     * The entries as of the last time this server and the database agreed, plus
     * the changes published since. Whatever differs from it locally was changed
     * by an admin here and still has to be published.
     */
    private volatile Map<String, BanRecord> baseline;
    /** Whether no cycle has completed since the start or the last reload. */
    private volatile boolean firstSync;
    private volatile String lastError = "Not connected yet";
    private volatile SyncStore store;
    private volatile boolean storeInitialized;
    private final Set<String> reportedRows = ConcurrentHashMap.newKeySet();

    private ExecutorService databaseExecutor;
    private BukkitTask pollTask;

    private StoreSettings storeSettings;
    private String serverId;
    private int intervalSeconds;
    private boolean verbose;
    private int dbBatchSize;
    private int applyBatchSize;
    private boolean syncPlayers;
    private boolean syncIps;
    private boolean kickBannedPlayers;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        String problem = ConfigFile.problem(configFile());

        if (problem != null) {
            getLogger().severe(
                    problem + ". The file was left as it is. BanSync is "
                    + "disabled and bans are not synced; fix the file and "
                    + "restart the server."
            );
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        loadSettings();

        databaseExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BanSync-DB");
            thread.setDaemon(true);
            return thread;
        });

        // From here on every edit is a change to publish, even if the database
        // cannot be reached yet.
        baseline = currentBans();
        firstSync = true;
        cycleRunning.set(false);

        connectStore();
        startPolling();

        getLogger().info(
                "BanSync enabled; initial sync will run shortly."
        );
    }

    @Override
    public void onDisable() {
        if (pollTask != null) {
            pollTask.cancel();
        }

        flushPendingChanges();

        if (databaseExecutor != null) {
            databaseExecutor.shutdownNow();
        }

        SyncStore current = store;

        if (current != null) {
            current.close();
        }
    }

    /**
     * Publishes local changes made since the last cycle, so an unban made just
     * before shutdown is not reverted by the next start. Blocks the main thread
     * for at most {@link #FLUSH_TIMEOUT_SECONDS}.
     */
    private void flushPendingChanges() {
        if (databaseExecutor == null) {
            return;
        }

        List<BanReconciler.Change> changes = BanReconciler.localChanges(
                baseline,
                currentBans(),
                System.currentTimeMillis()
        );

        if (changes.isEmpty()) {
            return;
        }

        try {
            databaseExecutor.submit(() -> {
                publishChanges(readyStore(), changes);
                return null;
            }).get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            getLogger().warning(
                    "Timed out publishing pending ban changes before shutdown. "
                    + "Check these after the restart: " + describe(changes)
            );
        } catch (ExecutionException exception) {
            getLogger().warning(
                    "Could not publish pending ban changes before shutdown: "
                    + exception.getCause().getMessage()
                    + ". Repeat them after the restart: " + describe(changes)
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static String describe(List<BanReconciler.Change> changes) {
        return changes.stream()
                .map(change -> (change.record() == null ? "unban " : "ban ")
                        + change.key())
                .collect(Collectors.joining(", "));
    }

    private File configFile() {
        return new File(getDataFolder(), "config.yml");
    }

    private String loadOrCreateServerId() {
        String configuredId = getConfig()
                .getString("server-id", "")
                .trim();

        if (!configuredId.isEmpty()) {
            try {
                return UUID.fromString(configuredId).toString();
            } catch (IllegalArgumentException exception) {
                getLogger().warning(
                        "Invalid server-id in config.yml; generating a new ID."
                );
            }
        }

        String generatedId = UUID.randomUUID().toString();

        getConfig().set("server-id", generatedId);
        saveConfig();

        getLogger().info("Generated and saved server ID: " + generatedId);

        return generatedId;
    }

    private void loadSettings() {
        FileConfiguration config = getConfig();

        serverId = loadOrCreateServerId();
        storeSettings = storeSettings();

        intervalSeconds = Math.max(
                2,
                config.getInt("sync-interval-seconds", 5)
        );

        verbose = config.getBoolean("verbose-logging", true);

        String startupMode = config.getString("startup-mode", "merge")
                .trim()
                .toLowerCase(Locale.ROOT);

        dbBatchSize = Math.max(
                100,
                config.getInt("db-batch-size", 1000)
        );

        applyBatchSize = Math.max(
                25,
                config.getInt("apply-batch-size", 200)
        );

        syncPlayers = config.getBoolean("sync-player-bans", true);
        syncIps = config.getBoolean("sync-ip-bans", true);
        kickBannedPlayers = config.getBoolean("kick-banned-players", true);

        if (!startupMode.equals("merge")) {
            getLogger().warning(
                    "Unknown startup-mode '" + startupMode
                    + "'; using merge."
            );
        }
    }

    private StoreSettings storeSettings() {
        Map<String, Object> raw
                = new LinkedHashMap<>(getConfig().getValues(true));

        raw.put(
                StoreSettings.DATA_DIRECTORY,
                getDataFolder().getAbsolutePath()
        );

        return StoreSettings.fromFlat(raw);
    }

    /**
     * Replaces the store with the one selected by {@code database-type}. Never
     * throws: on failure the store stays {@code null} and every sync cycle
     * tries again.
     */
    private void connectStore() {
        SyncStore oldStore = store;

        store = null;
        lastError = null;

        if (oldStore != null) {
            oldStore.close();
        }

        try {
            createStore();
        } catch (Exception exception) {
            reportFailure(
                    Level.SEVERE,
                    "Database configuration error",
                    exception
            );
        }
    }

    private SyncStore createStore() throws StoreException {
        SyncStore created = storeRegistry.create(
                storeSettings,
                BanRecord.SCHEMA
        );

        if (!isEnabled()) {
            created.close();
            throw new StoreException("The plugin has been disabled");
        }

        storeInitialized = false;
        store = created;
        getLogger().info("Using the " + created.type() + " backend.");

        return created;
    }

    /**
     * @return the store, created and initialized if it is not yet. Can block
     * on the network, so call it on the database thread.
     */
    private SyncStore readyStore() throws StoreException {
        SyncStore db = store;

        if (db == null) {
            db = createStore();
        }

        if (!storeInitialized) {
            db.initialize();
            storeInitialized = true;
        }

        return db;
    }

    /**
     * Logs a failure and shows it in the status. The same failure usually
     * repeats every cycle until the database is back, so only the first of a
     * series is logged in full.
     */
    private void reportFailure(
            Level level,
            String message,
            Exception exception
    ) {
        String cause = SyncStatus.describe(exception);
        boolean repeated = cause.equals(lastError);

        lastError = cause;

        if (!isEnabled()) {
            return; // interrupted by the shutdown
        }

        if (repeated) {
            getLogger().fine(message + " again: " + cause);
        } else {
            getLogger().log(level, message + ": " + cause, exception);
        }
    }

    /**
     * Ends a failed cycle. Without this the {@code cycleRunning} flag would
     * stay set and every later cycle would be skipped until a restart.
     */
    private void failCycle(String message, Exception exception) {
        reportFailure(Level.WARNING, message + "; will retry", exception);
        cycleRunning.set(false);
    }

    private void startPolling() {
        if (pollTask != null) {
            pollTask.cancel();
        }

        long periodTicks = Math.max(
                40L,
                intervalSeconds * 20L
        );

        pollTask = Bukkit.getScheduler().runTaskTimer(
                this,
                this::beginSync,
                40L,
                periodTicks
        );
    }

    private void beginSync() {
        if (!cycleRunning.compareAndSet(false, true)) {
            return;
        }

        // Capture Bukkit state on the main server thread.
        Map<String, BanRecord> localSnapshot;

        try {
            localSnapshot = currentBans();
        } catch (RuntimeException exception) {
            failCycle("Reading the local bans failed", exception);
            return;
        }

        try {
            databaseExecutor.execute(() -> {
                try {
                    SyncStore db = readyStore();
                    db.ping();

                    publishChanges(
                            db,
                            BanReconciler.localChanges(
                                    baseline,
                                    localSnapshot,
                                    System.currentTimeMillis()
                            )
                    );

                    Map<String, BanRecord> sharedActive = seedMissingBans(
                            db,
                            localSnapshot,
                            fetchActiveBans(db)
                    );

                    Bukkit.getScheduler().runTask(this, ()
                            -> applySharedBans(
                                    sharedActive,
                                    localSnapshot,
                                    () -> finishCycle(sharedActive)
                            )
                    );
                } catch (Exception exception) {
                    // Re-create the schema on the next attempt; harmless if it
                    // exists, and heals a dropped table or a restored database.
                    storeInitialized = false;
                    failCycle(
                            "Database sync failed, local bans were not "
                            + "reconciled",
                            exception
                    );
                }
            });
        } catch (RejectedExecutionException exception) {
            lastError = "Database executor is shutting down";
            cycleRunning.set(false);
        }
    }

    private void finishCycle(Map<String, BanRecord> sharedActive) {
        if (lastError != null) {
            getLogger().info("Ban sync is working again.");
        }

        baseline = sharedActive;
        firstSync = false;
        lastSuccessfulSync.set(System.currentTimeMillis());
        lastError = null;
        cycleRunning.set(false);
    }

    private Map<String, BanRecord> currentBans() {
        Map<String, BanRecord> result = new HashMap<>();

        if (syncPlayers) {
            ProfileBanList list = Bukkit.getBanList(BanListType.PROFILE);

            for (BanEntry<? super PlayerProfile> entry : list.getEntries()) {
                PlayerProfile profile = (PlayerProfile) entry.getBanTarget();
                UUID uuid = profile.getId();

                if (uuid == null) {
                    continue;
                }

                String name = profile.getName();
                String target = name == null || name.isBlank()
                        ? uuid.toString()
                        : name;

                String key = "PLAYER:" + uuid;

                result.put(
                        key,
                        new BanRecord(
                                key,
                                BanRecord.PLAYER,
                                target,
                                uuid.toString(),
                                BanRecord.nullToEmpty(entry.getReason()),
                                BanRecord.nullToEmpty(entry.getSource()),
                                millis(entry.getExpiration())
                        )
                );
            }
        }

        if (syncIps) {
            BanList list = Bukkit.getBanList(BanList.Type.IP);

            for (Object object : list.getBanEntries()) {
                BanEntry entry = (BanEntry) object;

                String target = String.valueOf(entry.getTarget());
                String key = "IP:" + target;

                result.put(
                        key,
                        new BanRecord(
                                key,
                                BanRecord.IP,
                                target,
                                "",
                                BanRecord.nullToEmpty(entry.getReason()),
                                BanRecord.nullToEmpty(entry.getSource()),
                                millis(entry.getExpiration())
                        )
                );
            }
        }

        return result;
    }

    private void publish(
            SyncStore db,
            String key,
            Map<String, Object> fields,
            boolean active
    ) throws StoreException {
        db.publish(key, fields, active, serverId, "local-change");

        if (verbose) {
            getLogger().info(
                    "Published "
                    + (active ? "ADD " : "REMOVE ")
                    + key
                    + " to shared bans."
            );
        }
    }

    /** A bad row stays in the database, so it would be reported every cycle. */
    private void warnOnce(String message) {
        if (reportedRows.add(message)) {
            getLogger().warning(message);
        }
    }

    private Map<String, BanRecord> fetchActiveBans(SyncStore db)
            throws StoreException {
        Map<String, BanRecord> active = new HashMap<>();
        long now = System.currentTimeMillis();
        long retireBefore = now - EXPIRED_RETENTION_MILLIS;
        boolean retire = false;

        for (SyncEntry entry : db.fetchActive(dbBatchSize)) {
            String key = entry.key();
            String type = entry.getString("type");
            String target = entry.getString("target");

            if (type == null || target == null) {
                continue;
            }

            if (!type.equals(BanRecord.PLAYER)
                    && !type.equals(BanRecord.IP)) {
                warnOnce(
                        "Ignoring unknown ban type in database: "
                        + type + " (" + key + ")"
                );
                continue;
            }

            if (type.equals(BanRecord.PLAYER) && !syncPlayers) {
                continue;
            }

            if (type.equals(BanRecord.IP) && !syncIps) {
                continue;
            }

            BanRecord record = BanRecord.fromEntry(entry);

            // Only skipped, not unbanned: the clocks of other servers may
            // differ, and one of them may be extending the ban right now.
            if (record.isExpired(now)) {
                retire |= record.expiresAt() < retireBefore;
                continue;
            }

            String id = record.target();

            if (type.equals(BanRecord.PLAYER)) {
                UUID uuid = BanRecord.parseUuid(record.uuid());

                if (uuid == null) {
                    warnOnce("Ignoring malformed player-ban UUID: " + key);
                    continue;
                }

                id = uuid.toString();
            }

            // Applying it would ban something else than the key says, and the
            // next cycle would then publish that as a new ban.
            if (!key.equals(type + ":" + id)) {
                warnOnce("Ignoring inconsistent ban key: " + key);
                continue;
            }

            active.put(key, record);
        }

        if (retire) {
            db.deactivateExpired("expiresAt", retireBefore, serverId, "expired");
        }

        return active;
    }

    private void applySharedBans(
            Map<String, BanRecord> shared,
            Map<String, BanRecord> localAtStart,
            Runnable onSuccess
    ) {
        BanReconciler.Plan plan;

        try {
            Map<String, BanRecord> localNow = currentBans();

            plan = BanReconciler.plan(
                    shared,
                    localAtStart,
                    localNow,
                    System.currentTimeMillis()
            );
        } catch (RuntimeException exception) {
            failCycle("Ban reconciliation failed", exception);
            return;
        }

        List<Runnable> operations = new ArrayList<>(
                plan.toApply().size() + plan.toRemove().size()
        );

        for (BanRecord record : plan.toApply()) {
            operations.add(() -> applyBan(record));
        }

        for (String key : plan.toRemove()) {
            operations.add(() -> removeBan(key));
        }

        if (!operations.isEmpty()) {
            getLogger().info(
                    "Ban reconciliation queued: add/update="
                    + plan.toApply().size()
                    + ", remove="
                    + plan.toRemove().size()
            );
        }

        applyBatch(operations, 0, onSuccess);
    }

    /**
     * Each published change joins the baseline at once. If the rest of the
     * cycle fails, publishing it again later could undo a newer change made on
     * another server.
     */
    private void publishChanges(
            SyncStore db,
            List<BanReconciler.Change> changes
    ) throws StoreException {
        Map<String, BanRecord> published = new HashMap<>(baseline);

        try {
            for (BanReconciler.Change change : changes) {
                BanRecord record = change.record();

                if (record == null) {
                    publish(db, change.key(), Map.of(), false);
                    published.remove(change.key());
                } else {
                    publish(db, change.key(), record.fields(), true);
                    published.put(change.key(), record);
                }
            }
        } finally {
            baseline = published;
        }
    }

    private void applyBan(BanRecord record) {
        Date expiration = record.expiresAt() == null
                ? null
                : new Date(record.expiresAt());

        if (record.type().equals(BanRecord.PLAYER) && syncPlayers) {
            UUID uuid = BanRecord.parseUuid(record.uuid());

            if (uuid == null) {
                getLogger().warning(
                        "Skipping player ban with malformed UUID: "
                        + record.key()
                );
                return;
            }

            // Only looked up when missing: that can read the player's data file.
            String name = BanRecord.isPlayerName(record.target())
                    ? record.target()
                    : Bukkit.getOfflinePlayer(uuid).getName();

            // By UUID, not by name: addBan(String) silently does nothing when
            // the name cannot be resolved, and the next cycle would then
            // publish the missing ban as an unban for every server.
            ProfileBanList list = Bukkit.getBanList(BanListType.PROFILE);

            list.addBan(
                    banProfile(uuid, name),
                    emptyToNull(record.reason()),
                    expiration,
                    emptyToNull(record.source())
            );

            kickBanned(record, online -> online.getUniqueId().equals(uuid));
        } else if (record.type().equals(BanRecord.IP) && syncIps) {
            BanList list = Bukkit.getBanList(BanList.Type.IP);

            list.addBan( // replaces an existing ban
                    record.target(),
                    emptyToNull(record.reason()),
                    expiration,
                    emptyToNull(record.source())
            );

            kickBanned(record, online -> online.getAddress() != null
                    && online.getAddress().getAddress().getHostAddress()
                            .equals(record.target()));
        }
    }

    /**
     * Adding to the ban list only stops the next login, so players already
     * online are disconnected here, if the config asks for it.
     */
    private void kickBanned(BanRecord record, Predicate<Player> banned) {
        if (!kickBannedPlayers) {
            return;
        }

        String reason = record.reason().isBlank()
                ? ""
                : "\nReason: " + record.reason();

        for (Player online : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (banned.test(online)) {
                online.kick(Component.text(
                        "You are banned from this server." + reason
                ));
            }
        }
    }

    /**
     * The server stores player bans by UUID; the name is only for display, so
     * one that Paper would reject is left out.
     */
    private static PlayerProfile banProfile(UUID uuid, String name) {
        return Bukkit.createProfile(
                uuid,
                BanRecord.isPlayerName(name) ? name : null
        );
    }

    private void removeBan(String key) {
        if (key.startsWith("PLAYER:") && syncPlayers) {
            UUID uuid;

            try {
                uuid = UUID.fromString(key.substring("PLAYER:".length()));
            } catch (IllegalArgumentException exception) {
                getLogger().warning(
                        "Cannot remove player ban with malformed UUID: "
                        + key
                );
                return;
            }

            ProfileBanList list = Bukkit.getBanList(BanListType.PROFILE);

            list.pardon(banProfile(uuid, null));
        } else if (key.startsWith("IP:") && syncIps) {
            String ip = key.substring("IP:".length());

            Bukkit.getBanList(BanList.Type.IP).pardon(ip);
        }
    }

    private void applyBatch(
            List<Runnable> operations,
            int offset,
            Runnable onSuccess
    ) {
        try {
            int end = Math.min(
                    offset + applyBatchSize,
                    operations.size()
            );

            for (int i = offset; i < end; i++) {
                operations.get(i).run();
            }

            if (end < operations.size()) {
                Bukkit.getScheduler().runTask(
                        this,
                        () -> applyBatch(
                                operations,
                                end,
                                onSuccess
                        )
                );
            } else {
                onSuccess.run();
            }
        } catch (Exception exception) {
            failCycle("Applying shared bans failed", exception);
        }
    }

    /**
     * Adds local bans that have no shared entry: this server's own bans on its
     * first sync, later the ones lost with the table or a restored backup. An
     * unban leaves an inactive entry behind, which seeding does not touch.
     * Treating a lost entry as an unban would lift the ban on every server.
     *
     * @return the active shared bans, including those added
     */
    private Map<String, BanRecord> seedMissingBans(
            SyncStore db,
            Map<String, BanRecord> localSnapshot,
            Map<String, BanRecord> sharedActive
    ) throws StoreException {
        long now = System.currentTimeMillis();
        Map<String, BanRecord> missing = new HashMap<>(localSnapshot);
        missing.keySet().removeAll(sharedActive.keySet());
        missing.values().removeIf(record -> record.isExpired(now));

        if (missing.isEmpty()) {
            return sharedActive;
        }

        db.seedIfAbsent(
                missing.values().stream().map(BanRecord::toEntry).toList(),
                dbBatchSize,
                serverId,
                firstSync ? "startup-merge" : "restore-lost"
        );

        Map<String, BanRecord> updated = fetchActiveBans(db);
        missing.keySet().retainAll(updated.keySet());

        if (!missing.isEmpty()) {
            if (firstSync) {
                getLogger().info(
                        "Added " + missing.size()
                        + " local ban(s) to the shared database."
                );
            } else {
                getLogger().warning(
                        "Put back " + missing.size() + " ban(s) that were "
                        + "missing from the shared database."
                );
            }
        }

        return updated;
    }

    private static Long millis(Date date) {
        return date == null ? null : date.getTime();
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private String statusText() {
        SyncStore current = store;

        return SyncStatus.format(
                current == null ? null : current.type(),
                lastSuccessfulSync.get(),
                System.currentTimeMillis(),
                intervalSeconds,
                lastError
        );
    }

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        if (!command.getName().equalsIgnoreCase("bansync")) {
            return false;
        }

        if (!sender.hasPermission("bansync.admin")) {
            sender.sendMessage(
                    "You do not have permission to use this command."
            );
            return true;
        }

        String subcommand = args.length == 0
                ? "status"
                : args[0].toLowerCase(Locale.ROOT);

        switch (subcommand) {
            case "status" ->
                sender.sendMessage(
                        "BanSync: " + statusText()
                );

            case "sync" -> {
                if (cycleRunning.get()) {
                    sender.sendMessage(
                            "BanSync: sync already running."
                    );
                } else {
                    Bukkit.getScheduler().runTask(
                            this,
                            this::beginSync
                    );
                    sender.sendMessage("BanSync: sync queued.");
                }
            }

            case "reload" -> {
                if (cycleRunning.get()) {
                    sender.sendMessage(
                            "BanSync: wait for the current sync "
                            + "to finish before reloading."
                    );
                    return true;
                }

                // Before anything is reset: with an unreadable file the current
                // settings, database and baseline all stay in use.
                String problem = ConfigFile.problem(configFile());

                if (problem != null) {
                    sender.sendMessage(
                            "BanSync: " + problem
                            + ". Nothing was reloaded; the current settings "
                            + "stay in use."
                    );
                    return true;
                }

                // The baseline stays, so edits made since the last cycle are
                // still published; a new database is seeded with whatever it
                // lacks. Only a type that was switched makes it useless: every
                // ban of that type would look like an edit made here.
                boolean playersBefore = syncPlayers;
                boolean ipsBefore = syncIps;

                reloadConfig();
                loadSettings();
                firstSync = true;

                if (syncPlayers != playersBefore || syncIps != ipsBefore) {
                    baseline = currentBans();
                }

                connectStore();
                startPolling();

                sender.sendMessage(
                        "BanSync: configuration reloaded; "
                        + "database configuration valid: "
                        + (store != null)
                        + (store == null && lastError != null
                                ? " (" + lastError + ")"
                                : "")
                );
            }

            default ->
                sender.sendMessage(
                        "Usage: /bansync <sync|status|reload>"
                );
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        return args.length == 1
                ? StringUtil.copyPartialMatches(
                        args[0],
                        List.of("sync", "status", "reload"),
                        new ArrayList<>()
                )
                : List.of();
    }
}
