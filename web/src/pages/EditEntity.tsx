import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, Navigate, useParams } from "react-router-dom";
import { Button, Paper, Stack, Tooltip } from "@mantine/core";
import { IconClockCheck, IconHistory, IconRefresh } from "@tabler/icons-react";
import { useForm } from "@mantine/form";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { Blueprint } from "../api/blueprints";
import { getEntity, updateEntity, type Entity } from "../api/entities";
import { ApiError } from "../api/http";
import EditPageLoadState from "../components/EditPageLoadState";
import EntityEditor from "../components/EntityEditor";
import EntityHistory from "../components/EntityHistory";
import EntityRules from "../components/EntityRules";
import MarkReviewedModal from "../components/MarkReviewedModal";
import PageHeader from "../components/PageHeader";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import SyncEntityModal from "../components/SyncEntityModal";
import SyncStateText, { syncStateSource } from "../components/SyncStateText";
import { useBlueprints } from "../hooks/useBlueprints";
import { useConformanceEnabled } from "../hooks/useConformanceEnabled";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useEntitySave } from "../hooks/useEntitySave";
import { useMarkReviewed } from "../hooks/useMarkReviewed";
import { computedValuesOf } from "../utils/computedProperties";
import { entityFormValidation, fromEntityResponse, teamValuesOf, type EntityFormValues } from "../utils/entityForm";
import { toSyncTarget, type EntitySyncTarget } from "../utils/entitySync";
import { entitiesPath, entityVersionsPath } from "../utils/entityLinks";
import { FORM_MAX_WIDTH } from "../utils/layout";
import { loadErrorMessage } from "../utils/saveError";

/** Mounted only once the entity AND its blueprint are both resolved — the CreateEntity split. */
function EditEntityForm({ entity, blueprint }: { entity: Entity; blueprint: Blueprint }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const form = useForm<EntityFormValues>({
    initialValues: fromEntityResponse(entity, blueprint),
    validate: entityFormValidation(t, blueprint),
    validateInputOnBlur: true,
  });
  const save = useEntitySave({
    blueprint,
    saveRequest: (body) => updateEntity(entity.id, body),
    toastKey: "entities.toast.saved",
    storedSourceUrl: entity.sourceUrl,
  });
  const [syncTarget, setSyncTarget] = useState<EntitySyncTarget | null>(null);
  const conformanceEnabled = useConformanceEnabled();
  const { statusOf } = useEntityReviewStatus();
  // The `updatedAt` of the copy the form was seeded from (2.72.0): "Mark as reviewed" vouches for THAT copy. A
  // background refetch moves `entity` but never the form, so the mark sends the pinned value and the server refuses
  // (409) when someone changed the entity since — only a re-seed (a sync, or the 409's Reload) moves the pin.
  const [shownUpdatedAt, setShownUpdatedAt] = useState(entity.updatedAt);
  const markReviewed = useMarkReviewed(() => {
    // The form is clean whenever the modal opened; if it somehow is not, the person's input wins and nothing is re-seeded.
    if (!form.isDirty()) void reseedFromServer();
  });

  /**
   * Re-seed the form after a sync replaced the stored document underneath it — the
   * `EditCatalogFile.tsx#reseedFromServer` idiom verbatim, one level over: Mantine's
   * `initialize` is a one-shot latch, so without this the fields (and their dirty baseline)
   * would keep showing the pre-sync document and a later Save would silently revert the sync.
   */
  async function reseedFromServer() {
    try {
      const fresh = await queryClient.fetchQuery({
        queryKey: ["entities", "detail", entity.id],
        queryFn: () => getEntity(entity.id),
        retry: false,
        staleTime: 0,
      });
      const values = fromEntityResponse(fresh, blueprint);
      setShownUpdatedAt(fresh.updatedAt);
      form.setInitialValues(values);
      form.setValues(values);
      form.resetDirty();
    } catch {
      // Nothing to add — a failed re-read simply leaves the (now possibly stale) form as is;
      // the next load of this page will show the real state.
    }
  }

  const dirty = form.isDirty();
  const actions = (
    <>
      <ReviewStatusIcon status={statusOf(entity.id)} lastReviewedAt={entity.lastReviewedAt} />
      <SyncStateText file={syncStateSource(entity)} />
      <Tooltip label={t("entityReview.mark.unsaved")} disabled={!dirty} events={{ hover: true, focus: true, touch: false }}>
        {/* Not natively disabled: the button stays focusable, so the tooltip's reason reaches a keyboard too. */}
        <Button
          variant="default"
          size="sm"
          leftSection={<IconClockCheck size={14} />}
          data-disabled={dirty || undefined}
          aria-disabled={dirty}
          onClick={() => {
            if (!dirty) markReviewed.request({ id: entity.id, identifier: entity.identifier, updatedAt: shownUpdatedAt });
          }}
        >
          {t("entityReview.markAction")}
        </Button>
      </Tooltip>
      <Button
        variant="default"
        size="sm"
        leftSection={<IconRefresh size={14} />}
        onClick={() => setSyncTarget(toSyncTarget(entity))}
        disabled={entity.sourceUrl == null}
      >
        {t("sync.action")}
      </Button>
      <Button
        component={RouterLink}
        to={entityVersionsPath(entity.blueprint, entity.identifier)}
        variant="default"
        size="sm"
        leftSection={<IconHistory size={14} />}
      >
        {t("entityVersions.title")}
      </Button>
    </>
  );

  return (
    <>
      <EntityEditor
        title={t("entities.editEntity")}
        submitLabel={t("common.action.save")}
        blueprint={blueprint}
        form={form}
        onSubmit={save.onSubmit}
        error={save.error}
        submitting={save.submitting}
        staleFindings={entity.findings}
        saveFindings={save.findings}
        computedTeam={teamValuesOf(entity.team)}
        computed={computedValuesOf(entity, blueprint)}
        actions={actions}
        rules={
          conformanceEnabled ? (
            <EntityRules entityId={entity.id} blueprint={entity.blueprint} identifier={entity.identifier} />
          ) : undefined
        }
        history={<EntityHistory entity={entity} blueprint={blueprint} />}
      />
      <MarkReviewedModal review={markReviewed} />
      <SyncEntityModal
        target={syncTarget}
        onClose={() => setSyncTarget(null)}
        onCompleted={() => void reseedFromServer()}
      />
    </>
  );
}

