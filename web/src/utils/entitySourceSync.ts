// Pure machinery behind "Sync from source" and "Delete" of one source location (2.65.0): turning the fetched file into the
// documents one check takes, the decision defaults and groups, the requests an apply sends (200 rows each, dependency order,
// deletes last), the chunked run with its stop rules, and what is left open afterwards. The server's classification table
// (`entities/EntitySourceSyncPlan.kt`) is mirrored for the defaults and the choices a row offers; nothing here touches the network
// except through the `send` function a caller passes in.

import {
  SOURCE_SYNC_APPLY_CHUNK,
  SOURCE_SYNC_MAX_DOCUMENTS,
  type EntitySourceSyncApplyResponse,
  type EntitySourceSyncApplyRow,
  type EntitySourceSyncCheckRow,
  type EntitySourceSyncResult,
  type EntitySourceSyncResultStatus,
  type EntitySourceSyncStatus,
} from "../api/entitySources";
import type { Blueprint } from "../api/blueprints";
import { isOutcomeUnknown } from "./entityBulk";
import { canonicalEntityDocumentJson } from "./entitySync";
import { chunked, parseOntologySources } from "./ontologyImport";
import { YAML_DIFF_CHARACTER_LIMIT, YAML_DIFF_LINE_LIMIT, type YamlDiff } from "./yamlDiff";

// -- The file ---------------------------------------------------------------------------------------------------------------

export type PreparedFile =
  | {
      ok: true;
      /** The entity documents, in file order: what the check takes and what `index` of a row points into. */
      documents: Record<string, unknown>[];
      /** Blueprint documents in the same file; they are ignored, never synced here. */
      blueprintCount: number;
    }
  | { ok: false; reason: "notJson" | "badItems" | "noEntities" | "onlyBlueprints" | "tooMany"; count?: number };

/**
 * Parses the fetched text as the ontology import does and keeps its entity documents. A document that names no blueprint is one of
 * them (the server fills the blueprint in or calls it ambiguous). A syntax error or an item that is
 * not an object refuses the WHOLE file: a document silently dropped here would make its linked entity look like it vanished from
 * the file, and "no longer in the file" offers a delete.
 */
export function prepareSourceFile(text: string, blueprints: readonly Blueprint[]): PreparedFile {
  const parsed = parseOntologySources([{ label: "file", text }], blueprints, { forSync: true });
  if (parsed.errors.length > 0) {
    const syntax = parsed.errors.some((error) => error.index === undefined);
    return { ok: false, reason: syntax ? "notJson" : "badItems", count: parsed.errors.length };
  }
  const documents = parsed.documents.filter((document) => document.kind === "entity").map((document) => document.body);
  const blueprintCount = parsed.documents.length - documents.length;
  if (documents.length === 0) return { ok: false, reason: blueprintCount > 0 ? "onlyBlueprints" : "noEntities" };
  if (documents.length > SOURCE_SYNC_MAX_DOCUMENTS) return { ok: false, reason: "tooMany", count: documents.length };
  return { ok: true, documents, blueprintCount };
}

// -- Rows, groups and choices ---------------------------------------------------------------------------------------------------

export type SyncChoice = "TAKE_REMOTE" | "CREATE" | "KEEP_LOCAL" | "UNLINK" | "DELETE" | "SKIP" | "DECIDE_LATER";

export type SyncGroupId = "decide" | "updates" | "added" | "localOnly" | "missing" | "notYet" | "notLinked" | "cannot" | "unchanged";

/** The order the groups appear in. */
export const SYNC_GROUP_ORDER: readonly SyncGroupId[] = [
  "decide",
  "updates",
  "added",
  "localOnly",
  "missing",
  "notYet",
  "notLinked",
  "cannot",
  "unchanged",
];

const GROUP_OF: Record<EntitySourceSyncStatus, SyncGroupId> = {
  CONFLICT: "decide",
  UNTRACKED_DIFFERENT: "decide",
  REMOTE_CHANGED: "updates",
  CONVERGED: "updates",
  UNTRACKED_SAME: "updates",
  NEW: "added",
  LOCAL_CHANGED: "localOnly",
  MISSING: "missing",
  NOT_YET_IN_FILE: "notYet",
  UNLINKED: "notLinked",
  LINKED_ELSEWHERE: "notLinked",
  AMBIGUOUS: "cannot",
  INVALID: "cannot",
  DUPLICATE: "cannot",
  STALE: "cannot",
  IN_SYNC: "unchanged",
};

export function groupOf(status: EntitySourceSyncStatus): SyncGroupId {
  return GROUP_OF[status];
}

