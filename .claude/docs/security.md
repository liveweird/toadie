### Security posture: development vs production mode

#### Local-demo network boundary

Compose publishes the app (:8081), PostgreSQL (:5433), and Mailpit (:8026) on `127.0.0.1` only. Do not widen those
bindings casually: the demo has burned credentials, HTTP, and an unauthenticated mailbox containing reset/MFA emails.
Remote deployment needs a separate production configuration with private secrets, TLS, and private database/mail
services. Existing containers retain old bindings until recreated; editing YAML does not secure a running container
retroactively.

`ktor.development` is env-overridable (`$KTOR_DEVELOPMENT:true`): local `:server:run`/tests default to development mode; **the
Docker image ships `KTOR_DEVELOPMENT=false`** (production mode), and `docker-compose.yaml` explicitly sets it back to
`true` because it is the local plain-HTTP demo. Production mode activates HSTS + HTTPS redirect and three **fail-closed
startup checks**:

- **JWT secret** (`plugins/Security.kt`): blank, the placeholder `"secret"`, the repo-committed compose demo key
  (`dev-only-00366d…`), or the `k8s/templates/secret.yaml` template placeholder (`CHANGE-ME-openssl-rand-hex-32`) → warn
  in development, **refuse to start** in production. Set a strong private `JWT_SECRET`.
- **Seed passwords** (`infra/db/Bootstrap.kt`, module `configureBootstrap`, runs after `configureDatabase`): in
  production mode, if any active account still carries the well-known `changeme` bcrypt hash the app **refuses to
  start**. Setting `ADMIN_INITIAL_PASSWORD` (config `bootstrap.adminInitialPassword`) rotates the V3 seed admin's
  password at startup — idempotent: only applied while the admin still has the seed hash, so an admin-chosen password is
  never overwritten. An applicable nonblank bootstrap value is checked before hashing: the shared minimum of 10
  characters and maximum of 71 UTF-8 bytes apply, and the burned `changeme` / `CHANGE-ME` values are explicitly refused.
  A new salted hash must never disguise the public seed password. Invalid values fail startup in every mode when
  rotation is needed. Once the seed has already been rotated, obsolete bootstrap configuration is ignored; an upgrade
  must not reject an unused legacy initial password. Covered by `BootstrapTest`; seed-mutating tests restore state via
  `TestSeedState.restoreSeedAccounts()` (`TestEnvironment.kt`).

- **Mail transport** (`infra/mail/Mail.kt`): `mail.transport=log` writes outbound email (including reset links and MFA
  codes) into the application log — permitted with a warning in development, **refuse to start** in production; `smtp`
  with a blank host refuses to start in **any** mode. See "Outbound email" below.

(Lettuce has one more fail-closed check — the data-encryption key; it arrives with field encryption at rest, see "Not yet ported" below.)

#### JWT/session model

**JWT/session model** (`auth/Tokens.kt`, `auth/AuthSessionService.kt`, `plugins/Security.kt`): every access/refresh pair
carries a random `jti` and a shared `sid` identifying one login's database-backed family (`auth_sessions`, V25). The
verifier requires signature/issuer/audience/expiry, access `typ`, a non-revoked `jti`, and a LIVE family belonging to
the token's non-wrapping UInt user id. Every request checks the family against the active user's monotonic
`auth_version` in PostgreSQL — acceptance is never cached. Password changes (including bootstrap/reset) and email/role
changes advance that version atomically; deletion fails the active-user check. Same-clock-tick changes invalidate old
access AND refresh tokens, and restoring a role never resurrects an old session. Logout deletes the entire family,
including every superseded refresh generation, without requiring a body; unrelated logins/devices stay alive. Renewal
updates an existing row only, cannot resurrect logout, and never shortens the family's expiry. The older per-jti
blocklist/cache remains an additional defense, not the account/session revocation boundary. Already-authorized in-flight
requests may finish. **Upgrade:** tokens without `sid` are rejected; deploying V25 requires everyone to sign in again.
Session revocation works across instances; MFA challenges and throttles still require the documented single-replica
posture. Configuration: `JWT_SECRET` (above), `JWT_ISSUER` (default `http://0.0.0.0:8081/`), `JWT_AUDIENCE`
(`toadie-api`), `JWT_REALM` (`toadie-api`), `JWT_ACCESS_EXPIRES_IN_SECONDS` (900 — the short-lived bearer the SPA
silently refreshes) and `JWT_REFRESH_EXPIRES_IN_SECONDS` (3600 — pure-sliding: each refresh mints a fresh pair, so an
idle session ends after this window), all in `application.yaml`'s `jwt:` block.

#### An outage reads as 500, never 401

**An outage reads as 500, never 401** (2.18.2; ported from Lettuce v3.16.2 and Flow).
- **Applies when:** changing the JWT `validate`/`challenge` pair in `plugins/Security.kt`, or any lookup that runs
  inside it (`TokenBlocklistService.isRevoked`, `AuthSessionService.isActive`).
- **Requirement:** a structurally invalid token (wrong audience/`typ`, no `jti`, no `userId`/`sid`) is rejected BEFORE
  any database call and answers 401. A revocation or session lookup that THROWS (database unreachable, pool acquire
  timeout) is an outage, not an invalid token. Ktor's JWT provider turns an ordinary throw out of `validate` into a
  plain challenge (it rethrows cancellation; it also catches JVM `Error`s, which therefore still read as a 401 — the
  wrapper does not change that), so `catchingFailures` (`infra/Failures.kt` — the cancellation-safe catch for this path;
  `UrlFetch` and the import loops carry their own justified ones) stashes an ordinary `Exception` under
  `BlocklistFailureKey` on the call, `validate` returns null, and `challenge` answers the catch-all's `500` problem+json
  via `respondInternalError` (logged once at ERROR with the cause, like every unhandled exception) instead of the 401
  the SPA reads as session expiry. `CancellationException` is rethrown untouched. No new audit event: the outage is an
  operational failure, not a security decision.
- **Reference:** `plugins/Security.kt`, `infra/Failures.kt`, `plugins/ErrorHandling.kt` (`respondInternalError`); the
  500 is the spec's already-declared cross-cutting response, so OpenAPI conformance needs nothing new.
- **Enforcement:** `BlocklistOutageTest` (failing blocklist and failing session lookup answer 500; refresh-token,
  jti-less and malformed bearers stay 401 during the outage) and `CatchingFailuresTest`.
- **Exception:** none.

#### SPA session boundaries

Graph controllers and HTTP refresh work belong to one login
family. Decode `sid` only to partition local work, never as proof of authentication; the
server remains the verifier. Refresh within a family preserves pending graph edits, while
sign-out, a different login (including the same user id), and cross-tab session replacement
invalidate them. A delayed 401 or refresh response from an old session must neither restore
its credentials, replay its request, nor clear a newer login. Keep refresh single-flight
within its owning session, and preserve transient-failure behavior. Already-dispatched,
authorized server requests may still finish; client cancellation is not transaction rollback.

#### Token storage & response headers (the XSS posture)

The SPA keeps BOTH tokens in `localStorage` under `toadie.auth.*` (`web/src/api/session.ts` — access, refresh, roles,
userId, disabledFeatures; no password is ever persisted; everything else in localStorage is view state). A deliberate
trade-off, documented rather than hidden: any script running on the origin can read the REFRESH token, i.e. a renewable
session unbound to device/IP revoked by session logout or a credential/identity change — so the real control is keeping
foreign script out. That control is `plugins/SecurityHeaders.kt`, installed unconditionally and pinned by `ServerTest`:
a strict CSP (`script-src 'self'`, `object-src 'none'`, `base-uri 'self'`, `frame-ancestors 'none'`),
`X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`. Consequences: never weaken
`script-src` (no CDN scripts, no `unsafe-inline` — Vite bundles everything same-origin, fonts included), and the SPA
must stay free of `dangerouslySetInnerHTML`/`eval` sinks (currently zero). Cross-application Markdown (a MANUAL rule's
`instructions`, 2.43.0) is rendered by `react-markdown` through `web/src/components/RuleInstructions.tsx` only, and the
guarantees are: no third-party plugin (our own remark plugin `utils/ruleInstructionsTree.ts` runs on the parsed tree);
raw HTML shown as LITERAL TEXT, never as an element or attribute (`skipHtml` stays as a second wall); an element
allow-list; `http(s)`-only link destinations (everything else is plain label text); an image is never an `<img>` (a link
or text "Image: alt"), so nothing loads; at most 4000 characters, cut with "…" before parsing; nesting depth is bounded
twice: a cheap pre-parse line scan (`utils/ruleInstructionsScan.ts`, counting each line's leading `>`/list markers and
the indentation that nests lists) sends a document that could nest past `MAX_TREE_DEPTH` (24) to plain pre-wrapped text
WITHOUT parsing it (micromark pays for hostile nesting before any depth check can run: 4000 characters of `-<TAB>` cost
0.75 s of main thread, 3 s at 4x CPU, now ~2 ms), and the parsed tree's depth is then bounded iteratively as the second
wall (the same plain, byte-exact text, because a few hundred nested quotes or list levels overflow React's stack); each
link anchor is `dir="ltr"`, its label is its own inline-block box (`.ruleLinkLabel` in `theme.module.css`: a separate
bidi paragraph, one line, ellipsis) and its host hint a `<bdi dir="ltr">`, so no right-to-left context (a U+200F mark,
an override, a stray U+2069/U+2029 or unbalanced U+2066 inside a label) can repaint the host or paint it beside ANOTHER
link's label (fuzzed in headless Chromium: 0 misplaced hints); an anchor never nests (an inner link or image inside a
label is its text only), a label is one line of at most 120 characters (hard breaks become spaces) and every image alt
is cut to 120 characters too, an image counting as "Image: alt" (or "Image") toward the label limit, so no input can
push the real host out of view; the renderer has its own error boundary and a plain-text fallback, and its lazy chunk is
exempt from the global chunk-reload recovery (`utils/optionalChunk.ts`), so a renderer or chunk failure never takes the
dialog down. It builds React elements, so it needs no inline script, `eval` or new CSP source (`img-src` is never
exercised). The ONE third-party `innerHTML` sink in the bundle is `decode-named-character-reference/index.dom.js` (a
micromark dependency): it only ever receives `[0-9A-Za-z]{1,31}` between `&` and `;` and writes to a detached element,
so it is not exploitable. `src/utils/markdownSources.test.ts` pins that `react-markdown` is imported by only
`MarkdownView.tsx` and `RuleInstructionsMarkdown.tsx` and that `rehype-raw` appears nowhere. The dagre graph-layout Web
Worker (`web/src/utils/graphLayoutWorker.ts`, 2.20.0) is a separate hashed same-origin ES-module chunk, which
`script-src 'self'` already covers (no `worker-src`/`child-src` is set, so workers fall back to it): never add
`worker-src 'none'`, and never inline it (`?worker&inline` builds a `blob:` worker the policy blocks). Moving tokens to
httpOnly cookies would trade this for CSRF machinery — revisit only with that full picture.

#### Token answers are never cached (2.74.2)

`POST /login`, `/login/mfa` and `/refresh` answer `Cache-Control: no-store` on
every outcome, rate-limit refusals included: a Setup interceptor in `configureAuthRoutes` keyed on `normalizedPath()`, the
password-reset and SSO idiom. Enforcement: `NormalizedPathTest`, and `RateLimitResponseTest` for the `429`.

#### Audit values cannot break or forge a line (2.74.2)

The one emitter (`audit/Audit.kt`) writes control characters, line
separators, bidirectional controls, quotes and backslashes in a value as `\uXXXX`, because some values come from a caller who
is not signed in (the email of a failed login) and the console exporter prints `key="value"` raw. Never escape at a call site.
The same holds for a library's own lines: the MCP SDK's logger is `OFF`, because it logs an unknown tool name or JSON-RPC method
raw (a key could write fake records, up to its 4 MiB body); a tool's real failure is logged by `integration/McpTools.kt`. A
library that logs caller text gets the same treatment in `logback.xml`. Enforcement: `AuditTest`, `LogbackConfigTest`.

#### Login timing equalizer

**Login timing equalizer** (`auth/AuthRoutes.kt` + `TIMING_EQUALIZER_HASH` in `auth/Passwords.kt`): an unknown email
pays a full, discarded bcrypt verify against a fixed cost-12 hash so its 401 takes as long as a wrong password's —
without it, response timing is an account-enumeration oracle (the reset path equalizes via async processing; login
equalizes in-line).

#### Passwordless accounts (V48)

A `users.password_hash` of NULL is an account with no password (SSO-only; schema in `persistence.md` "V48"). Every
password check still pays the bcrypt round: `verifyPassword(plain, null)` verifies against `TIMING_EQUALIZER_HASH` and
fails, so the cost matches a wrong password. `POST /login` answers the same 401 body, counts toward the same per-account
lockout, and audits `login.failure` with `reason=no_password`. `POST /password-reset` still answers `202`; the async
worker mints no token, sends no email and audits `password_reset.skipped` (`reason=no_password`). A self-service
`PUT /users/{id}/password` answers a typed `409` (`urn:toadie:password-not-set`) because no current password exists. An
account without a password therefore gets one ONLY from ANOTHER admin (the self path answers `409 password-not-set`, so
a passwordless admin cannot set its own); that stays ALLOWED, the deliberate audited break-glass (`password.changed`),
and afterwards the account has a password and `hasPassword` is true. Enforcement: `PasswordlessAccountTest`. Audit
names: `observability.md`.

#### Per-account login lockout

**Per-account login lockout** (`auth/LoginThrottle.kt`, wired in `configureAuthRoutes`): after
`security.lockout.threshold` (default 5, `$LOGIN_LOCKOUT_THRESHOLD`) consecutive failures for one submitted email,
`/login` answers `429` for `security.lockout.durationSeconds` (default 900, `$LOGIN_LOCKOUT_DURATION_SECONDS`) — even
with the correct password, and regardless of whether the account exists (no enumeration signal). A success resets the
counter. In-memory and per-instance by design (single-replica deployment; a restart only resets the throttle).
Complements the per-IP `RateLimit` bucket, which rotating hosts sidestep. The lockout 429 is **thrown**
(`TooManyRequestsException`), never `respondProblem`ed directly — StatusPages' generic 429 status handler rewrites any
non-StatusPages 429, so only the exception path keeps the specific detail. Tests: `LoginThrottleTest` (unit, injected
clock) + `LoginLockoutTest` (route). The SPA maps login 429s to a generic localized sign-in-throttling message
(`auth.accountLocked`), covering account lockout, IP limits, and MFA capacity. An email longer than 254 characters is
rejected with a plain `400` before the lockout logic ever runs (`auth/AuthRoutes.kt`, sharing `users/MAX_EMAIL_LENGTH`)
— no stored account can exceed that length, so this carries no enumeration signal.

#### Self-service password reset

**Self-service password reset** (`auth/PasswordResetRoutes.kt`, V26): public
`POST /api/v1/password-reset` accepts `{email}` and returns uniform `202`; active-account lookup,
token issuance, and email delivery happen asynchronously, with no password/session mutation.
Unknown and deleted accounts send nothing. Each link has a cryptographically random 256-bit,
43-character base64url token; only its SHA-256 digest, user id, captured credential epoch, and
expiry are persisted. TTL is `PASSWORD_RESET_TOKEN_TTL_SECONDS` (default 900, range 1–3600).
Multiple requested links may coexist; requesting another must not revoke a usable link.
Failed delivery revokes the new grant only. Email uses the recipient's stored EN/PL language.

The link is `MAIL_APP_URL/reset-password/confirm#token=…`. Only configured origins are accepted:
HTTPS in production, HTTP also allowed in development, no path prefix/userinfo/query/fragment.
Missing/invalid origin or disabled mail yields `503`. Never trust the request Host header.
The fragment never reaches HTTP access logs; the SPA removes it from history and holds the grant
only in component memory. Loading/opening the page does not validate or consume a grant.

Public `POST /api/v1/password-reset/confirm` takes `{token,password}`, checks the grant before
password validation/bcrypt, then locks the active user and rechecks expiry/epoch in PostgreSQL.
Grant consumption, password/hash/epoch update, and sibling-grant deletion are ONE transaction
(`PasswordResetService.complete` + `users.updatePasswordInTransaction`). Competing confirmations
have one winner across instances. Password/email/role changes and deletion invalidate stale grants.
Malformed/unknown/expired/used/epoch-stale grants all return `401`; invalid passwords return
`400` without consumption (minimum 10 characters, maximum 71 UTF-8 bytes). Success is `204`
with no auto-login: all existing sessions and pending MFA challenges become invalid, while MFA
remains enabled for normal sign-in. A best-effort localized notification contains no password
or reset token; delivery failure cannot undo success. If the response is lost, try signing in
with the chosen password or request another link, never treat retry's `401` as proof of failure.

Request throttling remains per email (default 60 seconds, `PASSWORD_RESET_MIN_INTERVAL_SECONDS`)
plus per IP (5/min production, 100/min development, `PASSWORD_RESET_RATE_LIMIT_PER_MINUTE`);
confirmation has a separate 10/min per-IP bucket in every mode. Throttles/MFA are still
instance-local: do not scale replicas on the strength of persisted reset grants alone.
The feature's Setup interceptor sets `Cache-Control: no-store`, including pre-handler 429s. Audit events record requests, link delivery/failure,
confirmation/rejection, and notification failure; never raw tokens/passwords or mail-provider
exception messages (which can contain message bodies). Development log mail deliberately reveals
link credentials and MUST remain inaccessible outside the local demo.

