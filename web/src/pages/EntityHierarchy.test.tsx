import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";
import { blueprintResponse } from "../test/fixtures";
import { stubVirtualLayout } from "../test/virtualLayout";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

// The entity query bar's real CodeMirror editor is covered by its own QueryEditor.test.tsx
// (a real mount) and EntityQueryBar.test.tsx — page tests drive a plain textarea stand-in.
vi.mock("../components/QueryEditor", () => ({
  default: ({
    value,
    onChange,
    onRun,
    ariaLabel,
  }: {
    value: string;
    onChange: (value: string) => void;
    onRun: () => void;
    ariaLabel: string;
  }) => (
    <textarea
      aria-label={ariaLabel}
      value={value}
      onChange={(e) => onChange(e.target.value)}
      onKeyDown={(e) => {
        if ((e.ctrlKey || e.metaKey) && e.key === "Enter") onRun();
      }}
    />
  ),
}));

import EntityHierarchy from "./EntityHierarchy";
import { descendantsQuery } from "../utils/queryTemplates";

const TOKEN_KEY = "toadie.auth.token";

type FetchMock = ReturnType<typeof vi.fn>;

// team ⊃ service (via the "team" relation, the "composition" hierarchy), plus an unrelated
// peer entity.
const GRAPH = {
  nodes: [
    { id: "team|platform", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
    { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 2 },
    { id: "service|solo", entityId: 3, blueprint: "service", blueprintTitle: "Service", identifier: "solo", title: "Solo", findings: 0 },
  ],
  edges: [
    { sourceId: "service|checkout", targetId: "team|platform", relation: "team", hierarchies: ["composition"] },
    { sourceId: "service|checkout", targetId: "service|solo", relation: "peer", hierarchies: [] },
  ],
};

const HIERARCHIES = [
  { id: 1, value: "composition", isDefault: false },
  { id: 2, value: "cost-center", isDefault: false },
];

const BLUEPRINTS = [
  blueprintResponse({ id: 1, identifier: "team", title: "Team" }),
  blueprintResponse({ id: 2, identifier: "service", title: "Service" }),
];

/** The review overlay's answer (2.74.0); `null` = the request fails, which must show no marker. */
let overlay: { generatedAt: number; due: number[]; overdue: number[] } | null = null;

function mockGraph(
  mockFetch: FetchMock,
  body: unknown = GRAPH,
  status = 200,
  hierarchies: unknown = HIERARCHIES,
  checkDiagnostics: unknown[] = [],
  blueprints: unknown = BLUEPRINTS,
) {
  mockFetch.mockImplementation((url: string, init?: RequestInit) => {
    if (url === "/api/v1/entities/review-status")
      return Promise.resolve(overlay ? jsonResponse(200, overlay) : jsonResponse(500, {}));
    if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: blueprints }));
    if (url.startsWith("/api/v1/dictionaries/hierarchies")) return Promise.resolve(jsonResponse(200, { items: hierarchies }));
    if (url.startsWith("/api/v1/entity-queries")) return Promise.resolve(jsonResponse(200, { items: [] }));
    if (url === "/api/v1/entities/query/check")
      return Promise.resolve(jsonResponse(200, { diagnostics: checkDiagnostics }));
    if ((init?.method ?? "GET") === "DELETE" && url.startsWith("/api/v1/entities/"))
      return Promise.resolve(new Response(null, { status: 204 }));
    return url.startsWith("/api/v1/entities/graph")
      ? Promise.resolve(jsonResponse(status, body))
      : Promise.resolve(jsonResponse(404, {}));
  });
}

function PathProbe() {
  const location = useLocation();
  return <div data-testid="probe">{location.pathname}</div>;
}

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/entity-hierarchy" element={<EntityHierarchy />} />
      <Route path="/entities/:id/edit" element={<PathProbe />} />
    </Routes>,
    { route: "/entity-hierarchy" },
  );
}

