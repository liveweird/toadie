import type { Blueprint } from "../api/blueprints";
import type { EntityVersion } from "../api/entityVersions";
import { canonicalValueJson } from "./canonicalJson";
import { canonicalEntityDocumentJson } from "./entitySync";
import { diffLines, type YamlDiff } from "./yamlDiff";

// The comparison model of the entity Versions page (2.70.0): two stored versions in, a list of
// field rows out, each already decided as to WHAT changed and HOW it is shown, so the components
// only render. Driven by the SHAPE of the stored values — the blueprint supplies only the order,
// the text hint (document formats, `spec`) and "declared or not" — which is what keeps an old
// version readable after the blueprint changed. Stored values are TEXT here, never links.

/** What a version stores of an entity (never `sourceUrl`, never computed values). */
export type VersionContent = Pick<EntityVersion, "identifier" | "title" | "icon" | "team" | "properties" | "relations">;

/** The blueprint facts the comparison needs. */
export type VersionBlueprint = Pick<Blueprint, "schema" | "relations">;

export type FieldGroup = "basics" | "properties" | "relations" | "team";
export type FieldStatus = "added" | "removed" | "changed" | "unchanged";
export type Scalar = string | number | boolean;
/** One member of a list; `marked` = only on this side (removed from the older, added in the newer). */
export type ListEntry = { value: Scalar; marked: boolean };

/** How a field's value is shown. `before`/`after` are absent on the side where the field is not set. */
export type FieldPresentation =
  | { kind: "scalar"; before?: Scalar; after?: Scalar }
  | { kind: "text"; before?: string; after?: string; diff?: YamlDiff }
  | { kind: "list"; before?: ListEntry[]; after?: ListEntry[]; reorderOnly: boolean }
  | { kind: "json"; before?: string; after?: string; diff?: YamlDiff };

export type FieldDiff = {
  /** The wire path: `identifier`, `title`, `icon`, `team`, `properties.<id>`, `relations.<id>`. */
  path: string;
  group: FieldGroup;
  /** The property or relation id (the path's tail), else the path itself. */
  id: string;
  /** False for a stored key the blueprint no longer declares. */
  declared: boolean;
  status: FieldStatus;
  /** The two sides hold the same values written differently (a string and a one-item list). */
  reshaped: boolean;
  /** The two sides differ only in spaces at the edges or in line endings, so they look alike on screen. */
  whitespaceOnly: boolean;
  presentation: FieldPresentation;
};

export type VersionComparison = {
  fields: FieldDiff[];
  counts: Record<FieldStatus, number>;
};

/** A single-line string up to this long is compared as one value; anything else as lines. */
const SCALAR_TEXT_LIMIT = 200;
/** A list of scalars longer than this is compared as JSON text. */
const LIST_LIMIT = 100;
const TEXT_FORMATS = new Set(["yaml", "markdown", "proto"]);

type Side = { present: false } | { present: true; value: unknown };
type Kind = "scalar" | "text" | "list" | "json";

