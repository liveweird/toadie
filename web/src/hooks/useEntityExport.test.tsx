import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import ExportEntityModal from "../components/ExportEntityModal";
import { blueprintResponse, entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { downloadJson } from "../utils/ontologyExport";
import { useEntityExport } from "./useEntityExport";

vi.mock("../utils/ontologyExport", async (original) => ({ ...(await original<object>()), downloadJson: vi.fn() }));

const KEY = "ab".repeat(32);
const ADDRESS = "https://example.test/catalog/services.json";
const LINKED = entityResponse({ id: 5, identifier: "checkout", sourceUrl: ADDRESS });
const SIBLING = entityResponse({ id: 6, identifier: "billing", sourceUrl: ADDRESS });

function setup({ count = 2, total = 2, status = 200 } = {}) {
  const stub = mockFetch([
    { match: "/api/v1/blueprints", respond: () => jsonResponse(200, pageOf([blueprintResponse()])) },
    { match: "/api/v1/entities/5/sync", respond: () => jsonResponse(status, { sourceUrl: ADDRESS, lastSyncedAt: 0, sourceKey: KEY, sourceEntityCount: count }) },
    { match: "/api/v1/entities", respond: () => jsonResponse(200, { items: [SIBLING, LINKED], page: 1, pageSize: 100, total }) },
  ]);
  vi.stubGlobal("fetch", stub);
  return stub;
}

function Host({ entity }: { entity: typeof LINKED }) {
  const exporter = useEntityExport();
  return (
    <>
      <button onClick={() => void exporter.request(entity, blueprintResponse())}>export</button>
      <ExportEntityModal exporter={exporter} />
    </>
  );
}

const downloaded = () => {
  const [text, name] = vi.mocked(downloadJson).mock.calls[0];
  return { body: JSON.parse(text) as { identifier: string } | { identifier: string }[], name };
};

describe("useEntityExport", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    vi.mocked(downloadJson).mockReset();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  async function start(entity = LINKED) {
    const user = userEvent.setup();
    renderWithProviders(<Host entity={entity} />);
    await user.click(screen.getByRole("button", { name: "export" }));
    return user;
  }

  test("an entity without a source downloads at once, without a question or a request about it", async () => {
    const stub = setup();
    await start(entityResponse({ id: 5, identifier: "checkout" }));
    expect(downloaded().body).toMatchObject({ identifier: "checkout" });
    expect(stub.mock.calls.some(([url]) => String(url).endsWith("/sync"))).toBe(false);
  });

  test("an entity alone at its source downloads at once", async () => {
    setup({ count: 1 });
    await start();
    await waitFor(() => expect(downloadJson).toHaveBeenCalledOnce());
    expect(downloaded().name).toBe("toadie-entity-service-checkout.json");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("a shared source is asked about, with all entities preselected, and exports them as one array", async () => {
    setup();
    const user = await start();
    const dialog = await screen.findByRole("dialog", { name: "Export JSON — checkout" });
    expect(within(dialog).getByRole("radio", { name: "All 2 entities of this source" })).toBeChecked();
    expect(downloadJson).not.toHaveBeenCalled();
    await user.click(await within(dialog).findByRole("button", { name: "Export JSON" }));
    await waitFor(() => expect(downloadJson).toHaveBeenCalledOnce());
    expect((downloaded().body as { identifier: string }[]).map((document) => document.identifier)).toEqual(["billing", "checkout"]);
    expect(downloaded().name).toBe(`toadie-source-${KEY.slice(0, 12)}.json`);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("just this entity exports the one document", async () => {
    setup();
    const user = await start();
    await user.click(await screen.findByRole("radio", { name: "Just this entity" }));
    await user.click(screen.getByRole("button", { name: "Export JSON" }));
    expect(downloaded().body).toMatchObject({ identifier: "checkout" });
  });

  test("a refused export of all keeps the question open with the reason", async () => {
    setup({ count: 2001, total: 2001 });
    const user = await start();
    await user.click(await screen.findByRole("button", { name: "Export JSON" }));
    expect(await screen.findByText(/an export is limited to 2000/)).toBeInTheDocument();
    expect(downloadJson).not.toHaveBeenCalled();
    expect(screen.getByRole("dialog", { name: "Export JSON — checkout" })).toBeInTheDocument();
  });

  test("when the source cannot be read it says so and still exports this entity", async () => {
    setup({ status: 400 });
    const user = await start();
    expect(await screen.findByText(/could not read which other entities use this source/)).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "All entities in the source file" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "Export JSON" }));
    expect(downloaded().body).toMatchObject({ identifier: "checkout" });
  });
});
