# Outgoing email: what the platform needs, and how to configure the common providers

Conluz sends four kinds of message — invitations, password recovery, and the notices that go with
them — and they are the only way to bring a member or a community administrator into the platform.
There is no "create user with a password" endpoint. So the SMTP server is not an optional integration:
it is part of the installation.

This page is the reference for wiring one. It covers what the application requires from a server, the
two transports it speaks, and the settings for the providers an operator is most likely to have at hand
— including the ones that **cannot** be used, and why.

---

## 1. What the application needs from the server

| Requirement | Detail |
|---|---|
| Authenticated submission | A server that accepts `AUTH` and relays. Port 25 without authentication is for inbound mail and is refused by the application's configuration |
| TLS | Either STARTTLS (usually 587) or TLS from the first byte (usually 465). Plaintext submission is not supported: with STARTTLS on, a server that does not offer it is refused rather than sent the credentials |
| A certificate that matches the host | `mail.smtp.ssl.checkserveridentity` is on. Connect to the name on the certificate (`mail.example.com`), not to the apex domain |
| A `From` the server accepts | Use the authenticated mailbox itself. A different sender gets the message rejected or marked as spam by SPF/DMARC |
| Enough quota | Every invitation is a message. A provider with a 100/day cap will stop a community onboarding halfway |

The application sets `From` (address and display name), `To`, `Subject` and a plain-text body. It does
**not** set `Reply-To`, so the mailbox members answer to is the `From` address: use one that can receive
(`no-reply@` on a domain you read, or the real address).

## 2. The two transports

| Setting | STARTTLS (587) | Implicit TLS (465) |
|---|---|---|
| `CONLUZ_MAIL_PORT` | `587` | `465` |
| `CONLUZ_MAIL_STARTTLS` | `true` | `false` |
| `CONLUZ_MAIL_SSL` | `false` | `true` |
| What happens | the connection starts in clear and is upgraded before `AUTH` | the socket is TLS from the first byte |

`CONLUZ_MAIL_SSL` and STARTTLS are mutually exclusive: with `ssl=true`, STARTTLS is not attempted.
That is the only code this layer needed — before it, a server with no submission on 587 could not be used
at all (see the commit that introduces it).

## 3. Providers

| Provider | Host | Port | Encryption | Auth | Usable by Conluz |
|---|---|---|---|---|---|
| Self-hosted Mailu | `mail.example.com` | 465 | implicit TLS | mailbox password | **yes** — tested |
| Self-hosted Stalwart | `mail.example.com` | 587 | STARTTLS | mailbox password | **yes** — tested |
| Gmail / Google Workspace | `smtp.gmail.com` | 587 (or 465) | STARTTLS (or implicit) | **App Password**, 16 characters | **yes**, with the caveats of §4 |
| Microsoft 365 (work or school) | `smtp.office365.com` | 587 | STARTTLS | mailbox password **with SMTP AUTH enabled** | today yes; being retired — see §5 |
| Outlook.com / Hotmail / Live (personal) | `smtp-mail.outlook.com` | 587 | STARTTLS | — | **no**: basic auth is disabled for these accounts |
| Transactional relays (SES, Mailgun, Postmark, SendGrid) | per provider | 587 (or 465) | STARTTLS (or implicit) | API key or SMTP credentials as the password | **yes**; the usual answer for a production instance |

## 4. Gmail

Gmail no longer accepts the account's normal password over SMTP, and "less secure apps" no longer exists.
What it accepts is an **App Password**, which requires two-step verification on the account:

1. `myaccount.google.com` → **Security** → two-step verification must be **on**.
2. Same page → **App passwords** (it only appears with two-step verification on). Create one named, for
   example, `conluz`.
3. Google shows a 16-character password, often grouped as `abcd efgh ijkl mnop`. Use it **without spaces**
   as `CONLUZ_MAIL_PASSWORD`.

```yaml
CONLUZ_MAIL_ENABLED: "true"
CONLUZ_MAIL_HOST: smtp.gmail.com
CONLUZ_MAIL_PORT: "587"
CONLUZ_MAIL_STARTTLS: "true"
CONLUZ_MAIL_SSL: "false"
CONLUZ_MAIL_USERNAME: community@gmail.com
CONLUZ_MAIL_PASSWORD: 'abcdefghijklmnop'
CONLUZ_MAIL_FROM_ADDRESS: community@gmail.com
CONLUZ_MAIL_FROM_NAME: Energy community
```

