import { useState } from "react";
import { Alert, Button, Group, Modal, Radio, Stack, Text } from "@mantine/core";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ALL_ENTITIES_MAX } from "../api/entities";
import {
  applyEntitySourceSync,
  listAllEntitiesOfSource,
  SourceExportChangedError,
  SourceExportTooLargeError,
} from "../api/entitySources";
import { ApiError } from "../api/http";
import { ENTITY_SOURCE_REMOTE } from "../hooks/useEntitySources";
import { applyWrites, type ApplyRun, type PlannedWrite } from "../utils/entitySourceSync";
import EntitySourceSyncResults from "./EntitySourceSyncResults";
import LoadingBlock from "./LoadingBlock";
import type { SourceLocationTarget } from "./SyncEntitySourceModal";

type Mode = "unlink" | "delete";

/**
 * "Delete" of one source location (2.65.0). A location has no row of its own — it lives as long as an entity carries its address —
 * so removing it unlinks its entities or deletes them, through the same apply the sync uses. It asks every time and starts on
 * "Unlink only". It acts on exactly the entities it read when it opened, with the stamps of that read: one linked later stays, and one
 * edited since comes back as changed instead of being deleted. Entities other entities still refer to are refused by the server and listed afterwards with their referrers.
 */
export default function DeleteEntitySourceModal({ target, onClose }: { target: SourceLocationTarget | null; onClose: () => void }) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  return (
    <Modal
      opened={target !== null}
      onClose={() => {
        if (!busy) onClose();
      }}
      title={t("entitySources.delete.title")}
      size="lg"
      centered
    >
      {target !== null && <DeleteBody target={target} onBusyChange={setBusy} onClose={onClose} />}
    </Modal>
  );
}

function DeleteBody({ target, onBusyChange, onClose }: { target: SourceLocationTarget; onBusyChange: (busy: boolean) => void; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [mode, setMode] = useState<Mode>("unlink");
  const [working, setWorking] = useState<{ done: number; total: number } | null>(null);
  const [outcome, setOutcome] = useState<ApplyRun | null>(null);

  // Outside the ["entities"] prefix, and never refreshed by itself: what the dialog shows is what it acts on.
  const held = useQuery({
    queryKey: ["entitySourceDelete", target.key],
    queryFn: () => listAllEntitiesOfSource(target.key),
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  const count = held.data?.length ?? 0;

  function readError(err: unknown): string {
    if (err instanceof SourceExportTooLargeError) return t("entitySources.delete.error.tooLarge", { count: err.total, max: ALL_ENTITIES_MAX });
    if (err instanceof SourceExportChangedError) return t("entitySources.delete.error.changed");
    return t("entitySources.delete.error.loadFailed");
  }

  async function onConfirm() {
    if (working !== null || !held.data) return;
    const writes: PlannedWrite[] = held.data.map((entity) => ({
      key: `m${entity.id}`,
      row: { id: entity.id, blueprint: entity.blueprint, identifier: entity.identifier, status: "MISSING", updatedAt: entity.updatedAt },
      request: { action: mode === "delete" ? "DELETE" : "UNLINK", id: entity.id, expectedUpdatedAt: entity.updatedAt },
    }));
    setWorking({ done: 0, total: writes.length });
    onBusyChange(true);
    try {
      const run = await applyWrites(
        writes,
        (chunk) => applyEntitySourceSync(target.key, chunk),
        (done, total) => setWorking({ done, total }),
      );
      setOutcome(run);
      void queryClient.invalidateQueries({ queryKey: ["entities"] });
      void queryClient.invalidateQueries({ queryKey: ENTITY_SOURCE_REMOTE });
    } finally {
      setWorking(null);
      onBusyChange(false);
    }
  }

  if (outcome !== null) {
    const failure = outcome.failure;
    return (
      <Stack gap="sm">
        <Text fw={600}>{t("entitySources.delete.resultTitle")}</Text>
        {failure !== null && (
          <Alert color="red" variant="light" role="alert">
            {failure.unknown || !(failure.error instanceof ApiError)
              ? t("entitySources.sync.error.applyUnknown")
              : t("entitySources.sync.error.applyRefused")}
          </Alert>
        )}
        <EntitySourceSyncResults outcomes={outcome.outcomes} />
        <Group justify="flex-end">
          <Button onClick={onClose} data-autofocus>
            {t("common.action.close")}
          </Button>
        </Group>
      </Stack>
    );
  }

  return (
    <Stack gap="md">
      <Text size="sm" style={{ overflowWrap: "anywhere" }}>
        {target.sourceUrl}
      </Text>
      {held.isPending && <LoadingBlock py="xs" />}
      {held.data && (
        <>
      <Text size="sm">{t("entitySources.delete.intro")}</Text>
      <Group role="radiogroup" aria-label={t("entitySources.delete.groupLabel")} gap="sm" style={{ flexDirection: "column", alignItems: "flex-start" }}>
        <Radio
          name="source-delete-mode"
          value="unlink"
          checked={mode === "unlink"}
          onChange={() => setMode("unlink")}
          disabled={working !== null}
          label={t("entitySources.delete.unlink", { count })}
        />
        <Radio
          name="source-delete-mode"
          value="delete"
          checked={mode === "delete"}
          onChange={() => setMode("delete")}
          disabled={working !== null}
          label={t("entitySources.delete.removeAll", { count })}
        />
      </Group>
      {mode === "delete" && (
        <Text size="sm" c="dimmed">
          {t("entitySources.delete.warning")}
        </Text>
      )}
        </>
      )}
      <div role="status" aria-live="polite">
        {working !== null && working.total > 0 && <Text size="sm">{t("entitySources.sync.progress", working)}</Text>}
      </div>
      {held.isError && (
        <Alert color="red" variant="light" role="alert">
          {readError(held.error)}
        </Alert>
      )}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} disabled={working !== null} data-autofocus>
          {t("common.action.cancel")}
        </Button>
        <Button color={mode === "delete" ? "red" : undefined} onClick={() => void onConfirm()} loading={working !== null} disabled={count === 0}>
          {t(mode === "delete" ? "entitySources.delete.confirmDelete" : "entitySources.delete.confirmUnlink")}
        </Button>
      </Group>
    </Stack>
  );
}
