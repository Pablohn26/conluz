# Deploying Conluz for an energy community

This guide takes a blank Linux server and a domain you control to a running Conluz instance: the API,
the web client, its two databases — PostgreSQL for the records and InfluxDB for the time series — and
HTTPS in front, with **Caddy** as the reverse proxy.

It is written for the operator, not for a contributor: every command can be pasted, every value that
must be replaced is written `example.com`, and each step ends with something to check. Everything here
was executed against a real deployment while it was written; where a check has an expected output, the
output is quoted.

Two repositories make up the platform:

| Repository | What it is | Image |
|---|---|---|
| `lucoenergia/conluz` | The API (Java 17, Spring Boot) | `ghcr.io/lucoenergia/conluz:<tag>` |
| `lucoenergia/conluz-web` | The web client (React, served by nginx) | `ghcr.io/lucoenergia/conluz-web:<tag>` |

Both images are public: no registry login is needed to pull them. Tags are release tags (`1.0.304`),
and `latest` exists but is not what a deployment should pin.

---

## 1. Architecture

Two names, one server, one TLS terminator:

```
                    Internet
                       │  443
                ┌──────▼───────┐
                │    Caddy     │  terminates TLS for both names
                └──┬────────┬──┘
      app.example.com      api.example.com
           │                    │
   127.0.0.1:8846        127.0.0.1:8845
           │                    │
   ┌───────▼──────┐      ┌──────▼───────┐        docker network (fixed subnet)
   │ conluz-web   │      │   conluz     │
   │ nginx + SPA  │      │ Spring Boot  │
   └──────────────┘      └───┬──────┬───┘
                             │      │
                    ┌────────▼──┐ ┌─▼─────────┐
                    │ postgres  │ │ influxdb  │   no published ports
                    └───────────┘ └───────────┘
```

Decisions this guide makes, and why:

- **The API never terminates TLS itself.** It listens on plain HTTP on port 8443
  (`server.ssl.enabled=false` in `application.properties`); the certificate belongs to the proxy.
- **Neither database publishes a port.** They are reachable only from the application, over the
  compose network.
- **The web client is an nginx serving static files.** The URL it calls is substituted into its
  bundle **when the container starts**, so one image serves any domain (see §7).
- **The front and the API are two names of the same domain.** Different origins, so the API must be
  told which origins it accepts: that is `CONLUZ_ALLOWED_ORIGINS`, and it is the most common cause of
  a deployment that renders a login page where the button does nothing (§6).

Minimum resources, as measured on a small instance with two databases and no data yet: about **520 MB
of RAM** (415 MB for the API, 66 MB for PostgreSQL, 23 MB for InfluxDB, 15 MB for the front). One vCPU
and 2 GB of RAM are enough to run it; leave 3 GB if the community will hold many supplies or long
history.

---

## 2. DNS

Point both names at the server's public IP **before** starting Caddy: the ACME challenge is answered
over HTTP by the name the certificate is requested for, and each failed attempt spends the
per-hostname quota.

```
api.example.com.   A   203.0.113.10
app.example.com.   A   203.0.113.10
```

Check from outside the server, not from itself:

```bash
dig +short api.example.com app.example.com
```

If your DNS provider offers a wildcard (`*.example.com`), it covers both names and any future one.

---

## 3. Directory and secrets

Everything lives in one directory, so a backup is one `rsync`:

```bash
install -d -m 750 /srv/apps/conluz/datos/postgres /srv/apps/conluz/datos/influxdb
cd /srv/apps/conluz
```

Create `.env` (mode `600`) with the secrets. Generate each value; never type one by hand, and never
commit this file:

```bash
umask 077
cat > .env <<EOF
POSTGRES_PASSWORD=$(openssl rand -hex 24)
CONLUZ_DB_PASSWORD=$(openssl rand -hex 24)
INFLUXDB_ADMIN_PASSWORD=$(openssl rand -hex 24)
CONLUZ_INFLUX_PASSWORD=$(openssl rand -hex 24)
CONLUZ_JWT_SECRET_KEY=$(openssl rand -base64 45 | tr -d '\n')
EOF
```

`CONLUZ_JWT_SECRET_KEY` must be at least 256 bits and compatible with HMAC-SHA. A base64 of 45 bytes
is 60 characters, which is comfortably above it. Rotating it logs every user out (tokens are signed
with it); nothing else breaks.

