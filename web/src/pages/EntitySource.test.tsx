import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import EntitySource from "./EntitySource";
import { blueprintResponse, entityResponse, entitySourceRemoteStateResponse, entitySourceResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const downloadJson = vi.hoisted(() => vi.fn());
vi.mock("../utils/ontologyExport", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../utils/ontologyExport")>()),
  downloadJson,
}));

const KEY = "e".repeat(64);
const LOCATION = entitySourceResponse({
  key: KEY,
  sourceUrl: "https://gitlab.example.test/group/project/-/blob/main/catalog.json",
  entityCount: 2,
  lastSyncedAt: Date.now() - 60_000,
  oldestSyncedAt: Date.now() - 86_400_000,
  neverSyncedCount: 0,
  reference: { provider: "GITLAB", file: true },
});

function renderPage(
  source: () => Response = () => Response.json(LOCATION),
  remote: (url: string) => Response = () => Response.json(entitySourceRemoteStateResponse()),
  members = [entityResponse({ id: 5, identifier: "checkout" }), entityResponse({ id: 6, identifier: "billing", title: "Billing" })],
  overlay: { status: number; body: unknown } = { status: 500, body: {} },
) {
  const stub = mockFetch([
    { match: "/api/v1/entities/review-status", respond: overlay },
    { match: `/api/v1/entity-sources/${KEY}/remote-state`, respond: remote },
    { match: `/api/v1/entity-sources/${KEY}`, respond: source },
    { match: "/api/v1/entities", respond: () => Response.json(pageOf(members)) },
    { match: "/api/v1/blueprints", respond: () => Response.json(pageOf([blueprintResponse()])) },
  ]);
  vi.stubGlobal("fetch", stub);
  renderWithProviders(
    <Routes>
      <Route path="/ontology/sources/:key" element={<EntitySource />} />
    </Routes>,
    { route: `/ontology/sources/${KEY}` },
  );
  return stub;
}

