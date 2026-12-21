### Authorization model

Layered RBAC. Implemented in the `server/src/main/kotlin/authz/` package.

#### Reset-link capability (V26)

the request and confirmation endpoints are public, with no JWT
guard. A valid, live, single-use reset grant authorizes only its bound active account's password
replacement; it cannot authorize login, user reads, role changes, or MFA changes. Confirmation
checks the grant before password validation, then rechecks expiry and the credential epoch under
a user-row lock while consuming it and replacing the password atomically. Invalid, stale,
expired, replayed, and deleted-account grants all yield the same 401. Requests/GETs do not
change credentials. Confirmation invalidates all prior sessions and pending MFA challenges;
normal sign-in (including enabled MFA) remains necessary. See `security.md` for origin, storage,
throttling, and delivery policy. This does not change the authenticated ADMIN password-reset PUT.

- **Global roles are an additive set**: every user is implicitly a regular user (USER is the baseline — never
  transmitted), and additional roles — currently only `ADMIN` (`UserRole` in `users/User.kt`; a future role is just a
  new enum value) — only ever ADD privileges. The API carries them as a `roles` array (`[]` = regular user); `isAdmin()`
  (`authz/Guards.kt`) = `ADMIN ∈ roles`. Storage is a single `users.role` column with a CHECK (V1) — the **wire shape is
  already the set** (`roles` claim + `LoginResponse.roles`), so moving to a Lettuce-style `user_roles` join table when a
  second additional role arrives never breaks issued tokens or clients. **ADMIN is the management role**: it owns the
  whole user-management surface (the `/users` CRUD below) and may reset any user's password (`requireSelfOrAdmin`'s
  admin branch); future management surfaces (teams…) attach to it, and — the Lettuce rule worth keeping — ADMIN gets **no
  special access to other users' content** (the catalog workspace already applies it); there an admin is an ordinary
  user.
- **Login** issues an access/refresh pair with `email`, `userId`, `roles`, `typ`, individual `jti`s, and one shared
  `sid`. `auth/AuthSessionService.kt` registers the family against the credential epoch read during password
  verification; registration rejects a stale account snapshot. The bearer verifier requires a live family and the same
  active user's `auth_version` on EVERY request, in addition to signature/issuer/audience/expiry/type/blocklist checks.
  Legacy tokens without a registered `sid` require a new login. `LoginResponse` is unchanged; session ids and epochs are
  internal, not new DTO fields.
- **Session auto-extension (family-scoped sliding).** `/api/v1/refresh` verifies the presented token and renews its
  EXISTING family under a user-row lock, checking the family's credential epoch against the current active user. New
  pairs keep the same `sid`; superseded tokens remain valid only while that family is live. `POST /logout` deletes the
  principal's family, so EVERY access/refresh generation from that login is revoked immediately on every instance. Its
  optional legacy refresh-token body cannot revoke another family/user. Logout is the principal's own family only, and
  the ID token it may hand back (V49, `security.md` "SSO login (OIDC)" Sign-out) is read from that very row inside the
  revoking transaction — never another session's, never an admin's view of someone else's. Password, email, and role
  changes invalidate ALL of the target's families by incrementing `users.auth_version` in the write transaction;
  deletion fails the active-user check. There is no second-precision `iat` loophole or cached acceptance window.
  Already-authorized requests may finish. The SPA silently refreshes once on a 401, then clears its session on a
  definitive rejection; self password changes proactively clear tokens/query cache and return to `/login` with a
  localized sign-in-again message.
- **Guards** in `authz/Guards.kt` are plain `suspend`-friendly function calls used at the top of each route handler —
  there is no Ktor plugin or DSL. Each route reads `call.caller()` (which parses the JWT claims into a
  `CallerPrincipal{userId, email, roles}` — missing/unknown claims throw `UnauthorizedException`) and then invokes the
  relevant guard: `requireAdmin(caller)` and `requireSelfOrAdmin(caller, targetUserId)` today; new guards join this file
  so the whole policy stays in one place.