> **Single-quote any value that may contain `$`.** Docker Compose interpolates `${VAR}` in `.env`
> files, so a password like `pa$sword` reaches the container as `pasword` — two characters shorter,
> and the only symptom is an authentication failure much later, at the first email. Quote it
> (`CONLUZ_MAIL_PASSWORD='pa$sword'`): inside single quotes Compose takes the value literally. The
> lengths below are the quickest check that a secret arrived whole:
>
> ```bash
> docker exec conluz sh -c 'printf %s "$CONLUZ_MAIL_PASSWORD" | wc -c'
> ```

Two credentials, two roles, in both databases: the application never uses the administrative user.

| Purpose | User | Where its password lives |
|---|---|---|
| PostgreSQL superuser, used only to create the schema | `POSTGRES_USER` | `.env` |
| Application role in PostgreSQL | `conluz` | `.env` (`CONLUZ_DB_PASSWORD`) |
| InfluxDB admin, used only to create the database | `INFLUXDB_ADMIN_USER` | `.env` |
| Application user in InfluxDB | `conluz` | `.env` (`CONLUZ_INFLUX_PASSWORD`) |

The reference scripts in `deploy/` of the project create the application role with the literal
password `blank` and an extra `conluz_db_test` database. **Do not ship that to a server you care
about.** The two scripts below are the production version.

`conluz-postgres-init.sh`:

```bash
#!/bin/bash
set -e
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<-EOSQL
  CREATE ROLE conluz LOGIN PASSWORD '${CONLUZ_DB_PASSWORD}';
  CREATE DATABASE conluz_db OWNER conluz;
EOSQL
```

`conluz-influxdb-init.sh`:

```bash
#!/bin/bash
set -e
influxadmin() {
  influx -username "${INFLUXDB_ADMIN_USER}" -password "${INFLUXDB_ADMIN_PASSWORD}" -execute "$1"
}
influxadmin "CREATE DATABASE conluz_db"
influxadmin "CREATE USER ${CONLUZ_INFLUX_USER} WITH PASSWORD '${CONLUZ_INFLUX_PASSWORD}'"
influxadmin "GRANT ALL ON conluz_db TO ${CONLUZ_INFLUX_USER}"
influxadmin "CREATE RETENTION POLICY one_month ON conluz_db DURATION 30d REPLICATION 1"
influxadmin "CREATE RETENTION POLICY one_year ON conluz_db DURATION 365d REPLICATION 1"
influxadmin "CREATE RETENTION POLICY forever ON conluz_db DURATION INF REPLICATION 1 DEFAULT"
```

Both run **only on the first start**, when the data directory is empty. If you change the `.env`
afterwards, the databases keep the password they were created with.

---

## 4. The compose file

`docker-compose.yml`, next to `.env` (a copy with placeholders is in
`docs/ops/deployment/docker-compose.example.yml`):

