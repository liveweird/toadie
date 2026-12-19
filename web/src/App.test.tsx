import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { MantineProvider } from "@mantine/core";
import { MemoryRouter } from "react-router-dom";
import { render, screen, waitFor, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import App from "./App";
import { APP_VERSION } from "./changelog/version";
import {
  blueprintResponse,
  conformanceRule,
  conformanceSummary,
  entityResponse,
  entityVersion,
  entityVersionSummary,
  pageOf,
} from "./test/fixtures";
import { mockFetch, type MockRoute } from "./test/http";
import { currentFixture, historyFixture } from "./test/telemetryFixtures";
import { entityViewPath } from "./utils/entityLinks";

// The telemetry panel's lazy chart chunk draws with recharts, which has no layout under happy-dom.
vi.mock("@mantine/charts", () => ({ LineChart: () => <div data-testid="line-chart" /> }));

const TOKEN_KEY = "toadie.auth.token";
const WORLD_KEY = "toadie.viewSettings.appShell.world";

function renderApp(route: string) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <MantineProvider env="test" theme={{ respectReducedMotion: true }}>
      <QueryClientProvider client={queryClient}>
        <MemoryRouter initialEntries={[route]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </MantineProvider>,
  );
}

/** Every fetch the two worlds' home/registry pages might issue, all answering an empty
 *  workspace — the tests below only care about shell chrome (sections, the switch, headings). */
