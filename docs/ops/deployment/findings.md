# Findings: every defect found while deploying Conluz

One list, for the maintainer. Everything here was met while taking the platform from a clone to a
community that works — with a real domain, a real mail server, real Datadis data and a real backup — and
each entry says how it was reproduced, what it costs an operator, and what would remove it.

**Severity** is about an operator installing on a server, not about code quality:

- **Blocker** — the installation cannot be operated, or it is operated insecurely, until this is solved.
- **Serious** — it fails silently, or it fails in a way whose symptom points somewhere else.
- **Friction** — it costs an afternoon and should not.
- **Cosmetic** — wrong or missing text.

**Status**: `fixed` = there is a branch in this set that solves it; `documented` = it is written down where
an operator meets it; `open` = for you to decide.

| # | Sev. | Area | Finding | Status |
|---|---|---|---|---|
| 1 | Blocker | Email | Without SMTP there is no way to create a community administrator: `admins/invite` answers `503` and nothing is created | documented |
| 2 | Blocker | Data | The reference init script creates role `luz` with the literal password `blank`, plus an extra `conluz_db_test`, and the reference compose publishes `5432` | documented |
| 3 | Blocker | Security | The first account cannot be recovered: `/api/v1/init` runs once and recovery goes by email | open |
| 4 | Serious | Email | `CONLUZ_PUBLIC_WEB_URL` unset ⇒ invitation answers `200`, no mail is sent, and no log says why | documented |
| 5 | Serious | Email | No implicit TLS (SMTPS, 465) ⇒ Mailu and every provider that only offers 465 cannot be used | fixed |
| 6 | Serious | CORS | A front on any origin other than `http://localhost:3001` fails in the browser with no server-side trace | fixed |
| 7 | Serious | CORS | The wildcard did not cover subdomains: `https://*.example.com` rejected `https://app.example.com` | fixed |
| 8 | Serious | Data | An upgrade can leave the integrations disabled and pointing at a mock, silently: the platform runs and ingests nothing | documented |
| 9 | Serious | Data | A database migrated by 1.0.77 up to the fix **refuses to start** with a Liquibase checksum error | documented |
| 10 | Serious | Operations | There was no backup or restore story: the databases live in a volume next to the data they protect | fixed |
| 11 | Serious | Proxy | The reference compose has no healthchecks and `depends_on` without conditions: on first boot the API starts before the database and restarts in a loop | fixed |
| 12 | Serious | Proxy | Behind a reverse proxy the login throttle sees the proxy's address unless `CONLUZ_TRUSTED_PROXIES` is set, so one client can throttle everyone | fixed |
| 13 | Friction | API | Unsupported methods answer `400 … El método HTTP 'POST' no está soportado`, not `405` | documented |
| 14 | Friction | API | Inviting a user who already has an account answers `404 … no pertenece a la comunidad` if a person id is used: the endpoint wants the membership id | documented |
| 15 | Friction | API | Supplies and plants are created at `/api/v1/supplies` and `/api/v1/plants` — there is no POST under the community, and the community arrives inside the body | documented |
| 16 | Friction | API | The platform administrator cannot register members (`403`), which is right, but nothing says so at the point where the account is created | documented |
| 17 | Friction | Data | `base_url` for Datadis defaults to `http://localhost:5555` — a mock | fixed |
| 18 | Friction | Data | Datadis hourly sync warns `24 records …, 25 expected` on almost every day, which reads as a failure and is not | documented |
| 19 | Friction | Data | `influxdb:1.8` (last 1.8 release is 1.8.10, 2021) with no stated policy | documented |
| 20 | Friction | Installation | A `DEFAULT` community appears at bootstrap and there is no endpoint to delete a community | documented |
| 21 | Friction | Installation | The last administrator of a community cannot be removed (`403`): a test community cannot be cleaned up | documented |
| 22 | Friction | Email | No endpoint to test the SMTP settings: the only check is sending a real invitation | open |
| 23 | Friction | Web | Any `CONLUZ_*` variable set on the running container rewrites matching literals in the JS bundle (`env.sh`) | documented |
| 24 | Cosmetic | Docs | `README.md` says **Apache 2 License**; `LICENSE` and the repository metadata say **AGPL-3.0** | open |
| 25 | Cosmetic | Docs | The README "Getting started" does not mention the two databases, the JWT key beyond one line, or that email is required to operate | documented |

The layers behind each row: [first-run.md](first-run.md) (1, 3, 16, 20, 21), [email.md](email.md)
(1, 4, 5, 22), [database.md](database.md) (2, 8, 9, 17, 18, 19), [operations.md](operations.md) (10),
[proxy.md](proxy.md) (11, 12).

