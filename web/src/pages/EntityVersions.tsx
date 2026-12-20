import { useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, Navigate, useNavigate, useSearchParams } from "react-router-dom";
import { Alert, Button, List, Paper, Stack, Text, Title } from "@mantine/core";
import { IconLink, IconPencil } from "@tabler/icons-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { Blueprint } from "../api/blueprints";
import { findEntity, type Entity } from "../api/entities";
import { deleteEntityVersion, type EntityVersionSummary } from "../api/entityVersions";
import { ApiError } from "../api/http";
import { isAdmin } from "../api/session";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import EditPageLoadState from "../components/EditPageLoadState";
import EntityFieldHistory from "../components/EntityFieldHistory";
import EntityVersionComparison from "../components/EntityVersionComparison";
import EntityVersionTimeline from "../components/EntityVersionTimeline";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import RestoreVersionModal from "../components/RestoreVersionModal";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import { useCopyEntityVersionsLink } from "../hooks/useCopyEntityLink";
import { useBlueprints } from "../hooks/useBlueprints";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useRestoreVersion } from "../hooks/useRestoreVersion";
import { entityVersionDetailKey, entityVersionFieldsKey, entityVersionListKey, useEntityVersion, useEntityVersionList } from "../hooks/useEntityVersions";
import { isValidBlueprintIdentifier } from "../utils/blueprintFormValidation";
import { isValidEntityIdentifier } from "../utils/entityForm";
import { FIELD_HISTORY_FOCUS, fieldOf, hasUnreadableField, undeclaredFieldPaths } from "../utils/entityFieldHistory";
import { editEntityPath, entitiesPath, entityVersionsPath, entityViewPath, KEEP_FOCUS } from "../utils/entityLinks";
import { resolveComparison, timelineRows, versionRangeOf } from "../utils/entityVersions";
import { FORM_MAX_WIDTH } from "../utils/layout";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";