#### Resource rules

  - `/api/v1/files` (all five operations, plus `GET …/errors`, `POST …/check`, `GET …/graph`, `GET …/export`,
    `POST …/import`, `POST …/import/check`, the SSRF-guarded `POST …/fetch` — see "Outbound URL fetch" in
    `.claude/docs/security.md` — and the sync pair `GET`/`POST …/{id}/sync`) → **any authenticated user** — the catalog
    is a shared workspace: every user may create, edit, and delete every file (creator recorded as `created_by` for
    display and audit), and ADMIN gets **no special content access** here (the standing Lettuce rule, applied from the
    first content feature). The only guard is the bare `call.caller()`; existence disclosure is a plain 404 (nothing to
    hide behind a 403). The list, graph, and errors GETs declare ONE shared filter set —
    name/namespace/kind/tag/type/lifecycle/owner/label+labelValue (`catalog/CatalogFileFilter.kt`: the SQL predicate for
    the list, the SAME matching semantics in memory for the graph and the Errors report; `kind` and `labelValue` are the
    repeated any-of/IN params — labelValue requires `label` — and owner matches by REFERENCE RESOLUTION: every stored
    spelling that resolves to the picked entity). **What each view does with a match differs, deliberately**: the GRAPH
    filters select which entities are SHOWN — its STORED nodes are exactly the list's rows for the same query, an edge
    is drawn only when BOTH ends are shown, and a stored target the filter hid contributes neither node nor edge (never
    a MISSING one — hidden is not absent, which is why the builder still resolves against the unfiltered workspace); a
    MISSING entity is judged on every slot its reference identity carries (kind/namespace/name, `allowsVirtualTarget`)
    while the content filters never hide it, and a referenced kind Toadie doesn't store has no kind pill and is never
    drawn. That rule is the SERVER's; the canvas may then FOLD what it received (v1.18.0) — a client-side rewrite in
    which a collapsed node hides its containment descendants and stands in for their relations — which changes nothing
    about what is sent. The ERRORS filters instead narrow which files are REPORTED, with references still resolving
    against the whole workspace, so narrowing a report never manufactures a MISSING finding. Every WRITE additionally
    resolves its namespace against the `namespaces` dictionary (`CatalogRegistryReader.resolveNamespace`, HARD — no
    grandfathering, never waivable): blank/omitted → the ADMIN-flagged DEFAULT entry (none flagged → `400`), a concrete
    value must be an active entry → else `400`; and computes its SOFT findings (`CatalogFileService.softFindings` — the
    registry checks via the pure `registryFindings` in Errors.kt over a `CatalogRegistryReader.loadSnapshot()` taken in
    the write's transaction, plus reference resolution via `checkDocument`): every `metadata.labels` key must be a
    registered active label allowed for the file's kind with the value from its closed list, every
    `metadata.annotations` KEY registered and kind-allowed (values stay free), every `metadata.tags` entry in an active
    category whose kinds include the file's kind, a non-blank `spec.type` in the kind's active type dictionary (a kind
    with no dictionary allows none), a non-blank `spec.lifecycle` an active GLOBAL lifecycles entry, and every entity
    reference resolving to a stored active entity of a kind the field allows AND never the entity itself
    (`SELF_REFERENCE` — checked against the payload's own identity, so it holds uniformly for
    create/update/rename/import). A rename (an identity change to kind/namespace/name) excludes the row's OWN pre-rename
    identity from the active-identity set used for reference resolution, so a sibling document's reference to the old
    identity correctly becomes a `MISSING` soft finding (still waivable via `allowInvalid=true`) rather than silently
    continuing to resolve. **Strict by default**: any soft finding → ONE aggregated `400` whose body carries the
    `findings` array (`CatalogFileInvalidProblem` — RFC 7807 plus the `/check` report's `DocumentCheckFinding` items,
    v1.31.0; the entity save's `EntityInvalidProblem` twin, both thrown as `infra/validation/InvalidPayloadException`
    subclasses and rendered by one `ErrorHandling.kt` handler) (no grandfathering). **`allowInvalid=true`** (query param
    on create/replace) WAIVES the soft findings and stores anyway — the editor's Save-anyway modal sends it after a
    confirmed strict rejection, the audit event carries `waivedFindings`, and the Errors report tracks the stored
    findings (deleting a referenced entity stays ALLOWED — referrers go dangling and block their next STRICT save;
    import resolves against the workspace PLUS the whole batch, order-independent). Import ALWAYS waives: soft-flawed
    documents store as `CREATED_WITH_FINDINGS` rows (message = the findings), and only structural validation and
    namespace resolution still skip a document as `INVALID`. The three check endpoints and export are pure
    reads/computations — no audit events; `POST …/check` returns the same soft findings a strict save would reject
    (references + registry checks), so findings mean "a strict save would be refused", and `POST …/import/check` is the
    import's DRY-RUN: the identical per-row classification (structural validation, namespace resolution, identity
    conflicts against the workspace AND within the batch, soft findings) with nothing stored — `fileId` stays null and
    the statuses read as predictions (a snapshot: a concurrent write may change the real outcome). Import creates files
    with the ordinary machinery, so each stored document emits the ordinary `catalog_file.created` audit (plus an
    `import` marker, and `withFindings` on waived rows); rejected documents become result rows (report & skip), never
    errors. `GET …/errors` additionally runs three REPORT-ONLY checks over stored rows — `STRUCTURE_INVALID` (the
    structural validation no longer accepts the row; the finding carries the validator's message) and
    `NAMESPACE_NOT_ALLOWED` (the stored namespace left the dictionary), verdicts on rules that stay HARD on every write,
    plus `SOURCE_MISSING` (the row carries no source reference — the opposite kind of report-only: the reference is
    OPTIONAL on writes, never a save blocker) — none of which ever join the soft findings or `POST …/check`. **Source
    references & repo sync**: the create/PUT body is `CatalogFileWriteRequest` — the pure document plus an optional
    `sourceUrl` (static guards only via `sanitizedSourceUrl`: absolute https, no userinfo, ≤2048 — the public-host check
    stays a fetch-time concern; PUT is full-replace, so omitted/blank CLEARS it, any change resets the sync state, and a
    reference-only change never bumps `updatedAt`). `GET …/{id}/sync` returns the sync state incl. the `synced_content`
    baseline document (plain 404 — the workspace idiom); `POST …/{id}/sync` overwrites the document with the
    client-fetched-and-parsed repo copy (YAML stays a client concern; the modal fetches via `POST …/fetch`), stamps
    `updated_at = last_synced_at` + the baseline, ALWAYS waives soft findings (the import posture — audited
    `catalog_file.synced` with `withFindings`), keeps structure/namespace HARD, 400s a source-less row, and 409s an
    identity collision; confirmation is a client concern (the sync modal) and DB→repo sync deliberately does not exist.
    `ImportRequest.sourceUrl` (the fetch-from-URL flow) gives every stored row the reference AND the synced stamp — an
    import from a repo URL IS a sync. **Change history**: `GET …/{id}/events` (v1.15.0) serves the file's immutable
    trail — **any authenticated user**, the same rule as the document itself (whoever may read a file may read its
    history), with a plain 404 for a missing or soft-deleted file. Paged like every list (`-timestamp,-id` by default;
    sortable on `timestamp`/`id` only). Events are minted inside each catalog mutation transaction with the required
    acting user — one per create (the import loop included, marked `origin=import`), one per PUT that actually changed
    something, one per sync (always, even when the repo copy matched), one per delete — so there is no
    create/update/delete operation and nothing to authorize on the write side; the deletion event is minted into a
    history the API can no longer reach.
  - `/api/v1/users` (list/create) and `PUT`/`DELETE /api/v1/users/{id}` → **ADMIN only** — the whole management surface
    is admin-gated (the list included; regular users keep only the self password change). `GET /users/{id}` → target
    user or ADMIN, **guard-before-read** (an unauthorized caller 403s uniformly whether or not the id exists). Two
    protections with a deliberate 403/409 split: **self-delete is a `ForbiddenException` (403)** — a permissions-shaped
    rule about WHO acts — while **deleting or demoting the LAST active administrator is a `ConflictException` (409)** —
    a state-shaped rule about what the system can afford to lose. **`DELETE /api/v1/users/{id}/sso`** (ADMIN, route
    registered whether or not SSO is enabled) releases the row's SSO identity under its row lock and advances
    `auth_version` in the same transaction (every session of the target ends, and a sign-in already past the callback
    cannot exchange): `requireAdmin` then the **self check** (a `ForbiddenException` 403, before any read — the
    self-delete idiom: releasing your own identity mid-session is a lockout footgun), then a uniform 404
    `User not found` for an unknown id, a service account, or a DELETED row without a link (so the exception below only
    ever reveals or affects LINKED deleted rows), a 404 `No single sign-on identity is linked to this user` for an
    unlinked ACTIVE row, and a `409` `PasswordNotSetException` (`urn:toadie:password-not-set`) for an ACTIVE account
    with no password that is an ADMIN or has MFA enabled — `ssoLinkVerdict` never re-links those by email, so the unlink
    would lock them out (decided in the same locked transaction, after the 403s and 404s). It is **the one documented
    exception on `/users/{id}`: it also reaches a SOFT-DELETED human row** (`UserService.unlinkSso` reads with
    `id = ? AND service_account = false`, deliberately not the `human()`-scoped `lockedUser`), because a deleted row's
    retained link is exactly what refuses that identity at sign-in (`account_deleted`) and releasing it is the only way
    to re-admit the identity (which then signs in under the ordinary rule: it links to an active same-email account if
    one exists, otherwise a new account is created). Initial passwords are client-generated (the SPA) and stored only as
    bcrypt hashes; no response carries plaintext. Service accounts (V41, see below) are invisible to this whole surface
    — never listed or counted, uniform 404 on every `{id}` operation — and the `toadie.invalid` email domain is reserved
    for them (`400` on a human create/update).
  - `/api/v1/dictionaries/{dictionary}` (three slugs: `namespaces`, `lifecycles`, and `hierarchies`) → `GET` **any
    authenticated user** (the read-only lists back the SPA's Namespaces/Lifecycles pages and the catalog form's
    namespace/lifecycle Selects); `PUT` **ADMIN only**, with `requireAdmin` BEFORE slug resolution (a non-admin probe
    gets a uniform 403 whether or not the slug exists — the guard-before-read idiom). The PUT is a whole-document
    replace (payload order = stored order, omitted entries soft-deleted). The default flag branches per dictionary
    (`Dictionary.usesDefault`): a non-empty `namespaces` document must flag EXACTLY one entry `isDefault` — what blank
    catalog-file namespaces resolve to — while `lifecycles` and `hierarchies` (V33 — the identifiers of the parallel
    entity hierarchies a blueprint's `hierarchyRelations` names, v1.32.0) have no default and reject any flagged item
    with `400`. **`hierarchies` alone has a referrer rule**: a save that would remove or rename a value an active
    blueprint's `hierarchyRelations` still names is `409` naming those blueprints (a state-shaped refusal, the
    blueprint-target posture — never `authz.denied`), checked under the `blueprints` table lock
    (`.claude/docs/persistence.md` V27/V34); a rename is therefore three saves — add the new value, re-point the
    blueprints, remove the old one. Audits `dictionary.updated` with the added/renamed/removed counts plus the flagged
    default value (null for lifecycles and hierarchies); a refused save emits nothing.
  - `/api/v1/labels` → `GET` **any authenticated user** (the registry backs the SPA's Labels page and the catalog
    editor's label pickers, unpaged); `POST` + `PUT`/`DELETE /api/v1/labels/{id}` **ADMIN only**, with `requireAdmin`
    BEFORE the id lookup (guard-before-read: a non-admin probe gets a uniform 403 whether or not the id exists).
    Per-entity CRUD (not the dictionary's whole-document replace — a label is key + closed value list + applicable
    kinds); a case-insensitive key clash with an active label is `409`; deleting/renaming a label makes files carrying
    the old key strict-invalid on their next save (deliberate). Mutations audit
    `label.created`/`label.updated`/`label.deleted`.
  - `/api/v1/annotation-keys` → `GET` **any authenticated user** (the registry backs the SPA's Annotations page and the
    catalog editor's annotation key Select, unpaged); `POST` + `PUT`/`DELETE /api/v1/annotation-keys/{id}` **ADMIN
    only**, with `requireAdmin` BEFORE the id lookup (guard-before-read). The labels shape minus the value dimension (a
    row = key + applicable kinds; annotation VALUES stay free strings); a case-insensitive key clash with an active row
    is `409`, and the server-written `backstage.io/*` keys cannot be registered (`400`); deleting/renaming a key makes
    files carrying it strict-invalid on their next save (deliberate). Mutations audit
    `annotation_key.created`/`annotation_key.updated`/`annotation_key.deleted`.
  - `/api/v1/tag-categories` → `GET` **any authenticated user** (the registry backs the SPA's Tags page and the catalog
    editor's grouped tags picker, unpaged); `POST` + `PUT`/`DELETE /api/v1/tag-categories/{id}` **ADMIN only**, with
    `requireAdmin` BEFORE the id lookup (guard-before-read). Per-entity CRUD like labels (a category = internal name +
    tag list + applicable kinds); a case-insensitive name clash with an active category is `409`, and so is a tag
    already belonging to ANOTHER active category (the one-category-per-tag invariant, service-enforced inside a
    PostgreSQL-serialized write transaction even for overlapping requests — moving a tag is remove-then-add in two
    saves); deleting/editing a category makes files carrying removed tags strict-invalid on their next save
    (deliberate). Mutations audit `tag_category.created`/`tag_category.updated`/`tag_category.deleted`.
  - `/api/v1/entity-types` → `GET` **any authenticated user** (the per-kind type dictionaries back the SPA's Types page
    and the catalog editor's Type Select, unpaged — at most six rows); `POST` + `PUT`/`DELETE /api/v1/entity-types/{id}` **ADMIN
    only**, with `requireAdmin` BEFORE the id lookup (guard-before-read). Per-entity CRUD like labels/tags, but the row
    IS a kind (one dictionary per type-bearing kind — User excluded; a kind already holding an active dictionary is
    `409`), and the dictionaries are INDEPENDENT (the same value may be allowed for several kinds — no cross-row check).
    Deleting/narrowing a dictionary makes files carrying removed types strict-invalid on their next save (deliberate; a
    kind with NO dictionary allows no types at all). Mutations audit
    `entity_types.created`/`entity_types.updated`/`entity_types.deleted`.
  - `/api/v1/lenses` → ALL routes **any authenticated user** — lenses are per-user CONTENT (no admin gate anywhere;
    ADMIN gets no special access, the standing rule): a lens = a named snapshot of the shared catalog filter set (the
    nine slots) with `visibility` PRIVATE or PUBLIC. `GET` lists the caller's OWN lenses (both visibilities) plus
    everyone's PUBLIC ones, unpaged; `POST` creates with the caller as creator (name unique per owner among active
    lenses, case-insensitively → `409`; the payload is validated STRUCTURALLY only — lengths, kind whitelist,
    labelValue-requires-label — never against the registries, a lens holding a since-removed value simply matches
    nothing); `PUT`/`DELETE {id}` are **creator-only** (overwrite, rename, and the visibility flip are all the one
    whole-lens PUT). **Existence disclosure — a deliberate HYBRID of the two idioms**: a foreign PRIVATE (or
    unknown/soft-deleted) id → uniform **404** on any mutation (a private lens's existence is itself the secret;
    `LensService.mutationVerdict`, decided in the mutation's transaction), while a foreign PUBLIC lens — in everyone's
    list anyway — → the honest **403** (audited `authz.denied` via the thrown `ForbiddenException`). The verdict runs
    BEFORE payload validation, so 403/404 win over 400 (the password-PUT precedent — the PUT route deliberately skips
    route-side `validateLensRequest`). The PUT route likewise skips route-side sanitizing (`sanitizedLensRequest`),
    since sanitizing a malformed value (e.g. a control character in `name`) could itself throw a `400` before the
    verdict ever ran — the sanitize step now also runs strictly AFTER the ownership verdict, inside the service's own
    transaction, alongside validation. Mutations audit `lens.created`/`lens.updated`/`lens.deleted`. Tests: `LensTest`.
  - `/api/v1/entity-sources` (+ `/{key}`, 2.63.0 — the Source locations reads, `entities/EntitySourceRoutes.kt`) → both
    `GET`, **any authenticated user** (whoever reads an entity reads the address it is linked to: the same
    shared-workspace rule as `/api/v1/entities`, no admin gate). Order: `401`, then `404` for a path key that is not 64
    lowercase hex or matches no active entity (no body to be wrong about), `400` only for a bad `q`/`sort`/paging on the
    list. Since 2.64.0 two routes under a key: `GET …/{key}/remote-state` (reads; contacts the provider's public API on
    the caller's behalf) and `PUT …/{key}/review` (records the location as reconciled, V63), and since 2.65.0
    `POST …/{key}/sync/check` (a read) and `POST …/{key}/sync` (the smart sync's writes: ordinary strict entity writes,
    each guarded by its own stamp and the location), all **any authenticated user** by the same shared-workspace rule —
    no admin gate, a review is informational like ownership. Order for both: `401`, `404` (unknown or malformed key, or
    no active entity — a review of nothing is refused), and only then `400` (a `refresh` not in `true`/`false`; a
    revision that is not 7–64 lowercase hex).
  - `/api/v1/entity-queries` (phase 7, v2.1.0 — saved entity queries, `entityquery/SavedEntityQueryRoutes.kt`) → the
    LENS rules verbatim, one level over: ALL routes **any authenticated user**, per-user CONTENT (no admin gate, ADMIN
    gets no special access); a saved query = a `name` + `visibility` PRIVATE/PUBLIC + the entity-query `query` text.
    `GET` lists the caller's OWN rows (both visibilities) plus everyone's PUBLIC ones, unpaged; `POST` creates with the
    caller as creator (name unique per owner, case-insensitively → `409`; the text is trimmed, non-blank, ≤ 2000
    characters, newline/tab allowed and other control characters `400`, and must PARSE — a syntax error or unsupported
    feature is the `EntityQueryInvalid` `400` with positioned `diagnostics`; schema validity is NOT required, so a query
    outlives a blueprint edit and shows its diagnostics when applied); `PUT`/`DELETE {id}` are **creator-only** with the
    same HYBRID disclosure as lenses (foreign PRIVATE/unknown → uniform `404`, foreign PUBLIC → honest `403` audited
    `authz.denied`), the verdict decided BEFORE validation so 403/404 win over 400. The PUT route likewise skips
    route-side sanitizing (`sanitizedSavedEntityQueryRequest`), since sanitizing a malformed value (e.g. a control
    character in `name`) could itself throw a `400` before the verdict ever ran — the sanitize step now also runs
    strictly AFTER the ownership verdict, inside the service's own transaction, alongside validation. Mutations audit
    `entity_query.created`/`entity_query.updated`/`entity_query.deleted`. **The one ADMIN gate (2.46.0, V60):**
    `PUT {id}/check` sets or clears the saved query's CHECK flag — `requireAdmin` runs BEFORE the body or the id is
    looked at (a non-admin is `403` even for an unknown id or a malformed body), then `400` (malformed id/body), `404`
    (unknown, deleted, or another user's PRIVATE row — an admin's reach is any VISIBLE PUBLIC row, never someone's
    private one), `409` (marking a PRIVATE row), `400` (the 10-check registry is full); idempotent, audited
    `entity_query.check_changed` only on a real change (rules: `.claude/docs/entity-query-language.md` "Check queries").
    Applying a saved query is the ordinary graph GET with `query=` — nothing new to authorize. Tests:
    `SavedEntityQueryTest`, `EntityQueryCheckFlagTest`.
  - `/api/v1/conversion-mappings` (Backstage <-> Port conversion, phase 1 — `conversion/ConversionMappingRoutes.kt`) →
    `GET` list + `GET {id}` **any authenticated user** (the mapping documents the model as much as it configures it;
    unpaged — at most 20 rows; every item carries `findings`/`drift` recomputed on the read); `POST` +
    `PUT`/`DELETE /api/v1/conversion-mappings/{id}` **ADMIN only**, with `requireAdmin` BEFORE the receive/lookup
    (guard-before-read: a non-admin probe gets a uniform 403 for a garbage body or an unknown id alike). The PUT route
    neither sanitizes nor validates: the service checks the row's existence FIRST (an unknown or soft-deleted id is
    `404` before an invalid name or document could be a `400` — the blueprint PUT rule, taken one step further because
    sanitizing the name could itself `400`), then sanitizes and validates inside the same transaction. A document with
    blocking findings is the `ConversionMappingInvalid` `400` (every finding, positioned); drift never blocks. Name
    unique case-insensitively among active rows (`409`), cap 20 active rows (`400`, checked under a
    `SHARE ROW EXCLUSIVE` lock on `conversion_mappings` — the `labels` precedent), document ≤ 256 KiB (`400`, checked
    before it is judged). Mutations audit
    `conversion_mapping.created`/`conversion_mapping.updated`/`conversion_mapping.deleted`.
    `GET /api/v1/conversion-mappings/{id}/catalog-documents` (phase 2, the Port -> Backstage export) is **any
    authenticated user** — it reads exactly what the Entities and Files pages show every user — and a pure computation:
    no write, no lock, no audit. Order: the per-user heavy-read bucket (`429`; `security.md` "Per-user bucket on the heavy
    reads", which fronts the graph, Errors and export reads of both worlds the same way, right after the `401`), the bare
    `call.caller()`, then malformed filter parameters (`400`), then the mapping lookup (`404`), then the mapping's own health (`409` while it carries blocking findings), then the
    ledger-admitted reads (`400`/`429`). `POST /api/v1/conversion-mappings/{id}/entity-documents` (phase 4, the
    Backstage -> Port conversion) follows the same rules — **any authenticated user**, a pure computation (no write, no
    lock, no audit), order: the bare `call.caller()`, the body (`400` malformed), the batch cap (`400`,
    `requireBatchSize`), the mapping lookup (`404`), the mapping's health (`409`), then the ledger-admitted merge read
    (`400`/`429`).
  - `/api/v1/telemetry/current` + `/api/v1/telemetry/history?group=&range=` (the in-app telemetry panel's read API,
    `telemetry/TelemetryRoutes.kt`) → both `GET`, **ADMIN only**, reads included (operational data: process sizes,
    container limits, pressure and storage figures), with `requireAdmin(call.caller())` as the FIRST statement, before
    any query parameter is read — a non-ADMIN gets `403` for any query, valid or not, so 403 outranks the history's
    `400` (an unknown, missing, blank or repeated `group`/`range`, read strictly through `infra/paging/QueryParams.kt`).
    Read-only: no audit event of their own, a denial is the generic `authz.denied`. Both are rate-limited per user (the
    rule, its limit and its key live in `security.md` "Telemetry"); the wire shapes and the stale-process rule live in
    `observability.md` "Telemetry", "Read API". `TelemetryRoutesTest` pins the guard order, the 400 matrix and the
    shared bucket; `AnonymousAccessTest`'s spec sweep covers the 401.
  - `GET /api/v1/conformance/status`, `…/conformance/rules` (+ `/{key}`, `/{key}/summary`, `/{key}/records`) and
    `GET /api/v1/entities/{id}/conformance` (2.39.0, `conformance/ConformanceRoutes.kt`, `.claude/docs/conformance.md`
    "The people reads") → **any authenticated user**, bare `call.caller()`, pure reads, never audited — the
    shared-workspace posture (whoever reads an entity reads its records; the rule mirror is Hammurabi's published
    decisions, not a secret). They are ALWAYS registered inside `authenticate {}` (the anonymous sweep walks every
    `/api/v1` operation, so a flag-dependent registration would have no `401` to sweep): while `CONFORMANCE_ENABLED` is
    false a signed-in caller of any of them but `/status` gets a typed `404` `Conformance is not enabled` (decided after
    `caller()` and before any query parameter is parsed (the `{id}`/`{key}` path parameter is decoded first, so
    `/entities/-1/conformance` is a `400` even while disabled)), and `/status` answers `{enabled:false}`. A missing key
    or entity is a plain `404`, a malformed `{key}` a `400`; the `/integration/conformance/v1` machine twins are
    scope-gated instead (`rules`; the runner routes `report`; `requireIntegrationScope`). Tests:
    `ConformanceRoutesTest`, `AnonymousAccessTest`, `NegativeIdTest`. **The one write (2.40.0):
    `POST /api/v1/entities/{id}/conformance/{key}/attestations` and its `GET …/attestations` history are ALSO any
    authenticated user** (contract decision D2, `CONTRACT.md` section 12 — the attester is recorded, never gated); the
    order of answers lives only in `.claude/docs/conformance.md` "The attestation write". **The runner result history
    (2.46.0), `GET /api/v1/entities/{id}/conformance/{key}/results`, is the same posture** (any authenticated user, bare
    `call.caller()`, a pure read, never audited, no bucket, the disabled `404` decided before the key and paging `400`s;
    the runner's evidence link and message are shown to every signed-in user, as the attestation's are):
    `.claude/docs/conformance.md` "The result history", `ConformanceResultHistoryTest`. **The second write (2.41.0):
    `POST /api/v1/entities/{id}/conformance/{key}/recheck`** (flag an AUTOMATED record for the runner) is the same rule
    — any authenticated user, recorded in the audit event, never gated, the attestation's per-user bucket — with the
    mode test inverted (`409` for a MANUAL rule); see `.claude/docs/conformance.md` "Re-check". The machine twins are
    scope-gated: `rules` for the rule routes, `report` for `GET …/due` and `POST …/results` (`requireIntegrationScope`). **The
    one ADMIN action (2.45.0): `GET`/`POST`/`DELETE /api/v1/conformance/rules/{key}/revision-reset`** (the POST lifts the
    floor its body's `floor` names — the rule's, the waiver set's or both, V57/2.89.0 — and the DELETE, 2.89.0, cancels a
    pending rule reset) is `requireAdmin` — guard-before-read, `401` then `403` then the disabled `404` then the key `400`
    then (POST only) the body `400`/`413` then the unknown-key `404` (`.claude/docs/conformance.md` "Revision reset");
    the POST is audited as `conformance.rule_revision_reset`, the DELETE as `conformance.rule_revision_reset_cancelled`
    only when a reset was waiting. `ConformanceRoutesTest`.
  - `/api/v1/blueprints` → `GET` list + `GET {id}` **any authenticated user** (the Port-style blueprint registry backs
    the SPA's Blueprints pages, unpaged — at most 200 rows); `POST` + `PUT`/`DELETE /api/v1/blueprints/{id}` **ADMIN
    only**, with `requireAdmin` BEFORE the receive/lookup (guard-before-read: a non-admin probe gets a uniform 403
    whether or not the id exists). The PUT route sanitizes but does NOT validate route-side, so a missing id answers 404
    before any 400 the body would otherwise trigger — the service validates inside its locked transaction
    (`blueprints/BlueprintRoutes.kt:93-96`). Per-entity CRUD in Port's native JSON shape (the labels template); every
    mutation runs under the `blueprints` table lock so cross-row rules hold: a relation/aggregation `target` must name
    an ACTIVE blueprint (or the blueprint itself), an identifier clash with an active blueprint is `409`
    (case-insensitive), renaming an identifier CASCADES into every other blueprint's relation/aggregation targets in the
    same transaction (audited as `cascaded`), and deleting a blueprint that other blueprints target is `409` naming the
    referrers (a self-relation never blocks), **or that has active entities** — `409` naming the count (checked under
    the same lock, before the referrer check; see `.claude/docs/persistence.md` "Entity targets under concurrency
    (V28)"). System blueprints (`_team`, `_user`, seeded by V31, `system: true` on the wire): `DELETE` is `409` ("a
    property of the row, like the referrer refusals — not a permissions denial, so it never emits `authz.denied`");
    `PUT` changing the identifier, removing or retyping a seeded base property/relation, or dropping a base `required`
    is `400` (`validateSystemExtension`), while adding properties/relations, `hierarchyRelations` or `ownership` is
    allowed; `POST` with an identifier starting with `_` is `400` (reserved). `POST`/`PUT` additionally validate the
    Toadie-only `hierarchyRelations` (Phase 3, v1.25.0 — not part of Port's own document, see
    `.claude/docs/port-data-model.md` "Toadie extensions"): when present, each value must name a KEY of the SAME
    request's `relations` (`400` "hierarchyRelations.<k> must name a relation of this blueprint") with `many == false`
    (`400` "hierarchyRelations.<k> must name a single relation"), and each key must be an ACTIVE value of the
    `hierarchies` dictionary (`400` "hierarchyRelations names an unknown hierarchy '<k>'" — read inside the locked
    write); one relation may serve several hierarchies; absent when empty, never `null`. The pre-1.32
    `hierarchyRelation` field is gone (a body carrying it is the ordinary unknown-key `400`). Mutations audit
    `blueprint.created`/`blueprint.updated`/`blueprint.deleted`. **Source references & HTTP re-sync (2.10.0, the
    blueprint twin of the entity's own — `.claude/docs/persistence.md` "Blueprint source references (V38)")**:
    `POST /api/v1/blueprints/fetch` is **ADMIN**, guard-before-receive (one fetch route per feature, honest audit
    attribution — the Import page keeps using the entities fetch), behind the SAME SSRF-guarded fetch
    (`infra/fetch/UrlFetch.kt`, shared with `POST …/files/fetch` and `POST …/entities/fetch`), audited
    `blueprint.fetch_blocked`/`blueprint.fetched`. `GET …/{id}/sync` is **any authenticated user** (whoever reads a
    blueprint reads its sync state) and returns the sync state (plain `404` for a missing/soft-deleted row — the
    workspace idiom); `POST …/{id}/sync` is **ADMIN** and overwrites the stored definition with a
    client-fetched-and-parsed remote copy — the PUT's no-route-side-validate rule extended to this route too (sanitize
    only; the service validates inside its own locked transaction, so a missing id still answers 404 before any 400) —
    and is STRICT like the entity sync: a copy failing validation is refused `400` with the findings
    (`validateSystemExtension` included, so `_team`/`_user` are syncable exactly as they are PUTtable) and nothing is
    stored. Renaming `identifier` through a sync CASCADES exactly like an ordinary PUT; an identifier collision is
    `409`; a row carrying no `sourceUrl` answers `400` before any fetch is attempted; a `document.sourceUrl` inside the
    synced document itself is `400` (`requireNoDocumentSourceUrl`). **The two deliberate departures from the entity
    sync** (both Toadie-only extensions with no Port-native representation to omit-by-absence against): when the synced
    request omits `hierarchyRelations`, the CURRENTLY stored map is merged in before validation rather than treated as
    cleared — a sync can never clear the map; clearing it remains an ordinary editor PUT action; and an omitted `tiers`
    (2.18.0) is kept the same way but pruned to the synced document's own keys instead of refused
    (`.claude/docs/port-data-model.md` "Tiers"). Audited `blueprint.synced` (the `blueprint.updated` field set, incl.
    `cascaded`/`renamedFrom`/`system`). `POST …/blueprints/import` (below) additionally accepts a batch `sourceUrl`:
    every `CREATED`/`UPDATED` row is referenced and stamped synced on both pass one and any pass-two restoration, a
    per-document `sourceUrl` inside an individual blueprint is `400` `INVALID` (the same `requireNoDocumentSourceUrl`
    rule), and a `replaceExisting` batch submitted WITHOUT a `sourceUrl` KEEPS an existing row's reference untouched
    rather than clearing it (the entity import's D3 rule). `POST /api/v1/blueprints/import` + `/import/check` (phase 6,
    v1.28.0 — `blueprints/BlueprintImport.kt`) are **ADMIN only**, guarded BEFORE `receive` (a non-admin probe on either
    never even decodes the body): up to 200 documents, each decoded and classified independently so one malformed row
    never fails its siblings; an existing identifier reports `EXISTS` (untouched, `id` names the row) unless the
    request's `replaceExisting: true`, which replaces it in place (`UPDATED`, `validateSystemExtension` still applies —
    the only way an import PUTs `_team`/`_user`); every stored row reuses the ordinary `create`/`update` service calls,
    so it audits exactly like a single create/replace would (`import: true` added). Tests: `BlueprintTest`,
    `BlueprintValidationTest`, `BlueprintConcurrencyTest`, `SystemBlueprintTest`, `BlueprintImportPlanTest`,
    `BlueprintImportTest`.
  - `/api/v1/entities` → ALL routes (`GET` list, `GET {id}`, `GET {id}/events` — the entity's change history, 2.37.0,
    which also carries each entry's `version` from 2.71.0 — `POST`, `PUT`/`DELETE {id}`) **any authenticated user** —
    entities are a shared workspace like the catalog files (Phase 2 of the Port data-model move, instances of the Phase
    1 blueprint registry — see `.claude/docs/port-data-model.md` "Entities"); no admin gate anywhere, ADMIN gets no
    special access. `GET {id}/events` is a pure read like the catalog's `GET /files/{id}/events`: bare `caller()`
    (whoever may read the entity may read its history), a plain `404` for a missing or soft-deleted entity decided by
    the one-column `EntityService.exists` (never `read`, which evaluates computed properties under the read ledger), and
    no audit event. `POST {id}/review` (2.72.0, "mark as reviewed") is open to any authenticated user like every entity
    write: the review is informational, ownership gates nothing; its checks run in the order 401, 404 (missing or
    soft-deleted), typed `409` (`urn:toadie:entity-changed`, only when the optional `expectedUpdatedAt` no longer
    matches), and it carries no body validation to lose a race with. `POST /api/v1/entities/bulk-review` (2.73.0) is
    open to any authenticated user the same way: bare `caller()`, then the body (400 for the batch rules), then a result
    per row (a gone entity or a moved `updatedAt` is that row's `STALE`, never a request-level `404`/`409`).
    `GET /api/v1/entity-review-policy` is any authenticated user; `PUT` is ADMIN-only, `requireAdmin(caller)` the first
    statement (guard-before-read, so a plain user gets `403` before the `400` bounds);
    `GET /api/v1/entities/review-status` is any authenticated user. `GET {id}/versions` and
    `GET {id}/versions/{version}` (2.70.0) are the same kind of pure read (bare `caller()`, the same plain `404` by
    `exists`, the timeline selecting no content and one version admitted through the read ledger with its `429` —
    `security.md` "Entity versions"), but `DELETE {id}/versions/{version}` is the ONE ADMIN-only route of this feature:
    `requireAdmin(caller)` is the handler's first statement (guard-before-read, so a plain user gets `403` whether the
    entity or the version exists, before the `400`/`404`/`409`), audited as `entity_version.deleted`.
    `GET`/`POST {id}/versions/{version}/restore` (2.78.0) follow the entity's own PUT: any authenticated user, since
    whoever may edit an entity may restore it (`400` for the body or the number, `404`, `409` stale stamp, `400`
    findings), the POST audited as `entity_version.restored`.
    `GET`/`POST {id}/events/{eventId}/redact` (2.79.0, removing the recorded values of a History entry) are ADMIN-only:
    `requireAdmin` is the first statement of both, so a plain user gets `403` before the `400` body and the `404`; the
    POST is audited as `entity_event.redacted`. The list is paged
    (`Page`/`PageSize`/`Sort` — sortable `identifier`/`title`/`updatedAt`, default `identifier` ascending + `id`
    tiebreaker) with four filters: `blueprint` (exact, case-insensitive match against the blueprint identifier; an
    unknown identifier answers an empty page, not `404`), `team` (exact, case-insensitive match against the entity's
    EFFECTIVE team — the stored value for Direct/absent ownership, or, since v1.30.0, the value computed along
    `ownership.path` for Inherited ownership — OR the `_team` entity's identifier), `q` (case- and accent-insensitive
    substring over `identifier` OR `title`, via `containsNormalized`), and `identifier` (2.44.0 — exact and
    case-insensitive, the entity page's address lookup; see `.claude/docs/list-endpoints.md`). `GET {id}` is a plain
    `404` for a missing or soft-deleted entity — the workspace idiom, no existence secrecy. The PUT route likewise
    sanitizes but does NOT validate route-side, so a missing id answers 404 before any 400 — the service validates
    inside its own locked transaction (`entities/EntityRoutes.kt:137-141`). `POST`/`PUT` validate STRICTLY against the
    owning blueprint's CURRENT `schema`/`relations`/`ownership` (the pure `entityFindings` rule table in
    `.claude/docs/port-data-model.md`, including `TEAM_TARGET_MISSING`, `TEAM_NOT_ALLOWED`, `USER_TARGET_MISSING`
    codes): any violation is one aggregated `400` carrying the full `findings` array in the problem detail body; every
    relation target must resolve to an ACTIVE entity of the relation's target blueprint (self-relations allowed) else
    `400`; `blueprint` must name an active, registered blueprint else `400`, and on PUT must equal the entity's STORED
    blueprint (moving an entity between blueprints is unsupported) else `400`; `identifier` is unique PER BLUEPRINT
    case-insensitively — a clash is `409` (reusable across different blueprints); the registry is capped per-blueprint
    and overall (`400` "full"), and the WORKSPACE-WIDE stored document+team byte total is capped too (`400` "the entity
    workspace is full", `.claude/docs/persistence.md` "Entity targets under concurrency (V28)" — a replace is charged
    only its delta against the entity's own current size, so a shrinking edit can free room a growing one would
    otherwise refuse). Every read (list/get, not just writes) re-evaluates `entityFindings` against the blueprint's
    CURRENT definition and returns it as `findings`, so an entity a blueprint edit left non-conformant is visibly STALE
    without a save attempt — see `.claude/docs/port-data-model.md` "Lifecycle rules". `PUT` renaming `identifier`
    CASCADES into every other active entity's `relations`, `team` field, and `format: team|user` property values naming
    the old identifier, in the same locked transaction (audited `cascaded`/`renamedFrom`, the blueprint-rename shape —
    the count now covers relations ∪ team ∪ format-property rewrites). `DELETE` is `409` when another active entity's
    relation, `team`, or format-property targets this one, naming the referrers as `blueprint/identifier` (a
    self-relation on the entity being deleted never blocks its own deletion; ownership never gates permissions —
    `_team`/`_user` entities are written by any authenticated user, and ownership is informational only). Mutations
    audit `entity.created`/`entity.updated`/`entity.deleted`. **Source references & HTTP
re-sync (2.9.0, the entity twin of the catalog file's own — `.claude/docs/persistence.md`
"V37")**: `POST /api/v1/entities/fetch` is the SAME **any authenticated user** rule behind the
SSRF-guarded fetch (`infra/fetch/UrlFetch.kt`, shared with `POST …/files/fetch`), audited
`entity.fetch_blocked`/`entity.fetched`/`entity.fetch_failed`. `GET …/{id}/sync` returns the sync state (plain `404`
for a missing/soft-deleted row — the workspace idiom); `POST …/{id}/sync` overwrites the stored
document with a client-fetched-and-parsed remote copy and is STRICT — unlike the catalog's own
sync, entities have **no waiver**: a copy failing `entityFindings` is refused `400`
(`EntityInvalidProblem` carrying the findings) and nothing is stored. The sync body's `blueprint`
must equal the entity's STORED blueprint (else `400`, the ordinary PUT rule); renaming
`identifier` through a sync CASCADES exactly like an ordinary PUT; an identifier collision is
`409`; a row carrying no `sourceUrl` answers `400` before any fetch is attempted; a
`document.sourceUrl` inside the synced document itself is `400` (`requireNoDocumentSourceUrl` —
the reference is row state for the whole request, never a document member). Audited
`entity.synced` (the `entity.updated` field set, incl. `cascaded`/`renamedFrom`). `POST
…/entities/import` (below) additionally accepts a batch `sourceUrl`: every `CREATED`/`UPDATED`
row is referenced and stamped synced on both pass one and any pass-two restoration, a
per-document `sourceUrl` inside an individual entity is `400` `INVALID` (the same
`requireNoDocumentSourceUrl` rule), and a `replaceExisting` batch submitted WITHOUT a
`sourceUrl` KEEPS an existing row's reference untouched rather than clearing it. `GET …/entities/graph` (Phase 3,
v1.25.0 — see `.claude/docs/port-data-model.md` "Entity graph") is the same **any authenticated user, no admin gate**
rule: an unpaged report-style computation with two filters, `blueprint` (any-of/IN over blueprint identifiers,
case-insensitive, repetition the documented IN idiom alongside `kind`/`labelValue` — unknown identifiers are ignored,
and all-unknown yields an empty graph rather than a `400`) and `q` (the same `containsNormalized` substring match over
`identifier`/`title` as the list). The **both-ends rule** (the catalog graph's, one level down): an edge is emitted only
when BOTH its ends are among the returned nodes — there is no virtual/MISSING node here, unlike the catalog graph, since
a relation is never rendered as report-only fact the way a dangling reference is. Since v2.0.0 the graph GET's optional
`query` (`.claude/docs/entity-query-language.md`) narrows the shown set further under the SAME rule: the query is
evaluated over the FULL active workspace (a traversal may pass through hidden entities), the entities its `RETURN` binds
are intersected with the filters' shown set, and the both-ends rule then applies unchanged; a refused query — syntax, an
unsupported Cypher feature, an unknown blueprint/relation/property, or a spent evaluation budget — is a `400`
`EntityQueryProblem` carrying positioned `diagnostics` (the `InvalidPayloadException` family, one handler), while an
over-long or repeated `query` is a plain `400` and a fifth concurrent evaluation on one instance is a plain `429`
(`MAX_CONCURRENT_ENTITY_QUERIES`, the permit taken after validation, before the workspace read).
`POST /api/v1/entities/query/check` is the editor's live check — **any authenticated user**, the same parse + validation
against the current blueprints and hierarchies answered as a `200` payload (the `/import/check` posture), nothing
evaluated. Neither is audited: pure reads, the `/check`/`/errors`/export rule. `GET …/entities/errors` (Phase 8, v2.5.0
— see `.claude/docs/port-data-model.md` "Computed-property health") is the same **any authenticated user, no admin
gate** rule, a pure read like `/check`/`/graph`/export: **NOT audited**. Since 2.46.0 it also EVALUATES the ADMIN-marked
check queries (`.claude/docs/port-data-model.md` "Check queries on the Errors report"): the flag is an ADMIN write, the
evaluation is not gated — any caller reads the same rows, because a check is PUBLIC. Its `blueprint` filter (the same
any-of/IN semantics as the graph) narrows BOTH the entity rows and the blueprint rows it reports; `q`/`team` narrow
entity rows only; saved-query rows are never narrowed by any filter and are scoped to the CALLER — their own PRIVATE and
PUBLIC rows plus everyone else's PUBLIC rows, the same hybrid visibility this file's `/api/v1/entity-queries` bullet
describes for saved queries generally. Reference/definition resolution for every checker stays workspace-wide regardless
of the filters, so narrowing what is reported never manufactures a finding a wider read would not also see. A
read-budget refusal answers a plain `400`/`429` — the list's posture, not the entity-query's diagnostic-bearing body,
since this endpoint takes no `query` parameter. Blueprint rows are visible to any authenticated caller exactly as
`GET /api/v1/blueprints` is, even though only ADMIN can fix what they report. Since 2.9.1 an entity row may also carry
the report-only `SOURCE_MISSING` finding (field `source`) when its `sourceUrl` is unset — since 2.10.0 a blueprint row
carries the identical finding under the same rule (see the `/api/v1/blueprints` bullet above) — and never blocking a
save (the reference stays optional on writes). Tests: `EntityErrorsTest`, `EntityErrorsCheckTest`.
`POST /api/v1/entities/import` + `/import/check` (phase 6, v1.28.0 — `entities/EntityImport.kt`) keep the same **any
authenticated user, no admin gate** rule: up to 200 documents, each decoded and classified independently; an existing
`(blueprint, identifier)` reports `EXISTS` unless `replaceExisting: true` (`UPDATED`), and a document whose PUT would
change `blueprint` still stays `INVALID` — entities never move blueprints, import included. An `INVALID`/`ERROR` row
carries the same `findings` array a strict save's `400` would, when the rejection came from `entityFindings`. Every
stored row reuses the ordinary `create`/`update` service calls, auditing exactly like a single create/replace would
(`import: true` added). `POST /api/v1/entities/bulk-change` + `/bulk-change/check` (2.38.0 — `entities/EntityBulk*.kt`,
`.claude/docs/port-data-model.md` "Bulk change") keep the same **any authenticated user, no admin gate** rule — bare
`call.caller()`, the shared-workspace posture (entities are editable by everyone, so a bulk edit of entities the caller
did not create is no new capability): `caller()` and `receive` run first, so an anonymous probe is `401` before any body
`400`; every changed row is an ordinary strict `EntityService.update` (the PUT rules) audited `entity.updated` with
`bulk: true`; the dry-run audits nothing; `POST …/bulk-change/stale-fields` (2.46.0, the "no longer declared" discovery)
is the same bare `call.caller()`, a pure read with no audit. Ownership (`team`) stays informational — a bulk `team`
change needs no team membership. Tests: `EntityTest`, `EntityValidationTest`, `EntityReferencesTest`,
`EntityConcurrencyTest`, `EntityGraphTest`, `EntityImportPlanTest`, `EntityImportTest`, `EntityBulkPlanTest`,
`EntityBulkChangeTest`.
  - `PUT /api/v1/users/{id}/features` → ADMIN only; **self allowed** (an admin adjusting their own flags is a feature,
    and the users routes are never gated, so a fully self-disabled admin can always get back); unknown/soft-deleted
    target → 404; unknown feature name → 400 (enum decode); wholesale replace, upserted so overlapping PUTs never
    conflict (idempotent — same-set re-PUT is 204, not 409); audited `user.features_changed` (featuresFrom/featuresTo)
    only on an actual change. **Per-user feature flags (V12, Lettuce's model)**: `Feature { MFA }` stored as the
    DISABLED set (`user_disabled_features`, no row = enabled). **`MFA` is inverted-default and login-scoped** — every
    user starts with the MFA row present (the V13 seed + the `UserService.create` chokepoint), so email MFA is opt-in;
    it gates the LOGIN FLOW only, and no route names it in `requireFeatureEnabled` (which awaits Toadie's first
    area-gating feature; run it as the FIRST guard when one arrives — before any read, so a disabled caller gets a
    uniform 403 even for a missing id). Mind the wholesale-replace PUT: a disabled set omitting MFA — including the
    empty "re-enable everything" array — ENABLES the second factor. The set rides both JWTs as the `disabledFeatures`
    claim (missing claim = empty — outstanding tokens survive the deploy; unknown value = 401) and
    `LoginResponse`/`UserResponse.disabledFeatures`, so a change takes effect at the target's next refresh (≤15 min) or
    login. Users list: `feature=<F>&featureEnabled=true|false` filter pair (must come together, 400 otherwise). SPA:
    `hasFeature()` (`api/session.ts`, localStorage `toadie.auth.disabledFeatures`), the per-user editor
    `/users/:id/features` (the Users table's Features button) and the admin per-feature screen `/feature-flags` (state
    filter + bulk enable/disable over every row matching the current filters, behind a count-stating confirm — a
    client-side loop of the same per-user wholesale PUTs). Tests: `FeatureFlagsTest` + the GuardsTest/AuditTest cases.
  - `PUT /api/v1/users/{id}/language` → **target user or ADMIN** (`requireSelfOrAdmin`, V18 — Lettuce's v2.21.0 model):
    the ONE synced per-user language, set at create (`UserCreateRequest.language`, default `"en"`), applied to the SPA
    at sign-in (rides `LoginResponse`, applied by `persistSession` on login/MFA/refresh) and used for every email sent
    to the user (read fresh at send time). The header language switcher is the self-service writer (fire-and-forget save
    on switch); the whole-user PUT deliberately never touches it. Unsupported code → 400 (after the guard — 403 wins);
    idempotent; audited `user.language_changed` on an actual change. Tests: `UserLanguageTest`.
  - `GET`/`PUT /api/v1/users/{id}/graph-layout` → **target user or ADMIN** (`requireSelfOrAdmin`, guard-before-read — a
    forbidden caller 403s uniformly whether or not the id exists): the per-user Graph-page layout document (V19 + V24) —
    `{mode: auto|manual, positions, collapsed}` with positions keyed by node id and `collapsed` the list of node ids the
    user folded on the Graph. The PUT is a **wholesale replace** (the SPA merges over its GET copy — never send only the
    visible nodes' positions, and never prune the collapsed list to the visible nodes); GET returns the default document
    (`auto`, empty, nothing collapsed) for a live target that never saved. Validation after the guard (mode whitelist,
    ≤1000 positions and ≤1000 collapsed ids, the one key grammar — length/control-char rules — for both → 400);
    unknown/soft-deleted target → 404. **Deliberately UNAUDITED** — the one sanctioned audit exception: pure view state
    written on every drag stop (an event per drag would be spam); denials still emit `authz.denied`. Tests:
    `GraphLayoutTest`.
  - `GET`/`PUT /api/v1/users/{id}/entity-graph-layout` (V30, Phase 3, v1.25.0) — the Entity graph page's OWN layout
    document, independent of `graph-layout` above (a separate table, keyed by a different node-id grammar
    `<blueprint>|<identifier>`; the Backstage Graph page and the Entity graph page never share a document). Byte-copy of
    every rule above: **target user or ADMIN**, guard-before-read, wholesale-replace PUT, the same `GraphLayoutDocument`
    shape and validation ceilings, and the same **deliberately UNAUDITED** sanctioned exception (denials still emit
    `authz.denied`). Tests: `EntityGraphLayoutTest`.
  - `PUT /api/v1/users/{id}/password` → target user or ADMIN (`requireSelfOrAdmin`). New password must be ≥ 10 chars
    (`MIN_PASSWORD_LENGTH` in `users/UserRoutes.kt`) and ≤ 71 UTF-8 bytes (`MAX_PASSWORD_BYTES`, `auth/Passwords.kt` —
    the bcrypt ceiling), else `400`. A **self-change** (even by an admin) additionally requires a correct
    `currentPassword` in the body (else `403`, audited `password.change_denied`) — checked BEFORE the length validation,
    so 403 wins over 400 (the convention everywhere); an admin resetting **another** user's password does not. A
    successful change stamps `users.password_changed_at` and increments `auth_version`, rejecting ALL outstanding access
    and refresh tokens immediately, including same-tick issuance. A self-change uses compare-and-set against the epoch
    whose current password was verified; concurrent replacement cannot overwrite newer credentials. The SPA clears the
    local session/query cache and returns to sign-in. Covered by `PasswordChangeTest`.
- **Existence disclosure (403 vs 404) — deliberate policy (API-ERR-006)**: two sanctioned idioms, and every new resource
  picks one consciously rather than mixing them. **Guard-before-read** (Lettuce's `GET /users/{id}`): a forbidden caller
  gets a uniform 403 whether or not the id exists — use it where existence itself is sensitive. **Read-before-guard**
  (Lettuce's feedback/notification GETs): missing → 404, existing-but-forbidden → 403 — acceptable where ids are
  sequential and existence is no secret. The password PUT effectively guards first (`requireSelfOrAdmin` needs no read),
  then maps a zero-row update to 404 — safe because the only callers past the guard are the target and admins. The
  deliberate **403/409 split** names the distinction: `ForbiddenException` (403) marks "the caller lacks permission to
  act" while `ConflictException` (409) marks "the request's state prevents success" — **self-delete is a 403** (who acts
  is denied), deleting the last admin is a 409 (system state prevents it), and system-blueprint delete is a 409 (the
  row's property prevents it, not the caller's authorization).
- **Audit on denial**: every 403 emits `authz.denied` (method/path/byUserId/detail; the path never carries the query
  string — `.claude/docs/observability.md` "A logged request location is its path") from the `ForbiddenException`
  handler in `plugins/ErrorHandling.kt` — denials are part of the security trail, and route code gets it for free by **throwing**,
  never hand-rolling a 403 response. See "Audit trail" in `.claude/docs/observability.md`.
- **Bearer challenge**: the JWT `challenge` in `plugins/Security.kt` answers `401` problem+json for a missing/invalid
  token, but — since 2.18.2 — answers `respondInternalError` (the catch-all `500`) when the revocation/session lookup
  inside `validate` threw (an outage is never a 401); see "An outage reads as 500, never 401" in
  `.claude/docs/security.md`.
- **Exceptions**: `UnauthorizedException` (→ 401), `ForbiddenException` (→ 403), `NotFoundException` (→ 404),
  `ConflictException` (→ 409), `TooManyRequestsException` (→ 429), and `BadGatewayException` (→ 502 — the outbound-fetch
  upstream failure) live in `authz/Exceptions.kt` and are mapped in `plugins/ErrorHandling.kt`. **REST error bodies and
  GraphQL transport failures are RFC 7807 `application/problem+json` (API-ERR-001/002)**
  (`ProblemDetail{type,title,status,detail,instance}`) — emit them via the
  `ApplicationCall.respondProblem(status, detail)` helper (it uses an explicit `TextContent` so ContentNegotiation does
  not relabel the media type as `application/json`). `StatusPages` routes `BadRequestException`→400 (**with fixed
  vocabulary for converter failures**: a `ContentConvertException` anywhere in the cause chain — ContentNegotiation's
  malformed-JSON wrap, whose raw message carries the target FQCN — answers "Request body is invalid or does not match
  the expected schema", and the Resources decode wrap "Can't transform call to resource" answers "Path or query
  parameter is malformed"; our validators' own messages, cause-less, pass through),
  `CannotTransformContentToTypeException`→400 (a body-less/Content-Type-less POST never enters ContentNegotiation, so it
  isn't wrapped in BadRequestException and would otherwise escape to the 500 catch-all; deliberately NOT the abstract
  ContentTransformationException parent, which would mislabel a future 413/415), the typed exceptions as above (**the
  route 404 convention**: read preambles and zero-row mutation results `throw NotFoundException("<Resource> not found")`
  — never a hand-rolled `respondProblem(NotFound, …)` + return), unique-violation `23505`→409 and NUL-byte `22021`→400
  (via the R2DBC/Exposed cause-chain walkers), and a catch-all `Throwable`→500 (logged) through that helper. A
  `status(TooManyRequests)` handler additionally gives the per-IP `RateLimit` plugin's bodiless 429 a generic problem
  body — **that handler rewrites any non-StatusPages 429**, which is why caller-specific 429s (the login lockout) must
  go through `TooManyRequestsException` (handled calls are marked and skipped) — and a sibling
  `status(MethodNotAllowed)` handler gives routing's bodiless wrong-method 405 a problem body too (no `Allow` header —
  Ktor doesn't surface the allowed-method set; test with the default client, the conformance plugin would rightly flag
  the out-of-spec operation). A pre-routing intercept in `configureErrorHandling` additionally 400s any `/api/` path
  with a negative-integer segment (kotlinx decodes `UInt` via `toInt().toUInt()`, so `/users/-1` would WRAP to
  4294967295 and flow into the normal lookup instead of failing as the spec's `minimum: 0` promises). The JWT
  `challenge` in `plugins/Security.kt` also calls `respondProblem` (it runs outside `StatusPages`). Test HTTP clients
  must register the `application/problem+json` content type
  (`json(contentType = ContentType.parse("application/problem+json"))`) to decode error bodies with
  `body<ProblemDetail>()` — `toadieTestClientDefaults()` does.
- **Tests**: `GuardsTest` covers the guard matrix, `AnonymousAccessTest` pins the bearer challenge shape on named routes
  plus, since 2.13.1, one table-driven case that parses the committed spec, classifies every `/api/v1/` operation's
  effective security, asserts the public set equals a conscious allowlist (`login`, `login/mfa`, `login/options`,
  `login/sso/start`, `login/sso/callback`, `login/sso/exchange`, `refresh`, `password-reset`, `password-reset/confirm`),
  and hits every remaining operation with no bearer to prove a uniform 401 (`.claude/docs/testing.md` "Anonymous sweep
  (2.13.1)"); `IntegrationClientSecurityTest` adds the reverse-credential pair — a login JWT against
  `/integration/graphql` and an integration key against `/api/v1/blueprints` each fail the OTHER surface's own auth
  check — `UserRoutesTest` the management CRUD + protections (with `TestUsers.withSoloAdmins` isolating the last-admin
  409s in the shared container), `PasswordChangeTest` the self-vs-admin rules, `AuditTest` the denial and mutation
  events. The shared `TestUsers.seed` helper defaults to `role = UserRole.ADMIN` so privileged fixtures are terse; pass
  `role = UserRole.USER` when you need a non-privileged caller.

### Service accounts (V41)

- **Applies when:** reading, listing, mutating, or authenticating a `users` row that carries
  `service_account = TRUE` (2.15.0 — the actor rows behind integration clients).
- **Requirement:** a service account can never authenticate or be managed as a person: login and
  the password-reset request resolve accounts through `UserService.findWithIdByEmail`, which
  excludes it (the uniform `unknown_email` branches, timing equalizer included); session
  registration/renewal and reset-grant issuance/consumption add `service_account = FALSE` to
  their row locks as defense in depth; the whole `/api/v1/users` management surface reads
  through `UserService.human()` (active AND not a service account), so a service account
  answers a uniform `404` on GET/PUT/DELETE `{id}` and every `{id}/…` sub-resource and is never
  counted or listed; the V41 CHECK constraint forbids `role = 'ADMIN'` on such a row, so it can
  never take part in last-admin protection. Its email lives in the reserved `toadie.invalid`
  domain (RFC 2606): a human create/update naming that domain is `400`. Rows are inserted only
  through `insertServiceAccountInTransaction` (caller-owned transaction, role USER, a bcrypt
  hash of a discarded random secret, no MFA row) — by `IntegrationClientService`, one per
  integration client, and soft-deleted when that client is revoked (the row stays for
  `created_by` attribution).
- **Reference:** `users/UserService.kt` (`human()`, `insertServiceAccountInTransaction`),
  `users/Validation.kt` (`SERVICE_ACCOUNT_EMAIL_DOMAIN`), `auth/AuthSessionService.kt`,
  `auth/PasswordResetService.kt`, `V41__users_service_accounts.sql`.
- **Enforcement:** `UserRoutesTest`, `LoginTest`, `PasswordResetTest`, `AuthSessionServiceTest`,
  `PasswordResetServiceTest`, `MigrationChecksumTest`.
- **Exception:** none — no route creates or edits a service account directly.

### SSO accounts (V48)

- **Applies when:** an account is created, linked or signed in through the OIDC flow (`auth/sso/`, `security.md` "SSO login (OIDC)").
- **Requirement:** the identity provider proves WHO signs in and nothing else. An SSO account's role, per-user feature
  flags and language are Toadie's, managed exactly like any other account's: a just-in-time account is a plain `USER`
  (an ADMIN promotes it through `PUT /users/{id}`, which advances `auth_version`), and an existing account's role is
  never read from or changed by a claim. An IdP-asserted email is never enough to link an `ADMIN` or an MFA-enabled
  account (`link_refused`). That guard holds at LINK time only: no configured second factor is bypassed when an account
  is linked, but an account that enables email MFA, or is promoted to ADMIN, AFTER linking stays reachable through its
  SSO identity (`security.md` "SSO login (OIDC)" Accepted risks). The IdP's group or role claims are ignored. Ownership
  of a deleted LINKED SSO account stays with its (issuer, subject) until an ADMIN releases it (`DELETE /users/{id}/sso`,
  which also reaches the deleted row; the identity then signs in under the ordinary rule: it links to an active
  same-email account if one exists, otherwise a new account is created): deleting the user revokes SSO access until then
  (a deleted password-only account has no link, so its email can be recreated through SSO).
- **Reference:** `auth/sso/SsoAccounts.kt`, `users/UserService.kt` (`resolveSsoIdentity`, `unlinkSso`).
- **Enforcement:** `SsoLoginTest` (the ADMIN, MFA and deleted-account refusals), `SsoUnlinkTest` (the unlink status
  matrix, the deleted-row release), `PasswordlessAccountTest` (the break-glass admin password).
- **Exception:** none.

### Not yet ported from Lettuce

- **The HR read-only auditor role** (audited `hr.read`/`hr.list` cross-user reads) — with it, Lettuce's rule that every HR-privileged read is audit-logged.
- **The management-chain rule** (`teams/ManagementChain.kt` — transitive manager rights) and the widened read guards;
  relevant only once teams/relationship-scoped resources exist.

### Machine integration clients (2.7.0)

The separate Port GraphQL API requires a dedicated integration key, not a login JWT.
Keys read the shared Port ontology; they do not grant Backstage, saved-query, account, or
REST write access. Every integration-client management endpoint is ADMIN-only, including
reads. See [integration-api.md](integration-api.md) for scope and revocation race semantics. Since 2.15.0 a key carries
an immutable `read` or `write` scope and every client owns a paired service account (see "Service accounts (V41)" and
`integration-api.md` "Scopes (2.15.0)"); `write` unlocks only the MCP entity write tools, never blueprint writes and
never the REST surface. Since 2.39.0 two more scopes exist — `rules` (Hammurabi, the `/integration/conformance/v1`
machine surface) and `report` (a runner: `GET …/due` and `POST …/results`, 2.41.0; the `rules` scope also reaches the
waiver push `PUT …/rules/{key}/waivers`, 2.42.0) — and a client's scope is immutable, but since 2.45.0 an ADMIN edits
what hangs off it: a `report` key's bound check ids (`PUT /api/v1/integration-clients/{id}/check-ids`) and its results
discount (`PUT …/results-discount`), both ADMIN-only (`requireAdmin` before the body, so a non-admin is `403` before any
`400`), audited, and a `report` key refused a check id outside its binding gets `403` + `integration.check_denied`
(`.claude/docs/conformance.md` "Keys", "Due work", "Reporting results"); every integration route states the scopes it
admits: `requireIntegrationScope` answers `403` (audited `integration.scope_denied`) for any other, after authentication
and before admission or the body, so a `rules` key never reaches GraphQL or MCP (the two conformance MCP read tools,
2.42.0, follow the same gate: [integration-api.md](integration-api.md) "MCP endpoint") and a `read`/`write` key never
reaches the conformance surface (`.claude/docs/integration-api.md` "Scopes (2.15.0)", `.claude/docs/conformance.md`).