Tests: `PasswordResetServiceTest` (injected-clock expiry, digest storage, concurrency, epoch/CAS),
`PasswordResetTest`/`PasswordResetConfirmationTest` (routes, delivery/notification failure,
revocation, MFA, throttles), `LocalizedEmailTest`, frontend confirmation tests, and the Mailpit
browser journey. The design follows the [OWASP reset guidance](https://cheatsheetseries.owasp.org/cheatsheets/Forgot_Password_Cheat_Sheet.html).
Lettuce was inspected but still has the replaced emailed-password design; retain the existing
mail/localization/throttle primitives, not that weakness. `POST /api/v1/password-reset`
likewise rejects an over-254-character email with a plain `400` before the per-email throttle
ever sees it (sharing `users/MAX_EMAIL_LENGTH`); `LoginThrottle` and `PasswordResetThrottle`
also replaced their "prune only once already oversized" pruning with a fixed-256-call
maintenance cadence plus a hard `MAX_TRACKED` capacity eviction (locked-out `LoginThrottle`
entries are never evicted to make room).

#### Per-IP login bucket

**Per-IP login bucket** (`security.rateLimit.loginPerMinute`, `$LOGIN_RATE_LIMIT_PER_MINUTE`, registered in
`configureRateLimits`): blank **follows the mode** — 10/min in production, 1000/min in development — and an explicit
number pins it in either mode (the `http.exposeOpenApi` idiom). Development is lifted because the e2e suite drives its
logins from one host and would otherwise sleep out the bucket; **the per-account lockout above is the actual brute-force
defence and is identical in both modes**. The sibling `refresh` bucket defaults to 30/min in both modes and is pinnable
via `security.rateLimit.refreshPerMinute` (`$REFRESH_RATE_LIMIT_PER_MINUTE`). `RateLimitResponseTest` and `LoginTest`
pin the value to `10` explicitly, since tests run in development mode.

#### Per-IP integration bucket

**Per-IP integration bucket** (`security.rateLimit.integrationPerMinute`, `$INTEGRATION_RATE_LIMIT_PER_MINUTE`,
registered beside the login bucket in `configureRateLimits` — Ktor installs `RateLimit` once — and applied to every
integration route (`/integration/graphql`, `/integration/graphql/schema`, `/integration/mcp` and, since 2.39.0, the
eight `/integration/conformance/v1` routes — six rule routes (the waiver push since 2.42.0) and, since 2.41.0, `due` and
`results`) in `integration/Integration.kt`): the same mode-following rule — blank is 300/min in production, 3000/min in
development (the e2e GraphQL smoke and the Playwright suite drive from one host), a number pins it. It fronts
authentication, so a bearer-less flood is throttled per client address before it can write more than its
`integration.auth_failed` lines. The 429 is Ktor's, not audited; limits, the NAT caveat and the
admission-after-authentication order live in `integration-api.md` "Deployment and limits". `RateLimitResponseTest` pins
the bucket and the resolution rule (`integrationRateLimit`).

#### Per-user conformance attestation bucket

**Per-user conformance attestation bucket** (2.40.0, `conformance.attestationsPerMinute`,
`$CONFORMANCE_ATTESTATIONS_PER_MINUTE`, 1..600, default 30): registered in `configureRateLimits` like the others,
mounted on `POST …/conformance/{key}/attestations` AND on the re-check request (`POST …/conformance/{key}/recheck`; ONE
bucket per user covers both, so they share the allowance) ONLY inside `authenticate` and keyed by the verified `userId`
claim, never the address (the telemetry bucket's rule). It answers `429` + `Retry-After` right after the `401` — the
order and the rest live in `.claude/docs/conformance.md` "The attestation write". `ConformanceAttestationRateLimitTest`
pins it.

#### Per-user bucket on the heavy reads

- **Applies when:** adding or changing a route that reads the whole workspace for one answer (a graph, an Errors report, an
  export), in either world.
- **Requirement:** mount it with `heavyReads { … }` inside `authenticate`. The six reads (`GET …/entities/graph`,
  `…/entities/errors`, `…/files/graph`, `…/files/errors`, `…/files/export` and
  `…/conversion-mappings/{id}/catalog-documents`) share ONE bucket per verified user, so one account cannot keep the read
  ledger's room and its waiting places from everybody else. `security.rateLimit.heavyReadsPerMinute`
  (`$HEAVY_READ_RATE_LIMIT_PER_MINUTE`): blank follows the mode, 120 a minute in production and 100,000 in development (the
  load probe reads as one account); a number pins it, and below 1 refuses to start. Over it: Ktor's `429` with
  `Retry-After`, not audited, before the ledger is asked. It bounds how often, not how many at once: the ledger does that.
- **Reference:** `infra/concurrency/HeavyReads.kt`, `auth/RateLimits.kt` (every bucket; the module runs before the route
  modules, because a route can only mount a bucket that is already registered).
- **Enforcement:** `RateLimitResponseTest` (all six share the bucket, per user and not per address, pages stay off it; the
  limit's resolution); manual review for a new whole-workspace read.
- **Exception:** the machine reads under `/integration/` (their own per-key and per-address buckets), and the paged reads,
  writes and imports.

#### Instance-local TTL stores

- **Applies when:** adding or changing an in-memory, expiring, bounded keyed store (a challenge, hand-off, replay set).
- **Requirement:** it is a thin policy over `infra/concurrency/BoundedTtlStore` — no second map, lock or sweep. The
  policy class owns key generation, the expiry verdict on read, its exception type and its audit reasons; capacity and
  TTL numbers stay in the policy class.
- **Reference:** `infra/concurrency/BoundedTtlStore.kt`; `MfaChallenges`, `SsoHandoffs`, `SsoSeenStates`; BACKLOG
  "Remove instance-local state before allowing multiple app replicas".
- **Enforcement:** manual review; `BoundedTtlStoreTest` pins the primitive's contract.
- **Exception:** the per-principal throttles `LoginThrottle` and `PasswordResetThrottle` (never-refusing recency maps
  with cadence maintenance; `LoginThrottle` never evicts an active lockout) stay their own pair.

#### Email MFA (opt-in)

**Email MFA (opt-in)** (`auth/MfaChallenges.kt` + `auth/MfaEmail.kt`, wired in `configureAuthRoutes`): a per-user second
factor behind the `MFA` feature flag — **the one inverted-default flag**: `V13` seeds every existing user as
MFA-disabled and `UserService.create` inserts the disabled row for every new user (admin create and test seeds both
funnel through it), so MFA is OFF until an admin removes the row via the features PUT (the per-user editor or the
`/feature-flags` bulk screen; mind the wholesale-replace semantics — a PUT whose disabled set omits `MFA` ENABLES it,
including the "empty array re-enables everything" idiom). With MFA enabled, `POST /login` with correct credentials
answers `200 MfaChallengeResponse {mfaRequired, challengeId, expiresAt}` instead of tokens (the branch runs AFTER
`verifyPassword`, so nothing about enumeration or lockout changes; `login.success` is deliberately NOT emitted); a
6-digit code (`generateMfaCode`, `auth/Passwords.kt`) is held in the in-memory challenge store (config
`security.mfa.codeTtlSeconds` default 300 `$MFA_CODE_TTL_SECONDS`, `security.mfa.maxAttempts` default 5
`$MFA_MAX_ATTEMPTS`; per-instance like the throttles — a restart just means signing in again) and emailed in the user's
stored language (V18, EN fallback); a delivery failure logs only
the exception CLASS NAME (`login.mfa_send_failed`'s `errorType` field and the paired log line —
the reset path's rule, `.claude/docs/observability.md`), never the exception object or its
message, since the message body carries the 6-digit code. `POST /api/v1/login/mfa` `{challengeId, code}` (own per-IP
bucket `"mfa"`, hardcoded 10/min in every mode) exchanges it for the ordinary `LoginResponse` — one fresh
`userService.read` first, checking the challenge's captured `auth_version` (password or identity/role changes and
deletion invalidate the pending challenge with the same uniform 401); session registration checks that epoch again under
a row lock; every failure mode (unknown/expired/wrong code/attempt cap) is a **uniform 401**, reasons live only in the
`login.mfa_failure` audit event; challenges are single-use. **Bounded admission:** at most 10,000 live challenges exist
per instance. Expiry cleanup, capacity checking, and insertion form one atomic admission operation. At capacity, login
returns conformant `429`, audits `login.mfa_capacity_rejected`, and queues no email; existing challenges remain valid
and expired or consumed entries free capacity. **Mail-less deployments fail closed**: on `MAIL_TRANSPORT=disabled` an
MFA-enabled login answers `503` (`login.mfa_unavailable`) — don't enable MFA flags on the k8s default `disabled`
transport; the features PUT keeps working, so an admin can always flip a flag back. SPA: the Login card's second step
(`PinInput`, `auth.mfa*` keys). Tests: `MfaChallengesTest` (pure store) + `MfaLoginTest` (route matrix); e2e
`mfa.spec.ts` drives the emailed code through Mailpit.

#### Swagger/OpenAPI gate

**Swagger/OpenAPI gate** (`plugins/Http.kt`): `/openapi` (UI + spec) is served only in development mode, or when
`http.exposeOpenApi` (`$HTTP_EXPOSE_OPENAPI`) is explicitly `"true"` — blank follows the mode, `"false"` hides it even
in dev. Bearer auth cannot protect a browser-loaded UI (page loads carry no `Authorization` header), hence a gate rather
than `authenticate {}`.

#### Accounts are admin-managed

There is no self-signup: administrators create accounts at `/users/new`. The initial password is generated CLIENT-side
(`web/src/utils/password.ts`, 96 bits) and shown to the admin exactly once in the reveal modal — the server stores only
the bcrypt hash and no response ever carries plaintext; users rotate it via the Change password page (the existing
`PUT /users/{id}/password` rules). Deletion is the soft-delete convention plus two guards: no self-delete (403) and the
last active administrator can be neither deleted nor demoted (409). Service accounts (V41, 2.15.0) are the one
exception: created only alongside an integration client, never able to sign in, and hidden from the management surface —
`.claude/docs/authorization.md` "Service accounts (V41)".

#### Canonical email identity

Emails are folded to `trim().lowercase()` (`canonicalEmail` in `users/Validation.kt`) at EVERY entry point — login and
`findWithIdByEmail` itself (defense-in-depth) today, and every future create/update/import — so one mailbox is one
account and a padded/case-variant login matches (and shares one lockout bucket). The V1 partial unique index stays
byte-wise (all writes are canonical).

#### Request body ceiling

`RequestBodyLimit` (installed in `plugins/Http.kt`, `MAX_REQUEST_BODY_BYTES` = 10 MiB) rejects oversized bodies with a
413 problem (mapped in `plugins/ErrorHandling.kt`) before any receive/validation work — a memory-DoS backstop, not a
business rule; field-level `maxLength` validation rejects oversized values far earlier on ordinary payloads. Declared in
the spec on the body-heavy catalog operations (create, replace, import, sync) and covered by `PayloadValidationTest`.

- **Applies when:** a request body is read through `call.receive` (every JSON route, the public login included) — and
  the global ceiling must mean the same on a `Content-Encoding` body.
- **Requirement:** the 10 MiB ceiling counts DECODED bytes, through ONE decoding stage. `plugins/Http.kt` installs
  `Compression` with `maxDecodedContentLength = MAX_REQUEST_BODY_BYTES` (Ktor 3.6's default is `-1`, unbounded: before
  2.42.2 a few KiB of gzip inflated to any size on any receive route, `RequestBodyLimit` counting only the wire bytes)
  and `maxEncodingChainLength = 1` (with `gzip, gzip` the inner stage's output was not bounded by the outer one's cap: a
  CPU burn on the public login's bcrypt pool). A breach throws `PayloadTooLargeException` and answers the same `413`
  (`plugins/ErrorHandling.kt` unwraps it where a channel reader or the converter wrapped it); a chain, a truncated
  stream or non-gzip bytes labelled gzip is the fixed-text `400` ("Request body could not be read" / "Request body is
  invalid or does not match the expected schema"): never a class name (the converter's "Failed to convert request body
  to class <FQCN>" is rewritten), never a `500`. Decompression stays ON for the `/api/v1` routes (a legitimate client
  may gzip a large import). The integration routes (`/integration/*`, MCP and GraphQL included) refuse ANY non-identity
  `Content-Encoding` with a `400` after authentication (`requireIdentityContentEncoding`, called by
  `authenticateIntegration`): their readers scan and cap the bytes they buffer, and a gzip body would otherwise be
  scanned compressed and parsed inflated (up to the ceiling, past the batch/value/depth caps). The integration readers
  (`receiveBoundedBytes`) do see the DECODED stream when Compression is on, which is why that refusal exists. The
  refusal runs inside `withAdmission` once the permit is held, so the answer order is 401 → per-key 429 → 403
  (`integration.scope_denied` audited) → runner-slot/admission 429 → this 400 → the body readers' own answers.
- **Reference:** `plugins/Http.kt`, `plugins/ErrorHandling.kt`, `integration/Integration.kt`.
- **Enforcement:** `RequestDecompressionTest` (a 20 MiB-inflating gzip and deflate body is a `413` on the public
  `POST /login` and on an authenticated `POST /files`; a 1 MiB-inflating one still decodes; `gzip, gzip`, a truncated
  and a non-gzip stream give the fixed `400` on login, entities and files; a gzip MCP and GraphQL body is refused while
  the uncompressed and `identity` ones are served), `JsonShapeLimitTest` (a gzip bomb on an entity route).
- **Exception:** none.

- **Applies when:** ANY route decodes a JSON request body through `call.receive` (a typed DTO or a `JsonObject`),
  whatever its path: the Port documents (entities, blueprints, imports, bulk change, the conversion bodies) and equally
  the catalog, lens, dictionary and layout bodies (10 MiB of `"a",` in a tags list is ~2.6 M strings).
- **Requirement:** the raw bytes pass a structural scan BEFORE ContentNegotiation builds a tree: nesting depth at most
  `API_MAX_JSON_DEPTH` (128) and at most `API_MAX_JSON_VALUES` (200,000) JSON values (keys excluded), else `400`
  "Request body is too deeply nested or holds too many values" (fixed text, nothing of the body echoed). The rule is
  keyed on the BODY, never the path (a path-keyed version was bypassed by `//api/v1/entities` and `/api/v1/%65ntities`,
  which Ktor's router resolves): an `application/json` or `+json` content type, and a receive type that is not a raw
  stream. Raw-stream receivers (`receiveChannel`, `receiveStream`) are skipped on purpose, because they cap and count
  what they buffer themselves with their own answer order: the conformance attestation and re-check 64 KiB cap still
  answers `413` first (`.claude/docs/conformance.md`), and the integration readers keep `receiveBoundedBytes`. A JSON
  `charset` other than UTF-8 is refused first (a decision, not an omission: `US-ASCII` and `ISO-8859-1` are refused too;
  only UTF-8, spelled any way, or no charset) with a fixed-text `400` ("JSON request bodies must be UTF-8"; the problem
  vocabulary has no `415`; a missing charset is UTF-8), because the byte scan reads ASCII structural bytes that a UTF-16
  body can hide inside other characters. Non-JSON content types are not scanned. The limit is AGGREGATE per body: a
  batch body holds at most 200,000 values and 128 levels in total, so a larger import is split into several requests (a
  batch of 200 entities with a 1,001-element array each is over it and is refused whole; the heap is the reason the cap
  is not raised). The 400 names which limit was hit (depth or values) in fixed text. The bounds sit above every
  legitimate SINGLE document: a maximal 256 KiB entity or blueprint document holds at most 131,072 values, the MCP scan
  allows 100,000 for a 200-document import, a layout document holds about 4,000, a Port document nests a few levels
  (aggregation `query` rules are capped at 10 combinators, about 30 levels); a 10 MiB body of `0,` would otherwise build
  a ~360 MiB tree. The scan (`plugins/JsonShapeLimit.kt`, the scanner in `infra/validation/JsonShapeScan.kt`) is an
  application-level plugin whose position is load-bearing: `application.yaml` registers it BEFORE
  `configureSerialization` (ContentNegotiation must receive the replayed bytes; receive transforms run in install order,
  and that is the load-bearing position; it follows `configureHttp` only because Compression's decoding is its own
  earlier receive transform, so the scan sees the DECODED bytes). A read failure is rethrown from the channel's close
  cause, so a decoded-size `413` is never turned into a `400` or a scan of a truncated body. It runs where
  `call.receive` runs: after authentication and the handler's own guards (401 and 403 keep winning) and at the position
  of a malformed body's `400` (a PUT to a missing id with an over-deep body answers `400`, as with a syntactically
  malformed one; the 404-before-validation rule is about the service's own `validate*`, which this is not). Consequences
  to know: ONE over-deep or over-wide row refuses the WHOLE import/check batch with this `400` (the scan sees the batch
  body, so it is not an `INVALID` row), and an entity stored before 2.42.2 (or through MCP `import_entities`, whose cap
  is 512 levels, `MCP_MAX_JSON_DEPTH`) that nests deeper than about 125 levels can no longer be PUT, synced or
  re-imported through REST.
- **Reference:** `plugins/JsonShapeLimit.kt`, `infra/validation/JsonShapeScan.kt`, `integration/McpBodyScan.kt` (the MCP
  caps over the same scanner), `.claude/docs/integration-api.md`.
- **Enforcement:** `JsonShapeLimitTest` (every entity, blueprint and conversion route refused deep and wide, plus a
  catalog, lens and layout body; `//` and `%65` paths; a UTF-16 body refused; 401/403 first; a gzip body scanned
  decoded; a 200-document, 60,000-value import still accepted), `McpBodyScanTest` (the scanner),
  `ConformanceAttestationTest` (the attestation `413`-first order through the streaming reader).
- **Exception:** the raw-stream receivers above (their own caps) and non-JSON content types.

- **Applies when:** a decision is keyed on a request path string: a header, a status, a body rule (today the negative-id
  `400`, the SSO callback's redirect answer, the password-reset and SSO `no-store` interceptors, the Swagger CSP
  exemption).
- **Requirement:** use `normalizedPath()` (`plugins/RequestPath.kt`), never `request.path()`: Ktor's router resolves
  `//api/v1/x` and `/api/v1/%78` to the same handler, so a raw comparison skips the decision for them. It drops empty
  segments, percent-decodes each segment ONCE (its result is decoded text and is never decoded again: a second decode
  turns `%25` into a lone `%` and throws), keeps an encoded slash INSIDE its segment as `%2F` (the router does not split
  there), resolves dot segments, and is total (a malformed escape such as `%` or `%zz` stays as written, never an
  exception). The Swagger exemption from the strict CSP is exactly `/openapi` and `/openapi/documentation.yaml`, and
  only while Swagger is served: the SPA's catch-all answers every other URL (`/openapi-x`, `/openapi/x`, `/openapi%2Fx`)
  with the app shell, which needs the strict policy.
- **Reference:** `plugins/RequestPath.kt`, `plugins/SecurityHeaders.kt`, `plugins/ErrorHandling.kt`.
- **Enforcement:** `NormalizedPathTest` (each site with `//`, `%`-encoded and `%2F` paths; a malformed escape signed out
  is never a `500` and logs no ERROR line, written by hand against the real Netty engine because the ktor client refuses
  to build a lone `%`).
- **Exception:** none.

#### Non-finite numbers

- **Applies when:** a JSON number can reach storage or an encoder: an entity property or relation, a bulk-change value,
  a blueprint definition (`default`, `enum`, the open sub-trees, the typed `minimum`/`maximum`/`exclusive*` bounds), a
  graph-layout coordinate, a computed (calculation/aggregation) result.
- **Requirement:** a literal such as `1e999`, `-1e999` or the unquoted `NaN`/`Infinity` (ContentNegotiation decodes
  leniently, so they parse) is refused or absent, never encoded: kotlinx refuses to ENCODE a non-finite double, which
  before 2.42.2 was a `500` at the document-size encode (and, for a stored aggregation result, on every later read).
  `JsonPrimitive.isFiniteNumber()` (`blueprints/PropertyValidation.kt`) is the one "is a number" test;
  `containsNonFiniteNumber()` walks nested values. `validateEntityRequest` refuses one anywhere in
  `properties`/`relations` (`400`; an import row is `INVALID`, a bulk row `INVALID`), `requireBulkShape` in the bulk
  `value`, `validateBlueprintRequest` in the open sub-trees and the typed bounds, `validateGraphLayout` in a coordinate
  (`400`). A computed value that is non-finite (an aggregation `sum`/`average`/`median` overflowing to `Infinity`, a
  calculation returning an object or array that nests one) is ABSENT, like any other unresolvable computed value.
- **Reference:** `blueprints/PropertyValidation.kt`, `entities/EntityValidation.kt`, `entities/EntityBulk.kt`,
  `entities/EntityAggregation.kt`, `entities/EntityComputed.kt`, `users/GraphLayout.kt`.
- **Enforcement:** `EntityNonFiniteNumberTest` (entity, import row, bulk value, blueprint definition, both layout routes, an overflowing aggregation read).
- **Exception:** none.

#### Request payload validation (convention — API-SEC-003/API-ERR-005)

Mutating routes validate payloads up-front and throw `BadRequestException` (→ `400` + `ProblemDetail`) instead of
letting oversized/blank values die in the DB as `500`s. One cross-cutting example: password ≥ `MIN_PASSWORD_LENGTH` (10)
chars AND ≤ 71 UTF-8 bytes (`validatePassword` + `MIN_PASSWORD_LENGTH` / `MAX_PASSWORD_BYTES` in `auth/Passwords.kt` — **the
bcrypt ceiling**: longer input makes bcrypt throw, and the 500-vs-401 split would be an account-enumeration oracle, so
login's `verifyPassword` guards it too). Declare limits as `maxLength` in the OpenAPI spec. The public sign-in codes are
bounded at exactly the length the server issues them — `/login/mfa` `challengeId` 32 and `code` 6
(`MAX_MFA_CHALLENGE_ID_LENGTH`, `MAX_MFA_CODE_LENGTH`), `/login/sso/exchange` `code` 43 (`MAX_SSO_HANDOFF_CODE_LENGTH`)
— so a longer value is a plain `400` before it reaches its store's lock (`MfaLoginTest`, `SsoLoginTest`;
`MfaChallengesTest`/`SsoStoresTest` pin issued length = bound). A validation failure that must name EVERY violated rule
(the catalog strict save, the entity save) throws a subclass of `infra/validation/InvalidPayloadException` — the one
findings-bearing 400 shape, RFC 7807 plus a `findings` array in a feature-typed problem DTO
(`CatalogFileInvalidProblem`, `EntityInvalidProblem`) — so `plugins/ErrorHandling.kt` renders both through one handler
and imports no feature package. Keep new validators feature-local and enforce them **after** the authz guard (403 wins
over 400). Covered by `PayloadValidationTest`. These findings-bearing semantic rejections answer `400`, never `422` — a
deliberate, registered gap (`API-ERR-002` in `api-guidelines/API-GUIDELINES.md`'s known-gaps register).

#### YAML comparison resource bounds

A valid API definition can contain enough short lines
to make an unrestricted LCS matrix exhaust the browser's memory. The SPA gates detailed
diffs by combined characters, combined lines, and full matrix cells before allocating it
(`web/src/utils/yamlDiff.ts`; exact budgets in `.claude/docs/web/catalog-files.md`). Oversized comparisons show
both complete canonical documents as plain React text in two scrollable blocks, without
per-line DOM creation. This is a presentation fallback, not a validation bypass or an
upload limit: parsing/rendering the full document still costs work proportional to its
size, and the normal validation and explicit overwrite confirmation remain in force.

#### Outbound URL fetch (SSRF posture)

`infra/fetch/UrlFetch.kt` (relocated from `catalog/` in
2.9.0 when entities gained their own source references — one shared bounded fetcher/pool behind
`POST /api/v1/files/fetch`, `POST /api/v1/entities/fetch`, and, since 2.10.0, the ADMIN-only
`POST /api/v1/blueprints/fetch`) serves the catalog import page/repo-sync modal, the ontology
import page/entity sync modal, and the Blueprints list's sync modal alike. Guards, in order:
absolute `https` only, no userinfo, non-blank host, URL ≤ 2048 chars (`parseFetchUrl`); then
EVERY resolved address must be public (`resolveFetchTarget` / `requirePublicAddresses`). Loopback, site-local, link-local, any-local, multicast,
IPv6 ULA `fc00::/7`, CGNAT `100.64.0.0/10`, `192.0.0.0/24`, benchmarking `198.18.0.0/15`,
NAT64 `64:ff9b::/96` embedding a non-public IPv4, an UNFOLDED IPv4-mapped IPv6 address
(`::ffff:a.b.c.d` as a raw 16-byte `Inet6Address`, which `InetAddress.getByName` would have folded to
IPv4 but a custom resolver or `Inet6Address.getByAddress(host, bytes, scope)` does not: bytes 12-15 are
judged as the IPv4 they embed, so `::ffff:169.254.169.254` is refused and `::ffff:1.1.1.1` stays
allowed), and the tunnel prefixes that embed an IPv4 target, 6to4 `2002::/16` and Teredo `2001:0::/32`
(blocked outright, a public target included), IPv4-compatible `::a.b.c.d` (the deprecated `::/96`), the SIIT prefix
`::ffff:0:0:0/96`, the local-use NAT64 prefix `64:ff9b:1::/48`, and the IPv4 blocks `0.0.0.0/8` and `240.0.0.0/4` are
refused, as are unresolvable hosts (`64:ff9b::/96` toward a public IPv4 and every public v4/v6 address stay allowed;
`UrlFetchTest`).
Guard rejections retain the uniform **400** `FETCH_URL_INVALID_DETAIL`. Audits remain
`catalog_file.fetch_blocked` / `catalog_file.fetched` for the files route, `entity.fetch_blocked` /
`entity.fetched` for the entities route (since 2.9.0), and `blueprint.fetch_blocked` /
`blueprint.fetched` for the blueprints route (since 2.10.0), plus `*.fetch_failed` on each route for a fetch
that ended in a `502` (2.74.2; the address as typed, which a full fetch pool leaves unjudged) — with scheme/host
and the recognised provider and project ONLY, never
the full URL or upstream exception text (either may contain query-string credentials). Like
`catalog_files.source_url` and `entities.source_url`, `blueprints.source_url` is served IN FULL
to every authenticated user in this shared workspace (the blueprint registry's own "ADMIN-curated,
readable by everyone" rule) — do not embed secrets in any of the three kinds of source reference.

#### Validated destinations, including connection time

The OkHttp transport resolves the
canonical URL hostname once and rejects an empty result or any non-public address. It copies
the approved address bytes into a per-fetch snapshot; its `Dns` hook supplies only that
snapshot and rejects an unexpected hostname. The request keeps the logical URL hostname for
TLS certificate verification, SNI, and Host. Numeric literals must pass the same address
checks; they cannot introduce a different connection-time destination. Each fetch owns a
private zero-idle connection pool, evicted on completion, so pooling/coalescing cannot reuse
another fetch's authorization. Both redirect settings are disabled, and direct connections
(`Proxy.NO_PROXY`) prevent a system proxy from resolving a different destination. The
physical socket is also created with `Socket(Proxy.NO_PROXY)`: disabling only OkHttp's
proxy setting still lets Java's default socket consult a SOCKS proxy. Its socket factory
supports only unconnected socket creation; unused connected overloads fail closed. No global
resolver or permissive TLS verifier is installed. The transport is the already-present,
lockfile-pinned OkHttp version, now declared as a direct dependency.

#### One deadline, including the body

The fetch's 10-second budget covers queueing,
validation/DNS, connection/TLS/headers, and completion of the entire body; it is not a fresh
budget per stage or chunk. Synchronous transport and body reads run in the same bounded
worker task as DNS. Reads enforce **1,048,576 bytes**, accept exactly that limit, and abort
on overflow. `Accept-Encoding: identity` disables transparent decompression, keeping the
limit on the upstream representation. Non-200 responses are rejected before follow-up or
body draining; failure and cancellation close the exchange. Own-deadline expiry, exhausted
worker capacity, connection/body I/O failures, redirects, non-200 status, and oversize remain
safe `BadGatewayException` → **502**. Caller cancellation, including an enclosing timeout,
propagates unchanged. Application retries and automatic connection retries are disabled;
`503 Retry-After: 0` must not trigger a hidden status retry. No partial success is returned.

#### Native DNS limitation and bounded containment

The entire exchange uses a shared daemon
pool capped at four workers and sixteen queued tasks, with rejection mapped to 502.
Cancellation interrupts the task, removes queued work, cancels any attached HTTP call, and
releases the waiting coroutine. A native resolver may ignore interruption and occupy one of
those four workers until the OS returns; this can exhaust fetch availability, but cannot
create an unbounded population of stranded resolver workers. Cancelled resolution must never
initiate a later HTTP request. Address pinning closes the previous resolve-check/connect
rebinding gap and removes the JDK transport's second DNS lookup; it does not claim Java can
forcibly terminate native DNS. Do not replace the pinned resolver with `Dns.SYSTEM`, share
connection pools between fetches, or move body/connection work onto an unbounded executor.

#### Compatibility

Hosts requiring a system HTTP or SOCKS proxy now fail safely because
this path requires direct outbound HTTPS. Normal TLS trust and hostname checks remain in force. Stored
`source_url` is still served IN FULL to all authenticated users in this shared workspace, so
do not embed secrets in source references. Safe 502 details retain the upstream HTTP status
for diagnosis, only after the public-host check. Internal target-resolution, timeout,
executor, and client-customization seams support local fixtures and a test-only trusted CA;
production uses the full default guard chain and ten-second budget.

#### Operator-configured outbound HTTP

`infra/fetch/OperatorHttp.kt` is the second, deliberately narrow outbound client: the SSO issuer's discovery, JWKS and
token endpoints are deployment configuration (like the SMTP host), may sit on a private network, and so cannot go
through `UrlFetch`'s public-address guard.

- **Applies when:** the server calls an endpoint named by operator configuration or by the configured issuer's own
  discovery document (today only `auth/sso/`), never one a user or request supplied.
- **Requirement:** such calls use `OperatorHttp` only. It has no address rule, so it is never handed a URL taken from a
  request, and `UrlFetch`'s address rule is never widened to admit private hosts. Scheme: `https` only, plus `http` when
  constructed with `allowHttp = true` (the caller passes it in development mode only); userinfo or a blank host is
  refused. Hardening mirrors `UrlFetch`: no redirects (a 3xx is returned as a status, `Location` ignored),
  `Proxy.NO_PROXY` and a direct socket, no cookie jar, no retries, a fresh zero-idle connection pool per call,
  `Accept-Encoding: identity`, the 1,048,576-byte cap on `Content-Length` and while streaming, one 10-second deadline
  over the whole exchange, caller cancellation propagating unchanged. Its own daemon pool (`operator-http`, 2 workers, 8
  queued, `AbortPolicy`) keeps a stalled IdP from starving user fetches and the reverse. Any HTTP status is a normal
  `OperatorResponse` (the token endpoint answers a failed exchange as a JSON 400); every other failure is one
  `OperatorHttpException(kind, scheme, host)` (`INVALID_URL`, `TIMEOUT`, `UNAVAILABLE`, `TOO_LARGE`, `BUSY`) whose
  message never carries a path, query, form field, credential or body. `postForm`'s `client_secret_basic` header is
  `Basic base64(urlencode(id):urlencode(secret))` (RFC 6749 section 2.3.1). The class logs nothing and emits no audit
  event; the SSO caller audits, with scheme and host only.
- **Reference:** `infra/fetch/OperatorHttp.kt`; the user-URL counterpart above ("Outbound URL fetch (SSRF posture)").
- **Enforcement:** `OperatorHttpTest` (redirect not followed, cap by `Content-Length` and chunked, deadline,
  scheme/userinfo refusal, pool saturation, urlencoded Basic header, no secret in failures or logs); the
  construction-site pin in `SsoConfigTest` asserts `OperatorHttp` is constructed only under `auth/sso/`.
- **Exception:** none.

#### Provider metadata calls (2.64.0)

The Source locations page asks GitHub's and GitLab's PUBLIC REST APIs when a repository file was last modified
(`infra/fetch/GitHostClient.kt`, `SourceRemoteStates.kt`; `port-data-model.md` "Source locations").

- **Applies when:** the server calls a git provider's API on a user's behalf about an address a user stored (the
  remote-state route and the `source` lookup of `POST /entities/fetch`).
- **Requirement:** every call goes through the shared `UrlFetcher` (`exchange`), so it keeps the SSRF guard, the
  10-second deadline, the bounded `url-fetch` pool, no redirects, no proxy, no retries and no widened address rule —
  this is NOT a third outbound client. The URL is built from the parsed repository file and a FIXED provider origin
  (`api.github.com`, `gitlab.com`) with `HttpUrl.Builder`, never from the stored address; the same holds for the content
  address at a commit that the entity fetch downloads from (`raw.githubusercontent.com`, `gitlab.com`); no cookie is
  ever sent, and no token or `Authorization` header unless the operator configured a source-host token for that provider
  ("Source host tokens" below — without one, a private repository or a self-hosted GitLab reads as not found). At most
  TWO lookups, plus one token-bearing download (2.67.0), are in flight process-wide (suspending semaphores, below the
  pool's four workers, so a slow provider cannot starve a user's content fetch — except through a hanging native DNS
  lookup, which can hold a worker past the bound as it can for any fetch), each bounded at 5 seconds; a fetch-time
  lookup is bounded at 3 seconds including the wait for a permit; the download at the commit it names is one more
  ordinary bounded exchange, and any failure of it (a refusal, a timeout, a blocked answer from DNS) falls back to the
  address the user gave, so neither can fail the fetch. The provider's allowance is one pool for the whole instance, so
  one user's fetch-time lookups stop at 30 calls an hour (the fetch itself goes on), an unreadable file is believed for
  an hour, and an answer that needed no call is never cached. A rate-limited provider is not called again until its
  reset (clamped 1 s – 1 h). Cancellation propagates unchanged. A stored address, its ref or its path never appears in a
  path or query of OUR API, a log line, an audit field or an exception message: the audit carries host, provider and
  project only, and only when a call was actually made. The cache is a `BoundedTtlStore` ("Instance-local TTL stores").
- **Reference:** `GitHostClient`, `SourceRemoteStates`, `UrlFetcher.exchange`; "Outbound URL fetch (SSRF posture)"
  above; "Source host tokens" below for the authenticated variant.
- **Enforcement:** `GitHostClientTest` (two in flight, the per-call bound, a stuck provider beside a plain fetch,
  rate-limit blocking, cancellation), `SourceRemoteStatesTest`, `EntitySourceRemoteTest` (a burst held to two, no
  address in the audit, the fetch lookup never failing the fetch) — all against a local TLS fixture, never a real
  provider; `UrlFetchTest` is unchanged.
- **Exception:** none. A call that carries a configured token additionally follows "Source host tokens" below, which does not widen this rule.

#### Source host tokens (2.66.0)

An operator may give Toadie an optional read-only token for github.com (`SOURCE_GITHUB_TOKEN`) and one for gitlab.com
(`SOURCE_GITLAB_TOKENS`, `gitlab.com=<token>`; `sourceHosts.github.token` / `sourceHosts.gitlab.tokens`), so the Source
locations checks and the three fetch routes (`POST /api/v1/files/fetch`, `/entities/fetch`, `/blueprints/fetch`) can
read files and last-commit facts in the private repositories the token can read, under the provider's larger
authenticated request allowance. Blank (the default) is Toadie exactly as before.

- **Applies when:** a request to GitHub or GitLab carries a credential, or any code reads `sourceHosts.*`,
  `SourceToken`, `SourceTokens` or `GitHostClient.download`.
- **Requirement:** (1) *Binding.* A token is sent only by a `UrlFetcher` built by `SourceTokens` for that provider — the
  ordinary guarded fetcher (unchanged public-address rule, the bounded `url-fetch` pool, no redirects, no proxy, no
  retries) plus an interceptor that adds `Authorization: Bearer <token>` (both providers; OkHttp redacts and strips that
  header) to exactly one of four fixed templates: a `GET` over https to `api.github.com:443` for
  `/repos/{o}/{r}/commits?sha&path&per_page` or `/repos/{o}/{r}/contents/{path…}?ref`, or to `gitlab.com:443` for
  `/api/v4/projects/{p}/repository/commits?ref_name&path&per_page` or `…/repository/files/{f}/raw?ref` — exact method,
  scheme, host, port, path shape and query names, no userinfo or fragment, no empty, `.` or `..` segment. Anything else
  is refused before a byte is sent: never `raw.githubusercontent.com`, never the address a user supplied, never another
  host, never after a redirect answer (a 3xx is a failure, `Location` is not requested) or a fallback. (2) *Templates.*
  A stored or submitted address influences only the project, ref and path, percent-encoded as segments or query values
  of those templates (`GitHostClient.commitsUrl`, `contentApiUrl`, `contentUrl` — `[` and `]` included, so the guard's
  URI parser accepts what the server built; a builder refuses a `.`/`..`/empty segment). A refusal of an address the
  SERVER built is a failed step that falls back, never the user's blocked URL and never a `*.fetch_blocked` event. A
  GitHub contents answer is a file only when its `Content-Type` is `application/vnd.github.raw+json` (a directory
  answers `application/json` with an array, a submodule an object): the body is never parsed. With a token the download
  goes through the provider's API for the resolved commit and path (the one candidate a lookup already resolved; a
  pinned commit id; else each ref/path split in turn) inside the 1 MiB cap. One dispatch (`fetchForCaller` ->
  `GitHostClient.download`) serves all three routes after their own guards, in their own order. (3) *Fallback.* After
  ANY failed token-bearing download except the caller's own cancellation (403, 404, 429, 5xx, a redirect, a timeout, too
  many ref segments, a blocked provider, a spent budget, not a file) the fetch runs exactly what it runs without a token
  (the commit-pinned read, then the address the user gave); if that fails too, ITS error is the answer, as today. The
  whole request — lookup, token read and fallback — has ONE overall deadline of 20 seconds
  (`FETCH_REQUEST_DEADLINE_MILLIS`, answered `502`); each step keeps its own bound. An over-long address
  (`MAX_FETCH_URL_LENGTH`) is refused with the uniform 400 before anything parses it, with or without a token, and
  `parseSourceReference` is safe for any length. (4) *Secrecy.* The token value is read in one place
  (`SourceToken.reveal`, called only by that interceptor), its `toString` is redacted, and it never appears in a
  response, a log line, an audit field, an exception message, a span or a problem body; a malformed value (quotes, a
  pasted `github.com=` prefix, spaces) refuses to boot naming the key only. (5) *Rejection.* A 401 rejects the token:
  ONE log line without the token per 10 minutes (`SourceTokens.noteRejected`), the token is left alone for that window
  (a download waiting for a permit re-reads it) and everything falls back, so public files stay readable; a lookup that
  finds nothing while the token is rejected answers `FORBIDDEN` and that answer is believed only for the rejected
  window, not an hour. A 403 without a rate-limit signal on a token-bearing lookup is retried once without the token and
  logs ONE spaced WARN naming the variable and saying the token may lack the needed scope; it does NOT reject the token
  for everyone. (6) *Allowance and budgets.* A provider's block ("blocked until") is kept per provider AND per
  credential (a spent unauthenticated pool never blocks the token, nor the reverse); `download` honours it and has a
  permit of its own (one at a time, 2.67.0), so a page of checks on a slow provider never holds up a private file. Each
  user has 30 unauthenticated FETCH-time lookups an hour, 300 token-bearing calls an hour for fetches and, counted apart
  (2.67.0), 300 for the Source locations page's checks (`SourceCallBudgets`, `GitHostClient.budgets`/`pageBudgets`),
  each charged to the caller as it leaves and re-tested inside the permit; a spent fetch budget sends a fetch down the
  fallback path on all three routes, a spent page budget makes a check whose remembered answer is no longer fresh say
  `UNAVAILABLE` with the last good commit and when it was read, without a call. A page check's UNAUTHENTICATED calls are
  charged to no user: the cache, the refresh spacing and the provider's block bound them, and one user can still make
  the other pages' checks wait. A negative answer read without a token that is in use (its allowance or the caller's
  budget was spent) is believed one minute, not an hour: a private file looks missing without the token, and the cache
  is shared. (7) *Audit.* The `*.fetched` and `entity_source.remote_checked` events carry `provider`, `project` and
  `authenticated`; `*.fetch_blocked` carries provider and project only (it does not know whether a token would have been
  used); every failed token-bearing download is audited once per request as `source.token_download_failed` (byUserId,
  provider, project, a fixed status label, calls) — never the address, ref, path or token. (8) *Exposure, in full.* Boot
  logs a WARN per configured token. A token reads ANY file, and the existence and last commit of ANY path, in EVERY
  repository it can read, for EVERY signed-in user (files and entities; blueprints for an ADMIN), up to 1 MiB each;
  content a user imports stays in the workspace, so a revoked token does not unshare what was imported. There is no
  allow-list of projects: the token's own scope is the only control, so use only a token that can be limited. (9) *Freshness.*
  An answer is believed 5 minutes (`OK_TTL_AUTHENTICATED_MILLIS`) when the token itself gave it, instead of 30
  (`OK_TTL_MILLIS`); the negative answers follow (5) and (6).
- **Reference:** `infra/fetch/SourceHostsConfig.kt`, `SourceTokens.kt`, `SourceCallBudgets.kt`, `GitHostClient.kt`
  (`download`, `contentApiUrl`), `UrlFetch.kt` (`fetchForCaller`); `auth/sso/SsoConfig.kt` (the configuration pattern);
  "Provider metadata calls", "Outbound URL fetch (SSRF posture)" and "Instance-local TTL stores" above. **Recommended
  tokens — only ones that can be limited** (checked against what the code calls): GitHub — a fine-grained personal
  access token with **Repository access: only the chosen catalog repositories** and **Contents: Read-only** (Metadata
  read-only is added automatically); GitLab — a project or group access token with the **Reporter** role and the **`read_api`**
  scope. Classic GitHub tokens (`repo` reaches every repository the account can) and GitLab personal access tokens (the
  whole account) are too broad: do not use them. Give each its own expiry.
- **Enforcement:** `SourceHostsConfigTest` (the boot matrix, quotes and prefix refusals, key-only messages, a real boot
  refusing a malformed value, the `reveal()` pin), `SourceTokensTest` (header only on the provider's API origin, the
  binding matrix — port, sibling path, query names, http, other host, POST — refusing before a byte is sent, dot
  segments and brackets in the builders, media-type file detection, every failure falling back, per-credential blocks,
  per-user budgets, the 401 and 403 handling and their once-per-window lines, the rejected-window `FORBIDDEN`, redacted
  renderings, the 5-minute freshness of an answer the token gave, page checks charged to their caller, the one-minute
  belief of a tokenless negative answer), `SourceTokenFetchRoutesTest` (the three routes through the API, the audit
  fields, the failed-download audit, over-long addresses, a spent budget, a plain USER, a page check with its audit and
  charge, the no-token path (its hosts, no credentials, the audit field), the GitLab and first-call 401 fallbacks) — all
  against the local TLS fixture, never a real provider; `TestEnvironment.configureApp` blanks both token keys so an
  exported variable never reaches a real provider from the suite; the `web/src/test/infrastructure.test.js` pin keeps
  the compose, Kubernetes and `application.yaml` entries empty/optional; `UrlFetchTest` is unchanged.
- **Exception:** none. A self-managed GitLab host is not supported: one on a private network would need a widened
  address rule, which is not approved (`BACKLOG.md`).

#### Provider checks switch (2.67.0)

`SOURCE_CHECKS_ENABLED` (`sourceHosts.checksEnabled`, default `true`) is the operator's way to stop Toadie asking GitHub
or GitLab when a file last changed, for a deployment whose outbound access is restricted (every check would wait for a
timeout and be retried each minute).

- **Applies when:** any code makes a last-commit lookup (`GitHostClient.latestCommit`), reads
  `sourceHosts.checksEnabled`, or adds a second caller of `SourceRemoteStates`.
- **Requirement:** with the switch `false` the server makes NO last-commit lookup, whatever tokens are set:
  `SourceRemoteStates.check` answers `DISABLED` for an unpinned repository file (no commit, `change` `UNKNOWN`, never
  cached, `calls` 0 — so no `entity_source.remote_checked` audit and no per-user budget spent) and `lookupForFetch`
  returns the location with no commit (the shape of an exhausted budget), so `POST /entities/fetch` still downloads the
  content. The no-call answers (`PINNED`, `NOT_A_FILE`, `UNSUPPORTED_HOST`) keep their statuses. The value is
  `true`/`false` in any letter case, blank = `true` (compose passes an unset variable as the empty string), anything
  else refuses the boot naming the key only. `SourceRemoteStates` is the only caller of `latestCommit`: a new caller
  must honour the switch.
- **Reference:** `infra/fetch/SourceHostsConfig.kt` (`checksEnabled`), `SourceRemoteStates.kt` (`check`,
  `lookupForFetch`), `Database.kt` (`publishSourceRemoteState`), `.claude/skills/run-stack/SKILL.md` "Source host
  tokens".
- **Enforcement:** `SourceHostsConfigTest` (the parse matrix and the key-only refusal), `SourceRemoteStatesTest`
  (switched off: no provider call from `check` or `lookupForFetch` even with a token, `DISABLED` never cached),
  `EntitySourceRemoteTest` (the route answers `DISABLED`, writes no audit, and the fetch route still returns the
  content), `web/src/test/infrastructure.test.js` (compose, k8s and `application.yaml` wiring).
- **Exception:** none.

#### Stored evidence URLs (2.40.0)

- **Applies when:** a feature stores a URL a person or a runner typed (today an attestation's and a runner result's
  `evidenceUrl`, the latter reported by a `report` key since 2.41.0, and, since 2.42.0, a waiver's `url`, pushed by a
  `rules` key; a rule's `url` is Hammurabi's) and shows it to others.
- **Requirement:** the URL is validated (`requireWebUrl`: absolute `https`, ASCII, no credentials, at most 2000
  characters), STORED and served IN FULL to every signed-in Toadie user and to
  Hammurabi (the `latest` of a record row), so it must never embed a secret — no pre-signed link, no token, no
  query-string credential; the OpenAPI description of `evidenceUrl` says so and the
  Attest form must say so beside the field. It is RENDERED (an anchor's `href`, only for an http(s) value) and NEVER
  fetched by the server, so it is neither an SSRF vector nor a new
  outbound client; any future feature that would fetch it goes through `infra/fetch/UrlFetch.kt` under "Outbound URL
  fetch (SSRF posture)" above. It is never audited (`conformance.attested` carries
  a boolean only; `conformance.results_reported` carries counts only). A runner result's `message` follows the same rule
  (plain text, shown to every signed-in user and to Hammurabi, never audited) and a result's run id is never audited or
  logged. A waiver's `url`, `reason` and `approvedBy` (2.42.0, `rules` key) follow it too: validated (`requireWebUrl`,
  http(s), 2000 characters, no userinfo; the texts one line without control or bidirectional characters), stored and
  served as plain text, to be rendered (the SPA's waiver note, a later slice of 2.42.0) as plain text and an
  http(s)-only anchor, never fetched, never audited (`conformance.waivers_replaced` carries counts only). **Unlike
  `evidenceUrl`, a waiver `url` is NOT ASCII-only**: non-ASCII characters (an invisible one such as a zero-width space
  included) can pass in its path or query, so it must never be trusted to read as it looks; only bidirectional controls
  and line separators are refused, and an internationalised HOST is refused (it parses as no host).
- **Requirement, continued (2.45.0):** a pushed rule's own text (`name`, `url`, every `instructions` block, overrides
  included) is shown to every signed-in user, so it refuses bidirectional controls and line separators exactly like an
  attestation's note (`hasBidiControl`; `sanitizeRulePush`); a rule stored earlier keeps its text until re-pushed. Since
  2.90.0 (T-CR-14) an ACTIVE rule's `scope.query` refuses them too; a closing push is not judged on it.
  `name` and `url` are plain text; `instructions` is the one MARKDOWN-RENDERED field (hardened: raw HTML shown
  literally, an allow-list of elements, links isolated and labelled with their real host, depth and label bounds,
  `utils/ruleInstructionsTree.ts`), and a Markdown parser DECODES character references (`&#x202E;`, `&#8238;`, `&rlm;`)
  into the very controls the server refused in the raw text, so the renderer strips the same 14 code points from every
  text, alt, title and url it keeps after parsing (`RuleInstructions.test.tsx`).
- **Requirement, continued (2.46.0, the history reads):** `GET /api/v1/entities/{id}/conformance/{key}/attestations` and
  `…/results` list the stored `evidenceUrl`, `note`/`message`, `reporter`, and (runner rows) `runId` and `checkId` to
  EVERY signed-in user, for every record of the entity's identity, closed ones and a soft-deleted twin's included. This
  is a retention change with the SAME audience: before 2.46.0 a closing record, a rule's withdrawal, an entity's
  deletion or its leaving a scope made the evidence UNREACHABLE (it stayed stored), and deleting or closing never
  withdrew it from anyone who could read it while it was current; the history now lists it for as long as it is stored,
  and a re-created (or renamed-onto) identity makes a deleted entity's evidence readable again. Nobody gains an
  audience; what changes is how long an address, a note or a run id stays readable, so an evidence link that must stop
  being readable can only be removed by an operator at the database, as before. `runId` and `checkId` are identifiers a
  runner chose: they must not embed a secret, and are rendered as plain text. A result of a DISCOUNTED key stays listed
  (flagged `discounted`): the SPA renders its evidence as the host in PLAIN TEXT, never an anchor, so the page does not
  invite a click through to an address a key an administrator distrusts supplied; the API still serves the full address
  (the audience is unchanged, and the address is never fetched by the server).
- **Reference:** `.claude/docs/conformance.md` "The attestation write" and "Reporting results"; the outbound rule above and "Operator-configured outbound HTTP".
- **Enforcement:** `ConformanceAttestationValidationTest` (the URL matrix), `ConformanceReportValidationTest` (the same
  matrix per result row), `ConformanceHistoryTest` and `ConformanceResultHistoryTest` (a closed record's and a deleted
  twin's evidence listed, a discounted row flagged), `ConformanceResultsModal.test.tsx` (a discounted row has no
  anchor), `ConformanceWaiverValidationTest` (the waiver `url`'s odd parses, the non-ASCII path, the bidirectional
  refusal), `ConformanceRuleValidationTest` (every code point in a rule's name, url and instructions); the "never embed
  secrets" part is manual review.
- **Exception:** none.

#### A `report` key's authority over statuses (2.41.0, narrowed in 2.45.0)

Since 2.45.0 a `report` key is BOUND to 1-50 check ids at creation (V58 `check_ids`; an admin edits the list with
`PUT /api/v1/integration-clients/{id}/check-ids`), and `GET …/due` and `POST …/results` refuse a check id outside it
with `403` + `integration.check_denied` (clientId, clientName, route and the DENIED COUNT, never the ids): a leaked key
can lie only about the checks it was minted for. What stays accepted, decided by the user: (1) a key created before
2.45.0 has `check_ids NULL` and stays UNRESTRICTED (it may still name any check id) until an admin binds it — the
Integration clients page flags it "Unrestricted"; (2) a `checkedAt` up to 5 minutes ahead of the server clock ranks
above honest results of the same moment; (3) the check-id gate leaves a residual existence oracle — a bound key that is
refused learns only that an id is not in ITS list, so the gate reveals nothing about other keys' bindings or about which
check ids are in use; and since 2.90.0 (T-CR-13) a row about a rule that does not use its check id gets ONE answer, whether
or not the rule or the entity exists (`MODE_MISMATCH`, no entity, one fixed sentence; `.claude/docs/conformance.md`
"Reporting results"), so a leaked key cannot list rules or map their scopes. Against a rule WITHIN its reach the key
still tells `UNKNOWN_ENTITY` from `NOT_IN_SCOPE` (an `{id}` row included), and a refused row of an identity or repository
form echoes the entity it resolved to (an `{id}` row only when `ACCEPTED` or `DUPLICATE`), all bounded by the row budgets:
accepted, because a runner needs it to spot a typo; (4) a revoked key's stored rows
keep deciding statuses until fresher results arrive or the freshness window passes — UNLESS an admin DISCOUNTS the key's
results (V59 `results_discounted_at`, `PUT …/results-discount`, reversible, valid on a revoked key too): then every
status, the due-work read and the records views ignore the key's rows at READ time (the rows are never updated or
deleted, so counting them again restores them; `.claude/docs/conformance.md` "Discounted results"), and the discount
re-stamps the re-check requests the key's PASS/FAIL had cleared, in the same locked transaction, so the person's request
is pending again. The mitigation stays operational as well: ONE key per runner, so a result is attributable, and prompt
revocation (with the discount, when its results are suspect) of a leaked or retired key.

#### CORS is off by default

**CORS is off by default** (`plugins/Http.kt`): the plugin is installed only when `http.corsHosts`
(`$CORS_ALLOWED_HOSTS`, comma-separated hosts) is non-empty, and it allows those hosts over `https` only (2.76.1; `ServerTest`):
a page served over plain `http` can be rewritten on the way, so its origin proves nothing. A bare `*` refuses to start. Production is single-origin (Ktor serves the SPA) and dev
goes through the Vite proxy, so no cross-origin caller exists by default — no `anyHost()`. **Reverse proxy**: set
`HTTP_BEHIND_PROXY=true` (config `http.behindProxy`) when TLS terminates at an ingress/proxy — it installs
`XForwardedHeaders` so rate-limit buckets key on the real client IP and the HTTPS redirect sees the real scheme and
host; the proxy must set (and overwrite client-supplied) `X-Forwarded-For`/`X-Forwarded-Proto`/`X-Forwarded-Host` —
`k8s/templates/app-ingress.yaml` is the reference contract. Off by default because honoring those headers from direct
clients lets them spoof both. Two hardenings ported from Lettuce (v1.22.0): the trusted header list is NARROWED to those
canonical three (Ktor's default also honours `X-Forwarded-Server`/`-Protocol`/`-SSL`/`Front-End-Https`, which a proxy
that sets only the canonical ones passes through from the client untouched — `ProductionHttpTest` pins that
`X-Forwarded-Server` cannot name the redirect target), and `X-Forwarded-For` is read from the END of the list
(`HTTP_PROXY_HOPS`, default 1, = trusted proxies that APPEND — `ForwardedHeadersTest` pins the bucket keying). Since
2.18.2 (ported from Flow) that selection is Toadie's own, not the plugin's: Ktor's `XForwardedHeaders` reads
`headers.get("X-Forwarded-For")`, the FIRST header LINE only, so a proxy that APPENDS a separate line (HAProxy
`option forwardedfor`) would leave the client-supplied first line as the rate-limit key. A `Setup`-phase interceptor
(`resolveForwardedForOrigin`, `plugins/Http.kt`) folds every line via `getAll` in hop order, applies the same
trust-from-the-end rule and writes `mutableOriginConnectionPoint`; the plugin's `forHeaders` is cleared so it never
overwrites that result. `portHeaders` is cleared too: a client `X-Forwarded-Port: x` made Ktor's handler throw a
`NumberFormatException` from CallSetup (a 500 before any route) and nothing reads it. `RawForwardedForLinesTest` pins
the wire shape with raw socket bytes against the real engine (ktor-client folds repeated headers into one line, so it
cannot reproduce it); `ForwardedHeadersTest` pins the junk port header. The security headers are appended in the `Setup`
pipeline phase so the production 301 carries them too (appending after `HttpsRedirect` commits the response throws on
Netty). The Kubernetes probes send `X-Forwarded-Proto: https` for the same reason — without it production mode redirects
the plain-HTTP probe and the pod crash-loops (see `k8s/app-deployment.yaml`).

There is no CSRF protection, on purpose: the API authenticates with a bearer JWT in the `Authorization` header, which
browsers do not attach by themselves, so a cross-site form cannot forge an authenticated request. Moving to cookie-based
sessions needs it built for that design (the unused switch was removed in 2.76.1).

#### Default admin

Migration `V3__seed_admin.sql` inserts a single bootstrap administrator on first boot: `admin@toadie.local` / `changeme`
(role `ADMIN`), idempotent via `ON CONFLICT DO NOTHING`. The migration is kept **unchanged** (dev + e2e depend on it;
checksums must not change) — production neutralizes it at startup via the bootstrap above. There are no demo seed users
(Lettuce's V9 demo org was not ported). **Kubernetes secrets** live in the `toadie-secrets` Secret in the `toadie`
namespace (`k8s/templates/secret.yaml` is a placeholder template kept OUT of the applied directory — create the real one
out-of-band with the `kubectl create secret generic` command in its header; the app deployment consumes it via
`secretKeyRef`).

#### Outbound email

**Outbound email** (`infra/mail/`, ported from Lettuce): `configureMail` (registered at the top of the infrastructure
group, before Flyway) publishes `MailerKey` holding a `Mailer` or null. `mail.transport` (`$MAIL_TRANSPORT`) selects
`log` (dev default — the full message, **including reset links and MFA codes**, goes to the `ch.nokillswit.mail` logger; **production
mode refuses to start on it**), `smtp` (Jakarta/Angus Mail over `mail.smtp.*` / `$SMTP_HOST` etc.; a blank host refuses
startup in any mode), or `disabled` (the Docker image default via `ENV MAIL_TRANSPORT=disabled` — email features answer
503 through `respondMailUnavailable`). The compose demo wires `smtp` → the bundled Mailpit (`http://localhost:8026` —
8025 is Lettuce's); k8s ships `disabled` with `SMTP_USER`/`SMTP_PASSWORD` read (optional) from `toadie-secrets`.
Consumers: self-service password reset and email MFA. `LocalizedText` lives beside the transports; feature-owned
`PasswordResetEmail` and `MfaEmail` compose recipient-language content. Tests: `MailTransportTest` (the transport matrix +
both refusals + LogMailer delivery via the `ch.nokillswit.mail` LogCapture); production-mode boot tests must override
`mail.transport` with `"disabled"`, since the dev-default `log` transport is refused in production.

### Computed-property evaluation (jq)

Admin-authored `calculationProperties` expressions (`.claude/docs/port-data-model.md` "Computed
properties", phase 5, v1.27.0) run server-side, IN PROCESS, on EVERY entity read — every
`GET`/list/create for every authenticated reader (the entities shared-workspace rule: any
authenticated user evaluates whatever ANY admin wrote onto ANY blueprint). `net.thisptr:
jackson-jq` 1.3.0 (jq 1.6 semantics) is **not a sandbox**: it enforces no sub-tree isolation, no
module loading, and no timeout of its own. Admin-trusted BY DECISION, not by construction — an
expression that never emits (`def f: f; f`) blocks its calling worker until the JVM stack
overflows, and jackson-jq cannot be interrupted mid-evaluation. Two mitigations shipped with
phase 5: evaluation runs OUTSIDE the entity's database transaction (`list`/`read`/`create`
materialize rows and the snapshot inside `suspendTransaction`/`writeTransaction`, then evaluate
AFTER it closes — `.claude/docs/persistence.md`), so a pathological expression pins a
request-handling coroutine, never a pooled R2DBC connection or the entity write lock; and the
FIRST jq output wins, aborting the instant it is emitted (`range(1e9)` yields `0` instead of
iterating a billion times) — a `StackOverflowError` from unbounded recursion is caught, not left
to crash the worker.

#### Bounded executor and per-expression deadline (v1.29.0)

`EntityService` owns ONE shared,
thread-safe `JqEvaluator` (constructed in `infra/db/Database.kt`), so the compile cache
(`ConcurrentHashMap`, capped at 4096 entries, clear-on-overflow — hygiene only, admin-authored
expressions never approach it) is process-lifetime rather than per-request. Every evaluation runs
on a bounded daemon worker pool named `entity-jq` (`ThreadPoolExecutor`, 4 workers, queue 64,
`AbortPolicy`) — the same idiom as the outbound URL fetch's pool ("Native DNS limitation and
bounded containment" below), but a SEPARATE pool so a stranded jq worker never costs a URL
fetch; the coroutine bridge (`Executor.awaitBounded`, suspend-with-cancellation over a bounded
`ThreadPoolExecutor`) was extracted from `catalog/UrlFetch.kt` into
`infra/concurrency/BoundedExecution.kt` and is now shared by both consumers. Each evaluation is
also bounded by a **per-expression deadline** — `computed.jq.deadlineMillis`
(`$JQ_DEADLINE_MILLIS`, default **500 ms**, valid range 1..60000; boot fails outside it, the
`security.passwordReset.tokenTtlSeconds` idiom) covering QUEUE WAIT plus EVALUATION of the
ALREADY-COMPILED expression, enforced via `withTimeoutOrNull` around the pool submission on the
caller's coroutine. Compiling the expression runs on the CALLER, before this clock starts (a
compile failure answers absent immediately — already logged at DEBUG — and never touches the
executor or the quarantine set), and the jq 1.6 builtins are loaded exactly ONCE per process, at
`JqEvaluator` construction (`configureDatabase`, at boot, well before any request) rather than
lazily on the first evaluation. On 2026-09-12 a cold CI JVM's first-ever calculation — a
trivially cheap expression — was wrongly quarantined because loading the builtins alone (class
loading plus parsing jq's own builtin definitions) exceeded the 500 ms default on a slow hosted
runner: the deadline was meant to bound the EXPRESSION, not JVM warm-up, so `JqEvaluator`'s
constructor now forces the builtin load and one throwaway compile+evaluation synchronously on
the constructing thread. An expression TEXT that misses the deadline is **quarantined until
edited**: recorded in a process-lifetime set, so every later evaluation of that exact text
answers absent IMMEDIATELY without touching a worker — recovery is either an admin edit (new
text = new cache key) or a server restart. This bounds the blast radius to at most ONE stranded
worker per distinct bad expression, ever: jackson-jq does not observe `Thread.interrupt()`, so
the cancelled task's worker stays busy until the expression finishes or overflows the stack —
the same class of residual as native DNS ignoring interruption, below. Pool saturation (4 busy +
64 queued) answers absent for that read without quarantining anything — a transient load spike,
not a property of the expression. The same distinction governs the deadline itself: it covers
queue wait + evaluation of the compiled expression (never compiling or the one-time builtin
load), but only a miss AFTER the task began running quarantines the text — a miss while the
task was still queued (the workers stranded by OTHER expressions) is treated as saturation, so
four bad expressions can strand four workers but can never quarantine the good expressions
waiting behind them.

`env/0` is a jackson-jq BUILTIN (`EnvFunction`, backed by `System.getenv`) that would otherwise
let an admin-authored calculation read `JWT_SECRET`, the database password, or any other
process environment variable and leak it into `properties` for every authenticated reader.
`entities/JqCalculation.kt`'s root `Scope` loads the jq 1.6 builtins via
`BuiltinFunctionLoader` FIRST, then immediately shadows `env` (a zero-arg function that emits
nothing) and `$ENV` (an empty object) — pinned by `JqCalculationTest`'s "env and ENV are
shadowed even though the process environment is non-empty" case, which checks
`System.getenv("PATH")` is non-null while both jq forms yield nothing. No `Scope.setModuleLoader`
is ever installed, so `import`/`include` fail rather than reading the filesystem (also pinned).
Every evaluation runs in its own `Scope.newChildScope` of that read-only root, so a
mid-expression `def`/`as` binding never leaks across entities or requests.

Output is bounded two ways: the first-emission abort above, and a **64 KiB**
(`MAX_CALCULATION_OUTPUT_CHARS`) cap on the serialized winning result — an oversized result is
absent, never truncated. jq's regex builtins (`test`/`match`/`capture`/`scan`/`sub`/`gsub`) run
on `joni` (the same engine backing JRuby); an admin-authored catastrophic-backtracking pattern
is the same ReDoS class as any regex engine and is not specially guarded against here — treat
`calculationProperties` regexes with the same care as any other admin-authored regex
(`.claude/docs/port-data-model.md`'s string `pattern` property already carries the same
caveat). Evaluation failures — compile errors, runtime errors, type mismatches, recursion
overflow — are logged at DEBUG on `ch.nokillswit.entities.computed` with the property id,
blueprint identifier, and `Throwable.toString()` ONLY; the INPUT document (the entity's
`properties`/`relations`, which may carry sensitive business data) is NEVER logged. Two more
events on the same logger, both WARN, both context-only (no input value): **once per
quarantine** ("jq calculation exceeded its {}ms deadline and is quarantined ({})" with the
`<blueprint>.<propertyId>` context) and **once per saturation episode** (the first pool
rejection — "jq worker pool saturated, calculation absent ({})" — or the first queued-miss
timeout — "jq calculation timed out while queued, calculation absent ({})" — logs WARN, later
ones in the same episode DEBUG, reset by the next accepted submission).

#### The read-only `calculationVerdict` seam (2.5.0)

The Port-world Errors report
(`.claude/docs/port-data-model.md` "Computed-property health") needs to say whether a
`calculationProperties` expression compiles and whether it is currently quarantined, WITHOUT
evaluating it — the report never runs a jq expression against entity data. `JqEvaluator.
calculationVerdict` answers this by checking quarantine-set membership, then compiling (and
caching) the expression on the CALLER's own coroutine — never submitted to the `entity-jq`
executor, so a report read never occupies a worker or risks stranding one. Because the
quarantine set is process-lifetime and INSTANCE-local (the same caveat as the deadline
quarantine above), the report's `CALCULATION_QUARANTINED` finding describes only what happened
on the instance serving that request; a second instance not yet handed the same expression
would see `Ok` or `CompileFailed` for a text this one already gave up on.

### Entity query evaluation (phase 7, v2.0.0)

`GET /api/v1/entities/graph?query=` and `POST /api/v1/entities/query/check` evaluate USER-TYPED
text in process, for any authenticated user (`.claude/docs/entity-query-language.md`). Unlike the
admin-authored jq calculations above this is NOT a general-purpose language: a hand-written
parser accepts a fixed grammar (patterns, `WHERE` comparisons, `RETURN` of node variables), the
evaluator is a pure Kotlin loop over an in-memory snapshot — no code execution, no filesystem,
no environment, no regex engine (`=~` is rejected precisely because `java.util.regex` cannot
honour the deadline), no functions. Resource bounds are structural and per request: the caps are listed in
`.claude/docs/entity-query-language.md` (the reference), and a cooperative deadline (`entityQuery.deadlineMillis`,
`$ENTITY_QUERY_DEADLINE_MILLIS`, default 2000 ms, boot-validated 1..60000 — the
`computed.jq.deadlineMillis` idiom) observed at EVERY checkpoint, i.e. once per produced
candidate (`DEADLINE_EXCEEDED`). The budget is cooperative — nothing preempts a candidate
mid-way, and an outer `withTimeout` could only cancel at the same checkpoint, so there is none —
which is why per-candidate work is itself capped: `CONTAINS`/`STARTS WITH`/`ENDS WITH` answer
UNKNOWN past 16 384 haystack / 256 needle characters (`MAX_STRING_OPERAND_CHARS`/
`MAX_STRING_NEEDLE_CHARS`; `String.contains` is O(haystack × needle) and two 256 KiB properties
would otherwise be minutes of uninterruptible work per candidate). Evaluation
runs on the dedicated `entity-query` daemon pool (4 threads),
NEVER on `Dispatchers.Default`, which bcrypt (`auth/Passwords.kt`) and the request pipeline
share — a slow query can cost query capacity, never a login. In-flight evaluations are bounded by
4 permits (taken after validation and before the workspace read — a
`429` problem when none is free in time, a refused query costing none; since 2.48.0 a user's or
machine client's read first waits for one, "Heavy reads wait briefly before a 429"), because each holds the decoded
workspace on the 256 MiB heap for the length of its evaluation; the decode itself and the
parse/validate step run OUTSIDE the read transactions (the schema is read in one short
transaction, the workspace rows in a second, both closed before any QUERY CPU work — the shown
rows' own decode and effective-team resolution stay inside the second, as in the query-less
graph), so nothing query-driven holds a pooled connection or the entity lock. Since 2.49.0 that
describes the unshared path; over the shared workspace an evaluation holds only its own working set
beside the generation it leased and loads no rows ("A shared read holds only its own working set,
beside the generation it leased" below). Caller cancellation
propagates unchanged; nothing is quarantined or cached across requests. A budget miss is a
semantic `400` for THIS query and logs ONE DEBUG line on `ch.nokillswit.entityquery` with the
code and the query LENGTH — the SERVER never logs the text, which may carry business data
(entity identifiers, property values); the text does ride the GET request line, so like `q` it
reaches access/proxy logs and browser history, and an OTel trace exporter that captures
`url.query` would carry it too (none is configured by default). Diagnostics echo only the
user's own unknown name plus a suggestion drawn from blueprint identifiers/titles and relation/
property keys every authenticated user can already read. Neither endpoint audits (pure reads,
the `/check`/`/errors`/export rule). `EntityQueryRouteTest` pins the deadline, cancellation and
saturation paths through injected clock/permit seams.

#### The 16 KiB request line

`ktor.deployment.maxInitialLineLength: 16384` (`application.yaml`;
Ktor 3.5.2's `EngineMain` reads it into Netty's `HttpServerCodec`) raises Netty's 4096-byte
default so a 2000-character query — roughly 6 KB URL-encoded on the graph GET — is parsed rather
than answered with a connection-level 414 (2000 non-ASCII characters can encode to 12–18 KB — CJK
text hits the ceiling and gets a 414 without diagnostics, accepted). Still a hard ceiling: a
longer request line is refused by Netty before any handler runs, `maxHeaderSize`/`maxChunkSize` keep their defaults, the 10 MiB
body ceiling is unchanged, and ingress-nginx's default `large_client_header_buffers 4 8k` fits
the same 6 KB. `ProductionHttpTest` pins that a ~6 KB request line reaches the JWT challenge.

### Entity read memory budget (2.4.0)

Since 2.19.0 the same ledger also admits the Backstage catalog's whole-workspace reads (`graph`,
`errors`, `export`) — see "Whole-workspace content reads are admitted through the one read
ledger" below; the mechanics described here are shared.

The entity registry caps (2,000 entities per blueprint, 10,000 total, 256 KiB per document) can
in the worst case exceed the 256 MB heap budget when a single graph/query read materializes many
large documents at once. `infra/concurrency/ReadLedger.kt` bounds this with a process-wide,
in-flight-bytes ledger (`READ_BUDGET_BYTES` = 64 MiB, derived from `-Xmx256m`
— `server/build.gradle.kts`'s JVM-args comment cross-references this constant; change the two
together) every `list`/`read`/`create`/`update`/`graph`/`errors` read charges through ONE consolidated
read set (`entities/EntityWorkspaceRead.kt`'s `loadReadSet`; since 2.60.0 the paged `list` and the single `read` charge only the rows their
answer consults, round by round — "A page or single read fetches only the rows its answer consults" below; `.claude/docs/persistence.md`
"Entity read memory budget and the consolidated read set"):

- **Heap layout.** `-Xmx256m` leaves roughly 170 MiB of old-generation headroom once the JVM's
  own baseline (class metadata, thread stacks, the JIT, GC bookkeeping) is subtracted — measured
  at ~21 MiB idle. The 64 MiB ledger is well inside that remaining headroom, leaving slack for
  request-handling overhead outside the ledger's own accounting (HTTP buffers, JSON encoding of
  the RESPONSE, computed-property evaluation's own working set). The container stays at
  ~270 MiB RSS under light load (a near-empty workspace, not the 10k/10k probe below).
  **Probe numbers (the one canonical home; the Gradle, compose
  and k8s comments link here):** the 2026-10-24 probe (10k files/10k entities, 10 concurrent
  whole-workspace reads, master 62db09a, measured BEFORE the catalog reads joined the ledger)
  read VmRSS 518624 kB (506 MiB) / VmHWM 532780 kB (520 MiB) from the app process against the
  512 MiB container limit — at the limit, not comfortably under it — and the heap OOMed because
  the catalog reads were unbudgeted. `infra/concurrency/ReadLedger.kt` bounds the heap side.
  **Container limit (2.74.5: 640 MiB, 512 MiB before).** The 2026-12-19 probe of 2.74.4 (9,941 entities, REST reads, queries
  and writes) peaked at VmHWM 473 MiB with typical and 481 MiB with rich payloads: 92% and 94% of the old limit, with no
  kill and no `5xx`. The limit rose so that the process keeps about 160 MiB of room; `-Xmx256m` and `READ_BUDGET_BYTES` did
  not change, so no read is admitted that was refused before. Compose and k8s carry the same number
  (`web/src/test/infrastructure.test.js`).
- **Native memory (measured 2026-10-25).** The remainder was NOT Netty/R2DBC direct
  buffers: `-XX:NativeMemoryTracking=summary` on the loaded process (10k/10k workspace, master
  2031e33) put the whole malloc side at ~39 MiB and `Other` (where `DirectByteBuffer`s are
  counted) at ~3 MiB, while `/proc/1/smaps` showed ~106 per-thread glibc malloc arenas
  (64 MiB-aligned mappings, ~100 JVM threads on an 18-core host: arena cap = 8 x cores), each
  resident as one 2 MiB transparent huge page — ~210 MiB of the ~500 MiB RSS, mostly empty. The
  image therefore sets `ENV MALLOC_ARENA_MAX=2` (`Dockerfile` runtime stage; compose and k8s
  inherit it; `web/src/test/infrastructure.test.js` pins it). Probe, same 10k/10k workspace, concurrency 1,2,3,5,10, every
  configuration 47 x `200` / 58 x `429` / 0 x `5xx`, 0 restarts, 0 `OutOfMemoryError` lines:

  | App configuration | RSS before reads | RSS / HWM after reads |
  |---|---:|---:|
  | baseline (run A / run B) | 417 / 428 MiB | 494 / 519 and 506 / 521 MiB |
  | `-XX:MaxDirectMemorySize=64m` | 425 MiB | 495 / 521 MiB |
  | `MaxDirectMemorySize=32m` + `-Dio.netty.maxDirectMemory=32 MiB` | 427 MiB | 507 / 520 MiB |
  | `MALLOC_ARENA_MAX=2` (run A / run B) | 243 / 241 MiB | 419 / 419 and 379 / 418 MiB |
  | `MALLOC_ARENA_MAX=2` + `MaxDirectMemorySize=64m` | 241 MiB | 372 / 418 MiB |
  | shipped image (`ENV MALLOC_ARENA_MAX=2`, no overrides) | 242 MiB | 405 / 414 MiB |

  The arena cap lowers the high-water mark by ~100 MiB (HWM ~520 -> ~418 MiB, ~94 MiB under the
  limit instead of ~0) with the same status mix and no latency penalty (K=1 p50 per endpoint
  within the run-to-run noise of 230-470 ms; K=10 `entities/graph` p50 ~160-170 ms vs ~220 ms).
  Direct-buffer caps changed nothing (the numbers are run-to-run noise of ~+-10 MiB) and were
  NOT adopted: a cap that never binds only adds an `OutOfDirectMemoryError` path. The heap
  (`-Xmx256m`) and `READ_BUDGET_BYTES` are unchanged. Re-measure with
  `cd e2e && npm run probe:capacity -- --entities 10000 --files 10000 --app-env KEY=VALUE`
  (`e2e/README.md` "Capacity probe").
- **Prepaid admission, then draw-down (2.19.0, re-weighted 2.47.0).** (1) An up-front, all-or-nothing RESERVATION:
  `loadReadSet` reads `id` + `blueprintId` + `octet_length` and `char_length` of `document` and `team` per row of the
  combined row set off PostgreSQL BEFORE a single document crosses the wire and calls
  `ReadLedger.Reservation.reserve(...)` with one estimate per row, set by the reader's `ReadAdmission` — one CAS adds the
  whole estimate or refuses it, so nothing is held while a read is being refused. The ratios are measured on the Port
  sample (raw 1 + relations/team 1.52 + properties 4.51 = 7.03, rounded up to 8, `ENTITY_FULL_ROW_RATIO`, for a row whose
  decoded properties are RETAINED; raw 1 + relations/team 1.52 = 2.52, rounded up to 3, `ENTITY_SKELETON_ROW_RATIO`, for a row
  that keeps only its skeleton). The capacity probe's lean/typical/rich shapes give 6.10/5.80/4.69 (full) and 2.87/2.20/1.54
  (skeleton) — estimator figures, not heap measurements. Since 2.47.0 a SHOWN row of the graph and the Errors report is
  admitted at the skeleton ratio (3), plus the largest peeked row (the largest SHOWN row for the graph and Errors, the
  largest row of ALL for the scope read, which has none shown) at 8 for the one row decoded in passing, because the scan
  keeps only relations/team and its properties are garbage as soon as the findings are counted; a target-only row is admitted at
  raw x 1 (most targets are never decoded; the ones that are decoded are charged as overflow, at up to the skeleton ratio), or at 3 for a
  reader that decodes every skeleton (the conformance scope read, a graph with a `query`). The conversion export is
  a skeleton reader too since 2.75.0 (every row at 3, the largest row of ALL at 8 once): it decodes one entity's properties when
  it converts that entity, encodes the document at once and lets both go. The readers that RETAIN
  every property stay at 8: the bulk change and the merge read. A `query` that reads a property keeps only the values it names
  (2.81.0, `persistence.md` "A query keeps only the properties it names"): the rows of the
  blueprints it reads (`Query.propertyReads()`, a pure AST walk over every clause — `OPTIONAL MATCH` and `EXISTS` included —
  counting a non-meta property operand, a non-meta inline map key or `$fillTier`; a variable's blueprints are those of its
  INTRODUCING clause only, because each clause's `WHERE` runs before a later clause can narrow the variable and an `OPTIONAL MATCH`
  or `EXISTS` mention never narrows an outer binding, so a variable first mentioned without a label means ALL blueprints however
  a later clause labels it) are admitted at the skeleton ratio like every other row, plus `KeptProperties.room` (64 B a row and 256 B a
  named property, and the largest of them at 8 for the one decoded in passing; at most the 5 x octets that keeping everything would
  take). A value longer than its prepay is overflow, so a query whose own named values are too much is still refused, and several
  at once can still meet contention. The seven node metas
  (`$identifier`, `$title`, `$team`, …) are answered from a properties-free candidate (`QueryRow.metaCandidate`) and are
  NOT reads. Two terms the ratios do not model are added PER ROW (2.47.0 fix round): the raw string at its JVM
  heap and the per-row objects. A row is admitted at `(ratio - 1) x octets + rawHeap + overhead`, where `rawHeap` is `octets` when
  `octet_length = char_length` (ASCII: the JVM keeps it one byte per char) and `2 x char_length` otherwise (any non-Latin-1 character
  makes the whole String UTF-16), and `overhead` is `ROW_OVERHEAD_BYTES` (1 KiB: the WorkspaceRow, RawEntityColumns,
  identifier/title/source strings, snapshot key and entry, IndexedRow/view and the graph source or Errors subject, measured at
  0.6-1 KiB) for a decoded row and `TARGET_ROW_OVERHEAD_BYTES` (256 B: only the raw row's own objects) for a raw-only target at ratio
  1. `char_length` makes PostgreSQL read a TOASTed value inside the database once more; no byte of it crosses the wire. The
  invariant is pinned for the ASCII case: a workspace at `MAX_WORKSPACE_DOCUMENT_BYTES` (16 MiB) with `MAX_ENTITIES_TOTAL` (10,000)
  rows and one `MAX_ENTITY_DOCUMENT_BYTES` row is admitted by the graph/Errors scan at 3 x 16 MiB + 10,000 x 1 KiB + 8 x 256 KiB
  = 59.8 MiB of the 64 MiB ledger. **A predominantly non-Latin-1 workspace has a LOWER read line**: ASCII text with a single
  non-Latin-1 character per document (the worst case) is admitted at 4 x its octets (+ the same per-row term), so at 10,000 rows the
  scan's line is (64 MiB - 10,000 KiB) / 4, about 13.5 MiB of stored document bytes (13 MiB beside a 256 KiB row), below the 16 MiB
  write cap; text of mostly 2-byte characters (Cyrillic) weighs no more than ASCII (`2 x chars` = octets) and keeps the line at
  16 MiB. Such a workspace is refused with the named `400` rather than read — conservative, never an OOM (`EntityReadBudgetTest`).
  `ReadAdmission.shownRatio` has no default: each reader chooses it. Every figure is pinned by `EntityReadBudgetTest` (and
  `EntityReadLineTest` for the line itself, its UTF-16 case included). (2) A per-row, per-tier DECODE charge — `estimatedHeapBytes`
  of the relations/team (`WorkspaceRow.skeleton()`) or additionally the properties
  (`WorkspaceRow.full()`), once each, memoized — that DRAWS DOWN the prepaid pool: the shared
  total does not move. A scan reader (graph, Errors, scope) decodes properties in passing through
  `WorkspaceRow.peekFull()`: charged to nothing and retained nowhere, since nothing keeps them. Only the excess beyond
  the pool is reserved on top (and can still be
  refused). N concurrent whole-workspace reads therefore admit exactly floor(capacity /
  estimate) and the rest are refused (since 2.48.0 they may first wait for room), instead of every read discovering the overflow row
  by row and all of them failing. Everything releases at once via
  `ReadLedger.Reservation.close()`.
- **Refusal semantics.** `ReadBudgetExceeded.ownRequest` distinguishes "this read's own combined
  estimate is too large to ever fit" (`true` — a `400`, or `EntityQueryInvalidException`
  `WORKSPACE_TOO_LARGE` for `graph`) from "other in-flight reads currently hold the room" (`false`
  — a `429`, the same shape as the entity-query evaluation permit's contention response). `list`/
  `read` throw a plain `BadRequestException`/`TooManyRequestsException` (`throwReadBudgetHttp`);
  `graph` throws the query-shaped `EntityQueryInvalidException`/`TooManyRequestsException` pair —
  WITH or WITHOUT a `query` present, since the plain graph is itself an unpaged, workspace-scale
  read. Since 2.48.0 a refused read may WAIT for room before that `429`, but never inside its read
  transaction (a waiting reader would hold a pooled connection): the attempt's transaction ends with
  the refusal, the reader queues for the bytes it asked for with no connection held, and the read
  runs again on the granted room — see "Heavy reads wait briefly before a 429" below; the client
  still retries a `429` (`web/CLAUDE.md`). Each refusal logs one operational INFO line (`.claude/docs/observability.md`
  "Not audit events"); nothing is audited.
- **Writers are exempt.** `create`/`update` pass `reservation = null` (to `loadReadSet` when they load whole, and to the
  identity probe's `resolve` since 2.69.0) —
  already serialized one-at-a-time by the V28 two-table lock (`.claude/docs/persistence.md`), so
  admission control adds nothing there; only the six READ paths listed above (2.5.0 adds
  `errors`, the Port-world Errors report — `.claude/docs/port-data-model.md` "Computed-property
  health") open a `readLedger.open()` reservation.
- **Documented residuals.** (1) A `WorkspaceRow.full()` decode is charged and its memoized field lives for the
  reservation's whole lifetime (the request) — the retaining readers (the bulk change, the merge) keep
  every such row's `properties`, which is exactly what the full ratio prepays; a query keeps the values it names (2.81.0); the scans (graph, Errors, scope) use `peekFull()`
  and keep none (2.47.0), prepaying only the largest row once. (2) A workspace whose rows are unusually
  DENSE JSON (deeply nested, many short keys — `estimatedHeapBytes`'s per-scalar/per-entry
  overhead dominates) decodes past its prepaid estimate; the OVERFLOW is still charged at the
  estimated heap cost (and refused when it no longer fits), never silently admitted. With the
  calibrated ratios the overflow is ~zero for sample-shaped data; it is the one place a read can
  still fail after admission. (3) Until 2.75.1 a `team` filter reserved its ownership targets before the main read set;
  since 2.76.0 it is a SQL predicate and reserves nothing (`persistence.md` "The team filter is one SQL predicate"). (4) A target-only row whose `properties` are later decoded
  (an aggregation or mirror reaching into it) is charged beyond its admission as overflow.
  (5) For the catalog reads and the machine surfaces the reservation closes when the service call
  returns; the RESPONSE is serialized by Ktor AFTER that, from the returned DTO, so a slow client keeps the response
  tree (the catalog `export` payload is the largest) alive on the heap beyond what the ledger counts — the Entity graph and Errors
  REST responses (since 2.47.0) and the conversion export (since 2.75.0, the largest of the three: about the size of the
  converted workspace) are the exception: they are built and encoded INSIDE the reservation ("The response of a
  whole-workspace read is built inside its reservation"), and what outlives it is only the finished 64 KiB chunks of the
  `ChargedJsonBody` until Ktor has written them (one byte copy, never a String) —
  the response-encoding slack the "Heap layout" bullet leaves headroom for, not bounded by the
  ledger. The catalog `export`, whose response is the whole workspace, is therefore admitted at
  `CATALOG_EXPORT_FOOTPRINT_RATIO` (×6) rather than ×3: the 2026-10-25 capacity probe showed three
  ×3-admitted exports of a 10k-file workspace exhausting the heap (one `500`).

Rule of thumb: change `READ_BUDGET_BYTES` together with `-Xmx` (`server/build.gradle.kts`)
— raising one without the other either starves ordinary requests of heap or lets the ledger admit
more than the heap can actually hold.

#### Entity versions: reads, deletion and the pasted-secret case (2.70.0)

- **Applies when:** changing `GET`/`DELETE /api/v1/entities/{id}/versions[/{version}]`, `entities/EntityVersionService.kt` or what a version stores.
- **Requirement:** any authenticated user may read versions (the History rule: whoever may read the entity may read its versions; a missing or
  soft-deleted entity is a plain `404`, a version not stored a `404`, a number below 1 a `400` before any lookup; both reads join the entity
  and require it ACTIVE themselves, so the versions an older build left behind for a deleted entity are unreachable even if the route's
  check is ever removed; the single version answers `Cache-Control: no-store`). Only an ADMIN may delete one,
  the `requireAdmin` guard being the handler's FIRST statement (403 before 400/404/409), audited as `entity_version.deleted` with ids and the number
  only. A version is a byte copy of the stored entity: no document text ever reaches a log or an audit field (the recorder never holds the document
  in the JVM; a failed insert's PostgreSQL message can quote the row, which the existing `Throwable.safeForLog()` rule — class and SQLSTATE only —
  already covers; a stored version that no longer decodes fails that ONE read with a `500` whose message and log carry the entity id, the version
  and the exception class only, because the serialization failure's own message quotes the document). **A value pasted into an entity by
  mistake:** (1) remove it from the entity, (2) delete every older version that holds it, one by one, (3) remove the recorded values of the
  History entries of the paste and of its removal. State the residuals plainly, in the dialog
  and the API description too: every OTHER stored version that holds the value still has it; the History entries of the paste and of its removal
  keep any SHORT value (up to 200 characters, the members of a list of scalars included; never yaml/markdown/proto) in their
  `<path>.from`/`.to`/`.added`/`.removed` params, readable by every signed-in user and by integration keys through MCP (`get_entity_history`),
  until those entries are redacted too (2.79.0, "Redacting a History entry"); for an entity LINKED TO A SOURCE the copy from its last sync (`entities.synced_content`,
  shown by `GET /api/v1/entities/{id}/sync`) keeps the value until the entity is synced from a cleaned source or its source link is removed (an
  entity with no source link has no such copy); PostgreSQL keeps dead rows until vacuum and earlier backups still hold them. So a password or
  token must be changed at its origin: rotating the secret remains the real fix.
  **The size bound is a count, not bytes:** the newest `ENTITY_VERSIONS_KEPT` (default 50, 2..100) versions per entity, so one entity can hold up
  to `ENTITY_VERSIONS_KEPT` x 256 KiB of old states (the 16 MiB workspace cap covers current rows only); there is no byte budget, and
  `k8s/BACKUP-RESTORE.md` sizes it. An entity's History is bounded by count too since 2.88.0 (`HISTORY_ENTRIES_KEPT`, `persistence.md` "Event
  logs and conformance results keep the newest N"), so a value a History entry recorded leaves with the entry once 200 newer ones exist
  (its creation entry and an entry a kept version points to stay).
  **Restoring (2.78.0):** `GET`/`POST …/{version}/restore` take no content from the caller (the server reads it from the store), admit the
  version through the same read ledger (`429` + `Retry-After`; the GET also the target rows when it has to judge against whole blueprints), and the GET, whose answer holds a copy of the content, is `no-store`. A
  restore brings back whatever the version holds, a pasted secret included, so step (2) above stays necessary after step (1).
- **Reference:** `entities/EntityRoutes.kt`, `entities/EntityVersionService.kt`, `entities/EntityRestoreRoutes.kt`, "Entity versions" in `persistence.md`.
- **Enforcement:** `EntityRestoreTest`, `EntityVersionRoutesTest` (the 403-first matrix, the audit line without content, 204 then 404, the 409, the 429 under a full ledger).
- **Exception:** none.

#### Redacting a History entry (2.79.0)

- **Applies when:** changing `GET`/`POST /api/v1/entities/{id}/events/{eventId}/redact`, adding a param to an entity history event, or adding
  any other code that updates `entity_events`.
- **Requirement:** History is immutable with this ONE exception: an ADMIN (`requireAdmin` is the handler's FIRST statement, 403 before
  400/404; the GET count included) permanently removes the recorded VALUES of an entry. The row, its time, actor, type and changed field names
  stay, and `redactedAt` marks it, so a removal is always visible to every reader (History, MCP). What stays is an ALLOWLIST
  (`KEPT_PARAMS`): a new param is removed until it is added there, and it may be added only if it can never hold typed text. Identifiers
  count as typed text (`causeFrom`/`causeTo`, `identifier.from`/`.to`). `includeRelated` blanks, in the same transaction, the SAME entity's
  other entries holding a value for a field this entry names; it never crosses to another entity. A repeat changes nothing and keeps the
  first moment. An entry of another entity, or of a deleted one, is a `404`. The audit line carries ids, the count and the moment, never a
  value NOR the entity's identifier (it can be the value); the moment is on every blanked entry, so the line identifies them all. The entity
  row is locked first, so redactions of one entity run one at a time. `GET …/events` is `no-store`. No machine API can redact.
  **Order matters:** clean the entity FIRST (while it still holds the value, the next change of the field records it again in a new,
  unmarked entry), and redact BEFORE deleting an entity (a deleted entity's entries are unreachable but stay in the table, and no route
  blanks them). An entry that EMPTIED a field reads "cleared" yet holds the old value in `<path>.from`; the dialog says so. **Residuals, stated in the dialog and the API description:** stored versions, the entries other entities minted for a
  rename, the source's last synced copy, PostgreSQL's dead rows until vacuum, and backups. Audit lines written before the removal carry the
  identifier where they always did. Rotating a leaked secret remains the real fix. Catalog file history (`catalog_file_events`) has no such action.
- **Reference:** `entities/EntityEventRedaction.kt`, `entities/EntityEventRedactionRoutes.kt`, `entities/EntityEventService.kt` (`redact`).
- **Enforcement:** `EntityEventRedactionTest`, `IntegrationMcpTest` (the cleaned entry through MCP), `EntityHistory.test.tsx` (the dialog).
- **Exception:** none.

#### Field history: one projected field, bound ids, no ledger reservation (2.71.0)

- **Applies when:** changing the `field` parameter of `GET /api/v1/entities/{id}/versions`,
  `entities/EntityVersionFieldHistory.kt`, or the `version` member the REST events route adds.
- **Requirement:** the field is read, in ONE constant SQL statement (`FIELD_HISTORY_SQL`), as a projection of one value out of each version's stored text,
  and the statement returns at most `FIELD_VALUE_MAX_CHARS` (2,000) characters of it per row (longer values are marked omitted; "changed" is computed
  from an `md5` of the full text, so an omitted value still compares). **A property or relation id is user data**: it is a BOUND parameter of the
  statement (the group and the id travel separately, the id reaches `jsonb_extract_path` as one path element), never concatenated into SQL or into a
  JSON path (`properties.a.b` is the id `a.b`; quotes, braces, `$` and unicode are ordinary characters). The parser (`parseEntityVersionField`) accepts only
  the four envelope columns and `properties.`/`relations.` plus an id of 1 to 200 characters without NUL; anything else
  is a `400`, but only AFTER the entity lookup and the paging check
  (the order is 404, then paging 400, then field 400: the 404 for an unknown, deleted or unreadable entity answers
  FIRST, whatever the field: a bad `field` on a missing entity is a `404`, never a
  `400`; the SQL also requires the entity row itself to be ACTIVE, as the list and a version read do, so versions left behind are never served).
  **The database still reads every stored version of the entity, whatever the page size**: the window that marks "changed" compares each version with
  the nearest older one, so PostgreSQL detoasts and parses the `document` text of up to 100 versions (about 25 MB for 100 versions of a 256 KiB
  document, `jsonb` parsing included) even for a page of ten. What the JVM holds is bounded (at most one page of at most
  2,000 characters, no decoded document and no ledger
  reservation); what the database does is bounded by 100 versions and by the permit below, and the md5, the length and the shortened value are computed
  in the first step so the full values never enter a materialized row (measured on Testcontainers, 100 versions of a ~23 MB total of documents: a long
  text field 220 ms and 48 MB of temp files before, 161 ms and none after; a small field 177 ms to 133 ms; an array of 20,000 numbers `1.0E308` 3.8 s and 5.6 GB
  of temp files over three runs before, 2.0 s and none after). **A small concurrency limit sits in front of it**
  (`MAX_CONCURRENT_FIELD_HISTORIES` = 2, `EntityVersionService.fieldSlots`): the
  heavy reads' own shape (`ReadWait` of `ENTITY_READ_WAIT_MILLIS`, at most 16 waiters, then `429` with `Retry-After: 1`,
  one INFO line, no audit), on a pool of its
  own so a field history never takes an entity query's place. The REST History page's `version` lookup is NOT behind it (one small read).
  **A document PostgreSQL refuses as `jsonb`** (an UNESCAPED `\u0000` or a lone-surrogate escape) makes THAT version unreadable: the guard is the query's
  own pattern (`UNREADABLE_JSON_ESCAPE`: the escape preceded by an EVEN number of backslashes, so a text that merely contains the characters `\ud83d` or
  `[^\u0000]`, stored as `\\ud83d`, is ordinary text and never makes anything unreadable — the conformance pattern `UNCASTABLE_ESCAPE` is deliberately
  not reused: it also matches those escaped texts and made EVERY property of such an entity read "too long"), evaluated
  once per row in a fenced step. An unreadable version
  answers `fieldUnreadable: true` with no presence, value, omission or change, and the version after it has no `fieldChanged` either (two versions that
  cannot both be read cannot be compared): "cannot be shown here", never a claim and never "too long". Absent and an explicit JSON `null` compare as
  ONE "not set" (the comparison's own rule); `1` and `1.0` stay different (their jsonb texts differ — the page says so under the table).
  The page size is bounded like every list (`pageSize` cap), so a request returns at most one page of projected values, never whole documents.
  The History entries' `version` (REST only) is resolved with ONE read of the entity's event-to-version pairs per page, never a query per entry; the MCP
  history tool and GraphQL are unchanged. No new audit event: a pure read.
- **Reference:** `entities/EntityVersionFieldHistory.kt`, `entities/EntityRoutes.kt`, "Entity versions" in `persistence.md`.
- **Enforcement:** `EntityVersionFieldHistoryTest` (hostile ids, absent against null, team as string and list, relations, the 2,000 boundary, the
  unreadable version, the 400 order, the REST-only `version`), `EntityVersionFieldLoadTest` (escaped-backslash texts never make a document unreadable, a real
  NUL/surrogate does and is reported as `fieldUnreadable`, the active-entity rule, the permit/wait/`429`, one statement
  for a History page), `EntityVersionFieldSqlPlanTest` (`planTest`: `pk_entity_versions` and the entity's primary key,
  no sequential scan), `IntegrationMcpTest` (no `version` in the MCP item).
- **Exception:** none.

#### Whole-workspace content reads are admitted through the one read ledger

**Whole-workspace content reads are admitted through the one read ledger** (2.19.0).
- **Applies when:** adding or changing any read that materializes every active content row of `catalog_files` or
  `entities` (or a filtered subset) in application memory — the catalog `graph`/`errors`/`export` and the entity
  `graph`/`errors` paths today, the conformance scope reads (`entities/EntityScopeRead.kt`'s `withScopeWorkspace`,
  2.39.0), the Errors report's check evaluation (`entities/EntityErrorChecks.kt`, 2.46.0), the conformance FACTS an
  entity query reads for `$rules`/`$violations` (`conformance/ConformanceQueryFacts.kt`, 2.42.0), plus the entity bulk
  change's read of its (at most 200) target documents and the conformance rule document read
  (`ConformanceService.readRuleBody`, 2.45.0). The entity `list`/`read` paths reserve the rows their answer consults
  (since 2.60.0 only those, not every row of every blueprint they touch — see the next rule) through the same ledger.
- **Requirement:** the read opens a `ReadLedger` reservation (`infra/concurrency/ReadLedger.kt`) and reserves its whole
  conservative estimate in ONE all-or-nothing step, inside its read transaction and before any document crosses the
  wire; a refusal is `throwReadBudgetHttp` — `400` when the read is too large on its own, `429` when other reads hold
  the room — and audits nothing (one operational INFO line). The catalog estimate is `SUM(octet_length(content))` x
  `CATALOG_READ_FOOTPRINT_RATIO` (`catalog/CatalogFileService.kt`'s `readWorkspace`); the entity estimate is the per-row
  ratios above. One ledger for the whole process: the composition root (`infra/db/Database.kt`) passes the SAME
  `ReadLedger` to both services. The conversion export (`conversion/ConversionExportService.kt`) opens ONE reservation
  and holds it across everything that keeps its decoded snapshot alive — the entity read
  (`entities/EntityExportRead.kt`: the Entity graph's `shownScope` + `loadReadSet`, every row prepaid at the skeleton ratio
  (3) since 2.75.0), the catalog read when merging
  (`CatalogFileService.readActiveSources`, narrowed to the identities the export will emit, at
  `CATALOG_READ_FOOTPRINT_RATIO` and charged at once, because the sources live as long as the answer is being built), the
  conversion and the response, built one entity at a time (`ChargedJsonBody.TwoArrays`: an entity's decoded properties,
  document and report row are garbage before the next one is decoded). What stays alive beside the decoded values — raw
  rows, row objects, the identity map, the reverse-relation index — is charged before the first chunk is written
  (`ReadSet.pinnedBytes`, `exportEntityBytes`), so the response never draws on room the rows still occupy. The two reads' costs ADD on that
  reservation (a ledger that fits the larger read but not their sum refuses the merge), and it is released only when the
  answer is built; it has no ledger of its own. The response's room is claimed as soon as the rows are
  loaded and before anything is converted (`Reservation.prepay` with `exportResponseBytes`: the selected documents' length
  plus 768 bytes a row, measured 2026-12-20), so two exports that cannot both finish are told apart before either converts
  (without it both ran, and one was refused halfway and started again: 4 of 60 answered at 20 at once). The
  `entity-query` permit covers the read and the evaluation, not the conversion. The conversion import (`conversion/ConversionImportService.kt`) reads only identities outside the
  ledger (`CatalogFileService.readIdentities`, `EntityService.importSnapshot`) and admits its merge read
  (`entities/EntityMergeRead.kt`, at most 200 rows at the full-row ratio from their known stored sizes) on its OWN
  single reservation, held until the response body is encoded.
  The Errors report's shared repository addresses (`REPOSITORY_SHARED`, 2.68.0,
  `conformance/ConformanceSharedRepositories.kt`) are NOT a workspace content read: one scalar-column read of the index
  table joined to active entities and blueprints (no `document`, at most the 10,000-entity cap of rows, only while
  conformance is enabled), read with the report's other per-request parts (`ErrorInputs`, before the reservation exists
  on the shared path). A holder row is numbers only (group, rank, the group's holder count, the entity id); the address
  travels once per group and `blueprint/identifier` labels only for a group's first four holders, so ten thousand
  holders of one 500-character address are one address and ten thousand small rows. The rows are folded into the groups
  as they arrive; the transient before booking is one row at a time plus the groups themselves (an address and four
  labels per group, an id and a pointer per holder: at most about 1 MB for 10,000 holders of 5,000 distinct addresses).
  What is CHARGED, before any finding exists (`ErrorInputs.charge`, `SharedRepositories.estimatedBytes`, on the unshared
  path right after the read and on the shared path right after the scan room is occupied): the groups plus, for EVERY
  holder, the finding AND the structured `sharedRepository` member its row will carry (an upper bound: only shown
  holders get a row, and the holders outside a group's named four share ONE finding and ONE member instance,
  `SharedRepositoryGroup.outsider`, so the heap really built is far smaller than the booking). The message strings and
  the member's characters (`SHARED_REPOSITORY_REF_BYTES` plus the address and names, per row) are therefore booked
  before they are built, and a workspace whose shared addresses cannot fit is refused at that booking, not after its
  strings are on the heap. The same findings and members are charged again, deliberately, by the DTO estimate
  `errorsResponseEstimate` (as `CHECK_MATCHED` is) once the rows are in the response; the reservation's `recycle()`
  between the two means they are never live together in the ledger.
  The Errors report's CHECK evaluation (`entities/EntityErrorChecks.kt`, 2.46.0) is a second reader inside one request:
  when an ADMIN has marked a check it takes ONE `entity-query` permit and ONE reservation through `withScopeWorkspace`
  for the whole phase (at most 10 checks) and RELEASES both before the report's own `readErrorReport` reservation opens,
  so a single request never holds the two together; with no check marked nothing is read and no permit is taken. The
  hold is the workspace load plus at most the 5 s phase budget plus ONE query deadline (the check that is running when
  the budget runs out finishes; none is started after) — long enough that the ledger and the permit are really occupied,
  which is why the evaluation is SHARED (SA-M2): one process-wide single-flight per (the checks' ids and `updatedAt`,
  the V39 ontology revision, which bumps on every committed entity, blueprint and HIERARCHY write — the signal that
  covers every input of a query), with a 30 s ceiling on how long a stored result is served, so N concurrent or repeated
  Errors requests cost ONE evaluation and a request that finds the result reads nothing and takes no permit. A result
  holding a `CHECK_NOT_EVALUATED` refusal is never stored (it is transient by nature). The check phase's own refusals
  (no permit, contention, the phase budget) are `CHECK_NOT_EVALUATED` rows on the check, and a workspace too large on
  its own is `WORKSPACE_TOO_LARGE` on each check; but **the report's OWN read still admits like any other**: it can
  answer `429` under contention or `400` when it is too large on its own, so a busy instance degrades the check phase,
  never the report's own admission. A failure inside one check is `CHECK_NOT_EVALUATED` on that check alone (the
  exception's class is logged, never its message).
  The conformance scope read (`withScopeWorkspace`, the scope preview of `/integration/conformance/v1` and the
  reconciler's cycle, `conformance/ConformanceReconciler.kt`) takes ONE `entity-query` permit and ONE reservation and
  holds BOTH across the repeatable-read snapshot (`loadReadSet` over every active entity) AND the evaluation outside the
  transaction, releasing them together when the block ends; the reservation is released only after the answer's counts
  are built (they hold plain values, never rows). The reconciler's cycle is the one reader that holds them across
  SEVERAL evaluations and the short membership writes between them: every ACTIVE rule shares ONE permit and ONE
  reservation per cycle (never one per rule), the writes run in their own short `lockingTransaction`s and keep nothing
  of the decoded rows, and the whole thing is released when the cycle ends. Its refusals are not HTTP: no free permit,
  or contention while the workspace loads, skips the cycle with no state change; an own-request miss, or a ledger
  refusal mid-cycle, marks the rule `SCOPE_EVALUATION_FAILED` and never empties its scope. It is the one reader whose
  own-request miss is NOT `throwReadBudgetHttp`'s `400`: the preview's `200` carries a `WORKSPACE_TOO_LARGE` diagnostic
  (contract 6.3, `entities/EntityGraphRead.kt`'s `workspaceTooLargeDiagnostic`), while contention (no free permit, or
  other reads holding the ledger) is the usual `429`.
  The conformance facts of an entity query (`conformance/ConformanceQueryFacts.kt`, 2.42.0) are the one content-adjacent
  read that is not a workspace read: they load the current conformance RECORDS (identity columns and enforcement
  scalars, never a document, a URL or a note) of every ACTIVE rule, and only when the query reads `$rules` or
  `$violations` (`Query.conformanceReads()`, a pure AST walk). They run inside the graph's or the conversion export's
  own read transaction, after its permit, and book what they KEEP on THAT read's reservation BEFORE keeping it (`reserve`,
  16 bytes a rule key kept under an entity and 256 an entity's entry in a map, the re-keyed `(blueprint, identifier)` copy
  folded into those figures; a record that is not kept books nothing), so they add to that reservation and are released with it (they join the read's PREPAID pool, which the later
  decode charges draw down: if those charges overrun the entity estimate the pool under-holds by up to the facts' size,
  a known looseness covered by the ledger's headroom, not corrected); more than 200 000 current records is refused
  before any is kept (`WORKSPACE_TOO_LARGE`, its own message), and every statement text is constant. The scope reads
  never load them.
  The entity bulk change (`entities/EntityBulkService.kt`, 2.38.0) holds the ledger in TWO short steps, never across its
  whole run: ONE reservation covers `readStoredEntities` (the targets' STORED documents, reserved at their known byte
  sizes x the shown-row ratio BEFORE any is read) and the pure planning, and is RELEASED as soon as the plan exists (the
  decoded stored documents are garbage after it, so a long apply must not starve other whole-workspace reads); the
  dry-run ends there. The real run then books a SECOND, smaller all-or-nothing reservation for only the planned `Write`
  rows' after-documents (`documentByteSize` x the same shown-row ratio), which stay alive for the sequential write loop,
  BEFORE the first write — a refusal there is the usual `400`/`429` with nothing stored — and releases it when the
  response is built. Only the read/reservation calls are wrapped in the `ReadBudgetExceeded` mapping, never the write
  loop. Its `importSnapshot()` identity read stays outside, like the conversion import's. The "no longer declared"
  discovery of the same change (`EntityService.bulkStaleFields`, 2.46.0) is a third, single-step reader: ONE reservation
  around `readStoredEntities`, released once only the names and counts are left.
  The conformance rule document read (`GET /api/v1/conformance/rules/{key}` and
  `GET /integration/conformance/v1/rules/{key}`, 2.45.0) reads ONE stored document of up to 4 MiB (the push cap) and
  answers any authenticated user or `rules` key, so it is admitted like the reads above:
  `ConformanceService.readRuleBody` first reads the row's `octet_length(document)` as a scalar (no row is a `404` that
  reserved nothing), reserves `RULE_READ_RATIO` (8, the entity read's shown-row ratio) times it in ONE step, reads the
  row, charges any growth since the size read, builds the response and ENCODES it (Ktor's `DefaultJson`, the bytes
  `respond` would send) INSIDE the reservation, and releases it when the text is returned; both routes answer that text
  as JSON (`TextContent`, the conversion import's idiom). A refusal is `throwReadBudgetHttp`: the `429` of contention,
  or the `400` when the one document is larger than the whole budget (not reachable at the 4 MiB cap against the 64 MiB
  ledger). On the machine route the order is `401`, per-key `429`, `403` scope, admission `429`, then the ledger's own
  `429`/`404`/`408`. The SPA's Attest dialog no longer disables the query's retry (the shared `shouldRetryQuery` retries
  a `429`) and keeps the rule five minutes (`staleTime`), so reopening it on every row is not a read per click. This
  closes the one exception once listed in `.claude/docs/conformance.md` "The people reads".
- **Reference:** the bullets above; `.claude/docs/persistence.md` "Catalog whole-workspace reads (2.19.0)".
- **Enforcement:** `CatalogFileReadBudgetTest`, `ReadLedgerTest`, and the entity suites (`EntityReadBudgetTest`,
  `EntityQueryRouteTest`, `EntityErrorsTest`, `EntityErrorsQueryChecksTest` for the check evaluation's permit/ledger
  rows and its shared single-flight (eight concurrent reports, ONE evaluation), `OntologyIntegrationFilterBudgetTest`),
  `ConformanceServiceTest` for the conformance scope preview (the diagnostic on an own-request miss, the `429` on
  contention, permits and reservation released) and `ConformanceReconcilerTest` for the reconciler's cycle (one permit
  and one reservation for three rules, the skip on no permit, the failure health on a tiny ledger), and
  `ConversionRoutesTest` for the conversion export (400 own-request, 429 contention, the wait for room, and the two reads
  ADDING on one reservation), `BackstageExportTest` (properties decoded once, one entity at a time),
  `EntityReadLineTest` (the export passes where a property-reading query is refused) and `ConversionImportRoutesTest` for the conversion import (its merge read, the conversion and the
  response encoding share one reservation), and `EntityBulkChangeTest` for the entity bulk change (400 own-request, 429
  contention on the check AND the real run, released once the response is built, and only the written rows' documents
  held while writing), `ConformanceRoutesTest` for the conformance rule document read (`429` on both surfaces while the
  ledger is full, a missing key a `404` that reserved nothing, released once the text is built), and
  `ConformanceQueryFactsTest` for the conformance facts of a query (the 16-byte-a-key and 256-byte-an-entity charge exact, released after,
  refused one byte short, the cap's `400`, nothing read for a query reading neither meta).
- **Exception:** the field history's bounded SQL-side scalar projection (`GET …/entities/{id}/versions?field=`, 2.71.0 —
  at most one page of at most 2,000 characters each, computed in PostgreSQL and never decoded into a document; "Field
  history" above), writers under a lock (`create`/`update` pass no reservation), the bounded page itself of a paged list
  (its page is capped by `pageSize`; only the rows its answer consults are reserved, round by round since 2.60.0, and an
  identity probe that reads no content column reserves nothing), identity-only reads (the review overlay
  `GET /api/v1/entities/review-status`, 2.72.0: two id selects over the entity table by the review predicate, no content
  column, so it reserves nothing; the telemetry storage collector's `count(*)` and catalog size reads, and the
  conversion export's `CatalogFileService.readStoredRevisions` id + revision lookup, select no content column, so they
  reserve nothing), the conversion import's `CatalogFileService.readIdentities` (a bounded SQL-side scalar projection:
  per row the three identity columns plus `jsonb_extract_path_text` of the admin-authored selector fields only —
  `SELECTOR_SPEC_FIELDS`, the single-word `spec.type`/`spec.lifecycle`, so each projected value is a hard-validated word
  of at most 63 characters and the `content` column itself is never selected; the result grows linearly with the active
  file count at a few hundred bytes per row, which is why it reserves nothing), the entity versions timeline
  (`entities/EntityVersionService.kt` `list`, 2.70.0: the version number, instant, origin, count, History id and the
  actor's display fields of at most `ENTITY_VERSIONS_KEPT` (100) rows per entity — the `team` and `document` columns are
  never selected, so it reserves nothing; one version's CONTENT is read through `readBody`, which reserves
  `ENTITY_VERSION_READ_RATIO` 8 times its stored bytes and encodes inside the reservation), the Source locations read
  (`entities/EntitySourceService.kt`, 2.63.0: ONE grouped aggregate over `entities.source_url` — the address, `count`,
  `max`/`min` of `last_synced_at` — whose rows are bounded by the paged `pageSize` and whose `document` and `content`
  columns are never selected, so it reserves nothing; the only text it carries is the stored address itself, which a
  location row returns by design — `EntitySourceListTest`), the smart source sync's identity read
  (`entities/EntitySourceSyncRead.kt` `linkedHeads`, 2.65.0: the id, identifier, blueprint identifier and
  `octet_length(synced_content)` of the entities linked to ONE location — no content column; its rows are bounded by the
  active entity count the workspace limit caps and it feeds the reservation of the content read that follows),
  registries capped at <= 200 rows, the conformance repository projection (`EntityService.stringPropertyValues`, 2.41.0:
  ONE string property of every active entity of the blueprints that declare it, SQL-side
  `left(jsonb_extract_path_text(document, 'properties', <id>), 501)` through `jsonTextAt` (JSON strings only, through
  `jsonTypeAt`, and never over a document `jsonb` would refuse), so the property id is a guarded simple identifier and
  each projected value is at most 501 characters; the `document` column itself is never selected and nothing is
  retained, the result growing linearly with the entity count which the workspace limit caps —
  `ConformanceRepositoryTest`), and the conformance rule mirror (`conformance_rules`: never read as a workspace, and
  bounded on write — `conformance.maxRules` rows, 1000 by default, and 64 MiB of stored documents in total, both checked
  under the table lock on every push; a push past either is a `400` naming the cap, `ConformanceServiceTest`) and the
  waiver mirror (`conformance_waivers`, 2.42.0: at most 1000 waivers a push within a 4 MiB body and 64 MiB of waiver
  text across all rules, checked under the same lock; a status read selects each record's waiver row id and last day
  only and loads its texts for the page's rows, never a whole set; `ConformanceWaiversTest`).

#### A page or single read fetches only the rows its answer consults

**A page or single read fetches only the rows its answer consults** (2.60.0).
- **Applies when:** adding or changing what an entity `list` page or a single entity `read`
  (`entities/EntityService.kt`, and the GraphQL/MCP entity reads and REST routes that call them) loads from rows other
  than the page's own: relation targets, the `_team`/`_user` rows the findings check, ownership-path rows, mirror
  landings, aggregation candidates.
- **Requirement:** the read loads (and reserves) only the rows the response's own pure functions ask about, found by
  running them against a recording index inside the read transaction (`entities/EntityNarrowRead.kt`): effective team
  (`computedSubjectOf`), `entityFindings`, and `probeComputedLookups` (the mirror hop walk and `$team` terminals, every
  aggregation's related entities and their effective team) — never a jq expression, a `properties` decode or the
  `OntologyReadBudget`. Rounds of "ask, resolve what was named" end when a pass asks nothing new; the index is then
  sealed and the last pass was an exact rehearsal of the response pass. A key is resolved by ONE constant-text identity
  probe (one JSON parameter, no content column, both sides folded by PostgreSQL `lower()`, through
  `uq_entities_blueprint_identifier_active`), compared EXACTLY in Kotlin (a case variant is absent, as in the whole
  snapshot), chunked at 200; an identifier no stored entity can have (NUL, an unpaired surrogate, over 200 code points)
  is answered absent and never bound. Rows whose CONTENT is wanted are admitted in ONE all-or-nothing `reserve` per
  round BEFORE any document crosses the wire (`TARGETS_ONLY_ADMISSION`, additive, so the total never exceeds the whole
  path's); an existence-only demand and a reference-free page reserve nothing. The responses, `total` and `revision` are
  byte-identical to the switch-off path. A key outside the blueprints `narrowTargets` would have loaded is answered
  absent with no statement, exactly as the whole snapshot answers it.
  An aggregation that can look INBOUND (no `pathFilter`, or an entry starting at its own target) asks "who points at this
  entity" by the target's identifier (2.82.0): one constant-text probe (two JSON parameters, no content column) through
  the V66 index names every row of the source blueprints (`inboundAggregationBlueprints`) that MAY name it, those rows
  join the round's one `reserve`, and the exact answer is read from their relations (`.claude/docs/persistence.md` "V66:
  entity relation targets"). Any cap (`NarrowReadLimits`: 4,096 identities, the inbound questions included, 262,144
  identifier characters, 24 rounds, 200,000 lookups per read), an inbound question about any other blueprint, or a lookup
  the sealed index never saw abandons the narrowed attempt: its reservation is closed, and the read runs once more on
  the whole path under the same wait deadline with a fresh attempt budget. One log line on
  `ch.nokillswit.entities.EntityNarrowRead` (INFO for a cap, WARN for an undemanded lookup; at most one a minute per
  reason, `NarrowReads.abandons` counts every one): the reason and counts, never an identifier. A cap only ever chooses
  the path, never the answer.
  **Discovery runs INSIDE the read transaction, bounded:** unlike the whole path, whose evaluation runs after the
  transaction closes, the rehearsal passes hold a pooled connection while they run. The work is bounded, jq-free and
  decodes no `properties`: the response's own pure functions walk relation values, a hash lookup per answer, over rows
  already held (the lazy inbound index over the loaded rows is one linear pass over their relations a round, rows the
  admission has already reserved). EVERY answer the recording index gives counts against `NarrowReadLimits.maxLookups`,
  each candidate an inbound question returns included, so a wide
  aggregation fan-out crosses the cap and falls back to the whole path, where evaluation runs outside the transaction. A
  page row whose pass noted no demand is settled (its answers can never change) and is not rehearsed again, so later
  rounds cost what is still being resolved, not the page times the rounds. The jq evaluation itself still runs after the
  transaction, on the `entity-jq` pool.
- **Reference:** `.claude/docs/persistence.md` "Narrow list and read (2.60.0)"; "Whole-workspace content reads are
  admitted through the one read ledger" above; `entities/EntityNarrowRead.kt`.
- **Enforcement:** `EntityNarrowReadParityTest` (two services over one database, `narrowReads` false vs true: the sample
  ontology on every blueprint, page size, sort and filter and every read, and seeded randomized ontologies with hostile
  references; every case also asserts ZERO abandons), `EntityNarrowReadBudgetTest` (reference-free page on a one-byte
  ledger, the peak does not grow with unreferenced rows, the exact peak admits and one byte less is the own-request
  `400`, a sibling's `429`, an aggregation page's peak follows the rows that name its entities, each cap's fallback answers the
  whole path's response and never books twice, an inbound fan-out over the lookup cap falls back with the same answer),
  `NarrowEntityIndexTest` (every answer is metered, inbound candidates included),
  `EntityProbeCompletenessTest` (every lookup the response makes is one the probe makes), `EntityRelationTargetsTest`,
  `EntityIdentityProbeSqlPlanTest` and `EntityInboundProbeSqlPlanTest`.
- **Exception:** `ENTITY_NARROW_READS=false` (`entityRead.narrowReads`, default `true`) is exactly the 2.59.0 read (and,
  since 2.69.0, 2.68.0's write path: the next rule).

#### A write judges a document against the rows it names, not the rows it might name

**A write judges a document against the rows it names, not the rows it might name** (2.69.0).
- **Applies when:** adding or changing what an entity write (`create`, `update`, a source sync, a bulk-change row, a
  source-sync row, an import row) loads to validate a document: `entities/EntityCreate.kt`, `EntityService.applyUpdate`,
  `entities/EntityWriteRead.kt`.
- **Requirement:** a write asks the database whether the (blueprint, identifier) pairs its own `entityFindings` named
  exist, with the constant-text identity probe (`ENTITY_IDENTITY_PROBE_SQL`: exact case-sensitive identifier,
  `storable`, chunks of 200, no content column), inside the V28-locked transaction it already holds, and judges on the
  answers — never a whole-blueprint load for a few lookups. The findings, in the same order, equal the whole snapshot's:
  a blueprint `narrowTargets` would not have loaded answers absent with no statement; an identifier no stored entity can
  have is answered absent and never bound. The bounds are the read's (`NarrowReadLimits`): crossing one, or a lookup
  nobody asked before, falls back to 2.68.0's whole `loadReadSet` and is counted (`NarrowReads.abandons`) and logged
  like a read's abandon, never an error, never a different answer. Validation is never moved outside the lock, one
  document is one transaction, and the writer stays exempt from the read ledger (the V28 lock serializes it; it holds at
  most one probe answer and, for the public create's response, the rows that response consults, found before the
  insert). The create
  caps are one aggregate in 2.68.0's order with its messages. The import's create keeps neither the row nor a response.
- **Reference:** `.claude/docs/persistence.md` "A write reads what it judges (2.69.0)"; the read twin above.
- **Enforcement:** `EntityWriteParityTest` (two services over one database, `narrowReads` false vs true, each in its own
  universe: findings, responses, stored rows, history events and cascades of the same script, including a case variant,
  a soft-deleted target, NUL, a lone surrogate, a self reference, a rename, an undeclared relation, an Inherited team, a
  duplicate reference, 3,000 and 5,000 references, the undeclared-key clear, an unlink, a source sync and a two-pass
  import; and the same script under a one-identity bound, which falls back on nearly every write),
  `EntityWriteStatementsTest` (the statements the driver was asked to prepare: the same list in a small and a large
  workspace, no content read of a related blueprint, the whole twin DOES read it and its import create is the public
  create's statements, and an inbound-aggregation create finds the rows naming it with one probe before the insert),
  `EntityWriteCapsTest` (the three refusals' messages, their order, each boundary and the byte boundary with team bytes
  and a soft-deleted row), `EntityProbeCompletenessTest`/`NarrowEntityIndexTest` and `EntityIdentityProbeSqlPlanTest`
  for the shared index and probe.
- **Exception:** `ENTITY_NARROW_READS=false` is 2.68.0's write exactly, an import create included (the kill switch and
  the comparison twin); `delete`, a rename's cascade and the referrer sweep keep their candidate
  scans; the blueprint definitions are read per write.

#### The response of a whole-workspace read is built inside its reservation

**The response of a whole-workspace read is built inside its reservation** (2.47.0).
- **Applies when:** a route answers the result of a whole-workspace entity read whose response can be large: the Entity
  graph (`GET /api/v1/entities/graph`, `entities/EntityGraphRead.kt` `graphBody`) and the Errors report
  (`GET /api/v1/entities/errors`, `entities/EntityErrors.kt` `errorsBody`).
- **Requirement:** the response is BUILT AND ENCODED before the read's reservation closes. The read is split so one
  function loads the rows and returns only the response DTO (`buildGraph`, `buildErrorReport`); with the decoded rows
  and sources out of scope the caller calls `ReadLedger.Reservation.recycle()` (what was charged so far is unreachable,
  so the prepaid pool is reset to everything held and later charges reuse that room before reserving more), charges the
  DTO's estimate (graph: 256 B per node and 160 B per edge plus two bytes per char of the
  identifier/title/icon/id/relation strings it keeps; Errors: 256 B per row plus the same string term over the entity,
  blueprint and saved-query rows plus `estimatedFindingsBytes` per entity and blueprint row, the figure
  `OntologyReadBudget.retainFindings` already uses), and encodes it with `infra/concurrency/ChargedJsonBody.kt` —
  `blueprintJson.encodeToStream` into 64 KiB chunks, each charged BEFORE it is allocated — so the body is never one
  unaccounted `String`. The Errors read also charges every subject's findings list to the reservation as the subject is
  BUILT (`materializeEntityErrorSubjects`; findings the shared generation keeps are its hold's bytes instead), before the DTO exists, so a report whose findings alone outgrow the ledger
  (hundreds of required properties x thousands of entities) is refused there, not after every list is on the heap; the
  post-`recycle()` DTO estimate then counts those findings again deliberately, because the two charges are never live
  together (the room is reused) and the reservation's high-water mark is the larger phase. The graph keeps only each
  row's findings COUNT (the list is garbage at once). A refusal while charging is the ledger's own (`400` when the read
  is too large on its own, `429` under contention; the graph keeps its query-shaped `400`), unchanged. The chunks are
  answered as they are (`toContent`: `WriteChannelContent`, `application/json; charset=UTF-8`, exact `Content-Length`;
  Compression still encodes it). Since 2.49.0 the UNFILTERED Entity graph (exactly no `blueprint`, no `q`, no `team`, no
  `query`; a `blueprint` naming every blueprint is not it) is encoded once per shared-workspace generation and KEPT:
  `SharedGeneration.unfilteredGraphBody` builds it inside the reader's reservation under a lock taken within the
  request's wait (readers arriving together encode it once; a reader without the lock in time builds its own in its own
  room and keeps nothing), and keeps it only when a whole graph read still fits beside the generation with it
  (`fitsBeside`) and the hold adopts its chunks (`SharedHold.adopt`, `ChargedJsonBody.chargedBytes` — every chunk at 64
  KiB); the kept body is then a part of the generation's `sharedBytes` and leaves with it (retired or evicted), and a
  body finished after its generation was retired is served and not kept. Every later unfiltered read of that generation
  answers the same immutable chunks through a fresh `toContent`, so status, headers and `Content-Length` are the
  unshared response's (a client the plugin would answer with gzip gets the kept variant instead:
  `Content-Encoding: gzip`, `Vary: Accept-Encoding`, the compressed length), and its reservation books nothing. **The
  gzip variant (2.59.0):** the Compression plugin would otherwise re-gzip those ~7.3 MiB (10,000 entities) on every
  response, so a kept body also keeps its gzip encoding, compressed ONCE per kept body, lazily by the first reader whose
  `Accept-Encoding` the plugin would answer with gzip (`plugins/ResponseEncoding.kt` `picksGzip`, the plugin's own rule
  — quality, priority, and its encoder map's order, where `identity` beats `gzip` at a tie, so `*` and `gzip, identity`
  are not gzip; `SharedGraphBodyTest` pins it against the plugin on a battery of headers) — lazily rather than with the
  body, so a generation nobody reads with gzip never spends the CPU or the bytes, and the first gzip reader pays once
  what the plugin charged every reader. It runs under the body's own lock (`SharedGeneration.keepGzipVariant`,
  `gzipBuilds` seam), into chunks charged one at a time to a reservation of its own opened beside the hold
  (`countRefusals = false`: a refusal there is invisible to the caller), and the hold ADOPTS the variant's
  `chargedBytes` exactly as it adopted the body's; it is attempted only when a body's worth of bytes plus `widestRoom`
  still fits beside the hold, and kept only when the actual variant does (otherwise `gzipDeclined` and the plugin
  compresses as before, never retried for that generation). A contention refusal, a lock not got in time, or a retired
  hold keeps nothing and costs the reader nothing but the plugin's own compression. The kept variant leaves with the
  body (`ChargedJsonBody.gzipVariant`, retired or evicted with the hold), and the answer is
  `ChargedJsonBody.toContent(code, gzip = true)`: the variant's bytes with `Content-Encoding: gzip`, the exact
  `Content-Length` and `Vary: Accept-Encoding` — a `Content-Encoding` already on the content makes the Compression
  plugin leave it alone (verified in `ktor-server-compression` 3.6.2), so only this response bypasses it. Only that
  pre-encoded answer names `Vary: Accept-Encoding` (exactly one line; the plugin appends its own to whatever it encodes,
  so every other answer — identity, deflate, the gzip fallback, a filtered graph, the Errors report — carries exactly
  the headers it carried before, and a second `Vary` on the plain content would double it); there is no `ETag` on these
  bodies, so no per-encoding validator exists to keep. A body under the plugin's 200-byte compression floor
  (`COMPRESSION_FLOOR_BYTES`, Ktor's `DEFAULT_MINIMAL_COMPRESSION_SIZE`, which is internal to the plugin; an empty
  workspace's graph) gets no variant, so it answers identity exactly as the plugin would. The one-off compression runs
  on `Dispatchers.Default` under the body lock, not on the request's thread. Measured (2026-12-14, a synthetic graph of
  10,000 nodes and 30,000 edges, 6.1 MiB of JSON, through the real app's Compression plugin): the plugin answered a gzip
  request in a median 43.8 ms (min 41.4, p90 50.3) on every response, the kept variant in 1.7 ms (min 1.2, p90 2.4), a
  25-fold cut of the per-request time that grows with the body (about 52 ms at 7.3 MiB). The variant is 393 KiB, about
  6% of the body — JSON of this shape compresses ~16:1 — charged as 7 whole 64 KiB chunks (448 KiB), so the generation's
  `sharedBytes` grows by under 0.5 MiB beside a 7.3 MiB body (about 6%); the room figures below stay as they are because
  the variant, like the body, is a part of the hold, not of any read's room, and `widestRoom` is still checked beside
  body AND variant. `graph()`/`errors()` stay the in-process seam returning the DTO (the `readRule`/`readRuleBody`
  precedent); the machine surfaces keep them.
- **Reference:** `.claude/docs/security.md` "Whole-workspace content reads are admitted through the one read ledger";
  `.claude/docs/testing.md` "Entity read budget".
- **Enforcement:** `ChargedJsonBodyTest` (byte equality with `encodeToString` for ASCII, Polish/CJK/surrogate-pair text
  and bodies spanning many chunks, chunk-exact charging, a refusal surfacing unchanged with nothing held),
  `ReadLedgerTest` (`recycle`), `EntityResponseBodyTest` (the routes' bytes, headers, `Content-Length` and gzip; the
  Errors findings charged while the subjects are built — a findings-heavy workspace refused with the named `400` at a
  small ledger and a `429` beside a sibling; `400` alone and `429` beside a sibling when the response outweighs the
  estimate, graph and Errors; the same `429` over HTTP and the same request answered with one chunk more room),
  `SharedGraphBodyTest` (the kept unfiltered body: the unshared response byte for byte with its headers and gzip, one
  encode per revision, a write answering the new graph, every filter building its own, its bytes on the hold and leaving
  with it, a reader without the lock keeping nothing, no keep without room for the wider of a whole graph read and a
  scope read beside it, or after retirement; the gzip variant: byte-identical once decompressed, one compression per
  kept body and a new one per revision, its bytes on the hold and leaving with it, declined without room and never
  retried, kept nothing under contention and tried again, dropped after retirement, never made for a filtered read,
  `Content-Encoding`/`Vary`/`Content-Length` of both answers, and the route choosing gzip exactly where the plugin
  does), `ChargedJsonBodyTest` (the variant's round trip, chunk-exact charging, its refusal, the content's headers),
  `ResponseEncodingTest` (`picksGzip`).
- **Exception:** the finished chunks outlive the reservation until Ktor has written them: a slow client keeps them (one
  byte copy of the response, never a String and never the decoded rows or the DTO) on the heap beyond what the ledger
  counts, the response-encoding slack residual 5 above leaves headroom for. The machine surfaces (`graph()`/`errors()`
  through GraphQL and MCP) are not built this way and keep their per-request document budgets.
- **Exception:** the other whole-workspace readers keep their own shape: the conversion export (element by
  element, `ChargedJsonBody.TwoArrays`), `readRuleBody` and the bulk change already encode inside their reservation; the
  paged list/read responses are bounded by `pageSize`; the machine surfaces (GraphQL, MCP) build their own bounded
  responses outside this path.

#### Heavy reads wait briefly before a 429

**Heavy reads wait briefly before a 429** (2.48.0).
- **Applies when:** a whole-workspace read is refused for CONTENTION — every `entity-query` permit is taken, or other
  reads hold the read ledger's room — on a path a person or a machine client waits on: the Entity graph, the Errors
  report, the entity list and read on `/api/v1` (`entities/EntityRoutes.kt`); the GraphQL `entities`/`entity`/`errors`
  fields and the MCP `list_entities`/`get_entity`/`ontology_errors` tools; the conformance scope preview (`CONTRACT.md`
  6.3, T-CR-12); since 2.59.0 the Backstage catalog's `GET /api/v1/files/graph` and `/files/errors`
  (`catalog/CatalogFileService.kt`'s `readWorkspace`; NOT its `/files/export`, see the Exception); since 2.75.0 the
  conversion export (`conversion/ConversionExportService.kt`, on the Entity graph's own setting), whose catalog source read
  (`readActiveSources`) is part of the same attempt.
- **Requirement:** the read waits, queued, for at most ONE deadline per request (`infra/concurrency/ReadWait.kt`'s
  `ReadWait`): `entityRead.waitMillis` (`ENTITY_READ_WAIT_MILLIS`, default 3000, 0..10000, boot-checked; 0 restores the
  immediate answer) for a user's `/api/v1` read and `entityRead.integrationWaitMillis` (`INTEGRATION_READ_WAIT_MILLIS`,
  default 2000, 0..2000 — T-CR-12's bound) for a machine read; since 2.59.0 the catalog graph and Errors have their own
  sibling, `catalogRead.waitMillis` (`CATALOG_READ_WAIT_MILLIS`, default 3000, 0..10000, boot-checked in
  `CatalogFileService`'s constructor; an operator may tune the Backstage world apart from the Port world), which runs
  through the same `withWaitingReservation`, the same user lane of the 16-place queue and the same `429` +
  `Retry-After: 1` (`throwReadBudgetHttp`) — the catalog has no query permits, so only the room wait applies. The permit
  wait (`acquireQuerySlot`) and the room wait share that deadline. The room wait never holds a database connection:
  `withWaitingReservation` runs the read, and on a contention refusal closes the attempt's reservation (its transaction
  has already ended with the exception), queues a FRESH empty reservation for the total the refused attempt asked for
  (`ReadLedger.Reservation.awaitRoom`), and runs the read again on the granted room, which its `reserve`s draw as
  credit; a read too large on its own (`ownRequest`) never waits. The queue is bounded: at most `MAX_READ_WAITERS` (16)
  readers wait for room and at most 16 for a permit, two of the room places at most from the integration lane
  (`ReadWaitLane`); the next is refused at once. A closing reservation grants the queue first-fit in arrival order; a
  newcomer that fits is still admitted at once (a large waiter can be passed over until its deadline); a granted wait
  that races its cancellation keeps the room on its reservation, which `close()` releases. A background reader (the
  conformance reconciler, `open(background = true)`) is refused AT ADMISSION while anyone waits for room (a decode
  overflow during an evaluation it has started is never refused for that reason, so a rule is never marked failed by an
  unrelated waiter), and a reconcile cycle stops between rules (carrying the rest over) when a user read waits for room
  or for a permit. Room granted to a waiter is credit that both `reserve` and an overflowing `charge` draw before
  booking anything new, and `recycle()` folds it into the prepaid pool; a waiter is woken only after the grant leaves
  the queue's lock. Each attempt of a bounded machine read starts from a fresh `OntologyReadBudget` (`forAttempt`). When
  the wait ends without room the answer is the one the path gave before 2.48.0 — `429` (with `Retry-After: 1`,
  `READ_RETRY_AFTER_SECONDS`, on every read-contention `429`: `throwReadBudgetHttp` and the permit refusal), GraphQL's
  "Temporarily unavailable" field error, MCP's `BUDGET_EXCEEDED` — and the refusal is counted ONCE
  (`ReadLedger.countRefusal`; a read that waited and then answered is not a refusal). Telemetry counts the readers that
  waited (`ledger.waited`). Since 2.49.0 the same deadline also covers a wait for a shared-workspace build another
  reader has in flight (`SharedWorkspace.lease`, at most `SHARED_BUILD_MAX_WAITERS` = 64 waiting; no lock in time is the
  same contention `429`, counted once), and a shared read's room wait is for room BESIDE the generation it leases.
- **Reference:** `infra/concurrency/ReadLedger.kt`, `infra/concurrency/ReadWait.kt`, `entities/EntityGraphRead.kt`
  (`withParsedQuery`, `acquireQuerySlot`; both permit waits go through `Semaphore.acquireWithin` (2.71.0), which gives
  back a permit whose request was cancelled, pinned by `ReadWaitPermitTest`), `entities/EntityService.kt`
  (`userReadWait`, `integrationReadWait`), `catalog/CatalogFileService.kt` (`readWorkspace`),
  `conformance/ConformanceReconciler.kt` (`reconcileWithinBudget`); `CONTRACT.md` T-CR-12.
- **Enforcement:** `ReadLedgerWaitTest` (grant on close, first-fit order, timeout and cancellation leave nothing held, a
  grant racing a cancellation released by `close()`, the 16/2 caps, only an empty reservation waits, the background
  reader refused while a reader waits, `withWaitingReservation` retrying on the granted room / refusing once at the
  deadline / never waiting on an own-request miss), `EntityReadWaitTest` (graph and Errors answer once a sibling's room
  frees, a query answers once a permit frees, the route answers `200` after waiting and `429` + `Retry-After: 1` when
  the wait runs out), `ConversionRoutesTest` (the conversion export waits for room at admission and for its
  response, and then answers the same bytes), `CatalogReadWaitTest` (the same for the catalog graph and Errors: the service answers once a
  sibling's room frees without counting a refusal, a cancelled queued read leaves nothing booked and no waiter, a wait
  of 0 refuses at once with `retryAfterSeconds` 1 and never queues, the routes answer `200` after waiting and `429` +
  `Retry-After: 1` when it runs out, the export answers an immediate `429` and never queues even with a wait configured,
  the setting is boot-checked in the service and refuses the application's start).
- **Exception:** these never wait and keep their immediate answer: the conversion import, the bulk change,
  the catalog `/files/export` (its response is re-encoded AFTER the reservation closes, which is why it is admitted at
  ×6 — a ratio calibrated by the 2026-10-25 probe under refuse-at-once; a queue would hand the next export its room the
  moment the previous one closes, so one export's encode would overlap the next one's decode every time, and ×3 already
  ran out of heap once; the entity export stays out of the wait for the same reason; the conversion export waits
  since 2.75.0, because its answer is encoded and charged INSIDE its reservation), the conformance rule document read, the Errors
  report's check evaluation (since 2.49.0 it waits, within the request's deadline, only for a shared-workspace build in
  flight; its room never waits), the reconciler (it yields instead), `check_entities` and the conformance `rules/{key}`
  read. The suite runs with all three waits at 0 (`TestEnvironment.configureApp`: `entityRead.waitMillis`,
  `entityRead.integrationWaitMillis`, `catalogRead.waitMillis`) so its contention tests stay immediate.

#### A long-lived shared holder is charged to the read ledger and makes way under pressure

**A long-lived shared holder is charged to the read ledger and makes way under pressure** (2.49.0).
- **Applies when:** code keeps decoded workspace content, an index over it, or an encoded response alive across requests.
- **Requirement:** the bytes are booked on the one `ReadLedger` as a `SharedHold` — settled from the reservation that
  built them (`Reservation.settleShared`: what was charged stays booked, the unused estimate and credit are released,
  and the builder's first lease is taken in the same locked step) or moved onto it (`SharedHold.adopt`, only bytes the
  reservation was charged for; the in-flight total does not move) — and reported as `sharedBytes`, a part of the
  in-flight total, so `inFlightBytes` is always the live reservations plus the live holds. At most one hold is ACTIVE;
  the content is read only under a lease (`SharedHold.lease`, `SharedLease`); a RETIRED hold takes no new lease and is
  freed by its last release; a hold without a lease is EVICTED whenever that admits a refused reader
  (`Reservation.add`'s refusal path) or a waiting one (`grantLocked`, which covers a reader queueing, a close and the
  last lease released) — never for a background reservation, never when evicting it would still admit nobody; a
  reservation opened `beside` the hold it leases counts the hold in its own-request verdict (it can never fit beside it,
  so it is a `400`, not a wait). A new generation retires the old one before it is
  built whole; one refreshed from the old one (2.80.0, `.claude/docs/persistence.md` "The next generation is refreshed from the
  one before it") leases it meanwhile and books only what it fetched; the rows taken over are booked once the old one is given
  up, so the two are booked together in full only while readers still lease the old one. Without the room it is built whole
  instead, on the terms above. Every hold state change runs
  under the ledger's wait lock and waiters are woken after leaving it; the eviction callback runs under that lock and
  only drops a reference. No second kind of holder, and no cache of workspace content outside the ledger.
- **Reference:** `infra/concurrency/ReadLedger.kt` (`SharedHold`), `infra/concurrency/ReadWait.kt`
  (`withWaitingReservation`'s `beside` and `countOwnRequest`), `entities/SharedWorkspace.kt`; the validity key and the
  consistency model: `.claude/docs/persistence.md` "Ontology revision (V39)".
- **Enforcement:** `ReadLedgerSharedTest` (settling, the peak, `beside`, eviction on refusal and on a grant, never when
  it admits nobody, never a leased hold and never for a background reservation, retirement, adoption, one active hold, a
  racing run leaving nothing booked), `ReadLedgerWaitTest` (a waiting read beside a hold; an uncounted own-request
  refusal), `SharedWorkspaceTest` and `SharedWorkspaceSitesTest` ("only the shared workspace settles or adopts ledger
  bytes").
- **Exception:** `ErrorChecksCache` (`entities/EntityErrorChecks.kt`: at most ten checks of at most 1,000 entity ids, 30
  s) — bounded, uncharged, older than this rule.

#### A shared read holds only its own working set, beside the generation it leased

**A shared read holds only its own working set, beside the generation it leased** (2.49.0).
- **Applies when:** a reader computes over `SharedWorkspace` — the Entity graph (`graph`/`graphBody`) and the REST
  Errors report (`errors`/`errorsBody`), a `team` filter included since 2.76.0, the GraphQL `errors` field and the MCP
  `ontology_errors` tool since 2.83.0 (`ontologyErrors`: each attempt charges a fresh per-request `OntologyReadBudget` every
  active blueprint's `DefinitionCost`, measured from the generation load's one parse, and every finding, the kept ones
  included — exactly the unshared decode's charges, pinned by `SharedWorkspaceReadTest`), the Errors check phase, the conformance scope
  preview and the reconciler (`withScopeWorkspace`); all behind `entityRead.sharedWorkspace` (`ENTITY_SHARED_WORKSPACE`,
  default `true`; `true`/`false` in any case, anything else refuses the boot; `false` is exactly the 2.48.0 reads).
- **Requirement:** the revision is the first statement of the read's own short snapshot (T1, `ontologyReadTransaction`,
  which also reads what the revision does not cover: the Errors report's saved queries, mappings, registry snapshot and
  rule health), closed before the lease; the generation is reached only through `SharedWorkspace.lease` and
  `SharedLease.use`; `lease` is never called inside a `withWaitingReservation` lambda; the read's reservation is opened
  `beside` the hold and admitted at its kind's figure before any row work (the table below), and that figure is charged
  at once for what it stands for (`occupy`; a query's per-row part only), so whatever is charged after it — findings
  the generation does not keep,
  decoded `properties` beyond a query's property prepay — is overflow, never a draw on room booked for something else;
  the ids a `q`, `team` or review filter matches are read after the lease, inside the reservation, in their own short
  transaction (T3) by the unshared read's own SQL predicate (`shownScope`: PostgreSQL's `unaccent` and `lower()` fold,
  which Kotlin cannot reproduce), each charged 64 B (`SHARED_MATCH_ID_BYTES`) as it arrives and dropped once the shown rows are known —
  read-committed against the generation, the conformance facts' tolerance; `properties` are decoded per read, charged to
  the read and memoized on the read's own row wrapper (`LeasedRow`), never on the shared row; no row or wrapper outlives
  the lease (strings in a DTO may); no database connection is held while waiting for a build, a lock, a permit or room
  (a `$rules`/`$violations` query reads its conformance facts in its own short transaction, T3, inside the reservation
  after the lease); both paths call the same pure builders (`graphSources`, `buildEntityGraph`,
  `materializeEntityErrorSubjects`, `entityErrorsReport`, `evaluateOnQueryPool`) with rows in id order; the read falls
  back to the unshared path only on an own-request refusal (it can never fit beside the generation — the lease is
  released first, so the idle generation can make way, and the unshared read's verdict is the one counted), a scope read
  only before its block has started (it checks `fitsBeside` first); contention is never a fallback. A generation too
  large to share (its build refused on its own, or no room left beside it for the wider of a whole graph read and a
  scope read, `SharedGeneration.widestRoom`) marks its revision unshareable and those reads run unshared; a graph body
  is kept only while that room stays free beside it. Should a scope read ever find no room beside a published generation
  anyway, it releases its lease and gives the generation up (`SharedWorkspace.giveWay`: the revision marked unshareable,
  the generation retired — freed at once when idle), so its unshared fallback, the reconciler's background read included
  (which never evicts), is not kept out by it.

  | Read | Admitted beside the generation (`SharedGeneration`), then |
  |---|---|
  | Errors (REST) | `scanRoom`: 192 B (`SHARED_SCAN_ROW_BYTES`) a shown row + 8 x the largest shown row's octets, occupied at once; the matched ids charged as read (overflow); the findings are the generation's (below), or charged as built (overflow) when it does not keep them; `recycle()`; the 2.47.0 response estimate and chunks |
  | Graph, unfiltered | the generation's kept body: nothing. The one encode per generation (and a reader that missed the body lock): as the row below |
  | Graph, `blueprint` / `q` / `team` / unfiltered | `graphRoom`: 512 B (`SHARED_GRAPH_ROW_BYTES`) a shown row + 256 B (`SHARED_GRAPH_EDGE_BYTES`) for every edge the shown rows can emit (their relation values + the widest stored team each) + 8 x the largest shown row, occupied at once (the matched ids charged before it as they are read); `recycle()`; `sharedGraphResponseEstimate` (96 B a node + 2 B a node-id char, 96 B an edge: the DTO's other strings are the generation's) and chunks |
  | Graph with `query` | `queryRoom`: 1,024 B (`SHARED_QUERY_ROW_BYTES`) for EVERY row, charged at once + `KeptProperties.room` of the rows of the blueprints the query reads properties of (2.81.0): 64 B a row and 256 B a named property, which the kept values draw on before they overflow, and 8 x the largest of those rows, charged at once (at most (8 - 3) x their octets in all); after the evaluation `recycle()`, then `graphRoom` of the rows shown AND returned, then the response as above |
  | Scope (preview, Errors check phase, reconciler) | `scopeRoom`: 1,024 B for every row and 8 x the largest row decoded in passing, occupied at once; the property values the queries name are overflow, memoized for the workspace's lifetime |

  **The entity findings are judged once and kept with the generation** (2.77.0, `entities/SharedFindings.kt`): an Errors
  or graph read asks for the findings of the rows it shows after its room is occupied; rows nobody asked for yet are
  judged under a lock taken within the read's wait, charged to a reservation of their own (opened `beside` the hold,
  counting no refusal) and adopted by the hold, per row `estimatedFindingsBytes` and nothing for a clean row — only
  while `widestRoom` and two more copies of ALL findings kept so far (a report's estimate and its encoded text) still fit
  beside it (`SharedGeneration.leavesRoom`, which the kept graph body and its gzip variant honour too, under one
  monitor: `adoptBeside`). Without the lock in time, or without room, the
  read judges its own rows and charges them as before; findings too large to keep are not tried again for that
  generation. A refreshed generation takes over the findings of the rows it took over, on the same terms, while no identity came or
  went (2.80.0). Findings the revision does not cover are never kept.

  At typical 10k that is about 1.9 MiB plus findings not kept for an Errors read, about 14 MiB for a whole graph, about 9.7 MiB
  for a query or a scope read — beside a generation of about 15.8 MiB.
- **Reference:** `entities/EntitySharedRead.kt`, `entities/SharedWorkspace.kt` (the room functions),
  `entities/EntityReadBudget.kt` (the constants and their derivation).
- **Enforcement:** `SharedWorkspaceReadTest` (parity of both paths for every reader, `q` included, and of the filtered
  bodies byte for byte, read-after-write, the readers that stay unshared, each kind's room measured beside the
  generation with what is charged on top of it, the own-request fallback through the readers, a scope read giving the
  generation up, waits and their cancellation, a budget miss releasing its lease, the check results' bounded lock,
  rollover, the check phase, the reconciler, the switch and its boot check), `SharedWorkspaceTest` (no generation
  published without `widestRoom` beside it; `giveWay`), `SharedGraphBodyTest` (the kept unfiltered graph body), `SharedFindingsTest` (the kept findings); manual
  review for the "nothing outlives the lease" clause.
- **Exception:** the readers that stay unshared — the entity list and read (REST, GraphQL, MCP), the conversion export,
  the bulk change and the conversion import merge.

### Telemetry

The in-app telemetry sampler (`.claude/docs/observability.md` "Telemetry") stores figures about the process in
`telemetry_processes`/`telemetry_samples`; the panel's ADMIN-only read API (`GET /api/v1/telemetry/current` and `/history`, whose
authorization rule lives in `authorization.md` and whose shapes in `observability.md` "Telemetry", "Read API") is the only reader
besides the database itself.

- **Applies when:** adding or changing a telemetry metric, label, collector or seam.
- **Requirement:** what is recorded is numbers and fixed-vocabulary labels only - the process identity (pod/container name, JVM
  start, optional build version/commit), memory and CPU figures, the pool, per-route request counts, latencies, 5xx and 429 counts,
  pressure figures (read-ledger bytes, permits, queue depths, refusal counts), the database and table-group sizes, and the active
  row counts of six workspace tables plus all rows of `catalog_file_events` and `entity_events`. The never-recorded list lives only in
  `.claude/docs/observability.md` "Telemetry". Cardinality is bounded by construction, because a registered metric name is never
  evicted and a label is a stored row: route labels come from the `isLabelled` shape rule over the real routing tree
  (`observability.md` lists them) and `*`; Ktor's per-route instruments are admitted by `TelemetryRegistry` only for ROUTED calls
  and never when the name holds a `?` (a flood of unrouted or rate-limited URLs registers nothing), capped at 2,000 names; table
  labels come from the fixed `COUNTED_TABLES` and group names, never from input; `Reading` truncates every label to 120
  characters. The pressure seams count, they never decide: `ReadLedger.snapshot()`/`refusals`, `EntityService.pressure()`/
  `queryRefusals`, `JqEvaluator.poolStats()`, `UrlFetcher.poolStats()` and `IntegrationPressureKey` (`IntegrationLimits.inUse`/
  `refusals`, `IntegrationRetainedLedger.inFlightBytes`) add counters and read-only snapshots; no limit, executor size or
  accounting moves to add one, and reading one cannot admit, refuse or queue anything.
- **Reference:** `.claude/docs/observability.md` "Telemetry" (the collectors and the label rule), `persistence.md` "Telemetry (V46)".
- **Enforcement:** `LatencyCollectorTest` (the label rule against the real routing tree, no query string in a label, templates only),
  `TelemetryRegistryTest` (the `?` and cap bounds), `StorageCollectorsTest` (every table in exactly one group; the counted tables are grouped),
  `PressureCollectorTest` and the seam tests (`ReadLedgerTest`, `IntegrationLimitsTest`, `JqCalculationTest`, `UrlFetchTest`);
  manual review for the rest - in particular that no collector selects a content column, and that a new metric or label is a
  number or a fixed-vocabulary label.
- **Exception:** none.

The read API's throttle is its own rule:

- **Applies when:** adding or changing a telemetry read route, or the `telemetry` rate bucket.
- **Requirement:** every telemetry read is mounted `authenticate { rateLimit(RateLimitName(TELEMETRY_RATE_LIMIT)) { … } }` - the
  bucket INSIDE `authenticate`, so its key is the verified user id (`user:<id>` from the JWT's `userId` claim), never the client
  address: an administrator behind a shared proxy keeps their own allowance and cannot spend someone else's. The bucket is 30 requests
  a minute per user in every mode, shared by all telemetry reads (the panel polls `current` every 60 s and reads one history per
  open section), is registered in `auth/RateLimits.kt`'s single `install(RateLimit)` (Ktor installs the plugin once) and answers the
  generic `429` problem. It runs before the ADMIN guard, so a non-ADMIN's refused requests spend their own bucket too. The address
  fallback of the key is unreachable behind `authenticate` and only keeps a mis-mounted bucket from throwing.
- **Reference:** `auth/RateLimits.kt` (`TELEMETRY_RATE_LIMIT`), `telemetry/TelemetryRoutes.kt`, `authorization.md` (the route bullet).
- **Enforcement:** `TelemetryRoutesTest` (both routes share one bucket of 30; the bucket is per user, not per address; a USER's 403s
  spend their own), `RateLimitResponseTest` (the exhausted bucket answers a problem+json `429`).
- **Exception:** none.

### SSO login (OIDC)

OpenID Connect sign-in behind `SSO_ENABLED` (default `false`; 2.32.0 shipped the server half, `auth/sso/`, and the SPA
half). Generic OIDC with Okta as the configured label: authorization code flow, PKCE S256, a confidential client
(`client_secret_basic`), the code exchanged server-side. It adds a way in; an SSO session is an ordinary Toadie session
(the same HS256 pair and `auth_sessions` family, so refresh, logout, revocation and the blocklist apply unchanged).
Roles stay Toadie's (`authorization.md`).

- **Applies when:** touching `auth/sso/`, the `sso:` block of `application.yaml`, `GET /api/v1/login/options`, or any of
  `/api/v1/login/sso/{start,callback,exchange}`.
- **Flag and boot checks:** with `sso.enabled=false` nothing is read, the three flow routes are not registered (`404`)
  and `GET /login/options` (registered always, in `SsoRoutes.kt`) answers `{"sso":null}`. With it on, the app REFUSES TO
  START (`SsoConfigException`, like the JWT-secret check) without an issuer, a client id, a client secret and a redirect
  URI (`SSO_REDIRECT_URI`, or `MAIL_APP_URL` + `/api/v1/login/sso/callback` through `resetAppUrl` — never the Host
  header); the redirect URI's path must EQUAL that callback path (no proxy sub-path, no trailing slash: the attempt
  cookie is `Path=/` and the callback's `Location` is root-relative, the `resetAppUrl` no-sub-path rule); `sso.issuer`
  is at most 512 characters (the `users.sso_issuer` column); `sso.enabled` is read like every boolean flag
  (case-insensitive `true`) and the client secret is trimmed like the issuer and client id; with
  `SSO_ALLOWED_EMAIL_DOMAINS` blank a boot-time WARN says any identity the provider authenticates may create an account
  (rely on the provider's app assignment); in production the issuer and redirect URI must be `https` (development also
  allows `http`); `sso.scopes` must include `openid`; the client secret is never logged or in any `toString`. Env:
  `SSO_ENABLED`, `SSO_LABEL` (default `Okta`), `SSO_ISSUER`, `SSO_CLIENT_ID`, `SSO_CLIENT_SECRET`, `SSO_REDIRECT_URI`,
  `SSO_POST_LOGOUT_REDIRECT_URI` (blank = the redirect URI's origin + `/login`; validated like the redirect URI — https
  in production, no userinfo/query/fragment — but with no path rule; read only by the sign-out below), `SSO_SCOPES`
  (default `openid email profile`), `SSO_ALLOWED_EMAIL_DOMAINS` (comma list, blank = any; applied to linking AND
  creation).
- **Outbound:** discovery, JWKS and the token endpoint go through `OperatorHttp` only ("Operator-configured outbound
  HTTP"), `allowHttp` in development only, via one lazily built client (the `SsoHttpKey` attribute is the test seam).
  Discovery (`<issuer>/.well-known/openid-configuration`) is fetched lazily and cached an hour; the fetch runs OUTSIDE
  any lock (`StaleServingCache`: single flight, fetch-then-swap) and a failure is never cached as good — when a refresh
  after the hour fails, the last good document keeps being served for up to 24 more hours with attempts spaced at least
  60 s apart, and with no usable copy the failure surfaces as `idp_unavailable`; its `issuer` must equal the configured
  one EXACTLY and, outside development, `authorization_endpoint`, `token_endpoint` and `jwks_uri` must be `https`.
- **Start** (`GET /login/sso/start`, a browser navigation): mints `state`, `nonce`, a PKCE verifier and a random `bind`
  and stores them in ONE cookie `toadie_sso` — `base64url(json).base64url(HMAC-SHA256)`, the key derived from the JWT
  secret with the label `toadie-sso-state`, verified in constant time, `HttpOnly`, `SameSite=Lax` (the callback is a
  cross-site top-level navigation, which Strict would not carry), `Max-Age=600`, `Path=/` and no `Domain` — in
  production named `__Host-toadie_sso` and `Secure` (the prefix makes a browser refuse a cookie tossed from a sibling
  subdomain), in development named `toadie_sso` and not `Secure` (plain http cannot carry a `__Host-` cookie). The
  cookie therefore rides every same-site request for its ten minutes, which is harmless: it is opaque to the SPA and
  read only by the callback and exchange routes. Setting and clearing use identical attributes. NO server-side attempt
  store exists (nothing to exhaust pre-authentication, no new instance-local state); a second start in the same browser
  replaces the cookie (the last attempt wins). It answers `302` to the authorization endpoint with `response_type=code`,
  `response_mode=query`, `client_id`, `redirect_uri`, `scope`, `state`, `nonce`, `code_challenge` and
  `code_challenge_method=S256`.
- **Reading the attempt cookie** (2.43.0): the callback and the exchange read `toadie_sso` with `CookieEncoding.RAW`
  (`readAttemptCookie()` in `auth/sso/SsoRoutes.kt`). The sealed value is base64url, so there is nothing to decode, and
  Ktor's default URI decoding would throw `URLDecodeException` on a client-sent `%` outside the flow's failure handling
  (a `500` with the raw cookie in an ERROR line). A malformed cookie is now an ordinary bad cookie: a `302` to
  `sso_error` on the callback, the uniform `401` on the exchange. Any other lazily decoded input that throws
  `URLDecodeException` is a fixed-text `400` (`MALFORMED_ESCAPE`, `plugins/ErrorHandling.kt`); a malformed query string
  already gets Ktor's own fixed `400`. Pinned by `MalformedEscapeTest` (in-process for the cookie, raw socket for the
  query, since no Ktor client can send a lone `%`). Found by Hammurabi's audit of its port of this flow.
- **Callback** (`GET /login/sso/callback`): EVERY outcome is a `302` — success to the relative
  `/login/sso#code=<hand-off>`, any failure (an IdP `error`, a bad cookie, an unreachable issuer, a validation or
  account refusal, an unexpected exception, AND a `429` from the bucket via the StatusPages handler) to
  `/login#sso_error=<cancelled|expired|failed|not_allowed>`; the fragment keeps the code out of server logs and
  `Referer` and the coarse error out of a query. The precise reason goes only to the `login.sso_failure` audit event.
  The cookie is verified (signature, expiry) and `state` compared constant-time BEFORE anything else, including an IdP
  `error` (a forged cross-site `?error=access_denied&state=x` is a `state_invalid`, never `cancelled`); a state mismatch
  or replay leaves the browser's cookie ALONE (such a request did not prove it owns the attempt, so it cannot kill a
  victim's in-flight sign-in). `state` is SINGLE-USE: after the compare, the attempt's state goes into a bounded
  in-memory seen-set (`SsoSeenStates`, 10,000 entries, each expiring with its cookie, the oldest evicted first —
  eviction never refuses a login) and a second callback with the same cookie is `state_invalid` BEFORE any
  token-endpoint request, which caps the pre-authentication token-endpoint amplification one reusable cookie would
  allow; the code is exchanged with the verifier at the token endpoint (a non-200 or a body without an `id_token` is
  `token_exchange_failed`); the ID token is validated; the account is resolved; a failure that owns the attempt clears
  the cookie, a success KEEPS it for the exchange.
- **ID token** (`IdTokenVerifier`): the header is decoded first and must be `alg=RS256` with a `kid` (an HS256 or `none`
  token is never verified); the JWK is picked by `kid`, must be `kty=RSA`, not `use=enc`, with a modulus of at least
  2048 bits, built with the JDK `KeyFactory` and verified by java-jwt's `Algorithm.RSA256`; the JWKS is cached an hour
  and an unknown `kid` triggers at most ONE refetch per minute (a token stream cannot become a JWKS stream; a stale
  cache refetches on any kid); like discovery it is fetched outside any lock and the last good key set is served for up
  to 24 more hours when a refresh fails. Checks: `iss` equals the configured issuer exactly, `aud` contains the client
  id, `azp` equals it when present, `exp`/`iat`/`nbf` with 60 s of leeway (`iat` and `exp` required), `nonce` equals the
  cookie's (constant-time), `sub` present (at most 255 characters), `email` present and well-formed, `email_verified`
  the JSON boolean `true` (a string, a missing claim or `false` is `email_unverified`), and the email domain admitted.
- **Hand-off and exchange:** the callback stores
  `{userId, authVersion, SHA-256(cookie.bind), outcome, ID token (when within the retention cap, see Sign-out)}` in
  `SsoHandoffs` — in-memory, per-instance (a restart means signing in again), 60 s TTL, single-use (one atomic remove),
  a hard cap of 10,000 entries (each up to 8 KiB with its ID token, about 80 MiB in the worst case — see the accepted
  risks), reached only AFTER the IdP authenticated a user — under a 256-bit code. `POST /login/sso/exchange {code}`
  first opens the request's attempt cookie (no valid cookie is the uniform `401` and leaves the hand-off intact), then
  consumes the hand-off (from there on any attempt with that code burns it) and requires `SHA-256(cookie.bind)` to equal
  the stored hash (constant-time): a code planted into another browser — login CSRF through the fragment — is useless
  without that browser's cookie. It clears the cookie, re-reads the user, requires it still active with the SAME
  `authVersion` (the `/login/mfa` verify shape), and answers the ordinary `LoginResponse` (`hasPassword` reflects the
  account); every failure is the uniform `401` and a `handoff_invalid` audit event. SSO logins skip email MFA: the
  identity provider's sign-on policy owns the second factor.
- **Account resolution** (`SsoAccounts` + `UserService.resolveSsoIdentity`, one transaction for the read-and-link): (1)
  `(issuer, subject)` matches a row — DELETED rows included, the V48 index is full — an active row is that user
  (`existing`), a deleted one is refused (`account_deleted`, its `login.sso_failure` event carrying the row's `userId`:
  deleting a user whose identity was LINKED revokes SSO access, and the identity cannot recreate it until an ADMIN
  releases the deleted row ("Unlinking (ADMIN)" below) — a deleted password-only account never had a link, so its email
  can be recreated through SSO as a fresh account); a stored pair that EQUALS the incoming one on the email-matched row
  (a concurrent first sign-in in two browsers) is that account (`existing`), not a conflict; (2) else an ACTIVE human
  account with the same canonical email is locked and linked (`linked`), UNLESS it is an ADMIN or has MFA enabled
  (`link_refused` — an IdP-asserted email never silently takes over an admin account or replaces a configured second
  factor; such users keep password login) or is already linked to another subject (`subject_conflict`); (3) else a USER
  account is created (`created`): NULL password, the default language, the default feature rows (the
  `UserService.create` path), the `name` claim through `sanitizeSingleLine` cut to 50 characters (the email local part
  as fallback), the reserved `@toadie.invalid` domain refused. A concurrent first sign-in that hits a unique index
  (23505) re-runs the whole resolution ONCE. A stored email is never overwritten from a claim. Every refusal ends as
  `not_allowed`.
- **Unlinking (ADMIN)** (`DELETE /api/v1/users/{id}/sso`, `UserService.unlinkSso`): (1) it NULLs
  `(sso_issuer, sso_subject)` together (the V48 `ck_users_sso_identity_pair` holds, the full unique index is untouched —
  a data update, no migration) and bumps `auth_version` in the SAME transaction under the row's `FOR UPDATE`, so every
  session of the target dies and the in-flight-callback race closes: the callback's account lookup locks the row too and
  returns the `authVersion` it read in ITS OWN transaction, the hand-off is issued from that value (no second read), and
  the exchange requires it — so a callback past its lookup before the unlink fails as `handoff_invalid`, and one after
  it no longer matches the identity (it links again by the ordinary rule; only a sign-in already past the callback
  cannot exchange, one still at the provider simply re-links); (2) there is NO remembered state: the next SSO sign-in
  links again through the ordinary email rule (`ssoLinkVerdict` LINK — never an ADMIN, never an MFA-enabled account,
  never one linked elsewhere), and a deleted row's released identity signs in under that same ordinary rule (it links to
  an active same-email account if one exists, otherwise a new account is created); (3) no password prerequisite for an
  ordinary account: unlinking a passwordless USER is allowed (the SPA warns) and leaves nobody able to sign in to it
  until the person signs in through the provider again or an ADMIN sets a password — but a passwordless ADMIN or
  MFA-enabled account (which never re-links by email) is refused with `409` `urn:toadie:password-not-set` until a
  password is set, so an unlink never locks out an ADMIN or MFA-enabled account or leaves no sign-in-capable admin (the
  remaining case: a passwordless ordinary account is reachable again only through an SSO sign-in that matches its email,
  or a password set by an administrator — unreachable meanwhile if its IdP email changed after linking or SSO is
  disabled); (4) the guard and status matrix (403 non-admin/self, 404s, the 409) lives in `authorization.md` (the
  `/users/{id}/sso` rule) — not restated here; the route exists with `SSO_ENABLED=false` too; (5) it reaches a
  SOFT-DELETED row (the one exception, `authorization.md`) — the `login.sso_failure reason=account_deleted` event names
  the `userId` to pass; (6) audited `user.sso_unlinked` with the stored issuer's HOST and `deleted`. To detach an
  identity for good, enable MFA on the account (or unassign the person in the identity provider) BEFORE unlinking: an
  IdP-asserted email re-links any non-ADMIN, non-MFA account (the accepted risk below), and an MFA-enabled passwordless
  account needs a password first (the `409`).
- **Sign-out** (RP-initiated logout, V49): the callback carries the raw ID token through the hand-off (in memory, at
  most 60 s) into `auth_sessions.id_token` at the exchange; a token over `MAX_RETAINED_ID_TOKEN_CHARS` (8192) is not
  retained at all (that login signs out locally only), a refresh keeps the row and so the token, and the token never
  reaches a log, an audit event, a response or any route but its own logout. `POST /logout` revokes FIRST
  (`AuthSessionService.revoke` selects the caller's own row `FOR UPDATE` and deletes it in one transaction, returning
  the token — overlapping logouts hand it to exactly one), the blocklist follows as before, and only then, when the row
  held a token, asks the provider seam (`auth/ProviderSignOut.kt`, published by `SsoRoutes.kt` only with
  `sso.enabled=true`, so `auth/` never imports `auth.sso`) for the end-session location, under `NonCancellable` (a
  client that hung up during the PROVIDER step cannot skip the `logout` audit; a cancellation during the body read or
  the blocklist write after revocation still can) and a 3 s deadline (`SIGN_OUT_DEADLINE`; a hung provider must not hold
  the logout for `OperatorHttp`'s own 10 s). A usable optional discovery member `end_session_endpoint` (same scheme rule
  as the other endpoints; absent, or failing the rule, it is null plus ONE WARN naming the field only — once per
  discovery fetch, so hourly per instance — and never fails a login) yields
  `200 {"endSessionUrl": "<end_session_endpoint>?id_token_hint=<token>&post_logout_redirect_uri=<sso.postLogoutRedirectUri>"}`
  with `Cache-Control: no-store` (the URL embeds the token); no `state` is sent. Everything else is the unchanged `204`:
  no token held, no usable endpoint (`unsupported`), or discovery unreadable or too slow at that moment (`unavailable`:
  the discovery cache serves a stale copy up to 24 h past its TTL — a refused refresh AND a hung one that misses the 3 s
  deadline both still redirect with the cached `end_session_endpoint` (the deadline case logs ONE different WARN ending
  `(deadline)`); past the staleness bound a failed read, or a hung one that hits the 3 s deadline, is `unavailable` and
  logout still succeeds locally, logging ONE WARN naming only the cause's class name and, for an `OperatorHttp` failure,
  its kind, or the bare `(deadline)` — never the URL or the token). A refresh that a deadline cancelled counts as an
  attempt for the 60 s retry spacing (`StaleServingCache`), so a hung issuer is asked once a minute, not once per
  logout; other cancellations still do not count. The `logout` audit event gains `sso` =
  `redirected`/`unsupported`/`unavailable` (`observability.md`). The post-logout redirect URI must be registered at the
  provider as a sign-out redirect URI; a mismatch is the provider's refusal page, never a Toadie error, and the local
  session is already gone.
- **Rate limit:** the per-IP `sso` bucket (30/min in production, 1000/min in development), registered inside the single
  `install(RateLimit)` in `RateLimits.kt`, fronts the three flow routes; `GET /login/options` stays outside it on
  purpose (a constant answer, and people signing in behind one NAT must never lose the SSO button to a `429`). All four
  answer `Cache-Control: no-store`.
- **Reference:** `auth/sso/` (`SsoConfig`, `SsoDiscovery`, `IdTokenVerifier`, `SsoStateCookie`, `SsoHandoffs`,
  `SsoAccounts`, `SsoFlow`, `SsoRoutes`), `auth/ProviderSignOut.kt`, `auth/AuthSessionService.kt` (`revoke`),
  `users/UserService.kt` (`resolveSsoIdentity`, `unlinkSso`), `plugins/ErrorHandling.kt` (the callback's 429 redirect),
  `V48__sso_identity.sql`, `V49__auth_sessions_id_token.sql`; audit names in `observability.md`.
- **Enforcement:** `SsoUnlinkTest` (the unlink status matrix incl. the `409`, session and refresh-token revocation,
  re-link, the in-flight race and the lookup's row lock, the deleted-row release, the flag-off route), `SsoLoginTest`
  (the three outcomes, every refusal, every token defect, cookie/state/hand-off integrity, the rotation seam, the
  throttled callback, the 23505 re-run), `IdTokenVerifierTest` (JWKS cache rules, discovery rules), `SsoStoresTest`
  (cookie, hand-off cap, seen-set, naming, the same-identity verdict), `StaleServingCacheTest` (single flight, bounded
  staleness), `SsoSignOutTest` (provider sign-out: the redirect, every `204` shape, revocation before the discovery
  read, no token or URL in any audit event), `SsoConfigTest` (every boot refusal, the flag-off 404s and `{"sso":null}`,
  and the construction-site grep pin), `AnonymousAccessTest` (the four public operations), `AuditCatalogTest`.
- **Accepted risks** (decided, not oversights):
  - Discovered endpoints (`authorization_endpoint`, `token_endpoint`, `jwks_uri`, and the optional
    `end_session_endpoint` — the browser is sent there carrying the ID token) are trusted on ANY https host, as standard
    OIDC discovery does: the issuer is operator configuration, fetched over TLS and compared byte for byte, and the
    document that names the endpoints is authenticated by that TLS connection.
  - An Okta org admin can assert any verified email, so can sign in as (and link to) any non-ADMIN, non-MFA account in
    the admitted domains; the identity provider's administrators are inside the trust boundary.
  - An account promoted to ADMIN after it was created or linked through SSO stays reachable by its Okta identity; the
    `link_refused` rule guards the link, not later promotion.
  - Email MFA enabled AFTER an account was linked is not applied on the SSO path (the identity provider's sign-on policy owns the second factor).
  - A key removed from the JWKS stays accepted while the JWKS cannot be refreshed, for at most its TTL plus the 24 h
    staleness bound (about 25 h); a fresh JWKS drops it at once.
  - If every ADMIN account is passwordless (created through SSO, then promoted) and the identity provider is
    unavailable, nobody can sign in as admin, and only another admin could set a password. Operators must keep at least
    one ADMIN with a password: ADMIN accounts are never linked by email, so a password-holding admin stays one unless it
    is deleted or demoted. No code guards this (decided: documented, not enforced).
  - The raw ID token rests in `auth_sessions.id_token` for the life of its session (decided, V49). It cannot be replayed
    at Toadie (an ID token is accepted only at the PKCE-bound, single-use, cookie-bound callback) or at Okta's APIs. It
    IS replayable for at most the ID token's lifetime (Okta: 1 h) at any OTHER consumer that accepts this client id as
    its audience, so the Okta app must not be shared with another system. It carries the ID-token claims (subject,
    email, name) in clear, and it is the database's one plaintext bearer-shaped column (a dump holds it, see
    `k8s/BACKUP-RESTORE.md`). Its use is as `id_token_hint` at the provider's end-session endpoint, and that end-session
    URL (with the hint) passes through the browser and the identity provider's logs, as any GET-based RP-initiated
    logout does. The row, and the token with it, is deleted at logout and by the login-time expiry prune; an
    `auth_version` bump (an unlink, a password change) makes the session unusable but leaves the row until its expiry
    and the next prune. The column is selected nowhere but the revoking logout, and the token is never logged, audited
    or returned except in that logout's end-session URL.
  - The hand-off store's worst case grows with the retained token: 10,000 entries x 8 KiB
    (`MAX_RETAINED_ID_TOKEN_CHARS`) is about 80 MiB, reachable only through IdP-authenticated callbacks (real Okta ID
    tokens are 1-2 KiB).
  - An ID token whose `aud` is an array without `azp` is accepted when the array contains the client id (OIDC Core asks
    for `azp` only for multiple audiences, and Okta issues a single audience).
- **Exception:** none.

#### Report-key handling in the runner kit (2.41.0)

- **Applies when:** changing `tools/conformance-report/` (the script or the action), or documenting how a CI pipeline uses a `report`-scope key.
- **Requirement:** the kit never lets the key leave the process by any route but TLS to Toadie: it is read only from
  `TOADIE_CONFORMANCE_KEY`, checked without being printed, and given to `curl` on stdin as a config line (so it is in no
  argument, and `unset` in curl's environment); the script never traces (`set +x` first), disables core dumps, never
  follows a redirect, refuses plain `http` except for `localhost`/`127.0.0.1` (where no proxy is used, so a proxy never
  sees a bearer), and caps the response. A key with a quote, backslash, whitespace, control or non-ASCII character is
  refused before any request. The README's guidance is binding for adopters: report only from `push` to the default
  branch or `schedule` (never `pull_request_target`, never fork PRs), in a job of its own that holds the key and reads
  the verdict from `needs.<job>.outputs` (the job that runs repository code never gets the key), with the key in an
  environment (GitHub) or Protected and Masked variable (GitLab) restricted to the default branch, one key per runner.
- **Reference:** `tools/conformance-report/README.md` ("Keeping the key safe"); `conformance.md` "Runner kit" and
  "Reporting results" (the accepted risk of a `report` key's authority).
- **Enforcement:** the "conformance runner kit" suite in `web/src/test/infrastructure.test.js` (static pins plus the
  behavioural tests: the key absent from every output, from `curl`'s argv and environment and present only on its stdin;
  refusals never reach `curl`).
- **Exception:** none.

### Not yet ported from Lettuce

Each of these is a fully worked-out Lettuce subsystem (implementation + tests + docs); port it rather than redesigning,
and restore its section of Lettuce's security doc alongside:

- **Field encryption at rest** (`infra/crypto/FieldCipher.kt`, `DATA_ENCRYPTION_KEY` + fail-closed burned-key check, the
  `EncryptedAtRest` rotation-backfill registry, never filter/sort encrypted columns in SQL).

### Port GraphQL integration (2.7.0)

The separate machine API is disabled by default and uses dedicated revocable keys. Its
limits apply in addition to existing entity read/computation budgets; it never loads private
saved queries. Exact credential, admission, parser, execution, and response rules and their
regression boundaries live in [integration-api.md](integration-api.md).

#### Login-account data on the machine surface

**Login-account data on the machine surface** (2.46.0).
- **Applies when:** an integration surface (GraphQL or an MCP tool) returns a member that describes WHO did something — a creator, an event actor.
- **Requirement:** login accounts are excluded from the machine surface, with exactly TWO named provenance exceptions,
  both the same shape — a display name plus a deleted flag, never the account id, email or role: an entity or
  blueprint's `creatorName`/`creatorDeleted` (GraphQL; its `createdBy` id too, the older exception), and the "history
  actors" of the MCP `get_entity_history` tool (`userName`, `userDeleted`, `userServiceAccount`; the REST event's
  `userId` is stripped by `historyActorItemJson`). A new actor member needs its own named exception in
  `integration-api.md`.
- **Reference:** `.claude/docs/integration-api.md` "Contract and scope" (the provenance exception) and the `get_entity_history` row of the MCP tool table.
- **Enforcement:** `IntegrationMcpTest` (`get_entity_history answers the REST events…` pins the item's exact key set and the absence of `userId`).
- **Exception:** none.

#### Bulk change values on the machine surface

**Bulk change values on the machine surface** (2.46.0).
- **Applies when:** a bulk change `value` is accepted from any surface (REST `POST …/bulk-change[/check]`, the MCP `bulk_change_entities` tool).
- **Requirement:** `requireBulkShape` is the ONE shape rule for both surfaces: an ADD/REMOVE `value` names at most
  `MAX_BULK_ITEMS` (1000) items, and any `value` nests at most `API_MAX_JSON_DEPTH - 1` (127) levels — the MCP scan
  allows 512, so without it a tool call could store a value REST can no longer PUT back. ADD/REMOVE membership is
  hash-set based (linear in the stored list plus the value), so a long stored list cannot make one call quadratic. The
  MCP tool's `dryRun` must be a JSON boolean.
- **Reference:** `entities/EntityBulk.kt` (`requireBulkShape`, `applyBulkOperation`), `plugins/JsonShapeLimit.kt` (the
  depth rationale), `integration/McpTools.kt` (`requireBool`).
- **Enforcement:** `EntityBulkPlanTest` (the caps, the depth, the linear-time bound), `EntityBulkChangeTest` (the REST
  `400`s), `IntegrationMcpTest` and `McpToolsTest` (the tool's refusals).
- **Exception:** none.

Since 2.42.0, while `CONFORMANCE_ENABLED`, a `read` or `write` MCP key also reads ADR conformance through three tools
(`list_rules` since 2.43.0, `rules_for_entity`, `rule_summary`; the scope rule lives in
[integration-api.md](integration-api.md) "MCP endpoint"). Everything they return is already visible to every signed-in
user through the people routes; the new fact is that it is FREE TEXT from other parties (Hammurabi's rule names,
runners' messages and reporter names, attesters' notes, waiver reasons and approvers, and URLs) handed to an agent, so
an agent must treat it as data, never as instructions (each tool's description says so). The tools run the REST read
paths unchanged, take no ledger reservation (they select scalar columns only, never a document: the entity lookup is
`findStoredIdentity`, not `findByIdentity`) and add no outbound HTTP (a waiver or evidence `url` is returned, never
fetched).
