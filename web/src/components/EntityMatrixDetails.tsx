import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Code,
  Divider,
  Drawer,
  Group,
  Loader,
  Pagination,
  Paper,
  Stack,
  Text,
  Title,
} from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Blueprint } from "../api/blueprints";
import { getEntity, type Entity, type EntityGraphEdge, type EntityGraphNode } from "../api/entities";
import { computedDefinitions } from "../utils/computedProperties";
import { loadErrorMessage } from "../utils/saveError";
import EntityComputedValue from "./EntityComputedValue";
import EntityPropertyValue from "./EntityPropertyValue";
import EntityRefLink from "./EntityRefLink";

const INITIAL_DEPENDENCIES = 20;

function dependencyKey(edge: EntityGraphEdge): string {
  return JSON.stringify([edge.sourceId, edge.targetId, edge.relation]);
}

function Endpoint({ label, node, fallback }: { label: string; node?: EntityGraphNode; fallback: string }) {
  return (
    <Stack gap={2} style={{ minWidth: 0 }}>
      <Text size="xs" c="dimmed">{label}</Text>
      {node ? (
        <>
          <Text size="sm" fw={500} truncate>{node.title}</Text>
          <EntityRefLink blueprint={node.blueprint} identifier={node.identifier} />
        </>
      ) : <Code style={{ overflowWrap: "anywhere" }}>{fallback}</Code>}
    </Stack>
  );
}

function PropertyList({ entity, blueprint }: { entity: Entity; blueprint?: Blueprint }) {
  const { t } = useTranslation();
  const properties = Object.entries(entity.properties);
  const computed = new Map((blueprint ? computedDefinitions(blueprint) : []).map((definition) => [definition.id, definition]));
  if (properties.length === 0) return <Text size="sm" c="dimmed">{t("entityMatrix.details.noProperties")}</Text>;
  return (
    <Stack gap="xs">
      {properties.map(([id, value]) => {
        const definition = blueprint?.schema.properties[id];
        const computedDefinition = computed.get(id);
        return (
          <div key={id}>
            <Text size="xs" c="dimmed" mb={2}>{definition?.title ?? computedDefinition?.title ?? id}</Text>
            {definition
              ? <EntityPropertyValue value={value} definition={definition} />
              : <EntityComputedValue value={value} definition={computedDefinition ?? {}} />}
          </div>
        );
      })}
    </Stack>
  );
}

function LoadedProperties({
  node,
  entity,
  blueprint,
}: {
  node: EntityGraphNode;
  entity?: Entity;
  blueprint?: Blueprint;
}) {
  const { t } = useTranslation();
  if (!entity) return null;
  return (
    <Stack gap="xs">
      <Text fw={600} size="sm">{t("entityMatrix.details.propertiesOf", { entity: node.identifier })}</Text>
      <PropertyList entity={entity} blueprint={blueprint} />
    </Stack>
  );
}

