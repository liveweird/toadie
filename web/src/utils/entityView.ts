import type { Entity } from "../api/entities";
import type { PropertyDefinitionWire } from "./entityForm";
import { httpLink } from "./conformance";
import { referenceTargetOf, TEAM_BLUEPRINT } from "./systemBlueprints";
import { isFilledProperty } from "./tiers";

// Pure shaping for the read-only entity page (2.44.0): what kind of thing a stored property value
// is, decided from its blueprint definition, so the components only render. A stored value
// becomes an href ONLY through `httpLink` (a `format: url` value can be a `javascript:` URI — the
// server checks only that it is absolute), and anything it refuses stays plain text.

/** One external address of a `url` / `labeled-url` value: the text to show and, only when `httpLink` accepts it, the link. */
export type ExternalItem = { text: string; link: { href: string; host: string } | null };

export type PropertyDisplay =
  | { kind: "unset" }
  | { kind: "links"; items: ExternalItem[] }
  | { kind: "teams"; values: string[] }
  | { kind: "code"; text: string }
  /** Anything else, rendered by `EntityComputedValue`; `colors` is the property's `enumColors`. */
  | { kind: "plain"; value: unknown; colors?: Record<string, string> };

const CODE_FORMATS = new Set(["yaml", "markdown", "proto"]);

function asString(value: unknown): string | null {
  return typeof value === "string" ? value : null;
}

function externalItem(url: string, displayText?: string): ExternalItem {
  const link = httpLink(url);
  // The accepted link shows the parser's normalised form (an invisible character percent-encoded); a refused value shows as written.
  return { text: displayText?.trim() || link?.href || url, link };
}

function labeledUrl(value: unknown): ExternalItem | null {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return null;
  const { url, displayText } = value as { url?: unknown; displayText?: unknown };
  const address = asString(url);
  if (address === null) return null;
  return externalItem(address, asString(displayText) ?? undefined);
}

function stringList(value: unknown): string[] | null {
  return Array.isArray(value) && value.every((entry) => typeof entry === "string") ? (value as string[]) : null;
}

/** Decides how one stored value of [definition] is displayed. A value of an unexpected shape falls back to `plain`. */
export function propertyDisplay(value: unknown, definition: PropertyDefinitionWire): PropertyDisplay {
  if (!isFilledProperty(value)) return { kind: "unset" };
  const colors = definition.enumColors;
  switch (definition.type) {
    case "string": {
      const text = asString(value);
      if (text === null) break;
      if (definition.format === "url") return { kind: "links", items: [externalItem(text)] };
      if (referenceTargetOf(definition.format) === TEAM_BLUEPRINT) return { kind: "teams", values: [text] };
      if (definition.format !== undefined && CODE_FORMATS.has(definition.format)) return { kind: "code", text };
      break;
    }
    case "array": {
      const list = stringList(value);
      if (list === null) break;
      if (definition.items?.format === "url") return { kind: "links", items: list.map((entry) => externalItem(entry)) };
      if (referenceTargetOf(definition.items?.format) === TEAM_BLUEPRINT) return { kind: "teams", values: list };
      break;
    }
    case "object": {
      if (definition.format !== "labeled-url") break;
      const item = labeledUrl(value);
      if (item !== null) return { kind: "links", items: [item] };
      break;
    }
    default:
      break;
  }
  return { kind: "plain", value, colors };
}

/** A relation's stored value as a list of target identifiers (a single relation holds one string, a `many` one an array, an unset one nothing). */
export function relationValuesOf(entity: Pick<Entity, "relations">, id: string): string[] {
  const value = (entity.relations as Record<string, unknown> | undefined)?.[id];
  if (typeof value === "string") return value === "" ? [] : [value];
  return Array.isArray(value) ? value.filter((entry): entry is string => typeof entry === "string" && entry !== "") : [];
}

/** A stored property key the blueprint's schema no longer declares and that is not a computed id. */
export function unknownPropertyIds(
  entity: Pick<Entity, "properties">,
  schemaIds: readonly string[],
  computedIds: ReadonlySet<string>,
): string[] {
  return Object.keys(entity.properties ?? {}).filter((id) => !schemaIds.includes(id) && !computedIds.has(id));
}

/** How a value is shown in dimmed plain text — a field carrying a finding never renders a link. */
export function plainValueText(value: unknown): string {
  if (typeof value === "string") return value;
  return JSON.stringify(value) ?? "";
}
