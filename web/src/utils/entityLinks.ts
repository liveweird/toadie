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

// -- The entity page's address (2.44.0) -----------------------------------------------------
// Built from the entity's IDENTITY (blueprint + identifier), never its numeric id, so a link
// survives delete + re-import and means the same entity on another instance. Both address
// forms are public and never renamed (`web/CLAUDE.md` "Entity page address"): the readable path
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

// The Entity graph/hierarchy pages (Port migration phase 3, v1.25.0) — leaves after Entities.
export const entityGraphPath = "/entity-graph";
export const entityHierarchyPath = "/entity-hierarchy";
export const entityMatrixPath = "/entity-matrix";

/** The bulk-change page (2.38.0): one blueprint's entities, a field changed across a selection.
 *  Carries the entry surface's blueprint / search / team scope as `?blueprint=&q=&team=`. */
const entityBulkChangeBasePath = `${entitiesBasePath}/bulk-change`;

export function entityBulkChangePath(scope: { blueprint?: string | null; q?: string | null; team?: string | null } = {}): string {
  const params = new URLSearchParams();
  const blueprint = scope.blueprint?.trim();
  const q = scope.q?.trim();
  const team = scope.team?.trim();
  if (blueprint) params.set("blueprint", blueprint);
  if (q) params.set("q", q);
  if (team) params.set("team", team);
  const query = params.toString();
  return query ? `${entityBulkChangeBasePath}?${query}` : entityBulkChangeBasePath;
}
