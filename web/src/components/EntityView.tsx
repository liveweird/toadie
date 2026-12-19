import { useMemo, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { Anchor, Button, Fieldset, Grid, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { IconClockCheck, IconHistory, IconLink, IconPencil } from "@tabler/icons-react";
import type { Blueprint } from "../api/blueprints";
import type { Entity } from "../api/entities";
import { useCopyEntityLink } from "../hooks/useCopyEntityLink";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useMarkReviewed } from "../hooks/useMarkReviewed";
import { computedDefinitions, computedPropertyIds, computedValuesOf } from "../utils/computedProperties";
import { entityFindingMessage, indexEntityFindings, type EntityFieldFindings } from "../utils/entityFieldFindings";
import { teamValuesOf } from "../utils/entityForm";
import { actorName } from "../utils/entityFieldLabels";
import { editEntityPath, entitiesPath, entityVersionsPath } from "../utils/entityLinks";
import { plainValueText, relationValuesOf, unknownPropertyIds } from "../utils/entityView";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { TEAM_BLUEPRINT } from "../utils/systemBlueprints";
import { blueprintTier, propertyTier, relationTier } from "../utils/tiers";
import EntityComputedFieldset from "./EntityComputedFieldset";
import EntityComputedValue from "./EntityComputedValue";
import EntityFindingsAlert from "./EntityFindingsAlert";
import EntityFindingsBadge from "./EntityFindingsBadge";
import EntityPropertyValue from "./EntityPropertyValue";
import EntityRefLink from "./EntityRefLink";
import ExternalValueLink from "./ExternalValueLink";
import MarkReviewedModal from "./MarkReviewedModal";
import PageHeader from "./PageHeader";
import ReviewStatusIcon from "./ReviewStatusIcon";
import SyncStateText, { syncStateSource } from "./SyncStateText";
import TierLabel from "./TierLabel";
import { httpLink } from "../utils/conformance";
import classes from "../theme.module.css";

const DASH = (
  <Text c="dimmed" size="sm">
    —
  </Text>
);

/** One labelled row of the page: the label, the value, then — orange, the server's own wording — each finding of that field. */
function FieldRow({
  label,
  findings = [],
  children,
}: {
  label: ReactNode;
  findings?: ReturnType<EntityFieldFindings["forField"]>;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <Stack gap={4}>
      <Text size="sm" fw={500}>
        {label}
      </Text>
      {children}
      {findings.map((finding, i) => (
        <Text size="xs" key={`${finding.code}-${i}`} className={classes.findingMessage}>
          {entityFindingMessage(finding, t)}
        </Text>
      ))}
    </Stack>
  );
}

function PropertiesSection({ entity, blueprint, findings }: { entity: Entity; blueprint: Blueprint; findings: EntityFieldFindings }) {
  const { t } = useTranslation();
  const stored = entity.properties as Record<string, unknown>;
  const schemaIds = Object.keys(blueprint.schema.properties);
  const unknownIds = unknownPropertyIds(entity, schemaIds, computedPropertyIds(blueprint));
  if (schemaIds.length === 0 && unknownIds.length === 0) return null;
  return (
    <Fieldset legend={t("entities.section.properties")}>
      <Stack gap="md">
        {schemaIds.map((id) => {
          const definition = blueprint.schema.properties[id];
          const fieldFindings = findings.forField(`properties.${id}`);
          return (
            <FieldRow
              key={id}
              label={<TierLabel tier={propertyTier(blueprint, id)}>{definition.title ?? id}</TierLabel>}
              findings={fieldFindings}
            >
              <EntityPropertyValue value={stored[id]} definition={definition} plain={fieldFindings.length > 0} />
            </FieldRow>
          );
        })}
        {unknownIds.map((id) => (
          <FieldRow key={id} label={id} findings={findings.forField(`properties.${id}`)}>
            <EntityComputedValue value={stored[id]} definition={{}} />
            <Text size="xs" c="dimmed">
              {t("entities.view.unknownProperty")}
            </Text>
          </FieldRow>
        ))}
      </Stack>
    </Fieldset>
  );
}

function RelationsSection({ entity, blueprint, findings }: { entity: Entity; blueprint: Blueprint; findings: EntityFieldFindings }) {
  const { t } = useTranslation();
  const ids = Object.keys(blueprint.relations);
  if (ids.length === 0) return null;
  return (
    <Fieldset legend={t("entities.section.relations")}>
      <Stack gap="md">
        {ids.map((id) => {
          const definition = blueprint.relations[id];
          const values = relationValuesOf(entity, id);
          const fieldFindings = findings.forField(`relations.${id}`);
          return (
            <FieldRow
              key={id}
              label={<TierLabel tier={relationTier(blueprint, id)}>{definition.title}</TierLabel>}
              findings={fieldFindings}
            >
              {values.length === 0 ? (
                DASH
              ) : fieldFindings.length > 0 ? (
                <Text size="sm" c="dimmed" style={{ overflowWrap: "anywhere" }}>
                  {values.join(", ")}
                </Text>
              ) : (
                <Group gap="sm">
                  {values.map((value) => (
                    <EntityRefLink key={value} blueprint={definition.target} identifier={value} />
                  ))}
                </Group>
              )}
            </FieldRow>
          );
        })}
      </Stack>
    </Fieldset>
  );
}

function TeamRow({ entity, blueprint, findings }: { entity: Entity; blueprint: Blueprint; findings: EntityFieldFindings }) {
  const { t } = useTranslation();
  const ownership = blueprint.ownership;
  const inherited = ownership?.type === "Inherited";
  const values = teamValuesOf(entity.team);
  const fieldFindings = findings.forField("team");
  return (
    <FieldRow label={ownership?.title ?? t("entities.field.team")} findings={fieldFindings}>
      {values.length === 0 ? (
        <Text size="sm" c="dimmed">
          {inherited ? t("entities.field.teamInheritedEmpty") : "—"}
        </Text>
      ) : fieldFindings.length > 0 ? (
        <Text size="sm" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {plainValueText(values)}
        </Text>
      ) : (
        <Group gap="sm">
          {values.map((value) => (
            <EntityRefLink key={value} blueprint={TEAM_BLUEPRINT} identifier={value} />
          ))}
        </Group>
      )}
      {inherited && (
        <Text size="xs" c="dimmed">
          {t("entities.view.teamInherited", { path: ownership.path ?? "" })}
        </Text>
      )}
    </FieldRow>
  );
}

/** When the entity was last reviewed and by whom ("Never reviewed" for a row written without a reviewer). */
function LastReviewed({ entity }: { entity: Entity }) {
  const { t, i18n } = useTranslation();
  if (entity.lastReviewedAt <= 0) {
    return (
      <Text size="sm" c="dimmed">
        {t("entityReview.never")}
      </Text>
    );
  }
  const when = relativeTimeAgo(entity.lastReviewedAt, i18n.language);
  const who =
    entity.reviewerName === undefined
      ? null
      : actorName(entity.reviewerName, entity.reviewerDeleted ?? false, entity.reviewerServiceAccount ?? false, t);
  return (
    <Text size="sm" title={formatDateTime(entity.lastReviewedAt, i18n.language)}>
      {who === null ? when : t("entityReview.lastReviewedBy", { when, name: who })}
    </Text>
  );
}

function DetailsPanel({ entity, blueprint, findings }: { entity: Entity; blueprint: Blueprint; findings: EntityFieldFindings }) {
  const { t, i18n } = useTranslation();
  const source = entity.sourceUrl;
  const link = source === undefined ? null : httpLink(source);
  return (
    <Paper withBorder p="lg" radius="md">
      <Stack gap="md">
        <Title order={3}>{t("entities.view.details")}</Title>
        <FieldRow label={t("entities.field.blueprint")}>
          <Anchor component={RouterLink} to={entitiesPath(blueprint.identifier)} size="sm">
            <TierLabel tier={blueprintTier(blueprint)}>{blueprint.title || blueprint.identifier}</TierLabel>
          </Anchor>
        </FieldRow>
        <FieldRow label={t("entities.field.identifier")}>
          <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere" }}>
            {entity.identifier}
          </Text>
        </FieldRow>
        {entity.icon && (
          <FieldRow label={t("entities.field.icon")}>
            <Text size="sm">{entity.icon}</Text>
          </FieldRow>
        )}
        <TeamRow entity={entity} blueprint={blueprint} findings={findings} />
        <FieldRow label={t("entities.field.sourceUrl")}>
          {source === undefined ? DASH : <ExternalValueLink item={{ text: link?.href ?? source, link }} />}
        </FieldRow>
        <FieldRow label={t("entities.field.lastSync")}>
          <SyncStateText file={syncStateSource(entity)} />
        </FieldRow>
        <FieldRow label={t("entities.field.updated")}>
          <Text size="sm" title={formatDateTime(entity.updatedAt, i18n.language)}>
            {relativeTimeAgo(entity.updatedAt, i18n.language)}
          </Text>
        </FieldRow>
        <FieldRow label={t("entityReview.lastReviewed")}>
          <LastReviewed entity={entity} />
        </FieldRow>
      </Stack>
    </Paper>
  );
}

/**
 * The read-only entity page (2.44.0): the entity's properties (computed ones in their own
 * section), relations as links to the related entities' pages, its details (blueprint, team,
 * source, sync), any findings, and — passed by the caller — the Rules and History sections the
 * editor carries too. Edit opens the id-based editor; Copy link puts the identity address on the
 * clipboard. A field with a finding shows its value as plain text, never a link, plus the
 * server's message.
 */
export default function EntityView({
  entity,
  blueprint,
  rules,
  history,
}: {
  entity: Entity;
  blueprint: Blueprint;
  /** The ADR rules the entity is in scope of — passed only while ADR conformance is enabled. */
  rules?: ReactNode;
  history?: ReactNode;
}) {
  const { t } = useTranslation();
  const copyLink = useCopyEntityLink();
  const { statusOf } = useEntityReviewStatus();
  const markReviewed = useMarkReviewed();
  const findings = useMemo(() => indexEntityFindings(entity.findings), [entity.findings]);
  const definitions = computedDefinitions(blueprint);
  const actions = (
    <>
      <EntityFindingsBadge findings={entity.findings} />
      <Button
        variant="default"
        size="sm"
        leftSection={<IconClockCheck size={14} />}
        onClick={() => markReviewed.request({ id: entity.id, identifier: entity.identifier, updatedAt: entity.updatedAt })}
      >
        {t("entityReview.markAction")}
      </Button>
      {copyLink && (
        <Button
          variant="default"
          size="sm"
          leftSection={<IconLink size={14} />}
          onClick={() => copyLink(entity.blueprint, entity.identifier)}
        >
          {t("entities.link.copy")}
        </Button>
      )}
      <Button
        component={RouterLink}
        to={entityVersionsPath(entity.blueprint, entity.identifier)}
        variant="default"
        size="sm"
        leftSection={<IconHistory size={14} />}
      >
        {t("entityVersions.title")}
      </Button>
      <Button component={RouterLink} to={editEntityPath(entity.id)} size="sm" leftSection={<IconPencil size={14} />}>
        {t("common.action.edit")}
      </Button>
    </>
  );
  return (
    <Stack gap="md">
      <PageHeader
        title={entity.title}
        titleMarker={<ReviewStatusIcon status={statusOf(entity.id)} lastReviewedAt={entity.lastReviewedAt} />}
        description={
          <>
            {blueprint.title || blueprint.identifier} ·{" "}
            <Text span ff="monospace" inherit>
              {entity.identifier}
            </Text>
          </>
        }
        backTo={{ to: entitiesPath(blueprint.identifier), label: t("entities.backToList") }}
        actions={actions}
      />
      {entity.findings.length > 0 && (
        <EntityFindingsAlert
          title={t("entities.staleTitle")}
          body={t("entities.view.staleBody")}
          findings={entity.findings}
        />
      )}
      <Grid>
        <Grid.Col span={{ base: 12, md: 7 }}>
          <Paper withBorder p="lg" radius="md">
            <Stack gap="md">
              <PropertiesSection entity={entity} blueprint={blueprint} findings={findings} />
              <RelationsSection entity={entity} blueprint={blueprint} findings={findings} />
              {definitions.length > 0 && (
                <EntityComputedFieldset definitions={definitions} values={computedValuesOf(entity, blueprint)} hint={false} />
              )}
            </Stack>
          </Paper>
        </Grid.Col>
        <Grid.Col span={{ base: 12, md: 5 }}>
          <DetailsPanel entity={entity} blueprint={blueprint} findings={findings} />
        </Grid.Col>
        {rules && (
          <Grid.Col span={12}>
            <Paper withBorder p="lg" radius="md">
              <Stack>
                <Title order={3}>{t("conformance.entityRules.title")}</Title>
                {rules}
              </Stack>
            </Paper>
          </Grid.Col>
        )}
        {history && (
          <Grid.Col span={12}>
            <Paper withBorder p="lg" radius="md">
              <Stack>
                <Title order={3}>{t("common.history.title")}</Title>
                {history}
              </Stack>
            </Paper>
          </Grid.Col>
        )}
      </Grid>
      <MarkReviewedModal review={markReviewed} />
    </Stack>
  );
}
