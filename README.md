# mc-plugin-server-banlist-sync

BanSync: a Paper plugin that keeps several Minecraft servers' player and IP bans (including unbans and expiry) in step through a
shared database.

Supported databases (pick one with `database-type` in `config.yml`):

| `database-type` | Database | Aliases |
| --- | --- | --- |
| `h2` (default) | Embedded H2 file database, no server needed | |
| `mongodb` | MongoDB | `mongo` |
| `mariadb` | MariaDB **and** MySQL | `mysql` |
| `postgresql` | PostgreSQL | `postgres`, `pg` |

All drivers are declared as Paper libraries and downloaded by the server at
startup, so switching database is a config change only.

## How it works

Each cycle (every `sync-interval-seconds`) publishes this server's ban changes
since the last cycle, fetches the shared bans, and applies the difference
locally.

- Ban and unban edits made while a cycle is talking to the database are kept.
  An addition or change is published by the next cycle. A removal is published
  by the next cycle and is not undone in this cycle.
- Edits made before the first sync (for example while the database is down at
  startup) and edits made just before `/bansync reload` are published by the next
  cycle. Local bans missing from the database are added to it. Switching
  `sync-player-bans` or `sync-ip-bans` is the exception: that starts over from
  the bans this server has at that moment.
- If entries disappear from the database (a dropped or emptied table, or an
  older backup), each server puts its own bans back instead of lifting them.
  To lift a ban, use the pardon commands, not SQL `DELETE`. An older backup can
  still bring back bans lifted since it was made.
- When the plugin is disabled, changes made since the last cycle are published
  first, waiting up to 5 seconds for the database. If that fails, the log names the
  changes that were not published, so you can repeat them. Changes made while it is
  disabled are not published, so after a restart shared bans are applied again.
- If the database cannot be reached, this server's own bans stay as they are and
  every cycle tries again. The first failure is logged in full; `/bansync
  status` shows the current one.
- A temporary ban ends on each server by that server's own clock. Its database
  entry is deactivated a day later, so a server whose clock is off by less than a
  day cannot lift a ban for the others.
- A ban from another server also disconnects the player if they are online here.
  Set `kick-banned-players: false` to only stop them from joining again.

## Install

1. Build or download `BanSync-<version>-<paper target>.jar`.
2. Put it in `plugins/` on every server and start them. Paper downloads the
   database drivers from Maven Central on first start (`libraries` in
   `plugin.yml`), so the server needs outbound access then.
3. Edit `plugins/BanSync/config.yml` so that all servers use the same database,
   then run `/bansync reload`.

## Configuration

If `config.yml` is not valid YAML, `/bansync reload` changes nothing and keeps
the running settings, and a server start leaves the plugin disabled. The file is
never overwritten; the message names the line to look at.

Out of the box the plugin uses H2 and needs no configuration: the database is a
file in the plugin's data folder.

```yaml
database-type: "h2"

h2:
  file: "data/bansync"   # <file>.mv.db; relative to the plugin data folder
  table: "shared_bans"
  auto-server: true     # lets servers on this machine share the file
```

Stop all servers before upgrading. The old default `shared_bans` now
selects `data/bansync`. Startup moves the old database if present.
Custom paths stay unchanged.

### Sharing an H2 database

An H2 file can only be opened by one process at a time. With `auto-server`
(the default), the first server to open the file also starts a local TCP
listener and the others connect through it, so **several servers on the same
machine share one database** if you give them the same *absolute* `h2.file`
path (for example `/srv/minecraft/shared/shared_bans`). If the server that owns
the listener stops or crashes, another one takes over automatically; commits are
flushed to disk immediately (`WRITE_DELAY=0`), so a hard kill does not lose
data.

H2 **cannot** be shared between different machines or over a network drive.
For that, use MongoDB, MariaDB/MySQL or PostgreSQL:

