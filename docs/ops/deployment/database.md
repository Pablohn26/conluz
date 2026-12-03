# The data layer: two databases, and who owns the schema

Conluz keeps two stores: **PostgreSQL** for everything that is a record — users, communities, supplies,
plants, agreements — and **InfluxDB 1.x** for everything that is a time series — consumption, production,
prices. They are not interchangeable and neither is optional.

This layer is small on purpose: the schema is not applied by hand, and the only decisions an operator
takes are the two credentials and how the stores are kept. What it collects is the handful of details that
cost time: which role the application uses, what the reference scripts create, and what an upgrade does to
a database that has been running.

---

## 1. What the application needs

| | PostgreSQL | InfluxDB |
|---|---|---|
| Image in the reference compose | `postgres:16` | `influxdb:1.8` |
| Database | `conluz_db` | `conluz_db` |
| User the application uses | `conluz` | `conluz` |
| User that exists only to create them | the container's `POSTGRES_USER` | the container's admin user |
| Port | 5432 (not published) | 8086 (not published) |
| Where the data lives | `./datos/postgres` | `./datos/influxdb` |

The application never authenticates as the administrative user, in either store. Both are reached only
over the compose network: publishing 5432 or 8086 to the host is the shortest path to losing a database.

## 2. The schema is applied by the application

There is no SQL folder to run and no seed script. On every start, Liquibase applies the changesets that
are missing, inside the application's own startup:

```
Liquibase: Update has been successful. Rows affected: 113
```

A fresh installation ends with **24 tables** and a `databasechangelog` table that records what has been
applied. There is no `databasechangelog` row to add by hand and nothing to import.

Verify:

```bash
docker compose exec -T postgres psql -U conluz_root -d conluz_db -c \
  "select count(*) from information_schema.tables where table_schema='public';"
docker compose exec -T postgres psql -U conluz_root -d conluz_db -c \
  "select id, dateexecuted from databasechangelog order by orderexecuted desc limit 3;"
```

## 3. The reference init scripts create a database with a known password

`deploy/conluz-postgres-init.sh` is the script the reference compose mounts, and it does three things:

```sql
CREATE DATABASE conluz_db;
CREATE DATABASE conluz_db_test;
CREATE USER luz WITH PASSWORD 'blank';
GRANT ALL PRIVILEGES ON DATABASE conluz_db TO luz;
```

- The application role is called **`luz`**, not `conluz`, and its password is the literal **`blank`**.
- It also creates **`conluz_db_test`**, which is for the test suite and has no purpose in production.
- The reference compose publishes PostgreSQL as `"5432:5432"`, so on a server that follows it literally
  there is a database with a known password reachable from the internet.

This is a development convenience, not a deployment script. For a server, create the role with a
generated password and only the database the application uses:

```bash
#!/bin/bash
set -e
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<-EOSQL
  CREATE ROLE conluz LOGIN PASSWORD '${CONLUZ_DB_PASSWORD}';
  CREATE DATABASE conluz_db OWNER conluz;
EOSQL
```

The InfluxDB script (`deploy/conluz-influxdb-init.sh`) is closer to what a deployment needs: it creates
the database, an unprivileged user with a password from the environment, and the three retention policies
of §5. It is the script the compose in `proxy.md` mounts.

Both scripts run **only when the data directory is empty**. Changing the password in `.env` afterwards
does not change the role's password in the database; that needs `ALTER ROLE`.

## 4. Upgrading an existing database

The application migrates on start, so an upgrade is: new image, `docker compose up -d`, and the changesets
that are missing run. Two things are worth knowing before doing it on a database that has been running.

**A migration can change behaviour silently.** Releases after 1.0.76 made the Datadis, Huawei and Shelly
integrations configurable, and the first changesets defaulted pre-existing rows to `enabled = false`
pointing at a local mock URL. An upgraded installation started healthy, ran its jobs, and ingested
nothing; the only trace was an `INFO` line. It is fixed — the current changesets backfill
`base_url = 'https://datadis.es'` and `enabled = true` for Datadis, the FusionSolar URL for Huawei — but it
is the reason to read the release notes before an upgrade and to check the configuration tables after it.

**A modified changeset makes Liquibase refuse to start.** A database migrated by 1.0.77 up to the release
before that fix holds checksums of the old changeset content, and the application does not start:

```
Validation Failed:
     3 changesets check sum
          ...add_base_url_and_enabled_to_huawei_config... was: 9:21f1b1... but is now: 9:253f3d...
```

The remedy is documented in `docs/db/migrations/upgrading_from_1.0.76_or_lower_setup.md` and it is two
statements of SQL to clear the stored checksums — after which the changesets are **not** re-run, so the
backfill has to be done through the API endpoints. A disposable development database is simpler: recreate
it.

Whichever the case, **take a dump first**: the migration is not the moment to discover the backup was
never restored.

## 5. InfluxDB: retention and the version

The time series is what grows, and it grows by policy rather than by cleanup. The init script creates the
three retention policies the application expects:

| Policy | Duration | Use |
|---|---|---|
| `one_month` | 30 days | fine-grained recent data |
| `one_year` | 365 days | the year of history the reports use |
| `forever` | infinite, **default** | what is written without a policy |

Check which one is the default before importing history: a write with no retention policy named lands in
`forever`, and a database that only ever grows is a disk problem waiting.

```bash
docker compose exec -T influxdb influx -username <admin> -password <password> \
  -execute "SHOW RETENTION POLICIES ON conluz_db"
```

The image is `influxdb:1.8`, whose last release is **1.8.10 (2021)**. The v1 line itself did continue —
1.11 in 2022, 1.12 in 2025, 1.13 in 2026 — so a deployment is not stuck on an abandoned product: it is
pinned to an old release of a line that still exists, and upgrading within v1 keeps the schema and the
client. Whether to do it is a maintainer decision, not an operator one.

## 6. Verifying a data layer from scratch

```bash
# 1. The application reached both stores and migrated: this line is in the startup log
docker compose logs conluz | grep -i 'Update has been successful'

# 2. The tables exist
docker compose exec -T postgres psql -U conluz_root -d conluz_db -tAc \
  "select count(*) from information_schema.tables where table_schema='public'"    # 24

# 3. InfluxDB has the database and the policies
docker compose exec -T influxdb influx -username <admin> -password <password> \
  -execute "SHOW DATABASES" -execute "SHOW RETENTION POLICIES ON conluz_db"

# 4. The configuration tables are what they should be (important after an upgrade)
docker compose exec -T postgres psql -U conluz_root -d conluz_db -c \
  "select username, base_url, enabled from datadis_config"
```

The backup and restore of both stores is the operations layer: a database that has never been restored is
a database with a backup nobody has tested.
