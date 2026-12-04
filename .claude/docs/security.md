### Security posture: development vs production mode

**Local-demo network boundary.** Compose publishes the app (:8081), PostgreSQL (:5433), and Mailpit (:8026) on `127.0.0.1` only. Do not widen those bindings casually: the demo has burned credentials, HTTP, and an unauthenticated mailbox containing reset/MFA emails. Remote deployment needs a separate production configuration with private secrets, TLS, and private database/mail services. Existing containers retain old bindings until recreated; editing YAML does not secure a running container retroactively.

`ktor.development` is env-overridable (`$KTOR_DEVELOPMENT:true`): local `:server:run`/tests default to development mode; **the Docker image ships `KTOR_DEVELOPMENT=false`** (production mode), and `docker-compose.yaml` explicitly sets it back to `true` because it is the local plain-HTTP demo. Production mode activates HSTS + HTTPS redirect and three **fail-closed startup checks**:

- **JWT secret** (`plugins/Security.kt`): blank, the placeholder `"secret"`, the repo-committed compose demo key (`dev-only-00366d…`), or the `k8s/templates/secret.yaml` template placeholder (`CHANGE-ME-openssl-rand-hex-32`) → warn in development, **refuse to start** in production. Set a strong private `JWT_SECRET`.
- **Seed passwords** (`infra/db/Bootstrap.kt`, module `configureBootstrap`, runs after `configureDatabase`): in production mode, if any active account still carries the well-known `changeme` bcrypt hash the app **refuses to start**. Setting `ADMIN_INITIAL_PASSWORD` (config `bootstrap.adminInitialPassword`) rotates the V3 seed admin's password at startup — idempotent: only applied while the admin still has the seed hash, so an admin-chosen password is never overwritten. An applicable nonblank bootstrap value is checked before hashing: the shared minimum of 10 characters and maximum of 71 UTF-8 bytes apply, and the burned `changeme` / `CHANGE-ME` values are explicitly refused. A new salted hash must never disguise the public seed password. Invalid values fail startup in every mode when rotation is needed. Once the seed has already been rotated, obsolete bootstrap configuration is ignored; an upgrade must not reject an unused legacy initial password. Covered by `BootstrapTest`; seed-mutating tests restore state via `TestSeedState.restoreSeedAccounts()` (`TestEnvironment.kt`).

- **Mail transport** (`infra/mail/Mail.kt`): `mail.transport=log` writes outbound email (including reset links and MFA codes) into the application log — permitted with a warning in development, **refuse to start** in production; `smtp` with a blank host refuses to start in **any** mode. See "Outbound email" below.

(Lettuce has one more fail-closed check — the data-encryption key; it arrives with field encryption at rest, see "Not yet ported" below.)

**JWT/session model** (`auth/Tokens.kt`, `auth/AuthSessionService.kt`, `plugins/Security.kt`): every access/refresh pair carries a random `jti` and a shared `sid` identifying one login's database-backed family (`auth_sessions`, V25). The verifier requires signature/issuer/audience/expiry, access `typ`, a non-revoked `jti`, and a LIVE family belonging to the token's non-wrapping UInt user id. Every request checks the family against the active user's monotonic `auth_version` in PostgreSQL — acceptance is never cached. Password changes (including bootstrap/reset) and email/role changes advance that version atomically; deletion fails the active-user check. Same-clock-tick changes invalidate old access AND refresh tokens, and restoring a role never resurrects an old session. Logout deletes the entire family, including every superseded refresh generation, without requiring a body; unrelated logins/devices stay alive. Renewal updates an existing row only, cannot resurrect logout, and never shortens the family's expiry. The older per-jti blocklist/cache remains an additional defense, not the account/session revocation boundary. Already-authorized in-flight requests may finish. **Upgrade:** tokens without `sid` are rejected; deploying V25 requires everyone to sign in again. Session revocation works across instances; MFA challenges and throttles still require the documented single-replica posture. Configuration: `JWT_SECRET` (above), `JWT_ISSUER` (default `http://0.0.0.0:8081/`), `JWT_AUDIENCE` (`toadie-api`), `JWT_REALM` (`toadie-api`), `JWT_ACCESS_EXPIRES_IN_SECONDS` (900 — the short-lived bearer the SPA silently refreshes) and `JWT_REFRESH_EXPIRES_IN_SECONDS` (3600 — pure-sliding: each refresh mints a fresh pair, so an idle session ends after this window), all in `application.yaml`'s `jwt:` block.

**An outage reads as 500, never 401** (2.18.2; ported from Lettuce v3.16.2 and Flow).
- **Applies when:** changing the JWT `validate`/`challenge` pair in `plugins/Security.kt`, or any lookup that runs inside it (`TokenBlocklistService.isRevoked`, `AuthSessionService.isActive`).
- **Requirement:** a structurally invalid token (wrong audience/`typ`, no `jti`, no `userId`/`sid`) is rejected BEFORE any database call and answers 401. A revocation or session lookup that THROWS (database unreachable, pool acquire timeout) is an outage, not an invalid token. Ktor's JWT provider turns an ordinary throw out of `validate` into a plain challenge (it rethrows cancellation; it also catches JVM `Error`s, which therefore still read as a 401 — the wrapper does not change that), so `catchingFailures` (`infra/Failures.kt` — the cancellation-safe catch for this path; `UrlFetch` and the import loops carry their own justified ones) stashes an ordinary `Exception` under `BlocklistFailureKey` on the call, `validate` returns null, and `challenge` answers the catch-all's `500` problem+json via `respondInternalError` (logged once at ERROR with the cause, like every unhandled exception) instead of the 401 the SPA reads as session expiry. `CancellationException` is rethrown untouched. No new audit event: the outage is an operational failure, not a security decision.
- **Reference:** `plugins/Security.kt`, `infra/Failures.kt`, `plugins/ErrorHandling.kt` (`respondInternalError`); the 500 is the spec's already-declared cross-cutting response, so OpenAPI conformance needs nothing new.
- **Enforcement:** `BlocklistOutageTest` (failing blocklist and failing session lookup answer 500; refresh-token, jti-less and malformed bearers stay 401 during the outage) and `CatchingFailuresTest`.
- **Exception:** none.

**SPA session boundaries.** Graph controllers and HTTP refresh work belong to one login
family. Decode `sid` only to partition local work, never as proof of authentication; the
server remains the verifier. Refresh within a family preserves pending graph edits, while
sign-out, a different login (including the same user id), and cross-tab session replacement
invalidate them. A delayed 401 or refresh response from an old session must neither restore
its credentials, replay its request, nor clear a newer login. Keep refresh single-flight
within its owning session, and preserve transient-failure behavior. Already-dispatched,
authorized server requests may still finish; client cancellation is not transaction rollback.

**Token storage & response headers (the XSS posture).** The SPA keeps BOTH tokens in `localStorage` under `toadie.auth.*` (`web/src/api/session.ts` — access, refresh, roles, userId, disabledFeatures; no password is ever persisted; everything else in localStorage is view state). A deliberate trade-off, documented rather than hidden: any script running on the origin can read the REFRESH token, i.e. a renewable session unbound to device/IP revoked by session logout or a credential/identity change — so the real control is keeping foreign script out. That control is `plugins/SecurityHeaders.kt`, installed unconditionally and pinned by `ServerTest`: a strict CSP (`script-src 'self'`, `object-src 'none'`, `base-uri 'self'`, `frame-ancestors 'none'`), `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`. Consequences: never weaken `script-src` (no CDN scripts, no `unsafe-inline` — Vite bundles everything same-origin, fonts included), and the SPA must stay free of `dangerouslySetInnerHTML`/`eval` sinks (currently zero). Cross-application Markdown (a MANUAL rule's `instructions`, 2.43.0) is rendered by `react-markdown` through `web/src/components/RuleInstructions.tsx` only, and the guarantees are: no third-party plugin (our own remark plugin `utils/ruleInstructionsTree.ts` runs on the parsed tree); raw HTML shown as LITERAL TEXT, never as an element or attribute (`skipHtml` stays as a second wall); an element allow-list; `http(s)`-only link destinations (everything else is plain label text); an image is never an `<img>` (a link or text "Image: alt"), so nothing loads; at most 4000 characters, cut with "…" before parsing; nesting depth is bounded twice: a cheap pre-parse line scan (`utils/ruleInstructionsScan.ts`, counting each line's leading `>`/list markers and the indentation that nests lists) sends a document that could nest past `MAX_TREE_DEPTH` (24) to plain pre-wrapped text WITHOUT parsing it (micromark pays for hostile nesting before any depth check can run: 4000 characters of `-<TAB>` cost 0.75 s of main thread, 3 s at 4x CPU, now ~2 ms), and the parsed tree's depth is then bounded iteratively as the second wall (the same plain, byte-exact text, because a few hundred nested quotes or list levels overflow React's stack); each link anchor is `dir="ltr"`, its label is its own inline-block box (`.ruleLinkLabel` in `theme.module.css`: a separate bidi paragraph, one line, ellipsis) and its host hint a `<bdi dir="ltr">`, so no right-to-left context (a U+200F mark, an override, a stray U+2069/U+2029 or unbalanced U+2066 inside a label) can repaint the host or paint it beside ANOTHER link's label (fuzzed in headless Chromium: 0 misplaced hints); an anchor never nests (an inner link or image inside a label is its text only), a label is one line of at most 120 characters (hard breaks become spaces) and every image alt is cut to 120 characters too, an image counting as "Image: alt" (or "Image") toward the label limit, so no input can push the real host out of view; the renderer has its own error boundary and a plain-text fallback, and its lazy chunk is exempt from the global chunk-reload recovery (`utils/optionalChunk.ts`), so a renderer or chunk failure never takes the dialog down. It builds React elements, so it needs no inline script, `eval` or new CSP source (`img-src` is never exercised). The ONE third-party `innerHTML` sink in the bundle is `decode-named-character-reference/index.dom.js` (a micromark dependency): it only ever receives `[0-9A-Za-z]{1,31}` between `&` and `;` and writes to a detached element, so it is not exploitable. `src/utils/markdownSources.test.ts` pins that `react-markdown` is imported by only `MarkdownView.tsx` and `RuleInstructionsMarkdown.tsx` and that `rehype-raw` appears nowhere. The dagre graph-layout Web Worker (`web/src/utils/graphLayoutWorker.ts`, 2.20.0) is a separate hashed same-origin ES-module chunk, which `script-src 'self'` already covers (no `worker-src`/`child-src` is set, so workers fall back to it): never add `worker-src 'none'`, and never inline it (`?worker&inline` builds a `blob:` worker the policy blocks). Moving tokens to httpOnly cookies would trade this for CSRF machinery — revisit only with that full picture.

**Login timing equalizer** (`auth/AuthRoutes.kt` + `TIMING_EQUALIZER_HASH` in `auth/Passwords.kt`): an unknown email pays a full, discarded bcrypt verify against a fixed cost-12 hash so its 401 takes as long as a wrong password's — without it, response timing is an account-enumeration oracle (the reset path equalizes via async processing; login equalizes in-line).

**Passwordless accounts (V48).** A `users.password_hash` of NULL is an account with no password (SSO-only; schema in `persistence.md` "V48"). Every password check still pays the bcrypt round: `verifyPassword(plain, null)` verifies against `TIMING_EQUALIZER_HASH` and fails, so the cost matches a wrong password. `POST /login` answers the same 401 body, counts toward the same per-account lockout, and audits `login.failure` with `reason=no_password`. `POST /password-reset` still answers `202`; the async worker mints no token, sends no email and audits `password_reset.skipped` (`reason=no_password`). A self-service `PUT /users/{id}/password` answers a typed `409` (`urn:toadie:password-not-set`) because no current password exists. An account without a password therefore gets one ONLY from ANOTHER admin (the self path answers `409 password-not-set`, so a passwordless admin cannot set its own); that stays ALLOWED, the deliberate audited break-glass (`password.changed`), and afterwards the account has a password and `hasPassword` is true. Enforcement: `PasswordlessAccountTest`. Audit names: `observability.md`.