describe("EntitySource details page", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    downloadJson.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows the address, the facts and the linked entities, each a link to its page", async () => {
    const stub = renderPage();
    expect(await screen.findByRole("heading", { level: 2, name: "Source location" })).toBeInTheDocument();
    expect(await screen.findByText(LOCATION.sourceUrl)).toBeInTheDocument();
    expect(screen.getByText("GitLab")).toBeInTheDocument();
    const facts = screen.getByRole("group", { name: "Location facts" });
    expect(await within(facts).findByText("Up to date")).toBeInTheDocument();
    expect(within(facts).getByText("2")).toBeInTheDocument();
    expect(await screen.findByRole("link", { name: "checkout" })).toHaveAttribute("href", "/entities/service/checkout");
    expect(screen.getByRole("link", { name: "billing" })).toBeInTheDocument();
    expect(stub.mock.calls.some(([url]) => String(url).includes(`sourceKey=${KEY}`))).toBe(true);
    // The key, never the address, is what reaches a path or a query string.
    expect(stub.mock.calls.every(([url]) => !String(url).includes("gitlab.example.test"))).toBe(true);
  });

  test("a due or overdue entity of the location wears the review marker beside its identifier; a failed overlay shows none", async () => {
    const stub = renderPage(undefined, undefined, undefined, {
      status: 200,
      body: { generatedAt: 1, due: [6], overdue: [5] },
    });
    const checkout = (await screen.findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(await within(checkout).findByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    const billing = screen.getByRole("link", { name: "billing" }).closest("tr")!;
    expect(within(billing).getByRole("img", { name: /^Review due/ })).toBeInTheDocument();
    expect(stub.mock.calls.filter(([url]) => url === "/api/v1/entities/review-status")).toHaveLength(1);
  });

  test("a failed review overlay shows no marker on the location's entities", async () => {
    const stub = renderPage();
    await screen.findByRole("link", { name: "checkout" });
    await waitFor(() => expect(stub.mock.calls.some(([url]) => url === "/api/v1/entities/review-status")).toBe(true));
    expect(screen.queryByRole("img", { name: /^Review / })).not.toBeInTheDocument();
  });

  test("Export JSON downloads the location's entities as one bare array", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Export JSON" }));
    await waitFor(() => expect(downloadJson).toHaveBeenCalledTimes(1));
    const [text, filename] = downloadJson.mock.calls[0] as [string, string];
    expect(filename).toBe(`toadie-source-${KEY.slice(0, 12)}.json`);
    expect(JSON.parse(text) as unknown[]).toHaveLength(2);
  });

  test("Sync from source and Delete are in the header and open their dialogs", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Sync from source" }));
    expect(await screen.findByRole("dialog", { name: "Sync from source" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Close" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await user.click(screen.getByRole("button", { name: "Delete" }));
    expect(await screen.findByRole("dialog", { name: "Remove this source location?" })).toBeInTheDocument();
  });

  test("the delete result stays on screen when the last entity is unlinked and the location stops existing", async () => {
    const user = userEvent.setup();
    let gone = false;
    const stub = mockFetch([
      { match: `/api/v1/entity-sources/${KEY}/remote-state`, respond: () => Response.json(entitySourceRemoteStateResponse()) },
      {
        method: "POST",
        match: `/api/v1/entity-sources/${KEY}/sync`,
        respond: (_url, init) => {
          gone = true;
          const body = JSON.parse(init?.body as string) as { rows: unknown[] };
          return Response.json({ syncId: "s", rows: body.rows.map((_, index) => ({ index, status: "UNLINKED", identifier: "checkout", blueprint: "service" })) });
        },
      },
      {
        match: `/api/v1/entity-sources/${KEY}`,
        respond: () => (gone ? jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404 }) : Response.json(LOCATION)),
      },
      { match: "/api/v1/entities", respond: () => Response.json(pageOf(gone ? [] : [entityResponse({ identifier: "checkout" })])) },
      { match: "/api/v1/blueprints", respond: () => Response.json(pageOf([blueprintResponse()])) },
    ]);
    vi.stubGlobal("fetch", stub);
    renderWithProviders(
      <Routes>
        <Route path="/ontology/sources/:key" element={<EntitySource />} />
      </Routes>,
      { route: `/ontology/sources/${KEY}` },
    );
    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Delete" }));
    await user.click(await screen.findByRole("button", { name: "Unlink entities" }));
    expect(await screen.findByRole("table", { name: "Sync results" })).toBeInTheDocument();
    expect(await screen.findByText(/no longer exists/)).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Sync results" })).toBeInTheDocument();
  });

  test("a location no entity is linked to any more reads as gone, with the way back", async () => {
    renderPage(() => jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404, detail: "Source location not found" }));
    expect(await screen.findByText(/no longer exists/)).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2, name: "Source location" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to source locations" })).toHaveAttribute("href", "/ontology/sources");
  });

  test("any other failure is a red alert, not the gone state", async () => {
    renderPage(() => jsonResponse(500, { type: "about:blank", title: "Boom", status: 500, detail: "x" }));
    expect(await screen.findByRole("heading", { level: 2, name: "Source location" })).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText(/no longer exists/)).toBeNull());
  });

  test("the facts show when the file changed in the repository and whether it did since the import, and Check now asks again", async () => {
    const user = userEvent.setup();
    const stub = renderPage(
      () => Response.json({ ...LOCATION, reviewedAt: Date.now() - 3_600_000 }),
      (url) => Response.json(entitySourceRemoteStateResponse(url.includes("refresh=true") ? { change: "CHANGED" } : {})),
    );
    const facts = await screen.findByRole("group", { name: "Location facts" });
    expect(await within(facts).findByText("Up to date")).toBeInTheDocument();
    expect(within(facts).getByText("Last modified in repository")).toBeInTheDocument();
    expect(within(facts).getByText("Reconciled with the file")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Check now" }));
    expect(await within(facts).findByText("Changed in repository")).toBeInTheDocument();
    const calls = stub.mock.calls.map(([url]) => String(url)).filter((url) => url.includes("remote-state"));
    expect(calls.at(-1)).toBe(`/api/v1/entity-sources/${KEY}/remote-state?refresh=true`);
    expect(calls.every((url) => !url.includes("gitlab.example.test"))).toBe(true);
  });

  test("checks the administrator turned off are said in words and offer no Check now", async () => {
    const stub = renderPage(
      () => Response.json(LOCATION),
      () => Response.json(entitySourceRemoteStateResponse({ status: "DISABLED", committedAt: null, revision: null, change: "UNKNOWN", changeBasis: null })),
    );
    const facts = await screen.findByRole("group", { name: "Location facts" });
    expect(await within(facts).findByText("Checks are turned off")).toBeInTheDocument();
    expect(within(facts).getByText("The administrator turned off the checks against GitHub and GitLab.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Check now" })).toBeNull();
    expect(stub.mock.calls.filter(([url]) => String(url).includes("remote-state"))).toHaveLength(1);
  });

  test("a never-reviewed location says Never, and an address that is not a file offers no Check now", async () => {
    const stub = renderPage(() => Response.json({ ...LOCATION, reference: { provider: "GITLAB", file: false } }));
    const facts = await screen.findByRole("group", { name: "Location facts" });
    expect(within(facts).getByText("Never")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Check now" })).toBeNull();
    expect(stub.mock.calls.some(([url]) => String(url).includes("remote-state"))).toBe(false);
  });
});
