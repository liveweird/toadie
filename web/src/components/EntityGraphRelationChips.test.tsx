import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { renderWithProviders, screen } from "../test/render";
import EntityGraphRelationChips from "./EntityGraphRelationChips";

describe("EntityGraphRelationChips", () => {
  test("every relation not switched off is checked, under the named group", () => {
    renderWithProviders(
      <EntityGraphRelationChips relations={["owner", "peer"]} disabled={new Set(["peer"])} onDisabledChange={vi.fn()} />,
    );
    expect(screen.getByRole("group", { name: "Relations" })).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "owner" })).toBeChecked();
    expect(screen.getByRole("checkbox", { name: "peer" })).not.toBeChecked();
  });

  test("switching a chip off reports the whole disabled set; switching it back on shrinks it", async () => {
    const onDisabledChange = vi.fn();
    const user = userEvent.setup();
    const { rerender } = renderWithProviders(
      <EntityGraphRelationChips relations={["owner", "peer"]} disabled={new Set()} onDisabledChange={onDisabledChange} />,
    );
    await user.click(screen.getByRole("checkbox", { name: "owner" }));
    expect(onDisabledChange).toHaveBeenLastCalledWith(new Set(["owner"]));

    rerender(
      <EntityGraphRelationChips relations={["owner", "peer"]} disabled={new Set(["owner", "peer"])} onDisabledChange={onDisabledChange} />,
    );
    await user.click(screen.getByRole("checkbox", { name: "peer" }));
    expect(onDisabledChange).toHaveBeenLastCalledWith(new Set(["owner"]));
  });
});
