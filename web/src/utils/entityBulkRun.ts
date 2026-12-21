import {
  fetchEntityBulkStaleFields,
  MAX_BULK_CHANGE_ENTITIES,
  type EntityBulkChangeRequest,
  type EntityBulkChangeResponse,
  type EntityBulkResult,
  type EntityBulkStaleField,
  type EntityBulkStaleFieldsResponse,
} from "../api/entities";
import { ownsCurrentSession, sessionBoundary } from "../api/http";
import { isOutcomeUnknown } from "./entityBulk";
import { chunked } from "./ontologyImport";

/**
 * The chunked runs of the bulk change (2.85.0, `.claude/docs/web/bulk-change.md`): the server takes at most
 * `MAX_BULK_CHANGE_ENTITIES` (200) distinct ids per request, so a larger selection goes out as consecutive requests of at most
 * that many — the preview, the real run and the "no longer declared" discovery alike — one after another, never in parallel,
 * results merged in the original order. A per-row outcome never stops a run; a failed REQUEST does. Nothing here touches React.
 */

/** One entity of a request: the id and, on the real run, the write-version stamp the preview read. */
type BulkEntityRef = { id: number; updatedAt?: number };

/** An entity the run did not finish with: `unknown` = its request failed in a way that may have written it, `notSent` = no request
 *  that could have written it was sent (a later chunk, a chunk the server refused outright, or a run the user stopped). */
export type BulkPendingRow = { id: number; identifier?: string; title?: string; kind: "unknown" | "notSent" };

export type SendBulk = (request: EntityBulkChangeRequest) => Promise<EntityBulkChangeResponse>;

export type RunHooks = {
  /** Called with (0, total) at the start and after every completed request. */
  onProgress?: (done: number, total: number) => void;
  /** Asked before every request but the first; true stops the run there (the request in flight always completes). A run also
   *  stops by itself when the login it started under is gone (a sign-out, another login, another tab's session): late work
   *  never crosses a login boundary (`.claude/docs/security.md` "SPA session boundaries"). */
  shouldStop?: () => boolean;
};

type ChunkRun = {
  /** The rows of the completed requests, in request order. */
  rows: EntityBulkResult[];
  /** The failed request's error (never thrown out of the run). */
  failure: { error: unknown } | null;
  /** The entities of the failed request when it may have written some of them. */
  unknown: BulkEntityRef[];
  /** Everything never sent: a refused request's entities (nothing written) and every later chunk. */
  notSent: BulkEntityRef[];
  stopped: boolean;
};

async function runChunks(
  base: EntityBulkChangeRequest,
  entities: readonly BulkEntityRef[],
  send: SendBulk,
  hooks: RunHooks,
): Promise<ChunkRun> {
  const chunks = chunked(entities, MAX_BULK_CHANGE_ENTITIES);
  const rows: EntityBulkResult[] = [];
  const owner = sessionBoundary();
  hooks.onProgress?.(0, entities.length);
  for (const [index, chunk] of chunks.entries()) {
    const rest = () => chunks.slice(index + 1).flat();
    if (index > 0 && (hooks.shouldStop?.() || !ownsCurrentSession(owner))) {
      return { rows, failure: null, unknown: [], notSent: chunks.slice(index).flat(), stopped: true };
    }
    try {
      const response = await send({ ...base, entities: chunk });
      rows.push(...response.results);
    } catch (error) {
      // A 4xx was refused before the first write: that request's entities are simply not sent. Anything else may have written some.
      const mayHaveWritten = isOutcomeUnknown(error);
      return {
        rows,
        failure: { error },
        unknown: mayHaveWritten ? chunk : [],
        notSent: mayHaveWritten ? rest() : [...chunk, ...rest()],
        stopped: false,
      };
    }
    hooks.onProgress?.(rows.length, entities.length);
  }
  return { rows, failure: null, unknown: [], notSent: [], stopped: false };
}

