import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { ApiError } from "../api/http";
import { renderWithProviders, screen } from "../test/render";
import EntityGraphLayoutStatus from "./EntityGraphLayoutStatus";

type Layout = Parameters<typeof EntityGraphLayoutStatus>[0]["layout"];

function renderStatus(overrides: Record<string, unknown> = {}) {
  const layout = {
    phase: "ready",
    document: { mode: "auto", positions: {}, collapsed: [] },
    loadError: null,
    saveError: null,
    saving: false,
    pending: false,
    update: vi.fn(),
    retryLoad: vi.fn(),
    retrySave: vi.fn(),
    ...overrides,
  } as unknown as Layout;
  const view = renderWithProviders(<EntityGraphLayoutStatus layout={layout} />);
  return { layout, ...view };
}

describe("EntityGraphLayoutStatus", () => {
  test("renders nothing while the saved layout is idle", () => {
    renderStatus();
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  test("names the layout loading", () => {
    renderStatus({ phase: "loading" });
    expect(screen.getByRole("status", { name: "Loading saved layout…" })).toBeInTheDocument();
  });

  test("a load failure shows an Alert whose Retry reloads", async () => {
    const { layout } = renderStatus({ phase: "loadError", loadError: new ApiError(500, {}) });
    expect(screen.getByText("Failed to load the saved layout")).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Retry loading layout" }));
    expect(layout.retryLoad).toHaveBeenCalledTimes(1);
  });

  test("a save failure shows an Alert whose Retry saves again, and hides the progress notices", async () => {
    const { layout } = renderStatus({ saveError: new ApiError(500, {}), saving: true, pending: true });
    expect(screen.getByText("Failed to save the layout")).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Retry saving layout" }));
    expect(layout.retrySave).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
  });

  test("saving wins over a pending save", () => {
    renderStatus({ saving: true, pending: true });
    expect(screen.getAllByRole("status")).toHaveLength(1);
  });

  test("a pending save is announced on its own", () => {
    renderStatus({ pending: true });
    expect(screen.getAllByRole("status")).toHaveLength(1);
  });
});