**Per-account login lockout** (`auth/LoginThrottle.kt`, wired in `configureAuthRoutes`): after `security.lockout.threshold` (default 5, `$LOGIN_LOCKOUT_THRESHOLD`) consecutive failures for one submitted email, `/login` answers `429` for `security.lockout.durationSeconds` (default 900, `$LOGIN_LOCKOUT_DURATION_SECONDS`) — even with the correct password, and regardless of whether the account exists (no enumeration signal). A success resets the counter. In-memory and per-instance by design (single-replica deployment; a restart only resets the throttle). Complements the per-IP `RateLimit` bucket, which rotating hosts sidestep. The lockout 429 is **thrown** (`TooManyRequestsException`), never `respondProblem`ed directly — StatusPages' generic 429 status handler rewrites any non-StatusPages 429, so only the exception path keeps the specific detail. Tests: `LoginThrottleTest` (unit, injected clock) + `LoginLockoutTest` (route). The SPA maps login 429s to a generic localized sign-in-throttling message (`auth.accountLocked`), covering account lockout, IP limits, and MFA capacity. An email longer than 254 characters is rejected with a plain `400` before the lockout logic ever runs (`auth/AuthRoutes.kt`, sharing `users/MAX_EMAIL_LENGTH`) — no stored account can exceed that length, so this carries no enumeration signal.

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

**Per-IP login bucket** (`security.rateLimit.loginPerMinute`, `$LOGIN_RATE_LIMIT_PER_MINUTE`, registered in `configureAuthRoutes`): blank **follows the mode** — 10/min in production, 1000/min in development — and an explicit number pins it in either mode (the `http.exposeOpenApi` idiom). Development is lifted because the e2e suite drives its logins from one host and would otherwise sleep out the bucket; **the per-account lockout above is the actual brute-force defence and is identical in both modes**. The sibling `refresh` bucket defaults to 30/min in both modes and is pinnable via `security.rateLimit.refreshPerMinute` (`$REFRESH_RATE_LIMIT_PER_MINUTE`). `RateLimitResponseTest` and `LoginTest` pin the value to `10` explicitly, since tests run in development mode.

**Per-IP integration bucket** (`security.rateLimit.integrationPerMinute`, `$INTEGRATION_RATE_LIMIT_PER_MINUTE`, registered beside the login bucket in `configureAuthRoutes` — Ktor installs `RateLimit` once — and applied to every integration route (`/integration/graphql`, `/integration/graphql/schema`, `/integration/mcp` and, since 2.39.0, the eight `/integration/conformance/v1` routes — six rule routes (the waiver push since 2.42.0) and, since 2.41.0, `due` and `results`) in `integration/Integration.kt`): the same mode-following rule — blank is 300/min in production, 3000/min in development (the e2e GraphQL smoke and the Playwright suite drive from one host), a number pins it. It fronts authentication, so a bearer-less flood is throttled per client address before it can write more than its `integration.auth_failed` lines. The 429 is Ktor's, not audited; limits, the NAT caveat and the admission-after-authentication order live in `integration-api.md` "Deployment and limits". `RateLimitResponseTest` pins the bucket and the resolution rule (`integrationRateLimit`).