---

## 1. Without SMTP there is no community administrator

**Blocker · email.**

`POST /api/v1/communities/{id}/admins/invite` answers:

```
503 { "message": "Ahora mismo no es posible enviar invitaciones. Inténtalo más tarde." }
```

and creates nothing. There is no other path to a community administrator: `/init` creates the platform
administrator, and the platform administrator cannot manage a community (`403`, see 16). So an
installation that follows the README — email off by default — has a running platform that nobody can
operate.

*What would remove it:* nothing in the code, because it is by design. Naming the assumption where `/init`
is documented, and turning the `503` into a message that says what is missing (`email is not configured`),
would save the trip. This is why the whole deployment guide assumes a domain and an SMTP server from the
first line.

## 2. The reference database has a password everybody knows, on a published port

**Blocker · data.**

`deploy/conluz-postgres-init.sh`, mounted by `deploy/docker-compose.example.yml`, runs:

```sql
CREATE USER luz WITH PASSWORD 'blank';
```

and the compose publishes `5432:5432`. Any server that follows the reference has PostgreSQL reachable from
outside with a known password and a superuser role. The script also creates `conluz_db_test`, which has no
purpose in production.

*What would remove it:* a production-shaped init script next to the development one, and the port bound to
`127.0.0.1` in the example. The safe script is in [database.md](database.md) §3.

## 3. The first account cannot be recovered

**Blocker · security.**

`/api/v1/init` is accepted once. If the platform administrator's password is lost and email is off, there
is no recovery: no CLI, no reset endpoint, no documented procedure. With email on, the recovery flow
depends on the same SMTP that may be the thing that is broken.

*What would remove it:* a documented recovery path for the first account — a one-shot token in a file, or
an endpoint guarded by a secret on the host.

## 4. An invitation that returns 200 and sends nothing

**Serious · email.**

The invitation link is built from `CONLUZ_PUBLIC_WEB_URL`. When it is unset or malformed, the endpoint
still answers `200`; the log says `emails=0` inside an `INFO` line and the operator waits for a mail that
will never arrive. The symptom (nobody can accept) points at the mail server, which is innocent.

*What would remove it:* `400` when the link cannot be built, and a `WARN` that names the variable.

## 5. No implicit TLS: 465-only providers were impossible

**Serious · email.** Fixed in `feature/mail-implicit-tls`.

The mail client only did STARTTLS. Mailu — the most common self-hosted option — publishes 587 in its
compose but runs nothing behind it (its nginx only listens on 25), and offers 465. The result: the one
provider that was available could not be used, and the failure was `ConnectionRefusedError` on 587, which
looks like a network problem. A second server (Stalwart) worked on 587 and confirmed the diagnosis.

*Fix:* `CONLUZ_MAIL_SSL`, implicit TLS, with the two transports tested end to end (see
[email.md](email.md)).

## 6 and 7. CORS: a front on another origin, and the wildcard that did not cover subdomains

**Serious · CORS.** Fixed in `feature/cors-subdomain-origins`.

The allowed origin was the constant `http://localhost:3001`. In production the front is served from a
domain and the API from another: the browser blocks the preflight and the tab shows a failed request with
no trace in the server log. And when the pattern was made configurable, `https://*.example.com` did not
accept `https://app.example.com` for requests whose `Origin` had to be echoed.

*Fix:* `CONLUZ_ALLOWED_ORIGINS`, one origin per entry, `*` as a wildcard inside a host, and the resolved
`Access-Control-Allow-Origin` echoed per request, with tests.

## 8 and 9. What an upgrade does to a database that has been running

**Serious · data.**

Releases after 1.0.76 made Datadis, Huawei and Shelly configurable. The first changesets inserted rows with
`enabled = false` and `base_url = 'http://localhost:5555'`, so an upgraded installation kept starting,
kept running its jobs, and ingested nothing. The current changesets backfill the right values; a database
migrated by 1.0.77 **before** that fix cannot even start:

```
Validation Failed: 3 changesets check sum … was: 9:21f1b1… but is now: 9:253f3d…
```

The remedy is two SQL statements that clear the stored checksums, after which the changesets are not
re-applied — the backfill has to be done through the endpoints.

*What would remove it:* migration notes that say "this release changes stored behaviour" in the release,
not only in `docs/db/migrations/`.

## 10. No backup, and no restore anyone had tried

**Serious · operations.** Fixed in `docs/deployment-operations`.

The answer to "what happens if the server dies" was "the data is in `./datos`". The operations layer adds
a restic repository over S3 with a daily snapshot, retention, and a restore that was actually run: the
dump restored into a scratch database returns the same 24 tables and the same communities as production.

