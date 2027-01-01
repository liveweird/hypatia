# PostgreSQL storage and recovery

PostgreSQL is the only durable store. The `postgres-data` claim holds the complete workspace,
including accounts, sessions, the catalogued databases with their assets, metadata, links, classifications, owners,
the decisions about results to check, saved queries, saved filters, the positions people gave the boxes of the graph, suggestions, integration keys (as hashes) and history, and the encrypted connection passwords.
Treat deletion or replacement of that claim as data loss.

## Capacity

New deployments request **10 GiB**. This is an initial allocation, not a measured upper bound.
Record these values weekly (and before a large import):

```sql
SELECT pg_size_pretty(pg_database_size(current_database())) AS database_size;
SELECT pg_size_pretty(sum(pg_total_relation_size(quote_ident(schemaname) || '.' || quote_ident(relname)))) AS table_and_index_size
FROM pg_stat_user_tables;
```

Alert at 70% filesystem use and treat 85% as urgent. Keep enough free space for normal growth,
WAL, index creation, and vacuum. A practical allocation is the larger of 10 GiB or three times
the live database size, then rounded up to the storage provider's next tier. Recalculate from at
least four weeks of observed growth and provision enough for the chosen planning horizon.

Heavy queries write temporary files to the same volume. `temp_file_limit` (512 MB for each PostgreSQL process) bounds them to about
9 GiB in the worst case, four queries and two lists of results to check at once, and they are gone when the queries end. Without that
much room free a burst can still fill the volume, so count it in, or set a lower limit in `postgres-deployment.yaml`.

The committed PVC size applies automatically only to a new claim. For an existing deployment,
first confirm that its StorageClass has `allowVolumeExpansion: true`, increase the live claim,
and wait for both PVC capacity and the filesystem size to report the new value. Never delete and
recreate the claim to resize it. When the provider cannot expand it, restore a verified backup
into a new, separately named claim during a planned migration.

Nothing in these manifests takes a backup, on purpose: one kept in the cluster is lost with the cluster, and where else it can go
differs from one installation to the next. Run the commands of "Create and inspect a backup" from your own scheduler. Logical backup files belong in encrypted storage outside the cluster and outside this PVC. As a
bounded starting policy, take a daily custom-format backup plus one immediately before an
upgrade, retain 14 daily and 8 weekly copies, and run the restore drill quarterly. The service
owner still needs to choose an RPO and RTO; shorten the schedule or use provider snapshots/PITR
when one day of possible data loss or logical-restore time is unacceptable. A snapshot alone is
not a verified PostgreSQL backup unless the provider guarantees a database-consistent capture.

## Back up the encryption key

The dump holds each stored connection password (`databases.password_enc`), the key of Toadie
(`toadie_connection.api_key_enc`), the password of the mail server (`mail_settings.password_enc`)
and the two client secrets of single sign-on (`sso_settings.client_secret_enc`, as entered, and
`used_client_secret_enc`, in use) only as ciphertext (AES-256-GCM, `infra/crypto/FieldCipher.kt`).
The key is not in the database: it is `DATA_ENCRYPTION_KEY` in the `hypatia-secrets` Secret (and,
during a key rotation, `DATA_ENCRYPTION_KEY_PREVIOUS`). **Back up `DATA_ENCRYPTION_KEY` with every
database backup, in a
different place from the dump.** Without it a restored database cannot decrypt its connection
passwords: every catalogued database that has a connection loses it, and an administrator must
enter each password again, and the key of Toadie and the mail password where one is stored (schemas,
metadata and history are not affected). The client secret of single sign-on has to be entered and tested again, and until then
single sign-on is not in effect. Restore into a
deployment that carries the same key, or the old key as `DATA_ENCRYPTION_KEY_PREVIOUS` next to a new
`DATA_ENCRYPTION_KEY`; the app re-encrypts every password, the key of Toadie and the client secrets of single sign-on
under the new key at the next boot (`.claude/docs/persistence.md` "Encrypted columns"). A dump made before version 0.4.0
holds passwords that were not yet sealed
with the settings of their connection (engine, host, port, user, TLS, certificates): restored into 0.4.0 or later, with
whichever key, none of them opens (no key helps: the old form is not read), the app starts, one warning in its log names the
databases, and each password is entered again. Restoring such a dump into the older version it was made with works as it did.
A dump made with 0.4.0 or later cannot be read by an older version: the passwords entered since are sealed in a form it does not
know, and runs may be stored as `PASSWORD_UNREADABLE`.
The password of the mail server is sealed in a new form since version 0.37.0. Where a dump made with 0.36.0 or older is restored into
0.37.0 or later, no mail goes out, sign-in codes included, until an administrator saves the mail settings again ("Upgrading to 0.37.0" in
the README). The same holds the other way round.

