import { useTranslation } from "react-i18next";
import { Navigate, useParams, useSearchParams } from "react-router-dom";
import { Paper, Stack } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { findEntity } from "../api/entities";
import EditPageLoadState from "../components/EditPageLoadState";
import EntityHistory from "../components/EntityHistory";
import EntityRules from "../components/EntityRules";
import EntityView from "../components/EntityView";
import PageHeader from "../components/PageHeader";
import { useBlueprints } from "../hooks/useBlueprints";
import { useConformanceEnabled } from "../hooks/useConformanceEnabled";
import { isValidBlueprintIdentifier } from "../utils/blueprintFormValidation";
import { isValidEntityIdentifier } from "../utils/entityForm";
import { entitiesPath } from "../utils/entityLinks";
import { FORM_MAX_WIDTH } from "../utils/layout";
import { loadErrorMessage } from "../utils/saveError";

/**
 * The read-only entity page (2.44.0), mounted at BOTH public addresses — `/entities/:blueprint/:identifier`
 * and `/entities/view?blueprint=…&identifier=…` — and resolving the entity by IDENTITY
 * (`GET /api/v1/entities?blueprint=&identifier=`), never by its numeric id. An identity that
 * cannot be a real one (outside the identifier charsets) answers the generic not-found without a
 * request and without echoing the address; an identity that matches nothing (deleted, renamed,
 * another instance) names itself in a not-found sentence. No identity at all goes to the list.
 */
export default function ViewEntity() {
  const { t } = useTranslation();
  const params = useParams<{ blueprint: string; identifier: string }>();
  const [search] = useSearchParams();
  const blueprintName = params.blueprint ?? search.get("blueprint") ?? "";
  const identifier = params.identifier ?? search.get("identifier") ?? "";
  const hasIdentity = blueprintName !== "" && identifier !== "";
  const validIdentity = isValidBlueprintIdentifier(blueprintName) && isValidEntityIdentifier(identifier);

  const entityQuery = useQuery({
    queryKey: ["entities", "identity", blueprintName, identifier],
    queryFn: () => findEntity(blueprintName, identifier),
    enabled: hasIdentity && validIdentity,
    retry: false,
  });
  const { blueprints, loading: blueprintsLoading, error: blueprintsError, loadError } = useBlueprints();
  const conformanceEnabled = useConformanceEnabled();

  // A half address keeps what it has: a blueprint alone opens that blueprint's list.
  if (!hasIdentity) return <Navigate to={entitiesPath(blueprintName || undefined)} replace />;

  const entity = entityQuery.data ?? null;
  const blueprint = entity ? blueprints.find((b) => b.id === entity.blueprintId) : undefined;
  const isLoading = validIdentity && (entityQuery.isLoading || blueprintsLoading);
  const notFound = !validIdentity || (entityQuery.isSuccess && entity === null);
  // The entity loaded fine and the registry loaded fine, but the entity's own blueprint is not among its rows.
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
        <PageHeader title={t("entities.view.title")} backTo={{ to: entitiesPath(), label: t("entities.backToList") }} />
        <Paper withBorder p="xl" maw={FORM_MAX_WIDTH}>
          <EditPageLoadState
            isLoading={isLoading}
            message={message}
            backTo={entitiesPath()}
            backLabel={t("entities.backToList")}
          />
        </Paper>
      </Stack>
    );
  }

  return (
    <EntityView
      key={entity.id}
      entity={entity}
      blueprint={blueprint}
      rules={
        conformanceEnabled ? (
          <EntityRules entityId={entity.id} blueprint={entity.blueprint} identifier={entity.identifier} />
        ) : undefined
      }
      history={<EntityHistory entity={entity} blueprint={blueprint} />}
    />
  );
}