## 11 and 12. Behind a reverse proxy

**Serious · proxy.** Fixed in `docs/deployment-proxy`.

The reference compose has no healthchecks and `depends_on` without conditions: on a first boot the API
starts before PostgreSQL is ready, fails, and restarts until the database comes up — which looks like an
unstable application.

And the application sees the caller's address only if it trusts the proxy: without `CONLUZ_TRUSTED_PROXIES`
the login throttle and the authentication log see the docker gateway, so one client can throttle every
other client, and the audit log records `172.x.x.1` for everyone.

## 13 to 16. The API says the wrong thing, or says nothing

**Friction · API.**

- An unsupported method answers `400 … El método HTTP 'POST' no está soportado`. A client can act on
  `405`; on `400` it assumes its body is wrong and starts changing the payload. `GET /api/v1/init` and
  `POST /api/v1/communities/{id}/supplies` both do it.
- Inviting a member who already has an account returns
  `404 … El usuario con identificador '<uuid>' no pertenece a la comunidad` when a person id is used: the
  endpoint wants the **membership** id, which is a different field of the same response. The message names
  a user that does exist.
- Supplies and plants are created at `/api/v1/supplies` and `/api/v1/plants`, with the community inside the
  body (supplies) or implied by the supply code (plants). Nothing under `/communities/{id}` accepts a POST,
  which is where anyone would look first.
- The platform administrator gets `403` registering a member. Correct by design — the message does not say
  "this account administers the platform, not the community", so it reads as a bug.

## 17 to 19. Datadis and InfluxDB

**Friction · data.** (17 fixed in `docs/deployment-first-run`.)

- `base_url` defaults to `http://localhost:5555`, which is the mock used in development. A production
  installation that forgets to set it points at a service that does not exist.
- The daily sync logs, for nearly every day, `Datadis returned 24 hourly records …, 25 expected: each
  record is stored one hour before its label`. Nothing is lost — the 25th hour does not exist on most days
  — but a `WARN` on every run trains the operator to ignore warnings, which is expensive.
- `influxdb:1.8`, whose last release is 1.8.10 (2021), with no stated policy. The v1 line continued to
  1.13 in 2026, so upgrading within v1 is possible and keeps the schema.

## 20 and 21. Communities that cannot be cleaned up

**Friction · installation.**

A `DEFAULT` community is created at bootstrap and there is no endpoint to delete a community (only to
disable it). And the last administrator of a community cannot be removed:

```
403 … cannot remove the last admin
```

Both are reasonable rules that leave an operator with permanent test data in a list of communities that
the UI shows. A `DELETE /api/v1/communities/{id}` guarded by "has no supplies and no members" would be
enough.

## 22. There is no way to test the SMTP settings

**Friction · email.** Open.

The only check is sending a real invitation to a real person: if the configuration is wrong, the operator
finds out from the person who did not receive it. A `POST /api/v1/config/email/test` that opens the
connection, authenticates and sends one message to an address would turn a 20-minute loop into 5 seconds.

## 23. The front rewrites any `CONLUZ_*` variable into the bundle

**Friction · web.**

`docker/env.sh` scans the built assets and replaces the name of every `CONLUZ*` environment variable with
its value at container start. That is how `CONLUZ_API_URL` becomes configurable without rebuilding — and
why `CONLUZ_APP_VERSION` and `CONLUZ_SHELLY_ENABLED` must be build-time only: set them on the container and
they would be rewritten inside the bundle. The constraint is documented in a comment in the `Dockerfile`,
which the person deploying does not read.

## 24. The licence in the README is not the licence in the repository

**Cosmetic · docs.** Open.

`README.md` ends with:

> This project is licensed under the [Apache 2 License](https://www.apache.org/licenses/LICENSE-2.0).

`LICENSE` is the **GNU Affero General Public License v3.0**, and so is the repository metadata. For a
project that expects contributions — and for anyone deciding whether to deploy it in a company — this is
not cosmetic: it is the only place where the terms are stated in prose, and it states the wrong terms.

---

## What is left for you to decide

1. **The reference database script** (#2): replace it, or keep it as the development one and add a
   production one next to it.
2. **Recovery of the first account** (#3): is there a path you want, or is "email is mandatory" the answer?
3. **A test endpoint for email** (#22): worth the surface?
4. **`405` instead of `400`** (#13): a one-line handler, or deliberate?
5. **The `DEFAULT` community** (#20): create it only on demand?
6. **InfluxDB** (#19): upgrade within v1, or plan the move to 3?
7. **The licence paragraph** (#24): Apache or AGPL — the file and the metadata say AGPL.
