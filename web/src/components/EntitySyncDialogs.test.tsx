import { useState } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import EntitySyncDialogs from "./EntitySyncDialogs";
import { blueprintResponse, entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { toSyncTarget, type EntitySyncTarget } from "../utils/entitySync";

const KEY = "ab".repeat(32);
const ADDRESS = "https://example.test/catalog/services.json";
const ENTITY = entityResponse({ id: 5, identifier: "checkout", sourceUrl: ADDRESS });
const doc = (identifier: string, title = identifier) => ({ blueprint: "service", identifier, title });

function setup({ state = {}, file = [doc("checkout", "From file")] as unknown, stateStatus = 200 } = {}) {
  const stub = mockFetch([
    { match: "/api/v1/blueprints", respond: () => jsonResponse(200, pageOf([blueprintResponse()])) },
    {
      match: "/api/v1/entities/5/sync",
      respond: () => jsonResponse(stateStatus, { sourceUrl: ADDRESS, lastSyncedAt: 0, sourceKey: KEY, sourceEntityCount: 3, ...state }),
    },
    { match: "/api/v1/entities/5", respond: () => jsonResponse(200, ENTITY) },
    { method: "POST", match: "/api/v1/entities/fetch", respond: () => jsonResponse(200, { content: JSON.stringify(file) }) },
    {
      method: "POST",
      match: "/api/v1/entities/import/check",
      respond: () => jsonResponse(200, { results: [{ index: 0, blueprint: "service", identifier: "checkout", status: "UPDATED", id: 5 }] }),
    },
    {
      method: "POST",
      match: `/api/v1/entity-sources/${KEY}/sync/check`,
      respond: () =>
        jsonResponse(200, {
          rows: [
            { index: 0, id: 5, blueprint: "service", identifier: "checkout", status: "REMOTE_CHANGED", updatedAt: 1, order: 0 },
            { id: 6, blueprint: "service", identifier: "added", status: "NOT_YET_IN_FILE", updatedAt: 2 },
          ],
        }),
    },
    { method: "POST", match: `/api/v1/entity-sources/${KEY}/sync`, respond: () => jsonResponse(200, { syncId: "s", rows: [{ index: 0, status: "UPDATED" }] }) },
    { method: "PUT", match: `/api/v1/entity-sources/${KEY}/review`, respond: () => jsonResponse(200, { key: KEY }) },
  ]);
  vi.stubGlobal("fetch", stub);
  return stub;
}

const onSourceApplied = vi.fn();

function Host() {
  const [target, setTarget] = useState<EntitySyncTarget | null>(null);
  return (
    <>
      <button onClick={() => setTarget(toSyncTarget(ENTITY))}>open</button>
      <EntitySyncDialogs target={target} onClose={() => setTarget(null)} onSourceApplied={onSourceApplied} />
    </>
  );
}

const callsTo = (stub: ReturnType<typeof setup>, suffix: string) => stub.mock.calls.filter(([url]) => String(url).endsWith(suffix));

describe("EntitySyncDialogs", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    onSourceApplied.mockReset();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  async function open() {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(screen.getByRole("button", { name: "open" }));
    const dialog = await screen.findByRole("dialog", { name: "Sync from source — checkout" });
    return { user, dialog };
  }

  test("asks first, with just this entity preselected, and reads no file until answered", async () => {
    const stub = setup();
    const { dialog } = await open();
    const group = within(dialog).getByRole("radiogroup", { name: "What to sync" });
    expect(within(group).getByRole("radio", { name: "Just this entity" })).toBeChecked();
    expect(within(group).getByRole("radio", { name: "All entities in the source file" })).not.toBeChecked();
    expect(await within(dialog).findByText(/In Toadie 3 entities use it/)).toBeInTheDocument();
    expect(callsTo(stub, "/entities/fetch")).toHaveLength(0);
  });

  test("just this entity opens the one-entity comparison", async () => {
    const stub = setup();
    const { user } = await open();
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    expect(await screen.findByRole("button", { name: "Overwrite stored copy" })).toBeInTheDocument();
    expect(callsTo(stub, "/sync/check")).toHaveLength(0);
  });

  test("a file holding one OTHER entity is not taken for a rename when the source is shared", async () => {
    setup({ file: [doc("billing")], state: { lastSyncedAt: 7 } });
    const { user } = await open();
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    expect(await screen.findByText(/The file holds one entity, and it is not this one/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Overwrite stored copy" })).toBeDisabled();
  });

  test.each([[[doc("billing")]], [[doc("billing"), doc("orders")]]])("a never-synced entity the file does not hold is said to be missing YET (%#)", async (file) => {
    setup({ file });
    const { user } = await open();
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    expect(await screen.findByText(/does not contain this entity yet/)).toBeInTheDocument();
  });

  test("all entities opens the whole-file sync by key and reports what it changed", async () => {
    const stub = setup();
    const { user } = await open();
    await user.click(screen.getByRole("radio", { name: "All entities in the source file" }));
    await user.click(await screen.findByRole("button", { name: "Continue" }));

    const notYet = await screen.findByRole("group", { name: "Not in the file yet" });
    expect(within(notYet).getByText("service/added")).toBeInTheDocument();
    expect(within(notYet).getByRole("radio", { name: "Keep, stays linked" })).toBeChecked();
    expect(screen.queryByRole("group", { name: "No longer in the file" })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    expect(onSourceApplied).toHaveBeenCalledExactlyOnceWith(new Set([5]));
    expect(stub.mock.calls.every(([url]) => !String(url).includes("example.test"))).toBe(true);
  });

  test("when the source cannot be read only this entity is offered", async () => {
    setup({ stateStatus: 400 });
    const { dialog } = await open();
    expect(await within(dialog).findByText(/could not read which other entities use this source/)).toBeInTheDocument();
    expect(within(dialog).getByRole("radio", { name: "All entities in the source file" })).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Continue" })).toBeEnabled();
  });

  test("an entity unlinked meanwhile is said to have no source", async () => {
    setup({ state: { sourceUrl: undefined, sourceKey: undefined, sourceEntityCount: undefined } });
    const { dialog } = await open();
    expect(await within(dialog).findByText("This entity no longer has a source URL.")).toBeInTheDocument();
    expect(within(dialog).getByRole("radio", { name: "All entities in the source file" })).toBeDisabled();
  });

  test("closing and opening again asks again", async () => {
    setup();
    const { user } = await open();
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    await screen.findByRole("button", { name: "Overwrite stored copy" });
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    await user.click(screen.getByRole("button", { name: "open" }));
    expect(await screen.findByRole("radiogroup", { name: "What to sync" })).toBeInTheDocument();
  });
});