/** Every choice a row offers, the default first; empty when the row can only be shown. */
export function choicesFor(status: EntitySourceSyncStatus): SyncChoice[] {
  switch (status) {
    case "REMOTE_CHANGED":
    case "CONVERGED":
    case "UNTRACKED_SAME":
      return ["TAKE_REMOTE", "SKIP"];
    case "LOCAL_CHANGED":
    case "UNLINKED":
    case "LINKED_ELSEWHERE":
      return ["SKIP", "TAKE_REMOTE"];
    case "CONFLICT":
    case "UNTRACKED_DIFFERENT":
      return ["DECIDE_LATER", "KEEP_LOCAL", "TAKE_REMOTE"];
    case "NEW":
      return ["CREATE", "SKIP"];
    case "MISSING":
    case "NOT_YET_IN_FILE":
      return ["SKIP", "UNLINK", "DELETE"];
    default:
      return [];
  }
}

/** The key a row's decision is stored under: a file document by its position, a missing entity by its id. */
export function rowKey(row: EntitySourceSyncCheckRow): string {
  return row.index !== undefined ? `d${row.index}` : `m${row.id ?? row.identifier ?? ""}`;
}

/** The decisions a fresh check starts on: nothing is preselected for a row changed in both places. */
export function initialChoices(rows: readonly EntitySourceSyncCheckRow[]): Record<string, SyncChoice> {
  const choices: Record<string, SyncChoice> = {};
  for (const row of rows) {
    const first = choicesFor(row.status)[0];
    if (first !== undefined) choices[rowKey(row)] = first;
  }
  return choices;
}

export function groupRows(rows: readonly EntitySourceSyncCheckRow[]): Record<SyncGroupId, EntitySourceSyncCheckRow[]> {
  const groups: Record<SyncGroupId, EntitySourceSyncCheckRow[]> = {
    decide: [],
    updates: [],
    added: [],
    localOnly: [],
    missing: [],
    notYet: [],
    notLinked: [],
    cannot: [],
    unchanged: [],
  };
  for (const row of rows) groups[groupOf(row.status)].push(row);
  return groups;
}

/** How many rows still wait for the user: a row changed in both places that was not decided. */
export function undecidedCount(rows: readonly EntitySourceSyncCheckRow[], choices: Readonly<Record<string, SyncChoice>>): number {
  return rows.filter((row) => choices[rowKey(row)] === "DECIDE_LATER").length;
}

// -- What an apply sends --------------------------------------------------------------------------------------------------------

/** One request row with the check row it came from. */
export type PlannedWrite = { key: string; row: EntitySourceSyncCheckRow; request: EntitySourceSyncApplyRow };

function requestFor(row: EntitySourceSyncCheckRow, choice: SyncChoice, documents: readonly Record<string, unknown>[]): EntitySourceSyncApplyRow | null {
  const document = row.index !== undefined ? documents[row.index] : undefined;
  const stamp = row.updatedAt === undefined ? {} : { expectedUpdatedAt: row.updatedAt };
  switch (choice) {
    case "CREATE":
      return document === undefined ? null : { action: "CREATE", document };
    case "TAKE_REMOTE":
    case "KEEP_LOCAL":
      return document === undefined || row.id === undefined ? null : { action: choice, document, id: row.id, ...stamp };
    case "UNLINK":
    case "DELETE":
      return row.id === undefined ? null : { action: choice, id: row.id, ...stamp };
    default:
      return null;
  }
}

/**
 * What the decisions turn into, in the order to send it: writes in the order the check gave the file's documents (dependencies
 * first — `order`, then the rest as returned), deletes last. A choice the row's status does not offer, a skipped row and an
 * undecided one send nothing.
 */
export function planWrites(
  rows: readonly EntitySourceSyncCheckRow[],
  choices: Readonly<Record<string, SyncChoice>>,
  documents: readonly Record<string, unknown>[],
): PlannedWrite[] {
  const writes: PlannedWrite[] = [];
  for (const row of rows) {
    const choice = choices[rowKey(row)];
    if (choice === undefined || !choicesFor(row.status).includes(choice)) continue;
    const request = requestFor(row, choice, documents);
    if (request !== null) writes.push({ key: rowKey(row), row, request });
  }
  const byOrder = (a: PlannedWrite, b: PlannedWrite) => (a.row.order ?? Infinity) - (b.row.order ?? Infinity);
  const isDelete = (write: PlannedWrite) => write.request.action === "DELETE";
  // Array.prototype.sort is stable: rows without an order keep the order the check returned them in. Infinity - Infinity is NaN,
  // which the comparator must not return.
  const stable = (a: PlannedWrite, b: PlannedWrite) => (a.row.order === undefined && b.row.order === undefined ? 0 : byOrder(a, b));
  return [...writes.filter((write) => !isDelete(write)).sort(stable), ...writes.filter(isDelete)];
}

