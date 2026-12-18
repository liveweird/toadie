import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import EntitySources from "./EntitySources";
import { blueprintResponse, entityResponse, entitySourceResponse, pageOf } from "../test/fixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const downloadJson = vi.hoisted(() => vi.fn());
vi.mock("../utils/ontologyExport", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../utils/ontologyExport")>()),
  downloadJson,
}));

function PathProbe() {
  return <div data-testid="probe">{useLocation().pathname}</div>;
}

const GITHUB_KEY = "b".repeat(64);
const REPO_KEY = "c".repeat(64);
const OTHER_KEY = "d".repeat(64);
const SOURCES = [
  entitySourceResponse({
    key: GITHUB_KEY,
    sourceUrl: "https://github.com/acme/catalog/blob/main/services.json",
    entityCount: 3,
    lastSyncedAt: Date.now() - 3_600_000,
    oldestSyncedAt: Date.now() - 7_200_000,
    neverSyncedCount: 1,
    reference: { provider: "GITHUB", file: true },
  }),
  entitySourceResponse({
    key: REPO_KEY,
    sourceUrl: "https://github.com/acme/catalog",
    entityCount: 1,
    reference: { provider: "GITHUB", file: false },
  }),
  entitySourceResponse({ key: OTHER_KEY, sourceUrl: "javascript:alert(1)", entityCount: 2, neverSyncedCount: 2 }),
];

type Routes_ = { sources?: (url: string) => Response; members?: (url: string) => Response };

function renderPage({ sources, members }: Routes_ = {}) {
  const stub = mockFetch([
    { match: "/api/v1/entity-sources", respond: sources ?? (() => Response.json(pageOf(SOURCES))) },
    { match: "/api/v1/entities", respond: members ?? (() => Response.json(pageOf([entityResponse()]))) },
    { match: "/api/v1/blueprints", respond: () => Response.json(pageOf([blueprintResponse()])) },
  ]);
  vi.stubGlobal("fetch", stub);
  renderWithProviders(
    <Routes>
      <Route path="/ontology/sources" element={<EntitySources />} />
      <Route path="/ontology/sources/:key" element={<PathProbe />} />
    </Routes>,
    { route: "/ontology/sources" },
  );
  return stub;
}

describe("EntitySources page", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    downloadJson.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("lists each location with its address, count, last sync and what kind of address it is", async () => {
    renderPage();
    expect(await screen.findByRole("heading", { level: 2, name: "Source locations" })).toBeInTheDocument();
    const file = (await screen.findByRole("link", { name: "https://github.com/acme/catalog/blob/main/services.json" })).closest("tr")!;
    expect(file).toHaveTextContent("GitHub");
    expect(within(file).getByText("3")).toBeInTheDocument();
    expect(within(file).getByText("Repository file")).toBeInTheDocument();
    expect(within(file).getByText("1 entity never synced")).toBeInTheDocument();
    expect(within(file).getByRole("link", { name: "Open the address on github.com in a new tab" })).toHaveAttribute("rel", "noreferrer");

    const repo = screen.getByRole("link", { name: "https://github.com/acme/catalog" }).closest("tr")!;
    expect(within(repo).getByText("Not a file")).toBeInTheDocument();
    expect(within(repo).getByText(/blob or raw link/)).toBeInTheDocument();
    expect(within(repo).getByText("Never synced")).toBeInTheDocument();

    expect(screen.getByText("3 total")).toBeInTheDocument();
  });

  test("an address is a link out only when httpLink accepts it; any other host reads Not tracked", async () => {
    renderPage();
    const row = (await screen.findByRole("link", { name: "javascript:alert(1)" })).closest("tr")!;
    expect(within(row).getByText("Not tracked (GitHub and GitLab only)")).toBeInTheDocument();
    expect(within(row).queryByRole("link", { name: /Open the address/ })).toBeNull();
    // The text itself links to the details by KEY, never to the address.
    expect(screen.getByRole("link", { name: "javascript:alert(1)" })).toHaveAttribute("href", `/ontology/sources/${OTHER_KEY}`);
  });

  test("the row menu opens the details by key", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
    await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
    await user.click(await screen.findByRole("menuitem", { name: "Details" }));
    expect(await screen.findByTestId("probe")).toHaveTextContent(`/ontology/sources/${REPO_KEY}`);
  });

  test("Export JSON downloads one bare array of the location's entities, named by the key", async () => {
    const user = userEvent.setup();
    const stub = renderPage({
      members: () => Response.json(pageOf([entityResponse({ identifier: "a" }), entityResponse({ id: 6, identifier: "b" })])),
    });
    await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
    await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
    await user.click(await screen.findByRole("menuitem", { name: "Export JSON" }));
    await waitFor(() => expect(downloadJson).toHaveBeenCalledTimes(1));
    const [text, filename] = downloadJson.mock.calls[0] as [string, string];
    expect(filename).toBe(`toadie-source-${REPO_KEY.slice(0, 12)}.json`);
    expect((JSON.parse(text) as Array<{ identifier: string }>).map((doc) => doc.identifier)).toEqual(["a", "b"]);
    expect(stub.mock.calls.some(([url]) => String(url).includes(`sourceKey=${REPO_KEY}`))).toBe(true);
    expect(text).not.toContain("github.com");
  });

  test("a location above the export cap produces no file and an inline error", async () => {
    const user = userEvent.setup();
    renderPage({ members: () => Response.json(pageOf([entityResponse()], { total: 2001 })) });
    await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
    await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
    await user.click(await screen.findByRole("menuitem", { name: "Export JSON" }));
    expect(await screen.findByText(/has 2001 entities; an export is limited to 2000/)).toBeInTheDocument();
    expect(downloadJson).not.toHaveBeenCalled();
  });

  test("the address filter is sent to the server", async () => {
    const user = userEvent.setup();
    const stub = renderPage();
    await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    const filter = await screen.findByLabelText("Address");
    await user.type(filter, "gitlab");
    await waitFor(() => expect(stub.mock.calls.some(([url]) => String(url).includes("q=gitlab"))).toBe(true));
  });

  test("an empty workspace says so", async () => {
    renderPage({ sources: () => Response.json(pageOf([])) });
    expect(await screen.findByText("No entity is linked to a source address yet")).toBeInTheDocument();
  });

  test("a failed load is reported inline", async () => {
    renderPage({ sources: () => Response.json({ type: "about:blank", title: "Boom", status: 500, detail: "x" }, { status: 500 }) });
    expect(await screen.findByText("Could not load the source locations")).toBeInTheDocument();
  });
});