```yaml
name: conluz

services:

  postgres:
    image: postgres:16
    container_name: conluz-db
    restart: unless-stopped
    environment:
      POSTGRES_USER: conluz_root
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
      POSTGRES_DB: postgres
      CONLUZ_DB_PASSWORD: ${CONLUZ_DB_PASSWORD}
    volumes:
      - ./datos/postgres:/var/lib/postgresql/data
      - ./conluz-postgres-init.sh:/docker-entrypoint-initdb.d/10-conluz.sh:ro
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d postgres"]
      interval: 10s
      timeout: 5s
      retries: 15
    mem_limit: 768m
    networks: [conluz_net]

  influxdb:
    image: influxdb:1.8
    container_name: conluz-influx
    restart: unless-stopped
    environment:
      INFLUXDB_HTTP_AUTH_ENABLED: "true"
      INFLUXDB_ADMIN_USER: conluz_root
      INFLUXDB_ADMIN_PASSWORD: ${INFLUXDB_ADMIN_PASSWORD}
      CONLUZ_INFLUX_USER: conluz
      CONLUZ_INFLUX_PASSWORD: ${CONLUZ_INFLUX_PASSWORD}
    volumes:
      - ./datos/influxdb:/var/lib/influxdb
      - ./conluz-influxdb-init.sh:/docker-entrypoint-initdb.d/10-conluz.sh:ro
    healthcheck:
      test: ["CMD-SHELL", "influx -username \"$${INFLUXDB_ADMIN_USER}\" -password \"$${INFLUXDB_ADMIN_PASSWORD}\" -execute 'SHOW DATABASES' > /dev/null 2>&1"]
      interval: 10s
      timeout: 5s
      retries: 15
    mem_limit: 512m
    networks: [conluz_net]

  conluz:
    image: ghcr.io/lucoenergia/conluz:1.0.304        # pin an exact release
    container_name: conluz
    restart: unless-stopped
    depends_on:
      postgres: {condition: service_healthy}
      influxdb: {condition: service_healthy}
    ports:
      - "127.0.0.1:8845:8443"                        # HTTP inside; TLS is Caddy's job
    environment:
      CONLUZ_JWT_SECRET_KEY: ${CONLUZ_JWT_SECRET_KEY}
      CONLUZ_ALLOWED_ORIGINS: https://app.example.com
      CONLUZ_PUBLIC_WEB_URL: https://app.example.com
      CONLUZ_TRUSTED_PROXIES: '172.32.0.1'           # see §6, do not guess it
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/conluz_db
      SPRING_DATASOURCE_USERNAME: conluz
      SPRING_DATASOURCE_PASSWORD: ${CONLUZ_DB_PASSWORD}
      SPRING_INFLUXDB_URL: http://influxdb:8086
      SPRING_INFLUXDB_DATABASE: conluz_db
      SPRING_INFLUXDB_USERNAME: conluz
      SPRING_INFLUXDB_PASSWORD: ${CONLUZ_INFLUX_PASSWORD}
      JAVA_TOOL_OPTIONS: -XX:MaxRAMPercentage=70 -XX:+UseSerialGC
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://127.0.0.1:8443/actuator/health | grep -q '\"status\":\"UP\"'"]
      interval: 15s
      timeout: 5s
      retries: 20
      start_period: 90s
    mem_limit: 1g
    networks: [conluz_net]

  conluzweb:
    image: ghcr.io/lucoenergia/conluz-web:1.0.139      # pin an exact release
    container_name: conluz-web
    restart: unless-stopped
    depends_on: [conluz]
    ports:
      - "127.0.0.1:8846:80"
    environment:
      CONLUZ_API_URL: https://api.example.com          # substituted at container start (§7)
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://127.0.0.1:80/ > /dev/null"]
      interval: 15s
      timeout: 5s
      retries: 10
    mem_limit: 96m
    networks: [conluz_net]

networks:
  conluz_net:
    driver: bridge
    ipam:
      config:
        - subnet: 172.32.0.0/24
```

The **fixed subnet** is not decoration: `CONLUZ_TRUSTED_PROXIES` is matched against the address the
application sees for its direct peer, and with Docker that is the network's gateway, not `127.0.0.1`.
Fix the subnet once so the value cannot drift, and pick one Docker is not already using — 172.17 to
172.31 are handed out in order by default, so `docker network inspect` before choosing. Number
exhausted means the same error every time:

```
failed to create network conluz_conluz_net: Pool overlaps with other one on this address space
```

Check the file before starting anything:

```bash
docker compose config --quiet && echo "compose is valid"
```

---

## 5. Caddy

Caddy obtains and renews the certificates by itself, so there is no certbot and no renewal timer to
forget. Install it from the official repository and replace `/etc/caddy/Caddyfile`:

```caddyfile
app.example.com {
	encode zstd gzip
	header {
		X-Content-Type-Options nosniff
		Referrer-Policy no-referrer
		X-Robots-Tag "noindex, nofollow"
		-Server
	}
	@assets path /assets/*
	header @assets Cache-Control "public, max-age=31536000, immutable"
	reverse_proxy 127.0.0.1:8846
}

api.example.com {
	encode zstd gzip
	header {
		X-Content-Type-Options nosniff
		Referrer-Policy no-referrer
		X-Robots-Tag "noindex, nofollow"
		-Server
	}
	reverse_proxy 127.0.0.1:8845
}
```

- The `@assets` block is safe because Vite puts a content hash in every file name under `/assets/`.
  If the client is ever configured without hashes, drop it.
- `X-Robots-Tag: noindex` keeps a member-facing application out of search engines. Remove it only if
  the instance is meant to be found.
- Caddy adds `X-Forwarded-For` with the real client address, and honours a client-provided one only
  from a trusted proxy. The application then uses it **only if the peer matches
  `CONLUZ_TRUSTED_PROXIES`** — next section.

Validate before reloading, always:

```bash
cp /etc/caddy/Caddyfile /tmp/Caddyfile.nuevo        # edit the copy
caddy validate --config /tmp/Caddyfile.nuevo --adapter caddyfile
install -m 644 /tmp/Caddyfile.nuevo /etc/caddy/Caddyfile && systemctl reload caddy
```

A `Caddyfile` with a stray brace does not fail alone: **every site on the server goes down with it**.

---

## 6. The two settings that break a first deployment

### 6.1 `CONLUZ_ALLOWED_ORIGINS` — the browser's permission

The web client and the API are different origins. Without this setting the API answers `403` to every
preflight and the login button does nothing, with no visible error. The property defaults to
`http://localhost:3001`, the development server, so **a deployment must set it**.