/** The loaded page: the entity and its blueprint are known. */
function EntityVersionsContent({ entity, blueprint }: { entity: Entity; blueprint: Blueprint }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [search] = useSearchParams();
  const copyLink = useCopyEntityVersionsLink();
  const admin = isAdmin();
  const list = useEntityVersionList(entity.id);

  const stored = useMemo(() => list.data?.map((summary) => summary.version) ?? [], [list.data]);
  const { from, to } = versionRangeOf(search);
  const resolved = useMemo(() => resolveComparison(stored, { from, to }), [stored, from, to]);
  // 2.71.0: the field whose history is shown; the two compared versions (already cached for the comparison) also tell the picker
  // which stored keys the blueprint no longer declares.
  const field = fieldOf(search);
  const unreadableField = hasUnreadableField(search);
  const olderContent = useEntityVersion(entity.id, resolved.older).data;
  const newerContent = useEntityVersion(entity.id, resolved.newer).data;
  const extraFields = useMemo(
    () => undeclaredFieldPaths(blueprint, [olderContent, newerContent]),
    [blueprint, olderContent, newerContent],
  );
  const rows = useMemo(() => timelineRows(list.data ?? []), [list.data]);
  // The review overlay (2.74.0): the entity's own marker, beside its identifier in the header.
  const { statusOf } = useEntityReviewStatus();
  const current = rows.find((row) => row.kind === "version" && row.current);

  // The title keeps the number while the dialog closes (the hook clears its target at once), and
  // after a delete focus goes to the timeline heading itself: the row that held the opener is gone.
  const [askedVersion, setAskedVersion] = useState(0);
  const [deleted, setDeleted] = useState(false);
  const timelineHeading = useRef<HTMLHeadingElement>(null);

  const deletion = useDeleteConfirm<number>({
    mutationFn: async (version) => {
      try {
        await deleteEntityVersion(entity.id, version);
      } catch (error) {
        // A version already gone (a prune or another administrator won): the timeline is stale, refresh it.
        if (error instanceof ApiError && error.status === 404) {
          await queryClient.invalidateQueries({ queryKey: entityVersionListKey(entity.id) });
          // …and so is any field history that listed it.
          await queryClient.invalidateQueries({ queryKey: entityVersionFieldsKey(entity.id) });
        }
        throw error;
      }
    },
    successMessage: t("entityVersions.toast.deleted"),
    onSuccess: async (version) => {
      setDeleted(true);
      // The list goes first, in the cache and in the address, so no comparison asks for the deleted version.
      queryClient.setQueryData<EntityVersionSummary[]>(entityVersionListKey(entity.id), (old) => old?.filter((v) => v.version !== version));
      // A comparison that named the deleted version no longer means anything: go back to the default one.
      if (from === version || to === version) {
        void navigate(entityVersionsPath(entity.blueprint, entity.identifier, { field: fieldOf(search) }), {
          replace: true,
          state: KEEP_FOCUS,
        });
      }
      await queryClient.invalidateQueries({ queryKey: entityVersionListKey(entity.id) });
      // A field history that listed the deleted version is stale too.
      await queryClient.invalidateQueries({ queryKey: entityVersionFieldsKey(entity.id) });
      // Only a copy nothing displays any more is dropped; removing a watched one would fetch it again.
      queryClient.removeQueries({ queryKey: entityVersionDetailKey(entity.id, version), type: "inactive" });
      timelineHeading.current?.focus();
    },
  });

  // 2.78.0: after a restore the page shows the new version against the one before it, and focus goes to the timeline it landed in.
  const [restored, setRestored] = useState(false);
  const restore = useRestoreVersion(entity.id, () => {
    // The page was left while the restore was running: where the person went stays.
    if (timelineHeading.current === null) return;
    setRestored(true);
    void navigate(entityVersionsPath(entity.blueprint, entity.identifier, { field: fieldOf(search) }), {
      replace: true,
      state: KEEP_FOCUS,
    });
    timelineHeading.current.focus();
  });
  const requestRestore = (version: number) => {
    setRestored(false);
    restore.request(version);
  };

  const shownRange = { from: resolved.older, to: resolved.newer, field };
  const actions = (
    <>
      {copyLink && (
        <Button
          variant="default"
          size="sm"
          leftSection={<IconLink size={14} />}
          onClick={() => copyLink(entity.blueprint, entity.identifier, shownRange)}
        >
          {t("entities.link.copy")}
        </Button>
      )}
      <Button component={RouterLink} to={editEntityPath(entity.id)} size="sm" leftSection={<IconPencil size={14} />}>
        {t("common.action.edit")}
      </Button>
    </>
  );

  let content;
  if (list.isLoading) content = <LoadingBlock />;
  else if (list.isError)
    content = (
      <Alert color="red" variant="light">
        {loadErrorMessage(list.error, t)}
      </Alert>
    );
  else if (current === undefined || current.kind !== "version")
    content = <Text c="dimmed">{t("entityVersions.empty")}</Text>;
  else
    content = (
      <>
        <Stack gap="sm">
          <Title order={3} tabIndex={-1} ref={timelineHeading} className="mantine-focus-auto">
            {t("entityVersions.timeline.title")}
          </Title>
          <EntityVersionTimeline
            blueprint={entity.blueprint}
            identifier={entity.identifier}
            rows={rows}
            current={current.summary.version}
            field={field}
            onRestore={requestRestore}
            onDelete={
              admin
                ? (version) => {
                    setAskedVersion(version);
                    setDeleted(false);
                    deletion.requestDelete(version);
                  }
                : undefined
            }
          />
        </Stack>
        <Paper withBorder p="lg" radius="md">
          <EntityVersionComparison
            entityId={entity.id}
            blueprint={blueprint}
            identifier={entity.identifier}
            storedVersions={stored}
            resolved={resolved}
            onRestore={requestRestore}
          />
        </Paper>
        <Paper withBorder p="lg" radius="md">
          <EntityFieldHistory
            entityId={entity.id}
            blueprint={blueprint}
            identifier={entity.identifier}
            field={field}
            extraFields={extraFields}
            unreadable={unreadableField}
            onPick={(picked) =>
              void navigate(
                entityVersionsPath(entity.blueprint, entity.identifier, { from, to, field: picked }),
                picked === null ? undefined : { state: FIELD_HISTORY_FOCUS },
              )
            }
          />
        </Paper>
      </>
    );

  return (
    <Stack gap="md">
      <PageHeader
        title={t("entityVersions.title")}
        description={
          <>
            {blueprint.title || blueprint.identifier} ·{" "}
            <Text span ff="monospace" inherit>
              {entity.identifier}
            </Text>{" "}
            <ReviewStatusIcon status={statusOf(entity.id)} lastReviewedAt={entity.lastReviewedAt} />
          </>
        }
        backTo={{ to: entityViewPath(entity.blueprint, entity.identifier), label: t("entityVersions.backToEntity") }}
        actions={actions}
      />
      {content}
      <RestoreVersionModal restore={restore} entity={entity} blueprint={blueprint} returnFocus={!restored} />
      {admin && (
        <ConfirmDeleteModal
          confirm={deletion}
          title={t("entityVersions.delete.title", { version: askedVersion })}
          returnFocus={!deleted}
          errorTitle={t("entityVersions.delete.errorTitle")}
          body={(version) => (
            <Stack gap="xs">
              <Text>{t("entityVersions.delete.lead", { version })}</Text>
              <List size="sm" spacing={4}>
                <List.Item>{t("entityVersions.delete.otherVersions")}</List.Item>
                <List.Item>{t("entityVersions.delete.history")}</List.Item>
                {entity.sourceUrl != null && <List.Item>{t("entityVersions.delete.source")}</List.Item>}
                <List.Item>{t("entityVersions.delete.origin")}</List.Item>
              </List>
            </Stack>
          )}
          errorMessage={(error) =>
            saveErrorMessage(error, t, {
              forbidden: "entityVersions.delete.forbidden",
              notFound: "entityVersions.delete.notFound",
              conflict: "entityVersions.delete.conflict",
              failedStatus: "common.error.actionFailedStatus",
              failed: "common.error.actionFailed",
            })
          }
        />
      )}
    </Stack>
  );
}

