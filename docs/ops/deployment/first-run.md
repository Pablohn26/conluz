# The first run

From a running deployment with an empty database to a community that can be worked with: the account
that bootstraps the instance, the community, its administrators and its first members.

This is the layer where the platform is **not** self-explanatory, and the most useful thing this
document can do is say where it stops and how to get past it. Every step below was executed against a
running instance; every failure is quoted with the status code and message it actually returns.

---

## 1. What the installation assumes

Conluz is not a localhost demo: the installation assumes a **domain** with the web client served from
it, and an **SMTP server** to send from. This guide takes that as the starting point — `example.com` for
the platform, `mail.example.com` for the server — and the layers of the deployment are written against
it.

Under that assumption the first run is a straight sequence. What follows is what has to be in place
before the first account, because two of these can no longer be fixed afterwards without email:

| Setting | Why it is needed from the start |
|---|---|
| `CONLUZ_MAIL_*` (working SMTP) | **The only way to create an administrator of a community is an invitation sent by email.** This is by design — an administrator of a community is someone the community invites, not an account an operator creates — so an installation without a mail server cannot be operated. `admins/invite` answers `503` until one is configured |
| `CONLUZ_PUBLIC_WEB_URL` | The invitation link is `<this>/accept-invitation#<token>`. Unset, the email is not sent at all and the request still answers `200` |
| `CONLUZ_ALLOWED_ORIGINS` | Not needed for the API calls below (curl), but without it the web client cannot log in once the instance is alive |

## 2. The default administrator

`POST /api/v1/init` is public and works **once**. A second call answers `403`.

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
# 200
```

- `personalId` is the login username. It is normalised (dots, hyphens and spaces removed, letters
  upper-cased) and **validated as a real DNI/NIE**: a wrong check letter is refused with
  `400 USER_PERSONAL_ID_INVALID` and the message *"El DNI/NIE/NIF no es válido. Revisa los números y la
  letra."* For a test instance, any DNI with the right letter works:

  ```bash
  python3 -c 'n=12345678; print(f"{n:08d}" + "TRWAGMYFPDXBNJZSQVHLCKE"[n % 23])'   # 12345678Z
  ```

- `address` is optional. `email` is mandatory and only used for mail; nothing validates that the mailbox
  exists.
- The password is 10 to 64 code points and is compared against a bundled list of breached passwords; a
  common one is refused.
- **There is no password recovery at this point** unless email works: the operator who loses this
  password loses the platform admin account.

## 3. The community

```bash
TOKEN=$(curl -sS -X POST https://api.example.com/api/v1/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"00000000T","password":"…"}' | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')

curl -sS -X POST https://api.example.com/api/v1/communities \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"Energy community of Example","code":"EXAMPLE-001"}'
# 200, with the new community's id
```

`code` is required and is the community's short identifier; `name` is what members see.

**A `DEFAULT` community already exists** in a fresh database, created at bootstrap. It cannot be deleted
—there is no `DELETE /api/v1/communities/{id}`— so it will always be in the platform admin's list. It can
be disabled (`POST /api/v1/communities/{id}/disable`) to mark it as unused.

## 4. The community's administrator: the step that needs email

**This is the point where a first deployment stalls.** `POST /api/v1/init` creates a *platform* admin: it
can create communities, invite their administrators and see everything platform-wide, but it **cannot**
register members, supplies or plants. On the community it created, the platform admin reports:

```json
{"canManage": false, "canManageMemberships": false, "canRegisterMembers": false,
 "canInviteMembers": false, "canListPlants": false, "canCreatePlants": false,
 "canListSupplies": false}
```

and the attempt answers `403`:

```bash
curl -sS -X POST https://api.example.com/api/v1/communities/$COMMUNITY_ID/memberships/register \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"personalId":"11111111H","fullName":"Someone"}'
# 403 Access denied: Access Denied
```

The only path to a usable community is to invite an administrator into it:

```bash
curl -sS -X POST https://api.example.com/api/v1/communities/$COMMUNITY_ID/admins/invite \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"personalId":"12345678Z","fullName":"Community admin","contactEmail":"admin@example.com"}'
# 200, and an email is sent
# 503 {"message":"Ahora mismo no es posible enviar invitaciones…"} if email is not configured
```

The invited person opens the link in the mail (`https://app.example.com/accept-invitation#<token>`) and
chooses a password. Through the API:

```bash
curl -sS -X POST https://api.example.com/api/v1/invitations/accept \
  -H 'Content-Type: application/json' \
  -d '{"token":"<everything after the #>","newPassword":"…","confirmationCode":null}'
# 204
```

The token is valid seven days and one use. `confirmationCode` is only for platform-admin invitations,
where it is given out of band — never by email.

**If the invited person already has an account** — a second community for someone who is already a member
somewhere — the invitation does not ask for a password: it cannot, the account already has one. Accepting
it requires being logged in, and the public endpoint answers `400 … This invitation is for an account
that already has a password. Log in to accept it.`:

```bash
curl -sS -X POST https://api.example.com/api/v1/users/current/invitations/accept \
  -H "Authorization: Bearer $EXISTING_USER_TOKEN" -H 'Content-Type: application/json' \
  -d '{"token":"<everything after the #>"}'
# 204
```

From then on that account is the community's administrator: it sees only its community (the platform
admin sees every one), and it is the account that does the real work.