```yaml
database-type: "mariadb"

mariadb:
  host: "127.0.0.1"
  port: 3306
  database: "minecraft"
  username: "bansync_user"
  password: "..."
  table: "shared_bans"
  connect-timeout-ms: 5000
  socket-timeout-ms: 30000
  properties:            # optional, passed to the JDBC driver unchanged
    sslMode: "verify-full"
```

`postgresql:` takes the same keys (default port 5432). `mongodb:` takes `uri`,
`database`, `collection`, `connect-timeout-ms`, `server-selection-timeout-ms`,
and optional `properties` containing MongoDB URI options. Only the section for
the selected type is read. Every server sharing data must use the same database
and table/collection name. `h2.properties`, MongoDB URI options and JDBC
`<type>.properties` are passed to their drivers unchanged. Table names accept
letters, digits and underscores only.

### Database setup

The plugin creates its table (and indexes) on first connect, so the database
user needs `CREATE`/`INDEX` as well as `SELECT`/`INSERT`/`UPDATE`.

```sql
-- MariaDB / MySQL
CREATE DATABASE minecraft CHARACTER SET utf8mb4;
CREATE USER 'bansync_user'@'%' IDENTIFIED BY '...';
GRANT SELECT, INSERT, UPDATE, CREATE, INDEX ON minecraft.* TO 'bansync_user'@'%';

-- PostgreSQL
CREATE USER bansync_user WITH PASSWORD '...';
CREATE DATABASE minecraft OWNER bansync_user;
```

### Tables created (SQL backends, including H2)

Column names are snake_case. Entries are never deleted; a removal sets
`active = false` (a tombstone) so other servers see it, and `revision`
increments on every change. `updated_at` is epoch milliseconds from the
publishing server's clock (MongoDB uses the database server's clock).

```sql
-- MariaDB/MySQL
CREATE TABLE IF NOT EXISTS `shared_bans` (
  `key` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  `type` VARCHAR(255) NULL,
  `target` VARCHAR(255) NULL,
  `uuid` VARCHAR(255) NULL,
  `reason` TEXT NULL,
  `source` TEXT NULL,
  `expires_at` BIGINT NULL,
  `active` BOOLEAN NOT NULL,
  `changed_by` VARCHAR(64) NULL,
  `change_source` VARCHAR(64) NULL,
  `updated_at` BIGINT NOT NULL,
  `revision` BIGINT NOT NULL,
  PRIMARY KEY (`key`), KEY `active_lookup` (`active`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

PostgreSQL and H2 get the same columns plus a separate `active` index.

## Commands and permissions

`/bansync` requires `bansync.admin` (default: op).

- `/bansync sync` syncs bans now instead of waiting for the next cycle.
- `/bansync status` shows the database in use, the last successful sync and the
  current error, if any.
- `/bansync reload` re-reads `config.yml` and reconnects to the database.

## Upgrading

Update all servers that share a database together. Versions before this one
publish a temporary ban that ran out as an unban, which can lift a ban that
another server has extended.

### From the MongoDB-only versions

The default database is now **H2**, so an existing MongoDB install must opt in
explicitly by adding `database-type: "mongodb"` to its `config.yml`. Other
things that changed:

- `mongo-batch-size` is now `db-batch-size`; the old key is ignored.
- The unique index on the ban key is now named `unique_key`. Older BanSync
  versions named it `unique_ban_key`, and MongoDB refuses a second index on the
  same field under another name, so drop the old one once:
  `db.shared_bans.dropIndex("unique_ban_key")`.

Data is **not** migrated between database types. If you switch, the plugin
re-seeds the new database from each server's local state
(`startup-mode: merge`); unbans issued before the switch are not carried over.

## Project layout

```
sync-core/        database abstraction + backends (no Bukkit dependency)
  SyncStatus      text of the status command
  store/          SyncStore, EntrySchema, StoreRegistry, StoreProvider ...
  store/mongo/    MongoDB backend
  store/sql/      generic JDBC store + H2, MariaDB/MySQL and PostgreSQL dialects
