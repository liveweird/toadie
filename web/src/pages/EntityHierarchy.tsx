import { useEffect, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { ActionIcon, Alert, Anchor, Badge, Box, CloseButton, Group, Menu, Paper, Stack, Text, Tooltip } from "@mantine/core";
import { Link as RouterLink, useNavigate } from "react-router-dom";
import { keepPreviousData, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconChevronDown, IconChevronRight, IconChevronsDown, IconChevronsUp, IconPin, IconSitemap } from "@tabler/icons-react";
import { deleteEntity, getEntityGraph, type EntityGraphNode } from "../api/entities";
import type { EntityReviewStatus } from "../api/entityReview";
import EntityFindingsBadge from "../components/EntityFindingsBadge";
import BulkChangeButton from "../components/BulkChangeButton";
import EntityGraphToolbar from "../components/EntityGraphToolbar";
import EntityLinkMenuItems from "../components/EntityLinkMenuItems";
import EntityQueryActionItems from "../components/EntityQueryActionItems";
import EntityQueryBar from "../components/EntityQueryBar";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import EmptyState from "../components/EmptyState";
import HierarchyPicker from "../components/HierarchyPicker";
import RowActionsMenu from "../components/RowActionsMenu";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import TierDot from "../components/TierDot";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { singleVisibleBlueprint } from "../utils/entityBulk";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useEntityGraphFilterState } from "../hooks/useEntityGraphFilterState";
import { useEntityQuery } from "../hooks/useEntityQuery";
import { useQueryDiagnostics } from "../hooks/useQueryDiagnostics";
import { useHierarchies } from "../hooks/useHierarchies";
import { useBlueprints } from "../hooks/useBlueprints";
import { useStoredState, isString } from "../hooks/useStoredState";
import { buildEntityHierarchy, effectiveHierarchyId } from "../utils/entityGraph";
import { editEntityPath, entityViewPath } from "../utils/entityLinks";
import { entityDeleteErrorMessage } from "../utils/entityForm";
import { findPlacement } from "../utils/hierarchy";
import { branchKeys, flattenTree, type TreeRow } from "../utils/treeRows";
import { loadErrorMessage } from "../utils/saveError";
import { queryProblemDiagnostics } from "../utils/queryDiagnostics";
import { blueprintTierLookup, type Tier } from "../utils/tiers";
import LoadingBlock from "../components/LoadingBlock";
import VirtualTreeList from "../components/VirtualTreeList";
import classes from "../theme.module.css";

