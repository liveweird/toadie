import type { ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Edge, ReactFlowInstance } from "@xyflow/react";
import type { EntityGraphNode } from "../api/entities";
import { jsonResponse } from "../test/http";
import type { LaidOutNode } from "../utils/graphLayout";
import { useEntityGraphCanvas } from "./useEntityGraphCanvas";

type EntityNode = LaidOutNode<EntityGraphNode>;

const node = (id: string, entityId: number, x = 0): EntityNode => ({
  id,
  type: "entity",
  position: { x, y: 0 },
  data: { apiNode: { id, entityId, blueprint: "service", blueprintTitle: "Service", identifier: id, title: id, findings: 0 } },
});

const layoutOf = (...nodes: EntityNode[]) => ({ nodes, edges: [] as Edge[] });

let client: QueryClient;
function wrapper({ children }: { children: ReactNode }) {
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}

describe("useEntityGraphCanvas", () => {
  beforeEach(() => {
    client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    localStorage.setItem("toadie.auth.token", "fake-token");
    vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(jsonResponse(200, { generatedAt: 0, due: [2], overdue: [] }))));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  // Stable references, as the page holds them: a fresh object in the callback would re-run the rebuild every render.
  const NO_POSITIONS = {};
  const SAVED = { a: { x: 50, y: 60 } };

  test("rebuilds the live nodes and edges from the layout, Manual mode overlaying the saved positions", () => {
    const base = layoutOf(node("a", 1), node("b", 2));
    const auto = renderHook(() => useEntityGraphCanvas({ baseLayout: base, mode: "auto", positions: SAVED, visibleFrameLevels: null }), { wrapper });
    expect(auto.result.current.nodes.map((n) => n.position.x)).toEqual([0, 0]);

    const manual = renderHook(() => useEntityGraphCanvas({ baseLayout: base, mode: "manual", positions: SAVED, visibleFrameLevels: null }), { wrapper });
    expect(manual.result.current.nodes[0].position).toEqual({ x: 50, y: 60 });
    expect(manual.result.current.nodes[1].position).toEqual({ x: 0, y: 0 });
  });

  test("stamps the review overlay on the nodes already on the canvas, without a rebuild", async () => {
    const base = layoutOf(node("a", 1), node("b", 2));
    const { result } = renderHook(() => useEntityGraphCanvas({ baseLayout: base, mode: "auto", positions: NO_POSITIONS, visibleFrameLevels: null }), { wrapper });
    await waitFor(() => expect(result.current.nodes[1].data.review).toBe("DUE"));
    expect(result.current.nodes[0].data.review).toBeUndefined();
  });

  test("refits when the node SET changes, never on a position change", () => {
    const fitView = vi.fn();
    const instance = { fitView } as unknown as ReactFlowInstance<EntityNode, Edge>;
    const { result, rerender } = renderHook(
      ({ base, positions }) => useEntityGraphCanvas({ baseLayout: base, mode: "manual", positions, visibleFrameLevels: null }),
      { wrapper, initialProps: { base: layoutOf(node("a", 1)), positions: NO_POSITIONS as Record<string, { x: number; y: number }> } },
    );
    act(() => result.current.setRfInstance(instance));
    expect(fitView).toHaveBeenCalledTimes(1);

    rerender({ base: layoutOf(node("a", 1)), positions: SAVED });
    expect(fitView).toHaveBeenCalledTimes(1);

    rerender({ base: layoutOf(node("a", 1), node("b", 2)), positions: NO_POSITIONS });
    expect(fitView).toHaveBeenCalledTimes(2);
  });
});
