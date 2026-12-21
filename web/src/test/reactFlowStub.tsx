/* eslint-disable react-refresh/only-export-components */
// -- test scaffolding: mocked helpers/components share one file (the test/render.tsx idiom);
// fast-refresh is irrelevant under vitest.
import { useEffect, useRef, useState } from "react";

/**
 * The `@xyflow/react` mock shared by the Graph, Entity graph, and Entity hierarchy page
 * tests (extracted from `pages/Graph.test.tsx` in v1.25.0, where it originated). React
 * Flow needs real DOM measurement (ResizeObserver, bounding boxes) that happy-dom can't give,
 * so the canvas is stubbed to a list of node buttons; the real rendering is e2e's job. The
 * pure shaping (`filterGraph`/`layoutGraph`/`foldGraph`/`entityGraph`) is covered by their own
 * unit tests. The stub ignores props it doesn't render — every prop a page relies on must be
 * surfaced here explicitly (draggability as a data attribute, positions as spans, drags as
 * buttons that replay React Flow's drag event sequence, click-after-drag included).
 *
 * A node's face text is `name ?? identifier` and its bracketed second field is
 * `status ?? blueprint` — the catalog graph's `GraphNode` carries the first pair, the entity
 * graph's `EntityGraphNode` the second, so ONE stub renders both without changing the
 * catalog Render page's existing text-based assertions.
 *
 * Usage: `vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));` — the dynamic
 * import's resolved module IS the mock (its named exports match what `@xyflow/react` callers
 * use), so no wrapper object is needed at the call site.
 */

type StubApiNode = {
  name?: string;
  status?: string;
  identifier?: string;
  blueprint?: string;
};

type StubNodeData = {
  apiNode: StubApiNode;
  frameRoot?: boolean;
  /** The review status the Entity graph page stamps (2.74.0), exposed as an attribute. */
  review?: string;
  fold?: {
    collapsed: boolean;
    descendants: number;
    disabled?: boolean;
    onToggle: () => void;
  };
};

type StubNode = {
  id: string;
  type?: string;
  draggable?: boolean;
  position: { x: number; y: number };
  data: StubNodeData;
};

/**
 * Every `fitView()` call across every stub-rendered canvas, recorded as the SORTED node ids
 * the stub currently held at call time — pins the ordering the "re-fit only after the expanded
 * node set has reached React Flow" regression cares about (Graph.test.tsx/
 * EntityGraph.test.tsx). A real React Flow instance queues `fitView()` and resolves it once
 * every node the STORE holds has been measured; this stub instead reads a ref updated on every
 * render (never inside an effect), so a call made from a stale `structureKey` genuinely observes
 * a stale node set rather than one the stub happened to have caught up to by mount order alone.
 * Tests reset this array in `beforeEach` (`fitViewCalls.length = 0`).
 */
export const fitViewCalls: string[][] = [];

function faceLabel(apiNode: StubApiNode): string {
  const primary = apiNode.name ?? apiNode.identifier ?? "";
  const secondary = apiNode.status ?? apiNode.blueprint ?? "";
  return `${primary} [${secondary}]`;
}

type StubNodeChange = { type: string; id?: string; position?: { x: number; y: number }; dragging?: boolean };

/**
 * The 13.x change-set handed to `onNodesChange` (a `NodeChangeset` with `applyTo`). The stub
 * applies only position changes, the only kind the pages' tests emit.
 */
export class NodeChangeset {
  private readonly changes: StubNodeChange[];

  constructor(changes: StubNodeChange[] = []) {
    this.changes = changes;
  }

  applyTo<T extends { id: string; position?: { x: number; y: number } }>(nodes: T[]): T[] {
    let next = nodes;
    for (const change of this.changes) {
      if (change.type !== "position" || !change.id || !change.position) continue;
      const position = change.position;
      next = next.map((n) => (n.id === change.id ? { ...n, position } : n));
    }
    return next;
  }

  *[Symbol.iterator](): Iterator<StubNodeChange> {
    yield* this.changes;
  }
}

export function useNodesState<T>(initial: T[]) {
  const [nodes, setNodes] = useState(initial);
  return [nodes, setNodes, () => {}] as const;
}

export function useEdgesState<T>(initial: T[]) {
  const [edges, setEdges] = useState(initial);
  return [edges, setEdges, () => {}] as const;
}

