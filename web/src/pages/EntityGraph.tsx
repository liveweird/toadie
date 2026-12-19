import { useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import {
  Alert,
  Button,
  Chip,
  Group,
  Paper,
  Popover,
  SegmentedControl,
  Stack,
  Text,
  useComputedColorScheme,
} from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import {
  Background,
  Controls,
  ReactFlow,
  useEdgesState,
  useNodesState,
  type Edge,
  type NodeChangeset,
  type ReactFlowInstance,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { IconInfoCircle, IconTopologyStar3 } from "@tabler/icons-react";
import type { Blueprint } from "../api/blueprints";
import { getEntityGraph, type EntityGraph, type EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import CaptionedChipGroup from "../components/CaptionedChipGroup";
import ClusterFrames from "../components/ClusterFrames";
import EntityGraphNode from "../components/EntityGraphNode";
import EntityGroupNode from "../components/EntityGroupNode";
import BulkChangeButton from "../components/BulkChangeButton";
import EntityGraphToolbar from "../components/EntityGraphToolbar";
import EntityGraphLevelControls from "../components/EntityGraphLevelControls";
import EntityNodeContextMenu, { type EntityNodeContextMenuTarget } from "../components/EntityNodeContextMenu";
import EntityQueryBar from "../components/EntityQueryBar";
import EmptyState from "../components/EmptyState";
import GraphLayoutGate from "../components/GraphLayoutGate";
import TopLevelBadge from "../components/TopLevelBadge";
import HierarchyPicker from "../components/HierarchyPicker";
import {
  applyManualPositions,
  COLLAPSED_FACE_STYLE,
  FOLDED_EDGE_STYLE,
  GRAPH_MIN_ZOOM,
  isVirtualized,
  LARGE_GRAPH_NODES,
  layoutOptions,
  materializeLayout,
  STATUS_STYLE,
  toLayoutRequest,
  type ClusterAccessor,
  type ClusterFrame,
  type GraphPositions,
  type LaidOutNode,
} from "../utils/graphLayout";
import {
  hierarchyFrameLayout,
  hierarchyFrames,
  separateHierarchyFrameNodes,
  type HierarchyFrameGroup,
  type HierarchyFrameLayout,
} from "../utils/entityHierarchyFrames";
import {
  buildEntityHierarchy,
  entityGraphEdgeKey,
  stampReviewStatus,
  effectiveHierarchyId,
  filterEdgesByTierFocus,
  filterEntityGraph,
  hierarchyEdgeKeys,
  OWNERSHIP_EDGE_STYLE,
  relationsOf,
  toFoldable,
  toTreeLayoutRequest,
} from "../utils/entityGraph";
import type { FoldedGraph } from "../utils/graphFold";
import { entityGraphLevelOptions } from "../utils/entityGraphLevels";
import { groupNodeId, isGroupId, type GroupSpec } from "../utils/graphGroups";
import { singleVisibleBlueprint } from "../utils/entityBulk";
import { useEntityGraphFilterState } from "../hooks/useEntityGraphFilterState";
import { useEntityQuery } from "../hooks/useEntityQuery";
import { useQueryDiagnostics } from "../hooks/useQueryDiagnostics";
import { useHierarchies } from "../hooks/useHierarchies";
import { useBlueprints } from "../hooks/useBlueprints";
import { useStoredState, isString } from "../hooks/useStoredState";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { entityViewPath } from "../utils/entityLinks";
import { OWNERSHIP_RELATION } from "../utils/systemBlueprints";
import { queryProblemDiagnostics } from "../utils/queryDiagnostics";
import { blueprintTierLookup } from "../utils/tiers";
import LoadingBlock from "../components/LoadingBlock";
import classes from "../theme.module.css";
import { useGraphLayout } from "../hooks/useGraphLayout";
import { useEntityGraphLevelView } from "../hooks/useEntityGraphLevelView";
import { useGraphLayoutWorker } from "../hooks/useGraphLayoutWorker";
import { useLargeGraphGate } from "../hooks/useLargeGraphGate";
import { useStableIdSet } from "../hooks/useStableIdSet";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useSessionUserId } from "../auth";

const NODE_TYPES = { entity: EntityGraphNode, entityGroup: EntityGroupNode };

/** Entity nodes share the common materializer; hierarchy grouping is supplied per layout job. */
const ENTITY_NODE: ClusterAccessor<EntityGraphNodeApi> = {
  keyOf: () => undefined,
  nodeType: "entity",
};

/** The top-level view's group roots (2.51.0): one synthetic node per blueprint whose flat roots the
 *  plain top level cannot fold (`utils/graphGroups.ts`). It wears the blueprint's title; the page
 *  never navigates from, drags or saves it. */
const ENTITY_GROUPS: GroupSpec<EntityGraphNodeApi> = {
  keyOf: (n) => n.blueprint,
  make: (key, members) => ({
    id: groupNodeId(key),
    entityId: 0,
    blueprint: key,
    blueprintTitle: members[0]?.blueprintTitle ?? key,
    identifier: groupNodeId(key),
    title: members[0]?.blueprintTitle ?? key,
    findings: 0,
  }),
};

const LEGEND: { key: "entity" | "collapsed"; style: React.CSSProperties }[] = [
  { key: "entity", style: { border: STATUS_STYLE.STORED.border } },
  { key: "collapsed", style: { border: STATUS_STYLE.STORED.border, ...COLLAPSED_FACE_STYLE.STORED } },
];

type LayoutMode = "auto" | "manual";

const EMPTY_POSITIONS: GraphPositions = {};
const EMPTY_COLLAPSED: string[] = [];
const NO_BLUEPRINTS: Blueprint[] = [];

function toggleCollapsed(current: { collapsed: string[] }, id: string) {
  return current.collapsed.includes(id)
    ? current.collapsed.filter((entry) => entry !== id)
    : [...current.collapsed, id];
}

/**
 * Hierarchy edges draw solid and thicker, labelled by relation id — folding can still dash one
 * that stands in for a hidden relation, so the fold's own style wins when both apply. Ownership
 * ($team) edges draw dotted gray — the fold's own dash still wins when an ownership edge is ALSO
 * a stand-in for a hidden relation (`e.style` spread last).
 */
function styleEdges(edges: Edge[], selectedHierarchyEdges: ReadonlySet<string>): Edge[] {
  return edges
    .map((e) =>
      selectedHierarchyEdges.has(entityGraphEdgeKey({
        sourceId: e.source,
        targetId: e.target,
        relation: (e.data as { field?: string } | undefined)?.field ?? "",
      })) && !e.style
        ? { ...e, style: { strokeWidth: 2 } }
        : e,
    )
    .map((e) =>
      (e.data as { field?: string } | undefined)?.field === OWNERSHIP_RELATION
        ? { ...e, style: { ...OWNERSHIP_EDGE_STYLE, ...(e.style ?? {}) } }
        : e,
    );
}

const EMPTY_HIERARCHY_FRAME_GROUPS: HierarchyFrameGroup[] = [];
const EMPTY_HIERARCHY_FRAME_LAYOUT: HierarchyFrameLayout = {
  groups: EMPTY_HIERARCHY_FRAME_GROUPS,
  clusterByNode: new Map<string, string>(),
};

function hierarchyFrameGroupsOf(
  nodes: readonly LaidOutNode<EntityGraphNodeApi>[],
): readonly HierarchyFrameGroup[] {
  return (nodes[0]?.data.hierarchyFrameGroups as readonly HierarchyFrameGroup[] | undefined)
    ?? EMPTY_HIERARCHY_FRAME_GROUPS;
}

/** A failed layout. Even the TREE alone failing ("Show everything" above the gate) would fail
 *  identically on a retry, so that case says the graph is too large and offers the way back. */
function LayoutFailure({
  timedOut,
  treeOnly,
  onRetry,
  onShowTopLevel,
  fallbackLabel,
}: {
  timedOut: boolean;
  treeOnly: boolean;
  onRetry: () => void;
  onShowTopLevel: () => void;
  fallbackLabel?: string;
}) {
  return !timedOut && treeOnly ? (
    <GraphLayoutGate kind="tooLarge" onShowTopLevel={onShowTopLevel} fallbackLabel={fallbackLabel} />
  ) : (
    <GraphLayoutGate kind="failed" timedOut={timedOut} onRetry={onRetry} />
  );
}

/** A synthetic group root is no entity: it wears its own face and is never dragged. */
function withGroupFace(n: LaidOutNode<EntityGraphNodeApi>, overlayActive: boolean): LaidOutNode<EntityGraphNodeApi> {
  if (!isGroupId(n.id)) return n;
  // A group's toggle edits the transient overlay only: with the overlay gone (a stale canvas kept
  // on screen while a newer layout computes) it must not act.
  const fold = n.data.fold && { ...n.data.fold, disabled: n.data.fold.disabled || !overlayActive };
  return { ...n, type: "entityGroup", draggable: false, data: fold ? { ...n.data, fold } : n.data };
}

/**
 * The layout job of one folded graph (dagre runs on exactly its `request`; tier dots, hierarchy
 * emphasis, ownership dashes and the fold toggles are decoration applied later).
 */
function structuralJob(
  folded: FoldedGraph<EntityGraphNodeApi>,
  graph: EntityGraph,
  forest: ReturnType<typeof buildEntityHierarchy>,
  hierarchyId: string,
  showAll: boolean,
) {
  // Carried with the job so a result is always decorated against the hierarchy it was
  // laid out for, even while a newer layout is pending.
  const selectedHierarchyEdges = hierarchyEdgeKeys(graph, hierarchyId);
  const options = layoutOptions(folded.nodes.length, showAll);
  // "Show everything" above the gate lays out the selected hierarchy's TREE only (one cluster, no
  // frames, hierarchy edges alone); every edge is still drawn from `folded` by `materializeLayout`.
  const treeOnly = showAll && folded.nodes.length > LARGE_GRAPH_NODES;
  // The capacity escape hatch is deliberately unframed, so do not walk a potentially 10,000-
  // entity forest just to discard its memberships after layout.
  const frameLayout = treeOnly ? EMPTY_HIERARCHY_FRAME_LAYOUT : hierarchyFrameLayout(forest, folded);
  const hierarchyCluster: ClusterAccessor<EntityGraphNodeApi> = {
    keyOf: (node) => frameLayout.clusterByNode.get(node.id),
    nodeType: "entity",
  };
  return {
    folded,
    frameLayout,
    selectedHierarchyEdges,
    treeOnly,
    request: treeOnly
      ? toTreeLayoutRequest(folded, selectedHierarchyEdges, options)
      : {
          ...toLayoutRequest(folded, hierarchyCluster, options),
          clusters: frameLayout.groups
            .filter((group) => frameLayout.clusterByNode.get(group.key) === group.key)
            .map((group) => ({
            key: group.key,
            ...(group.parent ? { parent: group.parent } : {}),
            })),
        },
  };
}

function resolveCanvasView(
  gate: ReturnType<typeof useLargeGraphGate<EntityGraphNodeApi>>,
  levels: ReturnType<typeof useEntityGraphLevelView>,
) {
  if (levels.focus) {
    const clearZoom = () => levels.selectZoom(null);
    return {
      ...gate,
      ...levels.focus,
      overlay: null,
      canShowTopLevel: false,
      toggleTemporary: levels.toggleZoomNode,
      onLargeFailure: clearZoom,
    };
  }
  return {
    ...gate,
    toggleTemporary: gate.overlay ? gate.toggle : null,
    onLargeFailure: gate.canShowTopLevel ? gate.showTopLevel : gate.leaveShowAll,
  };
}

/** Filter paint without changing live positions, worker inputs, or any of the frame bounds. */
function paintHierarchyFrames(
  nodes: LaidOutNode<EntityGraphNodeApi>[],
  frames: ClusterFrame[],
  visible: ReadonlySet<string> | null,
) {
  if (visible === null || frames.length === 0) return { nodes, frames };
  const hidden = new Set(nodes
    .filter((node) => node.data.frameRoot === true && !visible.has(node.data.apiNode.blueprint))
    .map((node) => node.id));
  return {
    nodes: nodes.map((node) => hidden.has(node.id) ? { ...node, data: { ...node.data, frameRoot: false } } : node),
    frames: frames.filter((frame) => !hidden.has(frame.key)),
  };
}

/**
 * The Entity graph (Port migration phase 3, v1.25.0; parallel hierarchies) — the Render page's
 * shell over `GET /api/v1/entities/graph`: blueprint/search filters select which entities are
 * shown (an edge is drawn only when both ends are shown, the catalog rule), relation chips fold
 * edges client-side, containment/thick-edge styling follow ONE admin-curated hierarchy at a
 * time (`HierarchyPicker` + `buildEntityHierarchy`, persisted per view under
 * `entityGraph.hierarchy`) — an edge belonging to a DIFFERENT hierarchy still draws, just as an
 * ordinary relation edge — and shaded frames group each selected hierarchy's real root tree.
 * The per-user persisted `collapsed` list is ONE list shared across every hierarchy: a node
 * folded while viewing one hierarchy stays folded when the picker switches to another it also
 * has descendants in (there is no per-hierarchy collapsed set).
 */
export default function EntityGraph() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const colorScheme = useComputedColorScheme("light");
  const { blueprints, loading: blueprintsLoading } = useBlueprints();
  const activeBlueprints = useMemo(() => blueprints.map((b) => b.identifier), [blueprints]);
  const tierOf = useMemo(() => blueprintTierLookup(blueprints), [blueprints]);
  const filters = useEntityGraphFilterState("entityGraph", activeBlueprints, blueprintsLoading, tierOf, { review: true });
  const focus = filters.controls.focus;
  const { hierarchies } = useHierarchies();
  const [storedHierarchyId, setStoredHierarchyId] = useStoredState("entityGraph.hierarchy", "", isString);
  const hierarchyId = effectiveHierarchyId(storedHierarchyId, hierarchies.map((h) => h.value));

  const query = useEntityQuery();
  const { diagnostics: liveDiagnostics } = useQueryDiagnostics(query.draft);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["entities", "graph", filters.values, query.applied],
    queryFn: () => getEntityGraph({ ...filters.values, query: query.applied || undefined }),
    enabled: filters.ready && !filters.noBlueprints,
    placeholderData: keepPreviousData,
  });
  // `enabled: false` (every blueprint hidden, or the registry still resolving a stored hidden
  // list — `filters.ready`) does not clear a cached `keepPreviousData` result, so every derived
  // shaping below reads THIS, never `data` directly, or toggling every blueprint off would keep
  // showing the last-fetched graph.
  const graph: EntityGraph | undefined = filters.ready && !filters.noBlueprints ? data : undefined;

  // The last RUN query's own diagnostics (a real EntityQueryInvalid 400) win over the live
  // typing-check ones — they're authoritative for the text that was actually applied, and
  // their presence also means the generic load-failed Alert below stays suppressed.
  // A refused run carries `diagnostics`; they describe the APPLIED text, so the bar shows them
  // only while the draft still equals it (afterwards the live check takes over — the run's
  // positions would land on the wrong characters), but the generic load-failed alert stays
  // suppressed either way: the failure is the query, and the bar is its error surface.
  const refusedRun = isError ? queryProblemDiagnostics(error) : [];
  const runDiagnostics = query.draft === query.applied ? refusedRun : [];
  const diagnostics = runDiagnostics.length > 0 ? runDiagnostics : liveDiagnostics;
  const completionSchema = useMemo(() => ({ blueprints, hierarchies: hierarchies.map((h) => h.value) }), [blueprints, hierarchies]);
  const appliedCount = query.applied ? (filters.noBlueprints ? 0 : graph?.nodes.length) : undefined;

  // Every relation starts ON — the fold chips are a separate, unpersisted dimension from the
  // filters above (the Render page's own posture); new relations therefore always start shown.
  const [disabled, setDisabled] = useState<Set<string>>(new Set());
  const relations = useMemo(() => (graph ? relationsOf(graph) : []), [graph]);

  const userId = useSessionUserId();
  const layout = useGraphLayout(userId, "entityGraph");
  const updateLayout = layout.update;
  const layoutReady = layout.phase === "ready" && layout.document != null;
  const mode: LayoutMode = layout.document?.mode === "manual" ? "manual" : "auto";
  const positions: GraphPositions = layout.document?.positions ?? EMPTY_POSITIONS;
  const collapsed: string[] = layout.document?.collapsed ?? EMPTY_COLLAPSED;

  // Containment for the fold comes from the FULL payload (never the relation-chip-filtered
  // one), so an entity stays collapsible with any chip off — the Render page's rule — along
  // the SELECTED hierarchy only; other hierarchies' edges draw as ordinary relations.
  const forest = useMemo(() => (graph ? buildEntityHierarchy(graph, hierarchyId) : []), [graph, hierarchyId]);
  const levels = useMemo(() => entityGraphLevelOptions(forest, blueprints, hierarchyId), [forest, blueprints, hierarchyId]);
  // The collapsed ids as a Set that changes identity only when its MEMBERS do.
  const collapsedSet = useStableIdSet(collapsed);
  // Only an active Focus reads the blueprint registry for edge thinning; without one the
  // (late-arriving) registry must not look like a structural change.
  const focusBlueprints = focus === null ? NO_BLUEPRINTS : blueprints;

  // Relation chips, then the Focus's edge thinning — BEFORE the fold and dagre, so a hidden
  // edge neither stands in for a collapsed subtree nor takes part in the layout.
  const filtered = useMemo(() => {
    if (!graph) return null;
    const chipFiltered = filterEntityGraph(graph, disabled);
    // The tier Focus also thins relation edges (by the relation's tier on its source
    // blueprint). The containment forest above still reads the full payload, so an entity
    // stays collapsible under any Focus.
    return toFoldable(
      focus === null
        ? chipFiltered
        : {
            nodes: chipFiltered.nodes,
            edges: filterEdgesByTierFocus(chipFiltered.edges, chipFiltered.nodes, focusBlueprints, focus),
          },
    );
  }, [graph, disabled, focus, focusBlueprints]);
  // The large-graph gate: the fold to draw (the transient "Top level" overlay's while active)
  // and whether the canvas may be laid out at all.
  const gate = useLargeGraphGate(
    filtered,
    forest,
    collapsedSet,
    // The saved fold is final once the layout document loaded or failed to: opening the default
    // top-level overlay earlier would flash it for a graph the saved fold brings under the limit.
    layout.phase !== "loading",
    ENTITY_GROUPS,
  );
  const levelView = useEntityGraphLevelView(JSON.stringify([userId, hierarchyId]), forest, levels, filtered);
  const canvas = resolveCanvasView(gate, levelView);
  const { folded, showAll, gate: gateKind, toggleTemporary } = canvas;
  const topLevelActive = canvas.overlay !== null;
  const temporaryFold = toggleTemporary !== null;

  // Manual folds apply to the temporary view while zoomed or on the top-level overlay.
  // Reached through a ref so node callbacks stay stable as the active view changes.
  const toggleRef = useRef<(id: string) => void>(() => {});
  useEffect(() => {
    toggleRef.current = (id: string) => {
      if (isGroupId(id) && !topLevelActive) return;
      if (toggleTemporary) {
        toggleTemporary(id);
        return;
      }
      updateLayout((current) => ({ ...current, collapsed: toggleCollapsed(current, id) }));
    };
  }, [updateLayout, topLevelActive, toggleTemporary]);

  // STRUCTURAL inputs only: dagre runs on exactly this memo's `request`. Tier dots, hierarchy
  // emphasis, ownership dashes and the fold toggles are decoration, applied below.
  const structural = useMemo(
    () => (folded && graph ? structuralJob(folded, graph, forest, hierarchyId, showAll) : null),
    [folded, showAll, graph, forest, hierarchyId],
  );
  // dagre runs in a worker; the previous result stays on screen while a newer layout computes.
  // A graph held back by the gate is not laid out at all.
  const autoLayout = useGraphLayoutWorker(gateKind === "layout" ? structural : null);
  const laid = autoLayout.result;

  const baseLayout = useMemo(() => {
    if (!laid) {
      return {
        nodes: [] as LaidOutNode<EntityGraphNodeApi>[],
        edges: [] as Edge[],
        anyCollapsed: false,
      };
    }
    // The folded graph the positions were computed FOR (not the newest one, which may be pending).
    const { folded, frameLayout, selectedHierarchyEdges } = laid.source;
    // The retained canvas may belong to a different fold view while the worker is busy.
    const foldDisabled = laid.source !== structural || (!temporaryFold && !layoutReady);
    const laidOut = materializeLayout(folded, ENTITY_NODE, laid.positions);
    const edges = styleEdges(laidOut.edges, selectedHierarchyEdges);
    // Frame ownership comes from the same completed layout snapshot as the frames themselves.
    // This includes nested expanded branches and excludes folded, leaf, isolated, synthetic, and
    // tree-only nodes because none of those has an entry in this snapshot's groups.
    const frameRootIds = new Set(frameLayout.groups.map((group) => group.key));
    const nodes = laidOut.nodes
      .map((n) => {
        const info = folded.info.get(n.id);
        const tiered = {
          ...n.data,
          tier: tierOf(n.data.apiNode.blueprint),
          frameRoot: frameRootIds.has(n.id),
          hierarchyFrameGroups: frameLayout.groups,
        };
        return {
          ...n,
          data: info
            ? { ...tiered, fold: { ...info, disabled: foldDisabled, onToggle: () => toggleRef.current(n.id) } }
            : tiered,
        };
      })
      .map((n) => withGroupFace(n, topLevelActive));
    const anyCollapsed = [...folded.info.values()].some((info) => info.collapsed);
    return { nodes, edges, anyCollapsed };
  }, [laid, structural, temporaryFold, layoutReady, topLevelActive, tierOf]);

  const [nodes, setNodes] = useNodesState<LaidOutNode<EntityGraphNodeApi>>([]);
  const [edges, setEdges] = useEdgesState<Edge>([]);

  // The review overlay (2.74.0) is stamped on the nodes ALREADY on the canvas, never on the layout
  // job or `baseLayout`: a status that arrives late or moves (a mark) must not re-run dagre, refit
  // the view or reset a drag in flight. One request for the page; the ref keeps a rebuilt canvas
  // (below) stamped without making the rebuild depend on the overlay.
  const { statusOf } = useEntityReviewStatus();
  const statusRef = useRef(statusOf);
  useEffect(() => {
    statusRef.current = statusOf;
    setNodes((current) => stampReviewStatus(current, statusOf));
  }, [statusOf, setNodes]);

  useEffect(() => {
    const separated = separateHierarchyFrameNodes(
      baseLayout.nodes,
      hierarchyFrameGroupsOf(baseLayout.nodes),
    );
    setNodes(
      stampReviewStatus(
        mode === "manual"
          ? applyManualPositions(separated, positions)
          : separated,
        statusRef.current,
      ),
    );
    setEdges(baseLayout.edges);
  }, [mode, baseLayout, positions, setNodes, setEdges]);

  const [rfInstance, setRfInstance] = useState<ReactFlowInstance<LaidOutNode<EntityGraphNodeApi>, Edge> | null>(null);
  const liveFrameGroups = hierarchyFrameGroupsOf(nodes);
  // Keyed off the LIVE node array, not `baseLayout`: React Flow's `fitView()` is queued and
  // resolves against the nodes ITS store holds once every one of them is measured. `baseLayout`
  // changes one render before the new set reaches the `nodes` prop, so a fit queued from it
  // could resolve against the previous (already measured) set — the Mantine 9.6 bump exposed
  // exactly that race after "Expand all" (an unmeasured re-added node, a fit to the old three,
  // the fourth left off-canvas). Deriving the key from `nodes` runs this effect in the commit
  // whose child `StoreUpdater` effect has already handed the new set to the store.
  const structureKey = useMemo(
    () => nodes
      .map((n) => n.id)
      .sort((a, b) => a.localeCompare(b))
      .concat(liveFrameGroups.map((group) => JSON.stringify([group.key, group.parent ?? "", group.members])))
      .join("|"),
    [nodes, liveFrameGroups],
  );
  useEffect(() => {
    void rfInstance?.fitView();
  }, [rfInstance, structureKey]);

  const frames = useMemo(
    () => hierarchyFrames(nodes, liveFrameGroups),
    [nodes, liveFrameGroups],
  );
  const { visibleFrameLevels } = levelView;
  const paint = useMemo(
    () => paintHierarchyFrames(nodes, frames, visibleFrameLevels),
    [nodes, frames, visibleFrameLevels],
  );

  function onNodesChange(changes: NodeChangeset<LaidOutNode<EntityGraphNodeApi>>) {
    setNodes((current) => changes.applyTo(current));
    if (mode !== "manual" || !layoutReady) return;
    const endedPositions: GraphPositions = {};
    let dragEnded = false;
    for (const change of changes) {
      // Group roots are synthetic: never part of the persisted positions.
      if (change.type !== "position" || isGroupId(change.id)) continue;
      if (change.position) endedPositions[change.id] = { x: change.position.x, y: change.position.y };
      if (change.dragging === false) dragEnded = true;
    }
    if (dragEnded) {
      layout.update((current) => ({
        ...current,
        positions: { ...current.positions, ...endedPositions },
      }), true);
    }
  }

  const draggedRef = useRef(false);
  function onNodeDragStart() {
    draggedRef.current = true;
  }
  function onNodeDragStop() {
    window.setTimeout(() => {
      draggedRef.current = false;
    }, 0);
  }

  function onNodeClick(_event: React.MouseEvent, node: LaidOutNode<EntityGraphNodeApi>) {
    if (draggedRef.current || isGroupId(node.id)) return;
    navigate(entityViewPath(node.data.apiNode.blueprint, node.data.apiNode.identifier));
  }

  const [menuTarget, setMenuTarget] = useState<EntityNodeContextMenuTarget | null>(null);
  function onNodeContextMenu(event: React.MouseEvent, node: LaidOutNode<EntityGraphNodeApi>) {
    event.preventDefault();
    // A group root is no entity: no menu, no query actions.
    if (isGroupId(node.id)) return;
    const apiNode = node.data.apiNode;
    setMenuTarget({
      node: { blueprint: apiNode.blueprint, identifier: apiNode.identifier },
      entityId: apiNode.entityId,
      name: apiNode.title,
      x: event.clientX,
      y: event.clientY,
    });
  }

  return (
    <Stack gap="md" className={classes.fillPage}>
      <EntityGraphToolbar
        title={t("entityGraph.title")}
        viewKey="entityGraph"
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
        hiddenRelationsCount={disabled.size}
        pills={
          <Chip.Group
            multiple
            value={relations.filter((r) => !disabled.has(r))}
            onChange={(values) => setDisabled(new Set(relations.filter((r) => !values.includes(r))))}
          >
            <CaptionedChipGroup label={t("entityGraph.relationsLabel")}>
              {relations.map((relation) => (
                <Chip key={relation} value={relation} size="xs" color="gray">
                  {relation}
                </Chip>
              ))}
            </CaptionedChipGroup>
          </Chip.Group>
        }
      >
        <Group gap="xs" data-tour="entity-graph-controls">
          <HierarchyPicker value={hierarchyId} onChange={setStoredHierarchyId} />
          <EntityGraphLevelControls
            levels={levels}
            visibleFrameLevels={visibleFrameLevels}
            onFrameLevelChange={levelView.changeFrameLevel}
            zoomLevel={levelView.zoomLevel}
            onZoomLevelChange={levelView.selectZoom}
          />
        </Group>
        <Group gap="xs" wrap="wrap">
          <SegmentedControl
            size="xs"
            value={mode}
            disabled={!layoutReady}
            onChange={(value) => layout.update((current) => ({ ...current, mode: value as LayoutMode }))}
            data={[
              { value: "auto", label: t("entityGraph.layoutMode.auto") },
              { value: "manual", label: t("entityGraph.layoutMode.manual") },
            ]}
            aria-label={t("entityGraph.layoutMode.label")}
          />
          {mode === "manual" && (
            <Button
              variant="default"
              size="xs"
              disabled={!layoutReady}
              onClick={() => layout.update((current) => ({ ...current, positions: {} }))}
            >
              {t("entityGraph.resetLayout")}
            </Button>
          )}
          {levelView.zoomLevel === null && baseLayout.anyCollapsed && (
            <Button
              variant="default"
              size="xs"
              disabled={!temporaryFold && !layoutReady}
              onClick={() => {
                // Leave the top-level overlay before editing the user's saved list.
                if (topLevelActive) {
                  gate.clearOverlay();
                  return;
                }
                if (collapsed.length > 0) {
                  layout.update((current) => ({ ...current, collapsed: [] }));
                }
              }}
            >
              {t("entityGraph.expandAll")}
            </Button>
          )}
          {topLevelActive && <TopLevelBadge onClear={gate.clearOverlay} />}
          <Popover position="bottom-end" shadow="md" withArrow>
            <Popover.Target>
              <Button variant="subtle" size="xs" color="gray" leftSection={<IconInfoCircle size={14} />}>
                {t("entityGraph.legend.title")}
              </Button>
            </Popover.Target>
            <Popover.Dropdown>
              <Stack gap="xs">
                {LEGEND.map(({ key, style }) => (
                  <Group key={key} gap={8} wrap="nowrap">
                    <span
                      style={{ width: 14, height: 14, borderRadius: 4, display: "inline-block", flexShrink: 0, ...style }}
                    />
                    <Text size="xs">{t(`entityGraph.legend.${key}`)}</Text>
                  </Group>
                ))}
                <Group gap={8} wrap="nowrap">
                  <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
                    <line x1={0} y1={4} x2={14} y2={4} stroke="currentColor" strokeWidth={2} />
                  </svg>
                  <Text size="xs">{t("entityGraph.legend.hierarchyEdge")}</Text>
                </Group>
                <Group gap={8} wrap="nowrap">
                  <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
                    <line x1={0} y1={4} x2={14} y2={4} stroke="currentColor" strokeWidth={1.5} style={FOLDED_EDGE_STYLE} />
                  </svg>
                  <Text size="xs">{t("entityGraph.legend.folded")}</Text>
                </Group>
                <Group gap={8} wrap="nowrap">
                  <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
                    <line x1={0} y1={4} x2={14} y2={4} strokeWidth={1.5} style={OWNERSHIP_EDGE_STYLE} />
                  </svg>
                  <Text size="xs">{t("entityGraph.legend.ownershipEdge")}</Text>
                </Group>
              </Stack>
            </Popover.Dropdown>
          </Popover>
        </Group>
        <BulkChangeButton
          size="xs"
          blueprint={singleVisibleBlueprint(filters.values.blueprints, activeBlueprints)}
          q={filters.values.q}
          team={filters.values.team}
          reviewFilter={filters.controls.review}
        />
      </EntityGraphToolbar>

      {layout.phase === "loading" && (
        <Text role="status" aria-label={t("entityGraph.layout.loading")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.loading")}
        </Text>
      )}
      {layout.phase === "loadError" && (
        <Alert color="red" variant="light" title={t("entityGraph.layout.loadFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{loadErrorMessage(layout.loadError, t)}</Text>
            <Button variant="default" size="xs" onClick={layout.retryLoad}>
              {t("entityGraph.layout.retryLoad")}
            </Button>
          </Stack>
        </Alert>
      )}
      {layout.saveError != null && (
        <Alert color="red" variant="light" title={t("entityGraph.layout.saveFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{saveErrorMessage(layout.saveError, t, {
              // The layout document caps positions and collapsed ids (1,000 each, server-side).
              invalid: "common.graphLayout.saveLimit",
              failedStatus: "common.error.saveFailedStatus",
              failed: "common.error.saveFailedNetwork",
            })}</Text>
            <Button variant="default" size="xs" onClick={layout.retrySave}>
              {t("entityGraph.layout.retrySave")}
            </Button>
          </Stack>
        </Alert>
      )}
      {!layout.saveError && layout.saving && (
        <Text role="status" aria-label={t("entityGraph.layout.saving")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.saving")}
        </Text>
      )}
      {!layout.saveError && !layout.saving && layout.pending && (
        <Text role="status" aria-label={t("entityGraph.layout.pending")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("entityGraph.layout.pending")}
        </Text>
      )}

      {isError && refusedRun.length === 0 && (
        <Alert color="red" variant="light" title={t("entityGraph.loadFailed")} style={{ flexShrink: 0 }}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      {!filters.ready || (isLoading && !graph) ? (
        <LoadingBlock />
      ) : gateKind === "large" && folded ? (
        <GraphLayoutGate
          kind="large"
          nodes={folded.nodes.length}
          edges={folded.edges.length}
          canShowTopLevel={canvas.canShowTopLevel}
          onShowTopLevel={canvas.showTopLevel}
          onShowAll={canvas.showEverything}
        />
      ) : autoLayout.status === "timeout" || autoLayout.status === "error" ? (
        <LayoutFailure
          timedOut={autoLayout.status === "timeout"}
          treeOnly={structural?.treeOnly ?? false}
          onRetry={autoLayout.retry}
          onShowTopLevel={canvas.onLargeFailure}
          fallbackLabel={levelView.focus ? t("entityGraph.levelControls.clearZoom") : undefined}
        />
      ) : autoLayout.status === "pending" && !laid ? (
        <GraphLayoutGate kind="computing" />
      ) : !isLoading && !isError && baseLayout.nodes.length === 0 ? (
        <EmptyState icon={IconTopologyStar3} label={t("entityGraph.empty")} />
      ) : (
        <Paper withBorder radius="md" className={classes.fillPageCanvas}>
          <ReactFlow
            nodes={paint.nodes}
            edges={edges}
            nodeTypes={NODE_TYPES}
            onInit={setRfInstance}
            onNodesChange={onNodesChange}
            onNodeDragStart={onNodeDragStart}
            onNodeDragStop={onNodeDragStop}
            onNodeClick={onNodeClick}
            onNodeContextMenu={onNodeContextMenu}
            forceColorMode={colorScheme}
            fitView
            onlyRenderVisibleElements={isVirtualized(nodes.length)}
            // The drawn count straight from the store-bound array (React Flow forwards unknown props
            // to its wrapper): with virtualization the DOM holds only what is in view, so tests
            // read the full laid-out set here.
            data-drawn-nodes={nodes.length}
            minZoom={GRAPH_MIN_ZOOM}
            nodesDraggable={layoutReady && mode === "manual"}
            nodesConnectable={false}
            edgesFocusable={false}
            proOptions={{ hideAttribution: false }}
          >
            <ClusterFrames frames={paint.frames} variant="hierarchy" />
            <Background />
            <Controls showInteractive={false} />
          </ReactFlow>
          <EntityNodeContextMenu
            target={menuTarget}
            hierarchyId={hierarchyId}
            onRun={query.runText}
            onClose={() => setMenuTarget(null)}
          />
        </Paper>
      )}
    </Stack>
  );
}