/** Whether a write replaces something a person may have changed, or deletes it: the Apply button is red for these. */
export function isDestructive(write: PlannedWrite): boolean {
  if (write.request.action === "DELETE") return true;
  return write.request.action === "TAKE_REMOTE" && write.row.sameContent !== true;
}

// -- Running an apply -------------------------------------------------------------------------------------------------------------

export type ApplyOutcome = {
  write: PlannedWrite;
  /** Null when the request was never sent (an earlier chunk failed). */
  result: EntitySourceSyncResult | null;
};

export type ApplyRun = {
  outcomes: ApplyOutcome[];
  /** The request that failed: `unknown` when it may have written some rows (timeout, network, 5xx), so no stamp may be reused. */
  failure: { error: unknown; unknown: boolean } | null;
};

export type SendRows = (rows: EntitySourceSyncApplyRow[]) => Promise<EntitySourceSyncApplyResponse>;

/**
 * Sends the writes 200 rows per request, in order, deletes last, and stops at the first request that fails. Deletes the server
 * refused as still referenced are asked again while a pass deleted something (the referrer may have been in the same set); a
 * mutual reference inside the set stays refused. Never throws: a failed request is `failure`, and the rows before it keep their
 * results.
 */
export async function applyWrites(
  writes: readonly PlannedWrite[],
  send: SendRows,
  onProgress?: (done: number, total: number) => void,
): Promise<ApplyRun> {
  const outcomes: ApplyOutcome[] = writes.map((write) => ({ write, result: null }));
  let done = 0;
  let failure: ApplyRun["failure"] = null;

  async function run(positions: readonly number[], first: boolean) {
    for (const chunk of chunked(positions, SOURCE_SYNC_APPLY_CHUNK)) {
      let response: EntitySourceSyncApplyResponse;
      try {
        response = await send(chunk.map((position) => outcomes[position].write.request));
      } catch (error) {
        failure = { error, unknown: isOutcomeUnknown(error) };
        return;
      }
      chunk.forEach((position, index) => {
        const result = response.rows.find((row) => row.index === index) ?? { index, status: "ERROR" as const };
        outcomes[position] = { ...outcomes[position], result };
      });
      // A retried delete was counted the first time.
      if (!first) continue;
      done += chunk.length;
      onProgress?.(done, writes.length);
    }
  }

  const deleted = () => outcomes.filter((outcome) => outcome.result?.status === "DELETED").length;
  const referenced = () =>
    outcomes.flatMap((outcome, position) =>
      outcome.write.request.action === "DELETE" && outcome.result?.status === "REFERENCED" ? [position] : [],
    );

  await run(outcomes.map((_, position) => position), true);
  let progress = deleted() > 0;
  while (failure === null && progress && referenced().length > 0) {
    const before = deleted();
    await run(referenced(), false);
    progress = deleted() > before;
  }
  return { outcomes, failure };
}

// -- What happened ----------------------------------------------------------------------------------------------------------------

const FAILED_RESULTS: ReadonlySet<EntitySourceSyncResultStatus> = new Set(["INVALID", "STALE", "REFERENCED", "CONFLICT", "ERROR"]);

export function isFailedResult(status: EntitySourceSyncResultStatus): boolean {
  return FAILED_RESULTS.has(status);
}

export type ApplySummary = {
  /** Created or updated. */
  written: number;
  kept: number;
  unlinked: number;
  deleted: number;
  unchanged: number;
  /** Refused or changed meanwhile. */
  failed: number;
  /** Never sent because a request before them failed. */
  notSent: number;
};

export function summarizeOutcomes(outcomes: readonly ApplyOutcome[]): ApplySummary {
  const summary: ApplySummary = { written: 0, kept: 0, unlinked: 0, deleted: 0, unchanged: 0, failed: 0, notSent: 0 };
  for (const { result } of outcomes) {
    if (result === null) summary.notSent += 1;
    else if (isFailedResult(result.status)) summary.failed += 1;
    else if (result.status === "CREATED" || result.status === "UPDATED") summary.written += 1;
    else if (result.status === "KEPT") summary.kept += 1;
    else if (result.status === "UNLINKED") summary.unlinked += 1;
    else if (result.status === "DELETED") summary.deleted += 1;
    else summary.unchanged += 1;
  }
  return summary;
}

/**
 * Whether the location can be recorded as reconciled with the file: nothing is left open. Open is an undecided row, a document
 * that cannot be synced (invalid, ambiguous, duplicated), a change in the file nobody took (a changed or new entity left
 * as it is) and, once `outcomes` are known, a request that failed or was never sent.
 * Keeping an entity the file does not hold is a decision, not an open question: otherwise the location would read "changed" for good.
 */
