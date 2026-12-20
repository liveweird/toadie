import { describe, expect, test } from "vitest";
import type { Edge } from "@xyflow/react";
import type { Blueprint } from "../api/blueprints";
import type { EntityGraph, EntityGraphNode } from "../api/entities";
import { blueprintResponse } from "../test/fixtures";
import {
  foldableGraphOf,
  paintHierarchyFrames,
  resolveCanvasView,
  styleEdges,
  toggleCollapsed,
  withGroupFace,
} from "./entityGraphCanvas";
import { entityGraphEdgeKey, OWNERSHIP_EDGE_STYLE } from "./entityGraph";
import { groupNodeId } from "./graphGroups";
import type { ClusterFrame, LaidOutNode } from "./graphLayout";
import { OWNERSHIP_RELATION } from "./systemBlueprints";

const api = (blueprint: string, identifier: string): EntityGraphNode => ({
  id: `${blueprint}|${identifier}`,
  entityId: 1,
  blueprint,
  blueprintTitle: blueprint,
  identifier,
  title: identifier,
  findings: 0,
});

const laid = (id: string, data: Record<string, unknown> = {}, blueprint = "service"): LaidOutNode<EntityGraphNode> => ({
  id,
  type: "entity",
  position: { x: 0, y: 0 },
  data: { apiNode: api(blueprint, id), ...data },
});

const edge = (source: string, target: string, field: string, style?: Edge["style"]): Edge => ({
  id: `${source}>${target}:${field}`,
  source,
  target,
  data: { field },
  ...(style ? { style } : {}),
});

describe("toggleCollapsed", () => {
  test("adds an id that is not collapsed and removes one that is", () => {
    expect(toggleCollapsed({ collapsed: ["a"] }, "b")).toEqual(["a", "b"]);
    expect(toggleCollapsed({ collapsed: ["a", "b"] }, "a")).toEqual(["b"]);
  });
});

describe("styleEdges", () => {
  const key = entityGraphEdgeKey({ sourceId: "a", targetId: "b", relation: "parent" });

  test("thickens a selected hierarchy edge and leaves the others alone", () => {
    const styled = styleEdges([edge("a", "b", "parent"), edge("a", "c", "peer")], new Set([key]));
    expect(styled[0].style).toEqual({ strokeWidth: 2 });
    expect(styled[1].style).toBeUndefined();
  });

  test("a fold's own style wins over the hierarchy emphasis", () => {
    const dashed = { strokeDasharray: "4 3" };
    expect(styleEdges([edge("a", "b", "parent", dashed)], new Set([key]))[0].style).toBe(dashed);
  });

  test("an ownership edge draws dotted gray, the fold's style spread last", () => {
    const [plain] = styleEdges([edge("a", "t", OWNERSHIP_RELATION)], new Set());
    expect(plain.style).toEqual(OWNERSHIP_EDGE_STYLE);
    const [folded] = styleEdges([edge("a", "t", OWNERSHIP_RELATION, { strokeDasharray: "1" })], new Set());
    expect(folded.style).toEqual({ ...OWNERSHIP_EDGE_STYLE, strokeDasharray: "1" });
  });
});

describe("withGroupFace", () => {
  const fold = { collapsed: false, descendants: 2, disabled: false, onToggle: () => {} };

  test("an entity node is returned untouched", () => {
    const node = laid("service|a", { fold });
    expect(withGroupFace(node, false)).toBe(node);
  });

  test("a group root gets its own face, is not draggable and its toggle follows the overlay", () => {
    const group = laid(groupNodeId("service"), { fold });
    const live = withGroupFace(group, true);
    expect(live.type).toBe("entityGroup");
    expect(live.draggable).toBe(false);
    expect(live.data.fold?.disabled).toBe(false);
    expect(withGroupFace(group, false).data.fold?.disabled).toBe(true);
  });
});

