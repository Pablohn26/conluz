# Operations: backup, restore, upgrade

What keeps an instance recoverable. The rule this layer follows: **a backup that has not been restored is a
guess**, so everything below was run against a live instance — the backup, and a restore into a scratch
database afterwards.

The tool is [restic](https://restic.net) over an S3 endpoint (`rustfs`, MinIO, Ceph, or any object store
that speaks S3). One encrypted repository, one password, no incremental cron scripts to maintain by hand.

---

## 1. What is backed up

Not the containers and not the images — those are rebuilt from a tag. What cannot be rebuilt:

| Item | How | Why |
|---|---|---|
| PostgreSQL | `pg_dump` of `conluz_db`, gzipped | users, communities, supplies, plants, agreements, configuration |
| InfluxDB | `influxd backup -portable -database conluz_db` | consumption, production, prices |
| Deployment configuration | `.env`, `docker-compose.yml`, the init scripts, the runbook | the `.env` holds the database passwords and the JWT key; without it the dump is much less useful |

The dump is small at the start (tens of KiB) and grows with the data; the object store deduplicates and
compresses across snapshots, so a daily backup costs a fraction of the full size after the first one.

## 2. The repository

```bash
# once: install and prepare
apt-get install -y restic awscli
install -d -m 750 /etc/conluz-backup

# credentials of the S3 endpoint and the repository password, both 600
cat > /etc/conluz-backup/restic.env <<'EOF'
AWS_ACCESS_KEY_ID=…
AWS_SECRET_ACCESS_KEY=…
AWS_DEFAULT_REGION=us-east-1
RESTIC_REPOSITORY=s3:https://s3.example.com/conluz-backup
RESTIC_PASSWORD_FILE=/etc/conluz-backup/restic.pass
EOF
openssl rand -base64 32 | tr -d '\n' > /etc/conluz-backup/restic.pass

set -a; . /etc/conluz-backup/restic.env; set +a
aws --endpoint-url https://s3.example.com s3api create-bucket --bucket conluz-backup
restic init
```

- **The repository password is the backup.** Losing it makes every snapshot unreadable; restic has no
  recovery. Keep it somewhere other than the server it protects.
- restic creates the repository inside an existing bucket; it does not create the bucket.
- With an endpoint that is not AWS, `AWS_DEFAULT_REGION` still has to be set to something.

## 3. The backup

`/usr/local/sbin/conluz-backup.sh`:

```bash
#!/bin/bash
set -euo pipefail
set -a; . /etc/conluz-backup/restic.env; set +a
DIR=/srv/apps/conluz
TRABAJO=$(mktemp -d /tmp/conluz-backup.XXXXXX)
trap 'rm -rf "$TRABAJO"' EXIT
umask 077
cd "$DIR"

docker compose exec -T postgres pg_dump -U conluz_root -d conluz_db | gzip > "$TRABAJO/postgres.sql.gz"

docker compose exec -T influxdb rm -rf /tmp/influx-backup
docker compose exec -T influxdb influxd backup -portable -database conluz_db /tmp/influx-backup >/dev/null
docker cp conluz-influx:/tmp/influx-backup "$TRABAJO/influxdb"
docker compose exec -T influxdb rm -rf /tmp/influx-backup

cp .env docker-compose.yml conluz-postgres-init.sh conluz-influxdb-init.sh COMO-ARRANCAR.md "$TRABAJO/"

restic backup "$TRABAJO" --tag conluz --host "$(hostname)" --quiet
restic forget --keep-daily 7 --keep-weekly 4 --keep-monthly 6 --prune --quiet
```

- `pg_dump` **through `docker compose exec`** writes the dump into the temporary directory on the host, so
  restic reads a file and not a live database.
- The temporary directory is created with `umask 077` and removed by the `trap` even when the script fails:
  it holds a copy of `.env`, and a copy of `.env` left in `/tmp` is a leaked credential.
- The `influxd` container is `conluz-influx`; adjust the name if the compose names it differently.
- `forget --prune` is what keeps the repository from growing forever; run it inside the same script so
  there is no second job to forget.

## 4. The schedule

`/etc/systemd/system/conluz-backup.service`:

```ini
[Unit]
Description=Conluz backup (restic)
After=docker.service
Requires=docker.service

[Service]
Type=oneshot
Environment=HOME=/root
ExecStart=/usr/local/sbin/conluz-backup.sh
Nice=10
```

`/etc/systemd/system/conluz-backup.timer`:

```ini
[Unit]
Description=Daily Conluz backup

[Timer]
OnCalendar=*-*-* 03:30:00
Persistent=true
RandomizedDelaySec=600

[Install]
WantedBy=timers.target
```

```bash
systemctl daemon-reload && systemctl enable --now conluz-backup.timer
systemctl list-timers conluz-backup.timer
```

- `Persistent=true` runs the missed backup after a reboot instead of waiting for the next day.
- `Environment=HOME=/root` is not decorative: a service without `HOME` makes restic print
  `unable to open cache: … neither $XDG_CACHE_HOME nor $HOME are defined` on every run.
- A oneshot service cannot overlap itself, but a **manual** run next to the timer can: restic takes a lock
  and the second process fails with `repository is already locked by PID …`. `restic unlock` clears it when
  no other process is running.

## 5. Restore

Restore into a scratch directory, never over the live data, and check the dump by loading it into a
throwaway database:

```bash
set -a; . /etc/conluz-backup/restic.env; set +a
restic restore latest --target /tmp/restore-test
RUTA=$(find /tmp/restore-test -name postgres.sql.gz | head -1)

docker compose exec -T postgres psql -U conluz_root -d postgres -c 'CREATE DATABASE conluz_restore_test;'
gunzip -c "$RUTA" | docker compose exec -T postgres psql -U conluz_root -d conluz_restore_test >/dev/null
docker compose exec -T postgres psql -U conluz_root -d conluz_restore_test -tAc \
  "select count(*) from information_schema.tables where table_schema='public'"
docker compose exec -T postgres psql -U conluz_root -d conluz_restore_test -tAc "select code from communities"
```

What this returned on the instance it was written on: `24` tables, the users, and the communities
`DEFAULT, DEMO-001, LCC` — the same list as the live database. The snapshot itself was 11 entries, 29.8 KiB.

To restore for real, with the stack down:

```bash
cd /srv/apps/conluz && docker compose down
# PostgreSQL: drop and recreate the database, then load the dump
docker compose up -d postgres && sleep 5
docker compose exec -T postgres psql -U conluz_root -d postgres -c 'DROP DATABASE conluz_db;'
docker compose exec -T postgres psql -U conluz_root -d postgres -c 'CREATE DATABASE conluz_db OWNER conluz;'
gunzip -c "$RUTA" | docker compose exec -T postgres psql -U conluz_root -d conluz_db
# InfluxDB: restore the portable copy into /var/lib/influxdb before starting it again
docker compose up -d
```

Restore the `.env` from the same snapshot **before** starting the application: the JWT key in it is what
makes the existing sessions and tokens valid, and the database passwords are what the application needs to
connect.

## 6. Upgrading, and coming back

```bash
cd /srv/apps/conluz
# 1. a snapshot taken now, by hand
systemctl start conluz-backup.service
# 2. the new tag, in docker-compose.yml, then
docker compose pull && docker compose up -d
# 3. Liquibase migrates on start; check the version and health
curl -sS https://api.example.com/api/v1/info
```

Going back is the previous tag **and** the snapshot taken in step 1: a downgrade without the dump is not a
rollback, because the new release has already migrated the schema. Keep the last two images pulled so the
tag is on disk when the network is not.

## 7. Integrating with Komodo

The backup runs from systemd, so it does not *need* an orchestrator. Komodo adds three things an operator
ends up wanting:

| What | How, once the Conluz host is a server in Komodo |
|---|---|
| Trigger it by hand | a **Procedure** whose step is a command on that server: `systemctl start conluz-backup.service` |
| See whether it ran | the procedure result, or an **Alerter** subscribed to procedure failures |
| Keep the schedule in one place | a schedule on the procedure, and the systemd timer disabled |

The step that is missing is the first one: **Komodo manages servers that run its Peripheral agent**, so
the Conluz host has to be onboarded (agent container + onboarding key) before it appears in the UI. That is a
change on the mail server, not on this application, so it is left as a decision for whoever operates it —
today the timer on the server does the work and `systemctl status conluz-backup.service` is the check.

## 8. Verifying the layer from scratch

```bash
systemctl list-timers conluz-backup.timer                 # next run scheduled
systemctl start conluz-backup.service && systemctl is-active conluz-backup.service   # inactive = finished
set -a; . /etc/conluz-backup/restic.env; set +a
restic snapshots                                          # one per day, tagged conluz
restic check                                              # the repository is consistent
```

`restic check` reading the whole repository is the cheap insurance that the objects are all there; run it
after the first backup and whenever the storage changes behind your feet.