/**
 * The dry-run in chunks. A preview is all-or-nothing: any failed request rejects with its error (so the modal's inline error and
 * nothing else shows), and a user stop is `stopped` with no rows — half a preview would hide what the rest does.
 */
export async function checkInChunks(
  base: EntityBulkChangeRequest,
  send: SendBulk,
  hooks: RunHooks = {},
): Promise<{ rows: EntityBulkResult[]; stopped: boolean }> {
  const run = await runChunks(base, base.entities, send, hooks);
  if (run.failure) throw run.failure.error;
  return { rows: run.stopped ? [] : run.rows, stopped: run.stopped };
}

export type BulkApplyRun = {
  /** The rows of the completed requests, in the original order. */
  rows: EntityBulkResult[];
  /** Entities whose result is unknown, then those never sent. */
  pending: BulkPendingRow[];
  /** The failed request's error, when the run stopped on one. */
  failure: { error: unknown } | null;
  stopped: boolean;
  total: number;
};

/**
 * The real run in chunks: EVERY previewed row goes out with its own stamp (a row edited since comes back `STALE`, never merged).
 * A failed request stops the run, but one that fails BEFORE anything completed throws its error exactly like the single request
 * did (the modal stays on the preview with its inline error); after that the rows already done are returned with the rest as
 * `pending`. Each request mints its own server-side `bulkId`, so an N-request run carries N of them.
 */
export async function applyInChunks(
  base: EntityBulkChangeRequest,
  previewed: readonly EntityBulkResult[],
  send: SendBulk,
  hooks: RunHooks = {},
): Promise<BulkApplyRun> {
  const entities = previewed.map((row): BulkEntityRef => (row.updatedAt === undefined ? { id: row.id } : { id: row.id, updatedAt: row.updatedAt }));
  const run = await runChunks(base, entities, send, hooks);
  if (run.failure && run.rows.length === 0) throw run.failure.error;
  const known = new Map(previewed.map((row) => [row.id, row]));
  const pendingOf = (refs: readonly BulkEntityRef[], kind: BulkPendingRow["kind"]): BulkPendingRow[] =>
    refs.map(({ id }) => ({ id, identifier: known.get(id)?.identifier, title: known.get(id)?.title, kind }));
  return {
    rows: run.rows,
    pending: [...pendingOf(run.unknown, "unknown"), ...pendingOf(run.notSent, "notSent")],
    failure: run.failure,
    stopped: run.stopped,
    total: entities.length,
  };
}

/** The discovery's server-side cap on keys (`MAX_BULK_STALE_FIELDS`). */
const MAX_STALE_FIELDS = 100;

/**
 * The "no longer declared" discovery over every chunk of ids: counts add up per key, the list stays sorted by name and cut at the
 * server's cap. `truncated` once any request was cut or the merged list outgrew the cap; the listed counts stay exact (a key among
 * the first 100 overall is among the first 100 of every chunk that holds it). A failed request, an aborted query (its observer
 * unmounted) or a replaced login fails the whole discovery — a partial list is never cached.
 */
export async function staleFieldsInChunks(
  blueprint: string,
  ids: readonly number[],
  signal?: AbortSignal,
): Promise<EntityBulkStaleFieldsResponse> {
  const counts = new Map<string, number>();
  const owner = sessionBoundary();
  let truncated = false;
  for (const chunk of chunked(ids, MAX_BULK_CHANGE_ENTITIES)) {
    signal?.throwIfAborted();
    if (!ownsCurrentSession(owner)) throw new Error("session changed during the discovery");
    const response = await fetchEntityBulkStaleFields(blueprint, chunk);
    truncated ||= response.truncated;
    for (const { field, entities } of response.fields) counts.set(field, (counts.get(field) ?? 0) + entities);
  }
  const fields: EntityBulkStaleField[] = [...counts.entries()]
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([field, entities]) => ({ field, entities }));
  return { fields: fields.slice(0, MAX_STALE_FIELDS), truncated: truncated || fields.length > MAX_STALE_FIELDS };
}