Caveats that bite:

- **`From` must be the Gmail address itself**, or an alias verified in Gmail. Anything else is rewritten
  to the account or rejected.
- **Limits**: around 500 recipients a day for a free account (2 000 for Workspace). Each invitation
  counts; a community of 300 members invited in one go will hit it.
- App passwords are not available with Advanced Protection or security-key-only two-step verification.
- Quote the value in `.env`: a `$` in a password is interpolated by Docker Compose (see §7).

## 5. Microsoft

**Microsoft 365 (work or school)** — `smtp.office365.com`, 587, STARTTLS, username = the full address.
Two things have to be true on the tenant: **SMTP AUTH enabled for that mailbox** (it is off by default for
organisations created after 2020) and basic authentication still allowed. The direction of travel is clear:
Microsoft has been retiring basic auth for client submission, with OAuth 2.0 (`XOAUTH2`) as the supported
method, and Conluz does not implement OAuth. Treat this as a short-term option and plan a relay.

**Outlook.com, Hotmail and Live (personal accounts)** — `smtp-mail.outlook.com`, 587, STARTTLS, and
**it cannot be used**: basic authentication is disabled for these mailboxes, and an app password does not
help because an app password is still a password. The server answers:

```
5.7.139 Authentication unsuccessful, basic authentication is disabled.
```

If a personal Microsoft mailbox is the only account available, the way out is a relay in between (a
transactional provider, or a self-hosted Postfix/Stalwart) or a different provider entirely.

## 6. A self-hosted server: Mailu and Stalwart

Both were used to test this layer end to end, and they differ in a way that matters:

| | Mailu (2024.06) | Stalwart (0.16) |
|---|---|---|
| Implicit TLS | **465** | 465 |
| STARTTLS submission | **not offered** — its front publishes 587 in the compose file but nothing listens there | **587** |
| Conluz settings | `PORT=465`, `SSL=true`, `STARTTLS=false` | `PORT=587`, `SSL=false`, `STARTTLS=true` |
| Result | invitation delivered | invitation delivered |

Before blaming the application, check that the server actually greets on the port:

```bash
openssl s_client -connect mail.example.com:587 -starttls smtp -quiet </dev/null | head -3
openssl s_client -connect mail.example.com:465 -quiet </dev/null | head -3
```

A connection that is accepted and never greets means the port is published and nothing is behind it.

## 7. Verifying, before the first invitation

A full round trip with the credentials, from the host that runs the application:

```bash
python3 - <<'PY'
import smtplib, ssl
s = smtplib.SMTP("smtp.example.com", 587, timeout=15)
s.starttls(context=ssl.create_default_context()); s.ehlo()
s.login("no-reply@example.com", "the password")
s.sendmail("no-reply@example.com", ["no-reply@example.com"],
           "From: Conluz <no-reply@example.com>\r\nTo: no-reply@example.com\r\n"
           "Subject: conluz smtp test\r\n\r\nhello\r\n")
s.quit()
print("sent")
PY
```

Then the one that matters: invite a community administrator and confirm the message arrives.

Three failures that look like something else:

| Symptom in `docker logs conluz` | Real cause |
|---|---|
| `Email … not sent: MailAuthenticationException` | wrong password — check its length inside the container first: Compose interpolates `$` in `.env`, and the value arrives truncated (`docker exec conluz sh -c 'printf %s "$CONLUZ_MAIL_PASSWORD" \| wc -c'`) |
| `SSLHandshakeException: … certificate is not valid for 'example.com'` | the host used is not the one on the certificate: connect to `mail.example.com` |
| `5.7.139 … basic authentication is disabled` | the provider no longer accepts a password (Outlook.com/Hotmail), or the mailbox has SMTP AUTH off (Microsoft 365) |

And two that look like a broken application but are not: an invitation that answers `200` and sends
nothing (`CONLUZ_PUBLIC_WEB_URL` unset), and messages that arrive in the spam folder because the `From`
does not match the sending domain — check SPF, DKIM and DMARC of the domain before blaming the platform.