```yaml
CONLUZ_ALLOWED_ORIGINS: https://app.example.com
```

A comma-separated list, and each entry may use `*` for a subdomain or a port:

| Value | Accepts |
|---|---|
| `https://app.example.com` | exactly that origin |
| `https://*.example.com` | every `https://` subdomain of `example.com` |
| `https://app.example.com,https://admin.example.com` | those two |
| `http://localhost:*` | the local development ports |

Exact origins and patterns cannot be mixed: as soon as one entry has a `*`, **every** entry is
treated as a pattern. Credentials are allowed with patterns too, and Spring echoes back the concrete
origin the browser sent.

Verify with a real preflight, not by reading the configuration:

```bash
curl -sS -o /dev/null -D - -X OPTIONS https://api.example.com/api/v1/login \
  -H 'Origin: https://app.example.com' \
  -H 'Access-Control-Request-Method: POST' \
  -H 'Access-Control-Request-Headers: content-type' | grep -i '^access-control'
```

Expected, with the exact origin echoed:

```
access-control-allow-credentials: true
access-control-allow-headers: content-type
access-control-allow-methods: GET,POST,PUT,DELETE,OPTIONS,HEAD,TRACE
access-control-allow-origin: https://app.example.com
access-control-expose-headers: Content-Disposition
```

If the origin is missing from the answer, the browser blocks the call. If a wildcard entry was used,
repeat with a subdomain that must **not** be accepted and confirm it comes back without the header.

### 6.2 `CONLUZ_TRUSTED_PROXIES` — who may speak for the client

The address the application throttles logins by and writes in the authentication log comes from
`X-Forwarded-For`, and it is honoured only when the **direct peer** matches this setting. The value is
a Java regular expression matched against the peer's address, which is `172.32.0.1` — the gateway of
the compose network — because the connection arrives through the published port on `127.0.0.1`.

Leave it empty (the default) and every request is attributed to the gateway: **one attacker locks out
everybody**, because all users share one address. Get it wrong in the other direction — too broad a
pattern — and a client can choose the address it is throttled and logged under.

Find it instead of assuming it:

```bash
docker network inspect conluz_conluz_net --format '{{(index .IPAM.Config 0).Gateway}}'
```

And prove it with a failed login, which the application logs with the address it resolved:

```bash
curl -sS -o /dev/null -X POST https://api.example.com/api/v1/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"00000000T","password":"this-is-not-the-password"}'

docker logs conluz 2>&1 | grep 'Failed login' | tail -1
```

The line names the address of the machine that made the request:

```
WARN ... AuthenticationThrottleServiceImpl - Failed login: account=***00T, ip=198.51.100.7, reason=BAD_CREDENTIALS
```

If it shows `172.32.0.1` instead, the pattern does not match and the setting is doing nothing.

---

## 7. The web client's API URL

The web image is built once and deployed anywhere: the bundle carries the literal string
`CONLUZ_API_URL`, and an entrypoint script replaces it in the served files when the container starts.
That is why `CONLUZ_API_URL` is a **runtime** variable of the `conluzweb` service and not a build
argument.

Consequences worth knowing:

- Changing `CONLUZ_API_URL` requires recreating the container (`docker compose up -d
  --force-recreate conluzweb`), not rebuilding the image.
- The value is written into the files by a `sed` with `|` as separator: a URL containing `|` breaks it.
  Ordinary URLs are fine.
- Verify the substitution after a deploy, because a leftover literal means the browser calls a name
  that does not exist:

```bash
curl -s https://app.example.com/ | grep -o '/assets/index-[^"]*\.js' | head -1   # note the file name
curl -s https://app.example.com/assets/index-XXXX.js | grep -c 'api.example.com' # expect >= 1
curl -s https://app.example.com/assets/index-XXXX.js | grep -c 'CONLUZ_API_URL'  # expect 0
```

`CONLUZ_APP_VERSION` and `CONLUZ_SHELLY_ENABLED` are different: they are **build-time** and inlined by
Vite. Setting them on a running container changes nothing.

---

## 8. First start

```bash
cd /srv/apps/conluz
docker compose up -d
docker compose ps
```

Expect four services. The API takes 20–40 s; PostgreSQL and InfluxDB must be `healthy` before it
starts, because the compose file waits for them.

```bash
docker compose logs -f conluz
```

The first start applies the whole schema with Liquibase. That is normal and is the only migration
step: there is no manual SQL and no seed script.

Checks:

```bash
curl -sS https://api.example.com/actuator/health          # {"status":"UP",...}
curl -sS https://api.example.com/api/v1/info              # {"version":"1.0.304"}
curl -sS -o /dev/null -w '%{http_code}\n' https://app.example.com/   # 200
```

Swagger UI, which is public and useful to confirm the deployment before any data exists:
`https://api.example.com/api-docs/swagger-ui.html`, JSON at `/api-docs`.

> **The first `curl` to a new Caddy block can fail with `tlsv1 alert internal error`.** Caddy is
> obtaining the certificate at that moment. Wait a few seconds and repeat; `journalctl -u caddy |
> grep 'certificate obtained'` says when it is done. If the block was loaded while the name did not
> resolve yet, Caddy gives up and does not retry: `systemctl restart caddy`.

---

## 9. The first account, and why it needs email

There is no user list to seed: the instance is bootstrapped through one public endpoint that works
**once**.

```bash
curl -sS -X POST https://api.example.com/api/v1/init \
  -H 'Content-Type: application/json' \
  -d '{
        "defaultAdminUser": {
          "personalId": "00000000T",
          "password": "a password of 10 to 64 characters",
          "fullName": "Operator of the instance",
          "email": "operator@example.com",
          "address": ""
        }
      }'
```

The personal ID is the login username; it is normalised (dots, hyphens and spaces removed, letters
upper-cased). The password is 10 to 64 code points and is checked against a bundled list of breached
passwords, so an obvious one is refused. A second call returns `403` — store the password where the
operator can find it, because there is no "I forgot it" until email works.

Log in:

```bash
curl -sS -X POST https://api.example.com/api/v1/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"00000000T","password":"..."}'      # -> {"token":"eyJ..."}
```

Export the token and use it as `Authorization: Bearer <token>`.

### 9.1 The default admin administers the platform, not the community

This is the point where a first deployment usually stalls. `POST /api/v1/init` creates a **platform
admin**: it can create communities, but it cannot register members, supplies or plants. Those belong
to the community's own administrators, and a community admin exists only by invitation:

1. The platform admin creates the community:

   ```bash
   curl -sS -X POST https://api.example.com/api/v1/communities \
     -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"name":"Energy community of Example","code":"EXAMPLE-001"}'
   ```

2. It invites someone as that community's administrator. **This sends an email**:

   ```bash
   curl -sS -X POST https://api.example.com/api/v1/communities/$COMMUNITY_ID/admins/invite \
     -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"personalId":"12345678Z","fullName":"Community admin","contactEmail":"admin@example.com"}'
   ```

   With email disabled or misconfigured this answers `503` and nothing is created — which is why §10
   comes before this step in practice.

3. The invited person opens the link in the mail
   (`https://app.example.com/accept-invitation#<token>`) and accepts it. Through the API, the same
   thing:

   ```bash
   curl -sS -X POST https://api.example.com/api/v1/invitations/accept \
     -H 'Content-Type: application/json' \
     -d '{"token":"<everything after the #>","newPassword":"...","confirmationCode":null}'
   ```

   The token is valid seven days and only once. A platform-admin invitation additionally requires a
   confirmation code given **out of band**, never by email.

4. From then on, the community admin logs in and does the real work: members, supplies, plants,
   sharing agreements, Datadis and Huawei credentials.

### 9.2 What the community admin does next

| Step | Endpoint |
|---|---|
| Register a member | `POST /api/v1/communities/{id}/memberships/register` |
| Invite that member to accept (sends email) | `POST /api/v1/communities/{id}/memberships/{userId}/invite` |
| Import members from a CSV | `POST /api/v1/communities/{id}/memberships/import` |
| Store the Datadis credentials | `PUT /api/v1/communities/{id}/config/datadis` |
| Enable them | `POST /api/v1/communities/{id}/config/datadis/enable` |
| Create a supply point | `POST /api/v1/communities/{id}/supplies` |
| Create the production plant | `POST /api/v1/communities/{id}/plants` |
| Store the inverter (Huawei) credentials | `PUT /api/v1/plants/{plantId}/config/huawei` |
| Synchronise consumption | `POST /api/v1/communities/{id}/consumption/datadis/sync` |
| Synchronise prices (OMIE) | `POST /api/v1/prices/sync` (platform admin) |

The passwords of Datadis and Huawei are **write-only**: no endpoint returns them, and a write that
omits the field keeps the stored one.

A member's invitation needs the **user id**, which is not the id of the membership:
`GET /api/v1/communities/{id}/memberships` returns both (`id` and `user.id`).

### 9.3 A sanity check of the whole chain

What a working instance answers, in order, with the demo values of this guide:

