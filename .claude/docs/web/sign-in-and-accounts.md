# Sign-in, accounts and feature flags (`web/`)

Part of the frontend guide; the rules every page shares are in [`web/CLAUDE.md`](../../../web/CLAUDE.md).

## Sign in with SSO (`pages/Login.tsx`, `pages/SsoCallback.tsx`, `api/auth.ts`)

The OIDC login is an optional second way in; the server contract (cookie, hand-off, account resolution, the `sso_error`
codes) lives in `.claude/docs/security.md` "SSO login (OIDC)" — this section is only the SPA half.

- **Options read:** `Login` fetches the public `GET /login/options` (`loginOptions()`, no JWT, a plain `useQuery` under
  `["loginOptions"]` with `retry: false`). `sso` non-null renders a full-width "Sign in with {label}" button and an "or"
  divider ABOVE the password form; a null answer or ANY failure simply hides them — the password form never waits for or
  depends on the read.
- **Start:** the button calls `startSsoLogin(location.state?.from)`: it saves `{pathname, search, hash}` under
  `sessionStorage` `toadie.sso.returnTo` (try/catch — blocked storage only loses the deep link; no `from` REMOVES a
  stale entry) and leaves the SPA with `window.location.assign(API_BASE + "/api/v1/login/sso/start")`, a top-level
  navigation the server 302s to the provider.
- **Return:** the callback ends at `/login/sso#code=<hand-off>`. `SsoCallback` (lazy, public, OUTSIDE `RequireAuth` and
  deliberately NOT inside `RedirectIfAuthed` — a signed-in browser finishing an attempt must still consume its one-time
  code) captures the fragment at first render, strips it from history at once, and calls `exchangeSsoCode(code)` ONCE (a
  ref survives StrictMode's second effect run — the code is single-use). The exchange rides the attempt cookie, never a
  JWT, and persists the ordinary `LoginResponse` through `persistSession` like `login()`, then `notifyAuthChange()`
  (which clears the query cache at the boundary) and a `replace` navigation to `takeSsoReturnLocation()` — reads and
  removes the saved location and passes it through `internalReturnLocation`, so only a root-relative app path survives
  (default `/`). Failures: 401 (and a missing code) "no longer valid", 429 "too many attempts", anything else generic,
  each with a Back to sign in link; the pending state is the named `LoadingBlock` status.
- **Error fragment:** the failure redirect `/login#sso_error=<cancelled|expired|failed|not_allowed>` is read ONCE on
  mount into a localized red Alert (`auth.ssoError.*`, allowlisted in `unusedKeys.test.ts`; an unknown code reads as
  `failed`) and the fragment is replaced away with the router `state` (the protected-route `from`) kept.
- **`hasPassword`:** `persistSession` stores `LoginResponse.hasPassword` under `toadie.auth.hasPassword` (cleared by
  `clearSession`; absent reads as true, so a session stored before this shipped keeps its menu item). `UserMenu` hides
  "Change password" when it is false. A direct visit to `/change-password` by such an account answers the server's 409
  `urn:toadie:password-not-set`, mapped to the `users.passwordNotSet` message by `ChangePassword`'s `conflict` key.
- **Sign out (2.34.0):** `logout()` (`api/auth.ts`) resolves the `endSessionUrl` of a `200 {endSessionUrl}` answer (an
  SSO session whose provider advertises an end-session endpoint) and `null` for the `204`, a failed/unreadable revoke, a
  non-`http(s)` value (`new URL` protocol allowlist — never `javascript:`/`data:`/relative), or a session another login
  replaced while the revoke was in flight; it still clears the session in every case and never throws. The URL carries
  the ID token: never store or log it. `UserMenu` does the existing clear/flag/notify and then EITHER the
  `navigate("/login")` (no URL) OR `persistSignedOutFlag()` + `window.location.assign(url)` (the provider ends its
  session and returns to `<origin>/login`). The "You've been signed out" banner survives that round trip through a
  `sessionStorage` flag (`toadie.signedOut`, try/catch like `toadie.sso.returnTo`): `consumeSignedOut()` reads the
  in-memory flag first; the stored flag carries the writing document's own random mark, and a page never consumes a flag
  carrying ITS mark — the SPA's own redirect to `/login` can render the Login page (more than once) before the
  navigation unloads it, and that transient page must not eat the flag — so only the document the provider returns to
  reads-and-removes it.
- **Users list:** an outline "SSO" badge next to the name on rows whose `sso` is true (an account linked to or created
  through the identity provider; an admin can still set it a password). Since 2.33.0 the row kebab of every OTHER
  SSO-linked user also offers **Unlink SSO identity** (`hooks/useUnlinkSso.ts`, the `useResetPassword` shape:
  `ConfirmActionModal` → `DELETE /users/{id}/sso` → toast + `["users"]` invalidation; a passwordless row
  (`!hasPassword`) shows the warning variant "nobody can sign in until this person signs in through SSO again or you set
  a password"; a 404 reads as "no linked SSO identity any more" and refreshes the list; a 409 (a passwordless ADMIN or
  MFA-enabled account, which never re-links by email) reads as "set a password first" — the hook maps it to
  `users.unlinkNeedsPassword`). The server's soft-deleted-row release has no UI by design — it is an API/runbook
  operation.

## User management (`pages/Users|CreateUser|EditUser|ChangePassword.tsx`)

Passwords are generated client-side (`utils/password.ts`) and revealed exactly once: the modal sets
`closeOnClickOutside={false} closeOnEscape={false}`, renders `components/RevealablePassword.tsx` (masked by default, eye
toggle, copy), and closing drops the plaintext from state for good — the server never returns it. The admin
Reset-password action reuses the same generate→PUT→reveal flow; the create page adds a client-only mailto onboarding
draft (CRLF bodies per RFC 6068). `NavLeaf.adminOnly` gates the Users nav item (the Shell filters by `isAdmin()`); the
pages `Navigate` non-admins away as the backstop.

## Feature flags (`pages/FeatureFlags.tsx`, `pages/UserFeatures.tsx`)

Lettuce's per-user flag surfaces, ported with the MFA feature: `hasFeature()` (`api/session.ts`, reading the
`toadie.auth.disabledFeatures` localStorage set — currently awaiting its first area-gating consumer; MFA gates only the
login flow server-side), the per-user editor at `/users/:id/features` (the Users table's Features button — a checkbox
per `Feature`, wholesale-replace PUT), and the ADMIN per-feature screen at `/feature-flags` (`adminOnly` nav leaf; state
filter + bulk enable/disable over every row matching the current filters behind a count-stating confirm —
`hooks/useBulkFeatureUpdate.ts` loops the same per-user wholesale PUTs client-side). Both queries key under
`["users", …]`. Mind the wholesale-replace semantics: a PUT whose disabled set omits `MFA` ENABLES it.
