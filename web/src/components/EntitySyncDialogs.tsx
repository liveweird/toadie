import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { getEntitySyncState } from "../api/entities";
import type { EntitySyncTarget } from "../utils/entitySync";
import SourceScopeModal from "./SourceScopeModal";
import SyncEntityModal from "./SyncEntityModal";
import SyncEntitySourceModal, { type SyncedLocation } from "./SyncEntitySourceModal";

/** The answer, held with the target it was given for, so a new target asks again. The location is a snapshot: a sync may unlink the entity. */
type Answer = { target: EntitySyncTarget } & ({ scope: "entity" } | { scope: "source"; location: SyncedLocation });

/**
 * "Sync from source" on one entity (2.91.0): first the question whether to sync just this entity or everything in its source file, then
 * the matching dialog. It always asks, because the file may hold entities Toadie does not know yet.
 */
export default function EntitySyncDialogs({
  target,
  onClose,
  onCompleted,
  onSourceApplied,
}: {
  target: EntitySyncTarget | null;
  onClose: () => void;
  /** Fired after this one entity was synced. */
  onCompleted?: () => void;
  /** Fired after a whole-file sync wrote something, with the ids of the entities whose stored copy may have changed. */
  onSourceApplied?: (changedIds: ReadonlySet<number>) => void;
}) {
  const { t } = useTranslation();
  const [answer, setAnswer] = useState<Answer | null>(null);
  const given = target !== null && answer?.target === target ? answer : null;
  const asking = target !== null && given === null;
  const state = useQuery({
    queryKey: ["entities", "syncState", target?.id],
    queryFn: () => getEntitySyncState(target?.id ?? 0),
    enabled: asking,
    staleTime: 0,
    refetchOnWindowFocus: false,
  });
  const { sourceKey, sourceUrl, sourceEntityCount } = state.data ?? {};
  const location = sourceKey !== undefined && sourceUrl !== undefined ? { key: sourceKey, sourceUrl } : null;
  const settled = !state.isFetching;

  return (
    <>
      <SourceScopeModal
        opened={asking}
        title={t("entities.sync.title", { identifier: target?.identifier ?? "" })}
        sourceUrl={sourceUrl ?? target?.sourceUrl ?? ""}
        groupLabel={t("entities.sync.scope.groupLabel")}
        labels={{ entity: t("entities.scope.entity"), source: t("entities.scope.source") }}
        hints={{
          entity: t("entities.sync.scope.entityHint"),
          source: t("entities.sync.scope.sourceHint", { count: sourceEntityCount ?? 1 }),
        }}
        initial="entity"
        // Read, but without a source: somebody unlinked the entity since the page loaded.
        sourceUnavailable={settled && location === null ? t(state.isError ? "entities.scope.unavailable" : "entities.sync.noSource") : null}
        loading={!settled}
        confirmLabel={t("common.action.continue")}
        onConfirm={(scope) => {
          if (target === null) return;
          if (scope === "source" && location !== null) setAnswer({ target, scope, location });
          else setAnswer({ target, scope: "entity" });
        }}
        onClose={onClose}
      />
      <SyncEntityModal target={given?.scope === "entity" ? target : null} onClose={onClose} onCompleted={onCompleted} />
      <SyncEntitySourceModal
        target={given?.scope === "source" ? given.location : null}
        onClose={onClose}
        onApplied={onSourceApplied}
      />
    </>
  );
}
