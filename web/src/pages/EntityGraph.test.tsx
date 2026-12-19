import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { jsonResponse } from "../test/http";
import { blueprintResponse } from "../test/fixtures";
import { expandQuery, ownedByQuery } from "../utils/queryTemplates";
import { fitViewCalls } from "../test/reactFlowStub";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

// React Flow needs real DOM measurement happy-dom can't give — shared stub (v1.25.0,
// extracted from Graph.test.tsx). The pure shaping (entityGraph.ts/graphLayout.ts) is
// covered by its own unit tests.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The entity query bar's real CodeMirror editor is covered by its own QueryEditor.test.tsx
// (a real mount) and EntityQueryBar.test.tsx — page tests drive a plain textarea stand-in so
// typing/Mod-Enter assertions stay simple `userEvent`/`fireEvent` calls.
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

import {
  GRAPH,
  HIERARCHIES,
  mockGraph,
  layoutPuts,
  renderPage,
  TOKEN_KEY,
  type FetchMock,
} from "../test/entityGraphPage";

/** The `query=` param of the LAST `entities/graph` request, decoded — `null` when the latest
 *  such request carried none. */
function lastGraphQuery(mockFetch: FetchMock): string | null {
  const calls = mockFetch.mock.calls.filter(
    ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph"),
  );
  const [url] = calls.at(-1) ?? [];
  if (typeof url !== "string") return null;
  return new URLSearchParams(url.split("?")[1] ?? "").get("query");
}

async function initialHierarchyFitCount(): Promise<number> {
  // The graph payload can render before the hierarchy dictionary loads. Wait for the
  // selected hierarchy's frame and its initial fit before measuring a layout interaction.
  await screen.findByText("Platform", { exact: true });
  await waitFor(() => expect(fitViewCalls.at(-1)).toEqual(GRAPH.nodes.map((node) => node.id).sort()));
  return fitViewCalls.length;
}

