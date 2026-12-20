import { useMemo, useState } from "react";
import { useQuery, useQueryClient, type QueryKey } from "@tanstack/react-query";
import { normalizeSourceUrl } from "../utils/sourceUrl";
import { compareSyncSides } from "../utils/syncComparison";
import { preflightAccepted as isPreflightAccepted, querySettled } from "../utils/syncReadiness";
import { showSuccessToast } from "../utils/toast";

/** The slice of a React Query result the flow reads — a `useQuery` result satisfies it structurally. */
type Probe<T> = { data: T | undefined; isSuccess: boolean; isFetching: boolean };

type SyncDetail = { sourceUrl?: string | null; updatedAt: number };
type SyncState = { sourceUrl?: string | null; lastSyncedAt: number; syncedDocument?: unknown };
type SyncDocument = Record<string, unknown>;

/**
 * The flow the entity and blueprint "Sync from source" modals share (the catalog modal's shape,
 * one level over): bind the outbound fetch to the freshly loaded detail's source reference, pick
 * this row's document out of the fetched text, pre-flight it as a dry-run import, compare the
 * stored, remote and baseline renders, and apply on explicit confirmation. The modals keep what
 * differs — their own queries (`detail`, `syncState`), strings, extra readiness gates, the load
 * error order and the markup (the 2.10.1 rule: each modal owns its strings).
 *
 * Both outbound-bound queries are keyed OUTSIDE the writer's invalidation prefix on purpose
 * (`copyKey`, `checkKey`), so the post-sync list refresh never re-triggers the server-side fetch
 * or the pre-flight, and neither is cached (`gcTime: 0`): a reopened modal asks again.
 */
export function useSourceSync<
  Picked extends { document: SyncDocument | null },
  Check extends { results: readonly { status: string }[] },
  ConfirmError,
>(options: {
  id: number;
  detail: Probe<SyncDetail>;
  syncState: Probe<SyncState>;
  copyKey: string;
  fetchCopy: (url: string) => Promise<{ content: string }>;
  /** Picks this row's document out of the fetched text; keep it stable (`useCallback`) — it keys the memo. */
  pick: (content: string) => Picked | null;
  canonical: (document: SyncDocument) => string;
  /** The canonical render of the stored row; null while it cannot be built yet. */
  currentJson: string | null;
  checkKey: string;
  check: (document: SyncDocument) => Promise<Check>;
  /** The modal's own gates for the pre-flight (the blueprint registry being loaded, …), on top of a fetched document. */
  checkReady: boolean;
  /** A failed write as the modal renders it (a message, plus findings for the entity one). */
  describeFailure: (err: unknown) => ConfirmError;
  onSyncingChange: (syncing: boolean) => void;
  onClose: () => void;
  onCompleted?: () => void;
}) {
  const { id, detail, syncState, canonical, currentJson, onSyncingChange } = options;
  const queryClient = useQueryClient();
  const [confirmError, setConfirmError] = useState<ConfirmError | null>(null);

  // Bind the fetch and eventual write guard to the source reference on the freshly loaded
  // detail. The list row that opened the modal may predate a source-reference edit.
  const sourceUrl = detail.data?.sourceUrl ?? null;
  const sourceStateMatches = sourceUrl != null && syncState.data?.sourceUrl === sourceUrl;
  const sourceFetch = useQuery({
    queryKey: [options.copyKey, id, sourceUrl],
    queryFn: () => options.fetchCopy(normalizeSourceUrl(sourceUrl ?? "")),
    enabled: [querySettled(detail), querySettled(syncState), sourceUrl != null, sourceStateMatches].every(Boolean),
    staleTime: 0,
    gcTime: 0,
  });

  const { pick } = options;
  const picked = useMemo(() => (sourceFetch.data ? pick(sourceFetch.data.content) : null), [sourceFetch.data, pick]);
  const remoteDocument = picked?.document ?? null;
  const remoteJson = remoteDocument ? canonical(remoteDocument) : null;

  // The pre-flight: the SAME classification a real sync would apply, run as a dry-run import of
  // one document against the CURRENT rules — an INVALID row is exactly what the sync would
  // refuse with, shown BEFORE the reader confirms rather than only after.
  const preflight = useQuery({
    queryKey: [options.checkKey, id, sourceUrl, remoteJson],
    queryFn: () => {
      // `enabled` gates but does not narrow — guard honestly instead of casting.
      if (remoteDocument == null) throw new Error("pre-flight queried without a remote document");
      return options.check(remoteDocument);
    },
    enabled: [querySettled(sourceFetch), options.checkReady, remoteDocument != null].every(Boolean),
    staleTime: 0,
    gcTime: 0,
  });
  // Indexing a generic resolves through its constraint, which would drop the row's other fields.
  const preflightRow = preflight.data?.results[0] as Check["results"][number] | undefined;
  const preflightInvalid = preflightRow?.status === "INVALID";
  const preflightAccepted = isPreflightAccepted(preflight, preflightRow?.status);

  // All comparison runs over the canonical JSON render — one equality for diff and badges.
  const baselineJson = syncState.data?.syncedDocument ? canonical(syncState.data.syncedDocument as SyncDocument) : null;
  const lastSyncedAt = syncState.data?.lastSyncedAt ?? 0;
  const { inSync, dbChanged, repoChanged, diff } = compareSyncSides({
    currentYaml: currentJson,
    repoYaml: remoteJson,
    baselineYaml: baselineJson,
    updatedAt: detail.data?.updatedAt ?? null,
    lastSyncedAt,
  });

  /**
   * The write. Success: toast, release the busy flag, close, THEN refresh (nothing blocks the
   * toast), then `onCompleted`. Failure: release the flag and keep the modal open with the
   * modal's own rendering of the error.
   */
  async function apply(step: {
    write: () => Promise<void>;
    toast: string;
    refresh: readonly QueryKey[];
  }) {
    onSyncingChange(true);
    setConfirmError(null);
    try {
      await step.write();
      showSuccessToast(step.toast);
      onSyncingChange(false);
      options.onClose();
      for (const queryKey of step.refresh) void queryClient.invalidateQueries({ queryKey });
      options.onCompleted?.();
    } catch (err) {
      onSyncingChange(false);
      setConfirmError(options.describeFailure(err));
    }
  }

  return {
    sourceUrl,
    sourceStateMatches,
    sourceFetch,
    picked,
    remoteDocument,
    preflight,
    preflightRow,
    preflightInvalid,
    preflightAccepted,
    lastSyncedAt,
    inSync,
    dbChanged,
    sourceChanged: repoChanged,
    diff,
    /** Any of the flow's own requests is in flight (the modal adds its extras). */
    fetching: [detail.isFetching, syncState.isFetching, sourceFetch.isFetching].some(Boolean),
    /** Both sides are loaded and comparable (the modal adds its extras). */
    comparisonReady: [
      querySettled(detail),
      querySettled(syncState),
      querySettled(sourceFetch),
      sourceStateMatches,
      currentJson != null,
      remoteJson != null,
    ].every(Boolean),
    confirmError,
    apply,
  };
}