export function ReactFlow({
  nodes,
  edges,
  nodesDraggable,
  onlyRenderVisibleElements,
  minZoom,
  "data-drawn-nodes": drawnNodes,
  onInit,
  onNodesChange,
  onNodeDragStart,
  onNodeDragStop,
  onNodeClick,
  onNodeContextMenu,
  children,
}: {
  nodes: StubNode[];
  edges: { id: string; label?: unknown; style?: { strokeDasharray?: unknown; strokeWidth?: unknown } }[];
  nodesDraggable?: boolean;
  onlyRenderVisibleElements?: boolean;
  minZoom?: number;
  "data-drawn-nodes"?: number;
  onInit?: (instance: { fitView: () => void }) => void;
  onNodesChange?: (changes: NodeChangeset) => void;
  onNodeDragStart?: () => void;
  onNodeDragStop?: () => void;
  onNodeClick?: (event: unknown, node: StubNode) => void;
  onNodeContextMenu?: (event: unknown, node: StubNode) => void;
  children?: React.ReactNode;
}) {
  // Kept in sync with the LATEST rendered `nodes` prop via an unconditional (no-deps) effect —
  // never mutated during render (React forbids that). Child effects run before a parent's own
  // effects within the SAME commit, so by the time a page's `fitView()`-calling effect (declared
  // on the parent) runs, this one has already updated for that commit: a `fitView()` call made
  // from an instance minted once at mount always reads the node set the stub most recently
  // rendered with, never one it happens to have caught up to only by mount-order luck.
  const nodesRef = useRef(nodes);
  useEffect(() => {
    nodesRef.current = nodes;
  });

  useEffect(() => {
    // Real React Flow calls `onInit` once, when the instance is created — never again on
    // later prop changes, which is exactly what a page's `setRfInstance(instance)` relies on.
    onInit?.({
      fitView: () => {
        fitViewCalls.push(nodesRef.current.map((n) => n.id).sort());
      },
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps -- mount-once, mirroring React Flow's own onInit contract
  }, []);

  return (
    <div
      data-testid="flow"
      data-draggable={String(nodesDraggable ?? true)}
      data-virtualized={String(onlyRenderVisibleElements ?? false)}
      data-min-zoom={minZoom}
      data-drawn-nodes={drawnNodes}
    >
      {/* The canvas overlays (cluster frames, Background, Controls) are children. */}
      {children}
      {/* Edges by id with their label — the fold's re-attribution is asserted on these; style
          attributes expose folded/ownership dashes and selected-hierarchy emphasis. */}
      {edges.map((e) => (
        <span
          key={e.id}
          data-testid={`edge:${e.id}`}
          data-dash={String(e.style?.strokeDasharray ?? "")}
          data-stroke-width={String(e.style?.strokeWidth ?? "")}
        >
          {String(e.label ?? "")}
        </span>
      ))}
      {nodes.map((n) => (
        // The node's own `type` (the Entity graph's synthetic group roots use `entityGroup`) and
        // per-node `draggable` ride attributes, so a page's per-node choices are assertable.
        <div
          key={n.id}
          data-testid={`node:${n.id}`}
          data-node-type={n.type}
          data-node-draggable={String(n.draggable ?? "")}
          data-frame-root={String(n.data.frameRoot ?? false)}
          data-review={n.data.review}
        >
          <button type="button" onClick={(e) => onNodeClick?.(e, n)}>
            {faceLabel(n.data.apiNode)}
          </button>
          {/* The custom node's fold toggle, as the page hands it over in node data. */}
          {n.data.fold && (
            <button
              type="button"
              aria-label={
                n.data.fold.collapsed
                  ? `Expand ${n.data.apiNode.name ?? n.data.apiNode.identifier}, ${n.data.fold.descendants} hidden`
                  : `Collapse ${n.data.apiNode.name ?? n.data.apiNode.identifier}`
              }
              disabled={n.data.fold.disabled}
              onClick={n.data.fold.onToggle}
            >
              fold
            </button>
          )}
          <span data-testid={`pos:${n.id}`}>{`${n.position.x},${n.position.y}`}</span>
          {/* Right-click stand-in: a synthetic event carrying `preventDefault` plus fixed
              pointer coordinates, the shape `hooks/useEntityGraphNodeEvents.ts`'s `onNodeContextMenu` reads. */}
          <button
            type="button"
            data-testid={`context:${n.id}`}
            onClick={() => onNodeContextMenu?.({ preventDefault: () => {}, clientX: 100, clientY: 200 }, n)}
          >
            context {n.id}
          </button>
          <button
            type="button"
            data-testid={`drag:${n.id}`}
            onClick={(e) => {
              onNodeDragStart?.();
              onNodesChange?.(new NodeChangeset([
                { type: "position", id: n.id, position: { x: 111, y: 222 }, dragging: true },
              ]));
              onNodesChange?.(new NodeChangeset([
                { type: "position", id: n.id, position: { x: 111, y: 222 }, dragging: false },
              ]));
              onNodeDragStop?.();
              // React Flow fires the click after a drag gesture too — the page must swallow it.
              onNodeClick?.(e, n);
            }}
          >
            drag {n.id}
          </button>
        </div>
      ))}
      {/* A multi-select drag ends SEVERAL nodes in ONE changes batch — the page must
          accumulate them into a single persisted map, not last-write-wins. */}
      <button
        type="button"
        data-testid="drag-multi"
        onClick={() => {
          onNodeDragStart?.();
          onNodesChange?.(new NodeChangeset([
            { type: "position", id: nodes[0]?.id, position: { x: 11, y: 12 }, dragging: false },
            { type: "position", id: nodes[1]?.id, position: { x: 21, y: 22 }, dragging: false },
          ]));
          onNodeDragStop?.();
        }}
      >
        drag multi
      </button>
    </div>
  );
}

export function Background() {
  return null;
}

export function Controls() {
  return null;
}

export function Handle() {
  return null;
}

export const Position = { Left: "left", Right: "right" };

// The cluster frames render through the viewport portal; here it is just a passthrough so
// the frames show up as ordinary DOM and can be asserted on.
export function ViewportPortal({ children }: { children: React.ReactNode }) {
  return <div>{children}</div>;
}

// The viewport-culled frames (2.86.0) read the viewport store; the stub's canvas is never
// measured (no size), which `framesInView` answers with every frame.
const STUB_VIEWPORT = { paneDragging: false, transform: [0, 0, 1] as [number, number, number], width: 0, height: 0 };
export function useViewportStore<T>(selector: (state: typeof STUB_VIEWPORT) => T): T {
  return selector(STUB_VIEWPORT);
}
