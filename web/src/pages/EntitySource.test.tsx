import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import EntitySource from "./EntitySource";
import { blueprintResponse, entityResponse, entitySourceResponse, pageOf } from "../test/fixtures";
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

function renderPage(source: () => Response = () => Response.json(LOCATION), members = [entityResponse({ identifier: "checkout" }), entityResponse({ id: 6, identifier: "billing", title: "Billing" })]) {
  const stub = mockFetch([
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
    expect(within(facts).getByText("Repository file")).toBeInTheDocument();
    expect(within(facts).getByText("2")).toBeInTheDocument();
    expect(await screen.findByRole("link", { name: "checkout" })).toHaveAttribute("href", "/entities/service/checkout");
    expect(screen.getByRole("link", { name: "billing" })).toBeInTheDocument();
    expect(stub.mock.calls.some(([url]) => String(url).includes(`sourceKey=${KEY}`))).toBe(true);
    // The key, never the address, is what reaches a path or a query string.
    expect(stub.mock.calls.every(([url]) => !String(url).includes("gitlab.example.test"))).toBe(true);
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
});