/** One flat tree row (indentation and guides come from VirtualTreeList's wrapper). */
function TreeItem({
  row,
  onToggle,
  onPin,
  pinnedId,
  onDelete,
  hierarchyId,
  onRunQuery,
  tierOf,
  statusOf,
}: {
  row: TreeRow<EntityGraphNode>;
  onToggle: (key: string) => void;
  onPin: (id: string) => void;
  pinnedId: string;
  onDelete: (node: EntityGraphNode) => void;
  hierarchyId: string;
  onRunQuery: (query: string) => void;
  /** Blueprint identifier → its fill-in tier (2.18.0), for the dot in the blueprint badge. */
  tierOf: (identifier: string) => Tier | null;
  /** The review overlay's lookup (2.74.0): the one page-level request, read by entity id. */
  statusOf: (id: number) => EntityReviewStatus | undefined;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { node } = row.item;
  const nodeTier = tierOf(node.blueprint);
  return (
    <Group gap="xs" wrap="nowrap" py={2} px={4} className={classes.treeRow}>
      {row.hasChildren ? (
        <ActionIcon
          size="xs"
          aria-label={t("entityHierarchy.toggleAria", { name: node.title })}
          aria-expanded={!row.collapsed}
          onClick={() => onToggle(row.key)}
        >
          {row.collapsed ? <IconChevronRight size={14} /> : <IconChevronDown size={14} />}
        </ActionIcon>
      ) : (
        <Box w={18} style={{ flexShrink: 0 }} />
      )}
      <Group gap="xs" wrap="wrap" className={classes.treeIdentity}>
        <Badge
          variant="light"
          color="gray"
          size="xs"
          leftSection={nodeTier === null ? undefined : <TierDot tier={nodeTier} />}
        >
          {node.blueprintTitle}
        </Badge>
        <Text size="sm" fw={500} className={classes.treeIdentityText}>
          {node.title}
        </Text>
        <ReviewStatusIcon status={statusOf(node.entityId)} />
        <Anchor
          component={RouterLink}
          to={entityViewPath(node.blueprint, node.identifier)}
          size="xs"
          ff="monospace"
          className={classes.treeIdentityText}
        >
          {node.identifier}
        </Anchor>
        <EntityFindingsBadge findings={node.findings} />
      </Group>
      <Box ml="auto" style={{ flexShrink: 0 }}>
        <RowActionsMenu label={t("common.table.operationsAria", { name: node.title })}>
          <Menu.Item leftSection={<IconPin size={14} />} onClick={() => onPin(node.id)}>
            {node.id === pinnedId ? t("entityHierarchy.unpin") : t("entityHierarchy.pin")}
          </Menu.Item>
          <EntityLinkMenuItems blueprint={node.blueprint} identifier={node.identifier} />
          <Menu.Item onClick={() => navigate(editEntityPath(node.entityId))}>
            {t("common.action.edit")}
          </Menu.Item>
          <Menu.Item color="red" onClick={() => onDelete(node)}>
            {t("common.action.delete")}
          </Menu.Item>
          <Menu.Divider />
          <EntityQueryActionItems
            node={{ blueprint: node.blueprint, identifier: node.identifier }}
            hierarchyId={hierarchyId}
            onRun={onRunQuery}
          />
        </RowActionsMenu>
      </Box>
    </Group>
  );
}

/**
 * The Entity hierarchy (Port migration phase 3, v1.25.0; parallel hierarchies) — the
 * Hierarchy page's shell over the SAME `GET /api/v1/entities/graph` query the Entity graph
 * page uses: a forest built along ONE admin-curated hierarchy at a time
 * (`HierarchyPicker` + `utils/entityGraph.ts#buildEntityHierarchy`), persisted per view under
 * `entityHierarchy.hierarchy`. Every authenticated user gets Pin/Edit/Delete on every row —
 * entities are a shared workspace, like catalog files.
 */
export default function EntityHierarchy() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const { blueprints, loading: blueprintsLoading } = useBlueprints();
  const activeBlueprints = useMemo(() => blueprints.map((b) => b.identifier), [blueprints]);
  const tierOf = useMemo(() => blueprintTierLookup(blueprints), [blueprints]);
  const filters = useEntityGraphFilterState("entityHierarchy", activeBlueprints, blueprintsLoading, tierOf, { review: true });
  // The review overlay (2.74.0): ONE request for the page, read by entity id in every row.
  const { statusOf } = useEntityReviewStatus();
  const [collapsed, setCollapsed] = useState<ReadonlySet<string>>(new Set());
  const [pinnedId, setPinnedId] = useStoredState("entityHierarchy.pinnedNodeId", "", isString);
  const { hierarchies } = useHierarchies();
  const [storedHierarchyId, setStoredHierarchyId] = useStoredState("entityHierarchy.hierarchy", "", isString);
  const hierarchyId = effectiveHierarchyId(storedHierarchyId, hierarchies.map((h) => h.value));

  const query = useEntityQuery();
  const { diagnostics: liveDiagnostics } = useQueryDiagnostics(query.draft);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["entities", "graph", filters.values, query.applied],
    queryFn: () => getEntityGraph({ ...filters.values, query: query.applied || undefined }),
    enabled: filters.ready && !filters.noBlueprints,
    placeholderData: keepPreviousData,
  });
  // See EntityGraph.tsx — `enabled: false` does not clear a cached `keepPreviousData` result,
  // so every derived shaping below reads THIS, never `data` directly.
  const graph = filters.ready && !filters.noBlueprints ? data : undefined;

  // The last RUN query's own diagnostics win over the live typing-check ones — see EntityGraph.
  // A refused run carries `diagnostics`; they describe the APPLIED text, so the bar shows them
  // only while the draft still equals it (afterwards the live check takes over — the run's
  // positions would land on the wrong characters), but the generic load-failed alert stays
  // suppressed either way: the failure is the query, and the bar is its error surface.
  const refusedRun = isError ? queryProblemDiagnostics(error) : [];
  const runDiagnostics = query.draft === query.applied ? refusedRun : [];
  const diagnostics = runDiagnostics.length > 0 ? runDiagnostics : liveDiagnostics;
  const completionSchema = useMemo(() => ({ blueprints, hierarchies: hierarchies.map((h) => h.value) }), [blueprints, hierarchies]);
  const appliedCount = query.applied ? (filters.noBlueprints ? 0 : graph?.nodes.length) : undefined;

  const roots = useMemo(() => (graph ? buildEntityHierarchy(graph, hierarchyId) : []), [graph, hierarchyId]);
  const placement = useMemo(() => (pinnedId ? findPlacement(roots, pinnedId) : null), [roots, pinnedId]);
  const visible = useMemo(() => (placement ? [placement.item] : roots), [placement, roots]);
  const basePath = placement?.path ?? "";
  // The visible forest, flattened (folds applied) — what the list below windows over.
  const rows = useMemo(() => flattenTree(visible, collapsed, basePath), [visible, collapsed, basePath]);

  useEffect(() => {
    // Guarded on `graph` (never fires mid-load or while every blueprint is hidden — the
    // `Hierarchy.tsx`/`noKinds` rule: all-pills-off is not the entity being gone).
    if (pinnedId && graph && !placement) setPinnedId("");
  }, [pinnedId, graph, placement, setPinnedId]);

  const deleteConfirm = useDeleteConfirm<EntityGraphNode>({
    mutationFn: (row) => deleteEntity(row.entityId),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ["entities"] }),
    successMessage: t("entities.toast.deleted"),
  });

  function toggle(key: string) {
    setCollapsed((current) => {
      const next = new Set(current);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }

  return (
    <Stack gap="md">
      <EntityGraphToolbar
        title={t("entityHierarchy.title")}
        viewKey="entityHierarchy"
        filters={filters}
        queryOpen={query.open}
        onQueryOpenChange={query.setOpen}
        queryForcedOpen={runDiagnostics.length > 0}
        appliedCount={appliedCount}
        query={
          <EntityQueryBar
            value={query.draft}
            onChange={query.setDraft}
            onRun={query.run}
            onClear={query.clear}
            diagnostics={diagnostics}
            completionSchema={completionSchema}
            applied={query.applied}
            draft={query.draft}
            onPick={query.runText}
          />
        }
      >
        <Group gap="xs" data-tour="entity-hierarchy-controls">
          <HierarchyPicker value={hierarchyId} onChange={setStoredHierarchyId} />
          <Tooltip label={t("entityHierarchy.expandAll")}>
            <ActionIcon variant="default" size="md" aria-label={t("entityHierarchy.expandAll")} onClick={() => setCollapsed(new Set())}>
              <IconChevronsDown size={16} />
            </ActionIcon>
          </Tooltip>
          <Tooltip label={t("entityHierarchy.collapseAll")}>
            <ActionIcon
              variant="default"
              size="md"
              aria-label={t("entityHierarchy.collapseAll")}
              onClick={() => setCollapsed(new Set(branchKeys(visible, basePath, [])))}
            >
              <IconChevronsUp size={16} />
            </ActionIcon>
          </Tooltip>
        </Group>
        {placement && (
          <Badge
            variant="light"
            color="gray"
            size="lg"
            tt="none"
            leftSection={<IconPin size={12} />}
            rightSection={
              <CloseButton
                size="xs"
                variant="transparent"
                aria-label={t("entityHierarchy.pinned.clearAria", { name: placement.item.node.title })}
                onClick={() => setPinnedId("")}
              />
            }
          >
            {t("entityHierarchy.pinned.badge", { name: placement.item.node.title })}
          </Badge>
        )}
        <BulkChangeButton
          size="xs"
          blueprint={singleVisibleBlueprint(filters.values.blueprints, activeBlueprints)}
          q={filters.values.q}
          team={filters.values.team}
          reviewFilter={filters.controls.review}
        />
      </EntityGraphToolbar>

      {isError && refusedRun.length === 0 && (
        <Alert color="red" variant="light" title={t("entityHierarchy.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <Paper withBorder p="md" className={classes.treeSurface}>
        {!filters.ready || (isLoading && !graph) ? (
          <LoadingBlock py="md" />
        ) : rows.length > 0 ? (
          <VirtualTreeList
            rows={rows}
            renderRow={(row) => (
              <TreeItem
                row={row}
                onToggle={toggle}
                onPin={(id) => setPinnedId(id === pinnedId ? "" : id)}
                pinnedId={pinnedId}
                onDelete={(node) => deleteConfirm.requestDelete(node)}
                hierarchyId={hierarchyId}
                onRunQuery={query.runText}
                tierOf={tierOf}
                statusOf={statusOf}
              />
            )}
          />
        ) : !isError ? (
          <EmptyState icon={IconSitemap} label={t("entityHierarchy.empty")} />
        ) : null}
      </Paper>

      <ConfirmDeleteModal
        confirm={deleteConfirm}
        title={t("entities.deleteTitle")}
        errorTitle={t("entities.deleteFailed")}
        body={(target) => t("entities.deleteBody", { identifier: target.identifier })}
        errorMessage={(err) => entityDeleteErrorMessage(err, t)}
      />
    </Stack>
  );
}
