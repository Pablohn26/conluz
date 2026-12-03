# Deploying Conluz

Everything an operator needs to take Conluz from a Linux server and a domain to a community that can be
worked with. Written and checked against real deployments, and split by layer so each part can be read —
or reviewed — on its own.

**The installation assumes two things**, and takes them as the starting point rather than as something to
add later: a **domain** with the web client served from it, and an **SMTP server**. That is the shape of a
real deployment: `example.com` for the platform, `mail.example.com` for the mail server.

## The layers, in the order they are needed

| # | Layer | Read it when |
|---|---|---|
| 1 | [proxy.md](proxy.md) | you are deciding where each process listens, what terminates TLS, and how the application learns who is calling |
| 2 | [database.md](database.md) | you are creating the two stores, or upgrading one that has been running |
| 3 | [first-run.md](first-run.md) | the stack is up and the database is empty: the first account, the community, its administrator and its members |
| 4 | [email.md](email.md) | before the first invitation — without a mail server there is no way to create a community administrator |
| 5 | [operations.md](operations.md) | the instance is working and has to stay that way: backup, restore, upgrade |

The two files next to them are the ones an operator copies and edits:

- [Caddyfile.example](Caddyfile.example) — the two site blocks, ready to paste into `/etc/caddy/Caddyfile`.
- [docker-compose.example.yml](docker-compose.example.yml) — the four services, with the databases
  unpublished, the application behind the proxy and the healthchecks that hold it until they answer.

## What each layer answers

**Proxy.** Which container publishes which port, why the databases publish none, how Caddy obtains and
renews the certificates, and `CONLUZ_TRUSTED_PROXIES` — the setting that decides whether the login
throttle and the authentication log see the real client address or the network gateway.

**Database.** PostgreSQL for the records, InfluxDB for the time series. The schema is applied by Liquibase
on start, so there is nothing to import; the layer covers the credentials, the retention policies, and
what an upgrade does to a database that has been running — including the changesets that once left the
integrations silently disabled.

**First run.** `/api/v1/init` once, then the community, then its administrator, which exists only by
invitation, and its members. With the points where an operator stops today, the message each one returns
and how to get past it.

**Email.** What the server has to offer, the two transports (STARTTLS on 587, implicit TLS on 465), and
the settings for Mailu, Stalwart, Gmail, Microsoft 365 and personal Outlook/Hotmail — the last one cannot
be used at all.

**Operations.** A daily restic snapshot of the database, the time series and the deployment configuration,
the restore that was actually run against it, and the upgrade with its way back.

## The short version

```bash
# 1. the proxy terminates TLS, the application speaks HTTP behind it
#    (see proxy.md for the compose and the Caddyfile)

# 2. the stores, created with generated passwords, and the schema by the application
docker compose up -d && docker compose logs -f conluz | grep -i 'Update has been successful'

# 3. the first account, and a community (see first-run.md)
curl -sS -X POST https://api.example.com/api/v1/init -H 'Content-Type: application/json' \
  -d '{"defaultAdminUser":{"personalId":"12345678Z","password":"…","fullName":"Operator","email":"operator@example.com"}}'

# 4. an administrator of the community, by invitation (see email.md for the SMTP settings)
# 5. a backup, and a restore you have tried (see operations.md)
```

## Keeping it alive

- **Pin exact image tags.** `ghcr.io/lucoenergia/conluz:<tag>` and `ghcr.io/lucoenergia/conluz-web:<tag>`;
  `latest` exists and is not what a deployment should run.
- **Read the release notes before an upgrade.** A release that needs a manual step marks it there.
- **Back up before every upgrade** and keep the previous tag pulled: going back is the old image plus the
  dump.