> **If the same person is both roles**, invite a second identity (a different valid DNI) and accept it
> from the mailbox. One human can hold the platform admin and the community admin as two accounts; there
> is no way to grant both roles to one.

## 5. Members

```bash
# Register — creates the user and the membership
curl -sS -X POST https://api.example.com/api/v1/communities/$COMMUNITY_ID/memberships/register \
  -H "Authorization: Bearer $CTOKEN" -H 'Content-Type: application/json' \
  -d '{"personalId":"87654321X","fullName":"Member of Example","contactEmail":"member@example.com","memberNumber":1}'
# 200
```

The response carries **two identifiers**, and using the wrong one is the next wall:

```json
{"id":"75e1b29f-…",  "user":{"id":"51242a79-…"}, …}
```

`id` is the membership; `user.id` is the person. Sending the invitation with the membership id answers
`404` — *"El usuario con identificador '…' no pertenece a la comunidad…"* — because it looks for a user:

```bash
curl -sS -X POST https://api.example.com/api/v1/communities/$COMMUNITY_ID/memberships/$USER_ID/invite \
  -H "Authorization: Bearer $CTOKEN" -H 'Content-Type: application/json' -d '{}'
# 200, and the member receives the invitation
```

Registering sends nothing: the member cannot sign in until they accept the invitation, and that needs
email. The member's password is chosen by them when accepting, never by the administrator.

## 6. The rest of the community setup

With a community administrator, these are the calls that make the community work. Each one is a layer of
its own; the order matters because a plant references a supply and a supply references a member.

| Step | Call | Notes |
|---|---|---|
| Datadis credentials | `PUT /api/v1/communities/{id}/config/datadis` | `{"username","password","baseUrl"}`; the password is **write-only** |
| Enable Datadis | `POST /api/v1/communities/{id}/config/datadis/enable` | without it, the sync answers that the integration is disabled |
| Supply point | `POST /api/v1/supplies` | `communityId` **in the body** (there is no POST under the community), the `personalId` of an **existing user**, `address` and `code` |
| Plant | `POST /api/v1/plants` | `supplyCode` — the supply it hangs from, and that is what places it in a community; plus `providerCode`, `inverterProvider`, `peakPowerKWp`, `nominalPowerKW`, `address` |
| Huawei credentials | `PUT /api/v1/plants/{plantId}/production/huawei/config` | per plant, also write-only; enabling is a separate `POST …/config/enable` |
| Consumption sync | `POST /api/v1/communities/{id}/consumption/datadis/sync` | needs Datadis enabled and supplies with a Datadis code |
| Prices | `POST /api/v1/prices/sync` | platform admin; the scheduled job does it daily anyway |

