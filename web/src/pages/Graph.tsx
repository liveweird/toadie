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
import { getCatalogGraph } from "../api/catalogFiles";
import CatalogGraphNode from "../components/CatalogGraphNode";
import CatalogToolbar from "../components/CatalogToolbar";
import EmptyState from "../components/EmptyState";
import GraphLayoutGate from "../components/GraphLayoutGate";
import TopLevelBadge from "../components/TopLevelBadge";
import ClusterFrames from "../components/ClusterFrames";
import {
  applyManualPositions,
  clusterFrames,
  COLLAPSED_FACE_STYLE,
  filterGraph,
  FOLDED_EDGE_STYLE,
  GRAPH_MIN_ZOOM,
  isVirtualized,
  LARGE_GRAPH_NODES,
  layoutOptions,
  materializeLayout,
  NAMESPACE_CLUSTER,
  RELATION_FAMILIES,
  STATUS_STYLE,
  toContainmentTreeLayoutRequest,
  toLayoutRequest,
  type GraphPositions,
  type LaidOutNode,
  type RelationFamily,
} from "../utils/graphLayout";
import { buildHierarchy } from "../utils/hierarchy";
import { useCatalogFileFilterState } from "../hooks/useCatalogFileFilterState";
import { loadErrorMessage } from "../utils/saveError";
import { saveErrorMessage } from "../utils/saveError";
import { editCatalogFilePath } from "../utils/catalogFileLinks";
import LoadingBlock from "../components/LoadingBlock";
import classes from "../theme.module.css";
import { useGraphLayout } from "../hooks/useGraphLayout";
import { useGraphLayoutWorker } from "../hooks/useGraphLayoutWorker";
import { useLargeGraphGate } from "../hooks/useLargeGraphGate";
import { useStableIdSet } from "../hooks/useStableIdSet";
import { useSessionUserId } from "../auth";

const NODE_TYPES = { catalog: CatalogGraphNode };

// Swatches borrow the node's own borders and shadows (STATUS_STYLE, COLLAPSED_FACE_STYLE),
// so the legend cannot lie.
const LEGEND: { key: "stored" | "missing" | "collapsed"; style: React.CSSProperties }[] = [
  { key: "stored", style: { border: STATUS_STYLE.STORED.border } },
  { key: "missing", style: { border: STATUS_STYLE.MISSING.border } },
  { key: "collapsed", style: { border: STATUS_STYLE.STORED.border, ...COLLAPSED_FACE_STYLE.STORED } },
];

type LayoutMode = "auto" | "manual";

/** Stable fallbacks — a fresh `{}`/`[]` in deps would retrigger the layout sync effect every render. */
const EMPTY_POSITIONS: GraphPositions = {};
const EMPTY_COLLAPSED: string[] = [];
const NO_FRAMES: ReturnType<typeof clusterFrames> = [];

function toggleCollapsed(current: { collapsed: string[] }, id: string) {
  return current.collapsed.includes(id)
    ? current.collapsed.filter((entry) => entry !== id)
    : [...current.collapsed, id];
}