describe("EntityGraph page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem("toadie.auth.userId", "9");
    fitViewCalls.length = 0;
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("renders every entity node", async () => {
    mockGraph(mockFetch);
    renderPage();

    // The shared React Flow stub faces a node as `identifier [blueprint]` (no `name`/`status`
    // fields on an entity node — see src/test/reactFlowStub.tsx).
    expect(await screen.findByText(/platform \[team\]/)).toBeInTheDocument();
    expect(screen.getByText(/checkout \[service\]/)).toBeInTheDocument();
    expect(screen.getByText(/solo \[service\]/)).toBeInTheDocument();
  });

  test("a stored Review status goes out as the server's statuses, is counted and rides the Bulk change link", async () => {
    localStorage.setItem("toadie.viewSettings.entityGraph.filter.review", JSON.stringify("due-or-overdue"));
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText(/platform \[team\]/);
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

    await screen.findByText(/platform \[team\]/);
    expect(screen.getByRole("link", { name: "Bulk change" })).toHaveAttribute("href", "/entities/bulk-change");
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    await user.click(within(screen.getByRole("group", { name: "Blueprints" })).getByText("service", { exact: true }));
    await waitFor(() =>
      expect(screen.getByRole("link", { name: "Bulk change" })).toHaveAttribute("href", "/entities/bulk-change?blueprint=team"),
    );
  });

  test("the selected hierarchy's real tree draws a root-labelled frame, without framing an isolated root", async () => {
    mockGraph(mockFetch);
    renderPage();

    expect(await screen.findByText("Platform", { exact: true })).toBeInTheDocument();
    expect(screen.getByTestId("node:team|platform")).toHaveAttribute("data-frame-root", "true");
    expect(screen.getByTestId("node:service|checkout")).toHaveAttribute("data-frame-root", "false");
    expect(screen.getByTestId("node:service|solo")).toHaveAttribute("data-frame-root", "false");
    expect(screen.queryByText("Solo", { exact: true })).not.toBeInTheDocument();
  });

  test("toggling the peer relation chip off hides its edge but keeps both nodes", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/checkout \[service\]/);
    expect(screen.getByTestId("edge:service|checkout->service|solo:peer")).toBeInTheDocument();
    // The Blueprints/Relations pills sit behind the collapsed Visibility toggle (2.4.2).
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    await user.click(screen.getByRole("checkbox", { name: "peer" }));

    expect(screen.queryByTestId("edge:service|checkout->service|solo:peer")).not.toBeInTheDocument();
    expect(screen.getByText(/solo \[service\]/)).toBeInTheDocument();
  });

  describe("tier Focus (2.18.0)", () => {
    const TIERED = [
      blueprintResponse({ id: 1, identifier: "team", title: "Team", tiers: { blueprint: 1 } }),
      blueprintResponse({
        id: 2,
        identifier: "service",
        title: "Service",
        tiers: { blueprint: 1, relations: { peer: 1, team: 2 } },
      }),
    ];

    test("a Focus thins relation edges by the relation's tier on the source blueprint, keeping every node", async () => {
      localStorage.setItem("toadie.viewSettings.entityGraph.filter.focusTier", "1");
      mockGraph(mockFetch, GRAPH, 200, undefined, undefined, [], TIERED);
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      expect(screen.getByTestId("edge:service|checkout->service|solo:peer")).toBeInTheDocument();
      expect(screen.queryByTestId("edge:service|checkout->team|platform:team")).not.toBeInTheDocument();
      expect(screen.getByText(/platform \[team\]/)).toBeInTheDocument();
    });

    test("a wider Focus brings the tier-2 edge back", async () => {
      localStorage.setItem("toadie.viewSettings.entityGraph.filter.focusTier", "2");
      mockGraph(mockFetch, GRAPH, 200, undefined, undefined, [], TIERED);
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      expect(screen.getByTestId("edge:service|checkout->team|platform:team")).toBeInTheDocument();
      expect(screen.getByTestId("edge:service|checkout->service|solo:peer")).toBeInTheDocument();
    });

    test("without a Focus every edge draws", async () => {
      mockGraph(mockFetch, GRAPH, 200, undefined, undefined, [], TIERED);
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      expect(screen.getByTestId("edge:service|checkout->team|platform:team")).toBeInTheDocument();
    });
  });

  test("clicking a node navigates to its entity page, by identity", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await user.click(await screen.findByText(/checkout \[service\]/));
    await waitFor(() => expect(screen.getByTestId("probe")).toHaveTextContent("/entities/service/checkout"));
  });

  test("an empty workspace shows the empty state", async () => {
    mockGraph(mockFetch, { nodes: [], edges: [] });
    renderPage();

    expect(await screen.findByText(/nothing to render/i)).toBeInTheDocument();
    expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
  });

  test("shows an alert when the graph fails to load", async () => {
    mockGraph(mockFetch, { title: "boom", status: 500 }, 500);
    renderPage();

    expect(await screen.findByText("Failed to load the entity graph")).toBeInTheDocument();
  });

  test("collapsing the hierarchy parent hides its child and frame and persists at once", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await user.click(await screen.findByRole("button", { name: "Collapse platform" }));

    expect(screen.queryByText(/checkout \[service\]/)).not.toBeInTheDocument();
    expect(screen.queryByText("Platform", { exact: true })).not.toBeInTheDocument();
    expect(screen.getByTestId("node:team|platform")).toHaveAttribute("data-frame-root", "false");
    // solo has no hierarchy parent (only the non-hierarchy "peer" relation) — it stays.
    expect(screen.getByText(/solo \[service\]/)).toBeInTheDocument();
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "auto", positions: {}, collapsed: ["team|platform"] }]),
    );
  });

  test("re-fits the viewport only after the expanded node set has reached React Flow", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/checkout \[service\]/);
    await user.click(screen.getByRole("button", { name: "Collapse platform" }));
    await screen.findByRole("button", { name: "Expand platform, 1 hidden" });

    const callsBeforeExpand = fitViewCalls.length;
    await user.click(screen.getByRole("button", { name: "Expand platform, 1 hidden" }));
    await screen.findByText(/checkout \[service\]/);

    // At least one more fit was requested after the expand…
    await waitFor(() => expect(fitViewCalls.length).toBeGreaterThan(callsBeforeExpand));
    // …and the LAST one recorded the node set AFTER the re-added entity reached the stub's
    // `nodes` prop — never the stale, still-collapsed set a fit queued too early would see.
    expect(fitViewCalls.at(-1)).toEqual(["service|checkout", "service|solo", "team|platform"].sort());
  });

  test("switching to Manual persists the mode and enables dragging", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    const fitsBeforeModeChange = await initialHierarchyFitCount();
    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "false");
    await user.click(screen.getByRole("radio", { name: "Manual" }));

    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "true");
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "manual", positions: {}, collapsed: [] }]),
    );
    expect(fitViewCalls).toHaveLength(fitsBeforeModeChange);
  });

  test("a drag persists the node's position, merged with the stored map", async () => {
    mockGraph(mockFetch, GRAPH, 200, {
      mode: "manual",
      positions: { "team|zzz": { x: 1, y: 2 } },
    });
    const user = userEvent.setup();
    renderPage();

    const fitsBeforeDrag = await initialHierarchyFitCount();
    await user.click(screen.getByTestId("drag:team|platform"));

    await waitFor(() =>
      expect(layoutPuts(mockFetch).at(-1)).toEqual({
        mode: "manual",
        positions: { "team|zzz": { x: 1, y: 2 }, "team|platform": { x: 111, y: 222 } },
        collapsed: [],
      }),
      { timeout: 2000 },
    );
    expect(fitViewCalls).toHaveLength(fitsBeforeDrag);
  });

  test("the legend opens from the toolbar button", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Legend" }));
    expect(await screen.findByText("Entity")).toBeInTheDocument();
    expect(screen.getByText("Hierarchy edge")).toBeInTheDocument();
  });

  test("toggling a blueprint pill off refetches the graph with a blueprint= param, and both off shows the empty state with no request", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/platform \[team\]/);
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

    mockFetch.mock.calls.length = 0;
    await user.click(within(pills).getByText("team", { exact: true }));

    expect(await screen.findByText(/nothing to render/i)).toBeInTheDocument();
    expect(
      mockFetch.mock.calls.some(
        ([url]) => typeof url === "string" && url.startsWith("/api/v1/entities/graph"),
      ),
    ).toBe(false);
  });

  test("a $team ownership edge draws dashed gray and shows in the legend", async () => {
    const graph = {
      nodes: [
        { id: "team|platform", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
        { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 0 },
      ],
      edges: [
        { sourceId: "service|checkout", targetId: "team|platform", relation: "$team", hierarchies: [], ownership: true },
      ],
    };
    mockGraph(mockFetch, graph);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/checkout \[service\]/);
    expect(screen.getByTestId("edge:service|checkout->team|platform:$team")).toHaveAttribute(
      "data-dash",
      "2 3",
    );

    await user.click(screen.getByRole("button", { name: "Legend" }));
    expect(await screen.findByText("Ownership edge")).toBeInTheDocument();
  });

  test("picking the Team filter refetches the graph with a team= param", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/platform \[team\]/);
    fireEvent.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(await screen.findByLabelText("Team", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: /platform/ }));

    await waitFor(() => {
      const called = mockFetch.mock.calls.some(
        ([url]) =>
          typeof url === "string" && url.startsWith("/api/v1/entities/graph") && url.includes("team=platform"),
      );
      expect(called).toBe(true);
    });
  });

  test("the hierarchy picker renders the dictionary values in order and defaults to the first", async () => {
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText(/platform \[team\]/);
    const picker = screen.getByLabelText("Hierarchy", { selector: "input" }) as HTMLInputElement;
    expect(picker.value).toBe("composition");
  });

  test("switching the hierarchy restyles containment and persists the choice", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/checkout \[service\]/);
    // Under "composition" (the default), the team edge nests checkout under platform — platform
    // gets a fold toggle.
    expect(screen.getByRole("button", { name: "Collapse platform" })).toBeInTheDocument();

    await user.click(screen.getByLabelText("Hierarchy", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "cost-center" }));

    // No edge carries "cost-center" — nothing nests, so platform loses its fold toggle.
    await waitFor(() =>
      expect(screen.queryByRole("button", { name: "Collapse platform" })).not.toBeInTheDocument(),
    );
    expect(localStorage.getItem("toadie.viewSettings.entityGraph.hierarchy")).toBe('"cost-center"');
  });

  test("switching hierarchy replaces the expanded branches' frames and root tints", async () => {
    const graph = {
      nodes: [
        { id: "system|commerce", entityId: 1, blueprint: "system", blueprintTitle: "System", identifier: "commerce", title: "Commerce", findings: 0 },
        { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 0 },
        { id: "cost-center|finance", entityId: 3, blueprint: "cost-center", blueprintTitle: "Cost center", identifier: "finance", title: "Finance", findings: 0 },
        { id: "service|solo", entityId: 4, blueprint: "service", blueprintTitle: "Service", identifier: "solo", title: "Solo", findings: 0 },
        { id: "domain|shop", entityId: 5, blueprint: "domain", blueprintTitle: "Domain", identifier: "shop", title: "Shop", findings: 0 },
      ],
      edges: [
        { sourceId: "system|commerce", targetId: "domain|shop", relation: "domain", hierarchies: ["composition"] },
        { sourceId: "service|checkout", targetId: "system|commerce", relation: "system", hierarchies: ["composition"] },
        { sourceId: "service|checkout", targetId: "cost-center|finance", relation: "cost-center", hierarchies: ["cost-center"] },
      ],
    };
    const blueprints = ["system", "service", "cost-center", "domain"].map((identifier, index) =>
      blueprintResponse({ id: index + 1, identifier, title: identifier }),
    );
    mockGraph(mockFetch, graph, 200, { mode: "auto", positions: {} }, HIERARCHIES, [], blueprints);
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("Shop", { exact: true })).toBeInTheDocument();
    expect(screen.getByText("Commerce", { exact: true })).toBeInTheDocument();
    expect(screen.getByTestId("node:domain|shop")).toHaveAttribute("data-frame-root", "true");
    expect(screen.getByTestId("node:system|commerce")).toHaveAttribute("data-frame-root", "true");
    expect(screen.getByTestId("node:cost-center|finance")).toHaveAttribute("data-frame-root", "false");
    expect(screen.queryByText("Finance", { exact: true })).not.toBeInTheDocument();
    // A flat root is still a node, but it does not claim a one-entity shaded group.
    expect(screen.queryByText("Solo", { exact: true })).not.toBeInTheDocument();

    const fitsBeforeSwitch = fitViewCalls.length;
    await user.click(screen.getByLabelText("Hierarchy", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "cost-center" }));

    await waitFor(() => expect(screen.getByText("Finance", { exact: true })).toBeInTheDocument());
    expect(screen.getByTestId("node:domain|shop")).toHaveAttribute("data-frame-root", "false");
    expect(screen.getByTestId("node:system|commerce")).toHaveAttribute("data-frame-root", "false");
    expect(screen.getByTestId("node:cost-center|finance")).toHaveAttribute("data-frame-root", "true");
    await waitFor(() => expect(fitViewCalls.length).toBeGreaterThan(fitsBeforeSwitch));
    expect(screen.queryByText("Shop", { exact: true })).not.toBeInTheDocument();
    expect(screen.queryByText("Commerce", { exact: true })).not.toBeInTheDocument();
    expect(screen.queryByText("Solo", { exact: true })).not.toBeInTheDocument();
  });

  test("zoom follows a blueprint branch, rolls up cross-service relations, and restores the saved fold", async () => {
    const blueprints = ["system", "service", "api", "workload"].map((identifier, index) =>
      blueprintResponse({ id: index + 1, identifier, title: identifier }),
    );
    const nodes = [
      ["system", "payments"], ["service", "orders"], ["service", "pricing"],
      ["api", "gateway"], ["workload", "orders-run"], ["workload", "pricing-run"],
    ].map(([blueprint, identifier], index) => ({
      id: `${blueprint}|${identifier}`, entityId: index + 1, blueprint, blueprintTitle: blueprint,
      identifier, title: identifier, findings: 0,
    }));
    const parents = [
      ["service|orders", "system|payments"], ["service|pricing", "system|payments"],
      ["api|gateway", "system|payments"], ["workload|orders-run", "service|orders"],
      ["workload|pricing-run", "service|pricing"],
    ];
    const graph = {
      nodes,
      edges: [
        ...parents.map(([sourceId, targetId]) => ({ sourceId, targetId, relation: "parent", hierarchies: ["composition"] })),
        { sourceId: "workload|orders-run", targetId: "workload|pricing-run", relation: "calls", hierarchies: [] },
      ],
    };
    mockGraph(mockFetch, graph, 200, {
      mode: "auto", positions: {}, collapsed: ["system|payments"],
    }, HIERARCHIES, [], blueprints);
    const user = userEvent.setup();
    renderPage();

    await screen.findByRole("button", { name: /^Expand payments/ });
    await user.click(await screen.findByRole("combobox", { name: "Zoom to level" }));
    expect(await screen.findByRole("option", { name: "system › api" })).toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: "system › service" }));

    const rolledUp = await screen.findByTestId("edge:service|orders->service|pricing:calls");
    expect(rolledUp).toHaveAttribute("data-dash", "6 4");
    expect(screen.getByRole("button", { name: "Collapse payments" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Expand orders, 1 hidden" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Expand pricing, 1 hidden" })).toBeInTheDocument();
    expect(screen.getByTestId("node:api|gateway")).toBeInTheDocument();
    expect(screen.queryByTestId("node:workload|orders-run")).not.toBeInTheDocument();

    await user.click(screen.getByLabelText("Clear zoom", { selector: "button" }));
    await screen.findByRole("button", { name: /^Expand payments/ });
    expect(screen.queryByTestId("node:service|orders")).not.toBeInTheDocument();
    expect(layoutPuts(mockFetch)).toEqual([]);
  });

  test("only the selected hierarchy edge is thick when another blueprint reuses its relation name", async () => {
    const graph = {
      nodes: [
        { id: "system|commerce", entityId: 1, blueprint: "system", blueprintTitle: "System", identifier: "commerce", title: "Commerce", findings: 0 },
        { id: "component|checkout", entityId: 2, blueprint: "component", blueprintTitle: "Component", identifier: "checkout", title: "Checkout", findings: 0 },
        { id: "cost-center|finance", entityId: 3, blueprint: "cost-center", blueprintTitle: "Cost center", identifier: "finance", title: "Finance", findings: 0 },
        { id: "cost-center|payments", entityId: 4, blueprint: "cost-center", blueprintTitle: "Cost center", identifier: "payments", title: "Payments", findings: 0 },
      ],
      edges: [
        { sourceId: "component|checkout", targetId: "system|commerce", relation: "parent", hierarchies: ["composition"] },
        { sourceId: "cost-center|payments", targetId: "cost-center|finance", relation: "parent", hierarchies: [] },
      ],
    };
    const blueprints = ["system", "component", "cost-center"].map((identifier, index) =>
      blueprintResponse({ id: index + 1, identifier, title: identifier }),
    );
    mockGraph(mockFetch, graph, 200, { mode: "auto", positions: {} }, HIERARCHIES, [], blueprints);
    renderPage();

    await screen.findByText(/checkout \[component\]/);
    expect(screen.getByTestId("edge:component|checkout->system|commerce:parent")).toHaveAttribute("data-stroke-width", "2");
    expect(screen.getByTestId("edge:cost-center|payments->cost-center|finance:parent")).toHaveAttribute("data-stroke-width", "");
  });

  test("a stale stored hierarchy id falls back to the first dictionary value", async () => {
    mockGraph(mockFetch);
    localStorage.setItem("toadie.viewSettings.entityGraph.hierarchy", '"gone"');
    renderPage();

    await screen.findByText(/platform \[team\]/);
    const picker = screen.getByLabelText("Hierarchy", { selector: "input" }) as HTMLInputElement;
    expect(picker.value).toBe("composition");
  });

  test("an empty hierarchies dictionary disables the picker with a hint", async () => {
    mockGraph(mockFetch, GRAPH, 200, { mode: "auto", positions: {} }, []);
    renderPage();

    await screen.findByText(/platform \[team\]/);
    expect(screen.getByLabelText("Hierarchy", { selector: "input" })).toBeDisabled();
    expect(screen.getByText("No hierarchies defined — add them on the Hierarchies page")).toBeInTheDocument();
  });

  describe("entity query bar (phase 7, v2.0.0)", () => {
    test("typing debounces a live check request against /api/v1/entities/query/check", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/platform \[team\]/);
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

      await screen.findByText(/platform \[team\]/);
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

    test("picking a saved query runs it: the graph is refetched with its text as query=", async () => {
      mockGraph(mockFetch);
      const base = mockFetch.getMockImplementation() as (url: string, init?: RequestInit) => Promise<Response>;
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        url.startsWith("/api/v1/entity-queries")
          ? Promise.resolve(
              jsonResponse(200, {
                items: [
                  { id: 7, name: "Owners", visibility: "PUBLIC", query: "MATCH (o:_team) RETURN o", createdBy: 9, creatorName: "Me", creatorDeleted: false, createdAt: 1, updatedAt: 1 },
                ],
              }),
            )
          : base(url, init),
      );
      renderPage();

      await screen.findByText(/platform \[team\]/);
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      fireEvent.click(screen.getByLabelText("Saved query", { selector: "input" }));
      fireEvent.click(await screen.findByRole("option", { name: "Owners" }));

      await waitFor(() => {
        const called = mockFetch.mock.calls.some(
          ([url]) =>
            typeof url === "string" &&
            url.startsWith("/api/v1/entities/graph") &&
            url.includes("query=MATCH+%28o%3A_team%29"),
        );
        expect(called).toBe(true);
      });
      expect(screen.getByRole("textbox", { name: "Entity query" })).toHaveValue("MATCH (o:_team) RETURN o");
    });

    test("a failed run carrying diagnostics is shown and suppresses the generic load-failed alert", async () => {
      mockFetch.mockImplementation((url: string) => {
        if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: [] }));
        if (url.startsWith("/api/v1/dictionaries/hierarchies"))
          return Promise.resolve(jsonResponse(200, { items: HIERARCHIES }));
        if (url === "/api/v1/entities/query/check") return Promise.resolve(jsonResponse(200, { diagnostics: [] }));
        if (url.startsWith("/api/v1/entity-queries")) return Promise.resolve(jsonResponse(200, { items: [] }));
        if (url === "/api/v1/users/9/entity-graph-layout")
          return Promise.resolve(jsonResponse(200, { mode: "auto", positions: {} }));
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
        if (url.startsWith("/api/v1/entities?"))
          return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }));
        return Promise.resolve(jsonResponse(404, {}));
      });
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/platform \[team\]/);
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a:srv)");
      await user.click(screen.getByRole("button", { name: "Run" }));

      expect(await screen.findByText("line 1, column 8")).toBeInTheDocument();
      expect(screen.getByText("Did you mean `service`?")).toBeInTheDocument();
      expect(screen.queryByText("Failed to load the entity graph")).not.toBeInTheDocument();

      // Editing the draft past the failed text hands the bar back to the live check: the stale
      // run diagnostics would otherwise land on the wrong characters of the new text.
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), " RETURN a");
      await waitFor(() => expect(screen.queryByText("Did you mean `service`?")).not.toBeInTheDocument());
      expect(screen.queryByText("line 1, column 8")).not.toBeInTheDocument();
      // …and the generic alert must not reappear in their place: the failure is still the query.
      expect(screen.queryByText("Failed to load the entity graph")).not.toBeInTheDocument();
    });

    test("Clear empties the query so the next graph request carries no query param", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/platform \[team\]/);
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

    test("erasing the draft by hand drops the query= param and the badge, and Clear disables itself", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/platform \[team\]/);
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");
      await user.click(screen.getByRole("button", { name: "Run" }));
      await screen.findByTestId("entityQuery-applied");

      mockFetch.mock.calls.length = 0;
      await user.clear(screen.getByRole("textbox", { name: "Entity query" }));

      await waitFor(() => {
        const called = mockFetch.mock.calls.some(
          ([url]) =>
            typeof url === "string" && url.startsWith("/api/v1/entities/graph") && url.includes("query="),
        );
        expect(called).toBe(false);
      });
      expect(screen.queryByTestId("entityQuery-applied")).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Clear" })).toBeDisabled();
    });

    test("the draft survives a page switch via the shared entityQuery.text storage key", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/platform \[team\]/);
      fireEvent.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Entity query" }), "MATCH (a)");

      await waitFor(() => expect(localStorage.getItem("toadie.viewSettings.entityQuery.account.9.text")).toBe('"MATCH (a)"'));
    });
  });

  describe("node context menu (v2.2.0)", () => {
    test("right-clicking a node opens a menu named after it, listing the query actions", async () => {
      mockGraph(mockFetch);
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      fireEvent.click(screen.getByTestId("context:service|checkout"));

      const menu = await screen.findByRole("menu", { name: "Actions for Checkout" });
      expect(within(menu).getByRole("menuitem", { name: "Expand 1 hop" })).toBeInTheDocument();
      expect(within(menu).getByRole("menuitem", { name: "Expand 2 hops" })).toBeInTheDocument();
      expect(within(menu).getByRole("menuitem", { name: "Expand 3 hops" })).toBeInTheDocument();
      expect(within(menu).getByRole("menuitem", { name: "Ancestors in composition" })).toBeInTheDocument();
      expect(within(menu).getByRole("menuitem", { name: "Descendants in composition" })).toBeInTheDocument();
      expect(within(menu).queryByRole("menuitem", { name: "Owned by this team" })).not.toBeInTheDocument();
    });

    test("the menu leads with Open, Copy link, Versions and Edit; the links carry the page, versions and editor addresses", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      fireEvent.click(screen.getByTestId("context:service|checkout"));
      const menu = await screen.findByRole("menu", { name: "Actions for Checkout" });
      const items = within(menu).getAllByRole("menuitem");
      expect(items.slice(0, 4).map((item) => item.textContent)).toEqual(["Open", "Copy link", "Versions", "Edit"]);
      expect(items[0]).toHaveAttribute("href", "/entities/service/checkout");
      expect(items[2]).toHaveAttribute("href", "/entities/versions?blueprint=service&identifier=checkout");
      expect(items[3]).toHaveAttribute("href", "/entities/2/edit");

      await user.click(items[1]);
      await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Link copied"));
      expect(await navigator.clipboard.readText()).toBe(`${window.location.origin}/entities/service/checkout`);
    });

    test("clicking Expand 2 hops runs the expand query, closes the menu, and fills the editor", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      fireEvent.click(screen.getByTestId("context:service|checkout"));
      const menu = await screen.findByRole("menu", { name: "Actions for Checkout" });
      await user.click(within(menu).getByRole("menuitem", { name: "Expand 2 hops" }));

      const expected = expandQuery({ blueprint: "service", identifier: "checkout" }, 2);
      await waitFor(() => expect(lastGraphQuery(mockFetch)).toBe(expected));
      expect(screen.queryByRole("menu")).not.toBeInTheDocument();
      expect(screen.getByRole("textbox", { name: "Entity query" })).toHaveValue(expected);
    });

    test("Owned by this team appears only for a _team node and runs the ownership query", async () => {
      const graph = {
        nodes: [
          { id: "_team|platform", entityId: 1, blueprint: "_team", blueprintTitle: "Team", identifier: "platform", title: "Platform", findings: 0 },
          { id: "service|checkout", entityId: 2, blueprint: "service", blueprintTitle: "Service", identifier: "checkout", title: "Checkout", findings: 0 },
        ],
        edges: [
          { sourceId: "service|checkout", targetId: "_team|platform", relation: "$team", hierarchies: [], ownership: true },
        ],
      };
      mockGraph(mockFetch, graph);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);

      fireEvent.click(screen.getByTestId("context:service|checkout"));
      const checkoutMenu = await screen.findByRole("menu", { name: "Actions for Checkout" });
      expect(within(checkoutMenu).queryByRole("menuitem", { name: "Owned by this team" })).not.toBeInTheDocument();

      fireEvent.click(screen.getByTestId("context:_team|platform"));
      const menu = await screen.findByRole("menu", { name: "Actions for Platform" });
      await user.click(within(menu).getByRole("menuitem", { name: "Owned by this team" }));

      const expected = ownedByQuery("platform");
      await waitFor(() => expect(lastGraphQuery(mockFetch)).toBe(expected));
      expect(screen.getByRole("textbox", { name: "Entity query" })).toHaveValue(expected);
    });

    test("an empty hierarchies dictionary omits the Ancestors/Descendants items", async () => {
      mockGraph(mockFetch, GRAPH, 200, { mode: "auto", positions: {} }, []);
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      fireEvent.click(screen.getByTestId("context:service|checkout"));

      const menu = await screen.findByRole("menu", { name: "Actions for Checkout" });
      expect(within(menu).queryByRole("menuitem", { name: /Ancestors in/ })).not.toBeInTheDocument();
      expect(within(menu).queryByRole("menuitem", { name: /Descendants in/ })).not.toBeInTheDocument();
    });
  });
});
