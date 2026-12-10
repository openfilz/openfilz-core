# e-Sign — electronic signatures (Community Edition)

OpenFilz lets you send any PDF stored in the DMS to one or more people for electronic
signature, collect typed and drawn fields along the way, and store the sealed result back in
the DMS next to the original — versions, permissions, search, thumbnails and audit included.

Everything on this page is part of the open-source core (`openfilz-api`, AGPL-3.0) and works
offline: no call to any `*.openfilz.com` service is made unless you explicitly configure the
`openfilz-cloud` seal provider. What the Enterprise Edition adds is listed in
[§8](#8-what-the-enterprise-edition-adds).

---

## 1. What it does

| Concept | Behaviour |
|---|---|
| **Envelope** | One source PDF sent to N recipients. `DRAFT → SENT → COMPLETED \| DECLINED \| CANCELLED \| EXPIRED`. The source must be an active PDF (`contentType` contains `pdf` or the name ends in `.pdf`), otherwise the create call answers `422`. |
| **Recipient** | A `SIGNER` (must act) or a `CC` (only receives the completed document). Internal users and external e-mail addresses alike; e-mails are lower-cased and must be unique inside an envelope. |
| **Fields** | Any number of typed boxes per recipient. Coordinates are normalised to the page media box (`0..1`, PDF origin bottom-left), `page` is 0-based, and placement is validated against the real page count at create time. |
| **Field types (12)** | `SIGNATURE`, `INITIALS`, `DATE_SIGNED`, `TEXT`, `NUMBER`, `EMAIL`, `PHONE`, `CHECKBOX`, `RADIO`, `SELECT`, `IMAGE`, `STAMP`. `SIGNATURE`/`INITIALS`/`IMAGE`/`STAMP` carry a base64 PNG in `valueImage`; everything else stores text in `value` (checkbox `"true"`/`"false"`, dates ISO-8601, radio/select the chosen option). `DATE_SIGNED` is filled by the server and never asked of the signer. `RADIO` and `SELECT` require `options.choices`. |
| **Sequential / parallel** | With `sequential: true`, only recipients whose `orderIndex` equals the envelope's `currentOrder` may act; the next group is invited automatically (with fresh tokens) when the current one finishes. With `sequential: false` (default) everyone is invited at once. Recipients sharing an `orderIndex` always sign in parallel. |
| **Drafts** | `send: false` on create stores the envelope as `DRAFT` and sends nothing. `POST /signatures/{id}/send` re-issues every token and mails the invitations. |
| **Templates** | Reusable named roles + fields (stored as JSON) with an optional default document. Instantiating binds each role to a real person. |
| **Email OTP** | Opt-in per recipient (`authMethod: EMAIL_OTP`). The signer must request and verify a numeric code before the link reveals anything beyond the envelope title: the document, the fields and `/sign` all wait for it (see [§5](#5-security-model)). |
| **Resend** | `POST /signatures/{id}/recipients/{rid}/resend` mints a new token (the previous link stops signing immediately, and says it was replaced) and re-mails it. It counts as a reminder (`reminderCount++`, `RECIPIENT_LINK_RESENT` event, `SIGNATURE_REMINDER_SENT` audit action). |
| **Replaced links** | A link replaced by a newer one (resend, reminder, link copy, next sequential group, renewal) does not read as "invalid or expired": it says when the newer link went out and to which masked address (`s•••@example.com`). With `link-renewal.enabled`, the signer can also ask for a new link from it, mailed to the registered address only ([§3.3](#33-replaced-links)). |
| **Expiry sweeper** | A scheduled job flips `SENT` envelopes past `expiresAt` to `EXPIRED` and revokes their signing links. The public endpoints treat an envelope past `expiresAt` as expired regardless (`410` on every action, status-only view), so the sweeper is there to make the *status column* converge for listings, metrics, audit and webhooks. |
| **Certificate of Completion** | A page appended to the signed PDF listing every signer with timestamps, IP and OTP method, the SHA-256 of the original document, and the full append-only event trail. Stamps and certificate are written in Liberation Sans (SIL OFL 1.1, bundled in `openfilz-api` under `fonts/liberation/`), embedded as a subset: Latin, Greek and Cyrillic names render as typed; characters outside the font (CJK, emoji) print as `?`. |
| **Seal** | Once every SIGNER has signed, the stamped PDF gets a PAdES signature over the whole document (see [§4](#4-seal-providers)). |
| **The signed copy** | A normal DMS document named `<title> (signed).pdf`, created next to the source, with metadata `{"_signed":true,"_readOnly":true,"_signedEnvelopeId":"<uuid>"}` — OnlyOffice opens it read-only. It is also mailed as an attachment to the initiator and to every recipient (signers **and** CCs), de-duplicated by address. |
| **Audit** | Nine `SIGNATURE_*` actions land in the tamper-evident audit log, always attributed to a real identity (see [§5](#5-security-model)). |

---

## 2. Quick start

The minimum for a working signing flow:

```yaml
openfilz:
  signature:
    active: true                                    # OPENFILZ_SIGNATURE_ACTIVE
  common:
    web-public-base-url: https://app.example.com/   # OPENFILZ_WEB_PUBLIC_BASE_URL
spring:
  mail:
    host: smtp.example.com                          # SMTP_HOST
    port: 587                                       # SMTP_PORT
    username: apikey                                # SMTP_USER
    password: ${SMTP_PASSWORD}
```

* **`openfilz.signature.active`** is the master switch and defaults to `false`. When off, every
  e-Sign endpoint answers `404` and the web app hides the menu. Changing it requires a restart.
* **`web-public-base-url`** is where the signing links point. Signer links are built as
  `{base}sign?token=<token>`; a trailing `/` is added if missing. Set
  `openfilz.signature.web-base-url` instead if e-Sign links must go somewhere different from
  the rest of the app. If both are empty the link falls back to `http://localhost:4200/`.
* **Without SMTP** (`spring.mail.host` empty — the shipped default) nothing is e-mailed, and a
  warning is logged at startup:

  ```
  [e-sign] spring.mail.host is not set — signing links will only be LOGGED, not emailed
  ```

  Invitations, reminders, OTP codes and completion notices are then written to the
  application log (`[e-sign][no-smtp] …`, including the raw signing link and the OTP code in
  clear) and nothing is sent. That is enough to try the whole ceremony locally; it is not
  suitable for anything with real signers.

Send a document for signature, watch the log or your inbox for the link, open it in the web
app, fill the fields, sign. When the last SIGNER is done, the sealed PDF appears in the DMS
and is mailed to everyone.

---

## 3. Configuration reference

Env-var names below are the ones wired in `openfilz-api/src/main/resources/application.yml`.
Rows marked † have no placeholder in the shipped YAML; they are reachable only through Spring
Boot relaxed binding, using the canonical uppercase form of the property name.

### 3.1 Feature

| Property | Env var | Default | What it does |
|---|---|---|---|
| `openfilz.signature.active` | `OPENFILZ_SIGNATURE_ACTIVE` | `false` | Master switch for the whole feature. |
| `openfilz.signature.require-requester-role` | `OPENFILZ_SIGNATURE_REQUIRE_REQUESTER_ROLE` | `false` | When `true`, initiating signature requests (envelope / template writes) additionally requires the `SIGN_REQUESTER` realm role (or `/OPENFILZ/SIGN_REQUESTER` group in groups mode), so the feature can be granted per user. Reading and signing are never gated by it; the web app hides the request actions from users without the role. Off = every CONTRIBUTOR may initiate. |
| `openfilz.signature.default-expiry-days` | `OPENFILZ_SIGNATURE_DEFAULT_EXPIRY_DAYS` | `30` | Envelope TTL when the create request omits `expiresInDays` (which itself accepts 1..365). |
| `openfilz.signature.web-base-url` | `OPENFILZ_SIGNATURE_WEB_BASE_URL` | *(empty)* | Overrides `openfilz.common.web-public-base-url` for signing links only. |
| `openfilz.common.web-public-base-url` | `OPENFILZ_WEB_PUBLIC_BASE_URL` | `http://localhost:4200/` | Public URL of the web app; base of every signing link. |
| `openfilz.signature.max-image-bytes` † | `OPENFILZ_SIGNATURE_MAX_IMAGE_BYTES` | `524288` (512 KiB) | Cap on a submitted base64 field image. Enforced on the *encoded* string as `max-image-bytes × 4/3 + 64`, so it is a decoded-size budget. |
| `openfilz.signature.sweep.cron` | `OPENFILZ_SIGNATURE_SWEEP_CRON` | `0 0 * * * ?` (hourly) | Expiry job cadence (Spring 6-field cron). |
| `openfilz.signature.quota.envelopes-per-month` | `OPENFILZ_SIGNATURE_QUOTA_ENVELOPES_PER_MONTH` | `0` (unlimited) | Fair-use ceiling: envelopes **one initiator** may create per calendar month. Beyond it, `POST /signatures` answers `429`. Drafts count — they can be sent later, so excluding them would make the limit meaningless. Intended for deployments that expose e-Sign to people who have not paid for it (a public demo, a trial tenant); leave it at `0` on a normal self-hosted instance, where the query is then never run. |

### 3.2 Recipient OTP

Applies to recipients with a one-time code (`EMAIL_OTP`).

| Property | Env var † | Default | What it does |
|---|---|---|---|
| `openfilz.signature.otp.length` | `OPENFILZ_SIGNATURE_OTP_LENGTH` | `6` | Number of digits in the generated code. |
| `openfilz.signature.otp.valid-minutes` | `OPENFILZ_SIGNATURE_OTP_VALID_MINUTES` | `10` | Validity window; after that a new code must be requested. |
| `openfilz.signature.otp.max-attempts` | `OPENFILZ_SIGNATURE_OTP_MAX_ATTEMPTS` | `5` | Verification attempts per code before it is locked out (`429`) and must be re-requested. |
| `openfilz.signature.otp.request-cooldown` | `OPENFILZ_SIGNATURE_OTP_REQUEST_COOLDOWN` | `60s` | Minimum delay between two `/otp/request` calls on the same link (`429` with the remaining wait). `0` = none. |
| `openfilz.signature.otp.max-requests` | `OPENFILZ_SIGNATURE_OTP_MAX_REQUESTS` | `10` | Codes one link may request in its lifetime; past it `/otp/request` answers `429` and the signer needs a new link (resend). Reset whenever the token is re-issued. `0` = unlimited. |
| `openfilz.signature.otp.verified-for` | `OPENFILZ_SIGNATURE_OTP_VERIFIED_FOR` | `24h` | How long a passed OTP step keeps unlocking the document and `/sign` on that link; afterwards the signer verifies a code again. `0` = for as long as the link lives. |

`length`, `valid-minutes` and `max-attempts` *are* present in the shipped YAML but as literal
values, so overriding them goes through relaxed binding; the other three have env vars.

### 3.3 Replaced links

A replaced link always says it was replaced (`410`, see [§6](#6-rest-api)). These settings govern
the "send me a new link" button it can offer.

| Property | Env var | Default | What it does |
|---|---|---|---|
| `openfilz.signature.link-renewal.enabled` | `OPENFILZ_SIGNATURE_LINK_RENEWAL_ENABLED` | `false` | Lets a replaced link mail a new one to the recipient's registered address (`POST /renew`). Off: the page says "ask the sender" with the sender's address, and `/renew` answers `404`. Runtime toggle. |
| `openfilz.signature.link-renewal.cooldown` | `OPENFILZ_SIGNATURE_LINK_RENEWAL_COOLDOWN` | `10m` | Minimum delay between two renewals of the same recipient (`429 RENEW_COOLDOWN` + `Retry-After`). `0` = none. |
| `openfilz.signature.link-renewal.max-per-recipient` | `OPENFILZ_SIGNATURE_LINK_RENEWAL_MAX_PER_RECIPIENT` | `5` | Renewals one recipient may request, ever; a sender resend does not reset it (`429 RENEW_EXHAUSTED`). `0` = unlimited. |
| `openfilz.signature.link-renewal.retention` | `OPENFILZ_SIGNATURE_LINK_RENEWAL_RETENTION` | `90d` | How long replaced links are remembered once the envelope is closed or past its deadline; past it they answer `404` like an unknown link. |
| `openfilz.signature.link-renewal.purge-cron` | `OPENFILZ_SIGNATURE_LINK_RENEWAL_PURGE_CRON` | `0 30 3 * * ?` | When the daily purge of old replaced links runs. |

### 3.4 Seal

| Property | Env var | Default | What it does |
|---|---|---|---|
| `openfilz.signature.seal.provider` | `OPENFILZ_SIGNATURE_SEAL_PROVIDER` | `self-signed-dev` | `self-signed-dev` \| `pkcs12` \| `openfilz-cloud`. Any value other than `openfilz-cloud` selects a local seal. |
| `openfilz.signature.seal.keystore-path` | `OPENFILZ_SIGNATURE_SEAL_KEYSTORE_PATH` | *(empty)* | PKCS#12 keystore holding the seal key + certificate. **This is what actually selects `pkcs12`** — see the note below. |
| `openfilz.signature.seal.keystore-password` | `OPENFILZ_SIGNATURE_SEAL_KEYSTORE_PASSWORD` | *(empty)* | Used for both the store and the key entry — they must be identical. |
| `openfilz.signature.seal.keystore-alias` | `OPENFILZ_SIGNATURE_SEAL_KEYSTORE_ALIAS` | `openfilz-seal` | Alias of the key entry inside the keystore. |
| `openfilz.signature.seal.name` † | `OPENFILZ_SIGNATURE_SEAL_NAME` | `OpenFilz e-Sign Seal` | Written into the PDF signature dictionary (`/Name`) by the in-process seal. Left at its default, it reads `<product name> e-Sign Seal` (admin guide, Product brand). The `openfilz-cloud` seal always writes `OpenFilz e-Sign Seal`: the certificate is the signing service's. The `/Reason` reads `Document completed via <product name> e-Sign, envelope <id>`. |
| `openfilz.signature.seal.cloud.url` | `OPENFILZ_SIGNATURE_CLOUD_URL` | `https://sign.openfilz.com` | Base URL of the cloud signing service. |
| `openfilz.signature.seal.cloud.api-key` | `OPENFILZ_SIGNATURE_CLOUD_API_KEY` | *(empty)* | Tenant API key; sealing fails fast with a clear error when the `openfilz-cloud` provider is selected and this is blank. |
| `openfilz.signature.seal.cloud.timeout` † | `OPENFILZ_SIGNATURE_SEAL_CLOUD_TIMEOUT` | `15s` | Per-call timeout for `/api/v1/cert` and `/api/v1/sign-hash`. |

> **`keystore-path` wins over `provider`.** `provider` only chooses between the cloud seal and a
> local one; the local seal is `pkcs12` when `keystore-path` is set and `self-signed-dev`
> otherwise. So `provider: pkcs12` with no keystore silently produces an ephemeral dev seal,
> and `provider: self-signed-dev` with a keystore path loads the keystore. Trust the startup
> log line, not the property:
>
> ```
> [e-sign] PAdES seal loaded from keystore alias 'openfilz-seal' (CN=…)
> [e-sign] No openfilz.signature.seal.keystore-path configured — using an EPHEMERAL self-signed seal certificate …
> ```
>
> A keystore that fails to load (bad password or alias) is **not** fatal: it is logged
> as an error and the ephemeral seal takes over. A keystore path that does not exist is logged
> on one line (`Seal keystore … not found`) with the same ephemeral fallback: as an **error** when
> `provider` is `pkcs12` (you asked for your own certificate and documents are not sealed with
> it), as a warning otherwise (a file another service writes after this one starts, or a leftover
> path on a setup whose seal key lives in an HSM or the cloud). Check the log after every
> deployment.
>
> **A sealer can forbid the fallback.** Where a replacement sealer is the primary one
> ([extension points](internals/esign.md#extension-points)), the envelope engine seals through it and, when it fails,
> retries with the core sealer, except when the primary answers
> `SealProviderUnavailableException`. Then the completion rolls back with the last signature, the
> signer gets a 503 asking to try again shortly, and nothing is sealed with another identity. It is
> meant for a seal key the in-process sealer cannot use (an HSM, a cloud signing service).

### 3.5 Mail

| Property | Env var | Default | What it does |
|---|---|---|---|
| `openfilz.signature.mail.from` | `OPENFILZ_SIGNATURE_MAIL_FROM` | `no-reply@openfilz.com` | `From` address of every e-Sign e-mail. |
| `openfilz.signature.mail.from-name` | `OPENFILZ_SIGNATURE_MAIL_FROM_NAME` | *(empty)* | Display name in the `From` header. Empty = the product name followed by "e-Sign". |
| `openfilz.signature.mail.product-name` | `OPENFILZ_SIGNATURE_PRODUCT_NAME` | `OpenFilz` | Older form of `openfilz.branding.product-name` (see the admin guide, Product brand), used when that one is empty. |
| `openfilz.signature.mail.logo-url` | `OPENFILZ_SIGNATURE_LOGO_URL` | *(empty)* | Older form of `openfilz.branding.logo-url`, used when that one is empty (absolute URL, ideally a ~135×104 PNG). Empty = the hosted OpenFilz logo. |
| `spring.mail.host` | `SMTP_HOST` | *(empty)* | **Empty ⇒ no mail is sent at all** (links are only logged). |
| `spring.mail.port` | `SMTP_PORT` | `587` | |
| `spring.mail.username` | `SMTP_USER` | *(empty)* | |
| `spring.mail.password` | `SMTP_PASSWORD` | *(empty)* | |
| `spring.mail.properties.mail.smtp.auth` | `SMTP_AUTH` | `true` | |
| `spring.mail.properties.mail.smtp.starttls.enable` | `SMTP_STARTTLS` | `true` | |

---

## 4. Seal providers

The seal is a **detached CMS/PKCS#7 PAdES signature (SHA-256 with RSA)** applied with PDFBox +
Bouncy Castle as an incremental save, over the stamped document (visible marks and Certificate
of Completion already rendered). In the Community Edition every provider produces
**PAdES-B-B**: no PDF/A conversion, no embedded RFC-3161 timestamp and no LTV material.

| Provider | Identity in the PDF | What a recipient sees in Acrobat | Pick it when |
|---|---|---|---|
| `self-signed-dev` *(default)* | Self-signed RSA-2048 certificate, `CN=OpenFilz e-Sign Seal (dev), O=OpenFilz`, 10-year validity, **generated in memory at every startup** | *"Signature validity is unknown"* — the certificate is not chained to any trusted root. Recipients can make it green only by importing that exact certificate as a trusted root, and it changes on every restart, so yesterday's PDFs and today's do not even share an anchor. | Evaluation and development. Never for real signers. |
| `pkcs12` | Your own certificate and chain from a `.p12` on disk | Valid and green wherever the issuing CA is trusted: everywhere for an AATL document-signing cert (GlobalSign, SSL.com, DigiCert), inside your organisation for a corporate CA. | Production, bring-your-own-certificate. Include the intermediates in the `.p12` (`openssl pkcs12 -export -certfile chain.crt`) so Acrobat can build a path without network lookups. |
| `openfilz-cloud` | OpenFilz's AATL certificate, held by `sign.openfilz.com` | Valid and green on every machine out of the box; the signer line reads *"Signed by OpenFilz"*. Per-human attribution stays inside the document (visible stamps + Certificate of Completion). | Production without buying and operating a certificate. Requires a `sign.openfilz.com` account and an API key. |

**How `openfilz-cloud` works.** The CMS container is built locally; only a SHA-256 digest of
the CMS signed attributes is sent to `POST /api/v1/sign-hash`, and the raw RSA signature comes
back. **Document content never leaves your deployment.** The leaf certificate and chain are
fetched once from `GET /api/v1/cert` and cached for the JVM lifetime — a certificate rotation
on the OpenFilz side is picked up on your next restart. This is an **opt-in connector**: with
the default provider the CE never contacts any OpenFilz service.

A production `.p12` is generated and mounted exactly like any other secret. The short version:

```bash
# 10-year RSA-4096 self-signed seal (replace with your CA-issued cert for production)
keytool -genkeypair -alias openfilz-seal -keyalg RSA -keysize 4096 -validity 3650         -dname "CN=Acme Document Seal, O=Acme, C=FR"         -storetype PKCS12 -keystore seal.p12 -storepass "$SEAL_PASSWORD" -keypass "$SEAL_PASSWORD"
```

The store and key passwords **must be identical** (the loader uses one password for both).
Mount the file read-only, keep it out of the image, and rotate it like any other key: a new
keystore takes effect at the next restart and only affects documents sealed after it —
previously sealed PDFs keep verifying against the old certificate.

---

## 5. Security model

- **Signing links are single-purpose secrets.** Each recipient gets a link with a random token;
  only its SHA-256 hash is stored, so the raw link exists in the e-mail and nowhere else. An
  unknown token answers `404`.
- **A link shows only what its recipient needs.** The recipient sees their own fields, and where
  other signers have already signed — never another signer's signature image or typed text.
- **With e-mail OTP, nothing is revealed before the code.** Until the recipient verifies the code,
  the link shows only the envelope title and statuses: no document, no fields, no signing. Code
  requests are throttled (cooldown + a cap per link), verification attempts are capped, and the
  unlock expires after `otp.verified-for`.
- **Closed means closed.** Once an envelope is completed, declined, cancelled or expired, every link
  of it is revoked: the page can only say so (`410 Gone` on every action). The signed PDF reaches
  the parties by e-mail, never through a dead link.
- **Resending kills the previous link for signing.** A resend, a link copy, the next group of a
  sequential envelope, a reminder and a renewal all issue a fresh token; the old one stops opening
  the document, the code step and `/sign` immediately, and the OTP step must be passed again on the
  new link. The old link still says it was *replaced* (when, and to which masked address) and,
  with `link-renewal.enabled`, can ask for a new link mailed to the **registered** address (never
  another). Only the hash of a replaced token is kept. On a closed envelope, or once its recipient
  has signed or declined, a replaced link gets the two statuses and nothing else (no title, no
  addresses). A replaced link records nothing: no `VIEWED`, no event, no IP. Renewals are
  throttled per recipient in the database (cooldown + lifetime cap); each one replaces the
  signer's current link too, so whoever holds an old link can at worst send the signer a few
  mails, never get a link. A sender who fears a leaked link cancels the envelope.
- **Roles.** Reading envelopes and templates needs `READER` or `CONTRIBUTOR`; creating or changing
  them needs `CONTRIBUTOR` — plus `SIGN_REQUESTER` when `require-requester-role` is on. In the
  Community Edition any contributor may send any active PDF (there are no per-document
  permissions); only the initiator can manage an envelope.
- **Every audit entry names a real person.** Signers have no account, yet their actions are
  attributed to their verified e-mail address, never to an anonymous user.
- **Input checks.** Recipient e-mails are unique per envelope, every signer needs a signature or
  initials field, fields must lie inside a real page, and submitted images are size-capped.

---

## 6. REST API

### Initiator — `/api/v1/signatures` (OIDC; `READER` to read, `CONTRIBUTOR` to write)

| Method | Path | Notes |
|---|---|---|
| `POST` | `/signatures` | Create. `send: false` in the body keeps a `DRAFT`; default is send-now. |
| `POST` | `/signatures/{id}/send` | `DRAFT → SENT`; every token is re-issued. `409` if already sent. |
| `GET` | `/signatures?status=` | Envelopes I sent, newest first. |
| `GET` | `/signatures/to-sign` | `SENT` envelopes where I am a pending/viewed SIGNER (matched by e-mail). |
| `GET` | `/signatures/{id}` | `SignatureEnvelopeDTO`: recipients with their fields and values, `reminderCount`, and `linkIssuedAt` / `linkIssuedBy` (when and why the current link was issued: `INVITATION`, `REMINDER`, `RESEND`, `COPY`, `RENEWAL`). |
| `GET` | `/signatures/{id}/events` | The append-only event trail (`SignatureEventDTO[]`). |
| `POST` | `/signatures/{id}/cancel` | Non-terminal envelopes only. |
| `POST` | `/signatures/{id}/recipients/{rid}/resend` | New token, previous link replaced, reminder mail sent. |
| `GET` | `/signatures/{id}/signed-document` | Streams the sealed PDF (`application/pdf`, initiator only). |

### Templates — `/api/v1/signature-templates`

`POST` · `GET` · `GET /{id}` · `PUT /{id}` · `DELETE /{id}` · `POST /{id}/envelopes`
(instantiate: bind every template role to a person, optionally overriding `sourceDocId`).

### Signer — `/api/v1/public/signatures` (no session; `?token=` is the credential)

| Method | Path | Notes |
|---|---|---|
| `GET` | `` | `PublicSignatureView`: envelope, this recipient, their fields, other recipients' filled fields as placements (no values), `myTurn`, `otpRequired`. Status-only before the OTP step and once the envelope is closed (§5). |
| `POST` | `/viewed` | Records the open (IP + user-agent) and flips the recipient to `VIEWED`; same view as `GET`. Records nothing on a closed envelope, nor for a replaced link. |
| `POST` | `/renew` | From a **replaced** link: mails a new link to the registered address, `202 { "maskedEmail" }`. `404` unknown link or `link-renewal` off, `409` current link or not the recipient's turn, `410 ENVELOPE_CLOSED`, `429 RENEW_COOLDOWN` (`retryAfterSeconds`, `Retry-After`) or `RENEW_EXHAUSTED` (`senderEmail`). No body. |
| `GET` | `/document` | The source PDF, inline. `403` until the recipient's OTP step is passed, `410` once the envelope is closed. |
| `POST` | `/otp/request` | `202`. `429` during the cooldown or past the per-link cap, `501` if this deployment has no sender for the recipient's `authMethod`. |
| `POST` | `/otp/verify` | Body `{ "code": "123456" }`. `403` wrong, `410` no / expired code, `429` attempts exhausted. |
| `POST` | `/sign` | Body `{ "fields": [{ "fieldId": …, "value": …, "valueImage": … }] }`. The legacy single-field shape (exactly one of `signatureImage` or `typedName`, applied to every SIGNATURE/INITIALS field) is still accepted. |
| `POST` | `/decline` | Optional `{ "reason": "…" }`; voids the envelope (links revoked) and alerts the initiator. Requires the OTP step when the recipient has one. |

Every action above answers `410 Gone` once the envelope is terminal, past its deadline, or the token revoked.

**A replaced link** (`GET` and `/viewed` only; every action answers `404` to it) gets `410 Gone`
with a JSON body:

- open envelope: `{ "reason": "LINK_REPLACED", "replacedAt", "replacedBy", "maskedEmail", "renewable", "retryAfterSeconds", "senderEmail" }`
  where `replacedBy` is why the newest link went out (`REMINDER`, `RESEND`, `COPY`, `INVITATION`,
  `RENEWAL`); `senderEmail` is set whenever `renewable` is false (renewal off, cap reached, not
  the recipient's turn yet);
- closed envelope, or recipient who signed or declined: `{ "reason": "ENVELOPE_CLOSED", "envelopeStatus", "recipientStatus" }`
  and nothing else. `envelopeStatus` is `EXPIRED` as soon as the deadline passes.

### Example — create and send an envelope

```bash
curl -X POST "$API/api/v1/signatures" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "sourceDocId": "6f1e0f2c-1f2a-4b7d-9d4e-2a5c0e7b1a33",
  "title": "Service agreement",
  "message": "Please sign before Friday.",
  "sequential": true,
  "expiresInDays": 14,
  "locale": "en",
  "recipients": [
    {
      "name": "Ada Lovelace", "email": "ada@example.com",
      "orderIndex": 0, "authMethod": "EMAIL_OTP",
      "fields": [
        { "type": "SIGNATURE",   "page": 2, "x": 0.10, "y": 0.12, "w": 0.30, "h": 0.08 },
        { "type": "DATE_SIGNED", "page": 2, "x": 0.50, "y": 0.12, "w": 0.20, "h": 0.04 },
        { "type": "SELECT",      "page": 0, "x": 0.10, "y": 0.50, "w": 0.30, "h": 0.04,
          "label": "Plan", "options": { "choices": ["Basic", "Pro"] } }
      ]
    },
    { "name": "Legal", "email": "legal@example.com", "role": "CC" }
  ]
}'
```

Returns the envelope with `status: "SENT"`. Add `"send": false` to get a `DRAFT` instead.

---

## 7. Operations

- **Expiry.** An hourly job (`openfilz.signature.sweep.cron`) marks envelopes past their deadline as
  expired and revokes their links. Links stop working at the deadline whatever the job's timing.
- **E-mail languages.** Invitations, codes and completion mails exist in English, French, German,
  Spanish, Italian, Dutch, Portuguese and Arabic, picked from the recipient's language, then the
  envelope's, then the best-ranked language of the creating request's `Accept-Language` header
  (a browser sends its UI language; the body's `locale` always wins), then English. A failing SMTP
  server is logged (`[e-sign] failed to send mail …`) and never blocks signing — which also means
  the initiator does not see a bounced invitation.
- **Audit actions.** `SIGNATURE_ENVELOPE_CREATED`, `_SENT`, `_COMPLETED`, `_DECLINED`,
  `_CANCELLED`, `_EXPIRED`, plus `SIGNATURE_DOCUMENT_SIGNED`, `SIGNATURE_REMINDER_SENT`,
  `SIGNATURE_TEMPLATE_CREATED`, `SIGNATURE_TEMPLATE_DELETED`.
- **Envelope trail** (shown in the Certificate of Completion): `ENVELOPE_CREATED`, `ENVELOPE_SENT`,
  `RECIPIENT_VIEWED`, `RECIPIENT_OTP_VERIFIED`, `RECIPIENT_SIGNED`, `RECIPIENT_DECLINED`,
  `RECIPIENT_REMINDED`, `RECIPIENT_LINK_RESENT`, `RECIPIENT_LINK_RENEWED` (the signer asked for a
  new link; actor = the recipient, with the request's IP), `ENVELOPE_COMPLETED`,
  `ENVELOPE_CANCELLED`, `ENVELOPE_EXPIRED`. A renewal is also audited as `SIGNATURE_REMINDER_SENT`
  in the signer's name (it does not raise `reminderCount`).
- **Replaced links purge.** Once a day (`link-renewal.purge-cron`) the hashes of replaced links
  of envelopes closed (or past their deadline) for longer than `link-renewal.retention` are
  deleted; those links then answer `404`.
- **A failed signature is retried safely.** If sealing fails, the signature is not recorded and the
  signer simply tries again; two last signers finishing at the same moment cannot both complete the
  envelope.
- **Untrusted demo seal notice.** While the seal provider is `self-signed-dev`, the web app shows a
  notice on the signature screens — a reminder to configure a real certificate before production.

---

## 8. What the Enterprise Edition adds

The same envelope engine and API, plus:

- **PDF/A-2b archiving with a trusted, timestamped seal**, validated with veraPDF.
- **Automatic reminders**, **bulk send** from a template, and **embedded signing** for integrations.
- **SMS one-time codes.**
- **In-app notifications**, and per-document control over who may send a document.
- **Webhook events** for every step of an envelope.
