import { useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { Alert, Group, Stack } from "@mantine/core";
import { IconTopologyStar3 } from "@tabler/icons-react";
import type { Blueprint } from "../api/blueprints";
import BulkChangeButton from "../components/BulkChangeButton";
import EmptyState from "../components/EmptyState";
import EntityGraphCanvas from "../components/EntityGraphCanvas";
import EntityGraphLayoutControls, { type LayoutMode } from "../components/EntityGraphLayoutControls";
import EntityGraphLayoutFailure from "../components/EntityGraphLayoutFailure";
import EntityGraphLayoutStatus from "../components/EntityGraphLayoutStatus";
import EntityGraphLevelControls from "../components/EntityGraphLevelControls";
import EntityGraphRelationChips from "../components/EntityGraphRelationChips";
import EntityGraphToolbar from "../components/EntityGraphToolbar";
import EntityNodeContextMenu from "../components/EntityNodeContextMenu";
import EntityQueryBar from "../components/EntityQueryBar";
import GraphLayoutGate from "../components/GraphLayoutGate";
import HierarchyPicker from "../components/HierarchyPicker";
import LoadingBlock from "../components/LoadingBlock";
import { useBlueprints } from "../hooks/useBlueprints";
import { useEntityGraphCanvas } from "../hooks/useEntityGraphCanvas";
import { useEntityGraphFilterState } from "../hooks/useEntityGraphFilterState";
import { useEntityGraphFoldToggle } from "../hooks/useEntityGraphFoldToggle";
import { useEntityGraphLevelView } from "../hooks/useEntityGraphLevelView";
import { useEntityGraphNodeEvents } from "../hooks/useEntityGraphNodeEvents";
import { useEntityGraphQuery } from "../hooks/useEntityGraphQuery";
import { useEntityQuery } from "../hooks/useEntityQuery";
import { useGraphLayout } from "../hooks/useGraphLayout";
import { useGraphLayoutWorker } from "../hooks/useGraphLayoutWorker";
import { useHierarchies } from "../hooks/useHierarchies";
import { useLargeGraphGate } from "../hooks/useLargeGraphGate";
import { useStableIdSet } from "../hooks/useStableIdSet";
import { isString, useStoredState } from "../hooks/useStoredState";
import { useSessionUserId } from "../auth";
import classes from "../theme.module.css";
import { singleVisibleBlueprint } from "../utils/entityBulk";
import { buildEntityHierarchy, effectiveHierarchyId, relationsOf } from "../utils/entityGraph";
import {
  decorateEntityLayout,
  ENTITY_GROUPS,
  foldableGraphOf,
  resolveCanvasView,
  structuralJob,
} from "../utils/entityGraphCanvas";
import { entityGraphLevelOptions } from "../utils/entityGraphLevels";
import { loadErrorMessage } from "../utils/saveError";
import { blueprintTierLookup } from "../utils/tiers";
import type { GraphPositions } from "../utils/graphLayout";

const EMPTY_POSITIONS: GraphPositions = {};
const EMPTY_COLLAPSED: string[] = [];
const NO_BLUEPRINTS: Blueprint[] = [];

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
  const { blueprints, loading: blueprintsLoading } = useBlueprints();
  const activeBlueprints = useMemo(() => blueprints.map((b) => b.identifier), [blueprints]);
  const tierOf = useMemo(() => blueprintTierLookup(blueprints), [blueprints]);
  const filters = useEntityGraphFilterState("entityGraph", activeBlueprints, blueprintsLoading, tierOf, { review: true });
  const focus = filters.controls.focus;
  const { hierarchies } = useHierarchies();
  const [storedHierarchyId, setStoredHierarchyId] = useStoredState("entityGraph.hierarchy", "", isString);
  const hierarchyId = effectiveHierarchyId(storedHierarchyId, hierarchies.map((h) => h.value));

  const query = useEntityQuery();
  const { graph, isLoading, isError, error, refusedRun, runDiagnostics, diagnostics, appliedCount } =
    useEntityGraphQuery(filters, query);
  const completionSchema = useMemo(() => ({ blueprints, hierarchies: hierarchies.map((h) => h.value) }), [blueprints, hierarchies]);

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

  const filtered = useMemo(
    () => (graph ? foldableGraphOf(graph, disabled, focus, focusBlueprints) : null),
    [graph, disabled, focus, focusBlueprints],
  );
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
  const onFoldToggle = useEntityGraphFoldToggle(updateLayout, topLevelActive, toggleTemporary);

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

  const baseLayout = useMemo(
    () => decorateEntityLayout(laid, { structural, temporaryFold, layoutReady, topLevelActive, tierOf, onToggle: onFoldToggle }),
    [laid, structural, temporaryFold, layoutReady, topLevelActive, tierOf, onFoldToggle],
  );

  const { visibleFrameLevels } = levelView;
  const { nodes, edges, setNodes, setRfInstance, paint } = useEntityGraphCanvas({
    baseLayout,
    mode,
    positions,
    visibleFrameLevels,
  });
  const { handlers, menuTarget, closeMenu } = useEntityGraphNodeEvents({ mode, layoutReady, setNodes, updateLayout });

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
        pills={<EntityGraphRelationChips relations={relations} disabled={disabled} onDisabledChange={setDisabled} />}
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
        <EntityGraphLayoutControls
          mode={mode}
          layoutReady={layoutReady}
          onModeChange={(value) => layout.update((current) => ({ ...current, mode: value }))}
          onResetPositions={() => layout.update((current) => ({ ...current, positions: {} }))}
          expandAll={
            levelView.zoomLevel === null && baseLayout.anyCollapsed
              ? {
                  disabled: !temporaryFold && !layoutReady,
                  onClick: () => {
                    // Leave the top-level overlay before editing the user's saved list.
                    if (topLevelActive) {
                      gate.clearOverlay();
                      return;
                    }
                    if (collapsed.length > 0) {
                      layout.update((current) => ({ ...current, collapsed: [] }));
                    }
                  },
                }
              : null
          }
          onClearTopLevel={topLevelActive ? gate.clearOverlay : null}
        />
        <BulkChangeButton
          size="xs"
          blueprint={singleVisibleBlueprint(filters.values.blueprints, activeBlueprints)}
          q={filters.values.q}
          team={filters.values.team}
          reviewFilter={filters.controls.review}
        />
      </EntityGraphToolbar>

      <EntityGraphLayoutStatus layout={layout} />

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
        <EntityGraphLayoutFailure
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
        <EntityGraphCanvas
          nodes={paint.nodes}
          edges={edges}
          frames={paint.frames}
          drawnCount={nodes.length}
          draggable={layoutReady && mode === "manual"}
          onInit={setRfInstance}
          handlers={handlers}
        >
          <EntityNodeContextMenu
            target={menuTarget}
            hierarchyId={hierarchyId}
            onRun={query.runText}
            onClose={closeMenu}
          />
        </EntityGraphCanvas>
      )}
    </Stack>
  );
}
