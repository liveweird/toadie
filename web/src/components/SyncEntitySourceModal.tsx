import { useEffect, useMemo, useRef, useState } from "react";
import { Alert, Button, Group, Loader, Modal, Stack, Text } from "@mantine/core";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import type { Blueprint } from "../api/blueprints";
import { fetchEntityUrl } from "../api/entities";
import {
  applyEntitySourceSync,
  checkEntitySourceSync,
  reviewEntitySource,
  SOURCE_SYNC_MAX_DOCUMENTS,
  type EntitySource,
  type EntitySourceSyncCheckRow,
} from "../api/entitySources";
import { ApiError } from "../api/http";
import { useBlueprints } from "../hooks/useBlueprints";
import { ENTITY_SOURCE_REMOTE } from "../hooks/useEntitySources";
import {
  applyWrites,
  changedEntityIds,
  initialChoices,
  isAlreadyReconciled,
  isDestructive,
  leavesNothingOpen,
  millisSince,
  nothingWasSaved,
  planWrites,
  prepareSourceFile,
  undecidedCount,
  type ApplyRun,
  type PreparedFile,
  type SyncChoice,
} from "../utils/entitySourceSync";
import { FETCH_URL_ERROR_KEYS, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { normalizeSourceUrl } from "../utils/sourceUrl";
import EntitySourceSyncGroups from "./EntitySourceSyncGroups";
import EntitySourceSyncResults from "./EntitySourceSyncResults";

/** The location a sync or a delete works on: its key rides every request, its address is shown and fetched (never put in a path). */
export type SourceLocationTarget = Pick<EntitySource, "key" | "sourceUrl" | "entityCount">;

/** What a sync needs of it. */
export type SyncedLocation = Pick<EntitySource, "key" | "sourceUrl">;

/** A step of the run that failed: reading the file, or comparing it with Toadie. */
class StepError extends Error {
  readonly step: "fetch" | "check";
  readonly original: unknown;
  constructor(step: "fetch" | "check", original: unknown) {
    super(`source sync ${step} failed`);
    this.step = step;
    this.original = original;
  }
}

/** A file that cannot be synced: not JSON, no entities, too many. */
class FileError extends Error {
  readonly file: Extract<PreparedFile, { ok: false }>;
  constructor(file: Extract<PreparedFile, { ok: false }>) {
    super(`source file refused: ${file.reason}`);
    this.file = file;
  }
}

type RunData = {
  documents: Record<string, unknown>[];
  blueprintCount: number;
  rows: EntitySourceSyncCheckRow[];
  /** The repository revision the file was read at, only when the fetch named THIS location. */
  revision: string | undefined;
  /** When the file was asked for: the review is dated by it, however long the decisions took. */
  readAt: number;
};

/**
 * "Sync from source" for one location (2.65.0): fetch the file through the SSRF-guarded server fetch, parse it as the ontology
 * import does, ask the server to classify every document against what Toadie holds, then show the groups and let the user decide
 * where both sides changed. Shell and body are split like `SyncEntityModal`: the body mounts only with a target. Esc, the overlay
 * and the X are ignored while a request is in flight.
 */
export default function SyncEntitySourceModal({
  target,
  onClose,
  onApplied,
}: {
  target: SyncedLocation | null;
  onClose: () => void;
  /** Fired once per apply that may have saved something, with the entities whose stored copy may have changed (the editor re-seeds). */
  onApplied?: (changedIds: ReadonlySet<number>) => void;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  return (
    <Modal
      opened={target !== null}
      onClose={() => {
        if (!busy) onClose();
      }}
      title={t("entitySources.sync.title")}
      size="xl"
      centered
    >
      {target !== null && <SyncBody target={target} onBusyChange={setBusy} onClose={onClose} onApplied={onApplied} />}
    </Modal>
  );
}

function SyncBody({
  target,
  onBusyChange,
  onClose,
  onApplied,
}: {
  target: SyncedLocation;
  onBusyChange: (busy: boolean) => void;
  onClose: () => void;
  onApplied?: (changedIds: ReadonlySet<number>) => void;
}) {
  const { t } = useTranslation();
  const [runId, setRunId] = useState(0);
  const { blueprints, loaded, fetching, error, loadError } = useBlueprints({ freshOnMount: true });
  // Keyed outside the ["entities"] prefix on purpose: a write's invalidation must never re-run the outbound fetch.
  const run = useQuery<RunData>({
    queryKey: ["entitySourceSyncRun", target.key, runId],
    queryFn: async () => {
      let fetched: Awaited<ReturnType<typeof fetchEntityUrl>>;
      const readAt = Date.now();
      try {
        fetched = await fetchEntityUrl(normalizeSourceUrl(target.sourceUrl));
      } catch (err) {
        throw new StepError("fetch", err);
      }
      const prepared = prepareSourceFile(fetched.content, blueprints);
      if (!prepared.ok) throw new FileError(prepared);
      try {
        const check = await checkEntitySourceSync(target.key, prepared.documents);
        return {
          documents: prepared.documents,
          blueprintCount: prepared.blueprintCount,
          rows: check.rows,
          revision: fetched.source?.key === target.key ? fetched.source.revision : undefined,
          readAt,
        };
      } catch (err) {
        throw new StepError("check", err);
      }
    },
    enabled: loaded && !fetching && !error,
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
  });

  function failureText(): string | null {
    if (error) return loadErrorMessage(loadError, t);
    if (!run.isError) return null;
    const failure = run.error;
    if (failure instanceof FileError) {
      const { reason, count } = failure.file;
      switch (reason) {
        case "notJson":
          return t("entitySources.sync.error.notJson");
        case "badItems":
          return t("entitySources.sync.error.badItems");
        case "onlyBlueprints":
          return t("entitySources.sync.error.onlyBlueprints");
        case "tooMany":
          return t("entitySources.sync.error.tooMany", { count: count ?? 0, max: SOURCE_SYNC_MAX_DOCUMENTS });
        default:
          return t("entitySources.sync.error.noEntities");
      }
    }
    if (failure instanceof StepError && failure.step === "fetch") return saveErrorMessage(failure.original, t, FETCH_URL_ERROR_KEYS);
    return t("entitySources.sync.error.check");
  }
  // Once the rows are shown, a blueprint refetch that fails must not take the decisions or the result away.
  const problem = run.data ? null : failureText();

  return (
    <Stack gap="sm">
      <Text size="sm" style={{ overflowWrap: "anywhere" }}>
        {t("sync.sourceLabel")} {target.sourceUrl}
      </Text>
      {problem === null && !run.data && (
        <Group gap="xs">
          <Loader size="sm" role="status" aria-label={t("entitySources.sync.loading")} />
          <Text size="sm" c="dimmed">
            {t("entitySources.sync.loading")}
          </Text>
        </Group>
      )}
      {problem !== null && (
        <>
          <Alert color="red" variant="light" title={t("entitySources.sync.errorTitle")}>
            {problem}
          </Alert>
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={onClose} data-autofocus>
              {t("common.action.close")}
            </Button>
            {!error && (
              <Button onClick={() => setRunId((id) => id + 1)}>{t("entitySources.sync.checkAgain")}</Button>
            )}
          </Group>
        </>
      )}
      {problem === null && run.data && (
        <SyncReview
          key={runId}
          target={target}
          data={run.data}
          blueprints={blueprints}
          onBusyChange={onBusyChange}
          onClose={onClose}
          onApplied={onApplied}
          onCheckAgain={() => setRunId((id) => id + 1)}
        />
      )}
    </Stack>
  );
}

function SyncReview({
  target,
  data,
  blueprints,
  onBusyChange,
  onClose,
  onApplied,
  onCheckAgain,
}: {
  target: SyncedLocation;
  data: RunData;
  blueprints: readonly Blueprint[];
  onBusyChange: (busy: boolean) => void;
  onClose: () => void;
  onApplied?: (changedIds: ReadonlySet<number>) => void;
  onCheckAgain: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { rows, documents } = data;
  const [overrides, setOverrides] = useState<Record<string, SyncChoice>>({});
  const [applying, setApplying] = useState<{ done: number; total: number } | null>(null);
  const [applied, setApplied] = useState<ApplyRun | null>(null);
  const [refused, setRefused] = useState(false);
  const [finishing, setFinishing] = useState(false);
  // The dialog opened on a loader, so the focus trap had nothing to give the initial focus to.
  const cancel = useRef<HTMLButtonElement>(null);
  useEffect(() => cancel.current?.focus(), []);
  const choices = useMemo(() => ({ ...initialChoices(rows), ...overrides }), [rows, overrides]);
  const writes = useMemo(() => planWrites(rows, choices, documents), [rows, choices, documents]);
  const undecided = undecidedCount(rows, choices);
  const destructive = writes.some(isDestructive);

  function refreshReads() {
    void queryClient.invalidateQueries({ queryKey: ["entities"] });
    void queryClient.invalidateQueries({ queryKey: ENTITY_SOURCE_REMOTE });
  }

  /** Best effort, like the import's: a failed record never fails or alters the sync. */
  async function recordReview() {
    try {
      await reviewEntitySource(target.key, data.revision, millisSince(data.readAt));
    } catch {
      // The location simply stays "not reconciled"; the next sync records it.
    }
    refreshReads();
  }

  // A check that found nothing to do and nothing open records the location at once, once.
  const recorded = useRef(false);
  const alreadyReconciled = isAlreadyReconciled(rows);
  useEffect(() => {
    if (!alreadyReconciled || recorded.current) return;
    recorded.current = true;
    void (async () => {
      try {
        await reviewEntitySource(target.key, data.revision, millisSince(data.readAt));
      } catch {
        // See recordReview.
      }
      void queryClient.invalidateQueries({ queryKey: ["entities"] });
      void queryClient.invalidateQueries({ queryKey: ENTITY_SOURCE_REMOTE });
    })();
  }, [alreadyReconciled, target.key, data.revision, data.readAt, queryClient]);

  async function onApply() {
    if (writes.length === 0 || applying !== null) return;
    setRefused(false);
    setApplying({ done: 0, total: writes.length });
    onBusyChange(true);
    const outcome = await applyWrites(
      writes,
      (chunk) => applyEntitySourceSync(target.key, chunk),
      (done, total) => setApplying({ done, total }),
    );
    setApplying(null);
    onBusyChange(false);
    if (nothingWasSaved(outcome)) {
      setRefused(true);
      return;
    }
    setApplied(outcome);
    // Refresh after ANY write, also after a failure that may have stored some rows.
    refreshReads();
    onApplied?.(changedEntityIds(outcome));
    if (outcome.failure === null && leavesNothingOpen(rows, choices, outcome.outcomes)) await recordReview();
  }

  if (applied !== null) {
    const failure = applied.failure;
    return (
      <Stack gap="sm">
        <Text fw={600}>{t("entitySources.sync.result.title")}</Text>
        {failure !== null && (
          <Alert color="red" variant="light" role="alert">
            {failure.unknown || !(failure.error instanceof ApiError)
              ? t("entitySources.sync.error.applyUnknown")
              : t("entitySources.sync.error.applyRefused")}
          </Alert>
        )}
        <EntitySourceSyncResults outcomes={applied.outcomes} />
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onCheckAgain}>
            {t("entitySources.sync.checkAgain")}
          </Button>
          <Button onClick={onClose} data-autofocus>
            {t("common.action.close")}
          </Button>
        </Group>
      </Stack>
    );
  }

  const nothingToDo = rows.every((row) => row.status === "IN_SYNC");
  // Only entities the file does not hold remain, all kept: nothing to write, but confirming it settles the location.
  const keepAndFinish = writes.length === 0 && !alreadyReconciled && leavesNothingOpen(rows, choices, null);
  async function onConfirm() {
    if (!keepAndFinish) return onApply();
    setFinishing(true);
    await recordReview();
    onClose();
  }
  return (
    <Stack gap="sm">
      <Text size="sm" c="dimmed">
        {t("entitySources.sync.fileCount", { count: documents.length })}
      </Text>
      {data.blueprintCount > 0 && (
        <Alert color="gray" variant="light">
          {t("entitySources.sync.blueprintsIgnored", { count: data.blueprintCount })}
        </Alert>
      )}
      {nothingToDo && <Text size="sm">{t("entitySources.sync.allUpToDate")}</Text>}
      <EntitySourceSyncGroups
        rows={rows}
        choices={choices}
        onChoice={(key, choice) => setOverrides((current) => ({ ...current, [key]: choice }))}
        onChoiceMany={(keys, choice) =>
          setOverrides((current) => ({ ...current, ...Object.fromEntries(keys.map((key) => [key, choice])) }))
        }
        documents={documents}
        blueprints={blueprints}
      />
      <div role="status" aria-live="polite">
        {applying !== null ? (
          <Text size="sm">{t("entitySources.sync.progress", applying)}</Text>
        ) : (
          <>
            {undecided > 0 && (
              <Text size="sm" c="orange">
                {t("entitySources.sync.undecided", { count: undecided })}
              </Text>
            )}
            {writes.length === 0 && !nothingToDo && !keepAndFinish && (
              <Text size="sm" c="dimmed">
                {t("entitySources.sync.nothingToApply")}
              </Text>
            )}
            {destructive && (
              <Text size="sm" c="dimmed">
                {t("entitySources.sync.overwriteWarning")}
              </Text>
            )}
          </>
        )}
      </div>
      {refused && (
        <Alert color="red" variant="light" role="alert">
          {t("entitySources.sync.error.nothingSaved")}
        </Alert>
      )}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} disabled={applying !== null} ref={cancel}>
          {t("common.action.cancel")}
        </Button>
        <Button
          color={destructive ? "red" : undefined}
          onClick={() => void onConfirm()}
          loading={applying !== null || finishing}
          disabled={writes.length === 0 && !keepAndFinish}
        >
          {t(keepAndFinish ? "entitySources.sync.keepAndFinish" : "entitySources.sync.apply")}
        </Button>
      </Group>
    </Stack>
  );
}
