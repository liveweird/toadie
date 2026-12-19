import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import Entities from "./Entities";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

type FetchMock = ReturnType<typeof vi.fn>;

const BLUEPRINTS = [
  {
    id: 1,
    identifier: "service",
    title: "Service",
    schema: {
      properties: {
        language: { type: "string", title: "Language" },
        active: { type: "boolean", title: "Active" },
      },
      required: [],
    },
    relations: {},
    mirrorProperties: { siblingTitle: { title: "Sibling title", path: "language.$title" } },
    calculationProperties: {},
    aggregationProperties: {},
  },
];

const ENTITY = {
  id: 5,
  blueprint: "service",
  blueprintId: 1,
  identifier: "checkout",
  title: "Checkout",
  team: ["platform"],
  properties: { language: "kotlin", active: true, siblingTitle: "Billing" },
  relations: {},
  findings: [{ code: "REQUIRED_MISSING", field: "properties.tier", message: "Required" }],
  createdBy: 1,
  creatorName: "Alice",
  creatorDeleted: false,
  createdAt: 0,
  updatedAt: 0,
  lastSyncedAt: 0,
};

const ENTITY_NO_PREVIEW_VALUES = {
  ...ENTITY,
  id: 6,
  identifier: "billing",
  title: "Billing",
  team: undefined,
  properties: {},
  findings: [],
};

// v1.27.0 — computed (mirror/calculation/aggregation) preview columns: two schema scalar
// columns plus one computed one, so the combined list (5) exceeds MAX_COLUMN_PROPERTIES (3,
// since 2.9.0's Last-sync column) and the cap must drop the LAST two (calculation, aggregation),
// preserving schema-then-computed order.
const BLUEPRINT_COMPUTED = {
  id: 2,
  identifier: "workload",
  title: "Workload",
  schema: {
    properties: {
      env: { type: "string", title: "Env" },
      replicas: { type: "number", title: "Replicas" },
    },
    required: [],
  },
  relations: {},
  mirrorProperties: {
    langs: { title: "Langs", path: "service.languages" },
  },
  calculationProperties: {
    risk: { title: "Risk", type: "string", calculation: ".properties.tier", colorized: true, colors: { high: "red" } },
  },
  aggregationProperties: {
    dependents: {
      title: "Dependents",
      target: "workload",
      calculationSpec: { calculationBy: "entities", func: "count" },
    },
  },
};

const ENTITY_COMPUTED = {
  id: 7,
  blueprint: "workload",
  blueprintId: 2,
  identifier: "checkout-staging",
  title: "Checkout staging",
  team: undefined,
  properties: { env: "staging", replicas: 2, langs: ["java", "kotlin"], risk: "high", dependents: 5 },
  relations: {},
  findings: [],
  createdBy: 1,
  creatorName: "Alice",
  creatorDeleted: false,
  createdAt: 0,
  updatedAt: 0,
  lastSyncedAt: 0,
};

// Sourced + synced entity (2.9.0) — a distinct row for the Last-sync column/kebab cases.
const ENTITY_SYNCED = {
  ...ENTITY,
  id: 8,
  identifier: "billing-synced",
  title: "Billing synced",
  sourceUrl: "https://raw.githubusercontent.com/acme/service/main/billing.json",
  updatedAt: 0,
  lastSyncedAt: 1_700_000_000_000,
};

// D2 — `?q=` is a URL-carried filter now, debounced-written; this sibling exposes the
// current search string so a test can observe the write without a route/path probe.
function EntitiesWithSearchProbe() {
  const location = useLocation();
  return (
    <>
      <Entities />
      <div data-testid="search">{location.search}</div>
    </>
  );
}