### A local compose stack

`docker compose up` generates its keys on the first start and keeps them in the `app-keys` volume (`.claude/docs/security.md` "Local
keys"); `./gradlew :server:run` keeps them in `.local/keys`. They are the key of this section, so a local backup is the database dump **and**
the keys, kept apart. Copy them out, and put them back on a new machine before its first start (the volume is `<project>_app-keys`;
Compose warns once that a volume made with `docker volume create` was not made by Compose, which is harmless):

```sh
(umask 077; docker run --rm -v hypatia_app-keys:/keys:ro alpine tar -C /keys -cf - . > hypatia-keys.tar)
docker volume create hypatia_app-keys && docker run --rm -i -v hypatia_app-keys:/keys alpine sh -c \
  'tar -C /keys -xf - && chown -R 10001:10001 /keys && chmod 700 /keys && find /keys -type f -exec chmod 600 {} +' < hypatia-keys.tar
```

`docker compose down -v` removes the keys together with the database. A database restored under a new key keeps everything but the stored
connection passwords: the first start says which databases, and each password is entered again. The recovery drill
(`e2e/README.md`) starts only PostgreSQL and is not affected.

## Create and inspect a backup

The following command reads credentials inside the PostgreSQL pod and writes only the dump to
the operator's machine. Pick a private destination on encrypted storage; the archive contains
application data and password hashes, and the raw provider ID tokens of live SSO sessions (`auth_sessions.id_token`; bearer-shaped, valid at other consumers of the same identity-provider client for at most an hour). For a copy that is not for disaster recovery, add `--exclude-table-data=auth_sessions` to the `pg_dump` arguments: a restore then just means everyone signs in again. The operator's machine needs `kubectl` and PostgreSQL 18
client tools (`pg_restore`) on `PATH`.

```sh
(
set -eu
umask 077
backup_path=hypatia-$(date -u +%Y%m%dT%H%M%SZ).dump
kubectl -n hypatia exec deployment/postgres -- sh -c \
  'exec pg_dump --format=custom --no-owner --no-acl --username="$POSTGRES_USER" --dbname="$POSTGRES_DB"' \
  > "$backup_path"
test -s "$backup_path"
pg_restore --list "$backup_path" >/dev/null
printf 'Verified backup: %s\n' "$backup_path"
)
```

Capture the PostgreSQL major version (`kubectl -n hypatia exec deployment/postgres -- postgres
--version`), archive checksum, creation time, and deployment version beside the dump. Monitor the
command exit status and nonzero archive size before declaring success. Copy the completed file to
the off-cluster backup store, then apply that store's retention and access controls.

## Restore a backup

The backup is loaded into a second database beside the one in use, looked at, and then the two change names. Hypatia stops only for the
change of names, the replaced database stays until you delete it, and until then the way back is the same change the other way round.
Everything that was entered in Hypatia after the backup was made is in the replaced database only.

Before you begin:

- **The key.** The deployment has to carry the `DATA_ENCRYPTION_KEY` the backup was made with ("Back up the encryption key").
- **The version.** Run the release that made the backup, or a newer one, which brings the restored database up to date at its start. An
  older release may not be able to read it.
- **Room.** The volume holds both databases for a while ("Capacity").
- **A new, empty installation** is the same procedure: start PostgreSQL alone (Kubernetes: `kubectl apply -f k8s/`, then scale `app` to 0;
  compose: `docker compose up -d --wait postgres`), then all the steps. The database that is replaced is then an empty one.

Every step is a block of its own: run one, read what it says, then the next. They need no PostgreSQL tools on your machine. First say where
Hypatia runs and which file to restore, in the shell that you then use for all the steps. On Kubernetes:

```sh
backup_path=hypatia-20260101T000000Z.dump
in_postgres() { kubectl -n hypatia exec -i deployment/postgres -- sh -c "$1"; }
stop_app() { kubectl -n hypatia scale deployment/app --replicas=0 && kubectl -n hypatia wait --for=delete pod -l io.kompose.service=app --timeout=120s; }
start_app() { kubectl -n hypatia scale deployment/app --replicas=1 && kubectl -n hypatia rollout status deployment/app --timeout=300s; }
```

With compose, from the repository root:

```sh
backup_path=hypatia-20260101T000000Z.dump
in_postgres() { docker compose exec -T postgres sh -c "$1"; }
stop_app() { docker compose stop app; }
start_app() { docker compose up -d --no-build --wait app; }
```

**1. Load the backup** into the new database `hypatia_restored`. Hypatia goes on running. If this fails, nothing has changed: drop the
unfinished database with `in_postgres 'dropdb --username="$POSTGRES_USER" hypatia_restored'` and begin again.

```sh
in_postgres 'createdb --username="$POSTGRES_USER" hypatia_restored' &&
in_postgres 'PGOPTIONS="-c temp_file_limit=-1" pg_restore --exit-on-error --no-owner --no-acl --username="$POSTGRES_USER" --dbname=hypatia_restored' < "$backup_path" &&
echo "Loaded: $backup_path"
```

**2. Compare the two.** One line for each: the version of its structure, accounts, catalogued databases and assets. The
numbers of the restored one are those of the day of the backup. An empty installation has no tables yet, so its line is an error.

```sh
for database in hypatia hypatia_restored; do
  in_postgres "psql --username=\"\$POSTGRES_USER\" --dbname=$database --tuples-only --no-align" <<'SQL'
SELECT current_database(),
       (SELECT max(version::int) FROM flyway_schema_history WHERE success) AS structure,
       (SELECT count(*) FROM users) AS accounts,
       (SELECT count(*) FROM databases) AS databases,
       (SELECT count(*) FROM assets) AS assets;
SQL
done
```

**3. Change the names.** Hypatia stops here, and people see an error until step 4 is over. Both names change or neither does.

```sh
stop_app &&
in_postgres 'psql --username="$POSTGRES_USER" --dbname=postgres --set=ON_ERROR_STOP=1 --single-transaction' <<'SQL'
ALTER DATABASE hypatia RENAME TO hypatia_replaced;
ALTER DATABASE hypatia_restored RENAME TO hypatia;
SQL
```

**4. Start Hypatia** and check it: sign in, test the connection of a catalogued database (it proves the key), open an asset and its history,
and look at the Settings page. A backup brings back whether agents had access, whether single sign-on was on, with which provider, and who
was admitted, as they were on the day it was made.

```sh
start_app
```

**To go back**, change the names the other way round and start again:

```sh
stop_app &&
in_postgres 'psql --username="$POSTGRES_USER" --dbname=postgres --set=ON_ERROR_STOP=1 --single-transaction' <<'SQL' &&
ALTER DATABASE hypatia RENAME TO hypatia_restored;
ALTER DATABASE hypatia_replaced RENAME TO hypatia;
SQL
start_app
```

**5. Delete the replaced database** when you are sure that nothing in it is needed any more. This cannot be undone, except from a backup of
it.

```sh
in_postgres 'dropdb --username="$POSTGRES_USER" hypatia_replaced'
```

## Exercise restore safely

From the repository root, with Docker available:

```sh
cd e2e
npm run drill:backup-restore
```

The drill starts PostgreSQL 18 source and restore services under a random
`hypatia-backup-drill-*` Compose project. Neither service publishes a port or mounts an existing
volume. It creates a fixture with constraints, a sequence, a view, JSON, escaping, and Unicode;
creates and lists a custom-format archive; restores it into the second empty volume; and compares
a deterministic content fingerprint. Cleanup is guarded by the random project-name pattern and
removes only those two volumes after completion, failure, SIGINT, or SIGTERM. It never connects
to the development stack or its `postgres-data` volume. After an uncatchable process/host loss,
inspect the exact project name printed at startup and remove only that project's resources;
never use a blanket volume prune.

For a real recovery rehearsal, use a separately named namespace or cluster and a new empty PVC. The network policies name the namespace `hypatia`, so a rehearsal namespace has none unless they are applied there too.
Keep the production and development namespaces out of the active kubectl context. Restore with a
PostgreSQL image at the captured major version, run `pg_restore --exit-on-error --no-owner
--no-acl` into an empty `hypatia` database, then start the matching Hypatia release so Flyway can
apply only migrations newer than the backup. If building an index stops with `temporary file size exceeds "temp_file_limit"`, restore as a superuser with
`PGOPTIONS='-c temp_file_limit=-1'`. Verify sign-in, a catalogued database's connection test
(proves the key), assets, history, the switches on the Settings page (a backup brings back whether agents had access when it was made), single sign-on there (a backup brings back whether it was on, its provider, the admitted domains and whether accounts are created at a first sign-in, as they were when it was made), and row counts before measuring the achieved restore time. Destroy only the
rehearsal namespace after recording the result.

Do not run `pg_restore --clean` against a live database. A recovery replaces service state: stop
application writers, restore into a new database/claim, validate it, and switch the application
only through the deployment's planned rollback procedure.
