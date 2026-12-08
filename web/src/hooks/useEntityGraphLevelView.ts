import { useCallback, useMemo, useState } from "react";
import type { EntityGraphNode } from "../api/entities";
import { foldAtEntityGraphLevel, type EntityGraphLevelOption } from "../utils/entityGraphLevels";
import { foldGraph, type FoldableGraph, type FoldedGraph } from "../utils/graphFold";
import { graphGate } from "../utils/graphGate";
import type { HierarchyNode } from "../utils/hierarchy";

interface LevelZoom {
  level: string;
  toggledNodes: ReadonlySet<string>;
  visibleFrames: ReadonlySet<string>;
}

interface LevelView {
  scope: string;
  hiddenFrames: ReadonlySet<string>;
  zoom: LevelZoom | null;
}

function initialLevelView(scope: string): LevelView {
  return { scope, hiddenFrames: new Set(), zoom: null };
}

function withMembership(current: ReadonlySet<string>, id: string, included: boolean): ReadonlySet<string> {
  const next = new Set(current);
  if (included) next.add(id);
  else next.delete(id);
  return next;
}

/** Transient frame preferences and a reversible fold preset for the selected hierarchy. */
export function useEntityGraphLevelView(
  scope: string,
  forest: HierarchyNode<EntityGraphNode>[],
  levels: readonly EntityGraphLevelOption[],
  graph: FoldableGraph<EntityGraphNode> | null,
) {
  const [view, setView] = useState(() => initialLevelView(scope));
  if (view.scope !== scope) {
    setView(initialLevelView(scope));
  } else if (view.zoom && !levels.some((level) => level.value === view.zoom?.level)) {
    setView({ ...view, zoom: null });
  }

  const zoom = view.scope === scope ? view.zoom : null;
  const zoomLevel = zoom?.level ?? null;
  const toggledNodes = zoom?.toggledNodes;
  const zoomFold = useMemo(() => {
    if (zoomLevel === null) return null;
    const preset = foldAtEntityGraphLevel(forest, zoomLevel);
    if (!toggledNodes?.size) return preset;
    const collapsed = new Set(preset);
    for (const id of toggledNodes) {
      if (!collapsed.delete(id)) collapsed.add(id);
    }
    return collapsed;
  }, [forest, zoomLevel, toggledNodes]);

  const folded = useMemo(
    () => (graph && zoomFold ? foldGraph(graph, forest, zoomFold) : null),
    [graph, forest, zoomFold],
  );
  const [acceptedFold, setAcceptedFold] = useState<FoldedGraph<EntityGraphNode> | null>(null);
  if (acceptedFold && acceptedFold !== folded) setAcceptedFold(null);
  const showAll = folded !== null && acceptedFold === folded;
  const focus = folded ? {
    folded,
    showAll,
    gate: graphGate({ drawnNodes: folded.nodes.length, showAll }),
    showEverything: () => setAcceptedFold(folded),
  } : null;

  const visibleFrameLevels = useMemo(() => {
    if (zoom) return zoom.visibleFrames;
    if (!view.hiddenFrames.size) return null;
    return new Set(levels.filter((level) => !view.hiddenFrames.has(level.value)).map((level) => level.value));
  }, [levels, view.hiddenFrames, zoom]);

  function selectZoom(level: string | null) {
    setView((current) => ({
      ...current,
      zoom: level === null ? null : { level, toggledNodes: new Set(), visibleFrames: new Set([level]) },
    }));
  }

  function changeFrameLevel(id: string, visible: boolean) {
    setView((current) => current.zoom
      ? { ...current, zoom: { ...current.zoom, visibleFrames: withMembership(current.zoom.visibleFrames, id, visible) } }
      : { ...current, hiddenFrames: withMembership(current.hiddenFrames, id, !visible) });
  }

  const toggleZoomNode = useCallback((id: string) => {
    setView((current) => current.zoom
      ? { ...current, zoom: {
          ...current.zoom,
          toggledNodes: withMembership(current.zoom.toggledNodes, id, !current.zoom.toggledNodes.has(id)),
        } }
      : current);
  }, []);

  return { zoomLevel, focus, visibleFrameLevels, selectZoom, changeFrameLevel, toggleZoomNode };
}