function stubWorldFetches(extra: MockRoute[] = []) {
  return mockFetch([
    ...extra,
    { match: "/api/v1/dictionaries/namespaces", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/dictionaries/hierarchies", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/files/graph", respond: { status: 200, body: { nodes: [], edges: [] } } },
    { match: "/api/v1/blueprints", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/entities/graph", respond: { status: 200, body: { nodes: [], edges: [] } } },
  ]);
}

describe("App shell", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  describe("when authenticated", () => {
    beforeEach(() => {
      localStorage.setItem(TOKEN_KEY, "fake-token");
      vi.stubGlobal("fetch", stubWorldFetches());
    });

    test("renders the brand and the hierarchy page at /hierarchy", async () => {
      renderApp("/hierarchy");
      expect(await screen.findByRole("heading", { level: 2, name: "Hierarchy" })).toBeInTheDocument();
      expect(screen.getByText("Toadie")).toBeInTheDocument();
    });

    test("the navbar shows the version stamp", async () => {
      renderApp("/hierarchy");
      expect(await screen.findByText(new RegExp(`v${APP_VERSION.replace(/\./g, "\\.")}`))).toBeInTheDocument();
    });

    test("the sidebar renders its Backstage sections with every leaf link addressable", async () => {
      renderApp("/hierarchy");
      // Sections are labelled groups, never toggles — every leaf is in the DOM immediately.
      const registries = await screen.findByRole("group", { name: "Dictionaries" });
      for (const [name, href] of [
        ["Namespaces", "/namespaces"],
        ["Types", "/types"],
        ["Lifecycles", "/lifecycles"],
        ["Labels", "/labels"],
        ["Tags", "/tags"],
        ["Annotations", "/annotations"],
      ] as const) {
        expect(within(registries).getByRole("link", { name })).toHaveAttribute("href", href);
      }
      expect(screen.queryByRole("button", { name: "Dictionaries" })).not.toBeInTheDocument();
      expect(screen.getByRole("link", { name: "Graph" })).toHaveAttribute("href", "/graph");
      // Account items live in the header menu, not the sidebar.
      expect(screen.queryByRole("link", { name: "Change password" })).not.toBeInTheDocument();
      // A non-admin session sees no Administration section at all.
      expect(screen.queryByRole("group", { name: "Administration" })).not.toBeInTheDocument();
    });

    test("an admin session sees the Administration section", async () => {
      localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
      renderApp("/hierarchy");
      const admin = await screen.findByRole("group", { name: "Administration" });
      expect(within(admin).getByRole("link", { name: "Users" })).toHaveAttribute("href", "/users");
      expect(within(admin).getByRole("link", { name: "Feature flags" })).toHaveAttribute("href", "/feature-flags");
      expect(within(admin).getByRole("link", { name: "Integration clients" })).toHaveAttribute(
        "href",
        "/integration-clients",
      );
    });

    describe("the telemetry panel", () => {
      const PANEL_KEY = "toadie.viewSettings.telemetry.panelOpen";

      function stubTelemetry(current: unknown = currentFixture()) {
        const fetchMock = stubWorldFetches([
          { match: "/api/v1/telemetry/current", respond: { status: 200, body: current } },
          { match: "/api/v1/telemetry/history", respond: { status: 200, body: historyFixture("memory", "24h", []) } },
        ]);
        vi.stubGlobal("fetch", fetchMock);
        return fetchMock;
      }

      test("an admin opens it from the account menu (it lands in an aside), and closes it with its own button, which hands focus to the page", async () => {
        localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
        stubTelemetry();
        const user = userEvent.setup();
        renderApp("/hierarchy");
        await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
        const item = await screen.findByRole("menuitem", { name: "Telemetry panel" });
        expect(item).not.toHaveAttribute("aria-current");
        await user.click(item);
        const aside = await screen.findByRole("complementary", { name: "Telemetry" });
        expect(await within(aside).findByRole("button", { name: "Memory" })).toHaveAttribute("aria-expanded", "true");
        expect(localStorage.getItem(PANEL_KEY)).toBe("true");
        await user.click(within(aside).getByRole("button", { name: "Close" }));
        await waitFor(() => expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument());
        expect(localStorage.getItem(PANEL_KEY)).toBe("false");
        expect(document.getElementById("main-content")).toHaveFocus();
      });

      test("a stored open flag never shows it to a regular user, and nothing is requested", async () => {
        localStorage.setItem(PANEL_KEY, "true");
        const fetchMock = stubTelemetry();
        renderApp("/hierarchy");
        await screen.findByRole("heading", { level: 2, name: "Hierarchy" });
        expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument();
        expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/telemetry/"))).toBe(false);
        // A regular user's account menu has no item for it either.
        await userEvent.setup().click(screen.getByRole("button", { name: /Account menu$/ }));
        await screen.findByRole("menuitem", { name: /Changelog/ });
        expect(screen.queryByRole("menuitem", { name: "Telemetry panel" })).not.toBeInTheDocument();
      });

      test("an admin with the flag stored finds it open after a reload, in the Port world too", async () => {
        localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
        localStorage.setItem(PANEL_KEY, "true");
        stubTelemetry();
        renderApp("/blueprints");
        expect(await screen.findByRole("radio", { name: "Port" })).toBeChecked();
        expect(await screen.findByRole("complementary", { name: "Telemetry" })).toBeInTheDocument();
      });

      test("a render crash inside the panel keeps the page and offers Close panel, which clears the stored flag", async () => {
        localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
        localStorage.setItem(PANEL_KEY, "true");
        // A malformed answer (no processes) crashes the panel's render.
        stubTelemetry({ generatedAt: 1 });
        const consoleError = vi.spyOn(console, "error").mockImplementation(() => {});
        const user = userEvent.setup();
        try {
          renderApp("/hierarchy");
          const aside = await screen.findByRole("complementary", { name: "Telemetry" });
          expect(await within(aside).findByText("The telemetry panel stopped working")).toBeInTheDocument();
          // The shell around it survives.
          expect(screen.getByRole("heading", { level: 2, name: "Hierarchy" })).toBeInTheDocument();
          await user.click(within(aside).getByRole("button", { name: "Close panel" }));
          await waitFor(() => expect(screen.queryByRole("complementary", { name: "Telemetry" })).not.toBeInTheDocument());
          expect(localStorage.getItem(PANEL_KEY)).toBe("false");
        } finally {
          consoleError.mockRestore();
        }
      });
    });

    test("the account menu holds the Changelog link; the stamp links there and the trigger carries the dot", async () => {
      const user = userEvent.setup();
      renderApp("/hierarchy");
      expect(await screen.findByTitle("Build version")).toHaveAttribute("href", "/changelog");
      // The what's-new dot rides the account-menu trigger while the version is unseen.
      expect(screen.getByTitle("What's new")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /Account menu$/ }));
      expect(await screen.findByRole("menuitem", { name: /Changelog/ })).toHaveAttribute("href", "/changelog");
    });

    test("opening the changelog clears the what's-new dot immediately", async () => {
      const user = userEvent.setup();
      renderApp("/hierarchy");
      await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
      await user.click(await screen.findByRole("menuitem", { name: /Changelog/ }));
      // Explicit timeout — the Changelog chunk is lazy.
      expect(
        await screen.findByRole("heading", { level: 2, name: "Changelog" }, { timeout: 5000 }),
      ).toBeInTheDocument();
      await waitFor(() => expect(screen.queryByTitle("What's new")).not.toBeInTheDocument());
      expect(JSON.parse(localStorage.getItem("toadie.changelog")!)).toEqual({
        seenVersion: APP_VERSION,
      });
    });

    test("shows no dot when the current version was already seen", async () => {
      localStorage.setItem("toadie.changelog", JSON.stringify({ seenVersion: APP_VERSION }));
      renderApp("/hierarchy");
      await screen.findByRole("heading", { level: 2, name: "Hierarchy" });
      expect(screen.queryByTitle("What's new")).not.toBeInTheDocument();
    });

    test("an unmatched URL renders the not-found page inside the shell", async () => {
      renderApp("/definitely/not-a-page");
      expect(
        await screen.findByRole("heading", { level: 2, name: "Page not found" }),
      ).toBeInTheDocument();
      // The Shell mounted around it — an unmatched URL must never render a blank document.
      expect(screen.getByText("Toadie")).toBeInTheDocument();
      // The catch-all's "back home" link always points at "/" — the world-aware redirect.
      expect(screen.getByRole("link", { name: "Back to home" })).toHaveAttribute("href", "/");
    });

    test("logout clears the session and lands on the login page", async () => {
      const user = userEvent.setup();
      renderApp("/hierarchy");
      await user.click(await screen.findByRole("button", { name: /Account menu$/ }));
      await user.click(await screen.findByRole("menuitem", { name: "Sign out" }));
      await waitFor(() => expect(localStorage.getItem(TOKEN_KEY)).toBeNull());
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
      // The signed-out banner rides the flagSignedOut() handoff.
      expect(screen.getByText("You've been signed out.")).toBeInTheDocument();
    });

    describe("the world switch", () => {
      test("/ with empty storage lands on the Port home", async () => {
        renderApp("/");
        expect(
          await screen.findByRole("heading", { level: 2, name: "Entity hierarchy" }),
        ).toBeInTheDocument();
      });

      test("/ with a stored Backstage world lands on the Backstage home, radio checked", async () => {
        localStorage.setItem(WORLD_KEY, JSON.stringify("backstage"));
        renderApp("/");
        expect(await screen.findByRole("heading", { level: 2, name: "Hierarchy" })).toBeInTheDocument();
        expect(screen.getByRole("radio", { name: "Backstage" })).toBeChecked();
      });

      test("a deep link into Port overrides a stored Backstage world and rewrites storage", async () => {
        localStorage.setItem(WORLD_KEY, JSON.stringify("backstage"));
        renderApp("/blueprints");
        expect(await screen.findByRole("radio", { name: "Port" })).toBeChecked();
        expect(screen.getByRole("group", { name: "Ontology" })).toBeInTheDocument();
        expect(screen.queryByRole("group", { name: "Catalog" })).not.toBeInTheDocument();
        expect(localStorage.getItem(WORLD_KEY)).toBe(JSON.stringify("port"));
      });

      test("clicking Port from the Backstage home navigates to the Port home", async () => {
        const user = userEvent.setup();
        renderApp("/hierarchy");
        await screen.findByRole("heading", { level: 2, name: "Hierarchy" });
        await user.click(screen.getByRole("radio", { name: "Port" }));
        expect(
          await screen.findByRole("heading", { level: 2, name: "Entity hierarchy" }),
        ).toBeInTheDocument();
      });

      test("a global page keeps the stored world untouched", async () => {
        localStorage.setItem(WORLD_KEY, JSON.stringify("backstage"));
        renderApp("/changelog");
        expect(await screen.findByRole("radio", { name: "Backstage" })).toBeChecked();
        expect(localStorage.getItem(WORLD_KEY)).toBe(JSON.stringify("backstage"));
      });

      test("the brand link opens the current world's home", async () => {
        renderApp("/hierarchy");
        await screen.findByRole("heading", { level: 2, name: "Hierarchy" });
        expect(screen.getByRole("link", { name: "Toadie" })).toHaveAttribute("href", "/hierarchy");
      });
    });
  });

  describe("ADR conformance", () => {
    beforeEach(() => {
      localStorage.setItem(TOKEN_KEY, "fake-token");
    });

    function stubConformance(enabled: boolean) {
      vi.stubGlobal(
        "fetch",
        stubWorldFetches([
          { match: "/api/v1/conformance/status", respond: { status: 200, body: { enabled } } },
          { match: "/api/v1/conformance/rules", respond: { status: 200, body: { items: [], page: 1, pageSize: 20, total: 0 } } },
        ]),
      );
    }

    test("an enabled deployment lists Conformance in the Port Ontology section and opens the page", async () => {
      stubConformance(true);
      const user = userEvent.setup();
      renderApp("/entity-hierarchy");
      const ontology = await screen.findByRole("group", { name: "Ontology" });
      const link = await within(ontology).findByRole("link", { name: "Conformance" });
      expect(link).toHaveAttribute("href", "/ontology/conformance");

      await user.click(link);
      expect(await screen.findByRole("heading", { level: 2, name: "ADR conformance" })).toBeInTheDocument();
      expect(await screen.findByText("No rules yet — Hammurabi has not pushed any ADR.")).toBeInTheDocument();
    });

    test("a disabled deployment hides the link, and a deep link lands on a not-enabled note", async () => {
      stubConformance(false);
      renderApp("/ontology/conformance");
      expect(await screen.findByText("ADR conformance is not enabled on this deployment.")).toBeInTheDocument();
      const ontology = screen.getByRole("group", { name: "Ontology" });
      expect(within(ontology).queryByRole("link", { name: "Conformance" })).not.toBeInTheDocument();
      expect(screen.queryByText("No rules yet — Hammurabi has not pushed any ADR.")).not.toBeInTheDocument();
    });

    // Hammurabi links to these two addresses (contract 6.12, H-CR-2): they are a contract. The URLs below are
    // deliberately LITERAL strings, never the link builders, so renaming a route and its builder together still fails here.
    test("the entity editor deep link /entities/311/edit renders the editor, not the not-found page", async () => {
      const fetchStub = stubWorldFetches([
        { match: "/api/v1/conformance/status", respond: { status: 200, body: { enabled: true } } },
        { match: "/api/v1/entities/311", respond: { status: 200, body: entityResponse({ id: 311, identifier: "payments-api" }) } },
        { match: "/api/v1/entities/311/conformance", respond: { status: 200, body: pageOf([]) } },
        { match: "/api/v1/entities/311/events", respond: { status: 200, body: pageOf([]) } },
        { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([blueprintResponse()]) } },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      renderApp("/entities/311/edit");

      expect(await screen.findByRole("heading", { level: 2, name: "Edit entity" })).toBeInTheDocument();
      await waitFor(() => expect(fetchStub).toHaveBeenCalledWith("/api/v1/entities/311", expect.anything()));
      expect(screen.queryByRole("heading", { name: "Page not found" })).not.toBeInTheDocument();
    });

    // The entity page's two public addresses (2.44.0, same contract rule): LITERAL urls, never the builder.
    /** The fetch stub for an entity page: the identity lookup answers one entity titled [title]; every other route is an empty answer. */
    function stubEntityPage(title: string) {
      const fetchStub = stubWorldFetches([
        { match: "/api/v1/conformance/status", respond: { status: 200, body: { enabled: false } } },
        { match: "/api/v1/entities", respond: { status: 200, body: pageOf([entityResponse({ id: 77, title })]) } },
        { match: "/api/v1/entities/77/events", respond: { status: 200, body: pageOf([]) } },
        { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([blueprintResponse()]) } },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      return fetchStub;
    }

    /** The `identifier` lookups the page issued, as [blueprint, identifier] pairs read back out of the request URL. */
    function lookups(fetchStub: ReturnType<typeof stubEntityPage>): [string | null, string | null][] {
      return fetchStub.mock.calls
        .filter(([url]) => url.split("?")[0] === "/api/v1/entities" && url.includes("identifier="))
        .map(([url]) => {
          const params = new URL(url, "http://localhost").searchParams;
          return [params.get("blueprint"), params.get("identifier")];
        });
    }

    test("the entity page deep link /entities/service/payments-api renders the page, not the not-found page", async () => {
      const fetchStub = stubEntityPage("Payments API");
      renderApp("/entities/service/payments-api");

      expect(await screen.findByRole("heading", { level: 2, name: "Payments API" })).toBeInTheDocument();
      expect(lookups(fetchStub)).toEqual([["service", "payments-api"]]);
      expect(screen.queryByRole("heading", { name: "Page not found" })).not.toBeInTheDocument();
    });

    test("the entity page deep link /entities/view?blueprint=repository&identifier=org%2Frepo renders the page", async () => {
      const fetchStub = stubEntityPage("Org repo");
      renderApp("/entities/view?blueprint=repository&identifier=org%2Frepo");

      expect(await screen.findByRole("heading", { level: 2, name: "Org repo" })).toBeInTheDocument();
      expect(lookups(fetchStub)).toEqual([["repository", "org/repo"]]);
      expect(screen.queryByRole("heading", { name: "Page not found" })).not.toBeInTheDocument();
    });

    test("the versions deep link /entities/versions?blueprint=…&identifier=… renders the versions page, not the entity page or the not-found page", async () => {
      const fetchStub = stubWorldFetches([
        { match: "/api/v1/entities/77/versions", respond: { status: 200, body: pageOf([entityVersionSummary({ version: 1 })], { pageSize: 100 }) } },
        { match: /\/api\/v1\/entities\/77\/versions\/1$/, respond: { status: 200, body: entityVersion({ version: 1 }) } },
        { match: "/api/v1/entities", respond: { status: 200, body: pageOf([entityResponse({ id: 77, title: "Payments API" })]) } },
        { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([blueprintResponse()]) } },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      renderApp("/entities/versions?blueprint=service&identifier=payments-api");

      expect(await screen.findByRole("heading", { level: 2, name: "Versions" })).toBeInTheDocument();
      expect(await screen.findByRole("table", { name: "Stored versions of this entity" })).toBeInTheDocument();
      expect(screen.queryByRole("heading", { name: "Page not found" })).not.toBeInTheDocument();
      // The page sits under the Entities leaf of the Port world.
      expect(screen.getByRole("link", { name: "Entities" })).toBeInTheDocument();
    });

    // Every identity the builder can address must come back out of the router unchanged (the identity IS the address).
    test.each([
      ["service", "payments-api"],
      ["service", "edit"],
      ["service", "EDIT"],
      ["repository", "org/repo"],
      ["service", "back\\slash"],
      ["service", "it's+1=2:3@x"],
      ["service", "zażółć"],
      ["service", "v1."],
      [".", "dot"],
      ["..", "dotdot"],
      ["new", "x"],
      ["view", "x"],
      ["bulk-change", "x"],
      ["a/b", "x"],
      ["5", "7"],
    ])("the address built for %s / %s resolves exactly that identity", async (blueprint, identifier) => {
      const fetchStub = stubEntityPage("Round trip");
      renderApp(entityViewPath(blueprint, identifier));

      expect(await screen.findByRole("heading", { level: 2, name: "Round trip" })).toBeInTheDocument();
      expect(lookups(fetchStub)).toEqual([[blueprint, identifier]]);
    });

    test("the rule deep link /ontology/conformance/ADR-0042 renders the rule page, not the not-found page", async () => {
      const fetchStub = stubWorldFetches([
        { match: "/api/v1/conformance/status", respond: { status: 200, body: { enabled: true } } },
        { match: "/api/v1/conformance/rules/ADR-0042", respond: { status: 200, body: conformanceRule({ key: "ADR-0042" }) } },
        { match: "/api/v1/conformance/rules/ADR-0042/summary", respond: { status: 200, body: conformanceSummary() } },
        { match: "/api/v1/conformance/rules/ADR-0042/records", respond: { status: 200, body: pageOf([]) } },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      renderApp("/ontology/conformance/ADR-0042");

      expect(await screen.findByRole("heading", { level: 2, name: "ADR-0042" })).toBeInTheDocument();
      await waitFor(() => expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules/ADR-0042", expect.anything()));
      expect(screen.queryByRole("heading", { name: "Page not found" })).not.toBeInTheDocument();
    });

    test("the Backstage world never lists it", async () => {
      stubConformance(true);
      localStorage.setItem(WORLD_KEY, JSON.stringify("backstage"));
      renderApp("/hierarchy");
      await screen.findByRole("heading", { level: 2, name: "Hierarchy" });
      expect(screen.queryByRole("link", { name: "Conformance" })).not.toBeInTheDocument();
    });
  });

  describe("when not authenticated", () => {
    test("a protected route redirects to the login page", async () => {
      vi.stubGlobal("fetch", vi.fn());
      renderApp("/");
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
    });

    test("the login page renders directly at /login", async () => {
      vi.stubGlobal("fetch", vi.fn());
      renderApp("/login");
      expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
      expect(screen.getByText("Toadie")).toBeInTheDocument();
    });
  });
});
