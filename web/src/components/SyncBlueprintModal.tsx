import { useCallback, useState } from "react";
import { useTranslation } from "react-i18next";
import { Alert, Anchor, Badge, Button, Group, Loader, Modal, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import {
  checkBlueprintImport,
  fetchBlueprintUrl,
  getBlueprint,
  getBlueprintSyncState,
  syncBlueprint,
  type BlueprintBody,
} from "../api/blueprints";
import YamlDiffView from "./YamlDiffView";
import { useSourceSync } from "../hooks/useSourceSync";
import { blueprintSaveErrorMessage } from "../utils/blueprintFormValidation";
import {
  canonicalBlueprintDocumentJson,
  pickSourceBlueprintDocument,
  type BlueprintSyncTarget,
} from "../utils/blueprintSync";
import { blueprintExportDocument } from "../utils/ontologyExport";
import { relativeTimeAgo } from "../utils/relativeTime";
import { preflightPending } from "../utils/syncReadiness";
import {
  FETCH_URL_ERROR_KEYS,
  isSourceReferenceConflict,
  loadErrorMessage,
  saveErrorMessage,
} from "../utils/saveError";

/**
 * The Sync-from-source modal for blueprints (2.10.0) — `SyncEntityModal.tsx`'s shape one level
 * up: fetches the remote copy through the SSRF-guarded server fetch, shows which side moved
 * since the last sync (the stored baseline attributes it) plus a diff of the canonical JSON,
 * and overwrites the stored definition on explicit confirmation. Like the entity sync, the
 * server NEVER waives here — a fetched copy failing validation is refused outright, which this
 * modal pre-flights via `checkBlueprintImport` so the reader sees the refusal BEFORE confirming
 * rather than only after.
 *
 * Shell + body split: the body mounts only with a non-null target, so its query functions
 * narrow naturally (no `enabled`-laundering casts), while the shell keeps the one Modal mounted
 * for the open/close transition.
 */
export default function SyncBlueprintModal({
  target,
  onClose,
  onCompleted,
}: {
  /** The blueprint to sync; null keeps the modal closed. */
  target: BlueprintSyncTarget | null;
  onClose: () => void;
  /** Fired only after a SUCCESSFUL sync — see the catalog/entity modals for the rationale. */
  onCompleted?: () => void;
}) {
  const { t } = useTranslation();
  const [syncing, setSyncing] = useState(false);
  return (
    <Modal
      opened={target !== null}
      // Esc/overlay/the X follow the busy guard too (the ConfirmActionModal idiom) — a
      // dismissal mid-POST would unmount the error the failure is about to render.
      onClose={() => {
        if (!syncing) onClose();
      }}
      title={t("blueprints.sync.title", { identifier: target?.identifier ?? "" })}
      size="xl"
      centered
    >
      {target !== null && (
        <SyncModalBody
          target={target}
          syncing={syncing}
          onSyncingChange={setSyncing}
          onClose={onClose}
          onCompleted={onCompleted}
        />
      )}
    </Modal>
  );
}

function SyncModalBody({
  target,
  syncing,
  onSyncingChange,
  onClose,
  onCompleted,
}: {
  target: BlueprintSyncTarget;
  syncing: boolean;
  onSyncingChange: (syncing: boolean) => void;
  onClose: () => void;
  onCompleted?: () => void;
}) {
  const { t, i18n } = useTranslation();

  const { id } = target;

  const detail = useQuery({
    queryKey: ["blueprints", "detail", id],
    queryFn: () => getBlueprint(id),
  });
  const syncState = useQuery({
    queryKey: ["blueprints", "syncState", id],
    queryFn: () => getBlueprintSyncState(id),
  });
  // The remote side: parse the fetched text and pick this blueprint's document, keeping the
  // stored `hierarchyRelations` when the remote omits it (the server's own merge, mirrored here
  // so the diff shows the map unchanged rather than "removed").
  const pick = useCallback(
    (content: string) => {
      if (!syncState.data || !detail.data) return null;
      return pickSourceBlueprintDocument(content, detail.data, {
        // The CURRENTLY stored map only — never the sync baseline: an ordinary PUT may have changed
        // or cleared it since the last sync (a cleared map is ABSENT on the wire, so a baseline
        // fallback would resurrect it), and the server merges from the live row too.
        hierarchyRelations: detail.data.hierarchyRelations,
        tiers: detail.data.tiers,
      });
    },
    [syncState.data, detail.data],
  );
  const sync = useSourceSync({
    id,
    detail,
    syncState,
    // Keyed OUTSIDE the ["blueprints"] prefix on purpose (see the hook).
    copyKey: "blueprintSourceCopy",
    fetchCopy: fetchBlueprintUrl,
    pick,
    canonical: canonicalBlueprintDocumentJson,
    currentJson: detail.data ? canonicalBlueprintDocumentJson(blueprintExportDocument(detail.data)) : null,
    checkKey: "blueprintSourceCheck",
    check: (document: Record<string, unknown>) => checkBlueprintImport([document], true),
    checkReady: true,
    describeFailure: (err: unknown) =>
      isSourceReferenceConflict(err) ? t("sync.sourceConflict") : blueprintSaveErrorMessage(err, t),
    onSyncingChange,
    onClose,
    onCompleted,
  });
  const {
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
    sourceChanged,
    diff,
    comparisonReady,
    confirmError,
  } = sync;

  const loading = sync.fetching || preflightPending(remoteDocument != null, preflight);
  function loadErrorText(): string | null {
    if (detail.isError) return loadErrorMessage(detail.error, t);
    if (syncState.isError) return loadErrorMessage(syncState.error, t);
    if (sourceFetch.isError) return saveErrorMessage(sourceFetch.error, t, FETCH_URL_ERROR_KEYS);
    if (sourceUrl == null && detail.data) return t("blueprints.sync.noSource");
    if (detail.data && syncState.data && !sourceStateMatches) return t("blueprints.sync.sourceStateMismatch");
    if (picked?.error === "parse") return t("blueprints.sync.parseFailed");
    if (picked?.error === "noMatch") return t("blueprints.sync.noMatch");
    if (preflight.isError) return loadErrorMessage(preflight.error, t);
    if (preflight.isSuccess && !preflightInvalid && !preflightAccepted) return t("blueprints.sync.preflightEmpty");
    return null;
  }
  const loadError = loadErrorText();
  const canConfirm = [
    !syncing,
    comparisonReady,
    preflightAccepted,
    remoteDocument != null,
    !inSync,
    loadError == null,
  ].every(Boolean);

  async function onConfirm() {
    if (!canConfirm || remoteDocument == null || sourceUrl == null) return;
    await sync.apply({
      write: () => syncBlueprint(id, remoteDocument as BlueprintBody, sourceUrl),
      toast: t("blueprints.toast.synced"),
      // A hierarchy-relation change affects the Entity graph/hierarchy shaping too (the
      // `useBlueprintSave.ts` rule); the modal's own remote queries sit outside these prefixes.
      refresh: [["blueprints"], ["entities"]],
    });
  }

  return (
    <Stack gap="sm">
      {sourceUrl != null && (
        <Text size="sm">
          {t("sync.sourceLabel")}{" "}
          <Anchor href={sourceUrl} target="_blank" rel="noreferrer" size="sm">
            {sourceUrl}
          </Anchor>
        </Text>
      )}
      <Text size="sm" c="dimmed">
        {lastSyncedAt > 0
          ? t("sync.lastSynced", { ago: relativeTimeAgo(lastSyncedAt, i18n.language) })
          : t("sync.neverSynced")}
      </Text>

      {loading && <Loader size="sm" role="status" aria-label={t("blueprints.sync.loadingAria")} />}
      {loadError != null && (
        <Alert color="red" variant="light" title={t("sync.loadFailed")}>
          {loadError}
        </Alert>
      )}

      {comparisonReady && loadError == null && remoteDocument != null && (
        <>
          <Group gap="xs">
            {inSync ? (
              <Badge variant="light" color="teal" size="sm">
                {t("blueprints.sync.inSync")}
              </Badge>
            ) : (
              <>
                {/* No baseline (never synced) = sides cannot be attributed; the diff says it all. */}
                {sourceChanged && (
                  <Badge variant="light" color="orange" size="sm">
                    {t("sync.changedAtSource")}
                  </Badge>
                )}
                {dbChanged && (
                  <Badge variant="light" color="orange" size="sm">
                    {t("sync.changedInDb")}
                  </Badge>
                )}
              </>
            )}
          </Group>

          {diff != null && (
            <YamlDiffView
              diff={diff}
              label={t("blueprints.sync.diffLabel")}
              fallbackLabels={{
                tooLarge: t("sync.diffTooLarge"),
                stored: t("sync.diffStoredLabel"),
                replacement: t("sync.diffReplacementLabel"),
              }}
            />
          )}

          {picked?.hierarchyKept && (
            <Text size="sm" c="dimmed">
              {t("blueprints.sync.hierarchyKept")}
            </Text>
          )}

          {picked?.tiersKept && (
            <Text size="sm" c="dimmed">
              {t("blueprints.sync.tiersKept")}
            </Text>
          )}

          {preflightInvalid && (
            <Alert color="red" variant="light" title={t("sync.refusedTitle")}>
              <Stack gap={4}>
                <Text size="sm">{t("blueprints.sync.refusedBody")}</Text>
                {preflightRow?.message && <Text size="sm">{preflightRow.message}</Text>}
              </Stack>
            </Alert>
          )}

          {!inSync && preflightAccepted && (
            <Text size="sm" c="dimmed">
              {t("blueprints.sync.overwriteWarning")}
            </Text>
          )}
        </>
      )}

      {confirmError != null && (
        <Alert color="red" variant="light" title={t("sync.failed")}>
          <Text size="sm">{confirmError}</Text>
        </Alert>
      )}

      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} disabled={syncing} data-autofocus>
          {t("common.action.cancel")}
        </Button>
        <Button
          color="red"
          onClick={() => void onConfirm()}
          loading={syncing}
          disabled={!canConfirm}
        >
          {t("sync.confirm")}
        </Button>
      </Group>
    </Stack>
  );
}
