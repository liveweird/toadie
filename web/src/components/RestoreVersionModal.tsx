import { useEffect, useMemo } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Group, List, Modal, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Blueprint } from "../api/blueprints";
import { entitySaveFindings, type Entity } from "../api/entities";
import type { EntityRestoreCheck, EntityVersion } from "../api/entityVersions";
import { ApiError } from "../api/http";
import { entityVersionListKey, useEntityRestoreCheck, useEntityVersion } from "../hooks/useEntityVersions";
import type { RestoreVersion } from "../hooks/useRestoreVersion";
import { editEntityFromVersionPath } from "../utils/entityLinks";
import { diffVersions } from "../utils/entityVersionDiff";
import { isEntityChanged, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import EntityFindingsAlert from "./EntityFindingsAlert";
import EntityVersionFieldDiff from "./EntityVersionFieldDiff";
import LoadingBlock from "./LoadingBlock";

function isNotStored(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404;
}

/** What changes from now to the restored state: the current version beside the content the server says it would store. */
function RestorePreview({
  current,
  blueprint,
  check,
  version,
}: {
  current: EntityVersion;
  blueprint: Blueprint;
  check: EntityRestoreCheck;
  version: number;
}) {
  const { t } = useTranslation();
  const comparison = useMemo(() => diffVersions(current, check.content, blueprint), [current, check.content, blueprint]);
  const changed = comparison.counts.added + comparison.counts.removed + comparison.counts.changed;
  return (
    <Stack gap="md">
      <Text size="sm">{t("entityVersions.restore.summary", { count: changed })}</Text>
      {changed === 0 && (
        <Text size="sm" c="dimmed">
          {t("entityVersions.comparison.noDifferenceHint")}
        </Text>
      )}
      <EntityVersionFieldDiff
        fields={comparison.fields}
        blueprint={blueprint}
        older={check.currentVersion}
        newer={version}
        showUnchanged={false}
        columnLabels={{
          older: t("entityVersions.restore.columnNow", { version: check.currentVersion }),
          newer: t("entityVersions.restore.columnAfter", { version }),
        }}
      />
    </Stack>
  );
}

/** The dialog's content, mounted only while it is open so every opening checks anew. */
function RestoreBody({
  restore,
  version,
  entity,
  blueprint,
}: {
  restore: RestoreVersion;
  version: number;
  entity: Entity;
  blueprint: Blueprint;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { cancel, confirm, mutation } = restore;
  const query = useEntityRestoreCheck(entity.id, version);
  // The identifier the entity had in that version: the check answers the one it keeps.
  const stored = useEntityVersion(entity.id, version).data;
  const check = query.data;
  const currentQuery = useEntityVersion(entity.id, check?.currentVersion ?? null);
  const current = currentQuery.data;
  const loadError = query.error ?? currentQuery.error;

  const gone = isNotStored(query.error) || isNotStored(mutation.error);
  const changed = mutation.isError && isEntityChanged(mutation.error);
  const refused = entitySaveFindings(mutation.error);
  const findings = refused.length > 0 ? refused : (check?.findings ?? []);
  const failed = mutation.isError && !changed && !gone && refused.length === 0;
  const nothing = check !== undefined && check.changedFields === 0;
  // Never before the comparison is on screen: the person confirms what they read.
  const restorable = check !== undefined && current !== undefined && !query.isFetching && !gone && !changed && !nothing && findings.length === 0;

  // Deleted by an administrator or pruned meanwhile: the timeline behind the dialog still lists it.
  useEffect(() => {
    if (gone) void queryClient.invalidateQueries({ queryKey: entityVersionListKey(entity.id) });
  }, [gone, queryClient, entity.id]);

  function compareAgain() {
    mutation.reset();
    // The whole entity, not the check alone: its source link and its timeline may be what changed.
    void queryClient.invalidateQueries({ queryKey: ["entities"] });
  }

  let body;
  if (gone) {
    body = (
      <Alert color="orange" variant="light">
        {t("entityVersions.comparison.missing", { version })}
      </Alert>
    );
  } else if (loadError !== null) {
    body = (
      <Alert color="red" variant="light">
        {loadErrorMessage(loadError, t)}
      </Alert>
    );
  } else if (!check || !current || query.isFetching) {
    body = <LoadingBlock />;
  } else if (nothing) {
    body = <Text>{t("entityVersions.restore.nothing", { version })}</Text>;
  } else {
    body = (
      <>
        {changed && (
          <Alert color="orange" variant="light" title={t("entityVersions.restore.changedTitle")}>
            {t("entityVersions.restore.changed")}
          </Alert>
        )}
        {findings.length > 0 && (
          <EntityFindingsAlert
            title={t("entityVersions.restore.refusedTitle", { version })}
            body={t("entityVersions.restore.refusedBody")}
            findings={findings}
          />
        )}
        {failed && (
          <Alert color="red" variant="light" title={t("entityVersions.restore.failedTitle")}>
            {saveErrorMessage(mutation.error, t, {
              invalid: "entityVersions.restore.invalid",
              failedStatus: "common.error.actionFailedStatus",
              failed: "common.error.actionFailed",
            })}
          </Alert>
        )}
        {/* What the restore would do: only while it can be done. */}
        {findings.length === 0 && (
          <List size="sm" spacing={4}>
            <List.Item>{t("entityVersions.restore.newVersion")}</List.Item>
            {stored && stored.identifier !== check.content.identifier && (
              <List.Item>
                {t("entityVersions.restore.identifier", { old: stored.identifier, current: check.content.identifier })}
              </List.Item>
            )}
            {entity.sourceUrl != null && <List.Item>{t("entityVersions.restore.source")}</List.Item>}
          </List>
        )}
        <RestorePreview current={current} blueprint={blueprint} check={check} version={version} />
      </>
    );
  }

  return (
    <Stack gap="md">
      {body}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={cancel} disabled={mutation.isPending}>
          {restorable || changed || findings.length > 0 ? t("common.action.cancel") : t("common.action.close")}
        </Button>
        {changed && <Button onClick={compareAgain}>{t("entityVersions.restore.compareAgain")}</Button>}
        {!changed && !gone && !nothing && findings.length > 0 && (
          <Button component={RouterLink} to={editEntityFromVersionPath(entity.id, version)}>
            {t("entityVersions.restore.openEditor")}
          </Button>
        )}
        {restorable && (
          <Button onClick={() => confirm(check.updatedAt)} loading={mutation.isPending}>
            {t("entityVersions.restore.confirm")}
          </Button>
        )}
      </Group>
    </Stack>
  );
}

/**
 * The restore dialog (2.78.0), driven by `useRestoreVersion`: what changes from now to the restored state, what stays as it is, and —
 * when the version no longer fits — the server's reasons with the editor as the way out instead of the confirm button. The confirm
 * carries the stamp of the entity the dialog compared; when someone changed it meanwhile the person compares again first.
 */
export default function RestoreVersionModal({
  restore,
  entity,
  blueprint,
  returnFocus,
}: {
  restore: RestoreVersion;
  entity: Entity;
  blueprint: Blueprint;
  /** False once the restore succeeded: the page then places focus itself. */
  returnFocus: boolean;
}) {
  const { t } = useTranslation();
  const { version, opened, cancel } = restore;
  return (
    <Modal
      opened={opened}
      onClose={cancel}
      returnFocus={returnFocus}
      size="xl"
      centered
      title={t("entityVersions.restore.title", { version: version ?? 0 })}
    >
      {version !== null && <RestoreBody restore={restore} version={version} entity={entity} blueprint={blueprint} />}
    </Modal>
  );
}
