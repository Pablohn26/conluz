# The reverse proxy layer

How Conluz is published on a server: two names, one TLS terminator, and the two databases reachable
only from the application. This is the layer an operator sets up once and rarely touches again, and the
one where the two settings that break a first deployment live.

Written and checked against a running deployment. Every value that must be replaced is `example.com`.

---

## 1. What listens where

| Name | In front | Container | Inside | Published |
|---|---|---|---|---|
| `app.example.com` | Caddy 443 | `conluz-web` | nginx 80 | `127.0.0.1:8846` |
| `api.example.com` | Caddy 443 | `conluz` | HTTP 8443 | `127.0.0.1:8845` |
| — | — | `conluz-db` (postgres 16) | 5432 | **nothing** |
| — | — | `conluz-influx` (influxdb 1.8) | 8086 | **nothing** |

- **The application serves HTTP on 8443** (`server.ssl.enabled=false`). It is not a mistake and there is
  nothing to turn on: the certificate belongs to the proxy. A `curl` to `https://127.0.0.1:8443` fails,
  and that is correct.
- **The databases publish no port.** They are reachable only from the application, over the compose
  network. Publishing 5432 or 8086 to the host is the easiest way to lose a database.
- Both containers bind to `127.0.0.1`, not `0.0.0.0`: the proxy is on the same machine, so the port has
  no business being reachable from outside.

## 2. DNS and TLS

Both names must resolve to the server **before** the proxy starts: the HTTP-01 challenge is answered by
the name the certificate is requested for, and each failed attempt spends the per-hostname quota.

```bash
dig +short app.example.com api.example.com
```

Caddy obtains and renews both certificates by itself: no certbot, no renewal timer to forget, no
`--expand` when a name is added. A wildcard DNS record (`*.example.com`) covers both names and any
future one.

The first request to a new site can fail while the certificate is being issued:

```
curl: (35) TLS connect error: error:0A000438:SSL routines::tlsv1 alert internal error
```

Wait a few seconds and repeat; `journalctl -u caddy | grep 'certificate obtained'` says when it is done.
If the site block was loaded **while the name did not resolve yet**, Caddy gives up and does not retry:
`systemctl restart caddy` — a reload is not enough.

## 3. The compose file

`docker-compose.example.yml`, next to it in this directory. The parts that matter to this layer:

```yaml
services:
  conluz:
    ports:
      - "127.0.0.1:8845:8443"
    environment:
      CONLUZ_TRUSTED_PROXIES: '172.32.0.1'
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://127.0.0.1:8443/actuator/health | grep -q '\"status\":\"UP\"'"]
  conluzweb:
    ports:
      - "127.0.0.1:8846:80"
networks:
  conluz_net:
    driver: bridge
    ipam:
      config:
        - subnet: 172.32.0.0/24
```

**The fixed subnet is the point.** Docker hands out `172.17.0.0/16` to `172.31.0.0/16` in order, so a
compose file that asks for a subnet already in use dies before starting anything:

```
failed to create network conluz_conluz_net: Pool overlaps with other one on this address space
```

Check what is taken (`docker network inspect` on each network) and choose from `172.32.0.0/24` onwards.

**The healthchecks are what stop the application from starting before its databases.** `depends_on` with
`condition: service_healthy` only waits if the dependency declares a healthcheck; without one, Compose
starts the application the moment the container exists, and the API dies with a connection error that
looks like a wrong password.

## 4. Caddy

`Caddyfile.example`, in this directory:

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

- The `@assets` rule is safe because Vite puts a content hash in every file name under `/assets/`. If the
  client is ever built without hashes, remove it — otherwise a changed file keeps its old cache key.
- `noindex` is for a member-facing application; remove it only if the instance is meant to be found.
- **Validate before reloading.** A `Caddyfile` with a stray brace does not fail alone: every site on the
  server goes down with it.

```bash
cp /etc/caddy/Caddyfile /tmp/Caddyfile.nuevo        # edit the copy
caddy validate --config /tmp/Caddyfile.nuevo --adapter caddyfile
install -m 644 /tmp/Caddyfile.nuevo /etc/caddy/Caddyfile && systemctl reload caddy
```

## 5. `CONLUZ_TRUSTED_PROXIES`: who may speak for the client

This is the setting that decides whether the application knows who is calling. The client address feeds
the login throttle and the authentication log, and it is taken from `X-Forwarded-For` **only when the
direct peer matches this setting**.

The value is a Java regular expression over the peer's address **as the application sees it**. With a
proxy on the same host and the port published on `127.0.0.1`, that peer is the **gateway of the compose
network**, not `127.0.0.1`:

```
request → Caddy (host) → 127.0.0.1:8845 → conluz_net gateway 172.32.0.1 → container
```

Get it wrong in one direction and every user shares one address: one attacker locks out everybody. Get
it wrong in the other — too broad — and a client can choose the address it is throttled and logged
under.

Find it instead of assuming it:

```bash
docker network inspect conluz_conluz_net --format '{{(index .IPAM.Config 0).Gateway}}'
# 172.32.0.1
```

And prove it with a failed login, which the application logs with the address it resolved:

```bash
curl -sS -o /dev/null -X POST https://api.example.com/api/v1/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"00000000T","password":"this-is-not-the-password"}'

docker logs conluz 2>&1 | grep 'Failed login' | tail -1
# WARN … AuthenticationThrottleServiceImpl - Failed login: account=***00T, ip=198.51.100.7, reason=BAD_CREDENTIALS
```

If that line shows `172.32.0.1` instead of the real client address, the pattern does not match and the
setting is doing nothing.

## 6. Verification

```bash
for u in https://app.example.com/ https://api.example.com/actuator/health https://api.example.com/api/v1/info; do
  printf '%-55s ' "$u"; curl -sS -o /dev/null -m 20 -w '%{http_code} %{http_version}\n' "$u"
done
# 200 2 · 200 2 · 200 2
```

```bash
for n in app.example.com api.example.com; do
  echo -n "$n: "
  openssl s_client -connect $n:443 -servername $n </dev/null 2>/dev/null | openssl x509 -noout -subject -dates
done
# subject=CN=app.example.com  notAfter=…  /  subject=CN=api.example.com  notAfter=…
```

And the one that catches a wrong proxy setup before a user does: the failed-login line of §5, with the
real client address.

## 7. Troubleshooting

| Symptom | Cause | What to check |
|---|---|---|
| `tlsv1 alert internal error` on the first request | Caddy is issuing the certificate | wait and retry; `journalctl -u caddy \| grep 'certificate obtained'` |
| Same error, permanently | the site was added while the name did not resolve | `systemctl restart caddy` |
| `Pool overlaps with other one on this address space` | the subnet is in use | `docker network inspect` each network; pick another /24 |
| `502` from the proxy | the container is not listening, or restarting | `docker compose ps`, `docker logs conluz` |
| Every user throttled at once | `CONLUZ_TRUSTED_PROXIES` does not match the peer | the `Failed login` line, §5 |
| The API starts and dies immediately | databases not ready, or a wrong password | `docker logs conluz`; the healthchecks of §3 |
| A name answers another site | a catch-all/`default_server` block ahead of it | the site blocks of the proxy, in order |
| Browser console: CORS error | the API does not accept the client's origin | that is the CORS layer, not this one |
