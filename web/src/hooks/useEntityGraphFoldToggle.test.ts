import { describe, expect, test, vi } from "vitest";
import { renderHook } from "@testing-library/react";
import { groupNodeId } from "../utils/graphGroups";
import { useEntityGraphFoldToggle } from "./useEntityGraphFoldToggle";

type Update = Parameters<typeof useEntityGraphFoldToggle>[0];

/** Runs the updater a toggle handed to `update` against a layout document and returns the result. */
function applied(update: ReturnType<typeof vi.fn>, collapsed: string[]) {
  const updater = update.mock.calls[0][0] as (doc: { mode: string; positions: object; collapsed: string[] }) => unknown;
  return updater({ mode: "manual", positions: { a: { x: 1, y: 2 } }, collapsed });
}

describe("useEntityGraphFoldToggle", () => {
  test("toggles an id in the saved list, leaving the rest of the document alone", () => {
    const update = vi.fn();
    const { result } = renderHook(() => useEntityGraphFoldToggle(update as unknown as Update, false, null));
    result.current("service|a");
    expect(applied(update, ["x"])).toEqual({ mode: "manual", positions: { a: { x: 1, y: 2 } }, collapsed: ["x", "service|a"] });
    update.mockClear();
    result.current("x");
    expect(applied(update, ["x"])).toMatchObject({ collapsed: [] });
  });

  test("a temporary view takes the toggle instead and nothing is saved", () => {
    const update = vi.fn();
    const temporary = vi.fn();
    const { result } = renderHook(() => useEntityGraphFoldToggle(update as unknown as Update, false, temporary));
    result.current("service|a");
    expect(temporary).toHaveBeenCalledWith("service|a");
    expect(update).not.toHaveBeenCalled();
  });

  test("a group root only folds on the top-level overlay", () => {
    const update = vi.fn();
    const temporary = vi.fn();
    const group = groupNodeId("service");
    const off = renderHook(() => useEntityGraphFoldToggle(update as unknown as Update, false, temporary));
    off.result.current(group);
    expect(temporary).not.toHaveBeenCalled();
    expect(update).not.toHaveBeenCalled();
    const on = renderHook(() => useEntityGraphFoldToggle(update as unknown as Update, true, temporary));
    on.result.current(group);
    expect(temporary).toHaveBeenCalledWith(group);
  });

  test("the returned callback keeps its identity while the inputs change", () => {
    const first = vi.fn();
    const second = vi.fn();
    const { result, rerender } = renderHook(
      ({ temporary }) => useEntityGraphFoldToggle(vi.fn() as unknown as Update, false, temporary),
      { initialProps: { temporary: first as ((id: string) => void) | null } },
    );
    const before = result.current;
    rerender({ temporary: second });
    expect(result.current).toBe(before);
    result.current("n");
    expect(second).toHaveBeenCalledWith("n");
    expect(first).not.toHaveBeenCalled();
  });
});