```
POST /api/v1/init                        200
POST /api/v1/login                       200  {"token":…}
POST /api/v1/communities                 200  {"code":"EXAMPLE-001",…}
POST /api/v1/communities/{id}/admins/invite     200
POST /api/v1/invitations/accept          204
POST /api/v1/login        (community admin) 200
POST /api/v1/communities/{id}/memberships/register  200
POST /api/v1/communities/{id}/memberships/{userId}/invite  200
```

---

## 10. Email

Email is not optional in practice: **invitations and password recovery are sent by email only**. With
it disabled the application runs, but the invitation endpoint answers `503` and a member who forgets
the password cannot recover it — the operator has to intervene.

| Variable | Meaning |
|---|---|
| `CONLUZ_MAIL_ENABLED` | `true` to send anything. `false` opens no connection and only logs the kind of email |
| `CONLUZ_MAIL_HOST` | SMTP server |
| `CONLUZ_MAIL_PORT` | 587 (submission, STARTTLS) or 465 (implicit TLS) |
| `CONLUZ_MAIL_USERNAME` / `CONLUZ_MAIL_PASSWORD` | Leave the username empty for a server that needs no authentication |
| `CONLUZ_MAIL_FROM_ADDRESS` | The `From:` address. Use the authenticated mailbox: a mismatch gets the message rejected or marked as spam |
| `CONLUZ_MAIL_FROM_NAME` | Display name; accents are fine |
| `CONLUZ_MAIL_STARTTLS` | Default `true`, and then a server that does not offer STARTTLS is **refused** rather than sent the credentials in clear |
| `CONLUZ_MAIL_SSL` | Default `false`. `true` wraps the connection in TLS from the first byte (implicit TLS, typically 465) and disables STARTTLS |

### 10.1 A 587 submission server

```yaml
CONLUZ_MAIL_ENABLED: "true"
CONLUZ_MAIL_HOST: smtp.example.com
CONLUZ_MAIL_PORT: "587"
CONLUZ_MAIL_STARTTLS: "true"
CONLUZ_MAIL_SSL: "false"
CONLUZ_MAIL_USERNAME: no-reply@example.com
CONLUZ_MAIL_PASSWORD: ${MAIL_PASSWORD}
CONLUZ_MAIL_FROM_ADDRESS: no-reply@example.com
CONLUZ_MAIL_FROM_NAME: Conluz
```

### 10.2 A server that only offers SMTPS (465), such as Mailu

Some servers publish port 465 and nothing usable on 587. Mailu is one: its front has SMTPS on 465 and
SMTP on 25 (no authentication), and no submission service at all — a `587` in the compose file does
not mean something listens there, it only means Docker forwards to a closed port. The symptom is a
connection refused that looks like a firewall problem.

```yaml
CONLUZ_MAIL_ENABLED: "true"
CONLUZ_MAIL_HOST: mail.example.com
CONLUZ_MAIL_PORT: "465"
CONLUZ_MAIL_SSL: "true"
CONLUZ_MAIL_STARTTLS: "false"
CONLUZ_MAIL_USERNAME: no-reply@example.com
CONLUZ_MAIL_PASSWORD: ${MAIL_PASSWORD}
CONLUZ_MAIL_FROM_ADDRESS: no-reply@example.com
CONLUZ_MAIL_FROM_NAME: Conluz
```

Verify the server before blaming the application — from the **host of the application**, not from your
laptop:

```bash
# 587 with STARTTLS
openssl s_client -connect smtp.example.com:587 -starttls smtp -quiet </dev/null | head -3

# 465, implicit TLS
openssl s_client -connect mail.example.com:465 -quiet </dev/null | head -3
```

Both must show the server greeting and `250-STARTTLS` (587) or a TLS handshake (465). Then a full
round trip with credentials, which proves authentication and delivery:

```bash
python3 - <<'PY'
import smtplib, ssl
s = smtplib.SMTP_SSL("mail.example.com", 465, context=ssl.create_default_context(), timeout=15)
s.login("no-reply@example.com", "the password")
s.sendmail("no-reply@example.com", ["no-reply@example.com"],
           "From: Conluz <no-reply@example.com>\r\nTo: no-reply@example.com\r\n"
           "Subject: conluz smtp test\r\n\r\nhello\r\n")
s.quit()
print("sent")
PY
```

On the receiving side, the server log says `status=sent`; the mailbox shows the message.

### 10.3 Both paths were tested end to end

Two real mail servers, one per protocol style, with the same application build:

| Server | Port and protocol | Result |
|---|---|---|
| Mailu | 465, implicit TLS (`CONLUZ_MAIL_SSL=true`, `CONLUZ_MAIL_STARTTLS=false`) | invitation delivered to the member's inbox |
| Stalwart | 587, STARTTLS (`CONLUZ_MAIL_SSL=false`, `CONLUZ_MAIL_STARTTLS=true`) | invitation delivered to the member's inbox |

Inviting a community admin sends two messages, an `INVITATION` and a `COMMUNITY_ADMIN_CHANGE` notice
to the existing admins, so a mailbox that receives both is a complete check.

Three traps that cost time, in order of how much they look like something else:

1. **`MailAuthenticationException` with credentials that work by hand.** Docker Compose interpolated a
   `$` in the password from `.env`; the container had a 22-character secret where Bitwarden had 24.
   Compare the length (§3), and single-quote the value.
2. **`SSLHandshakeException: certificate is not valid for '<domain>'`.** The certificate is issued for
   `mail.example.com` and the connection was made to `example.com`. `mail.smtp.ssl.checkserveridentity`
   is on, so the name must match: use the name on the certificate, not the apex domain.
3. **A `587` published in a compose file that nothing listens on.** Mailu publishes 587 in its compose
   file while its front has no submission service, so the port accepts the connection and the server
   never greets: a connection refused or a timeout that looks like a firewall. Check from the
   application's host with `openssl s_client -starttls smtp -connect host:587`, and if there is no
   greeting, the port is not the problem — the server does not offer it.

Finally, the end-to-end test that matters: invite a community admin (§9.1, step 2) and check the
invitation arrives, with the link `<web client>/accept-invitation#<token>`.

> `CONLUZ_PUBLIC_WEB_URL` is what the link is built on. Unset or invalid, **no invitation email is
> sent**: the request is answered as usual, a warning is logged, and the operator sees a mail that
> never arrives.

