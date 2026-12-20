import type { EntityVersionSummary } from "../api/entityVersions";

// The pure model behind the entity Versions page (2.70.0): which two versions an address names,
// and what the timeline's rows are once the gaps are accounted for. The server never renumbers
// and never reuses a number, so a hole between two stored numbers can only be an administrator's
// deletion, and a missing start is the retention window (or a deleted first version).

/** The Entity version number as a positive 32-bit whole number, else null (a malformed value is ignored without a request). */
function parseVersionParam(raw: string | null): number | null {
  if (raw === null || !/^[1-9]\d{0,9}$/.test(raw)) return null;
  const value = Number(raw);
  return value <= 2_147_483_647 ? value : null;
}

/** The `from`/`to` of a versions address. */
export type VersionRange = { from: number | null; to: number | null };

export function versionRangeOf(params: URLSearchParams): VersionRange {
  return { from: parseVersionParam(params.get("from")), to: parseVersionParam(params.get("to")) };
}

/** The version the editor's address asks to start from (`?restore=`, 2.78.0). */
export function restoredVersionOf(params: URLSearchParams): number | null {
  return parseVersionParam(params.get("restore"));
}

/** The pair a comparison shows: `older` is null when nothing earlier is stored; `missing` lists requested numbers that are not stored. */
export type ResolvedComparison = { older: number | null; newer: number | null; missing: number[] };

/**
 * Which two stored versions an address names.
 *
 * - neither number: the newest against the one before it
 * - `to` alone: that version against the one before it (what the History link of 2.71.0 sends)
 * - `from` alone: that version against the newest
 * - both: that pair, swapped when reversed; equal numbers read as `to` alone
 *
 * "The one before" is the next OLDER STORED version, so a gap is skipped. A requested number that is
 * not stored is reported in `missing` and replaced by the default for its side, so the page still shows
 * something to compare.
 */
export function resolveComparison(stored: readonly number[], range: VersionRange): ResolvedComparison {
  const ascending = [...stored].sort((a, b) => a - b);
  const current = ascending.at(-1);
  if (current === undefined) {
    return { older: null, newer: null, missing: [range.from, range.to].filter((n): n is number => n !== null) };
  }
  const has = (n: number) => ascending.includes(n);
  const before = (n: number): number | null => ascending.filter((v) => v < n).at(-1) ?? null;

  let { from, to } = range;
  if (from !== null && to !== null && from > to) [from, to] = [to, from];
  if (from !== null && from === to) from = null;

  const missing = [from, to].filter((n): n is number => n !== null && !has(n));
  const newer = to !== null && has(to) ? to : current;
  const requestedOlder = from !== null && has(from) && from < newer ? from : null;
  return { older: requestedOlder ?? before(newer), newer, missing };
}

/** One row of the timeline: a stored version, a run of numbers an administrator deleted, or the "earlier ones are not stored" tail. */
export type TimelineRow =
  | { kind: "version"; summary: EntityVersionSummary; current: boolean; previous: number | null }
  | { kind: "gap"; from: number; to: number }
  | { kind: "start"; oldest: number };

/** The timeline rows, newest first, with the gaps and the missing start spelled out. */
export function timelineRows(summaries: readonly EntityVersionSummary[]): TimelineRow[] {
  const sorted = [...summaries].sort((a, b) => b.version - a.version);
  const rows: TimelineRow[] = [];
  sorted.forEach((summary, index) => {
    const older = sorted[index + 1];
    rows.push({ kind: "version", summary, current: index === 0, previous: older?.version ?? null });
    if (older !== undefined && summary.version - older.version > 1) {
      rows.push({ kind: "gap", from: older.version + 1, to: summary.version - 1 });
    }
  });
  const oldest = sorted.at(-1);
  if (oldest !== undefined && oldest.version > 1) rows.push({ kind: "start", oldest: oldest.version });
  return rows;
}
