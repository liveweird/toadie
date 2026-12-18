import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import DeleteEntitySourceModal from "./DeleteEntitySourceModal";
import type { SourceLocationTarget } from "./SyncEntitySourceModal";
import { entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const KEY = "ab".repeat(32);
const TARGET: SourceLocationTarget = { key: KEY, sourceUrl: "https://example.test/catalog.json", entityCount: 2 };
const ENTITIES = [entityResponse({ id: 1, identifier: "pay", updatedAt: 11 }), entityResponse({ id: 2, identifier: "shop", updatedAt: 22 })];

function setup({
  list = () => Response.json(pageOf(ENTITIES, { pageSize: 100 })),
  apply = (body) => Response.json({ syncId: "s", rows: body.rows.map((_, index) => ({ index, status: "UNLINKED" })) }),
}: {
  list?: (url: string) => Response;
  apply?: (body: { rows: Record<string, unknown>[] }) => Response;
} = {}) {
  const stub = mockFetch([
    { match: "/api/v1/entities", respond: list },
    { method: "POST", match: `/api/v1/entity-sources/${KEY}/sync`, respond: (_url, init) => apply(JSON.parse(init?.body as string)) },
  ]);
  vi.stubGlobal("fetch", stub);
  return stub;
}
const applied = (stub: ReturnType<typeof setup>) =>
  stub.mock.calls.filter(([url, init]) => String(url).endsWith("/sync") && (init as RequestInit | undefined)?.method === "POST");

describe("DeleteEntitySourceModal", () => {
  const onClose = vi.fn();
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    onClose.mockReset();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });
  const open = (target: SourceLocationTarget | null = TARGET) => renderWithProviders(<DeleteEntitySourceModal target={target} onClose={onClose} />);

  test("asks every time and starts on Unlink only; the delete option and its warning name the count", async () => {
    setup();
    const user = userEvent.setup();
    open();
    const group = await screen.findByRole("radiogroup", { name: "What happens to the entities" });
    expect(within(group).getByRole("radio", { name: "Unlink only: keep the 2 entities and clear their source link" })).toBeChecked();
    expect(within(group).getByRole("radio", { name: "Also delete the 2 entities" })).not.toBeChecked();
    expect(screen.queryByText(/Deleted entities are removed from Toadie/)).not.toBeInTheDocument();
    await user.click(within(group).getByRole("radio", { name: "Also delete the 2 entities" }));
    expect(screen.getByText(/Deleted entities are removed from Toadie/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Delete entities" })).toBeInTheDocument();
  });

  test("it shows and acts on the entities it read when it opened, not on the page's count or a later list", async () => {
    let entities = [...ENTITIES, entityResponse({ id: 3, identifier: "new", updatedAt: 33 })];
    const stub = setup({ list: () => Response.json(pageOf(entities, { pageSize: 100 })) });
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole("radio", { name: "Also delete the 3 entities" }));
    entities = [...entities, entityResponse({ id: 4, identifier: "later", updatedAt: 44 })];
    await user.click(screen.getByRole("button", { name: "Delete entities" }));
    await screen.findByRole("table", { name: "Sync results" });
    const sent = JSON.parse((applied(stub)[0][1] as RequestInit).body as string).rows;
    expect(sent.map((row: { id: number; expectedUpdatedAt: number }) => [row.id, row.expectedUpdatedAt])).toEqual([[1, 11], [2, 22], [3, 33]]);
  });

  test("unlinking sends one UNLINK per entity with the stamp it just read, by key", async () => {
    const stub = setup();
    const invalidate = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const user = userEvent.setup();
    open();
    await screen.findByRole("radiogroup");
    await user.click(screen.getByRole("button", { name: "Unlink entities" }));
    await screen.findByRole("table", { name: "Sync results" });
    expect(JSON.parse((applied(stub)[0][1] as RequestInit).body as string)).toEqual({
      rows: [
        { action: "UNLINK", id: 1, expectedUpdatedAt: 11 },
        { action: "UNLINK", id: 2, expectedUpdatedAt: 22 },
      ],
    });
    expect(screen.getByText(/Unlinked: 2\./)).toBeInTheDocument();
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entitySourceRemote"] });
    expect(stub.mock.calls.every(([url]) => !String(url).includes("example.test"))).toBe(true);
    invalidate.mockRestore();
    await user.click(screen.getByRole("button", { name: "Close" }));
    expect(onClose).toHaveBeenCalled();
  });

  test("deleting sends DELETE and lists the entities that are still referenced with their referrers", async () => {
    const stub = setup({
      apply: (body) =>
        Response.json({
          syncId: "s",
          rows: [
            { index: 0, status: "REFERENCED", identifier: "pay", blueprint: "service", referrers: ["system/shop"] },
            { index: 1, status: "DELETED", identifier: "shop", blueprint: "service" },
          ].slice(0, body.rows.length),
        }),
    });
    const user = userEvent.setup();
    open();
    await user.click(await screen.findByRole("radio", { name: "Also delete the 2 entities" }));
    await user.click(screen.getByRole("button", { name: "Delete entities" }));
    expect(await screen.findByText("Still referenced by: system/shop")).toBeInTheDocument();
    expect(screen.getByText("Still referenced")).toBeInTheDocument();
    expect(screen.getByText("Deleted")).toBeInTheDocument();
    // The refused one is asked again after the other was deleted (its referrer may have been in the set).
    const bodies = applied(stub).map((call) => JSON.parse((call[1] as RequestInit).body as string).rows);
    expect(bodies[0].map((row: { action: string }) => row.action)).toEqual(["DELETE", "DELETE"]);
    expect(bodies[1]).toEqual([{ action: "DELETE", id: 1, expectedUpdatedAt: 11 }]);
  });

  test("a location with more entities than one request group handles is refused before anything is written", async () => {
    const stub = setup({ list: () => Response.json(pageOf([], { total: 5000 })) });
    open();
    expect(await screen.findByText("This location holds 5000 entities. At most 2000 can be handled at once.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Unlink entities" })).toBeDisabled();
    expect(applied(stub)).toHaveLength(0);
  });

  test("a failed read of the entities says so, and an apply with an unknown outcome says it may have saved some", async () => {
    setup({ list: () => jsonResponse(500, { status: 500 }) });
    const user = userEvent.setup();
    const first = open();
    expect(await screen.findByText("Could not read the entities of this location.")).toBeInTheDocument();
    first.unmount();

    setup({ apply: () => jsonResponse(503, { status: 503 }) });
    open();
    await screen.findByRole("radiogroup");
    await user.click(screen.getByRole("button", { name: "Unlink entities" }));
    expect(await screen.findByText(/The result of the last request is unknown/)).toBeInTheDocument();
  });

  test("Cancel closes; a closed modal asks for nothing", async () => {
    const stub = setup();
    const user = userEvent.setup();
    const view = open();
    await user.click(await screen.findByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalled();
    view.unmount();
    stub.mockClear();
    open(null);
    expect(stub).not.toHaveBeenCalled();
  });
});