function mockRoutes(mockFetch: FetchMock) {
  mockFetch.mockImplementation((url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    if (method === "GET" && url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
    if (method === "GET" && url.startsWith("/api/v1/entities?")) {
      return Promise.resolve(jsonResponse(200, { items: [ENTITY], page: 1, pageSize: 20, total: 1 }));
    }
    if (method === "DELETE" && url === "/api/v1/entities/5") return Promise.resolve(new Response(null, { status: 204 }));
    return Promise.resolve(jsonResponse(404, {}));
  });
}

describe("Entities page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("with no blueprint chosen it shows the pick-a-blueprint empty state and disables New entity, without listing entities", async () => {
    mockRoutes(mockFetch);
    renderWithProviders(<Entities />, { route: "/entities" });

    expect(await screen.findByText("Pick a blueprint above to see its entities")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "New entity" })).toHaveAttribute("data-disabled", "true");
    // The Team filter's own options pool (`_team`) loads independently of the picked
    // blueprint — only the primary, blueprint-scoped list must stay unfetched.
    expect(
      mockFetch.mock.calls.some(
        ([url]) => (url as string).startsWith("/api/v1/entities?") && !(url as string).includes("blueprint=_team"),
      ),
    ).toBe(false);
  });

  test("the Import link points to the ontology import page", async () => {
    mockRoutes(mockFetch);
    renderWithProviders(<Entities />, { route: "/entities" });
    expect(await screen.findByRole("link", { name: "Import" })).toHaveAttribute("href", "/ontology/import");
  });

  test("the Bulk change link carries the picked blueprint and team, and is plain without a blueprint", async () => {
    mockRoutes(mockFetch);
    const { unmount } = renderWithProviders(<Entities />, { route: "/entities" });
    expect(await screen.findByRole("link", { name: "Bulk change" })).toHaveAttribute("href", "/entities/bulk-change");
    unmount();

    renderWithProviders(<Entities />, { route: "/entities?blueprint=service&team=platform" });
    expect(await screen.findByRole("link", { name: "Bulk change" })).toHaveAttribute(
      "href",
      "/entities/bulk-change?blueprint=service&team=platform",
    );
  });

  test("the row menu's Export JSON downloads that one entity as a Port-shaped document", async () => {
    const createObjectURL = vi.fn().mockReturnValue("blob:fake");
    const revokeObjectURL = vi.fn();
    vi.stubGlobal("URL", Object.assign(URL, { createObjectURL, revokeObjectURL }));
    let downloadedName: string | undefined;
    const click = vi
      .spyOn(HTMLAnchorElement.prototype, "click")
      .mockImplementation(function (this: HTMLAnchorElement) {
        downloadedName = this.download;
      });
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Export checkout as JSON" }));

    await waitFor(() => expect(createObjectURL).toHaveBeenCalledOnce());
    const blob = createObjectURL.mock.calls[0][0] as Blob;
    const parsed = JSON.parse(await blob.text()) as Record<string, unknown>;
    expect(parsed.identifier).toBe("checkout");
    expect(parsed.blueprint).toBe("service");
    for (const key of ["entities", "id", "findings", "blueprintId", "createdBy"]) {
      expect(parsed).not.toHaveProperty(key);
    }
    expect(parsed.properties).not.toHaveProperty("siblingTitle");
    expect(downloadedName).toBe("toadie-entity-service-checkout.json");
    click.mockRestore();
  });

  test("the row menu's Export JSON is disabled while the blueprint registry is still loading", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return new Promise<Response>(() => {});
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [ENTITY], page: 1, pageSize: 20, total: 1 }));
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    expect(await screen.findByRole("menuitem", { name: "Export checkout as JSON" })).toHaveAttribute("data-disabled", "true");
  });

  test("picking a blueprint via the URL lists its entities with identifier link and findings badge", async () => {
    mockRoutes(mockFetch);
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    const identifierLink = await screen.findByRole("link", { name: "checkout" });
    // The identifier opens the read-only entity page by identity (2.44.0); the editor stays in the row menu.
    expect(identifierLink).toHaveAttribute("href", "/entities/service/checkout");
    expect(screen.getByRole("table", { name: "Entities" })).toBeInTheDocument();
    const findingsBadge = screen.getByText("1 finding");
    expect(findingsBadge).toBeInTheDocument();
    // The findings badge rides the same identity cell as the identifier link (2.8.1 —
    // the Files name-cell idiom: identifier, dimmed title, and the findings badge together).
    expect(findingsBadge.closest("td")).toBe(identifierLink.closest("td"));
    // The Team column renders the entity's own team as a badge.
    expect(screen.getByText("platform")).toBeInTheDocument();
    // The boolean preview column renders a badge for its true value.
    expect(screen.getByText("True")).toBeInTheDocument();
    // A picked blueprint renders "New entity" as a real link (Mantine only forces a plain
    // <button> when `disabled` is set).
    expect(screen.getByRole("link", { name: "New entity" })).toHaveAttribute(
      "href",
      "/entities/new?blueprint=service",
    );
  });

  test("the identifier header sorts by title too and the Title/Findings columns are gone", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    expect(screen.queryByRole("columnheader", { name: "Title" })).not.toBeInTheDocument();
    expect(screen.queryByRole("columnheader", { name: "Findings" })).not.toBeInTheDocument();

    mockFetch.mockClear();
    await user.click(screen.getByRole("button", { name: "Title" }));

    await waitFor(() =>
      expect(
        mockFetch.mock.calls.some(
          ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities?") && url.includes("sort=title"),
        ),
      ).toBe(true),
    );
  });

  test("a row with no team shows a dash in the Team column", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [ENTITY_NO_PREVIEW_VALUES], page: 1, pageSize: 20, total: 1 }));
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });
    await screen.findByRole("link", { name: "billing" });
    expect(screen.getAllByText("—").length).toBeGreaterThan(0);
  });

  test("picking a team in the filter refetches with team= and the URL carries ?team=", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    const teamSelect = screen.getByLabelText("Team", { selector: "input" });
    await user.click(teamSelect);
    await user.click(await screen.findByRole("option", { name: "checkout — Checkout" }));

    await waitFor(() =>
      expect(
        mockFetch.mock.calls.some(
          ([url]) => typeof url === "string" && url.includes("/api/v1/entities?") && url.includes("team=checkout"),
        ),
      ).toBe(true),
    );
  });

  test("typing in the filter updates ?q= after the debounce", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<EntitiesWithSearchProbe />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    await user.type(screen.getByLabelText("Search", { selector: "input" }), "check");

    await waitFor(() => expect(screen.getByTestId("search")).toHaveTextContent("q=check"));
  });

  test("a mounted ?q=x prefills the input and the query", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service&q=check" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    expect(screen.getByLabelText("Search", { selector: "input" })).toHaveValue("check");
    expect(
      mockFetch.mock.calls.some(
        ([url]) => typeof url === "string" && url.includes("/api/v1/entities?") && url.includes("q=check"),
      ),
    ).toBe(true);
  });

  test("a row missing preview-column values shows a dash, and findings badge stays absent at zero", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [ENTITY_NO_PREVIEW_VALUES], page: 1, pageSize: 20, total: 1 }));
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "billing" });
    expect(screen.getAllByText("—").length).toBeGreaterThan(0);
    expect(screen.queryByText(/finding/)).not.toBeInTheDocument();
  });

  test("no entities for the picked blueprint shows the empty state", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities?")) return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 20, total: 0 }));
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    expect(await screen.findByText("No entities for this blueprint yet")).toBeInTheDocument();
  });

  function PathProbe() {
    const location = useLocation();
    return <div data-testid="probe">{location.pathname}</div>;
  }

  test("clicking Edit navigates to the editor", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(
      <Routes>
        <Route path="/entities" element={<Entities />} />
        <Route path="/entities/:id/edit" element={<PathProbe />} />
      </Routes>,
      { route: "/entities?blueprint=service" },
    );

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    const editItem = await screen.findByRole("menuitem", { name: "Edit checkout" });
    expect(editItem).toHaveAttribute("href", "/entities/5/edit");
    await user.click(editItem);
    expect(await screen.findByTestId("probe")).toHaveTextContent("/entities/5/edit");
  });

  test("the row menu offers Open, Copy link and Versions ahead of Edit", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    const items = await screen.findAllByRole("menuitem");
    expect(items.slice(0, 4).map((item) => item.textContent)).toEqual(["Open", "Copy link", "Versions", "Edit"]);
    expect(items[0]).toHaveAttribute("href", "/entities/service/checkout");
    expect(items[2]).toHaveAttribute("href", "/entities/versions?blueprint=service&identifier=checkout");

    await user.click(items[1]);
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Link copied"));
    expect(await navigator.clipboard.readText()).toBe(`${window.location.origin}/entities/service/checkout`);
  });

  test("a delete conflict renders the fixed 409 message inline", async () => {
    mockFetch.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (method === "GET" && url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (method === "GET" && url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [ENTITY], page: 1, pageSize: 20, total: 1 }));
      }
      if (method === "DELETE" && url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(409, null));
      return Promise.resolve(jsonResponse(404, {}));
    });
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete checkout" }));
    await user.click(screen.getByRole("button", { name: "Delete" }));

    expect(await screen.findByText("This entity is still targeted by another entity's relation.")).toBeInTheDocument();
  });

  test("delete removes the row after confirmation", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete checkout" }));
    await user.click(screen.getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(mockFetch).toHaveBeenCalledWith("/api/v1/entities/5", expect.objectContaining({ method: "DELETE" })));
  });

  test("preview columns are schema-then-computed, capped at 3 (2.9.0, room for Last sync), with array computed cells", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: [BLUEPRINT_COMPUTED] }));
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [ENTITY_COMPUTED], page: 1, pageSize: 20, total: 1 }));
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderWithProviders(<Entities />, { route: "/entities?blueprint=workload" });

    await screen.findByRole("link", { name: "checkout-staging" });

    // Cap + ordering: the two schema columns come first, then computed columns in mirror ->
    // calculation -> aggregation order, cut at MAX_COLUMN_PROPERTIES (3, since 2.9.0) — "Risk"
    // (the calculation) and "Dependents" (the aggregation) never appear.
    const headers = screen.getAllByRole("columnheader").map((h) => h.textContent);
    expect(headers).toEqual(expect.arrayContaining(["Env", "Replicas", "Langs"]));
    expect(headers).not.toEqual(expect.arrayContaining(["Risk"]));
    expect(headers).not.toEqual(expect.arrayContaining(["Dependents"]));

    const row = screen.getByRole("link", { name: "checkout-staging" }).closest("tr")!;
    // The mirror column ("Langs") renders its array value as pills.
    expect(within(row).getByText("java")).toBeInTheDocument();
    expect(within(row).getByText("kotlin")).toBeInTheDocument();
  });

  test("the Filters drawer is closed by default: Blueprint stays visible while Team and Search are hidden", async () => {
    mockRoutes(mockFetch);
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    expect(screen.getByLabelText("Blueprint", { selector: "input" })).toBeInTheDocument();
    expect(screen.queryByLabelText("Team", { selector: "input" })).not.toBeInTheDocument();
    expect(screen.queryByLabelText("Search", { selector: "input" })).not.toBeInTheDocument();
  });

  test("the Filters badge counts active Team/Search filters, and the picked Blueprint never counts", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    // Blueprint is already picked (via the URL) but Team/Search are empty: no count badge yet.
    expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters");

    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    const teamSelect = screen.getByLabelText("Team", { selector: "input" });
    await user.click(teamSelect);
    await user.click(await screen.findByRole("option", { name: "checkout — Checkout" }));
    await user.type(screen.getByLabelText("Search", { selector: "input" }), "check");

    await waitFor(() =>
      expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters2"),
    );
  });

  test("the Last-sync column shows No source, Never synced, and relative time + Local changes", async () => {
    const NEVER_SYNCED = { ...ENTITY, id: 9, identifier: "checkout-linked", sourceUrl: "https://example.com/a.json", lastSyncedAt: 0 };
    const LOCAL_CHANGES = { ...ENTITY_SYNCED, updatedAt: ENTITY_SYNCED.lastSyncedAt + 1000 };
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(
          jsonResponse(200, { items: [ENTITY, NEVER_SYNCED, LOCAL_CHANGES], page: 1, pageSize: 20, total: 3 }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    expect(screen.getByText("No source")).toBeInTheDocument();
    expect(screen.getByText("Never synced")).toBeInTheDocument();
    expect(screen.getByText("Local changes")).toBeInTheDocument();
  });

  test("header sort on Last sync refetches with sort=lastSyncedAt", async () => {
    mockRoutes(mockFetch);
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    mockFetch.mockClear();
    await user.click(screen.getByRole("button", { name: "Last sync" }));

    await waitFor(() =>
      expect(
        mockFetch.mock.calls.some(
          ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities?") && url.includes("sort=lastSyncedAt"),
        ),
      ).toBe(true),
    );
  });

  test("the kebab's Sync from source item is disabled without a source and opens the modal with one", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(
          jsonResponse(200, { items: [ENTITY, ENTITY_SYNCED], page: 1, pageSize: 20, total: 2 }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    const user = userEvent.setup();
    renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    expect(await screen.findByRole("menuitem", { name: "Sync checkout from source" })).toHaveAttribute(
      "data-disabled",
      "true",
    );
    await user.keyboard("{Escape}");

    await user.click(screen.getByRole("button", { name: "Operations for billing-synced" }));
    await user.click(await screen.findByRole("menuitem", { name: "Sync billing-synced from source" }));
    expect(await screen.findByRole("dialog", { name: "Sync from source — billing-synced" })).toBeInTheDocument();
  });

  describe("fill-in tiers (2.18.0)", () => {
    // `service`: blueprint tier 1, three scalar properties with tiers 3 / none / 1, one
    // computed mirror; `plain` has no tiers at all.
    const TIERED = {
      ...BLUEPRINTS[0],
      schema: {
        properties: {
          language: { type: "string", title: "Language" },
          active: { type: "boolean", title: "Active" },
          owner: { type: "string", title: "Owner" },
        },
        required: [],
      },
      tiers: { blueprint: 1, properties: { language: 3, owner: 1 } },
    };
    const PLAIN = { ...BLUEPRINTS[0], id: 3, identifier: "plain", title: "Plain", tiers: undefined };
    const TIER_2 = { ...BLUEPRINTS[0], id: 4, identifier: "workload", title: "Workload", tiers: { blueprint: 2 } };

    function mockTiered() {
      mockFetch.mockImplementation((url: string) => {
        if (url === "/api/v1/blueprints") {
          return Promise.resolve(jsonResponse(200, { items: [TIERED, PLAIN, TIER_2] }));
        }
        if (url.startsWith("/api/v1/entities?")) {
          return Promise.resolve(
            jsonResponse(200, {
              items: [{ ...ENTITY, findings: [], properties: { language: "kotlin", active: true, owner: "ann" } }],
              page: 1,
              pageSize: 20,
              total: 1,
            }),
          );
        }
        return Promise.resolve(jsonResponse(404, {}));
      });
    }

    function headerNames() {
      return screen.getAllByRole("columnheader").map((header) => header.textContent);
    }

    test("preview columns are ordered by property tier (untiered last, schema order within) and carry a dot", async () => {
      mockTiered();
      renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

      await screen.findByRole("link", { name: "checkout" });
      const names = headerNames();
      // owner (tier 1) < language (tier 3) < active (untiered); the mirror is cut by the cap.
      expect(names.indexOf("Owner")).toBeLessThan(names.indexOf("Language"));
      expect(names.indexOf("Language")).toBeLessThan(names.indexOf("Active"));
      expect(names).not.toContain("Sibling title");
      const ownerHeader = screen.getByRole("columnheader", { name: "Owner" });
      expect(ownerHeader.querySelector('[data-tier="1"]')).not.toBeNull();
      expect(screen.getByRole("columnheader", { name: "Language" }).querySelector('[data-tier="3"]')).not.toBeNull();
      expect(screen.getByRole("columnheader", { name: "Active" }).querySelector("[data-tier]")).toBeNull();
    });

    test("a stored Focus narrows the columns to in-focus properties and drops the computed ones", async () => {
      localStorage.setItem("toadie.viewSettings.entities.filter.focusTier", "1");
      mockTiered();
      renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

      await screen.findByRole("link", { name: "checkout" });
      const names = headerNames();
      expect(names).toContain("Owner");
      expect(names).not.toContain("Language");
      expect(names).not.toContain("Active");
      expect(names).not.toContain("Sibling title");
    });

    test("the Blueprint options carry dots and the Focus narrows them, keeping the current selection", async () => {
      localStorage.setItem("toadie.viewSettings.entities.filter.focusTier", "1");
      mockTiered();
      const user = userEvent.setup();
      // `plain` (untiered) and `workload` (tier 2) are out of a Tier 1 focus; picking `plain`
      // through the URL must keep it selectable.
      renderWithProviders(<Entities />, { route: "/entities?blueprint=plain" });

      await screen.findByRole("link", { name: "checkout" });
      await user.click(screen.getByRole("combobox", { name: "Blueprint" }));
      const listbox = await screen.findByRole("listbox");
      const options = within(listbox).getAllByRole("option");
      expect(options.map((option) => option.textContent)).toEqual(["service", "plain"]);
      expect(options[0].querySelector('[data-tier="1"]')).not.toBeNull();
      expect(options[1].querySelector("[data-tier]")).toBeNull();
    });

    test("without a Focus every blueprint is an option", async () => {
      mockTiered();
      const user = userEvent.setup();
      renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

      await screen.findByRole("link", { name: "checkout" });
      await user.click(screen.getByRole("combobox", { name: "Blueprint" }));
      const listbox = await screen.findByRole("listbox");
      expect(within(listbox).getAllByRole("option")).toHaveLength(3);
    });

    test("the Focus select lives in the Filters drawer, persists, and counts as an active filter", async () => {
      mockTiered();
      const user = userEvent.setup();
      renderWithProviders(<Entities />, { route: "/entities?blueprint=service" });

      await screen.findByRole("link", { name: "checkout" });
      expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters");
      await user.click(screen.getByRole("button", { name: /^Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Focus" }));
      await user.click(await screen.findByRole("option", { name: "Tiers 1–2" }));

      await waitFor(() => expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters1"));
      expect(localStorage.getItem("toadie.viewSettings.entities.filter.focusTier")).toBe("2");
    });
  });
});
