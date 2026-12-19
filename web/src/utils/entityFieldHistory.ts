import { KEEP_FOCUS } from "./entityLinks";
import type { Blueprint } from "../api/blueprints";
import type { EntityVersionSummary } from "../api/entityVersions";
import { canonicalValueJson } from "./canonicalJson";
import type { Scalar, VersionContent } from "./entityVersionDiff";

// The pure model behind the field history of the entity Versions page (2.71.0): which field an
// address names, which fields the picker offers, and how one version's stored value is shown.
// Stored values are TEXT here, never links or Markdown.

const COLUMN_FIELDS = ["identifier", "title", "icon", "team"] as const;
const KEY_GROUPS = ["properties", "relations"] as const;
/** The server's own limit for the `<id>` of `properties.<id>` / `relations.<id>`. */
const MAX_FIELD_ID_LENGTH = 200;
/** A string above this many characters, or with a line break, is shown in a scrolling text block. */
const INLINE_TEXT_LIMIT = 200;
/** A list of scalars up to this long is shown member by member; anything else as canonical JSON text. */
const LIST_LIMIT = 100;

/**
 * The field a `field=` address value names, or null when it names none this page can read: one of the four envelope
 * fields, or `properties.` / `relations.` followed by a non-empty id of at most 200 characters without a NUL (the server's own
 * rule, so an address the server would refuse sends no request). The id is everything after the FIRST dot.
 */
export function parseFieldPath(raw: string | null): string | null {
  if (raw === null) return null;
  if ((COLUMN_FIELDS as readonly string[]).includes(raw)) return raw;
  const dot = raw.indexOf(".");
  if (dot < 1) return null;
  const id = raw.slice(dot + 1);
  const group = raw.slice(0, dot);
  if (!(KEY_GROUPS as readonly string[]).includes(group) || id === "" || id.length > MAX_FIELD_ID_LENGTH || id.includes("\u0000")) {
    return null;
  }
  return raw;
}

/** The `field` of a versions address: a readable field path, or null. */
export function fieldOf(params: URLSearchParams): string | null {
  return parseFieldPath(params.get("field"));
}

/** The `field` parameter is present but names nothing this page can read (so the page says so instead of silently ignoring it). */
export function hasUnreadableField(params: URLSearchParams): boolean {
  const raw = params.get("field");
  return raw !== null && raw !== "" && parseFieldPath(raw) === null;
}

export type FieldChoiceGroup = "basics" | "properties" | "relations" | "team";
export type FieldChoice = { path: string; group: FieldChoiceGroup };

/**
 * Every field the picker offers, in the comparison's own order: the envelope fields, the blueprint's declared properties and
 * relations (stored ones only — computed properties are never stored), then [extra] paths (a stored key the blueprint no longer
 * declares) and the chosen [selected] path when none of those holds it, so an address always names an option.
 */
export function fieldChoices(
  blueprint: Pick<Blueprint, "schema" | "relations">,
  extra: readonly string[],
  selected: string | null,
): FieldChoice[] {
  const choices: FieldChoice[] = [
    { path: "identifier", group: "basics" },
    { path: "title", group: "basics" },
    { path: "icon", group: "basics" },
    ...Object.keys(blueprint.schema.properties).map((id) => ({ path: `properties.${id}`, group: "properties" as const })),
    ...Object.keys(blueprint.relations).map((id) => ({ path: `relations.${id}`, group: "relations" as const })),
    { path: "team", group: "team" },
  ];
  const known = new Set(choices.map((c) => c.path));
  for (const path of [...extra].sort()) {
    if (known.has(path)) continue;
    known.add(path);
    choices.push({ path, group: path.startsWith("relations.") ? "relations" : "properties" });
  }
  if (selected !== null && !known.has(selected)) {
    choices.push({ path: selected, group: selected.startsWith("relations.") ? "relations" : selected === "team" ? "team" : "properties" });
  }
  return choices;
}

/** The navigation state of a click that asks for the Field history heading's focus (a link on a comparison row, or a pick). */
export const FIELD_HISTORY_FOCUS = { ...KEEP_FOCUS, focusFieldHistory: true } as const;

/** Whether a location's state carries [FIELD_HISTORY_FOCUS]. */
export function wantsFieldHistoryFocus(state: unknown): boolean {
  return typeof state === "object" && state !== null && (state as { focusFieldHistory?: unknown }).focusFieldHistory === true;
}

const own = (record: object, key: string): boolean => Object.hasOwn(record, key);

/** The `properties.<id>` / `relations.<id>` paths that [versions] store but the blueprint does not declare. */
export function undeclaredFieldPaths(
  blueprint: Pick<Blueprint, "schema" | "relations">,
  versions: readonly (VersionContent | undefined)[],
): string[] {
  const found = new Set<string>();
  for (const version of versions) {
    if (version === undefined) continue;
    for (const id of Object.keys(version.properties)) if (!own(blueprint.schema.properties, id)) found.add(`properties.${id}`);
    for (const id of Object.keys(version.relations)) if (!own(blueprint.relations, id)) found.add(`relations.${id}`);
  }
  return [...found];
}

/** How one version's value of the chosen field is shown. */
export type FieldValueView =
  | { kind: "absent" }
  | { kind: "omitted" }
  | { kind: "unreadable" }
  | { kind: "null" }
  | { kind: "scalar"; value: Scalar }
  | { kind: "text"; text: string }
  | { kind: "list"; entries: Scalar[] }
  | { kind: "json"; text: string };

function isScalar(value: unknown): value is Scalar {
  return typeof value === "string" || typeof value === "number" || typeof value === "boolean";
}

/** The shape of one version's field value, decided from what the server sent (never from the blueprint). */
export function fieldValueView(
  row: Pick<EntityVersionSummary, "fieldPresent" | "fieldValue" | "fieldValueOmitted" | "fieldUnreadable">,
): FieldValueView {
  if (row.fieldUnreadable === true) return { kind: "unreadable" };
  if (row.fieldValueOmitted === true) return { kind: "omitted" };
  if (row.fieldPresent !== true) return { kind: "absent" };
  const value = row.fieldValue;
  if (value === null) return { kind: "null" };
  if (value === undefined) return { kind: "absent" };
  if (typeof value === "string") {
    return value.includes("\n") || value.length > INLINE_TEXT_LIMIT ? { kind: "text", text: value } : { kind: "scalar", value };
  }
  if (isScalar(value)) return { kind: "scalar", value };
  if (Array.isArray(value) && value.length <= LIST_LIMIT && value.every(isScalar)) return { kind: "list", entries: value };
  return { kind: "json", text: canonicalValueJson(value) };
}

/**
 * How many of the stored versions changed the field, how many there are, and for how many the answer is unknown because that version
 * or the one before it cannot be read. `rows` are newest first; the oldest has nothing to be compared with, so it is in neither count.
 */
export function fieldChangeCounts(rows: readonly Pick<EntityVersionSummary, "fieldChanged">[]): {
  changed: number;
  total: number;
  unknown: number;
} {
  return {
    changed: rows.filter((row) => row.fieldChanged === true).length,
    total: rows.length,
    unknown: rows.slice(0, -1).filter((row) => row.fieldChanged === undefined).length,
  };
}