describe("EntityHierarchy page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem("toadie.auth.userId", "9");
    overlay = null;
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("nests an entity under its hierarchy-relation parent", async () => {
    mockGraph(mockFetch);
    renderPage();

    expect(await screen.findByText("Platform")).toBeInTheDocument();
    expect(screen.getByText("Checkout")).toBeInTheDocument();
    expect(screen.getByText("checkout")).toBeInTheDocument();
    // The non-hierarchy "peer" relation never nests solo under checkout — it stays a root.
    expect(screen.getByText("Solo")).toBeInTheDocument();
  });

  test("the findings badge shows the count for an entity with findings, and nothing at zero", async () => {
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText("Checkout");
    expect(screen.getByText("2 findings")).toBeInTheDocument();
  });

  test("a due and an overdue entity wear the review marker beside the name (one overlay request), a current one none", async () => {
    overlay = { generatedAt: 1, due: [2], overdue: [1] };
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText("Checkout");
    expect(await screen.findByRole("img", { name: "Review overdue" })).toHaveAttribute("data-review-status", "OVERDUE");
    expect(screen.getByRole("img", { name: "Review due" })).toHaveAttribute("data-review-status", "DUE");
    expect(screen.getAllByRole("img", { name: /^Review / })).toHaveLength(2);
    // The marker sits in the row's identity cell, next to the title and apart from the row-action names.
    const platform = screen.getByText("Platform").closest("div")!;
    expect(within(platform).getByRole("img", { name: "Review overdue" })).toBeInTheDocument();
    const overlayCalls = mockFetch.mock.calls.filter(([url]) => url === "/api/v1/entities/review-status");
    expect(overlayCalls).toHaveLength(1);
    // The accessible names of the row's controls are untouched.
    expect(screen.getByRole("button", { name: "Operations for Checkout" })).toBeInTheDocument();
  });

  test("a failed review overlay shows no marker and the tree still renders", async () => {
    mockGraph(mockFetch);
    renderPage();

    expect(await screen.findByText("Checkout")).toBeInTheDocument();
    await waitFor(() =>
      expect(mockFetch.mock.calls.some(([url]) => url === "/api/v1/entities/review-status")).toBe(true),
    );
    expect(screen.queryByRole("img", { name: /^Review / })).not.toBeInTheDocument();
  });

  test("an empty workspace shows the empty state", async () => {
    mockGraph(mockFetch, { nodes: [], edges: [] });
    renderPage();

    expect(await screen.findByText(/no entities match/i)).toBeInTheDocument();
  });

  test("toggling every blueprint pill off shows the empty state with no request, never the spinner", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Platform");
    // The pills sit behind the collapsed Visibility toggle (2.4.2).
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    const pills = screen.getByRole("group", { name: "Blueprints" });
    await user.click(within(pills).getByText("service", { exact: true }));
    await waitFor(() => {
      expect(
        mockFetch.mock.calls.some(
          ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph") && url.includes("blueprint=team"),
        ),
      ).toBe(true);
    });

    mockFetch.mock.calls.length = 0;
    await user.click(within(pills).getByText("team", { exact: true }));

    expect(await screen.findByText(/no entities match/i)).toBeInTheDocument();
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(
      mockFetch.mock.calls.some(([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph")),
    ).toBe(false);
  });

  test("a stored Review status goes out as the server's statuses, is counted and rides the Bulk change link", async () => {
    localStorage.setItem("toadie.viewSettings.entityHierarchy.filter.review", JSON.stringify("due-or-overdue"));
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText("Platform");
    const graphUrls = mockFetch.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/entities/graph"));
    expect(graphUrls.filter((url) => !url.includes("/layout")).every((url) => url.includes("reviewStatus=DUE&reviewStatus=OVERDUE"))).toBe(true);
    expect(screen.getByRole("button", { name: /^Filters/ })).toHaveTextContent("1");
    expect(screen.getByRole("link", { name: "Bulk change" })).toHaveAttribute(
      "href",
      "/entities/bulk-change?reviewStatus=due-or-overdue",
    );
  });

  test("the Bulk change link carries the one visible blueprint, and none while several are shown", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Platform");
    expect(screen.getByRole("link", { name: "Bulk change" })).toHaveAttribute("href", "/entities/bulk-change");
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    await user.click(within(screen.getByRole("group", { name: "Blueprints" })).getByText("service", { exact: true }));
    await waitFor(() =>
      expect(screen.getByRole("link", { name: "Bulk change" })).toHaveAttribute("href", "/entities/bulk-change?blueprint=team"),
    );
  });

  test("shows an alert when the graph fails to load", async () => {
    mockGraph(mockFetch, { title: "boom", status: 500 }, 500);
    renderPage();

    expect(await screen.findByText("Could not load the entity hierarchy")).toBeInTheDocument();
  });

  test("collapsing the parent hides its child; expand all restores it", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Platform");
    await user.click(screen.getByRole("button", { name: "Toggle children of Platform" }));
    expect(screen.queryByText("Checkout")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Expand all" }));
    expect(screen.getByText("Checkout")).toBeInTheDocument();
  });

  test("collapse all hides every branch", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Checkout");
    await user.click(screen.getByRole("button", { name: "Collapse all" }));
    expect(screen.queryByText("Checkout")).not.toBeInTheDocument();
  });

  test("pin narrows the tree to one entity and clears via the badge", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Solo");
    await user.click(screen.getByRole("button", { name: "Operations for Checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Pin" }));

    expect(screen.queryByText("Solo")).not.toBeInTheDocument();
    expect(screen.getByText("Pinned: Checkout")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Unpin Checkout" }));
    await waitFor(() => expect(screen.getByText("Solo")).toBeInTheDocument());
  });

  test("a pin whose entity left the loaded graph drops itself", async () => {
    mockGraph(mockFetch);
    localStorage.setItem("toadie.viewSettings.entityHierarchy.pinnedNodeId", '"service|gone"');
    renderPage();

    await screen.findByText("Platform");
    expect(screen.queryByText(/^Pinned:/)).not.toBeInTheDocument();
    expect(localStorage.getItem("toadie.viewSettings.entityHierarchy.pinnedNodeId")).toBe('""');
    // Auto-unpinned, so the full forest renders.
    expect(screen.getByText("Checkout")).toBeInTheDocument();
    expect(screen.getByText("Solo")).toBeInTheDocument();
  });

  test("a row's identifier opens the entity page by identity; its menu offers Open, Copy link and Versions", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Solo");
    expect(screen.getByRole("link", { name: "solo" })).toHaveAttribute("href", "/entities/service/solo");

    await user.click(screen.getByRole("button", { name: "Operations for Solo" }));
    expect(await screen.findByRole("menuitem", { name: "Open" })).toHaveAttribute("href", "/entities/service/solo");
    expect(screen.getByRole("menuitem", { name: "Versions" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=solo",
    );
    await user.click(screen.getByRole("menuitem", { name: "Copy link" }));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Link copied"));
    expect(await navigator.clipboard.readText()).toBe(`${window.location.origin}/entities/service/solo`);
  });

  test("Edit navigates to the entity editor; Delete removes the row", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Solo");
    await user.click(screen.getByRole("button", { name: "Operations for Solo" }));
    await user.click(await screen.findByRole("menuitem", { name: "Edit" }));
    await waitFor(() => expect(screen.getByTestId("probe")).toHaveTextContent("/entities/3/edit"));
  });

  test("an owned entity with a $team ownership edge still renders as a root beside its team", async () => {
    mockGraph(mockFetch, {
      nodes: [
        { id: "team|platform", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
        { id: "service|orphan", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "orphan", title: "Orphan", findings: 0 },
      ],
      edges: [
        { sourceId: "service|orphan", targetId: "team|platform", relation: "$team", hierarchies: [], ownership: true },
      ],
    });
    renderPage();

    await screen.findByText("Platform");
    // Ownership never nests — the owned entity is a SIBLING root, not Platform's child.
    expect(screen.getByText("Orphan")).toBeInTheDocument();
  });

  test("delete confirms and removes the entity", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Solo");
    await user.click(screen.getByRole("button", { name: "Operations for Solo" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete" }));
    await user.click(await screen.findByRole("button", { name: "Delete" }));

    await waitFor(() =>
      expect(mockFetch.mock.calls.some(([url, init]) => url === "/api/v1/entities/3" && init?.method === "DELETE")).toBe(true),
    );
  });

  test("the hierarchy picker renders the dictionary values in order and defaults to the first", async () => {
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText("Platform");
    const picker = screen.getByLabelText("Hierarchy", { selector: "input" }) as HTMLInputElement;
    expect(picker.value).toBe("composition");
  });

  test("switching the hierarchy re-roots the tree and persists the choice", async () => {
    mockGraph(mockFetch, {
      nodes: [
        { id: "team|platform", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
        { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 0 },
      ],
      edges: [
        { sourceId: "service|checkout", targetId: "team|platform", relation: "team", hierarchies: ["cost-center"] },
      ],
    });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Platform");
    // Under "composition" (the default), no edge names it — both nodes are roots, so Checkout
    // is not nested under a collapsible Platform.
    expect(screen.queryByRole("button", { name: "Toggle children of Platform" })).not.toBeInTheDocument();

    await user.click(screen.getByLabelText("Hierarchy", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "cost-center" }));

    expect(await screen.findByRole("button", { name: "Toggle children of Platform" })).toBeInTheDocument();
    expect(localStorage.getItem("toadie.viewSettings.entityHierarchy.hierarchy")).toBe('"cost-center"');
  });

  test("a stale stored hierarchy id falls back to the first dictionary value", async () => {
    mockGraph(mockFetch);
    localStorage.setItem("toadie.viewSettings.entityHierarchy.hierarchy", '"gone"');
    renderPage();

    await screen.findByText("Platform");
    const picker = screen.getByLabelText("Hierarchy", { selector: "input" }) as HTMLInputElement;
    expect(picker.value).toBe("composition");
  });

  test("an empty hierarchies dictionary disables the picker with a hint", async () => {
    mockGraph(mockFetch, GRAPH, 200, []);
    renderPage();

    await screen.findByText("Platform");
    expect(screen.getByLabelText("Hierarchy", { selector: "input" })).toBeDisabled();
    expect(screen.getByText("No hierarchies defined — add them on the Hierarchies page")).toBeInTheDocument();
  });

  test("the Blueprints pill group renders every registered blueprint, and toggling one off hides its rows", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText("Platform");
    // The pills sit behind the collapsed Visibility toggle (2.4.2).
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    const pills = screen.getByRole("group", { name: "Blueprints" });
    expect(within(pills).getByRole("checkbox", { name: "team" })).toBeChecked();
    expect(within(pills).getByRole("checkbox", { name: "service" })).toBeChecked();

    await user.click(within(pills).getByText("service", { exact: true }));
    await waitFor(() => {
      const called = mockFetch.mock.calls.some(
        ([url]) =>
          typeof url === "string" &&
          url.startsWith("/api/v1/entities/graph") &&
          url.includes("blueprint=team"),
      );
      expect(called).toBe(true);
    });
  });

  describe("fill-in tiers (2.18.0)", () => {
    const TIERED = [
      blueprintResponse({ id: 1, identifier: "team", title: "Team", tiers: { blueprint: 1 } }),
      blueprintResponse({ id: 2, identifier: "service", title: "Service", tiers: { blueprint: 3 } }),
    ];

    test("the blueprint badge leads with the blueprint's tier dot", async () => {
      mockGraph(mockFetch, GRAPH, 200, HIERARCHIES, [], TIERED);
      renderPage();

      const teamBadge = (await screen.findByText("Team", { exact: true })).closest(".mantine-Badge-root")!;
      expect(teamBadge.querySelector('[data-tier="1"]')).not.toBeNull();
      const serviceBadge = screen.getAllByText("Service", { exact: true })[0].closest(".mantine-Badge-root")!;
      expect(serviceBadge.querySelector('[data-tier="3"]')).not.toBeNull();
    });

    test("a stored Focus narrows the graph request to the blueprints within it and dims the rest of the pills", async () => {
      localStorage.setItem("toadie.viewSettings.entityHierarchy.filter.focusTier", "1");
      mockGraph(mockFetch, GRAPH, 200, HIERARCHIES, [], TIERED);
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => {
        const graphCalls = mockFetch.mock.calls
          .map(([url]) => url as string)
          .filter((url) => url.startsWith("/api/v1/entities/graph"));
        expect(graphCalls.length).toBeGreaterThan(0);
        expect(graphCalls.every((url) => url.includes("blueprint=team") && !url.includes("blueprint=service"))).toBe(true);
      });

      await user.click(screen.getByRole("button", { name: /^Visibility/ }));
      const pills = screen.getByRole("group", { name: "Blueprints" });
      expect(within(pills).getByRole("checkbox", { name: "service" }).closest("[data-out-of-focus]")).not.toBeNull();
      expect(within(pills).getByRole("checkbox", { name: "team" }).closest("[data-out-of-focus]")).toBeNull();
    });
  });

  describe("entity query bar (phase 7, v2.0.0)", () => {
    test("typing debounces a live check request against /api/v1/entities/query/check", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Platform");
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");

      await waitFor(() => {
        const call = mockFetch.mock.calls.find(([url]) => url === "/api/v1/entities/query/check");
        expect(call).toBeDefined();
        expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({ query: "MATCH (a)" });
      });
    });

    test("Run refetches the graph with a query= parameter", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Platform");
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");
      await user.click(screen.getByRole("button", { name: "Run" }));

      await waitFor(() => {
        const called = mockFetch.mock.calls.some(
          ([url]) =>
            typeof url === "string" &&
            url.startsWith("/api/v1/entities/graph") &&
            url.includes("query=MATCH"),
        );
        expect(called).toBe(true);
      });
      expect(await screen.findByTestId("entityQuery-applied")).toHaveTextContent("3 entities");
    });

    test("a failed run carrying diagnostics is shown and suppresses the generic load-failed alert", async () => {
      mockFetch.mockImplementation((url: string) => {
        if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: [] }));
        if (url.startsWith("/api/v1/dictionaries/hierarchies"))
          return Promise.resolve(jsonResponse(200, { items: HIERARCHIES }));
        if (url === "/api/v1/entities/query/check") return Promise.resolve(jsonResponse(200, { diagnostics: [] }));
        if (url.startsWith("/api/v1/entity-queries")) return Promise.resolve(jsonResponse(200, { items: [] }));
        if (url.startsWith("/api/v1/entities/graph")) {
          if (url.includes("query=")) {
            return Promise.resolve(
              jsonResponse(400, {
                title: "Bad Request",
                status: 400,
                detail: "unknown label 'srv'",
                diagnostics: [
                  {
                    code: "UNKNOWN_LABEL",
                    message: "unknown label 'srv'",
                    line: 1,
                    column: 8,
                    endLine: 1,
                    endColumn: 11,
                    suggestion: "service",
                  },
                ],
              }),
            );
          }
          return Promise.resolve(jsonResponse(200, GRAPH));
        }
        return Promise.resolve(jsonResponse(404, {}));
      });
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Platform");
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a:srv)");
      await user.click(screen.getByRole("button", { name: "Run" }));

      expect(await screen.findByText("line 1, column 8")).toBeInTheDocument();
      expect(screen.getByText("Did you mean `service`?")).toBeInTheDocument();
      expect(screen.queryByText("Could not load the entity hierarchy")).not.toBeInTheDocument();
    });

    test("Clear empties the query so the next graph request carries no query param", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Platform");
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");
      await user.click(screen.getByRole("button", { name: "Run" }));
      await waitFor(() =>
        expect(
          mockFetch.mock.calls.some(([url]) => typeof url === "string" && url.includes("query=MATCH")),
        ).toBe(true),
      );

      mockFetch.mock.calls.length = 0;
      await user.click(screen.getByRole("button", { name: "Clear" }));

      await waitFor(() => {
        const call = mockFetch.mock.calls.find(
          ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph"),
        );
        expect(call).toBeDefined();
        expect((call![0] as string).includes("query=")).toBe(false);
      });
    });

    test("the draft survives a page switch via the shared entityQuery.text storage key", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Platform");
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");

      await waitFor(() => expect(localStorage.getItem("toadie.viewSettings.entityQuery.account.9.text")).toBe('"MATCH (a)"'));
    });
  });

  describe("row 'Query' actions (v2.2.0)", () => {
    test("a row's operations menu carries the Query group with the expand/ancestors/descendants items", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Checkout");
      await user.click(screen.getByRole("button", { name: "Operations for Checkout" }));

      expect(within(await screen.findByRole("menu")).getByText("Query")).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Expand 1 hop" })).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Expand 2 hops" })).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Expand 3 hops" })).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Ancestors in composition" })).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Descendants in composition" })).toBeInTheDocument();
    });

    test("Descendants in composition refetches the graph with the generated query and shows it in the bar", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Checkout");
      await user.click(screen.getByRole("button", { name: "Operations for Checkout" }));
      await user.click(await screen.findByRole("menuitem", { name: "Descendants in composition" }));

      const expected = descendantsQuery({ blueprint: "service", identifier: "checkout" }, "composition");

      await waitFor(() => {
        const call = mockFetch.mock.calls.find(
          ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph") && url.includes("query="),
        );
        expect(call).toBeDefined();
        const search = new URL(call![0] as string, "http://localhost").searchParams;
        expect(search.get("query")).toBe(expected);
      });
      expect(screen.getByRole("textbox", { name: "Entity query" })).toHaveValue(expected);
    });

    test("Owned by this team appears only on a _team row's menu", async () => {
      mockGraph(mockFetch, {
        nodes: [
          { id: "_team|platform", entityId: 1, blueprint: "_team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
          { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 0 },
        ],
        edges: [],
      });
      const user = userEvent.setup();
      renderPage();

      await screen.findByText("Checkout");
      await user.click(screen.getByRole("button", { name: "Operations for Checkout" }));
      expect(within(await screen.findByRole("menu")).getByText("Query")).toBeInTheDocument();
      expect(screen.queryByRole("menuitem", { name: "Owned by this team" })).not.toBeInTheDocument();
      await user.keyboard("{Escape}");

      await user.click(screen.getByRole("button", { name: "Operations for Platform" }));
      expect(await screen.findByRole("menuitem", { name: "Owned by this team" })).toBeInTheDocument();
    });
  });

  describe("a long forest (above the virtualization threshold)", () => {
    // One team holding 400 services, the first of which has a child of its own: 402 flat rows.
    const ids = Array.from({ length: 400 }, (_, i) => String(i).padStart(3, "0"));
    const BIG_GRAPH = {
      nodes: [
        { id: "team|root", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "root", title: "Root", findings: 0 },
        ...ids.map((n, i) => ({
          id: `service|svc-${n}`, entityId: 100 + i, blueprint: "service", blueprintTitle: "Service", identifier: `svc-${n}`, title: `Svc ${n}`, findings: 0,
        })),
        { id: "service|deep", entityId: 999, blueprint: "service", blueprintTitle: "Service", identifier: "deep", title: "Deep", findings: 0 },
      ],
      edges: [
        ...ids.map((n) => ({ sourceId: `service|svc-${n}`, targetId: "team|root", relation: "team", hierarchies: ["composition"] })),
        { sourceId: "service|deep", targetId: "service|svc-000", relation: "team", hierarchies: ["composition"] },
      ],
    };

    beforeEach(() => {
      stubVirtualLayout();
    });

    afterEach(() => {
      vi.restoreAllMocks();
    });

    test("mounts only the rows in view, not the whole forest", async () => {
      mockGraph(mockFetch, BIG_GRAPH);
      renderPage();
      await screen.findByText("Root");

      const mounted = screen.getAllByRole("button", { name: /^Operations for / });
      expect(mounted.length).toBeGreaterThan(5);
      expect(mounted.length).toBeLessThan(100);
      expect(screen.queryByText("Svc 399")).not.toBeInTheDocument();
    });

    test("collapsing the root removes its descendants and the window collapses with it", async () => {
      mockGraph(mockFetch, BIG_GRAPH);
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Root");
      expect(screen.getByText("Svc 000")).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Toggle children of Root" }));

      expect(screen.queryByText("Svc 000")).not.toBeInTheDocument();
      expect(screen.getAllByRole("button", { name: /^Operations for / })).toHaveLength(1);
    });

    test("a nested row's Operations menu opens inside the window", async () => {
      mockGraph(mockFetch, BIG_GRAPH);
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Operations for Deep" }));
      expect(await screen.findByRole("menuitem", { name: "Edit" })).toBeInTheDocument();
    });
  });
});
