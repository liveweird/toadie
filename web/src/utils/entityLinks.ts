// The entity link builders — the ONE place the /entities route family is spelled out (the
// catalogFileLinks/blueprintLinks rule). Every surface that links to these screens goes
// through these instead of hand-assembling URLs.

export const entitiesBasePath = "/entities";

/** The list, optionally scoped to a blueprint (`?blueprint=<encoded identifier>`). */
export function entitiesPath(blueprint?: string): string {
  const trimmed = blueprint?.trim();
  return trimmed ? `${entitiesBasePath}?blueprint=${encodeURIComponent(trimmed)}` : entitiesBasePath;
}

export function newEntityPath(blueprint: string): string {
  return `${entitiesBasePath}/new?blueprint=${encodeURIComponent(blueprint.trim())}`;
}

export function editEntityPath(id: number): string {
  return `${entitiesBasePath}/${id}/edit`;
}

/** The editor filled with an old version's values, nothing saved yet (2.78.0): the editor's own address plus `?restore=<version>`. */
export function editEntityFromVersionPath(id: number, version: number): string {
  return `${editEntityPath(id)}?restore=${version}`;
}

// -- The entity page's address (2.44.0) -----------------------------------------------------
// Built from the entity's IDENTITY (blueprint + identifier), never its numeric id, so a link
// survives delete + re-import and means the same entity on another instance. Both address
// forms are public and never renamed (`.claude/docs/web/entities.md` "Entity page address"): the readable path
// `/entities/<blueprint>/<identifier>`, and `/entities/view?blueprint=…&identifier=…` for the
// identities a path cannot carry. `/entities/:id/edit` stays the editor and Hammurabi's address.

const entityViewBasePath = `${entitiesBasePath}/view`;

/** `encodeURIComponent` plus the five characters it leaves bare (`!'()*`), so a pasted link survives chat clients and Markdown. */
function encodeAddressPart(value: string): string {
  return encodeURIComponent(value).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);
}

/** The identifier as written in the address — a trailing dot is `%2E`, so a dev-server hard reload never reads it as a file extension. */
function encodeIdentifier(value: string): string {
  const encoded = encodeAddressPart(value);
  return encoded.endsWith(".") ? `${encoded.slice(0, -1)}%2E` : encoded;
}

/** Whether a path segment would be re-read by a browser or a proxy (`.`/`..` dot segments, either slash). */
function pathCannotCarry(part: string): boolean {
  return part === "." || part === ".." || part.includes("/") || part.includes("\\");
}

/**
 * The entity's page: `/entities/<blueprint>/<identifier>` (each part encoded), or — when the
 * path form would be ambiguous or unsafe: a part that is a dot segment or holds a slash or
 * backslash, or the identifier `edit` (any case, which the `:id/edit` route would take) — the
 * query form `/entities/view?blueprint=…&identifier=…`. Never a `%2F` in a path.
 */
export function entityViewPath(blueprint: string, identifier: string): string {
  const b = encodeAddressPart(blueprint);
  const i = encodeIdentifier(identifier);
  if (pathCannotCarry(blueprint) || pathCannotCarry(identifier) || identifier.toLowerCase() === "edit") {
    return `${entityViewBasePath}?blueprint=${b}&identifier=${i}`;
  }
  return `${entitiesBasePath}/${b}/${i}`;
}

/** The absolute address to paste elsewhere: this origin plus [entityViewPath]. */
export function entityViewUrl(blueprint: string, identifier: string): string {
  return `${window.location.origin}${entityViewPath(blueprint, identifier)}`;
}

// -- The versions page's address (2.70.0) ---------------------------------------------------
// `/entities/versions?blueprint=<b>&identifier=<i>[&from=<n>][&to=<m>][&field=<path>]` — ONE query form that
// carries every identity (a path form would need the same fallback for slashes, dot segments and
// the identifier `edit`). Two segments, so it can collide with neither `/entities/:id/edit` nor
// the entity page's `/entities/<blueprint>/<identifier>` (both three). `from`/`to` name stored
// version numbers; neither means the newest against the one before it.

const entityVersionsBasePath = `${entitiesBasePath}/versions`;

/**
 * The two version numbers a versions address may carry (anything that is not a positive whole number is left out), and, since 2.71.0,
 * the `field` whose history the page shows (`identifier`, `title`, `icon`, `team`, `properties.<id>` or `relations.<id>`; written
 * as given, an empty one is left out).
 */
export type EntityVersionsRange = { from?: number | null; to?: number | null; field?: string | null };

function isVersionNumber(value: number | null | undefined): value is number {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 1;
}

export function entityVersionsPath(blueprint: string, identifier: string, range: EntityVersionsRange = {}): string {
  let path = `${entityVersionsBasePath}?blueprint=${encodeAddressPart(blueprint)}&identifier=${encodeIdentifier(identifier)}`;
  if (isVersionNumber(range.from)) path += `&from=${range.from}`;
  if (isVersionNumber(range.to)) path += `&to=${range.to}`;
  if (typeof range.field === "string" && range.field !== "") path += `&field=${encodeIdentifier(range.field)}`;
  return path;
}

/**
 * Navigation state for a change of a versions address whose caller places focus itself (a delete moves it to the timeline).
 * The comparison's heading then leaves focus alone: React Router commits a navigation later than the caller's own `focus()`
 * on a slow machine, so without it the heading would take focus away again.
 */
export const KEEP_FOCUS = { keepFocus: true } as const;

/** Whether a location's state carries [KEEP_FOCUS]. */
export function keepsFocus(state: unknown): boolean {
  return typeof state === "object" && state !== null && (state as { keepFocus?: unknown }).keepFocus === true;
}

/** The absolute address to paste elsewhere: this origin plus [entityVersionsPath]. */
export function entityVersionsUrl(blueprint: string, identifier: string, range: EntityVersionsRange = {}): string {
  return `${window.location.origin}${entityVersionsPath(blueprint, identifier, range)}`;
}

// The Entity graph/hierarchy pages (Port migration phase 3, v1.25.0) — leaves after Entities.
export const entityGraphPath = "/entity-graph";
export const entityHierarchyPath = "/entity-hierarchy";
export const entityMatrixPath = "/entity-matrix";

/** The bulk-change page (2.38.0): one blueprint's entities, a field changed across a selection.
 *  Carries the entry surface's blueprint / search / team / review-status scope as `?blueprint=&q=&team=&reviewStatus=`. */
const entityBulkChangeBasePath = `${entitiesBasePath}/bulk-change`;

export function entityBulkChangePath(
  scope: { blueprint?: string | null; q?: string | null; team?: string | null; reviewStatus?: string | null } = {},
): string {
  const params = new URLSearchParams();
  const blueprint = scope.blueprint?.trim();
  const q = scope.q?.trim();
  const team = scope.team?.trim();
  const reviewStatus = scope.reviewStatus?.trim();
  if (blueprint) params.set("blueprint", blueprint);
  if (q) params.set("q", q);
  if (team) params.set("team", team);
  if (reviewStatus) params.set("reviewStatus", reviewStatus);
  const query = params.toString();
  return query ? `${entityBulkChangeBasePath}?${query}` : entityBulkChangeBasePath;
}