function DependencyCard({
  edge,
  nodesById,
  blueprintsById,
  propertiesOpen,
  onToggleProperties,
}: {
  edge: EntityGraphEdge;
  nodesById: ReadonlyMap<string, EntityGraphNode>;
  blueprintsById: ReadonlyMap<string, Blueprint>;
  propertiesOpen: boolean;
  onToggleProperties: () => void;
}) {
  const { t } = useTranslation();
  const source = nodesById.get(edge.sourceId);
  const target = nodesById.get(edge.targetId);
  const sourceBlueprint = source ? blueprintsById.get(source.blueprint) : undefined;
  const targetBlueprint = target ? blueprintsById.get(target.blueprint) : undefined;
  const definition = sourceBlueprint?.relations[edge.relation];
  const sourceDetail = useQuery({
    queryKey: ["entities", "detail", source?.entityId],
    queryFn: () => getEntity(source!.entityId),
    enabled: propertiesOpen && source !== undefined,
  });
  const targetDetail = useQuery({
    queryKey: ["entities", "detail", target?.entityId],
    queryFn: () => getEntity(target!.entityId),
    enabled: propertiesOpen && target !== undefined,
  });
  const propertyError = sourceDetail.error ?? targetDetail.error;
  const propertyLoading = (source !== undefined && sourceDetail.isPending) || (target !== undefined && targetDetail.isPending);

  return (
    <Paper component="article" withBorder p="md" radius="md">
      <Stack gap="sm">
        <div>
          <Title order={4} size="sm">{definition?.title ?? edge.relation}</Title>
          <Code>{source?.blueprint ?? edge.sourceId} / {edge.relation}</Code>
        </div>
        <Group grow align="flex-start" wrap="nowrap">
          <Endpoint label={t("entityMatrix.details.origin")} node={source} fallback={edge.sourceId} />
          <Endpoint label={t("entityMatrix.details.target")} node={target} fallback={edge.targetId} />
        </Group>
        {definition ? (
          <Stack gap={4}>
            <Text size="xs" c="dimmed">{t("entityMatrix.details.description")}</Text>
            <Text size="sm">{definition.description || t("entityMatrix.details.noDescription")}</Text>
            <Group gap="xs">
              <Text size="xs" c="dimmed">{t("entityMatrix.details.cardinality")}</Text>
              <Text size="xs">{definition.many ? t("entityMatrix.details.many") : t("entityMatrix.details.one")}</Text>
              <Text size="xs">·</Text>
              <Text size="xs">{definition.required ? t("entityMatrix.details.required") : t("entityMatrix.details.optional")}</Text>
            </Group>
          </Stack>
        ) : <Text size="sm" c="dimmed">{t("entityMatrix.details.definitionMissing")}</Text>}
        {(source || target) && (
          <Button variant="subtle" size="compact-sm" onClick={onToggleProperties}>
            {t(propertiesOpen ? "entityMatrix.details.hideProperties" : "entityMatrix.details.showProperties")}
          </Button>
        )}
        {propertiesOpen && (
          <>
            <Divider />
            {propertyLoading ? <Loader size="sm" aria-label={t("common.loading")} /> : propertyError ? (
              <Alert color="red" variant="light">{loadErrorMessage(propertyError, t)}</Alert>
            ) : (
              <Stack gap="md">
                {source && <LoadedProperties node={source} entity={sourceDetail.data} blueprint={sourceBlueprint} />}
                {target && <LoadedProperties node={target} entity={targetDetail.data} blueprint={targetBlueprint} />}
              </Stack>
            )}
          </>
        )}
      </Stack>
    </Paper>
  );
}

export default function EntityMatrixDetails({
  row,
  column,
  dependencies,
  nodesById,
  blueprints,
  onClose,
}: {
  row: EntityGraphNode;
  column: EntityGraphNode;
  dependencies: readonly EntityGraphEdge[];
  nodesById: ReadonlyMap<string, EntityGraphNode>;
  blueprints: readonly Blueprint[];
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const [propertiesKey, setPropertiesKey] = useState<string | null>(null);
  const totalPages = Math.ceil(dependencies.length / INITIAL_DEPENDENCIES);
  const currentPage = Math.min(page, Math.max(totalPages, 1));
  const offset = (currentPage - 1) * INITIAL_DEPENDENCIES;
  const shown = dependencies.slice(offset, offset + INITIAL_DEPENDENCIES);
  const blueprintsById = new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint]));
  return (
    <Drawer
      opened
      onClose={onClose}
      position="right"
      size="min(32.5rem, 100%)"
      padding="md"
      closeButtonProps={{ "aria-label": t("common.action.close") }}
      title={<Text component="span" fw={600} style={{ overflowWrap: "anywhere" }}>
        {t("entityMatrix.details.title", {
          source: t("entityMatrix.namedIdentity", row),
          target: t("entityMatrix.namedIdentity", column),
        })}
      </Text>}
    >
      <Stack gap="md">
        <Text size="sm" c="dimmed">{t("entityMatrix.details.summary", { count: dependencies.length })}</Text>
        {dependencies.length === 0 ? (
          <Text role="status" c="dimmed">{t("entityMatrix.details.empty")}</Text>
        ) : shown.map((edge) => {
          const key = dependencyKey(edge);
          return (
            <DependencyCard
              key={key}
              edge={edge}
              nodesById={nodesById}
              blueprintsById={blueprintsById}
              propertiesOpen={propertiesKey === key}
              onToggleProperties={() => setPropertiesKey((current) => current === key ? null : key)}
            />
          );
        })}
        {totalPages > 1 && (
          <Group justify="center">
            <Pagination
              size="sm"
              value={currentPage}
              onChange={(next) => {
                setPage(next);
                setPropertiesKey(null);
              }}
              total={totalPages}
              siblings={0}
              withEdges
              getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
            />
          </Group>
        )}
      </Stack>
    </Drawer>
  );
}