export default function EditEntity() {
  const { t } = useTranslation();
  const params = useParams<{ id: string }>();
  const id = Number(params.id);
  const idIsValid = Number.isFinite(id) && id > 0;

  const entityQuery = useQuery({
    queryKey: ["entities", "detail", id],
    queryFn: () => getEntity(id),
    enabled: idIsValid,
    retry: false,
  });
  const { blueprints, loading: blueprintsLoading, error: blueprintsError } = useBlueprints();

  if (!idIsValid) return <Navigate to={entitiesPath()} replace />;

  const notFound = entityQuery.isError && entityQuery.error instanceof ApiError && entityQuery.error.status === 404;
  const blueprint = entityQuery.data ? blueprints.find((b) => b.id === entityQuery.data.blueprintId) : undefined;
  const isLoading = entityQuery.isLoading || blueprintsLoading;
  // The entity loaded fine and the blueprint registry loaded fine, but the entity's own
  // blueprint isn't among the results (deleted since) — a distinct case from a load failure.
  const blueprintMissing =
    !isLoading && !entityQuery.isError && !blueprintsError && entityQuery.data !== undefined && !blueprint;
  const isError = entityQuery.isError || blueprintsError || blueprintMissing;

  if (isLoading || isError || !entityQuery.data || !blueprint) {
    return (
      <Stack gap="md">
        <PageHeader title={t("entities.editEntity")} backTo={{ to: entitiesPath(), label: t("entities.backToList") }} />
        <Paper withBorder p="xl" maw={FORM_MAX_WIDTH}>
          <EditPageLoadState
            isLoading={isLoading}
            message={
              notFound
                ? t("entities.notFound")
                : blueprintMissing
                  ? t("entities.editor.blueprintMissing")
                  : loadErrorMessage(entityQuery.error, t)
            }
            backTo={entitiesPath()}
            backLabel={t("entities.backToList")}
          />
        </Paper>
      </Stack>
    );
  }

  return <EditEntityForm entity={entityQuery.data} blueprint={blueprint} />;
}
