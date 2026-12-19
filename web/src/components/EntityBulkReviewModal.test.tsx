import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { notifications } from "@mantine/notifications";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import type { BulkTarget } from "./EntityBulkChangeModal";
import EntityBulkReviewModal from "./EntityBulkReviewModal";

const TARGETS: BulkTarget[] = [
  { id: 1, identifier: "checkout", title: "Checkout" },
  { id: 2, identifier: "billing", title: "Billing" },
  { id: 3, identifier: "ghost", title: "Ghost" },
];

const MIXED = {
  bulkId: "run-1",
  results: [
    { id: 1, identifier: "checkout", title: "Checkout", status: "REVIEWED", updatedAt: 5 },
    { id: 2, identifier: "billing", title: "Billing", status: "ERROR", message: "Storage failed" },
    { id: 3, status: "STALE", message: "the entity no longer exists" },
  ],
};

function setup(respond?: MockRoute["respond"], targets: BulkTarget[] = TARGETS) {
  const bodies: unknown[] = [];
  vi.stubGlobal(
    "fetch",
    mockFetch([
      {
        method: "POST",
        match: "/api/v1/entities/bulk-review",
        respond: (url, init) => {
          bodies.push(JSON.parse(init?.body as string));
          return typeof respond === "function" ? respond(url, init) : jsonResponse(200, MIXED);
        },
      },
    ]),
  );
  const onClose = vi.fn();
  const onApplied = vi.fn();
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const invalidate = vi.spyOn(queryClient, "invalidateQueries");
  renderWithProviders(<EntityBulkReviewModal targets={targets} onClose={onClose} onApplied={onApplied} />, { queryClient });
  return { bodies, onClose, onApplied, invalidate };
}

describe("EntityBulkReviewModal", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("one confirm names the count and sends nothing until it is pressed", async () => {
    const { bodies } = setup();
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/Mark 3 entities as reviewed\?/)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Mark 3 as reviewed" })).toBeEnabled();
    expect(bodies).toHaveLength(0);
  });

  test("the singular reads in the singular", async () => {
    setup(undefined, [TARGETS[0]]);
    expect(await screen.findByText(/Mark 1 entity as reviewed\?/)).toBeInTheDocument();
  });

  test("confirming posts the ids only, shows a result per entity and tells the page which rows were marked", async () => {
    const user = userEvent.setup();
    const toast = vi.spyOn(notifications, "show");
    const { bodies, onApplied, invalidate } = setup();
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Mark 3 as reviewed" }));

    expect(await within(dialog).findByText("Reviewed: 1, not reviewed: 2.")).toBeInTheDocument();
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "Marked 1 entity as reviewed" }));
    expect(bodies).toEqual([{ entities: [{ id: 1 }, { id: 2 }, { id: 3 }] }]);
    const table = within(dialog).getByRole("table", { name: "Bulk review results" });
    const rows = within(table).getAllByRole("row");
    expect(within(rows[1]).getByText("checkout")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Reviewed")).toBeInTheDocument();
    expect(within(rows[2]).getByText("Failed")).toBeInTheDocument();
    expect(within(rows[2]).getByText("Storage failed")).toBeInTheDocument();
    expect(within(rows[3]).getByText("#3")).toBeInTheDocument();
    expect(within(rows[3]).getByText("Skipped")).toBeInTheDocument();
    expect(within(dialog).getByText("Entities that were not marked stay selected, so you can try again.")).toBeInTheDocument();

    expect(onApplied).toHaveBeenCalledWith(MIXED.results);
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities"] }));
  });

  test("an all-reviewed run shows no retry hint", async () => {
    const user = userEvent.setup();
    setup(() => jsonResponse(200, { bulkId: "r", results: MIXED.results.slice(0, 1).map((row) => ({ ...row })) }), [TARGETS[0]]);
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Mark 1 as reviewed" }));
    expect(await within(dialog).findByText("Reviewed: 1, not reviewed: 0.")).toBeInTheDocument();
    expect(within(dialog).queryByText(/stay selected/)).not.toBeInTheDocument();
  });

  test("a refused request (400) says to select fewer and keeps the confirm for a retry", async () => {
    const user = userEvent.setup();
    const { onApplied } = setup(() => jsonResponse(400, { title: "bad", status: 400 }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Mark 3 as reviewed" }));
    expect(await within(dialog).findByText("The server refused this request. Select fewer entities and try again.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Mark 3 as reviewed" })).toBeEnabled();
    expect(onApplied).not.toHaveBeenCalled();
  });

  test("a failure with an unknown outcome is never retried from the dialog and refreshes the page behind it", async () => {
    const user = userEvent.setup();
    const { invalidate, onApplied } = setup(() => jsonResponse(500, { title: "boom", status: 500 }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Mark 3 as reviewed" }));
    expect(await within(dialog).findByText(/The result is unknown/)).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Mark 3 as reviewed" })).not.toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Close" })).toBeEnabled();
    expect(onApplied).not.toHaveBeenCalled();
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities"] }));
  });

  test("Cancel closes without sending anything", async () => {
    const user = userEvent.setup();
    const { bodies, onClose } = setup();
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(bodies).toHaveLength(0);
  });
});
