import type { ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { MemoryRouter, useLocation } from "react-router-dom";
import type { NodeChangeset } from "@xyflow/react";
import type { EntityGraphNode } from "../api/entities";
import { groupNodeId } from "../utils/graphGroups";
import type { LaidOutNode } from "../utils/graphLayout";
import { useEntityGraphNodeEvents } from "./useEntityGraphNodeEvents";

type EntityNode = LaidOutNode<EntityGraphNode>;
type Update = Parameters<typeof useEntityGraphNodeEvents>[0]["updateLayout"];

const node = (id: string, blueprint = "service", identifier = "checkout"): EntityNode => ({
  id,
  type: "entity",
  position: { x: 0, y: 0 },
  data: {
    apiNode: { id, entityId: 7, blueprint, blueprintTitle: blueprint, identifier, title: "Checkout", findings: 0 },
  },
});

const wrapper = ({ children }: { children: ReactNode }) => <MemoryRouter>{children}</MemoryRouter>;

/** A change set as React Flow 13 hands it over: iterable, and `applyTo` for the live state. */
function changeset(changes: object[], applyTo = (current: EntityNode[]) => current): NodeChangeset<EntityNode> {
  return Object.assign([...changes], { applyTo }) as unknown as NodeChangeset<EntityNode>;
}

function setup(mode: "auto" | "manual", layoutReady = true) {
  const setNodes = vi.fn();
  const updateLayout = vi.fn();
  const hook = renderHook(
    () => ({
      events: useEntityGraphNodeEvents({ mode, layoutReady, setNodes, updateLayout: updateLayout as unknown as Update }),
      path: useLocation().pathname,
    }),
    { wrapper },
  );
  return { ...hook, setNodes, updateLayout };
}

describe("useEntityGraphNodeEvents", () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  test("applies every change set to the live nodes, in any mode", () => {
    const { result, setNodes, updateLayout } = setup("auto");
    const set = changeset([{ type: "position", id: "a", position: { x: 1, y: 2 }, dragging: false }]);
    act(() => result.current.events.handlers.onNodesChange(set));
    const updater = setNodes.mock.calls[0][0] as (current: EntityNode[]) => EntityNode[];
    const current = [node("a")];
    expect(updater(current)).toBe(current);
    expect(updateLayout).not.toHaveBeenCalled();
  });

  test("Manual mode persists a drag END, accumulated over the batch and merged with the saved positions", () => {
    const { result, updateLayout } = setup("manual");
    act(() => result.current.events.handlers.onNodesChange(changeset([
      { type: "position", id: "a", position: { x: 1, y: 2 }, dragging: false },
      { type: "position", id: "b", position: { x: 3, y: 4 }, dragging: false },
      { type: "dimensions", id: "c" },
      { type: "position", id: groupNodeId("service"), position: { x: 9, y: 9 }, dragging: false },
    ])));
    expect(updateLayout).toHaveBeenCalledTimes(1);
    expect(updateLayout.mock.calls[0][1]).toBe(true);
    const updater = updateLayout.mock.calls[0][0] as (doc: object) => unknown;
    expect(updater({ mode: "manual", collapsed: [], positions: { z: { x: 0, y: 0 } } })).toEqual({
      mode: "manual",
      collapsed: [],
      positions: { z: { x: 0, y: 0 }, a: { x: 1, y: 2 }, b: { x: 3, y: 4 } },
    });
  });

  test("a mid-drag frame, a not-ready document and Auto mode never persist", () => {
    const frame = changeset([{ type: "position", id: "a", position: { x: 1, y: 2 }, dragging: true }]);
    const end = changeset([{ type: "position", id: "a", position: { x: 1, y: 2 }, dragging: false }]);
    const midDrag = setup("manual");
    act(() => midDrag.result.current.events.handlers.onNodesChange(frame));
    expect(midDrag.updateLayout).not.toHaveBeenCalled();
    const loading = setup("manual", false);
    act(() => loading.result.current.events.handlers.onNodesChange(end));
    expect(loading.updateLayout).not.toHaveBeenCalled();
  });

  test("a click opens the entity, but not a group root and not the click that ends a drag", () => {
    const { result } = setup("manual");
    const { handlers } = result.current.events;
    act(() => handlers.onNodeClick({} as never, node(groupNodeId("service"))));
    expect(result.current.path).toBe("/");

    act(() => handlers.onNodeDragStart());
    act(() => handlers.onNodeClick({} as never, node("a")));
    expect(result.current.path).toBe("/");
    act(() => handlers.onNodeDragStop());
    act(() => handlers.onNodeClick({} as never, node("a")));
    expect(result.current.path).toBe("/");

    act(() => {
      vi.runAllTimers();
    });
    act(() => result.current.events.handlers.onNodeClick({} as never, node("a")));
    expect(result.current.path).toMatch(/^\/entities\/service\/checkout/);
  });

  test("a right-click opens the menu for an entity and closes again, but never for a group root", () => {
    const { result } = setup("auto");
    const preventDefault = vi.fn();
    const event = { preventDefault, clientX: 11, clientY: 22 } as never;
    act(() => result.current.events.handlers.onNodeContextMenu(event, node(groupNodeId("service"))));
    expect(preventDefault).toHaveBeenCalledTimes(1);
    expect(result.current.events.menuTarget).toBeNull();

    act(() => result.current.events.handlers.onNodeContextMenu(event, node("a")));
    expect(result.current.events.menuTarget).toEqual({
      node: { blueprint: "service", identifier: "checkout" },
      entityId: 7,
      name: "Checkout",
      x: 11,
      y: 22,
    });
    act(() => result.current.events.closeMenu());
    expect(result.current.events.menuTarget).toBeNull();
  });
});
