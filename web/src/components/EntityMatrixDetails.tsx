import { type ReactNode, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Badge,
  Box,
  Button,
  Code,
  Divider,
  Drawer,
  Group,
  Loader,
  Pagination,
  Paper,
  Select,
  Stack,
  Text,
  Title,
} from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Blueprint } from "../api/blueprints";
import { getEntity, type Entity, type EntityGraphEdge, type EntityGraphNode } from "../api/entities";
import { computedDefinitions } from "../utils/computedProperties";
import { matrixRelationKey, type MatrixCellCategory } from "../utils/entityMatrix";
import { loadErrorMessage } from "../utils/saveError";
import EntityComputedValue from "./EntityComputedValue";
import EntityPropertyValue from "./EntityPropertyValue";
import EntityRefLink from "./EntityRefLink";

const DEPENDENCIES_PER_PAGE = 20;
const GROUPS_PER_PAGE = 20;

type DependencyGrouping = "relation" | "source" | "target";

function dependencyKey(edge: EntityGraphEdge): string {
  return JSON.stringify([edge.sourceId, edge.targetId, edge.relation]);
}

function isDependencyGrouping(value: string | null): value is DependencyGrouping {
  return value === "relation" || value === "source" || value === "target";
}

function Endpoint({ label, node, fallback }: { label: string; node?: EntityGraphNode; fallback: string }) {
  return (
    <Stack gap={2} style={{ minWidth: 0 }}>
      <Text size="xs" c="dimmed">{label}</Text>
      {node ? (
        <>
          <Text size="sm" fw={500} style={{ overflowWrap: "anywhere" }}>{node.title}</Text>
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
            {propertyLoading ? <Loader size="sm" role="status" aria-label={t("common.loading")} /> : propertyError ? (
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

function DependencyGroup({
  label,
  dependencies,
  initiallyOpen,
  renderDependency,
  onDependencyPageChange,
}: {
  label: string;
  dependencies: readonly EntityGraphEdge[];
  initiallyOpen: boolean;
  renderDependency: (dependency: EntityGraphEdge) => ReactNode;
  onDependencyPageChange: () => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(initiallyOpen);
  const [dependencyPage, setDependencyPage] = useState(1);
  const count = dependencies.length;
  const totalDependencyPages = Math.ceil(count / DEPENDENCIES_PER_PAGE);
  const currentDependencyPage = Math.min(dependencyPage, Math.max(totalDependencyPages, 1));
  const dependencyOffset = (currentDependencyPage - 1) * DEPENDENCIES_PER_PAGE;
  const summary = t("entityMatrix.details.groupSummary", { label, count });
  return (
    <Paper
      component="details"
      withBorder
      radius="md"
      open={open}
      onToggle={(event) => setOpen(event.currentTarget.open)}
      style={{ overflow: "clip" }}
    >
      <Box
        component="summary"
        role="button"
        aria-label={summary}
        aria-expanded={open}
        p="md"
        style={{ cursor: "pointer", outlineOffset: -2, overflowWrap: "anywhere" }}
      >
        <Group component="span" display="inline-flex" gap="xs" wrap="wrap" ml={4}>
          <Text component="span" fw={600} size="sm">{label}</Text>
          <Badge component="span" variant="light" color="gray" size="sm">
            {t("entityMatrix.details.groupCount", { count })}
          </Badge>
        </Group>
      </Box>
      {open && (
        <Stack gap="sm" px="md" pb="md">
          {dependencies
            .slice(dependencyOffset, dependencyOffset + DEPENDENCIES_PER_PAGE)
            .map(renderDependency)}
          {totalDependencyPages > 1 && (
            <Group
              component="nav"
              aria-label={t("entityMatrix.details.dependenciesPagination", { group: label })}
              justify="center"
            >
              <Pagination
                size="sm"
                value={currentDependencyPage}
                onChange={(next) => {
                  setDependencyPage(next);
                  onDependencyPageChange();
                }}
                total={totalDependencyPages}
                siblings={0}
                withEdges
                getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
              />
            </Group>
          )}
        </Stack>
      )}
    </Paper>
  );
}

export default function EntityMatrixDetails({
  row,
  column,
  category,
  dependencies,
  nodesById,
  blueprints,
  onClose,
}: {
  row: EntityGraphNode;
  column: EntityGraphNode;
  category: MatrixCellCategory;
  dependencies: readonly EntityGraphEdge[];
  nodesById: ReadonlyMap<string, EntityGraphNode>;
  blueprints: readonly Blueprint[];
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [groupPage, setGroupPage] = useState(1);
  const [grouping, setGrouping] = useState<DependencyGrouping>("relation");
  const [propertiesKey, setPropertiesKey] = useState<string | null>(null);
  const blueprintsById = useMemo(() => new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint])), [blueprints]);
  const groupedDependencies = useMemo(() => {
    const groups = new Map<string, { label: string; edges: EntityGraphEdge[] }>();
    for (const edge of dependencies) {
      const endpointId = grouping === "target" ? edge.targetId : edge.sourceId;
      const endpoint = nodesById.get(endpointId);
      const blueprintIdentifier = endpoint?.blueprint ?? endpointId;
      const key = grouping === "relation" ? matrixRelationKey(blueprintIdentifier, edge.relation) : endpointId;
      const group = groups.get(key);
      if (group) {
        group.edges.push(edge);
        continue;
      }

      const endpointBlueprint = endpoint ? blueprintsById.get(endpoint.blueprint) : undefined;
      const blueprintTitle = endpointBlueprint?.title ?? endpoint?.blueprintTitle;
      let label: string;
      if (grouping === "relation") {
        const relationTitle = endpointBlueprint?.relations[edge.relation]?.title ?? edge.relation;
        label = t("entityMatrix.relationLabel", {
          blueprint: blueprintTitle ?? blueprintIdentifier,
          relation: relationTitle,
          identifier: `${blueprintIdentifier} / ${edge.relation}`,
        });
      } else {
        label = t("entityMatrix.details.entityGroup", {
          entity: endpoint ? t("entityMatrix.namedIdentity", endpoint) : endpointId,
          blueprint: blueprintTitle ?? t("entityMatrix.details.unknownBlueprint"),
        });
      }
      groups.set(key, { label, edges: [edge] });
    }
    return Array.from(groups, ([groupKey, group]) => ({ groupKey, ...group }));
  }, [dependencies, grouping, nodesById, blueprintsById, t]);
  const totalGroupPages = Math.ceil(groupedDependencies.length / GROUPS_PER_PAGE);
  const currentGroupPage = Math.min(groupPage, Math.max(totalGroupPages, 1));
  const groupOffset = (currentGroupPage - 1) * GROUPS_PER_PAGE;
  const shownGroups = groupedDependencies.slice(groupOffset, groupOffset + GROUPS_PER_PAGE);
  return (
    <Drawer
      opened
      onClose={onClose}
      position="right"
      size="min(48rem, 100%)"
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
        <Group gap="xs">
          <Text size="sm" c="dimmed">{t("entityMatrix.details.summary", { count: dependencies.length })}</Text>
          {dependencies.length > 0 && (
            <Badge variant="outline" color="gray">{t(category === "cohesion"
              ? "entityMatrix.categoryDescription.cohesion"
              : "entityMatrix.categoryDescription.coupling")}</Badge>
          )}
        </Group>
        {dependencies.length > 0 && (
          <Select
            label={t("entityMatrix.details.groupBy")}
            value={grouping}
            data={[
              { value: "relation", label: t("entityMatrix.details.groupRelation") },
              { value: "source", label: t("entityMatrix.details.groupSource") },
              { value: "target", label: t("entityMatrix.details.groupTarget") },
            ]}
            allowDeselect={false}
            w="18rem"
            maw="100%"
            onChange={(value) => {
              if (!isDependencyGrouping(value)) return;
              setGrouping(value);
              setGroupPage(1);
              setPropertiesKey(null);
            }}
          />
        )}
        {dependencies.length === 0 ? (
          <Text role="status" c="dimmed">{t("entityMatrix.details.empty")}</Text>
        ) : shownGroups.map((group) => (
          <DependencyGroup
            key={`${grouping}:${group.groupKey}`}
            label={group.label}
            dependencies={group.edges}
            initiallyOpen={groupedDependencies.length === 1}
            onDependencyPageChange={() => setPropertiesKey(null)}
            renderDependency={(edge) => {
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
            }}
          />
        ))}
        {totalGroupPages > 1 && (
          <Group component="nav" aria-label={t("entityMatrix.details.groupsPagination")} justify="center">
            <Pagination
              size="sm"
              value={currentGroupPage}
              onChange={(next) => {
                setGroupPage(next);
                setPropertiesKey(null);
              }}
              total={totalGroupPages}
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
