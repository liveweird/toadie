import { useCallback, useState } from "react";
import { useTranslation } from "react-i18next";
import { Alert, Anchor, Badge, Button, Group, Loader, Modal, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import {
  checkEntityImport,
  entitySaveFindings,
  fetchEntityUrl,
  getEntity,
  getEntitySyncState,
  syncEntity,
  type EntityBody,
  type EntityFinding,
} from "../api/entities";
import YamlDiffView from "./YamlDiffView";
import { useBlueprints } from "../hooks/useBlueprints";
import { useSourceSync } from "../hooks/useSourceSync";
import { entitySaveErrorMessage } from "../utils/entityForm";
import { canonicalEntityDocumentJson, pickSourceEntityDocument, type EntitySyncTarget } from "../utils/entitySync";
import { entityExportDocument } from "../utils/ontologyExport";
import { relativeTimeAgo } from "../utils/relativeTime";
import { preflightPending } from "../utils/syncReadiness";
import {
  FETCH_URL_ERROR_KEYS,
  isSourceReferenceConflict,
  loadErrorMessage,
  saveErrorMessage,
} from "../utils/saveError";
import { ENTITY_SOURCE_REMOTE } from "../hooks/useEntitySources";

/**
 * The Sync-from-source modal for entities — the `SyncCatalogFileModal.tsx` shape one level
 * over: fetches the remote copy through the SSRF-guarded server fetch, shows which side moved
 * since the last sync (the stored baseline attributes it) plus a diff of the canonical JSON,
 * and overwrites the stored copy on explicit confirmation. Unlike the catalog's repo sync,
 * the server NEVER waives here — a fetched copy failing the blueprint's current rules is
 * refused outright, which this modal pre-flights via `checkEntityImport` so the reader sees
 * the refusal BEFORE confirming rather than only after.
 *
 * Shell + body split: the body mounts only with a non-null target, so its query functions
 * narrow naturally (no `enabled`-laundering casts), while the shell keeps the one Modal
 * mounted for the open/close transition.
 */
export default function SyncEntityModal({
  target,
  onClose,
  onCompleted,
}: {
  /** The entity to sync; null keeps the modal closed. */
  target: EntitySyncTarget | null;
  onClose: () => void;
  /** Fired only after a SUCCESSFUL sync — see the catalog modal for the rationale. */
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
      title={t("entities.sync.title", { identifier: target?.identifier ?? "" })}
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
  target: EntitySyncTarget;
  syncing: boolean;
  onSyncingChange: (syncing: boolean) => void;
  onClose: () => void;
  onCompleted?: () => void;
}) {
  const { t, i18n } = useTranslation();

  const { id } = target;
  const {
    blueprints,
    loading: blueprintsLoading,
    fetching: blueprintsFetching,
    loaded: blueprintsLoaded,
    error: blueprintsError,
    loadError: blueprintsLoadError,
  } = useBlueprints({ freshOnMount: true });

  const detail = useQuery({
    queryKey: ["entities", "detail", id],
    queryFn: () => getEntity(id),
  });
  const syncState = useQuery({
    queryKey: ["entities", "syncState", id],
    queryFn: () => getEntitySyncState(id),
  });
  const blueprint = blueprints.find((b) => b.identifier === detail.data?.blueprint);
  // 2.91.0: when other entities use the same source, a file holding ONE entity under another name is one of them, not a rename.
  const shared = (syncState.data?.sourceEntityCount ?? 1) > 1;
  // The remote side: parse the fetched text and pick this entity's document.
  const pick = useCallback(
    (content: string) => {
      if (!detail.data || !blueprintsLoaded || blueprintsFetching) return null;
      return pickSourceEntityDocument(content, detail.data, blueprints, shared);
    },
    [detail.data, blueprints, blueprintsLoaded, blueprintsFetching, shared],
  );
  const currentJson =
    detail.data && blueprint ? canonicalEntityDocumentJson(entityExportDocument(detail.data, blueprint)) : null;
  const blueprintReady = [blueprintsLoaded, !blueprintsFetching, !blueprintsError, blueprint != null].every(Boolean);
  const sync = useSourceSync({
    id,
    detail,
    syncState,
    // Keyed OUTSIDE the ["entities"] prefix on purpose (see the hook).
    copyKey: "entitySourceCopy",
    fetchCopy: fetchEntityUrl,
    pick,
    canonical: canonicalEntityDocumentJson,
    currentJson,
    checkKey: "entitySourceCheck",
    check: (document: Record<string, unknown>) => checkEntityImport([document], true),
    checkReady: blueprintReady,
    describeFailure: (err: unknown): { message: string; findings: EntityFinding[] } => ({
      message: isSourceReferenceConflict(err) ? t("sync.sourceConflict") : entitySaveErrorMessage(err, t),
      findings: entitySaveFindings(err),
    }),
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
    confirmError,
  } = sync;

  const loading = [
    sync.fetching,
    blueprintsLoading,
    blueprintsFetching,
    preflightPending(blueprint != null && remoteDocument != null, preflight),
  ].some(Boolean);
  const comparisonReady = sync.comparisonReady && blueprintReady;
  function loadErrorText(): string | null {
    if (detail.isError) return loadErrorMessage(detail.error, t);
    if (syncState.isError) return loadErrorMessage(syncState.error, t);
    if (blueprintsError) return loadErrorMessage(blueprintsLoadError, t);
    if (blueprintsLoaded && !blueprintsFetching && detail.data && blueprint == null) {
      return t("entities.editor.blueprintMissing");
    }
    if (sourceFetch.isError) return saveErrorMessage(sourceFetch.error, t, FETCH_URL_ERROR_KEYS);
    if (sourceUrl == null && detail.data) return t("entities.sync.noSource");
    if (detail.data && syncState.data && !sourceStateMatches) return t("entities.sync.sourceStateMismatch");
    if (picked?.error === "parse") return t("entities.sync.parseFailed");
    if (picked?.error === "noMatch" || picked?.error === "otherEntity") {
      if (lastSyncedAt === 0) return t("entities.sync.notYetInFile");
      return t(picked.error === "noMatch" ? "entities.sync.noMatch" : "entities.sync.otherEntity");
    }
    if (picked?.error === "blueprintMismatch") {
      return t("entities.sync.blueprintMismatch", { blueprint: detail.data?.blueprint ?? target.blueprint });
    }
    if (preflight.isError) return loadErrorMessage(preflight.error, t);
    if (preflight.isSuccess && !preflightInvalid && !preflightAccepted) return t("entities.sync.preflightEmpty");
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
      write: () => syncEntity(id, remoteDocument as EntityBody, sourceUrl),
      toast: t("entities.toast.synced"),
      // The modal's own remote queries sit outside these prefixes, so no outbound re-fetch fires.
      refresh: [["entities"], ENTITY_SOURCE_REMOTE],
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

      {loading && <Loader size="sm" role="status" aria-label={t("entities.sync.loadingAria")} />}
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
                {t("entities.sync.inSync")}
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
              label={t("entities.sync.diffLabel")}
              fallbackLabels={{
                tooLarge: t("sync.diffTooLarge"),
                stored: t("sync.diffStoredLabel"),
                replacement: t("sync.diffReplacementLabel"),
              }}
            />
          )}

          {picked && picked.strippedComputed.length > 0 && (
            <Alert color="gray" variant="light">
              {t("ontology.import.strippedComputed", {
                count: picked.strippedComputed.length,
                keys: picked.strippedComputed.join(", "),
              })}
            </Alert>
          )}

          {preflightInvalid && (
            <Alert color="red" variant="light" title={t("sync.refusedTitle")}>
              <Stack gap={4}>
                <Text size="sm">{t("entities.sync.refusedBody")}</Text>
                {(preflightRow?.findings ?? []).length > 0 ? (
                  preflightRow?.findings?.map((finding, i) => (
                    <Text size="sm" key={`${finding.field}-${finding.code}-${i}`}>
                      {finding.field}: {finding.message}
                    </Text>
                  ))
                ) : (
                  <Text size="sm">{preflightRow?.message}</Text>
                )}
              </Stack>
            </Alert>
          )}

          {!inSync && preflightAccepted && (
            <Text size="sm" c="dimmed">
              {t("entities.sync.overwriteWarning")}
            </Text>
          )}
        </>
      )}

      {confirmError != null && (
        <Alert color="red" variant="light" title={t("sync.failed")}>
          <Stack gap={4}>
            {confirmError.findings.length > 0 ? (
              confirmError.findings.map((finding, i) => (
                <Text size="sm" key={`${finding.field}-${finding.code}-${i}`}>
                  {finding.field}: {finding.message}
                </Text>
              ))
            ) : (
              <Text size="sm">{confirmError.message}</Text>
            )}
          </Stack>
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
