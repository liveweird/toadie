import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { renderWithProviders, screen } from "../test/render";
import EntityGraphLayoutControls from "./EntityGraphLayoutControls";

type Props = Parameters<typeof EntityGraphLayoutControls>[0];

function renderControls(overrides: Partial<Props> = {}) {
  const props: Props = {
    mode: "auto",
    layoutReady: true,
    onModeChange: vi.fn(),
    onResetPositions: vi.fn(),
    expandAll: null,
    onClearTopLevel: null,
    ...overrides,
  };
  renderWithProviders(<EntityGraphLayoutControls {...props} />);
  return props;
}

describe("EntityGraphLayoutControls", () => {
  test("switching the layout mode reports the chosen mode", async () => {
    const props = renderControls();
    await userEvent.setup().click(screen.getByText("Manual"));
    expect(props.onModeChange).toHaveBeenCalledWith("manual");
  });

  test("the mode switch waits for the saved layout; Reset layout appears in Manual mode only", () => {
    renderControls({ layoutReady: false });
    expect(screen.getByRole("radio", { name: "Manual" })).toBeDisabled();
    expect(screen.queryByRole("button", { name: "Reset layout" })).not.toBeInTheDocument();
  });

  test("Reset layout is offered in Manual mode and reports a click", async () => {
    const props = renderControls({ mode: "manual" });
    await userEvent.setup().click(screen.getByRole("button", { name: "Reset layout" }));
    expect(props.onResetPositions).toHaveBeenCalledTimes(1);
  });

  test("Expand all renders only when the page offers it", () => {
    renderControls();
    expect(screen.queryByRole("button", { name: "Expand all" })).not.toBeInTheDocument();
  });

  test("Expand all reports a click while enabled", async () => {
    const onClick = vi.fn();
    renderControls({ expandAll: { disabled: false, onClick } });
    await userEvent.setup().click(screen.getByRole("button", { name: "Expand all" }));
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  test("a disabled Expand all stays inert", () => {
    renderControls({ expandAll: { disabled: true, onClick: vi.fn() } });
    expect(screen.getByRole("button", { name: "Expand all" })).toBeDisabled();
  });

  test("the Top level badge shows only while the overlay is on and clears it", async () => {
    const onClear = vi.fn();
    renderControls({ onClearTopLevel: onClear });
    await userEvent.setup().click(screen.getByRole("button", { name: "Leave the top-level view" }));
    expect(onClear).toHaveBeenCalledTimes(1);
  });

  test("always carries the Legend", () => {
    renderControls();
    expect(screen.getByRole("button", { name: "Legend" })).toBeInTheDocument();
  });
});