describe("paintHierarchyFrames", () => {
  const frame = (key: string): ClusterFrame => ({ key, label: key, x: 0, y: 0, width: 1, height: 1 });
  const nodes = [
    laid("r1", { frameRoot: true }, "team"),
    laid("r2", { frameRoot: true }, "service"),
    laid("leaf"),
  ];

  test("no filter (or no frames) paints everything as laid out", () => {
    expect(paintHierarchyFrames(nodes, [frame("r1")], null)).toEqual({ nodes, frames: [frame("r1")] });
    const visible = new Set(["team"]);
    expect(paintHierarchyFrames(nodes, [], visible)).toEqual({ nodes, frames: [] });
  });

  test("hides the frame and the frame-root mark of a blueprint that is not visible", () => {
    const painted = paintHierarchyFrames(nodes, [frame("r1"), frame("r2")], new Set(["team"]));
    expect(painted.frames.map((f) => f.key)).toEqual(["r1"]);
    expect(painted.nodes.map((n) => n.data.frameRoot)).toEqual([true, false, undefined]);
  });
});

describe("foldableGraphOf", () => {
  const graph: EntityGraph = {
    nodes: [api("service", "a"), api("service", "b")],
    edges: [
      { sourceId: "service|a", targetId: "service|b", relation: "peer", hierarchies: [], ownership: false },
      { sourceId: "service|a", targetId: "service|b", relation: "owner", hierarchies: [], ownership: false },
    ],
  };

  test("a switched-off relation chip drops its edges and maps relation onto field", () => {
    const shaped = foldableGraphOf(graph, new Set(["peer"]), null, []);
    expect(shaped.edges).toEqual([{ sourceId: "service|a", targetId: "service|b", field: "owner" }]);
    expect(shaped.nodes).toHaveLength(2);
  });

  test("a Focus thins edges by the relation's tier on its source blueprint", () => {
    const blueprints: Blueprint[] = [
      blueprintResponse({
        identifier: "service",
        tiers: { relations: { peer: 1, owner: 3 } },
      }),
    ];
    const shaped = foldableGraphOf(graph, new Set(), 1, blueprints);
    expect(shaped.edges.map((e) => e.field)).toEqual(["peer"]);
  });
});

describe("resolveCanvasView", () => {
  const folded = { nodes: [], edges: [], info: new Map() };
  const gate = {
    folded: null,
    overlay: null,
    toggle: () => {},
    showTopLevel: () => {},
    leaveShowAll: () => {},
    canShowTopLevel: true,
  } as unknown as Parameters<typeof resolveCanvasView>[0];

  test("without a Zoom level the gate's view is drawn; the overlay makes the fold temporary", () => {
    const plain = resolveCanvasView(gate, { focus: null } as unknown as Parameters<typeof resolveCanvasView>[1]);
    expect(plain.toggleTemporary).toBeNull();
    expect(plain.onLargeFailure).toBe(gate.showTopLevel);
    const overlay = { ...gate, overlay: new Set(["x"]) } as unknown as typeof gate;
    expect(resolveCanvasView(overlay, { focus: null } as never).toggleTemporary).toBe(gate.toggle);
  });

  test("a Zoom level replaces the fold, drops the overlay and fails back to clearing the zoom", () => {
    const toggleZoomNode = () => {};
    const selectZoom = (level: string | null) => calls.push(level);
    const calls: (string | null)[] = [];
    const view = resolveCanvasView(gate, {
      focus: { folded, showAll: false, gate: "layout", showEverything: () => {} },
      toggleZoomNode,
      selectZoom,
    } as unknown as Parameters<typeof resolveCanvasView>[1]);
    expect(view.folded).toBe(folded);
    expect(view.overlay).toBeNull();
    expect(view.canShowTopLevel).toBe(false);
    expect(view.toggleTemporary).toBe(toggleZoomNode);
    view.onLargeFailure();
    expect(calls).toEqual([null]);
  });
});
