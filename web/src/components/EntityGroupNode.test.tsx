import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { NodeProps } from "@xyflow/react";

// Handle needs a live React Flow store — stub it (the canvas itself is e2e-tested).
vi.mock("@xyflow/react", () => ({
  Handle: () => null,
  Position: { Left: "left", Right: "right" },
}));

import EntityGroupNode from "./EntityGroupNode";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { LaidOutNode } from "../utils/graphLayout";
import { renderWithProviders, screen } from "../test/render";

function nodeProps(descendants: number, collapsed: boolean, onToggle = () => {}): NodeProps<LaidOutNode<EntityGraphNodeApi>> {
  return {
    data: {
      apiNode: {
        id: "group:user",
        entityId: 0,
        blueprint: "user",
        blueprintTitle: "User",
        identifier: "group:user",
        title: "User",
        findings: 0,
      },
      fold: { collapsed, descendants, onToggle },
    },
  } as unknown as NodeProps<LaidOutNode<EntityGraphNodeApi>>;
}

describe("EntityGroupNode", () => {
  test("is a named group, not a button: blueprint title, member count, no link role", () => {
    renderWithProviders(<EntityGroupNode {...nodeProps(150, true)} />);
    const face = screen.getByRole("group", { name: "User group, 150 entities" });
    expect(face).toHaveTextContent("User");
    expect(face).toHaveTextContent("150 entities");
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    // The only control is the fold toggle, a sibling of the face (axe nested-interactive).
    expect(face.querySelector("button")).toBeNull();
    expect(screen.getAllByRole("button")).toHaveLength(1);
  });

  test("the count is singular for one member", () => {
    renderWithProviders(<EntityGroupNode {...nodeProps(1, true)} />);
    expect(screen.getByRole("group", { name: "User group, 1 entity" })).toBeInTheDocument();
  });

  test("the shared fold toggle expands it, named after the group", async () => {
    const onToggle = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<EntityGroupNode {...nodeProps(150, true, onToggle)} />);
    await user.click(screen.getByRole("button", { name: "Expand User group, 150 hidden" }));
    expect(onToggle).toHaveBeenCalledTimes(1);
  });

  test("expanded, the toggle offers to collapse", () => {
    renderWithProviders(<EntityGroupNode {...nodeProps(150, false)} />);
    expect(screen.getByRole("button", { name: "Collapse User group" })).toBeInTheDocument();
  });
});