A password can also be changed by the administrator without email (`PUT /api/v1/users/current/password`
for one's own, the reset endpoints for someone else), which is the way back in if mail breaks.

---

## 11. Backups and restore

Two stores, two mechanisms. The relational one is a `pg_dump`; the time series is a directory (or an
`influxd backup`), and it is the one that grows.

```bash
install -d -m 750 /srv/backups/conluz
docker exec conluz-db pg_dump -U conluz_root -d conluz_db | gzip > /srv/backups/conluz/conluz_$(date +%F).sql.gz
docker run --rm -v /srv/apps/conluz/datos/influxdb:/data:ro -v /srv/backups/conluz:/backup alpine \
  tar czf /backup/influxdb_$(date +%F).tgz -C /data .
```

Restore, with the stack down so nothing writes while it happens:

```bash
docker compose down
gunzip -c /srv/backups/conluz/conluz_2026-12-03.sql.gz | \
  docker compose run --rm -T postgres psql -U conluz_root -d conluz_db
docker run --rm -v /srv/apps/conluz/datos/influxdb:/data -v /srv/backups/conluz:/backup alpine \
  sh -c 'rm -rf /data/* && tar xzf /backup/influxdb_2026-12-03.tgz -C /data'
docker compose up -d
```

A backup is not a backup until it has been restored once, into a database you can throw away.

---

## 12. Upgrading

```bash
cd /srv/apps/conluz
docker compose pull && docker compose up -d
```

Liquibase migrates the schema on start, so there is no separate migration command. Before upgrading,
read the release notes of every version between the one running and the new one: a release that needs
a manual step marks it in its notes (`breaking` label), and those notes are the only place it appears.

Rollback is the previous tag plus a restored database, in that order:

1. Set the previous tag in the compose file and `docker compose up -d`.
2. If the new release already migrated the schema, restore the dump taken before the upgrade. A
   downgrade without the dump is not a rollback.

Pin exact tags, keep the last two images pulled, and take a dump before every upgrade.

---

## 13. Troubleshooting

| Symptom | Cause | Check |
|---|---|---|
| `tlsv1 alert internal error` on the first request | Caddy is issuing the certificate | wait, retry; `journalctl -u caddy \| grep 'certificate obtained'` |
| Same error, permanently | the block was loaded while the name did not resolve | `systemctl restart caddy` |
| `Pool overlaps with other one on this address space` | another Docker network uses the subnet | `docker network inspect` each network; pick another /24 |
| Login page loads, the button does nothing | CORS: the origin is not allowed | preflight in §6.1 |
| A domain answers another site | `default_server`/catch-all block | check the `server_name`/site block of the proxy |
| `503` on inviting | email disabled or misconfigured | `docker logs conluz \| grep -i email`; §10 |
| `Email … not sent: MailAuthenticationException` | the password arrived mangled: compose interpolated a `$` | compare its length inside the container; single-quote it (§3) |
| `… certificate is not valid for '<domain>'` | the SMTP host name does not match the certificate | use the name on the certificate (§10.3) |
| Every user throttled at once | `CONLUZ_TRUSTED_PROXIES` does not match the peer | failed-login line in the log; §6.2 |
| Invitation email never arrives | `CONLUZ_PUBLIC_WEB_URL` unset, or SMTP refused | app log says why, one line per failure; no retries |
| `502` from the proxy | the container is not listening or is restarting | `docker compose ps`, `docker logs` |
| The API starts and dies immediately | PostgreSQL unreachable or wrong password | `docker logs conluz` shows the connection error |

---

## 14. Where this guide differs from the repository

Everything in this list was found deploying the platform; the first four are fixed here and in the
files next to this guide, the rest are decisions for the maintainer.

| # | Gap in the repository as found | Status here |
|---|---|---|
| 1 | `README.md` §Deployment orders `docker compose up -d` in `deploy/`, where the only file is `docker-compose.example.yml`, and a `.env` with just the JWT key although the compose needs the database settings too. It announces `https://localhost:8443`, but the application serves HTTP on 8443 | the README points here; §4 and §8 are the working sequence |
| 2 | `conluz.allowed.origins` is hard-coded to `http://localhost:3001` and appears in no `.env.example`. A real deployment with the client on a subdomain is blocked by CORS with no visible error | `CONLUZ_ALLOWED_ORIGINS` documented (§6.1) and the API accepts `*` patterns for subdomains |
| 3 | `deploy/conluz-postgres-init.sh` creates the application role with the password `blank` and a test database | production init script in §3 |
| 4 | No proxy, no TLS and no guidance on `CONLUZ_TRUSTED_PROXIES` when the proxy is not a container | §5 and §6.2, with Caddy |
| 5 | No first-run sequence: the platform admin cannot register members, and that is discovered after `init` | §9 |
| 6 | `deploy/.env.example` omits `CONLUZ_ALLOWED_ORIGINS`, `CONLUZ_MAIL_SSL` and the operator contact | added |
| 7 | Email is documented as STARTTLS only, and nothing says what breaks when it is off | §10, including implicit TLS and the `503` |
| 8 | Upgrades need the `Upgrade actions` of the private `conluz-infra` repository, invisible to anyone else | §12 states the rule; the specific actions are still private |
| 9 | The README claims the Apache 2 licence; `LICENSE` is AGPL-3.0 | **open** — see the section below |
| 10 | The image is pinned to `influxdb:1.8`, whose last release is 1.8.10 (2021); the v1 line itself continued (1.11, 1.12, 1.13 in 2026), so the deployment is on an old release of a live line. No version policy, and no healthchecks in the reference compose | healthchecks added here; the version is **open** |
| 11 | `conluz-web`'s README does not document `CONLUZ_API_URL` being substituted at runtime, nor `CONLUZ_APP_VERSION`, nor `CONLUZ_SHELLY_ENABLED` | fixed in that repository |
| 12 | The README links neither `docs/specs/`, nor the ADRs, nor the manuals | **open** — a maintainer decision |

---

## A decidir por Victor

Items below need a decision from the maintainer; they are not something an operator or a contributor
should settle alone.

1. **Licence.** `README.md` says Apache 2.0; the `LICENSE` file and the repository metadata say
   AGPL-3.0. Which one is intended? It matters for anyone deploying the platform as a service: AGPL
   §13 requires offering the source to the users of the network.
2. **InfluxDB 1.8.** The image is pinned to 1.8, last released in 2021, while the v1 line went on to 1.13
   in 2026. Is an upgrade within v1 (which keeps the schema and the client) planned, or a move to 3? And
   should the guide state a support window in the meantime?
3. **Version policy.** Releases are tagged on every merge (`1.0.304` at the time of writing) and
   `latest` is published too. Should operators be told a minimum supported version, or a cadence?
4. **`CONLUZ_TRUSTED_PROXIES` for a host proxy.** Should the application accept the loopback address
   (`127.0.0.1`) as a peer when it arrives through Docker's port publishing? Today the operator has to
   discover the bridge gateway. A documented default would remove a whole class of misconfiguration.
5. **Email without submission on 587.** Many self-hosted mail servers (Mailu among them) only offer
   implicit TLS on 465. Is `CONLUZ_MAIL_SSL` acceptable as a supported setting, or is an SMTP relay the
   preferred answer?
6. **A public entry point to the documentation.** `docs/specs/`, `docs/architecture/adr/` and the
   manuals are invisible from the README. Should it link them?
