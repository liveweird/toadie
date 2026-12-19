import type { EntityErrorsReport } from "../api/entities";
import type { components } from "../api/schema";

type EntityFindingCode = components["schemas"]["EntityFindingCode"];

/**
 * The Port-world Errors report's pill classes (v2.5.0, five since 2.9.1, plus the conversion-mapping class) — over the report's
 * `EntityFindingCode` findings (entity AND blueprint rows share the same code vocabulary) plus
 * one class for every saved-query row, which carries `QueryDiagnostic`s instead: `stale` is the
 * 19 codes every strict entity save already enforces (HARD on the entity's next save); `source`
 * (2.9.1) is the opposite kind of report-only class — an entity's missing `sourceUrl`, never a
 * save blocker, the catalog Errors report's own `source` class one level down; the remaining
 * three are report-only and soft (HARD would be misleading for something that never blocks a
 * save); `mappings` is one class for every stored conversion-mapping row, whose blocking
 * findings and report-only drift (`MappingFinding`/`MappingDrift`, a vocabulary disjoint from
 * `EntityFindingCode`) all count toward it; `rules` (2.39.0) is one class for every ADR rule
 * whose scope carries a health code — one row, one finding, report-only (the server sends none
 * while ADR conformance is off); `checks` (2.46.0) is every `CHECK_MATCHED` finding — an entity returned by an ADMIN-marked
 * check query, named after the query in the finding's `field`, report-only (a check's own evaluation refusals ride its saved-query
 * row and count toward `queries`, like every saved-query diagnostic); `repository` (2.68.0) is every `REPOSITORY_SHARED` finding — an
 * entity whose canonical repository address another entity holds, report-only and sent only while ADR conformance is on (the chip
 * is hidden otherwise, like `rules`). See `.claude/docs/port-data-model.md` "Computed-property health" and
 * `getEntityErrors`'s own OpenAPI description for the full rule table.
 */
export const ENTITY_ERROR_CLASSES = [
  "stale",
  "ownership",
  "queries",
  "computed",
  "source",
  "mappings",
  "rules",
  "checks",
  "repository",
] as const;

export type EntityErrorClass = (typeof ENTITY_ERROR_CLASSES)[number];

/** The classes that existed before 2.68.0: what a stored class list with no record of the classes it knew is taken to have known. */
const CLASSES_BEFORE_2_68: readonly string[] = ENTITY_ERROR_CLASSES.filter((c) => c !== "repository");

/**
 * The classes to SHOW, given the stored shown list and the classes it was written knowing (`null` = no record, so the list predates
 * the record and knew every class that existed before 2.68.0). A class the list did not know yet is shown, so a chip added by a later
 * release is never silently off for a user who once toggled any chip; a class the list knew and left out stays hidden.
 */
export function effectiveEntityErrorClasses(shown: readonly string[], known: readonly string[] | null): string[] {
  const knew = new Set(known ?? CLASSES_BEFORE_2_68);
  return [...shown, ...ENTITY_ERROR_CLASSES.filter((c) => !knew.has(c) && !shown.includes(c))];
}

const OWNERSHIP_CODES = new Set<EntityFindingCode>(["OWNERSHIP_UNRESOLVED", "OWNERSHIP_PATH_STALE"]);
const COMPUTED_CODES = new Set<EntityFindingCode>([
  "MIRROR_PATH_STALE",
  "AGGREGATION_PATH_STALE",
  "AGGREGATION_PROPERTY_STALE",
  "CALCULATION_COMPILE_FAILED",
  "CALCULATION_QUARANTINED",
]);

/** Every other `EntityFindingCode` (the 19 existing strict-save codes) is class `stale`. */
export function classOfEntityCode(code: EntityFindingCode): EntityErrorClass {
  if (OWNERSHIP_CODES.has(code)) return "ownership";
  if (COMPUTED_CODES.has(code)) return "computed";
  if (code === "SOURCE_MISSING") return "source";
  // A default of `stale` would paint a report-only finding red (the HARD colour), so the code is named.
  if (code === "CHECK_MATCHED") return "checks";
  if (code === "REPOSITORY_SHARED") return "repository";
  return "stale";
}

/**
 * The report's badge colour, the app-wide vocabulary restated: red = HARD on the entity's next
 * save (`stale`), orange = every other report-only class (`ownership`, `queries`, `computed`, `checks`, `repository`) —
 * a soft finding that never blocks a save, gray = `source` — an optional reference's absence,
 * not a defect (the catalog Errors report's own `colorOfStatus` vocabulary for `SOURCE_MISSING`).
 */
export function colorOfEntityClass(entityClass: EntityErrorClass): string {
  if (entityClass === "stale") return "red";
  if (entityClass === "source") return "gray";
  return "orange";
}

/**
 * Findings/diagnostics per class over the UNFILTERED report — the counts on the class chips.
 * Entity and blueprint findings are classified by `classOfEntityCode`; every saved-query row's
 * diagnostics count as `queries` regardless of their own `QueryDiagnostic` code (that
 * vocabulary is disjoint from `EntityFindingCode`, and every diagnostic on a reported row is a
 * broken-query defect by definition).
 */
export function countByEntityClass(report: EntityErrorsReport): Record<EntityErrorClass, number> {
  const counts = Object.fromEntries(ENTITY_ERROR_CLASSES.map((c) => [c, 0])) as Record<
    EntityErrorClass,
    number
  >;
  for (const row of report.entities) {
    for (const finding of row.findings) counts[classOfEntityCode(finding.code)] += 1;
  }
  for (const row of report.blueprints) {
    for (const finding of row.findings) counts[classOfEntityCode(finding.code)] += 1;
  }
  for (const row of report.savedQueries) counts.queries += row.diagnostics.length;
  for (const row of report.mappings) counts.mappings += row.findings.length + row.drift.length;
  counts.rules += report.rules.length;
  return counts;
}