export default function Graph() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const colorScheme = useComputedColorScheme("light");
  // The Files list's full filter set (per-view persisted under graph.filter.*).
  const filters = useCatalogFileFilterState("graph");
  // Deliberately not persisted: all relations on is the right starting view.
  const [enabled, setEnabled] = useState<RelationFamily[]>([...RELATION_FAMILIES]);

  const { data, isLoading, isError, error } = useQuery({
    // Under the "catalogFiles" prefix so every catalog mutation's invalidation refreshes it.
    queryKey: ["catalogFiles", "graph", filters.values],
    queryFn: () => getCatalogGraph(filters.values),
    placeholderData: keepPreviousData,
    // Every kind pill off = show nothing — never fetch (the API can't say match-nothing).
    enabled: !filters.noKinds,
  });

  const userId = useSessionUserId();
  const layout = useGraphLayout(userId);
  const updateLayout = layout.update;
  const layoutReady = layout.phase === "ready" && layout.document != null;
  const mode: LayoutMode = layout.document?.mode === "manual" ? "manual" : "auto";
  const positions: GraphPositions = layout.document?.positions ?? EMPTY_POSITIONS;
  const collapsed: string[] = layout.document?.collapsed ?? EMPTY_COLLAPSED;

  const noKinds = filters.noKinds;
  // Containment for the fold is the Hierarchy's, over the FULL payload — never the
  // chip-filtered graph, so a System stays collapsible with "Part of system" switched off.
  const forest = useMemo(() => (data && !noKinds ? buildHierarchy(data) : []), [data, noKinds]);
  // The saved fold as a Set that changes identity only when its MEMBERS do (the layout
  // document arriving with the same list must not re-run dagre).
  const collapsedSet = useStableIdSet(collapsed);
  // Chips first, fold second: a MISSING child a chip pruned is neither counted nor hidden.
  const filtered = useMemo(() => (data && !noKinds ? filterGraph(data, enabled) : null), [data, enabled, noKinds]);
  // The large-graph gate: the fold to draw (the transient "Top level" overlay's while active)
  // and whether the canvas may be laid out at all.
  const gate = useLargeGraphGate(
    filtered,
    forest,
    collapsedSet,
    // The saved fold is final once the layout document loaded or failed to: opening the default
    // top-level overlay earlier would flash it for a graph the saved fold brings under the limit.
    layout.phase !== "loading",
  );
  const overlayActive = gate.overlay !== null;
  const toggleOverlay = gate.toggle;

  // A fold toggle persists at once, like a mode switch — a collapse is a deliberate act, not
  // a gesture to coalesce — except while the transient overlay is active: then it edits the
  // overlay and NOTHING is saved. Reached through a ref so the node data's callbacks stay stable.
  const toggleRef = useRef<(id: string) => void>(() => {});
  useEffect(() => {
    toggleRef.current = (id: string) => {
      if (overlayActive) {
        toggleOverlay(id);
        return;
      }
      updateLayout((current) => ({
        ...current,
        collapsed: toggleCollapsed(current, id),
      }));
    };
  }, [updateLayout, overlayActive, toggleOverlay]);

  // STRUCTURAL inputs only: the graph, the relation chips, the containment forest and the fold.
  // the layout runs on exactly this memo's `request` — decoration (fold toggles, disabled state)
  // below can change without a re-layout.
  const structural = useMemo(() => {
    if (!gate.folded) return null;
    const options = layoutOptions(gate.folded.nodes.length, gate.showAll);
    // "Show everything" above the gate lays out the containment edges ONLY (one cluster, no
    // namespace frames, containment edges alone); every edge is still drawn from `folded` by
    // `materializeLayout`. The twin of the Entity graph's tree-only layout (2.51.0).
    const treeOnly = gate.showAll && gate.folded.nodes.length > LARGE_GRAPH_NODES;
    return {
      folded: gate.folded,
      treeOnly,
      request: treeOnly
        ? toContainmentTreeLayoutRequest(gate.folded, options)
        : toLayoutRequest(gate.folded, NAMESPACE_CLUSTER, options),
    };
  }, [gate.folded, gate.showAll]);
  // the layout runs in a worker; the previous result stays on screen while a newer layout computes.
  // A graph held back by the gate is not laid out at all.
  const autoLayout = useGraphLayoutWorker(gate.gate === "layout" ? structural : null);
  const laid = autoLayout.result;

  const baseLayout = useMemo(() => {
    if (!laid) return { nodes: [] as LaidOutNode[], edges: [] as Edge[], anyCollapsed: false, treeOnly: false };
    // The folded graph the positions were computed FOR (not the newest one, which may be pending).
    const { folded } = laid.source;
    const laidOut = materializeLayout(folded, NAMESPACE_CLUSTER, laid.positions);
    const nodes = laidOut.nodes.map((n) => {
      const info = folded.info.get(n.id);
      return info ? {
        ...n,
        data: {
          ...n.data,
          fold: { ...info, disabled: !overlayActive && !layoutReady, onToggle: () => toggleRef.current(n.id) },
        },
      } : n;
    });
    const anyCollapsed = [...folded.info.values()].some((info) => info.collapsed);
    return { nodes, edges: laidOut.edges, anyCollapsed, treeOnly: laid.source.treeOnly };
  }, [laid, layoutReady, overlayActive]);

  const [nodes, setNodes] = useNodesState<LaidOutNode>([]);
  const [edges, setEdges] = useEdgesState<Edge>([]);

  // Rebuild the canvas only when the graph structure (baseLayout), the layout mode, or the
  // SAVED positions change — never on every drag frame (mid-drag movement lives inside
  // useNodesState via the change set; rebuilding here mid-gesture was the flicker).
  useEffect(() => {
    setNodes(mode === "manual" ? applyManualPositions(baseLayout.nodes, positions) : baseLayout.nodes);
    setEdges(baseLayout.edges);
  }, [mode, baseLayout, positions, setNodes, setEdges]);

  // Refit the viewport when the node SET changes (filters, pills, relation chips): the
  // `fitView` prop fires only at init, so a later filter would leave the new layout under
  // the old graph's pan/zoom — nodes off-canvas. Keyed by the sorted ids, NOT positions,
  // so drags, mode switches, and Reset never yank the viewport around.
  const [rfInstance, setRfInstance] = useState<ReactFlowInstance<LaidOutNode, Edge> | null>(null);
  // Keyed off the LIVE node array, not `baseLayout`: React Flow's `fitView()` is queued and
  // resolves against the nodes ITS store holds once every one of them is measured. `baseLayout`
  // changes one render before the new set reaches the `nodes` prop, so a fit queued from it
  // could resolve against the previous (already measured) set — the Mantine 9.6 bump exposed
  // exactly that race after "Expand all" (an unmeasured re-added node, a fit to the old three,
  // the fourth left off-canvas). Deriving the key from `nodes` runs this effect in the commit
  // whose child `StoreUpdater` effect has already handed the new set to the store.
  const structureKey = useMemo(
    () => nodes.map((n) => n.id).sort((a, b) => a.localeCompare(b)).join("|"),
    [nodes],
  );
  useEffect(() => {
    void rfInstance?.fitView();
  }, [rfInstance, structureKey]);

  // Frames come off the LIVE node array, not off baseLayout: mid-drag movement lands in
  // `nodes` through the change set, so a dragged node stretches its namespace's box as it
  // moves, which is the whole of Manual mode's re-fitting.
  // A tree-only layout (Show everything above the gate) is deliberately unframed, like the Entity graph's.
  const treeOnlyCanvas = baseLayout.treeOnly;
  const frames = useMemo(
    () => (treeOnlyCanvas ? NO_FRAMES : clusterFrames(nodes, NAMESPACE_CLUSTER.keyOf)),
    [nodes, treeOnlyCanvas],
  );

  // Live drag: the change set applied to the live nodes keeps the gesture fluent — mid-drag frames never touch
  // `positions` (writing them re-ran dagre and wholesale-replaced the node array
  // mid-gesture, blanking the canvas). Only a drag end persists, accumulated across the
  // whole batch: a multi-select drag ends several nodes in ONE changes array.
  function onNodesChange(changes: NodeChangeset<LaidOutNode>) {
    setNodes((current) => changes.applyTo(current));
    if (mode !== "manual" || !layoutReady) return;
    const endedPositions: GraphPositions = {};
    let dragEnded = false;
    for (const change of changes) {
      if (change.type !== "position") continue;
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

  // A drag on a stored node must never navigate — React Flow can fire onNodeClick after a
  // drag, so the ref swallows the click that belongs to a drag gesture.
  const draggedRef = useRef(false);
  function onNodeDragStart() {
    draggedRef.current = true;
  }
  function onNodeDragStop() {
    window.setTimeout(() => {
      draggedRef.current = false;
    }, 0);
  }

  function onNodeClick(_event: React.MouseEvent, node: LaidOutNode) {
    if (draggedRef.current) return;
    const fileId = node.data.apiNode.fileId;
    if (fileId != null) navigate(editCatalogFilePath(fileId));
  }

  return (
    <Stack gap="md" className={classes.fillPage}>
      <CatalogToolbar
        title={t("graph.title")}
        viewKey="graph"
        filters={filters}
        hiddenRelationsCount={RELATION_FAMILIES.length - enabled.length}
        pills={
          /* Which RELATIONSHIP families draw edges — the group's aria-label names it. Gray:
             the secondary chip group, distinct from the amber kind pills beside it. */
          <Chip.Group
            multiple
            value={enabled}
            onChange={(values) => setEnabled(values as RelationFamily[])}
          >
            <Group gap={6} role="group" aria-label={t("graph.relationsLabel")}>
              {RELATION_FAMILIES.map((family) => (
                <Chip key={family} value={family} size="xs" color="gray">
                  {t(`graph.relation.${family}`)}
                </Chip>
              ))}
            </Group>
          </Chip.Group>
        }
      >
        <Group gap="xs" wrap="wrap">
          <SegmentedControl
            size="xs"
            value={mode}
            disabled={!layoutReady}
            onChange={(value) => layout.update((current) => ({
              ...current,
              mode: value as LayoutMode,
            }))}
            data={[
              { value: "auto", label: t("graph.layoutMode.auto") },
              { value: "manual", label: t("graph.layoutMode.manual") },
            ]}
            aria-label={t("graph.layoutMode.label")}
          />
          {/* Reset layout clears POSITIONS only — the fold is its own dimension with its
              own reset, so straightening a dragged canvas never unfolds it. */}
          {mode === "manual" && (
            <Button
              variant="default"
              size="xs"
              disabled={!layoutReady}
              onClick={() => layout.update((current) => ({ ...current, positions: {} }))}
            >
              {t("graph.resetLayout")}
            </Button>
          )}
          {/* Expand all clears the WHOLE list, stale ids of filtered-out nodes included,
              so nothing resurfaces collapsed later. Shown only while a drawn node is
              collapsed — a list holding nothing but stale ids has no visible state. */}
          {baseLayout.anyCollapsed && (
            <Button
              variant="default"
              size="xs"
              disabled={!overlayActive && !layoutReady}
              onClick={() => {
                // With the transient top-level view active this ONLY leaves it (the badge's clear
                // button): the saved fold is the user's, and the overlay hides it rather than
                // replacing it. Otherwise the saved list is cleared if it holds anything (an empty
                // one needs no PUT).
                if (overlayActive) {
                  gate.clearOverlay();
                  return;
                }
                if (collapsed.length > 0) {
                  layout.update((current) => ({ ...current, collapsed: [] }));
                }
              }}
            >
              {t("graph.expandAll")}
            </Button>
          )}
          {overlayActive && <TopLevelBadge onClear={gate.clearOverlay} />}
          <Popover position="bottom-end" shadow="md" withArrow>
            <Popover.Target>
              <Button variant="subtle" size="xs" color="gray" leftSection={<IconInfoCircle size={14} />}>
                {t("graph.legend.title")}
              </Button>
            </Popover.Target>
            <Popover.Dropdown>
              <Stack gap="xs">
                {LEGEND.map(({ key, style }) => (
                  <Group key={key} gap={8} wrap="nowrap">
                    <span
                      style={{ width: 14, height: 14, borderRadius: 4, display: "inline-block", flexShrink: 0, ...style }}
                    />
                    <Text size="xs">{t(`graph.legend.${key}`)}</Text>
                  </Group>
                ))}
                <Group gap={8} wrap="nowrap">
                  {/* The folded-edge swatch draws with the edge's own dash pattern. */}
                  <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
                    <line x1={0} y1={4} x2={14} y2={4} stroke="currentColor" strokeWidth={1.5} style={FOLDED_EDGE_STYLE} />
                  </svg>
                  <Text size="xs">{t("graph.legend.folded")}</Text>
                </Group>
              </Stack>
            </Popover.Dropdown>
          </Popover>
        </Group>
      </CatalogToolbar>

      {layout.phase === "loading" && (
        <Text role="status" aria-label={t("graph.layout.loading")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("graph.layout.loading")}
        </Text>
      )}
      {layout.phase === "loadError" && (
        <Alert color="red" variant="light" title={t("graph.layout.loadFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{loadErrorMessage(layout.loadError, t)}</Text>
            <Button variant="default" size="xs" onClick={layout.retryLoad}>
              {t("graph.layout.retryLoad")}
            </Button>
          </Stack>
        </Alert>
      )}
      {layout.saveError != null && (
        <Alert color="red" variant="light" title={t("graph.layout.saveFailed")} style={{ flexShrink: 0 }}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{saveErrorMessage(layout.saveError, t, {
              // The layout document caps positions and collapsed ids (1,000 each, server-side).
              invalid: "common.graphLayout.saveLimit",
              failedStatus: "common.error.saveFailedStatus",
              failed: "common.error.saveFailedNetwork",
            })}</Text>
            <Button variant="default" size="xs" onClick={layout.retrySave}>
              {t("graph.layout.retrySave")}
            </Button>
          </Stack>
        </Alert>
      )}
      {!layout.saveError && layout.saving && (
        <Text role="status" aria-label={t("graph.layout.saving")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("graph.layout.saving")}
        </Text>
      )}
      {!layout.saveError && !layout.saving && layout.pending && (
        <Text role="status" aria-label={t("graph.layout.pending")} size="sm" c="dimmed" style={{ flexShrink: 0 }}>
          {t("graph.layout.pending")}
        </Text>
      )}

      {isError && (
        <Alert color="red" variant="light" title={t("graph.loadFailed")} style={{ flexShrink: 0 }}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      {isLoading && !data ? (
        <LoadingBlock />
      ) : gate.gate === "large" && gate.folded ? (
        <GraphLayoutGate
          kind="large"
          nodes={gate.folded.nodes.length}
          edges={gate.folded.edges.length}
          canShowTopLevel={gate.canShowTopLevel}
          onShowTopLevel={gate.showTopLevel}
          onShowAll={gate.showEverything}
        />
      ) : autoLayout.status === "error" && structural?.treeOnly ? (
        // Even the containment edges alone failed (Show everything above the gate): a retry would
        // fail identically, so say the graph is too large and offer the way back.
        <GraphLayoutGate
          kind="tooLarge"
          onShowTopLevel={gate.canShowTopLevel ? gate.showTopLevel : gate.leaveShowAll}
        />
      ) : autoLayout.status === "timeout" || autoLayout.status === "error" ? (
        <GraphLayoutGate kind="failed" timedOut={autoLayout.status === "timeout"} onRetry={autoLayout.retry} />
      ) : autoLayout.status === "pending" && !laid ? (
        <GraphLayoutGate kind="computing" />
      ) : !isLoading && !isError && baseLayout.nodes.length === 0 ? (
        <EmptyState
          icon={IconTopologyStar3}
          label={t("graph.empty")}
        />
      ) : (
        <Paper withBorder radius="md" className={classes.fillPageCanvas}>
          <ReactFlow
            nodes={nodes}
            edges={edges}
            nodeTypes={NODE_TYPES}
            onInit={setRfInstance}
            onNodesChange={onNodesChange}
            onNodeDragStart={onNodeDragStart}
            onNodeDragStop={onNodeDragStop}
            onNodeClick={onNodeClick}
            forceColorMode={colorScheme}
            fitView
            onlyRenderVisibleElements={isVirtualized(nodes.length)}
            // The drawn count straight from the store-bound array (React Flow forwards unknown props
            // to its wrapper): with virtualization the DOM holds only what is in view, so tests
            // read the full laid-out set here.
            data-drawn-nodes={nodes.length}
            // The zoom floor (0.05, GRAPH_MIN_ZOOM): a tall layout, such as a large workspace or a
            // namespace-clustered one, must still fit one view; fitView clamps to this floor.
            minZoom={GRAPH_MIN_ZOOM}
            nodesDraggable={layoutReady && mode === "manual"}
            nodesConnectable={false}
            edgesFocusable={false}
            proOptions={{ hideAttribution: false }}
          >
            <ClusterFrames frames={frames} />
            <Background />
            <Controls showInteractive={false} />
          </ReactFlow>
        </Paper>
      )}
    </Stack>
  );
}
