import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import EntitySources from "./EntitySources";
import { blueprintResponse, entityResponse, entitySourceRemoteStateResponse, entitySourceResponse, pageOf } from "../test/fixtures";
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

type Routes_ = {
  sources?: (url: string) => Response;
  members?: (url: string) => Response;
  remote?: (url: string) => Response;
};

function renderPage({ sources, members, remote }: Routes_ = {}) {
  const stub = mockFetch([
    { match: /\/remote-state/, respond: remote ?? (() => Response.json(entitySourceRemoteStateResponse())) },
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
    expect(await within(file).findByText("Up to date")).toBeInTheDocument();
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

  test("the row menu offers Sync from source for an https address and opens the dialogs; Delete asks and starts on Unlink only", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
    await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
    await user.click(await screen.findByRole("menuitem", { name: "Sync from source" }));
    expect(await screen.findByRole("dialog", { name: "Sync from source" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Close" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    const dialog = await screen.findByRole("dialog", { name: "Remove this source location?" });
    expect(within(dialog).getByRole("radio", { name: /Unlink only/ })).toBeChecked();
  });

  test("an address that is not https cannot be synced", async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "javascript:alert(1)" });
    await user.click(screen.getByRole("button", { name: "Operations for javascript:alert(1)" }));
    expect(await screen.findByRole("menuitem", { name: "Sync from source" })).toBeDisabled();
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

  describe("remote state (2.64.0)", () => {
    const remoteCalls = (stub: ReturnType<typeof renderPage>) =>
      stub.mock.calls.map(([url]) => String(url)).filter((url) => url.includes("/remote-state"));

    test("only a repository FILE asks for its remote state, by key, once, never with the address", async () => {
      const stub = renderPage();
      await screen.findByRole("link", { name: "https://github.com/acme/catalog" });
      await screen.findByText("Up to date");
      expect(remoteCalls(stub)).toEqual([`/api/v1/entity-sources/${GITHUB_KEY}/remote-state`]);
      expect(stub.mock.calls.every(([url]) => !String(url).includes("acme"))).toBe(true);
    });

    test("shows when the file was last modified in the repository, with the short commit id", async () => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ committedAt: Date.now() - 3 * 86_400_000 })) });
      const file = (await screen.findByRole("link", { name: "https://github.com/acme/catalog/blob/main/services.json" })).closest("tr")!;
      expect(await within(file).findByText("3 days ago")).toBeInTheDocument();
      expect(within(file).getByText("0123456")).toBeInTheDocument();
      // The other two rows are not repository files: no date, an em dash.
      const repo = screen.getByRole("link", { name: "https://github.com/acme/catalog" }).closest("tr")!;
      expect(within(repo).getByText("—")).toBeInTheDocument();
    });

    test("a file changed after the import is an orange, worded Changed in repository", async () => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ change: "CHANGED" })) });
      expect(await screen.findByText("Changed in repository")).toBeInTheDocument();
    });

    test("a verdict by commit date says so, in both directions", async () => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ change: "UNCHANGED", changeBasis: "DATE" })) });
      expect(await screen.findByText("Up to date (by commit date)")).toBeInTheDocument();
    });

    test("a never-synced entity makes the verdict Cannot tell, with the reason", async () => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ change: "UNKNOWN", changeBasis: null })) });
      expect(await screen.findByText("Cannot tell if it changed")).toBeInTheDocument();
      expect(screen.getByText("Some entities were never synced from this file.")).toBeInTheDocument();
    });

    test.each([
      ["NOT_FOUND", { status: "NOT_FOUND", committedAt: null, revision: null }, /Not found, or no access/],
      ["FORBIDDEN", { status: "FORBIDDEN", committedAt: null, revision: null }, /Not found, or no access/],
      ["PINNED", { status: "PINNED", committedAt: null, revision: null }, /Pinned to a commit/],
      ["RATE_LIMITED", { status: "RATE_LIMITED", committedAt: null, revision: null, retryAt: Date.now() + 600_000 }, /^Next check /],
      ["UNAVAILABLE", { status: "UNAVAILABLE", committedAt: null, revision: null }, /Could not check the repository/],
    ] as const)("%s reads in words", async (_status, state, text) => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ ...state })) });
      expect(await screen.findByText(text)).toBeInTheDocument();
    });

    test("a failed check keeps the last good commit, dimmed, with when it was read", async () => {
      renderPage({
        remote: () => Response.json(entitySourceRemoteStateResponse({ status: "UNAVAILABLE", committedAt: Date.now() - 2 * 86_400_000 })),
      });
      expect(await screen.findByText("2 days ago")).toBeInTheDocument();
      expect(screen.getByText(/^Read /)).toBeInTheDocument();
      expect(screen.getByText("Could not check the repository")).toBeInTheDocument();
    });

    test.each([
      ["RATE_LIMITED", "Rate limit reached"],
      ["UNAVAILABLE", "Could not check the repository"],
      ["NOT_FOUND", "Not found, or no access"],
    ] as const)("a change already known stays visible when a later check answers %s", async (status, words) => {
      renderPage({ remote: () => Response.json(entitySourceRemoteStateResponse({ status, change: "CHANGED" })) });
      expect(await screen.findByText("Changed in repository")).toBeInTheDocument();
      expect(screen.getByText(words)).toBeInTheDocument();
    });

    test("a transport failure of the check is a worded gray state, not a broken page", async () => {
      renderPage({ remote: () => Response.json({ type: "about:blank", title: "Boom", status: 500, detail: "x" }, { status: 500 }) });
      expect(await screen.findByText("Could not check the repository")).toBeInTheDocument();
      expect(screen.getByRole("link", { name: "https://github.com/acme/catalog" })).toBeInTheDocument();
    });

    test("Check now is offered for a file only, and asks again with refresh=true, replacing the answer", async () => {
      const user = userEvent.setup();
      let answers = 0;
      const stub = renderPage({
        remote: (url) => {
          answers += 1;
          return Response.json(entitySourceRemoteStateResponse(url.includes("refresh=true") ? { change: "CHANGED" } : {}));
        },
      });
      await screen.findByText("Up to date");
      await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog" }));
      expect(screen.queryByRole("menuitem", { name: "Check now" })).toBeNull();
      await user.keyboard("{Escape}");
      await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog/blob/main/services.json" }));
      await user.click(await screen.findByRole("menuitem", { name: "Check now" }));
      expect(await screen.findByText("Changed in repository")).toBeInTheDocument();
      expect(remoteCalls(stub).at(-1)).toBe(`/api/v1/entity-sources/${GITHUB_KEY}/remote-state?refresh=true`);
      expect(answers).toBe(2);
    });

    test("checks the administrator turned off are said in words, offer no Check now and are not asked again", async () => {
      const user = userEvent.setup();
      const stub = renderPage({
        remote: () =>
          Response.json(entitySourceRemoteStateResponse({ status: "DISABLED", committedAt: null, revision: null, change: "UNKNOWN", changeBasis: null })),
      });
      expect(await screen.findByText("Checks are turned off")).toBeInTheDocument();
      expect(screen.getByText("The administrator turned off the checks against GitHub and GitLab.")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog/blob/main/services.json" }));
      await screen.findByRole("menuitem", { name: "Sync from source" });
      expect(screen.queryByRole("menuitem", { name: "Check now" })).toBeNull();
      expect(remoteCalls(stub)).toEqual([`/api/v1/entity-sources/${GITHUB_KEY}/remote-state`]);
    });

    test("a failed Check now says so inline and keeps the earlier answer", async () => {
      const user = userEvent.setup();
      renderPage({
        remote: (url) =>
          url.includes("refresh=true")
            ? Response.json({ type: "about:blank", title: "Boom", status: 500, detail: "x" }, { status: 500 })
            : Response.json(entitySourceRemoteStateResponse()),
      });
      await screen.findByText("Up to date");
      await user.click(screen.getByRole("button", { name: "Operations for https://github.com/acme/catalog/blob/main/services.json" }));
      await user.click(await screen.findByRole("menuitem", { name: "Check now" }));
      expect(await screen.findByText("The check failed. Try again.")).toBeInTheDocument();
      expect(screen.getByText("Up to date")).toBeInTheDocument();
    });
  });
});