/**
 * An entity's versions (2.70.0), at `/entities/versions?blueprint=&identifier=[&from=&to=]`: the
 * timeline of its stored versions and the comparison of any two. The entity is found by IDENTITY under
 * the entity page's own query key (`["entities","identity",b,i]`), then every version call goes by its id.
 * An identity outside the identifier charsets answers the generic not-found without a request; a deleted,
 * renamed or unknown entity names itself in the entity page's not-found sentence (the server refuses
 * versions of a deleted entity). A bare address goes to the entities list.
 */
export default function EntityVersions() {
  const { t } = useTranslation();
  const [search] = useSearchParams();
  const blueprintName = search.get("blueprint") ?? "";
  const identifier = search.get("identifier") ?? "";
  const hasIdentity = blueprintName !== "" && identifier !== "";
  const validIdentity = isValidBlueprintIdentifier(blueprintName) && isValidEntityIdentifier(identifier);

  const entityQuery = useQuery({
    queryKey: ["entities", "identity", blueprintName, identifier],
    queryFn: () => findEntity(blueprintName, identifier),
    enabled: hasIdentity && validIdentity,
    retry: false,
  });
  const { blueprints, loading: blueprintsLoading, error: blueprintsError, loadError } = useBlueprints();

  if (!hasIdentity) return <Navigate to={entitiesPath(blueprintName || undefined)} replace />;

  const entity = entityQuery.data ?? null;
  const blueprint = entity ? blueprints.find((b) => b.id === entity.blueprintId) : undefined;
  const isLoading = validIdentity && (entityQuery.isLoading || blueprintsLoading);
  const notFound = !validIdentity || (entityQuery.isSuccess && entity === null);
  const blueprintMissing = !isLoading && entity !== null && !blueprintsError && !blueprint;

  if (isLoading || notFound || entityQuery.isError || blueprintsError || blueprintMissing || !entity || !blueprint) {
    const message = !validIdentity
      ? t("entities.notFound")
      : notFound
        ? t("entities.view.notFound", { blueprint: blueprintName, identifier })
        : blueprintMissing
          ? t("entities.editor.blueprintMissing")
          : loadErrorMessage(entityQuery.error ?? loadError, t);
    return (
      <Stack gap="md">
        <PageHeader title={t("entityVersions.title")} backTo={{ to: entitiesPath(), label: t("entities.backToList") }} />
        <Paper withBorder p="xl" maw={FORM_MAX_WIDTH}>
          <EditPageLoadState isLoading={isLoading} message={message} backTo={entitiesPath()} backLabel={t("entities.backToList")} />
        </Paper>
      </Stack>
    );
  }

  return <EntityVersionsContent key={entity.id} entity={entity} blueprint={blueprint} />;
}