function isScalar(value: unknown): value is Scalar {
  return typeof value === "string" || typeof value === "number" || typeof value === "boolean";
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** JSON value equality: object key order is irrelevant, array order and a value's type are significant. */
function jsonEqual(a: unknown, b: unknown): boolean {
  if (a === b) return true;
  if (Array.isArray(a)) return Array.isArray(b) && a.length === b.length && a.every((v, i) => jsonEqual(v, b[i]));
  if (isObject(a) && isObject(b)) {
    const keys = Object.keys(a);
    return keys.length === Object.keys(b).length && keys.every((k) => Object.hasOwn(b, k) && jsonEqual(a[k], b[k]));
  }
  return false;
}

/** An own member only: a property id such as `constructor` or `__proto__` must never read an inherited value. */
function own<T>(record: Record<string, T>, key: string): T | undefined {
  return Object.hasOwn(record, key) ? record[key] : undefined;
}

function sideOf(value: unknown): Side {
  // Only absent and null are "not set"; [], "", {}, false and 0 are values.
  return value === undefined || value === null ? { present: false } : { present: true, value };
}

/** The kind of one side on its own. `textHint`: the blueprint says this property holds document text. */
function kindOf(value: unknown, textHint: boolean): Kind {
  if (typeof value === "string") {
    return textHint || value.includes("\n") || value.length > SCALAR_TEXT_LIMIT ? "text" : "scalar";
  }
  if (isScalar(value)) return "scalar";
  if (Array.isArray(value) && value.length <= LIST_LIMIT && value.every(isScalar)) return "list";
  return "json";
}

/** The kind both sides share, else `json` (different shapes compare as canonical JSON text). */
function sharedKind(before: unknown, after: unknown, textHint: boolean): Kind {
  const a = kindOf(before, textHint);
  const b = kindOf(after, textHint);
  if (a === b) {
    // Two scalars of different types (the text "1" and the number 1) must not read as equal values.
    return a === "scalar" && typeof before !== typeof after ? "json" : a;
  }
  return (a === "text" || a === "scalar") && (b === "text" || b === "scalar") && typeof before === "string" && typeof after === "string"
    ? "text"
    : "json";
}

const entryKey = (value: Scalar): string => `${typeof value}:${String(value)}`;

/** Marks the members of [own] that [other] does not hold (a multiset comparison: a duplicate counts). */
function markAgainst(own: readonly Scalar[], other: readonly Scalar[]): ListEntry[] {
  const remaining = new Map<string, number>();
  for (const value of other) remaining.set(entryKey(value), (remaining.get(entryKey(value)) ?? 0) + 1);
  return own.map((value) => {
    const left = remaining.get(entryKey(value)) ?? 0;
    if (left > 0) {
      remaining.set(entryKey(value), left - 1);
      return { value, marked: false };
    }
    return { value, marked: true };
  });
}

const unmarked = (values: readonly Scalar[]): ListEntry[] => values.map((value) => ({ value, marked: false }));

function asList(value: unknown): Scalar[] {
  return Array.isArray(value) ? (value as Scalar[]) : [value as Scalar];
}

function jsonText(value: unknown): string {
  return canonicalValueJson(value);
}

function presentOne(side: Extract<Side, { present: true }>, textHint: boolean, which: "before" | "after"): FieldPresentation {
  const value = side.value;
  switch (kindOf(value, textHint)) {
    case "scalar":
      return { kind: "scalar", [which]: value as Scalar };
    case "text":
      return { kind: "text", [which]: value as string };
    case "list":
      return { kind: "list", [which]: unmarked(value as Scalar[]), reorderOnly: false };
    default:
      return { kind: "json", [which]: jsonText(value) };
  }
}

/** A string as the eye reads it: one line ending, no spaces or tabs around it. */
function looksLike(value: string): string {
  return value.replace(/\r\n?/g, "\n").trim();
}

const looksLikeEntry = (value: Scalar): string => (typeof value === "string" ? `s:${looksLike(value)}` : entryKey(value));

function looksAlike(left: unknown, right: unknown, kind: Kind): boolean {
  if (kind === "scalar" || kind === "text") {
    return typeof left === "string" && typeof right === "string" && left !== right && looksLike(left) === looksLike(right);
  }
  if (kind === "list" && Array.isArray(left) && Array.isArray(right) && !jsonEqual(left, right)) {
    const sameMembers = (a: readonly string[], b: readonly string[]) => a.length === b.length && a.every((v, i) => v === b[i]);
    const exact = (values: Scalar[]) => values.map(entryKey).sort();
    // A pure reorder has its own note; this one is for members that differ only where the eye cannot see.
    if (sameMembers(exact(left as Scalar[]), exact(right as Scalar[]))) return false;
    return sameMembers((left as Scalar[]).map(looksLikeEntry).sort(), (right as Scalar[]).map(looksLikeEntry).sort());
  }
  return false;
}

type Pair = { presentation: FieldPresentation; reshaped: boolean; whitespaceOnly: boolean };

function presentPair(before: unknown, after: unknown, textHint: boolean, lenient: boolean): Pair {
  // Team and relations: a string beside a list is the same shape written two ways (a `many` flip, a one-item team).
  const reshapedPair = lenient && (typeof before === "string") !== (typeof after === "string") && (Array.isArray(before) || Array.isArray(after));
  const [left, right] = reshapedPair ? [asList(before), asList(after)] : [before, after];
  // The note only says "same value" when it is: a string and a list that also differ in members is just a change.
  const reshaped = reshapedPair && jsonEqual(left, right);
  const kind = reshapedPair ? "list" : sharedKind(left, right, textHint);
  const whitespaceOnly = looksAlike(left, right, kind);
  switch (kind) {
    case "scalar":
      return { presentation: { kind: "scalar", before: left as Scalar, after: right as Scalar }, reshaped, whitespaceOnly };
    case "text":
      return {
        presentation: { kind: "text", before: left as string, after: right as string, diff: diffLines(left as string, right as string) },
        reshaped,
        whitespaceOnly,
      };
    case "list": {
      const a = left as Scalar[];
      const b = right as Scalar[];
      const beforeEntries = markAgainst(a, b);
      const afterEntries = markAgainst(b, a);
      const reorderOnly = !beforeEntries.some((e) => e.marked) && !afterEntries.some((e) => e.marked);
      return { presentation: { kind: "list", before: beforeEntries, after: afterEntries, reorderOnly }, reshaped, whitespaceOnly };
    }
    default: {
      const a = jsonText(left);
      const b = jsonText(right);
      return { presentation: { kind: "json", before: a, after: b, diff: diffLines(a, b) }, reshaped, whitespaceOnly };
    }
  }
}

function unchangedPresentation(value: unknown, textHint: boolean): FieldPresentation {
  const side: Extract<Side, { present: true }> = { present: true, value };
  const one = presentOne(side, textHint, "after");
  // Both columns hold the same value; the Versions page shows the newer one.
  switch (one.kind) {
    case "scalar":
      return { kind: "scalar", before: one.after, after: one.after };
    case "text":
      return { kind: "text", before: one.after, after: one.after };
    case "list":
      return { kind: "list", before: one.after, after: one.after, reorderOnly: false };
    default:
      return { kind: "json", before: one.after, after: one.after };
  }
}

type FieldSpec = {
  path: string;
  group: FieldGroup;
  id: string;
  declared: boolean;
  textHint: boolean;
  /** Team and relations: a string and a one-item list are the same value written differently. */
  lenient: boolean;
  before: unknown;
  after: unknown;
};

function diffField(field: FieldSpec): FieldDiff | null {
  const before = sideOf(field.before);
  const after = sideOf(field.after);
  const base = { path: field.path, group: field.group, id: field.id, declared: field.declared };
  if (!before.present && !after.present) return null;
  if (!before.present && after.present) {
    return { ...base, status: "added", reshaped: false, whitespaceOnly: false, presentation: presentOne(after, field.textHint, "after") };
  }
  if (before.present && !after.present) {
    return { ...base, status: "removed", reshaped: false, whitespaceOnly: false, presentation: presentOne(before, field.textHint, "before") };
  }
  if (before.present && after.present) {
    if (jsonEqual(before.value, after.value)) {
      return { ...base, status: "unchanged", reshaped: false, whitespaceOnly: false, presentation: unchangedPresentation(after.value, field.textHint) };
    }
    const { presentation, reshaped, whitespaceOnly } = presentPair(before.value, after.value, field.textHint, field.lenient);
    return { ...base, status: "changed", reshaped, whitespaceOnly, presentation };
  }
  return null;
}

/** The blueprint's own ids first, in its order, then the stored keys it does not declare, alphabetically. */
function orderedIds(declared: readonly string[], ...stored: Record<string, unknown>[]): { id: string; declared: boolean }[] {
  const known = new Set(declared);
  const extra = [...new Set(stored.flatMap((s) => Object.keys(s)))].filter((id) => !known.has(id)).sort();
  return [...declared.map((id) => ({ id, declared: true })), ...extra.map((id) => ({ id, declared: false }))];
}

function textHintOf(blueprint: VersionBlueprint, id: string): boolean {
  const definition = own(blueprint.schema.properties, id);
  if (definition === undefined) return false;
  return (definition.format !== undefined && TEXT_FORMATS.has(definition.format)) || definition.spec !== undefined;
}

/**
 * Compares two stored versions field by field. Groups come in the order Basics, Properties,
 * Relations, Team; a field unset on both sides has no row. Equality is JSON value equality, so a
 * key order the server rewrote is no change, and a version the server counted as a change
 * normally shows at least one changed field. It can still show none when the page cannot tell
 * the two values apart (1 and 1.0 once parsed, an empty value and a missing one); the page says so.
 */
export function diffVersions(before: VersionContent, after: VersionContent, blueprint: VersionBlueprint): VersionComparison {
  const specs: FieldSpec[] = [];
  const envelope = { declared: true, textHint: false, lenient: false } as const;
  for (const id of ["identifier", "title", "icon"] as const) {
    specs.push({ ...envelope, path: id, group: "basics", id, before: before[id], after: after[id] });
  }
  for (const { id, declared } of orderedIds(Object.keys(blueprint.schema.properties), before.properties, after.properties)) {
    specs.push({
      path: `properties.${id}`,
      group: "properties",
      id,
      declared,
      textHint: textHintOf(blueprint, id),
      lenient: false,
      before: own(before.properties, id),
      after: own(after.properties, id),
    });
  }
  for (const { id, declared } of orderedIds(Object.keys(blueprint.relations), before.relations, after.relations)) {
    specs.push({
      path: `relations.${id}`,
      group: "relations",
      id,
      declared,
      textHint: false,
      lenient: true,
      before: own(before.relations, id),
      after: own(after.relations, id),
    });
  }
  specs.push({ ...envelope, path: "team", group: "team", id: "team", lenient: true, before: before.team, after: after.team });

  const fields = specs.map(diffField).filter((f): f is FieldDiff => f !== null);
  const counts: Record<FieldStatus, number> = { added: 0, removed: 0, changed: 0, unchanged: 0 };
  for (const field of fields) counts[field.status] += 1;
  return { fields, counts };
}

/** One version's own fields, in the comparison's order (every row `unchanged`, both sides the same value). */
export function describeVersion(version: VersionContent, blueprint: VersionBlueprint): FieldDiff[] {
  return diffVersions(version, version, blueprint).fields;
}

/** The whole entity as canonical JSON (keys sorted, 2 spaces) for the JSON view, in the order the entity document uses. */
export function versionDocumentJson(version: VersionContent): string {
  const doc: Record<string, unknown> = { identifier: version.identifier, title: version.title };
  if (version.icon !== undefined) doc.icon = version.icon;
  if (version.team !== undefined) doc.team = version.team;
  doc.properties = version.properties;
  doc.relations = version.relations;
  return canonicalEntityDocumentJson(doc);
}