ban-sync/         BanSync plugin
```

`sync-core` is a copy shared with `mc-plugin-server-whitelist-sync`; keep the two
identical. The plugin never touches a database API. It describes its data as an
`EntrySchema` (a key plus typed fields) and talks to a `SyncStore`
(`initialize`, `ping`, `fetchActive`, `publish`, `seedIfAbsent`,
`deactivateExpired`).

## Adding another database

**Another SQL database that is reached over the network** (SQL Server, ...):
implement `ServerSqlDialect` (extend `AbstractSqlDialect`; you supply identifier
quoting, the key column type, the upsert/insert-if-absent syntax, the JDBC URL
and connection properties), add the driver dependency to
`sync-core/build.gradle.kts`, and register it in `StoreRegistry.withDefaults()`:

```java
.register(new SqlStoreProvider(new MyDialect(), Set.of("alias")))
```

**An embedded SQL database** (SQLite, ...): implement `SqlDialect` and write a
small `StoreProvider` that builds the JDBC URL and returns a `SqlStore`; see
`H2StoreProvider`.

**A non-SQL database**: implement `SyncStore` and a `StoreProvider`. A
provider's `type()` is both the `database-type` value and the config section it
reads. Register it the same way.

Finally add one test class extending `StoreContractTest` (about 20 lines, see
`H2StoreContractTest`). It runs the shared behavioural suite -- tombstones,
partial updates, seeding, case-sensitive keys, unicode, connection loss,
simultaneous startup -- against your backend.

## Testing

`./gradlew test` runs the unit tests and the H2 backend tests, which need no
server. The contract tests for the other databases run against real servers and
are skipped for any that is not configured:

| Variable | Meaning |
| --- | --- |
| `SYNC_TEST_MARIADB_HOST` (+ optional `_PORT`, `_DATABASE`, `_USER`, `_PASSWORD`) | enables the MariaDB/MySQL tests |
| `SYNC_TEST_POSTGRESQL_HOST` (same optional suffixes) | enables the PostgreSQL tests |
| `SYNC_TEST_MONGODB_URI` | enables the MongoDB tests |

Defaults: database `minecraft`, user `sync`, password `sync_pw`.

## Building

```
make test        # run the test suite
make build       # test and build a jar for the default Paper target
make build-all   # test and build a jar for every supported Paper target into dist/<target>/
make clean       # remove all build output
```

`make build-all` builds the targets in parallel; limit how many run at once with
`make build-all JOBS=2`. The supported Paper targets and their Java releases are
listed in the `PAPER_TARGETS` variable in the `Makefile`.

The jar bundles `sync-core`. `make build` writes it to `ban-sync/build/libs/`.

## Releases

`.forgejo/workflows/ci.yml` builds and tests every Paper version in the `Makefile` on each push to
`master`, pull request and `v*` tag. Pushes to `master` and pull requests that change no source or
Gradle files are skipped; the `paths` lists in the workflow say which files count. When all of them
pass, a push to `master` publishes snapshots of `dev.example.sync:ban-sync` to the Forgejo package
registry, such as `1.0.1-26.1-SNAPSHOT`. A tag such as `v1.0.0` publishes `1.0.0-26.1` and so on,
then creates a release without attached files. The version comes from the latest `v*` tag.
Publishing needs the Actions secret `PACKAGES_TOKEN`: an access token with the `write:package`
scope.

A tag also uploads each jar to Modrinth as a release. This needs the Actions variable `MODRINTH_PROJECT_ID` and the Actions secret
`MODRINTH_TOKEN`: a Modrinth token with the `CREATE_VERSION` scope. The Minecraft versions listed
for each jar are `game` in the workflow's `modrinth` job; update them when a new patch version is
supported. Without `MODRINTH_PROJECT_ID` the upload is skipped.