export function leavesNothingOpen(
  rows: readonly EntitySourceSyncCheckRow[],
  choices: Readonly<Record<string, SyncChoice>>,
  outcomes: readonly ApplyOutcome[] | null,
): boolean {
  if (rows.length === 0) return false;
  if (outcomes?.some((outcome) => outcome.result === null || isFailedResult(outcome.result.status))) return false;
  return rows.every((row) => {
    const choice = choices[rowKey(row)];
    switch (row.status) {
      case "AMBIGUOUS":
      case "INVALID":
      case "DUPLICATE":
      case "STALE":
        return false;
      case "CONFLICT":
      case "UNTRACKED_DIFFERENT":
        return choice === "KEEP_LOCAL" || choice === "TAKE_REMOTE";
      case "REMOTE_CHANGED":
      case "CONVERGED":
      case "UNTRACKED_SAME":
        return choice === "TAKE_REMOTE";
      case "NEW":
        return choice === "CREATE";
      default:
        return true;
    }
  });
}

/** The check found nothing to do and nothing open: the location can be recorded without an apply. */
export function isAlreadyReconciled(rows: readonly EntitySourceSyncCheckRow[]): boolean {
  return rows.every((row) => row.status === "IN_SYNC" || row.status === "LOCAL_CHANGED") && leavesNothingOpen(rows, initialChoices(rows), null);
}

/**
 * The entities whose stored copy a run changed, or may have: every row it wrote, and every row of a run that failed without saying how
 * far it got. A kept Toadie version and an unchanged row leave the stored entity as it was.
 */
export function changedEntityIds(run: ApplyRun): Set<number> {
  const untouched = (status: EntitySourceSyncResultStatus) => isFailedResult(status) || status === "KEPT" || status === "UNCHANGED";
  return new Set(
    run.outcomes.flatMap(({ write, result }) =>
      write.row.id === undefined || (result !== null && untouched(result.status)) ? [] : [write.row.id],
    ),
  );
}

/** The first request was refused outright: nothing was saved, so the decisions and their stamps are still good. */
export function nothingWasSaved(run: ApplyRun): boolean {
  return run.failure !== null && !run.failure.unknown && run.outcomes.every((outcome) => outcome.result === null);
}

/** How long ago `at` (a `Date.now()` value) was, as a review takes it: never negative, at most a day. */
export function millisSince(at: number): number {
  return Math.min(Math.max(Date.now() - at, 0), 86_400_000);
}

/**
 * The fields two versions of one entity differ in, as the history names them: `title`, `properties.tier`, `relations.system`. An
 * absent field and an empty section are the same thing.
 */
export function changedFields(before: Record<string, unknown>, after: Record<string, unknown>): string[] {
  const same = (a: unknown, b: unknown) => canonicalEntityDocumentJson({ value: a }) === canonicalEntityDocumentJson({ value: b });
  const differing = (a: Record<string, unknown>, b: Record<string, unknown>, prefix = "") =>
    [...new Set([...Object.keys(a), ...Object.keys(b)])].filter((key) => !same(a[key], b[key])).map((key) => prefix + key);
  const section = (doc: Record<string, unknown>, key: string) => (doc[key] ?? {}) as Record<string, unknown>;
  const top = (doc: Record<string, unknown>) =>
    Object.fromEntries(Object.entries(doc).filter(([key, value]) => !["blueprint", "identifier", "properties", "relations"].includes(key) && value !== null));
  return [
    ...differing(top(before), top(after)),
    ...["properties", "relations"].flatMap((key) => differing(section(before, key), section(after, key), `${key}.`)),
  ];
}

/** `blueprint/identifier`, the way the server names an entity in a message. */
export function entityName(row: { blueprint?: string; identifier?: string; id?: number }): string {
  if (row.identifier === undefined) return row.id === undefined ? "" : `#${row.id}`;
  return row.blueprint === undefined ? row.identifier : `${row.blueprint}/${row.identifier}`;
}

/** A document that has no stored side (a new entity): every line is an addition; above the diff budget, the complete document. */
export function additionDiff(text: string): YamlDiff {
  const lines = text.split("\n");
  if (text.length > YAML_DIFF_CHARACTER_LIMIT || lines.length > YAML_DIFF_LINE_LIMIT) return { kind: "fallback", before: "", after: text };
  return { kind: "detailed", lines: lines.map((line) => ({ kind: "added" as const, text: line })) };
}

/** Sync is offered for any https address; the server's fetch decides whether it can be read. */
export function isHttpsAddress(address: string): boolean {
  return /^https:\/\//i.test(address);
}