The credentials are never returned: a `GET` says whether one is stored. A write that omits the password
keeps the stored one, which is how a configuration is edited without retyping it.

`baseUrl` is the root of the Datadis service, `https://datadis.es`; the client appends
`/nikola-auth/tokens/login` and `/api-private/api/…` to it. The API requires it, and it should always be
set explicitly: the value the code falls back to when it is absent is `http://localhost:5555`, which is a
development mock and not a Datadis server.

## 7. What fails, and what to do about it

Each row was reproduced on a running instance. The last column is what would remove the friction — or,
where the behaviour is by design, what would make it visible so nobody loses an afternoon on it.

| # | Symptom | Cause | Workaround today | What would remove it |
|---|---|---|---|---|
| 1 | Invitation answers `503`, nothing created | no SMTP server configured; the installation assumes one | configure SMTP (the email layer has the settings of the common providers) | nothing to change — it is by design; naming the assumption where `/init` is documented would save the trip |
| 2 | Platform admin gets `403` registering a member | it is a platform role, not a community one | invite a community admin and use that account | document it where `/init` is described; the UI already shows "comunidades sin administrador" |
| 3 | Invitation returns `200` and no email arrives | `CONLUZ_PUBLIC_WEB_URL` unset or invalid | set it and recreate the container | answer `400` instead of `200` when the link cannot be built |
| 4 | `404 … no pertenece a la comunidad` inviting a member | the membership id was used | use `user.id` from the same response | name the field `userId` in `*Response`, or accept either |
| 5 | `400 USER_PERSONAL_ID_INVALID` on a test DNI | the check letter is validated for real | compute a valid one (see §2) | nothing: it is correct behaviour, worth saying in the docs |
| 6 | A `DEFAULT` community nobody asked for | created at bootstrap | disable it | create it only if it is going to be used |
| 7 | Losing the platform admin's password is fatal with email off | `/init` runs once, recovery is by email | keep the credential safe; enable email | a documented recovery path for the first account |
| 8 | `GET /api/v1/init` or `POST …/communities/{id}/supplies` answers `400` | unsupported methods are reported as `400 … El método HTTP 'POST' no está soportado`, not `405`; and there is no POST under the community: supplies and plants are created at `/api/v1/supplies` and `/api/v1/plants` | use the top-level paths, with `communityId` in the supply body | answer `405`, which is what a client can act on |

## 8. Is the instance ready?

Five checks, in order. Every one of them can be run from a shell; the first two are public.

```bash
# 1. Alive, and which version
curl -sS https://api.example.com/api/v1/info                    # {"version":"1.0.304"}

# 2. Who to call when nobody can sign in (public, set by CONLUZ_OPERATOR_CONTACT_*)
curl -sS https://api.example.com/api/v1/operator-contact        # {"contact":null} until it is set

# 3. The default admin exists: /init must refuse a second call with a valid body
curl -sS -X POST https://api.example.com/api/v1/init \
  -H 'Content-Type: application/json' \
  -d '{"defaultAdminUser":{"personalId":"11111111H","password":"a long enough password","fullName":"x","email":"x@example.com"}}'
# 403 {"message":"El usuario admin ya ha sido inicializado."}
# (an empty body answers 400: validation runs before the check)

# 4. Every community has an administrator (login as the platform admin first)
curl -sS -H "Authorization: Bearer $TOKEN" https://api.example.com/api/v1/communities \
  | python3 -c 'import sys,json; [print(c["code"], "admins:", len(c["adminNames"])) for c in json.load(sys.stdin)]'

# 5. Email really works: invite a community admin and check the mailbox arrives
```

If step 4 shows `admins: 0`, the community cannot be operated by anyone: it needs an invitation (§4).