**Per-user conformance attestation bucket** (2.40.0, `conformance.attestationsPerMinute`, `$CONFORMANCE_ATTESTATIONS_PER_MINUTE`, 1..600, default 30): registered in `configureAuthRoutes` like the others, mounted on `POST …/conformance/{key}/attestations` AND on the re-check request (`POST …/conformance/{key}/recheck`; ONE bucket per user covers both, so they share the allowance) ONLY inside `authenticate` and keyed by the verified `userId` claim, never the address (the telemetry bucket's rule). It answers `429` + `Retry-After` right after the `401` — the order and the rest live in `.claude/docs/conformance.md` "The attestation write". `ConformanceAttestationRateLimitTest` pins it.

**Instance-local TTL stores.**

- **Applies when:** adding or changing an in-memory, expiring, bounded keyed store (a challenge, hand-off, replay set).
- **Requirement:** it is a thin policy over `infra/concurrency/BoundedTtlStore` — no second map, lock or sweep. The policy class owns key generation, the expiry verdict on read, its exception type and its audit reasons; capacity and TTL numbers stay in the policy class.
- **Reference:** `infra/concurrency/BoundedTtlStore.kt`; `MfaChallenges`, `SsoHandoffs`, `SsoSeenStates`; BACKLOG "Remove instance-local state before allowing multiple app replicas".
- **Enforcement:** manual review; `BoundedTtlStoreTest` pins the primitive's contract.
- **Exception:** the per-principal throttles `LoginThrottle` and `PasswordResetThrottle` (never-refusing recency maps with cadence maintenance; `LoginThrottle` never evicts an active lockout) stay their own pair.

**Email MFA (opt-in)** (`auth/MfaChallenges.kt` + `auth/MfaEmail.kt`, wired in `configureAuthRoutes`): a per-user second factor behind the `MFA` feature flag — **the one inverted-default flag**: `V13` seeds every existing user as MFA-disabled and `UserService.create` inserts the disabled row for every new user (admin create and test seeds both funnel through it), so MFA is OFF until an admin removes the row via the features PUT (the per-user editor or the `/feature-flags` bulk screen; mind the wholesale-replace semantics — a PUT whose disabled set omits `MFA` ENABLES it, including the "empty array re-enables everything" idiom). With MFA enabled, `POST /login` with correct credentials answers `200 MfaChallengeResponse {mfaRequired, challengeId, expiresAt}` instead of tokens (the branch runs AFTER `verifyPassword`, so nothing about enumeration or lockout changes; `login.success` is deliberately NOT emitted); a 6-digit code (`generateMfaCode`, `auth/Passwords.kt`) is held in the in-memory challenge store (config `security.mfa.codeTtlSeconds` default 300 `$MFA_CODE_TTL_SECONDS`, `security.mfa.maxAttempts` default 5 `$MFA_MAX_ATTEMPTS`; per-instance like the throttles — a restart just means signing in again) and emailed in the user's stored language (V18, EN fallback); a delivery failure logs only
the exception CLASS NAME (`login.mfa_send_failed`'s `errorType` field and the paired log line —
the reset path's rule, `.claude/docs/observability.md`), never the exception object or its
message, since the message body carries the 6-digit code. `POST /api/v1/login/mfa` `{challengeId, code}` (own per-IP bucket `"mfa"`, hardcoded 10/min in every mode) exchanges it for the ordinary `LoginResponse` — one fresh `userService.read` first, checking the challenge's captured `auth_version` (password or identity/role changes and deletion invalidate the pending challenge with the same uniform 401); session registration checks that epoch again under a row lock; every failure mode (unknown/expired/wrong code/attempt cap) is a **uniform 401**, reasons live only in the `login.mfa_failure` audit event; challenges are single-use. **Bounded admission:** at most 10,000 live challenges exist per instance. Expiry cleanup, capacity checking, and insertion form one atomic admission operation. At capacity, login returns conformant `429`, audits `login.mfa_capacity_rejected`, and queues no email; existing challenges remain valid and expired or consumed entries free capacity. **Mail-less deployments fail closed**: on `MAIL_TRANSPORT=disabled` an MFA-enabled login answers `503` (`login.mfa_unavailable`) — don't enable MFA flags on the k8s default `disabled` transport; the features PUT keeps working, so an admin can always flip a flag back. SPA: the Login card's second step (`PinInput`, `auth.mfa*` keys). Tests: `MfaChallengesTest` (pure store) + `MfaLoginTest` (route matrix); e2e `mfa.spec.ts` drives the emailed code through Mailpit.

**Swagger/OpenAPI gate** (`plugins/Http.kt`): `/openapi` (UI + spec) is served only in development mode, or when `http.exposeOpenApi` (`$HTTP_EXPOSE_OPENAPI`) is explicitly `"true"` — blank follows the mode, `"false"` hides it even in dev. Bearer auth cannot protect a browser-loaded UI (page loads carry no `Authorization` header), hence a gate rather than `authenticate {}`.

**Accounts are admin-managed.** There is no self-signup: administrators create accounts at `/users/new`. The initial password is generated CLIENT-side (`web/src/utils/password.ts`, 96 bits) and shown to the admin exactly once in the reveal modal — the server stores only the bcrypt hash and no response ever carries plaintext; users rotate it via the Change password page (the existing `PUT /users/{id}/password` rules). Deletion is the soft-delete convention plus two guards: no self-delete (403) and the last active administrator can be neither deleted nor demoted (409). Service accounts (V41, 2.15.0) are the one exception: created only alongside an integration client, never able to sign in, and hidden from the management surface — `.claude/docs/authorization.md` "Service accounts (V41)".

**Canonical email identity.** Emails are folded to `trim().lowercase()` (`canonicalEmail` in `users/Validation.kt`) at EVERY entry point — login and `findWithIdByEmail` itself (defense-in-depth) today, and every future create/update/import — so one mailbox is one account and a padded/case-variant login matches (and shares one lockout bucket). The V1 partial unique index stays byte-wise (all writes are canonical).

**Request body ceiling.** `RequestBodyLimit` (installed in `plugins/Http.kt`, `MAX_REQUEST_BODY_BYTES` = 10 MiB) rejects oversized bodies with a 413 problem (mapped in `plugins/ErrorHandling.kt`) before any receive/validation work — a memory-DoS backstop, not a business rule; field-level `maxLength` validation rejects oversized values far earlier on ordinary payloads. Declared in the spec on the body-heavy catalog operations (create, replace, import, sync) and covered by `PayloadValidationTest`.

- **Applies when:** a request body is read through `call.receive` (every JSON route, the public login included) — and the global ceiling must mean the same on a `Content-Encoding` body.
- **Requirement:** the 10 MiB ceiling counts DECODED bytes, through ONE decoding stage. `plugins/Http.kt` installs `Compression` with `maxDecodedContentLength = MAX_REQUEST_BODY_BYTES` (Ktor 3.6's default is `-1`, unbounded: before 2.42.2 a few KiB of gzip inflated to any size on any receive route, `RequestBodyLimit` counting only the wire bytes) and `maxEncodingChainLength = 1` (with `gzip, gzip` the inner stage's output was not bounded by the outer one's cap: a CPU burn on the public login's bcrypt pool). A breach throws `PayloadTooLargeException` and answers the same `413` (`plugins/ErrorHandling.kt` unwraps it where a channel reader or the converter wrapped it); a chain, a truncated stream or non-gzip bytes labelled gzip is the fixed-text `400` ("Request body could not be read" / "Request body is invalid or does not match the expected schema"): never a class name (the converter's "Failed to convert request body to class <FQCN>" is rewritten), never a `500`. Decompression stays ON for the `/api/v1` routes (a legitimate client may gzip a large import). The integration routes (`/integration/*`, MCP and GraphQL included) refuse ANY non-identity `Content-Encoding` with a `400` after authentication (`requireIdentityContentEncoding`, called by `authenticateIntegration`): their readers scan and cap the bytes they buffer, and a gzip body would otherwise be scanned compressed and parsed inflated (up to the ceiling, past the batch/value/depth caps). The integration readers (`receiveBoundedBytes`) do see the DECODED stream when Compression is on, which is why that refusal exists. The refusal runs inside `withAdmission` once the permit is held, so the answer order is 401 → per-key 429 → 403 (`integration.scope_denied` audited) → runner-slot/admission 429 → this 400 → the body readers' own answers.
- **Reference:** `plugins/Http.kt`, `plugins/ErrorHandling.kt`, `integration/Integration.kt`.
- **Enforcement:** `RequestDecompressionTest` (a 20 MiB-inflating gzip and deflate body is a `413` on the public `POST /login` and on an authenticated `POST /files`; a 1 MiB-inflating one still decodes; `gzip, gzip`, a truncated and a non-gzip stream give the fixed `400` on login, entities and files; a gzip MCP and GraphQL body is refused while the uncompressed and `identity` ones are served), `JsonShapeLimitTest` (a gzip bomb on an entity route).
- **Exception:** none.

- **Applies when:** ANY route decodes a JSON request body through `call.receive` (a typed DTO or a `JsonObject`), whatever its path: the Port documents (entities, blueprints, imports, bulk change, the conversion bodies) and equally the catalog, lens, dictionary and layout bodies (10 MiB of `"a",` in a tags list is ~2.6 M strings).
- **Requirement:** the raw bytes pass a structural scan BEFORE ContentNegotiation builds a tree: nesting depth at most `API_MAX_JSON_DEPTH` (128) and at most `API_MAX_JSON_VALUES` (200,000) JSON values (keys excluded), else `400` "Request body is too deeply nested or holds too many values" (fixed text, nothing of the body echoed). The rule is keyed on the BODY, never the path (a path-keyed version was bypassed by `//api/v1/entities` and `/api/v1/%65ntities`, which Ktor's router resolves): an `application/json` or `+json` content type, and a receive type that is not a raw stream. Raw-stream receivers (`receiveChannel`, `receiveStream`) are skipped on purpose, because they cap and count what they buffer themselves with their own answer order: the conformance attestation and re-check 64 KiB cap still answers `413` first (`.claude/docs/conformance.md`), and the integration readers keep `receiveBoundedBytes`. A JSON `charset` other than UTF-8 is refused first (a decision, not an omission: `US-ASCII` and `ISO-8859-1` are refused too; only UTF-8, spelled any way, or no charset) with a fixed-text `400` ("JSON request bodies must be UTF-8"; the problem vocabulary has no `415`; a missing charset is UTF-8), because the byte scan reads ASCII structural bytes that a UTF-16 body can hide inside other characters. Non-JSON content types are not scanned. The limit is AGGREGATE per body: a batch body holds at most 200,000 values and 128 levels in total, so a larger import is split into several requests (a batch of 200 entities with a 1,001-element array each is over it and is refused whole; the heap is the reason the cap is not raised). The 400 names which limit was hit (depth or values) in fixed text. The bounds sit above every legitimate SINGLE document: a maximal 256 KiB entity or blueprint document holds at most 131,072 values, the MCP scan allows 100,000 for a 200-document import, a layout document holds about 4,000, a Port document nests a few levels (aggregation `query` rules are capped at 10 combinators, about 30 levels); a 10 MiB body of `0,` would otherwise build a ~360 MiB tree. The scan (`plugins/JsonShapeLimit.kt`, the scanner in `infra/validation/JsonShapeScan.kt`) is an application-level plugin whose position is load-bearing: `application.yaml` registers it BEFORE `configureSerialization` (ContentNegotiation must receive the replayed bytes; receive transforms run in install order, and that is the load-bearing position; it follows `configureHttp` only because Compression's decoding is its own earlier receive transform, so the scan sees the DECODED bytes). A read failure is rethrown from the channel's close cause, so a decoded-size `413` is never turned into a `400` or a scan of a truncated body. It runs where `call.receive` runs: after authentication and the handler's own guards (401 and 403 keep winning) and at the position of a malformed body's `400` (a PUT to a missing id with an over-deep body answers `400`, as with a syntactically malformed one; the 404-before-validation rule is about the service's own `validate*`, which this is not). Consequences to know: ONE over-deep or over-wide row refuses the WHOLE import/check batch with this `400` (the scan sees the batch body, so it is not an `INVALID` row), and an entity stored before 2.42.2 (or through MCP `import_entities`, whose cap is 512 levels, `MCP_MAX_JSON_DEPTH`) that nests deeper than about 125 levels can no longer be PUT, synced or re-imported through REST.
- **Reference:** `plugins/JsonShapeLimit.kt`, `infra/validation/JsonShapeScan.kt`, `integration/McpBodyScan.kt` (the MCP caps over the same scanner), `.claude/docs/integration-api.md`.
- **Enforcement:** `JsonShapeLimitTest` (every entity, blueprint and conversion route refused deep and wide, plus a catalog, lens and layout body; `//` and `%65` paths; a UTF-16 body refused; 401/403 first; a gzip body scanned decoded; a 200-document, 60,000-value import still accepted), `McpBodyScanTest` (the scanner), `ConformanceAttestationTest` (the attestation `413`-first order through the streaming reader).
- **Exception:** the raw-stream receivers above (their own caps) and non-JSON content types.

- **Applies when:** a decision is keyed on a request path string: a header, a status, a body rule (today the negative-id `400`, the SSO callback's redirect answer, the password-reset and SSO `no-store` interceptors, the Swagger CSP exemption).
- **Requirement:** use `normalizedPath()` (`plugins/RequestPath.kt`), never `request.path()`: Ktor's router resolves `//api/v1/x` and `/api/v1/%78` to the same handler, so a raw comparison skips the decision for them. It drops empty segments, percent-decodes each segment ONCE (its result is decoded text and is never decoded again: a second decode turns `%25` into a lone `%` and throws), keeps an encoded slash INSIDE its segment as `%2F` (the router does not split there), resolves dot segments, and is total (a malformed escape such as `%` or `%zz` stays as written, never an exception). The Swagger exemption from the strict CSP is exactly `/openapi` and `/openapi/documentation.yaml`, and only while Swagger is served: the SPA's catch-all answers every other URL (`/openapi-x`, `/openapi/x`, `/openapi%2Fx`) with the app shell, which needs the strict policy.
- **Reference:** `plugins/RequestPath.kt`, `plugins/SecurityHeaders.kt`, `plugins/ErrorHandling.kt`.
- **Enforcement:** `NormalizedPathTest` (each site with `//`, `%`-encoded and `%2F` paths; a malformed escape signed out is never a `500` and logs no ERROR line, written by hand against the real Netty engine because the ktor client refuses to build a lone `%`).
- **Exception:** none.

- **Applies when:** a JSON number can reach storage or an encoder: an entity property or relation, a bulk-change value, a blueprint definition (`default`, `enum`, the open sub-trees, the typed `minimum`/`maximum`/`exclusive*` bounds), a graph-layout coordinate, a computed (calculation/aggregation) result.
- **Requirement:** a literal such as `1e999`, `-1e999` or the unquoted `NaN`/`Infinity` (ContentNegotiation decodes leniently, so they parse) is refused or absent, never encoded: kotlinx refuses to ENCODE a non-finite double, which before 2.42.2 was a `500` at the document-size encode (and, for a stored aggregation result, on every later read). `JsonPrimitive.isFiniteNumber()` (`blueprints/PropertyValidation.kt`) is the one "is a number" test; `containsNonFiniteNumber()` walks nested values. `validateEntityRequest` refuses one anywhere in `properties`/`relations` (`400`; an import row is `INVALID`, a bulk row `INVALID`), `requireBulkShape` in the bulk `value`, `validateBlueprintRequest` in the open sub-trees and the typed bounds, `validateGraphLayout` in a coordinate (`400`). A computed value that is non-finite (an aggregation `sum`/`average`/`median` overflowing to `Infinity`, a calculation returning an object or array that nests one) is ABSENT, like any other unresolvable computed value.
- **Reference:** `blueprints/PropertyValidation.kt`, `entities/EntityValidation.kt`, `entities/EntityBulk.kt`, `entities/EntityAggregation.kt`, `entities/EntityComputed.kt`, `users/GraphLayout.kt`.
- **Enforcement:** `EntityNonFiniteNumberTest` (entity, import row, bulk value, blueprint definition, both layout routes, an overflowing aggregation read).
- **Exception:** none.

**Request payload validation (convention — API-SEC-003/API-ERR-005).** Mutating routes validate payloads up-front and throw `BadRequestException` (→ `400` + `ProblemDetail`) instead of letting oversized/blank values die in the DB as `500`s. One cross-cutting example: password ≥ `MIN_PASSWORD_LENGTH` (10) chars AND ≤ 71 UTF-8 bytes (`validatePassword` + `MIN_PASSWORD_LENGTH` / `MAX_PASSWORD_BYTES` in `auth/Passwords.kt` — **the bcrypt ceiling**: longer input makes bcrypt throw, and the 500-vs-401 split would be an account-enumeration oracle, so login's `verifyPassword` guards it too). Declare limits as `maxLength` in the OpenAPI spec. The public sign-in codes are bounded at exactly the length the server issues them — `/login/mfa` `challengeId` 32 and `code` 6 (`MAX_MFA_CHALLENGE_ID_LENGTH`, `MAX_MFA_CODE_LENGTH`), `/login/sso/exchange` `code` 43 (`MAX_SSO_HANDOFF_CODE_LENGTH`) — so a longer value is a plain `400` before it reaches its store's lock (`MfaLoginTest`, `SsoLoginTest`; `MfaChallengesTest`/`SsoStoresTest` pin issued length = bound). A validation failure that must name EVERY violated rule (the catalog strict save, the entity save) throws a subclass of `infra/validation/InvalidPayloadException` — the one findings-bearing 400 shape, RFC 7807 plus a `findings` array in a feature-typed problem DTO (`CatalogFileInvalidProblem`, `EntityInvalidProblem`) — so `plugins/ErrorHandling.kt` renders both through one handler and imports no feature package. Keep new validators feature-local and enforce them **after** the authz guard (403 wins over 400). Covered by `PayloadValidationTest`. These findings-bearing semantic rejections answer `400`, never `422` — a deliberate, registered gap (`API-ERR-002` in `api-guidelines/API-GUIDELINES.md`'s known-gaps register).

**YAML comparison resource bounds.** A valid API definition can contain enough short lines
to make an unrestricted LCS matrix exhaust the browser's memory. The SPA gates detailed
diffs by combined characters, combined lines, and full matrix cells before allocating it
(`web/src/utils/yamlDiff.ts`; exact budgets in `web/CLAUDE.md`). Oversized comparisons show
both complete canonical documents as plain React text in two scrollable blocks, without
per-line DOM creation. This is a presentation fallback, not a validation bypass or an
upload limit: parsing/rendering the full document still costs work proportional to its
size, and the normal validation and explicit overwrite confirmation remain in force.

**Outbound URL fetch (SSRF posture).** `infra/fetch/UrlFetch.kt` (relocated from `catalog/` in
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
(blocked outright, a public target included), IPv4-compatible `::a.b.c.d` (the deprecated `::/96`), the SIIT prefix `::ffff:0:0:0/96`, the local-use NAT64 prefix `64:ff9b:1::/48`, and the IPv4 blocks `0.0.0.0/8` and `240.0.0.0/4` are refused, as are unresolvable hosts (`64:ff9b::/96` toward a public IPv4 and every public v4/v6 address stay allowed; `UrlFetchTest`).
Guard rejections retain the uniform **400** `FETCH_URL_INVALID_DETAIL`. Audits remain
`catalog_file.fetch_blocked` / `catalog_file.fetched` for the files route, `entity.fetch_blocked` /
`entity.fetched` for the entities route (since 2.9.0), and `blueprint.fetch_blocked` /
`blueprint.fetched` for the blueprints route (since 2.10.0) — with scheme/host ONLY, never
the full URL or upstream exception text (either may contain query-string credentials). Like
`catalog_files.source_url` and `entities.source_url`, `blueprints.source_url` is served IN FULL
to every authenticated user in this shared workspace (the blueprint registry's own "ADMIN-curated,
readable by everyone" rule) — do not embed secrets in any of the three kinds of source reference.

**Validated destinations, including connection time.** The OkHttp transport resolves the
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

**One deadline, including the body.** The fetch's 10-second budget covers queueing,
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

**Native DNS limitation and bounded containment.** The entire exchange uses a shared daemon
pool capped at four workers and sixteen queued tasks, with rejection mapped to 502.
Cancellation interrupts the task, removes queued work, cancels any attached HTTP call, and
releases the waiting coroutine. A native resolver may ignore interruption and occupy one of
those four workers until the OS returns; this can exhaust fetch availability, but cannot
create an unbounded population of stranded resolver workers. Cancelled resolution must never
initiate a later HTTP request. Address pinning closes the previous resolve-check/connect
rebinding gap and removes the JDK transport's second DNS lookup; it does not claim Java can
forcibly terminate native DNS. Do not replace the pinned resolver with `Dns.SYSTEM`, share
connection pools between fetches, or move body/connection work onto an unbounded executor.

**Compatibility.** Hosts requiring a system HTTP or SOCKS proxy now fail safely because
this path requires direct outbound HTTPS. Normal TLS trust and hostname checks remain in force. Stored
`source_url` is still served IN FULL to all authenticated users in this shared workspace, so
do not embed secrets in source references. Safe 502 details retain the upstream HTTP status
for diagnosis, only after the public-host check. Internal target-resolution, timeout,
executor, and client-customization seams support local fixtures and a test-only trusted CA;
production uses the full default guard chain and ten-second budget.

**Operator-configured outbound HTTP.** `infra/fetch/OperatorHttp.kt` is the second, deliberately narrow outbound client: the SSO issuer's discovery, JWKS and token endpoints are deployment configuration (like the SMTP host), may sit on a private network, and so cannot go through `UrlFetch`'s public-address guard.

- **Applies when:** the server calls an endpoint named by operator configuration or by the configured issuer's own discovery document (today only `auth/sso/`), never one a user or request supplied.
- **Requirement:** such calls use `OperatorHttp` only. It has no address rule, so it is never handed a URL taken from a request, and `UrlFetch`'s address rule is never widened to admit private hosts. Scheme: `https` only, plus `http` when constructed with `allowHttp = true` (the caller passes it in development mode only); userinfo or a blank host is refused. Hardening mirrors `UrlFetch`: no redirects (a 3xx is returned as a status, `Location` ignored), `Proxy.NO_PROXY` and a direct socket, no cookie jar, no retries, a fresh zero-idle connection pool per call, `Accept-Encoding: identity`, the 1,048,576-byte cap on `Content-Length` and while streaming, one 10-second deadline over the whole exchange, caller cancellation propagating unchanged. Its own daemon pool (`operator-http`, 2 workers, 8 queued, `AbortPolicy`) keeps a stalled IdP from starving user fetches and the reverse. Any HTTP status is a normal `OperatorResponse` (the token endpoint answers a failed exchange as a JSON 400); every other failure is one `OperatorHttpException(kind, scheme, host)` (`INVALID_URL`, `TIMEOUT`, `UNAVAILABLE`, `TOO_LARGE`, `BUSY`) whose message never carries a path, query, form field, credential or body. `postForm`'s `client_secret_basic` header is `Basic base64(urlencode(id):urlencode(secret))` (RFC 6749 section 2.3.1). The class logs nothing and emits no audit event; the SSO caller audits, with scheme and host only.
- **Reference:** `infra/fetch/OperatorHttp.kt`; the user-URL counterpart above ("Outbound URL fetch (SSRF posture)").
- **Enforcement:** `OperatorHttpTest` (redirect not followed, cap by `Content-Length` and chunked, deadline, scheme/userinfo refusal, pool saturation, urlencoded Basic header, no secret in failures or logs); the construction-site pin in `SsoConfigTest` asserts `OperatorHttp` is constructed only under `auth/sso/`.
- **Exception:** none.

**Stored evidence URLs (2.40.0).**

- **Applies when:** a feature stores a URL a person or a runner typed (today an attestation's and a runner result's `evidenceUrl`, the latter reported by a `report` key since 2.41.0, and, since 2.42.0, a waiver's `url`, pushed by a `rules` key; a rule's `url` is Hammurabi's) and shows it to others.
- **Requirement:** the URL is validated (`requireWebUrl`: absolute `https`, ASCII, no credentials, at most 2000 characters), STORED and served IN FULL to every signed-in Toadie user and to
  Hammurabi (the `latest` of a record row), so it must never embed a secret — no pre-signed link, no token, no query-string credential; the OpenAPI description of `evidenceUrl` says so and the
  Attest form must say so beside the field. It is RENDERED (an anchor's `href`, only for an http(s) value) and NEVER fetched by the server, so it is neither an SSRF vector nor a new
  outbound client; any future feature that would fetch it goes through `infra/fetch/UrlFetch.kt` under "Outbound URL fetch (SSRF posture)" above. It is never audited (`conformance.attested` carries
  a boolean only; `conformance.results_reported` carries counts only). A runner result's `message` follows the same rule (plain text, shown to every signed-in user and to Hammurabi, never audited) and a result's run id is never audited or logged. A waiver's `url`, `reason` and `approvedBy` (2.42.0, `rules` key) follow it too: validated (`requireWebUrl`, http(s), 2000 characters, no userinfo; the texts one line without control or bidirectional characters), stored and served as plain text, to be rendered (the SPA's waiver note, a later slice of 2.42.0) as plain text and an http(s)-only anchor, never fetched, never audited (`conformance.waivers_replaced` carries counts only). **Unlike `evidenceUrl`, a waiver `url` is NOT ASCII-only**: non-ASCII characters (an invisible one such as a zero-width space included) can pass in its path or query, so it must never be trusted to read as it looks; only bidirectional controls and line separators are refused, and an internationalised HOST is refused (it parses as no host).
- **Requirement, continued (2.45.0):** a pushed rule's own text (`name`, `url`, every `instructions` block, overrides included) is shown to every signed-in user, so it refuses bidirectional controls and line separators exactly like an attestation's note (`hasBidiControl`; `sanitizeRulePush`); a rule stored earlier keeps its text until re-pushed. `name` and `url` are plain text; `instructions` is the one MARKDOWN-RENDERED field (hardened: raw HTML shown literally, an allow-list of elements, links isolated and labelled with their real host, depth and label bounds, `utils/ruleInstructionsTree.ts`), and a Markdown parser DECODES character references (`&#x202E;`, `&#8238;`, `&rlm;`) into the very controls the server refused in the raw text, so the renderer strips the same 14 code points from every text, alt, title and url it keeps after parsing (`RuleInstructions.test.tsx`).
- **Reference:** `.claude/docs/conformance.md` "The attestation write" and "Reporting results"; the outbound rule above and "Operator-configured outbound HTTP".
- **Enforcement:** `ConformanceAttestationValidationTest` (the URL matrix), `ConformanceReportValidationTest` (the same matrix per result row), `ConformanceWaiverValidationTest` (the waiver `url`'s odd parses, the non-ASCII path, the bidirectional refusal), `ConformanceRuleValidationTest` (every code point in a rule's name, url and instructions); the "never embed secrets" part is manual review.
- **Exception:** none.

**A `report` key's authority over statuses (2.41.0, narrowed in 2.45.0).** Since 2.45.0 a `report` key is BOUND to 1-50 check ids at creation (V58 `check_ids`; an admin edits the list with `PUT /api/v1/integration-clients/{id}/check-ids`), and `GET …/due` and `POST …/results` refuse a check id outside it with `403` + `integration.check_denied` (clientId, clientName, route and the DENIED COUNT, never the ids): a leaked key can lie only about the checks it was minted for. What stays accepted, decided by the user: (1) a key created before 2.45.0 has `check_ids NULL` and stays UNRESTRICTED (it may still name any check id) until an admin binds it — the Integration clients page flags it "Unrestricted"; (2) a `checkedAt` up to 5 minutes ahead of the server clock ranks above honest results of the same moment; (3) the check-id gate leaves a residual existence oracle — a bound key that is refused learns only that an id is not in ITS list, so the gate reveals nothing about other keys' bindings or about which check ids are in use; but a bound key that names ITS OWN check id still learns, per row, whether a rule key exists and whether an entity is in that rule's scope: `UNKNOWN_RULE` / `RULE_NOT_ACTIVE` / `UNKNOWN_ENTITY` / `NOT_IN_SCOPE` are judged BEFORE `MODE_MISMATCH` (the one status that depends on the key's own checks), and a row naming its entity by `{id}` is judged the same way, all bounded by the row budgets; a refused row of an identity or repository form still echoes the entity it resolved to (an `{id}` row echoes it only when `ACCEPTED` or `DUPLICATE`). This is accepted and tracked in `BACKLOG.md` as "Answer a bound `report` key's out-of-reach rows uniformly"; (4) a revoked key's stored rows keep deciding statuses until fresher results arrive or the freshness window passes — UNLESS an admin DISCOUNTS the key's results (V59 `results_discounted_at`, `PUT …/results-discount`, reversible, valid on a revoked key too): then every status, the due-work read and the records views ignore the key's rows at READ time (the rows are never updated or deleted, so counting them again restores them; `.claude/docs/conformance.md` "Discounted results"), and the discount re-stamps the re-check requests the key's PASS/FAIL had cleared, in the same locked transaction, so the person's request is pending again. The mitigation stays operational as well: ONE key per runner, so a result is attributable, and prompt revocation (with the discount, when its results are suspect) of a leaked or retired key.

**CORS is off by default** (`plugins/Http.kt`): the plugin is installed only when `http.corsHosts` (`$CORS_ALLOWED_HOSTS`, comma-separated hosts) is non-empty. Production is single-origin (Ktor serves the SPA) and dev goes through the Vite proxy, so no cross-origin caller exists by default — no `anyHost()`. **Reverse proxy**: set `HTTP_BEHIND_PROXY=true` (config `http.behindProxy`) when TLS terminates at an ingress/proxy — it installs `XForwardedHeaders` so rate-limit buckets key on the real client IP and the HTTPS redirect sees the real scheme and host; the proxy must set (and overwrite client-supplied) `X-Forwarded-For`/`X-Forwarded-Proto`/`X-Forwarded-Host` — `k8s/templates/app-ingress.yaml` is the reference contract. Off by default because honoring those headers from direct clients lets them spoof both. Two hardenings ported from Lettuce (v1.22.0): the trusted header list is NARROWED to those canonical three (Ktor's default also honours `X-Forwarded-Server`/`-Protocol`/`-SSL`/`Front-End-Https`, which a proxy that sets only the canonical ones passes through from the client untouched — `ProductionHttpTest` pins that `X-Forwarded-Server` cannot name the redirect target), and `X-Forwarded-For` is read from the END of the list (`HTTP_PROXY_HOPS`, default 1, = trusted proxies that APPEND — `ForwardedHeadersTest` pins the bucket keying). Since 2.18.2 (ported from Flow) that selection is Toadie's own, not the plugin's: Ktor's `XForwardedHeaders` reads `headers.get("X-Forwarded-For")`, the FIRST header LINE only, so a proxy that APPENDS a separate line (HAProxy `option forwardedfor`) would leave the client-supplied first line as the rate-limit key. A `Setup`-phase interceptor (`resolveForwardedForOrigin`, `plugins/Http.kt`) folds every line via `getAll` in hop order, applies the same trust-from-the-end rule and writes `mutableOriginConnectionPoint`; the plugin's `forHeaders` is cleared so it never overwrites that result. `portHeaders` is cleared too: a client `X-Forwarded-Port: x` made Ktor's handler throw a `NumberFormatException` from CallSetup (a 500 before any route) and nothing reads it. `RawForwardedForLinesTest` pins the wire shape with raw socket bytes against the real engine (ktor-client folds repeated headers into one line, so it cannot reproduce it); `ForwardedHeadersTest` pins the junk port header. The security headers are appended in the `Setup` pipeline phase so the production 301 carries them too (appending after `HttpsRedirect` commits the response throws on Netty). The Kubernetes probes send `X-Forwarded-Proto: https` for the same reason — without it production mode redirects the plain-HTTP probe and the pod crash-loops (see `k8s/app-deployment.yaml`).

CSRF install is gated behind `security.csrf.enabled` (default **`false`** in `application.yaml`, env-overridable via `SECURITY_CSRF_ENABLED`); the configured `originMatchesHost()` + `allowOrigin("http://localhost:8081")` + `checkHeader("X-CSRF-Token")` combo is unsatisfiable from both the Ktor test client and the dev SPA on `:5174`, and CSRF protection is anyway moot for this app's bearer-JWT auth model — browsers do not auto-attach `Authorization` headers, so cross-site forms cannot forge an authenticated request. Re-enable only if you move to cookie-based session auth and fix the allow-list accordingly.

**Default admin.** Migration `V3__seed_admin.sql` inserts a single bootstrap administrator on first boot: `admin@toadie.local` / `changeme` (role `ADMIN`), idempotent via `ON CONFLICT DO NOTHING`. The migration is kept **unchanged** (dev + e2e depend on it; checksums must not change) — production neutralizes it at startup via the bootstrap above. There are no demo seed users (Lettuce's V9 demo org was not ported). **Kubernetes secrets** live in the `toadie-secrets` Secret in the `toadie` namespace (`k8s/templates/secret.yaml` is a placeholder template kept OUT of the applied directory — create the real one out-of-band with the `kubectl create secret generic` command in its header; the app deployment consumes it via `secretKeyRef`).

**Outbound email** (`infra/mail/`, ported from Lettuce): `configureMail` (registered at the top of the infrastructure group, before Flyway) publishes `MailerKey` holding a `Mailer` or null. `mail.transport` (`$MAIL_TRANSPORT`) selects `log` (dev default — the full message, **including reset links and MFA codes**, goes to the `ch.nokillswit.mail` logger; **production mode refuses to start on it**), `smtp` (Jakarta/Angus Mail over `mail.smtp.*` / `$SMTP_HOST` etc.; a blank host refuses startup in any mode), or `disabled` (the Docker image default via `ENV MAIL_TRANSPORT=disabled` — email features answer 503 through `respondMailUnavailable`). The compose demo wires `smtp` → the bundled Mailpit (`http://localhost:8026` — 8025 is Lettuce's); k8s ships `disabled` with `SMTP_USER`/`SMTP_PASSWORD` read (optional) from `toadie-secrets`. Consumers: self-service password reset and email MFA. `LocalizedText` lives beside the transports; feature-owned `PasswordResetEmail` and `MfaEmail` compose recipient-language content. Tests: `MailTransportTest` (the transport matrix + both refusals + LogMailer delivery via the `ch.nokillswit.mail` LogCapture); production-mode boot tests must override `mail.transport` with `"disabled"`, since the dev-default `log` transport is refused in production.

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

**Bounded executor and per-expression deadline (v1.29.0).** `EntityService` owns ONE shared,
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

**The read-only `calculationVerdict` seam (2.5.0).** The Port-world Errors report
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
honour the deadline), no functions. Resource bounds are structural and per request: the caps are listed in `.claude/docs/entity-query-language.md` (the reference), and a cooperative deadline (`entityQuery.deadlineMillis`,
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
4 permits (`tryAcquire` after validation and before the workspace read — a
`429` problem when none is free, a refused query costing none), because each holds the decoded
workspace on the 256 MiB heap for the length of its evaluation; the decode itself and the
parse/validate step run OUTSIDE the read transactions (the schema is read in one short
transaction, the workspace rows in a second, both closed before any QUERY CPU work — the shown
rows' own decode and effective-team resolution stay inside the second, as in the query-less
graph), so nothing query-driven holds a pooled connection or the entity lock. Caller cancellation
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

**The 16 KiB request line.** `ktor.deployment.maxInitialLineLength: 16384` (`application.yaml`;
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
read set (`entities/EntityWorkspaceRead.kt`'s `loadReadSet`, `.claude/docs/persistence.md`
"Entity read memory budget and the consolidated read set"):

- **Heap layout.** `-Xmx256m` leaves roughly 170 MiB of old-generation headroom once the JVM's
  own baseline (class metadata, thread stacks, the JIT, GC bookkeeping) is subtracted — measured
  at ~21 MiB idle. The 64 MiB ledger is well inside that remaining headroom, leaving slack for
  request-handling overhead outside the ledger's own accounting (HTTP buffers, JSON encoding of
  the RESPONSE, computed-property evaluation's own working set). The 512 MiB container stays at
  ~270 MiB RSS under light load (a near-empty workspace, not the 10k/10k probe below).
  **Probe numbers (the one canonical home; the Gradle, compose
  and k8s comments link here):** the 2026-10-24 probe (10k files/10k entities, 10 concurrent
  whole-workspace reads, master 62db09a, measured BEFORE the catalog reads joined the ledger)
  read VmRSS 518624 kB (506 MiB) / VmHWM 532780 kB (520 MiB) from the app process against the
  512 MiB container limit — at the limit, not comfortably under it — and the heap OOMed because
  the catalog reads were unbudgeted. `infra/concurrency/ReadLedger.kt` bounds the heap side.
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
- **Prepaid admission, then draw-down (2.19.0).** (1) An up-front, all-or-nothing RESERVATION:
  `loadReadSet` reads `id` + `octet_length(document)` + `octet_length(team)` per row of the
  combined row set off PostgreSQL BEFORE a single document crosses the wire and calls
  `ReadLedger.Reservation.reserve(shownRaw x ENTITY_SHOWN_ROW_RATIO + targetOnlyRaw x
  ENTITY_TARGET_ADMISSION_RATIO)` — one CAS adds the whole estimate or refuses it, so nothing is
  held while a read is being refused. The ratios are measured on the Port sample (raw 1 +
  relations/team 1.52 + properties 4.51 = 7.03, rounded up to 8 for a SHOWN row, which is decoded
  in full and therefore prepaid; a target-only row is admitted at raw x 1 because most targets are
  never decoded, and the ones that are decode at up to raw 1 + relations/team 1.52 = 2.52,
  `ENTITY_TARGET_ROW_RATIO` = 3, charged as overflow — `EntityReadBudget.kt`, pinned by
  `EntityReadBudgetTest`). (2) A per-row, per-tier DECODE charge — `estimatedHeapBytes`
  of the relations/team (`WorkspaceRow.skeleton()`) or additionally the properties
  (`WorkspaceRow.full()`), once each, memoized — that DRAWS DOWN the prepaid pool: the shared
  total does not move. Only the excess beyond the pool is reserved on top (and can still be
  refused). N concurrent whole-workspace reads therefore admit exactly floor(capacity /
  estimate) and the rest answer `429` at once, instead of every read discovering the overflow row
  by row and all of them failing. Everything releases at once via
  `ReadLedger.Reservation.close()`.
- **Refusal semantics.** `ReadBudgetExceeded.ownRequest` distinguishes "this read's own combined
  estimate is too large to ever fit" (`true` — a `400`, or `EntityQueryInvalidException`
  `WORKSPACE_TOO_LARGE` for `graph`) from "other in-flight reads currently hold the room" (`false`
  — a `429`, the same shape as the entity-query evaluation permit's contention response). `list`/
  `read` throw a plain `BadRequestException`/`TooManyRequestsException` (`throwReadBudgetHttp`);
  `graph` throws the query-shaped `EntityQueryInvalidException`/`TooManyRequestsException` pair —
  WITH or WITHOUT a `query` present, since the plain graph is itself an unpaged, workspace-scale
  read. There is deliberately NO server-side wait queue: the admission read runs inside the read
  transaction, so a queue would hold pooled connections (the repo already chose `tryAcquire` for
  the entity-query permits); waiting belongs on the client, which retries a `429`
  (`web/CLAUDE.md`). Each refusal logs one operational INFO line (`.claude/docs/observability.md`
  "Not audit events"); nothing is audited.
- **Writers are exempt.** `create`/`update` pass `reservation = null` through `loadReadSet` —
  already serialized one-at-a-time by the V28 two-table lock (`.claude/docs/persistence.md`), so
  admission control adds nothing there; only the six READ paths listed above (2.5.0 adds
  `errors`, the Port-world Errors report — `.claude/docs/port-data-model.md` "Computed-property
  health") open a `readLedger.open()` reservation.
- **Documented residuals.** (1) A single `WorkspaceRow.full()` decode is charged transiently but
  its memoized field lives for the reservation's whole lifetime (the request), so a graph read's
  peak includes EVERY shown row's `properties` even though only one is "in scope" at any instant
  — which is exactly what the shown-row ratio prepays. (2) A workspace whose rows are unusually
  DENSE JSON (deeply nested, many short keys — `estimatedHeapBytes`'s per-scalar/per-entry
  overhead dominates) decodes past its prepaid estimate; the OVERFLOW is still charged at the
  estimated heap cost (and refused when it no longer fits), never silently admitted. With the
  calibrated ratios the overflow is ~zero for sample-shaped data; it is the one place a read can
  still fail after admission. (3) A `team` filter (REST and integration alike)
  runs its Inherited-ownership prologue (`inheritedTeamMatches` → `rowLookupFor` → `loadReadSet`)
  before the main read set on the SAME reservation, so such a read is a bounded two-step: the
  prologue `reserve`s its lookup targets and charges the skeletons it decodes, then the main read
  `reserve`s its own set — a deliberate double reservation that favors refusing sooner. The
  prologue's scan of the Inherited blueprints' own rows decodes each row transiently and retains
  only `(id, effective team)` pairs. (4) A target-only row whose `properties` are later decoded
  (an aggregation or mirror reaching into it) is charged beyond its admission as overflow.
  (5) The reservation closes when the service call returns; the RESPONSE is serialized by Ktor
  AFTER that, from the returned DTO, so a slow client keeps the response tree (the catalog
  `export` and graph payloads are the largest) alive on the heap beyond what the ledger counts —
  the response-encoding slack the "Heap layout" bullet leaves headroom for, not bounded by the
  ledger. The catalog `export`, whose response is the whole workspace, is therefore admitted at
  `CATALOG_EXPORT_FOOTPRINT_RATIO` (×6) rather than ×3: the 2026-10-25 capacity probe showed three
  ×3-admitted exports of a 10k-file workspace exhausting the heap (one `500`).

Rule of thumb: change `READ_BUDGET_BYTES` together with `-Xmx` (`server/build.gradle.kts`)
— raising one without the other either starves ordinary requests of heap or lets the ledger admit
more than the heap can actually hold.

**Whole-workspace content reads are admitted through the one read ledger** (2.19.0).
- **Applies when:** adding or changing any read that materializes every active content row of `catalog_files` or `entities` (or a filtered subset) in application memory — the catalog `graph`/`errors`/`export` and the entity `graph`/`errors` paths today, the conformance scope reads (`entities/EntityScopeRead.kt`'s `withScopeWorkspace`, 2.39.0), the Errors report's check evaluation (`entities/EntityErrorChecks.kt`, 2.46.0), the conformance FACTS an entity query reads for `$rules`/`$violations` (`conformance/ConformanceQueryFacts.kt`, 2.42.0), plus the entity bulk change's read of its (at most 200) target documents and the conformance rule document read (`ConformanceService.readRuleBody`, 2.45.0). The entity `list`/`read` paths reserve their lookup-target rows through the same ledger.
- **Requirement:** the read opens a `ReadLedger` reservation (`infra/concurrency/ReadLedger.kt`) and reserves its whole conservative estimate in ONE all-or-nothing step, inside its read transaction and before any document crosses the wire; a refusal is `throwReadBudgetHttp` — `400` when the read is too large on its own, `429` when other reads hold the room — and audits nothing (one operational INFO line). The catalog estimate is `SUM(octet_length(content))` x `CATALOG_READ_FOOTPRINT_RATIO` (`catalog/CatalogFileService.kt`'s `readWorkspace`); the entity estimate is the per-row ratios above. One ledger for the whole process: the composition root (`infra/db/Database.kt`) passes the SAME `ReadLedger` to both services. The conversion export (`conversion/ConversionExportService.kt`) opens ONE reservation and holds it across everything that keeps its decoded snapshot alive — the entity read (`entities/EntityExportRead.kt`: the Entity graph's `shownScope` + `loadReadSet`, shown rows of mapped blueprints prepaid at the graph ratio, other context rows at the target ratio), the catalog read when merging (`CatalogFileService.readActiveSources`, narrowed to the identities the export will emit, at the export footprint ratio), the conversion and the response encoding — so the two reads' costs ADD on that reservation (a ledger that fits the larger read but not their sum refuses the merge), and it is released only when the answer is built; it has no ledger of its own. The conversion import (`conversion/ConversionImportService.kt`) reads only identities outside the ledger (`CatalogFileService.readIdentities`, `EntityService.importSnapshot`) and admits its merge read (`entities/EntityMergeRead.kt`, at most 200 rows at the shown-row ratio from their known stored sizes) on its OWN single reservation, held until the response body is encoded.
  The Errors report's CHECK evaluation (`entities/EntityErrorChecks.kt`, 2.46.0) is a second reader inside one request: when an ADMIN has marked a check it takes ONE `entity-query` permit and ONE reservation through `withScopeWorkspace` for the whole phase (at most 10 checks, 5 s) and RELEASES both before the report's own `readErrorReport` reservation opens, so a single request never holds the two together; with no check marked nothing is read and no permit is taken. Its refusals (no permit, contention, the phase budget) are `CHECK_NOT_EVALUATED` rows on the check, never a `429` for the report, and a workspace too large on its own is `WORKSPACE_TOO_LARGE` on each check.
  The conformance scope read (`withScopeWorkspace`, the scope preview of `/integration/conformance/v1` and the reconciler's cycle, `conformance/ConformanceReconciler.kt`) takes ONE `entity-query` permit and ONE reservation and holds BOTH across the repeatable-read snapshot (`loadReadSet` over every active entity) AND the evaluation outside the transaction, releasing them together when the block ends; the reservation is released only after the answer's counts are built (they hold plain values, never rows). The reconciler's cycle is the one reader that holds them across SEVERAL evaluations and the short membership writes between them: every ACTIVE rule shares ONE permit and ONE reservation per cycle (never one per rule), the writes run in their own short `lockingTransaction`s and keep nothing of the decoded rows, and the whole thing is released when the cycle ends. Its refusals are not HTTP: no free permit, or contention while the workspace loads, skips the cycle with no state change; an own-request miss, or a ledger refusal mid-cycle, marks the rule `SCOPE_EVALUATION_FAILED` and never empties its scope. It is the one reader whose own-request miss is NOT `throwReadBudgetHttp`'s `400`: the preview's `200` carries a `WORKSPACE_TOO_LARGE` diagnostic (contract 6.3, `entities/EntityGraphRead.kt`'s `workspaceTooLargeDiagnostic`), while contention (no free permit, or other reads holding the ledger) is the usual `429`.
  The conformance facts of an entity query (`conformance/ConformanceQueryFacts.kt`, 2.42.0) are the one content-adjacent read that is not a workspace read: they load the current conformance RECORDS (identity columns and enforcement scalars, never a document, a URL or a note) of every ACTIVE rule, and only when the query reads `$rules` or `$violations` (`Query.conformanceReads()`, a pure AST walk). They run inside the graph's or the conversion export's own read transaction, after its permit, and book every record on THAT read's reservation BEFORE keeping it (`reserve`, 128 bytes a record for `$rules`, 512 for `$violations`, the re-keyed `(blueprint, identifier)` copy folded into that figure), so they add to that reservation and are released with it (they join the read's PREPAID pool, which the later decode charges draw down: if those charges overrun the entity estimate the pool under-holds by up to the facts' size, a known looseness covered by the ledger's headroom, not corrected); more than 100 000 current records is refused before any is kept (`WORKSPACE_TOO_LARGE`, its own message), and every statement text is constant. The scope reads never load them.
  The entity bulk change (`entities/EntityBulkService.kt`, 2.38.0) holds the ledger in TWO short steps, never across its whole run: ONE reservation covers `readStoredEntities` (the targets' STORED documents, reserved at their known byte sizes x the shown-row ratio BEFORE any is read) and the pure planning, and is RELEASED as soon as the plan exists (the decoded stored documents are garbage after it, so a long apply must not starve other whole-workspace reads); the dry-run ends there. The real run then books a SECOND, smaller all-or-nothing reservation for only the planned `Write` rows' after-documents (`documentByteSize` x the same shown-row ratio), which stay alive for the sequential write loop, BEFORE the first write — a refusal there is the usual `400`/`429` with nothing stored — and releases it when the response is built. Only the read/reservation calls are wrapped in the `ReadBudgetExceeded` mapping, never the write loop. Its `importSnapshot()` identity read stays outside, like the conversion import's. The "no longer declared" discovery of the same change (`EntityService.bulkStaleFields`, 2.46.0) is a third, single-step reader: ONE reservation around `readStoredEntities`, released once only the names and counts are left.
  The conformance rule document read (`GET /api/v1/conformance/rules/{key}` and `GET /integration/conformance/v1/rules/{key}`, 2.45.0) reads ONE stored document of up to 4 MiB (the push cap) and answers any authenticated user or `rules` key, so it is admitted like the reads above: `ConformanceService.readRuleBody` first reads the row's `octet_length(document)` as a scalar (no row is a `404` that reserved nothing), reserves `RULE_READ_RATIO` (8, the entity read's shown-row ratio) times it in ONE step, reads the row, charges any growth since the size read, builds the response and ENCODES it (Ktor's `DefaultJson`, the bytes `respond` would send) INSIDE the reservation, and releases it when the text is returned; both routes answer that text as JSON (`TextContent`, the conversion export's idiom). A refusal is `throwReadBudgetHttp`: the `429` of contention, or the `400` when the one document is larger than the whole budget (not reachable at the 4 MiB cap against the 64 MiB ledger). On the machine route the order is `401`, per-key `429`, `403` scope, admission `429`, then the ledger's own `429`/`404`/`408`. The SPA's Attest dialog no longer disables the query's retry (the shared `shouldRetryQuery` retries a `429`) and keeps the rule five minutes (`staleTime`), so reopening it on every row is not a read per click. This closes the former "one honest exception" of `.claude/docs/conformance.md` "The people reads".
- **Reference:** the bullets above; `.claude/docs/persistence.md` "Catalog whole-workspace reads (2.19.0)".
- **Enforcement:** `CatalogFileReadBudgetTest`, `ReadLedgerTest`, and the entity suites (`EntityReadBudgetTest`, `EntityQueryRouteTest`, `EntityErrorsTest`, `EntityErrorsQueryChecksTest` for the check evaluation's permit/ledger rows, `OntologyIntegrationFilterBudgetTest`), `ConformanceServiceTest` for the conformance scope preview (the diagnostic on an own-request miss, the `429` on contention, permits and reservation released) and `ConformanceReconcilerTest` for the reconciler's cycle (one permit and one reservation for three rules, the skip on no permit, the failure health on a tiny ledger), and `ConversionRoutesTest` for the conversion export (400 own-request, 429 contention, and the two reads ADDING on one reservation) and `ConversionImportRoutesTest` for the conversion import (its merge read, the conversion and the response encoding share one reservation), and `EntityBulkChangeTest` for the entity bulk change (400 own-request, 429 contention on the check AND the real run, released once the response is built, and only the written rows' documents held while writing), `ConformanceRoutesTest` for the conformance rule document read (`429` on both surfaces while the ledger is full, a missing key a `404` that reserved nothing, released once the text is built), and `ConformanceQueryFactsTest` for the conformance facts of a query (the 128/512-byte charge exact, released after, refused one byte short, the cap's `400`, nothing read for a query reading neither meta).
- **Exception:** writers under a lock (`create`/`update` pass no reservation), the bounded page itself of a paged list (its page is capped by `pageSize`; only its lookup targets are reserved), identity-only reads (the telemetry storage collector's `count(*)` and catalog size reads, and the conversion export's `CatalogFileService.readStoredRevisions` id + revision lookup, select no content column, so they reserve nothing), the conversion import's `CatalogFileService.readIdentities` (a bounded SQL-side scalar projection: per row the three identity columns plus `jsonb_extract_path_text` of the admin-authored selector fields only — `SELECTOR_SPEC_FIELDS`, the single-word `spec.type`/`spec.lifecycle`, so each projected value is a hard-validated word of at most 63 characters and the `content` column itself is never selected; the result grows linearly with the active file count at a few hundred bytes per row, which is why it reserves nothing), registries capped at <= 200 rows, the conformance repository projection (`EntityService.stringPropertyValues`, 2.41.0: ONE string property of every active entity of the blueprints that declare it, SQL-side `left(jsonb_extract_path_text(document, 'properties', <id>), 501)` through `jsonTextAt` (JSON strings only, through `jsonTypeAt`, and never over a document `jsonb` would refuse), so the property id is a guarded simple identifier and each projected value is at most 501 characters; the `document` column itself is never selected and nothing is retained, the result growing linearly with the entity count which the workspace limit caps — `ConformanceRepositoryTest`), and the conformance rule mirror (`conformance_rules`: never read as a workspace, and bounded on write — `conformance.maxRules` rows, 1000 by default, and 64 MiB of stored documents in total, both checked under the table lock on every push; a push past either is a `400` naming the cap, `ConformanceServiceTest`) and the waiver mirror (`conformance_waivers`, 2.42.0: at most 1000 waivers a push within a 4 MiB body and 64 MiB of waiver text across all rules, checked under the same lock; a status read selects each record's waiver row id and last day only and loads its texts for the page's rows, never a whole set; `ConformanceWaiversTest`).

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
  open section), is registered in `auth/AuthRoutes.kt`'s single `install(RateLimit)` (Ktor installs the plugin once) and answers the
  generic `429` problem. It runs before the ADMIN guard, so a non-ADMIN's refused requests spend their own bucket too. The address
  fallback of the key is unreachable behind `authenticate` and only keeps a mis-mounted bucket from throwing.
- **Reference:** `auth/AuthRoutes.kt` (`TELEMETRY_RATE_LIMIT`), `telemetry/TelemetryRoutes.kt`, `authorization.md` (the route bullet).
- **Enforcement:** `TelemetryRoutesTest` (both routes share one bucket of 30; the bucket is per user, not per address; a USER's 403s
  spend their own), `RateLimitResponseTest` (the exhausted bucket answers a problem+json `429`).
- **Exception:** none.

### SSO login (OIDC)

OpenID Connect sign-in behind `SSO_ENABLED` (default `false`; 2.32.0 shipped the server half, `auth/sso/`, and the SPA half). Generic OIDC with Okta as the configured label: authorization code flow, PKCE S256, a confidential client (`client_secret_basic`), the code exchanged server-side. It adds a way in; an SSO session is an ordinary Toadie session (the same HS256 pair and `auth_sessions` family, so refresh, logout, revocation and the blocklist apply unchanged). Roles stay Toadie's (`authorization.md`).

- **Applies when:** touching `auth/sso/`, the `sso:` block of `application.yaml`, `GET /api/v1/login/options`, or any of `/api/v1/login/sso/{start,callback,exchange}`.
- **Flag and boot checks:** with `sso.enabled=false` nothing is read, the three flow routes are not registered (`404`) and `GET /login/options` (registered always, in `SsoRoutes.kt`) answers `{"sso":null}`. With it on, the app REFUSES TO START (`SsoConfigException`, like the JWT-secret check) without an issuer, a client id, a client secret and a redirect URI (`SSO_REDIRECT_URI`, or `MAIL_APP_URL` + `/api/v1/login/sso/callback` through `resetAppUrl` — never the Host header); the redirect URI's path must EQUAL that callback path (no proxy sub-path, no trailing slash: the attempt cookie is `Path=/` and the callback's `Location` is root-relative, the `resetAppUrl` no-sub-path rule); `sso.issuer` is at most 512 characters (the `users.sso_issuer` column); `sso.enabled` is read like every boolean flag (case-insensitive `true`) and the client secret is trimmed like the issuer and client id; with `SSO_ALLOWED_EMAIL_DOMAINS` blank a boot-time WARN says any identity the provider authenticates may create an account (rely on the provider's app assignment); in production the issuer and redirect URI must be `https` (development also allows `http`); `sso.scopes` must include `openid`; the client secret is never logged or in any `toString`. Env: `SSO_ENABLED`, `SSO_LABEL` (default `Okta`), `SSO_ISSUER`, `SSO_CLIENT_ID`, `SSO_CLIENT_SECRET`, `SSO_REDIRECT_URI`, `SSO_POST_LOGOUT_REDIRECT_URI` (blank = the redirect URI's origin + `/login`; validated like the redirect URI — https in production, no userinfo/query/fragment — but with no path rule; read only by the sign-out below), `SSO_SCOPES` (default `openid email profile`), `SSO_ALLOWED_EMAIL_DOMAINS` (comma list, blank = any; applied to linking AND creation).
- **Outbound:** discovery, JWKS and the token endpoint go through `OperatorHttp` only ("Operator-configured outbound HTTP"), `allowHttp` in development only, via one lazily built client (the `SsoHttpKey` attribute is the test seam). Discovery (`<issuer>/.well-known/openid-configuration`) is fetched lazily and cached an hour; the fetch runs OUTSIDE any lock (`StaleServingCache`: single flight, fetch-then-swap) and a failure is never cached as good — when a refresh after the hour fails, the last good document keeps being served for up to 24 more hours with attempts spaced at least 60 s apart, and with no usable copy the failure surfaces as `idp_unavailable`; its `issuer` must equal the configured one EXACTLY and, outside development, `authorization_endpoint`, `token_endpoint` and `jwks_uri` must be `https`.
- **Start** (`GET /login/sso/start`, a browser navigation): mints `state`, `nonce`, a PKCE verifier and a random `bind` and stores them in ONE cookie `toadie_sso` — `base64url(json).base64url(HMAC-SHA256)`, the key derived from the JWT secret with the label `toadie-sso-state`, verified in constant time, `HttpOnly`, `SameSite=Lax` (the callback is a cross-site top-level navigation, which Strict would not carry), `Max-Age=600`, `Path=/` and no `Domain` — in production named `__Host-toadie_sso` and `Secure` (the prefix makes a browser refuse a cookie tossed from a sibling subdomain), in development named `toadie_sso` and not `Secure` (plain http cannot carry a `__Host-` cookie). The cookie therefore rides every same-site request for its ten minutes, which is harmless: it is opaque to the SPA and read only by the callback and exchange routes. Setting and clearing use identical attributes. NO server-side attempt store exists (nothing to exhaust pre-authentication, no new instance-local state); a second start in the same browser replaces the cookie (the last attempt wins). It answers `302` to the authorization endpoint with `response_type=code`, `response_mode=query`, `client_id`, `redirect_uri`, `scope`, `state`, `nonce`, `code_challenge` and `code_challenge_method=S256`.
- **Reading the attempt cookie** (2.43.0): the callback and the exchange read `toadie_sso` with `CookieEncoding.RAW` (`readAttemptCookie()` in `auth/sso/SsoRoutes.kt`). The sealed value is base64url, so there is nothing to decode, and Ktor's default URI decoding would throw `URLDecodeException` on a client-sent `%` outside the flow's failure handling (a `500` with the raw cookie in an ERROR line). A malformed cookie is now an ordinary bad cookie: a `302` to `sso_error` on the callback, the uniform `401` on the exchange. Any other lazily decoded input that throws `URLDecodeException` is a fixed-text `400` (`MALFORMED_ESCAPE`, `plugins/ErrorHandling.kt`); a malformed query string already gets Ktor's own fixed `400`. Pinned by `MalformedEscapeTest` (in-process for the cookie, raw socket for the query, since no Ktor client can send a lone `%`). Found by Hammurabi's audit of its port of this flow.
- **Callback** (`GET /login/sso/callback`): EVERY outcome is a `302` — success to the relative `/login/sso#code=<hand-off>`, any failure (an IdP `error`, a bad cookie, an unreachable issuer, a validation or account refusal, an unexpected exception, AND a `429` from the bucket via the StatusPages handler) to `/login#sso_error=<cancelled|expired|failed|not_allowed>`; the fragment keeps the code out of server logs and `Referer` and the coarse error out of a query. The precise reason goes only to the `login.sso_failure` audit event. The cookie is verified (signature, expiry) and `state` compared constant-time BEFORE anything else, including an IdP `error` (a forged cross-site `?error=access_denied&state=x` is a `state_invalid`, never `cancelled`); a state mismatch or replay leaves the browser's cookie ALONE (such a request did not prove it owns the attempt, so it cannot kill a victim's in-flight sign-in). `state` is SINGLE-USE: after the compare, the attempt's state goes into a bounded in-memory seen-set (`SsoSeenStates`, 10,000 entries, each expiring with its cookie, the oldest evicted first — eviction never refuses a login) and a second callback with the same cookie is `state_invalid` BEFORE any token-endpoint request, which caps the pre-authentication token-endpoint amplification one reusable cookie would allow; the code is exchanged with the verifier at the token endpoint (a non-200 or a body without an `id_token` is `token_exchange_failed`); the ID token is validated; the account is resolved; a failure that owns the attempt clears the cookie, a success KEEPS it for the exchange.
- **ID token** (`IdTokenVerifier`): the header is decoded first and must be `alg=RS256` with a `kid` (an HS256 or `none` token is never verified); the JWK is picked by `kid`, must be `kty=RSA`, not `use=enc`, with a modulus of at least 2048 bits, built with the JDK `KeyFactory` and verified by java-jwt's `Algorithm.RSA256`; the JWKS is cached an hour and an unknown `kid` triggers at most ONE refetch per minute (a token stream cannot become a JWKS stream; a stale cache refetches on any kid); like discovery it is fetched outside any lock and the last good key set is served for up to 24 more hours when a refresh fails. Checks: `iss` equals the configured issuer exactly, `aud` contains the client id, `azp` equals it when present, `exp`/`iat`/`nbf` with 60 s of leeway (`iat` and `exp` required), `nonce` equals the cookie's (constant-time), `sub` present (at most 255 characters), `email` present and well-formed, `email_verified` the JSON boolean `true` (a string, a missing claim or `false` is `email_unverified`), and the email domain admitted.
- **Hand-off and exchange:** the callback stores `{userId, authVersion, SHA-256(cookie.bind), outcome, ID token (when within the retention cap, see Sign-out)}` in `SsoHandoffs` — in-memory, per-instance (a restart means signing in again), 60 s TTL, single-use (one atomic remove), a hard cap of 10,000 entries (each up to 8 KiB with its ID token, about 80 MiB in the worst case — see the accepted risks), reached only AFTER the IdP authenticated a user — under a 256-bit code. `POST /login/sso/exchange {code}` first opens the request's attempt cookie (no valid cookie is the uniform `401` and leaves the hand-off intact), then consumes the hand-off (from there on any attempt with that code burns it) and requires `SHA-256(cookie.bind)` to equal the stored hash (constant-time): a code planted into another browser — login CSRF through the fragment — is useless without that browser's cookie. It clears the cookie, re-reads the user, requires it still active with the SAME `authVersion` (the `/login/mfa` verify shape), and answers the ordinary `LoginResponse` (`hasPassword` reflects the account); every failure is the uniform `401` and a `handoff_invalid` audit event. SSO logins skip email MFA: the identity provider's sign-on policy owns the second factor.
- **Account resolution** (`SsoAccounts` + `UserService.resolveSsoIdentity`, one transaction for the read-and-link): (1) `(issuer, subject)` matches a row — DELETED rows included, the V48 index is full — an active row is that user (`existing`), a deleted one is refused (`account_deleted`, its `login.sso_failure` event carrying the row's `userId`: deleting a user whose identity was LINKED revokes SSO access, and the identity cannot recreate it until an ADMIN releases the deleted row ("Unlinking (ADMIN)" below) — a deleted password-only account never had a link, so its email can be recreated through SSO as a fresh account); a stored pair that EQUALS the incoming one on the email-matched row (a concurrent first sign-in in two browsers) is that account (`existing`), not a conflict; (2) else an ACTIVE human account with the same canonical email is locked and linked (`linked`), UNLESS it is an ADMIN or has MFA enabled (`link_refused` — an IdP-asserted email never silently takes over an admin account or replaces a configured second factor; such users keep password login) or is already linked to another subject (`subject_conflict`); (3) else a USER account is created (`created`): NULL password, the default language, the default feature rows (the `UserService.create` path), the `name` claim through `sanitizeSingleLine` cut to 50 characters (the email local part as fallback), the reserved `@toadie.invalid` domain refused. A concurrent first sign-in that hits a unique index (23505) re-runs the whole resolution ONCE. A stored email is never overwritten from a claim. Every refusal ends as `not_allowed`.
- **Unlinking (ADMIN)** (`DELETE /api/v1/users/{id}/sso`, `UserService.unlinkSso`): (1) it NULLs `(sso_issuer, sso_subject)` together (the V48 `ck_users_sso_identity_pair` holds, the full unique index is untouched — a data update, no migration) and bumps `auth_version` in the SAME transaction under the row's `FOR UPDATE`, so every session of the target dies and the in-flight-callback race closes: the callback's account lookup locks the row too and returns the `authVersion` it read in ITS OWN transaction, the hand-off is issued from that value (no second read), and the exchange requires it — so a callback past its lookup before the unlink fails as `handoff_invalid`, and one after it no longer matches the identity (it links again by the ordinary rule; only a sign-in already past the callback cannot exchange, one still at the provider simply re-links); (2) there is NO remembered state: the next SSO sign-in links again through the ordinary email rule (`ssoLinkVerdict` LINK — never an ADMIN, never an MFA-enabled account, never one linked elsewhere), and a deleted row's released identity signs in under that same ordinary rule (it links to an active same-email account if one exists, otherwise a new account is created); (3) no password prerequisite for an ordinary account: unlinking a passwordless USER is allowed (the SPA warns) and leaves nobody able to sign in to it until the person signs in through the provider again or an ADMIN sets a password — but a passwordless ADMIN or MFA-enabled account (which never re-links by email) is refused with `409` `urn:toadie:password-not-set` until a password is set, so an unlink never locks out an ADMIN or MFA-enabled account or leaves no sign-in-capable admin (the remaining case: a passwordless ordinary account is reachable again only through an SSO sign-in that matches its email, or a password set by an administrator — unreachable meanwhile if its IdP email changed after linking or SSO is disabled); (4) the guard and status matrix (403 non-admin/self, 404s, the 409) lives in `authorization.md` (the `/users/{id}/sso` rule) — not restated here; the route exists with `SSO_ENABLED=false` too; (5) it reaches a SOFT-DELETED row (the one exception, `authorization.md`) — the `login.sso_failure reason=account_deleted` event names the `userId` to pass; (6) audited `user.sso_unlinked` with the stored issuer's HOST and `deleted`. To detach an identity for good, enable MFA on the account (or unassign the person in the identity provider) BEFORE unlinking: an IdP-asserted email re-links any non-ADMIN, non-MFA account (the accepted risk below), and an MFA-enabled passwordless account needs a password first (the `409`).
- **Sign-out** (RP-initiated logout, V49): the callback carries the raw ID token through the hand-off (in memory, at most 60 s) into `auth_sessions.id_token` at the exchange; a token over `MAX_RETAINED_ID_TOKEN_CHARS` (8192) is not retained at all (that login signs out locally only), a refresh keeps the row and so the token, and the token never reaches a log, an audit event, a response or any route but its own logout. `POST /logout` revokes FIRST (`AuthSessionService.revoke` selects the caller's own row `FOR UPDATE` and deletes it in one transaction, returning the token — overlapping logouts hand it to exactly one), the blocklist follows as before, and only then, when the row held a token, asks the provider seam (`auth/ProviderSignOut.kt`, published by `SsoRoutes.kt` only with `sso.enabled=true`, so `auth/` never imports `auth.sso`) for the end-session location, under `NonCancellable` (a client that hung up during the PROVIDER step cannot skip the `logout` audit; a cancellation during the body read or the blocklist write after revocation still can) and a 3 s deadline (`SIGN_OUT_DEADLINE`; a hung provider must not hold the logout for `OperatorHttp`'s own 10 s). A usable optional discovery member `end_session_endpoint` (same scheme rule as the other endpoints; absent, or failing the rule, it is null plus ONE WARN naming the field only — once per discovery fetch, so hourly per instance — and never fails a login) yields `200 {"endSessionUrl": "<end_session_endpoint>?id_token_hint=<token>&post_logout_redirect_uri=<sso.postLogoutRedirectUri>"}` with `Cache-Control: no-store` (the URL embeds the token); no `state` is sent. Everything else is the unchanged `204`: no token held, no usable endpoint (`unsupported`), or discovery unreadable or too slow at that moment (`unavailable`: the discovery cache serves a stale copy up to 24 h past its TTL — a refused refresh AND a hung one that misses the 3 s deadline both still redirect with the cached `end_session_endpoint` (the deadline case logs ONE different WARN ending `(deadline)`); past the staleness bound a failed read, or a hung one that hits the 3 s deadline, is `unavailable` and logout still succeeds locally, logging ONE WARN naming only the cause's class name and, for an `OperatorHttp` failure, its kind, or the bare `(deadline)` — never the URL or the token). A refresh that a deadline cancelled counts as an attempt for the 60 s retry spacing (`StaleServingCache`), so a hung issuer is asked once a minute, not once per logout; other cancellations still do not count. The `logout` audit event gains `sso` = `redirected`/`unsupported`/`unavailable` (`observability.md`). The post-logout redirect URI must be registered at the provider as a sign-out redirect URI; a mismatch is the provider's refusal page, never a Toadie error, and the local session is already gone.
- **Rate limit:** the per-IP `sso` bucket (30/min in production, 1000/min in development), registered inside the single `install(RateLimit)` in `AuthRoutes.kt`, fronts the three flow routes; `GET /login/options` stays outside it on purpose (a constant answer, and people signing in behind one NAT must never lose the SSO button to a `429`). All four answer `Cache-Control: no-store`.
- **Reference:** `auth/sso/` (`SsoConfig`, `SsoDiscovery`, `IdTokenVerifier`, `SsoStateCookie`, `SsoHandoffs`, `SsoAccounts`, `SsoFlow`, `SsoRoutes`), `auth/ProviderSignOut.kt`, `auth/AuthSessionService.kt` (`revoke`), `users/UserService.kt` (`resolveSsoIdentity`, `unlinkSso`), `plugins/ErrorHandling.kt` (the callback's 429 redirect), `V48__sso_identity.sql`, `V49__auth_sessions_id_token.sql`; audit names in `observability.md`.
- **Enforcement:** `SsoUnlinkTest` (the unlink status matrix incl. the `409`, session and refresh-token revocation, re-link, the in-flight race and the lookup's row lock, the deleted-row release, the flag-off route), `SsoLoginTest` (the three outcomes, every refusal, every token defect, cookie/state/hand-off integrity, the rotation seam, the throttled callback, the 23505 re-run), `IdTokenVerifierTest` (JWKS cache rules, discovery rules), `SsoStoresTest` (cookie, hand-off cap, seen-set, naming, the same-identity verdict), `StaleServingCacheTest` (single flight, bounded staleness), `SsoSignOutTest` (provider sign-out: the redirect, every `204` shape, revocation before the discovery read, no token or URL in any audit event), `SsoConfigTest` (every boot refusal, the flag-off 404s and `{"sso":null}`, and the construction-site grep pin), `AnonymousAccessTest` (the four public operations), `AuditCatalogTest`.
- **Accepted risks** (decided, not oversights):
  - Discovered endpoints (`authorization_endpoint`, `token_endpoint`, `jwks_uri`, and the optional `end_session_endpoint` — the browser is sent there carrying the ID token) are trusted on ANY https host, as standard OIDC discovery does: the issuer is operator configuration, fetched over TLS and compared byte for byte, and the document that names the endpoints is authenticated by that TLS connection.
  - An Okta org admin can assert any verified email, so can sign in as (and link to) any non-ADMIN, non-MFA account in the admitted domains; the identity provider's administrators are inside the trust boundary.
  - An account promoted to ADMIN after it was created or linked through SSO stays reachable by its Okta identity; the `link_refused` rule guards the link, not later promotion.
  - Email MFA enabled AFTER an account was linked is not applied on the SSO path (the identity provider's sign-on policy owns the second factor).
  - A key removed from the JWKS stays accepted while the JWKS cannot be refreshed, for at most its TTL plus the 24 h staleness bound (about 25 h); a fresh JWKS drops it at once.
  - If every ADMIN account is passwordless (created through SSO, then promoted) and the identity provider is unavailable, nobody can sign in as admin, and only another admin could set a password. Operators must keep at least one ADMIN with a password: ADMIN accounts are never linked by email, so a password-holding admin stays one unless it is deleted or demoted. No code guards this (decided: documented, not enforced).
  - The raw ID token rests in `auth_sessions.id_token` for the life of its session (decided, V49). It cannot be replayed at Toadie (an ID token is accepted only at the PKCE-bound, single-use, cookie-bound callback) or at Okta's APIs. It IS replayable for at most the ID token's lifetime (Okta: 1 h) at any OTHER consumer that accepts this client id as its audience, so the Okta app must not be shared with another system. It carries the ID-token claims (subject, email, name) in clear, and it is the database's one plaintext bearer-shaped column (a dump holds it, see `k8s/BACKUP-RESTORE.md`). Its use is as `id_token_hint` at the provider's end-session endpoint, and that end-session URL (with the hint) passes through the browser and the identity provider's logs, as any GET-based RP-initiated logout does. The row, and the token with it, is deleted at logout and by the login-time expiry prune; an `auth_version` bump (an unlink, a password change) makes the session unusable but leaves the row until its expiry and the next prune. The column is selected nowhere but the revoking logout, and the token is never logged, audited or returned except in that logout's end-session URL.
  - The hand-off store's worst case grows with the retained token: 10,000 entries x 8 KiB (`MAX_RETAINED_ID_TOKEN_CHARS`) is about 80 MiB, reachable only through IdP-authenticated callbacks (real Okta ID tokens are 1-2 KiB).
  - An ID token whose `aud` is an array without `azp` is accepted when the array contains the client id (OIDC Core asks for `azp` only for multiple audiences, and Okta issues a single audience).
- **Exception:** none.

**Report-key handling in the runner kit (2.41.0).**

- **Applies when:** changing `tools/conformance-report/` (the script or the action), or documenting how a CI pipeline uses a `report`-scope key.
- **Requirement:** the kit never lets the key leave the process by any route but TLS to Toadie: it is read only from `TOADIE_CONFORMANCE_KEY`, checked without being printed, and given to `curl` on stdin as a config line (so it is in no argument, and `unset` in curl's environment); the script never traces (`set +x` first), disables core dumps, never follows a redirect, refuses plain `http` except for `localhost`/`127.0.0.1` (where no proxy is used, so a proxy never sees a bearer), and caps the response. A key with a quote, backslash, whitespace, control or non-ASCII character is refused before any request. The README's guidance is binding for adopters: report only from `push` to the default branch or `schedule` (never `pull_request_target`, never fork PRs), in a job of its own that holds the key and reads the verdict from `needs.<job>.outputs` (the job that runs repository code never gets the key), with the key in an environment (GitHub) or Protected and Masked variable (GitLab) restricted to the default branch, one key per runner.
- **Reference:** `tools/conformance-report/README.md` ("Keeping the key safe"); `conformance.md` "Runner kit" and "Reporting results" (the accepted risk of a `report` key's authority).
- **Enforcement:** the "conformance runner kit" suite in `web/src/test/infrastructure.test.js` (static pins plus the behavioural tests: the key absent from every output, from `curl`'s argv and environment and present only on its stdin; refusals never reach `curl`).
- **Exception:** none.

### Not yet ported from Lettuce

Each of these is a fully worked-out Lettuce subsystem (implementation + tests + docs); port it rather than redesigning, and restore its section of Lettuce's security doc alongside:

- **Field encryption at rest** (`infra/crypto/FieldCipher.kt`, `DATA_ENCRYPTION_KEY` + fail-closed burned-key check, the `EncryptedAtRest` rotation-backfill registry, never filter/sort encrypted columns in SQL).

### Port GraphQL integration (2.7.0)

The separate machine API is disabled by default and uses dedicated revocable keys. Its
limits apply in addition to existing entity read/computation budgets; it never loads private
saved queries. Exact credential, admission, parser, execution, and response rules and their
regression boundaries live in [integration-api.md](integration-api.md).

Since 2.42.0, while `CONFORMANCE_ENABLED`, a `read` or `write` MCP key also reads ADR conformance through three tools (`list_rules` since 2.43.0, `rules_for_entity`, `rule_summary`; the scope rule lives in [integration-api.md](integration-api.md) "MCP endpoint"). Everything they return is already visible to every signed-in user through the people routes; the new fact is that it is FREE TEXT from other parties (Hammurabi's rule names, runners' messages and reporter names, attesters' notes, waiver reasons and approvers, and URLs) handed to an agent, so an agent must treat it as data, never as instructions (each tool's description says so). The tools run the REST read paths unchanged, take no ledger reservation (they select scalar columns only, never a document: the entity lookup is `findStoredIdentity`, not `findByIdentity`) and add no outbound HTTP (a waiver or evidence `url` is returned, never fetched).
