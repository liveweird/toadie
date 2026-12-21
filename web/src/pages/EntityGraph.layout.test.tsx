import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor } from "@testing-library/react";
import { jsonResponse } from "../test/http";
import { blueprintResponse } from "../test/fixtures";
import { fitViewCalls } from "../test/reactFlowStub";
import { FakeWorker } from "../test/fakeWorker";

// React Flow needs real DOM measurement happy-dom can't give — the shared stub (see
// EntityGraph.test.tsx). The pure shaping is covered by its own unit tests.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The query bar's CodeMirror editor is covered by its own tests; a plain textarea stands in.
vi.mock("../components/QueryEditor", () => ({
  default: ({ value, onChange, ariaLabel }: { value: string; onChange: (value: string) => void; ariaLabel: string }) => (
    <textarea aria-label={ariaLabel} value={value} onChange={(e) => onChange(e.target.value)} />
  ),
}));

// The dagre half of the layout is spied so the tests can pin WHAT re-runs it: only structural
// inputs (graph, chips, fold, hierarchy, Focus) — never the layout document, the blueprint
// registry's tiers, or other decoration.
vi.mock("../utils/graphLayout", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../utils/graphLayout")>();
  return { ...actual, layoutPositions: vi.fn(actual.layoutPositions) };
});

import { layoutPositions } from "../utils/graphLayout";
import { GRAPH, layoutPuts, mockGraph, renderPage, setReviewOverlay, TOKEN_KEY, type FetchMock } from "../test/entityGraphPage";

// The Entity graph's layout pipeline: what re-runs dagre, the worker round trip, and the
// large-graph gate (EntityGraph.test.tsx holds the page's other behaviour).
describe("EntityGraph layout", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem("toadie.auth.userId", "9");
    fitViewCalls.length = 0;
    vi.mocked(layoutPositions).mockClear();
    setReviewOverlay(null);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  describe("the layout re-runs only on structural inputs", () => {
    const layoutRuns = () => vi.mocked(layoutPositions).mock.calls.length;
    const flush = () => act(async () => {});

    /** Holds the GETs of the URLs [matching] until the returned release is called. */
    function holdGets(matching: (url: string) => boolean): () => void {
      let release!: () => void;
      const gate = new Promise<void>((resolve) => {
        release = resolve;
      });
      const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        matching(url) && init?.method !== "PUT" ? gate.then(() => base(url, init)) : base(url, init),
      );
      return release;
    }

    test("the layout document arriving after the graph does not re-run it", async () => {
      mockGraph(mockFetch);
      const release = holdGets((url) => url === "/api/v1/users/9/entity-graph-layout");
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();
      expect(before).toBeGreaterThan(0);
      expect(screen.getByRole("radio", { name: "Manual" })).toBeDisabled();

      release();
      await waitFor(() => expect(screen.getByRole("radio", { name: "Manual" })).toBeEnabled());
      await flush();
      expect(layoutRuns()).toBe(before);
    });

    test("a late blueprint registry (tier dots only) does not re-run it", async () => {
      mockGraph(mockFetch, GRAPH, 200, undefined, undefined, [], [
        blueprintResponse({ id: 1, identifier: "team", title: "Team", tiers: { blueprint: 1 } }),
        blueprintResponse({ id: 2, identifier: "service", title: "Service", tiers: { blueprint: 2 } }),
      ]);
      const release = holdGets((url) => url.startsWith("/api/v1/blueprints"));
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();

      release();
      await waitFor(() =>
        expect(mockFetch.mock.calls.some(([url]) => String(url).startsWith("/api/v1/blueprints"))).toBe(true),
      );
      await flush();
      await flush();
      expect(layoutRuns()).toBe(before);
    });

    test("the review overlay arriving late stamps the nodes without laying out, fitting or remounting", async () => {
      setReviewOverlay({ generatedAt: 1, due: [2], overdue: [1] });
      mockGraph(mockFetch);
      const release = holdGets((url) => url === "/api/v1/entities/review-status");
      renderPage();

      const checkout = await screen.findByTestId("node:service|checkout");
      await flush();
      expect(checkout).not.toHaveAttribute("data-review");
      const layouts = layoutRuns();
      const fits = fitViewCalls.length;

      release();
      await waitFor(() => expect(checkout).toHaveAttribute("data-review", "DUE"));
      expect(screen.getByTestId("node:team|platform")).toHaveAttribute("data-review", "OVERDUE");
      // A current entity carries no status, and the very same elements stay mounted.
      expect(screen.getByTestId("node:service|solo")).not.toHaveAttribute("data-review");
      expect(screen.getByTestId("node:service|checkout")).toBe(checkout);
      await flush();
      expect(layoutRuns()).toBe(layouts);
      expect(fitViewCalls).toHaveLength(fits);
      expect(mockFetch.mock.calls.filter(([url]) => url === "/api/v1/entities/review-status")).toHaveLength(1);
    });

    test("a canvas rebuilt after the overlay is known (a late graph, then manual mode) keeps its stamps", async () => {
      setReviewOverlay({ generatedAt: 1, due: [2], overdue: [1] });
      mockGraph(mockFetch);
      const release = holdGets((url) => url.startsWith("/api/v1/entities/graph"));
      const user = userEvent.setup();
      renderPage();
      await waitFor(() =>
        expect(mockFetch.mock.calls.some(([url]) => url === "/api/v1/entities/review-status")).toBe(true),
      );
      await flush();

      release();
      expect(await screen.findByTestId("node:service|checkout")).toHaveAttribute("data-review", "DUE");
      await waitFor(() => expect(screen.getByRole("radio", { name: "Manual" })).toBeEnabled());
      await user.click(screen.getByRole("radio", { name: "Manual" }));
      await waitFor(() => expect(screen.getByRole("radio", { name: "Manual" })).toBeChecked());
      expect(screen.getByTestId("node:service|checkout")).toHaveAttribute("data-review", "DUE");
      expect(screen.getByTestId("node:team|platform")).toHaveAttribute("data-review", "OVERDUE");
    });

    test("a failed review overlay leaves the graph drawn and unstamped", async () => {
      mockGraph(mockFetch);
      renderPage();

      const checkout = await screen.findByTestId("node:service|checkout");
      await waitFor(() =>
        expect(mockFetch.mock.calls.some(([url]) => url === "/api/v1/entities/review-status")).toBe(true),
      );
      await flush();
      expect(checkout).not.toHaveAttribute("data-review");
    });

    test("changing frame visibility repaints without laying out or fitting the canvas", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      const platform = await screen.findByTestId("node:team|platform");
      await waitFor(() => expect(platform).toHaveAttribute("data-frame-root", "true"));
      await flush();
      const layouts = layoutRuns();
      const fits = fitViewCalls.length;

      await user.click(screen.getByRole("button", { name: /^Frame levels/ }));
      await user.click(screen.getByRole("checkbox", { name: "Team" }));
      expect(platform).toHaveAttribute("data-frame-root", "false");
      expect(screen.getByRole("button", { name: "Collapse platform" })).toBeEnabled();
      await flush();
      expect(layoutRuns()).toBe(layouts);
      expect(fitViewCalls).toHaveLength(fits);
    });

    test("a relation chip toggle re-runs it", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByRole("button", { name: /^Visibility/ }));
      await user.click(screen.getByRole("checkbox", { name: "peer" }));
      expect(layoutRuns()).toBeGreaterThan(before);
    });

    test("a fold toggle re-runs it", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByRole("button", { name: "Collapse platform" }));
      await waitFor(() => expect(layoutRuns()).toBeGreaterThan(before));
    });

    test("a hierarchy pick re-runs it", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByLabelText("Hierarchy", { selector: "input" }));
      await user.click(await screen.findByRole("option", { name: "cost-center" }));
      await waitFor(() => expect(layoutRuns()).toBeGreaterThan(before));
    });

    test("a Focus change re-runs it", async () => {
      localStorage.setItem("toadie.viewSettings.entityGraph.filter.focusTier", "1");
      mockGraph(mockFetch, GRAPH, 200, undefined, undefined, [], [
        blueprintResponse({ id: 1, identifier: "team", title: "Team", tiers: { blueprint: 1 } }),
        blueprintResponse({
          id: 2,
          identifier: "service",
          title: "Service",
          tiers: { blueprint: 1, relations: { peer: 1, team: 2 } },
        }),
      ]);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/checkout \[service\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByRole("button", { name: /^Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Focus" }));
      await user.click(await screen.findByRole("option", { name: "Tiers 1–2" }));
      await waitFor(() => expect(layoutRuns()).toBeGreaterThan(before));
    });
  });

  describe("the layout worker", () => {
    beforeEach(() => {
      FakeWorker.reset();
      vi.stubGlobal("Worker", FakeWorker);
    });

    /** Answers whatever the page has posted so far, until the canvas is up. */
    async function answerUntilDrawn() {
      await waitFor(() => {
        act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
        expect(screen.getByTestId("flow")).toBeInTheDocument();
      });
    }

    test("shows a named 'Laying out' status instead of the canvas until the worker answers", async () => {
      mockGraph(mockFetch);
      renderPage();

      const status = await screen.findByText("Laying out the graph…");
      expect(status).toHaveAttribute("role", "status");
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
      expect(screen.queryByText(/nothing to render/i)).not.toBeInTheDocument();

      await answerUntilDrawn();
      expect(await screen.findByText(/checkout \[service\]/)).toBeInTheDocument();
      expect(screen.queryByText("Laying out the graph…")).not.toBeInTheDocument();
    });

    test("keeps the previous canvas while a newer layout computes, then swaps it in and re-fits", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      await answerUntilDrawn();
      await screen.findByText(/checkout \[service\]/);

      await user.click(screen.getByRole("button", { name: "Collapse platform" }));

      // The new layout is pending (unanswered): the old nodes are still on screen, with no
      // spinner in their place.
      expect(screen.getByText(/checkout \[service\]/)).toBeInTheDocument();
      expect(screen.queryByText("Laying out the graph…")).not.toBeInTheDocument();

      fitViewCalls.length = 0;
      act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
      await waitFor(() => expect(screen.queryByText(/checkout \[service\]/)).not.toBeInTheDocument());
      // The fit follows the new node set reaching the canvas, not the request being posted.
      await waitFor(() => expect(fitViewCalls.at(-1)).toEqual(["service|solo", "team|platform"]));
    });

    test("disables stale fold controls while clearing zoom restores the saved canvas", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      await answerUntilDrawn();
      await screen.findByText(/checkout \[service\]/);

      await user.click(screen.getByRole("combobox", { name: "Zoom to level" }));
      await user.click(await screen.findByRole("option", { name: "Team" }));
      act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
      const expand = await screen.findByRole("button", { name: "Expand platform, 1 hidden" });
      expect(expand).toBeEnabled();

      await user.click(screen.getByLabelText("Clear zoom", { selector: "button" }));
      await waitFor(() => expect(expand).toBeDisabled());
      await user.click(expand);
      expect(layoutPuts(mockFetch)).toEqual([]);

      act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
      expect(await screen.findByRole("button", { name: "Collapse platform" })).toBeEnabled();
    });

    test("a failed layout shows the narrowing hint with a retry that resubmits", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Laying out the graph…");
      await waitFor(() => expect(FakeWorker.instances.at(-1)?.posted.length).toBeGreaterThan(0));
      const worker = FakeWorker.instances.at(-1)!;
      act(() => worker.reply({ id: worker.posted[0].id, error: "boom" }));

      expect(await screen.findByText("The graph could not be laid out")).toBeInTheDocument();
      expect(screen.getByText(/Change the filters or the visibility pills/)).toBeInTheDocument();
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Try again" }));
      await answerUntilDrawn();
      expect(await screen.findByText(/checkout \[service\]/)).toBeInTheDocument();
    });
  });

  describe("the large-graph gate", () => {
    /** Two roots (`alpha`, `beta`) and `total - 2` services split between them. */
    function bigGraph(total: number) {
      const roots = ["alpha", "beta"];
      const leaves = total - roots.length;
      return {
        nodes: [
          ...roots.map((id, i) => ({
            id: `team|${id}`, entityId: i + 1, blueprint: "team", blueprintTitle: "Team", identifier: id, title: id, findings: 0,
          })),
          ...Array.from({ length: leaves }, (_, i) => ({
            id: `service|s${i}`, entityId: 100 + i, blueprint: "service", blueprintTitle: "Service", identifier: `s${i}`, title: `S${i}`, findings: 0,
          })),
        ],
        edges: Array.from({ length: leaves }, (_, i) => ({
          sourceId: `service|s${i}`, targetId: `team|${roots[i % 2]}`, relation: "team", hierarchies: ["composition"],
        })),
      };
    }
    const faces = (blueprint: string) => screen.queryAllByText(new RegExp(String.raw`\[${blueprint}\]`)).length;
    const panel = () => screen.findByRole("region", { name: "Large graph" });

    test("a graph over 300 nodes opens on the top-level overlay: only the roots are laid out, nothing is saved", async () => {
      mockGraph(mockFetch, bigGraph(301));
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      expect(faces("service")).toBe(0);
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.getByText("Top level")).toBeInTheDocument();
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "2");
      // dagre never saw the 301-node graph, and the overlay is not written to the layout document.
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length === 2)).toBe(true);
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("a zoom that opens more than 300 nodes waits for consent and can return to the saved fold", async () => {
      mockGraph(mockFetch, bigGraph(301), 200, {
        mode: "auto", positions: {}, collapsed: ["team|alpha", "team|beta"],
      });
      const user = userEvent.setup();
      renderPage();

      await screen.findByRole("button", { name: /^Expand alpha/ });
      await user.click(await screen.findByRole("combobox", { name: "Zoom to level" }));
      await user.click(await screen.findByRole("option", { name: "Team › Service" }));
      expect(await panel()).toHaveTextContent("Nodes: 301, relations: 299");
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length <= 300)).toBe(true);

      await user.click(screen.getByRole("button", { name: "Show everything" }));
      await waitFor(() => expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "301"));
      expect(new Set(vi.mocked(layoutPositions).mock.calls.at(-1)?.[0].nodes.map((node) => node.cluster)).size).toBe(1);
      await user.click(screen.getByLabelText("Clear zoom", { selector: "button" }));
      await screen.findByRole("button", { name: /^Expand alpha/ });
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "2");
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("a graph whose top level is still over 300 nodes keeps the panel: no layout, no canvas, no empty state", async () => {
      // 301 teams with one service each: 602 nodes, and the top level still draws 301.
      const teams = Array.from({ length: 301 }, (_, i) => `t${i}`);
      mockGraph(mockFetch, {
        nodes: [
          ...teams.map((id, i) => ({
            id: `team|${id}`, entityId: i + 1, blueprint: "team", blueprintTitle: "Team", identifier: id, title: id, findings: 0,
          })),
          ...teams.map((id, i) => ({
            id: `service|s-${id}`, entityId: 1000 + i, blueprint: "service", blueprintTitle: "Service", identifier: `s-${id}`, title: `S-${id}`, findings: 0,
          })),
        ],
        edges: teams.map((id) => ({
          sourceId: `service|s-${id}`, targetId: `team|${id}`, relation: "team", hierarchies: ["composition"],
        })),
      });
      renderPage();

      expect(await panel()).toHaveTextContent("Nodes: 602, relations: 301");
      expect(screen.getByRole("button", { name: "Show top level" })).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Show everything" })).toBeInTheDocument();
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
      expect(screen.queryByText(/nothing to render/i)).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();
    });

    test("exactly 300 nodes lay out as usual, with the 0.05 zoom floor", async () => {
      mockGraph(mockFetch, bigGraph(300));
      renderPage();

      await waitFor(() => expect(faces("service")).toBe(298));
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      // At the limit (not over it) every node is mounted.
      expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "false");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "300");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-min-zoom", "0.05");
    });

    test("expanding a root edits the overlay locally: no PUT of the layout document", async () => {
      mockGraph(mockFetch, bigGraph(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      await user.click(screen.getByRole("button", { name: "Expand alpha, 150 hidden" }));
      await waitFor(() => expect(faces("service")).toBe(150));
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("leaving the top-level view with its badge brings the panel, and Show top level returns", async () => {
      mockGraph(mockFetch, bigGraph(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));

      expect(await panel()).toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);

      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(faces("team")).toBe(2));
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
    });

    test("Expand all leaves the overlay too, and the panel returns", async () => {
      mockGraph(mockFetch, bigGraph(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      await user.click(screen.getByRole("button", { name: "Expand all" }));

      expect(await panel()).toBeInTheDocument();
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("Expand all on the default overlay only leaves it: the saved fold is neither cleared nor PUT", async () => {
      // 700 nodes; the saved fold hides beta's 349 services (351 left, still over 300), so the
      // top level (two teams) opens by default.
      mockGraph(mockFetch, bigGraph(700), 200, { mode: "auto", positions: {}, collapsed: ["team|beta"] });
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      expect(screen.getByText("Top level")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Expand all" }));

      expect(await panel()).toHaveTextContent("Nodes: 351");
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("a saved fold arriving late never flashes the default overlay or lays it out", async () => {
      // The layout GET is held: the fold it carries brings 301 nodes down to 151.
      let release: (value: Response) => void = () => {};
      mockGraph(mockFetch, bigGraph(301));
      const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        url === "/api/v1/users/9/entity-graph-layout" && init?.method !== "PUT"
          ? new Promise<Response>((resolve) => {
              release = resolve;
            })
          : base(url, init),
      );
      renderPage();

      expect(await panel()).toHaveTextContent("Nodes: 301");
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();

      act(() => release(jsonResponse(200, { mode: "auto", positions: {}, collapsed: ["team|alpha"] })));
      await waitFor(() => expect(faces("team") + faces("service")).toBe(151));
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length === 151)).toBe(true);
    });

    test("an expand over the limit offers Show top level again, and it returns to the roots", async () => {
      mockGraph(mockFetch, bigGraph(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      await user.click(screen.getByRole("button", { name: "Expand alpha, 150 hidden" }));
      await waitFor(() => expect(faces("service")).toBe(150));
      await user.click(screen.getByRole("button", { name: "Expand beta, 149 hidden" }));
      expect(await panel()).toHaveTextContent("Nodes: 301");
      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(faces("team")).toBe(2));
      expect(faces("service")).toBe(0);
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("Show everything, reached through the panel, draws all of it with dagre's crossing heuristic switched off", async () => {
      mockGraph(mockFetch, bigGraph(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(faces("team")).toBe(2));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      await user.click(await screen.findByRole("button", { name: "Show everything" }));

      await waitFor(() => expect(faces("service")).toBe(299));
      expect(faces("team")).toBe(2);
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      const request = vi.mocked(layoutPositions).mock.calls.at(-1)?.[0];
      expect(request?.options).toEqual({ ranker: "tight-tree", disableOptimalOrderHeuristic: true });
      // Above the gate only the hierarchy tree reaches the layout: one cluster, all 299 hierarchy edges.
      expect(new Set(request?.nodes.map((n) => n.cluster)).size).toBe(1);
      expect(request?.edges).toHaveLength(299);
      expect(screen.getAllByTestId(/^edge:/)).toHaveLength(299);
      // Only a canvas that needed the gate mounts just what is in view.
      expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "true");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "301");
    });

    test("a flat graph whose blueprints each hold one node has nothing to group: the panel, and only Show everything", async () => {
      // 301 nodes, no hierarchy, every one of a different blueprint: no group would hold two.
      mockGraph(mockFetch, {
        nodes: Array.from({ length: 301 }, (_, i) => ({
          id: `bp${i}|n`, entityId: i + 1, blueprint: `bp${i}`, blueprintTitle: `Bp${i}`, identifier: "n", title: "N", findings: 0,
        })),
        edges: [],
      });
      renderPage();

      await panel();
      expect(screen.queryByRole("button", { name: "Show top level" })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Show everything" })).toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();
    });
  });

  describe("group roots for flat entities (2.51.0)", () => {
    const BPS = ["team", "service", "user", "app"].map((identifier, i) =>
      blueprintResponse({ id: i + 1, identifier, title: identifier[0].toUpperCase() + identifier.slice(1) }),
    );
    const entity = (blueprint: string, identifier: string, entityId: number) => ({
      id: `${blueprint}|${identifier}`,
      entityId,
      blueprint,
      blueprintTitle: blueprint[0].toUpperCase() + blueprint.slice(1),
      identifier,
      title: identifier,
      findings: 0,
    });
    /** One team with three services under it, plus 150 flat users and 160 flat apps (314 nodes). */
    function flatWorkspace() {
      const services = ["s0", "s1", "s2"].map((id, i) => entity("service", id, 10 + i));
      const users = Array.from({ length: 150 }, (_, i) => entity("user", `u${i}`, 100 + i));
      const apps = Array.from({ length: 160 }, (_, i) => entity("app", `a${i}`, 300 + i));
      return {
        nodes: [entity("team", "alpha", 1), ...services, ...users, ...apps],
        edges: [
          ...services.map((s) => ({ sourceId: s.id, targetId: "team|alpha", relation: "team", hierarchies: ["composition"] })),
          // A relation and an ownership edge of flat users: not hierarchy, still drawn.
          { sourceId: "user|u0", targetId: "team|alpha", relation: "owner", hierarchies: [] },
          { sourceId: "user|u1", targetId: "team|alpha", relation: "$team", hierarchies: [], ownership: true },
        ],
      };
    }
    const open = () => mockGraph(mockFetch, flatWorkspace(), 200, undefined, undefined, [], BPS);
    const flow = () => screen.getByTestId("flow");
    const panel = () => screen.findByRole("region", { name: "Large graph" });

    test("opens on the top level: the team and one group per blueprint, no panel, nothing saved", async () => {
      open();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.getByText("Top level")).toBeInTheDocument();
      expect(screen.getByTestId("node:group:user")).toHaveAttribute("data-node-type", "entityGroup");
      expect(screen.getByTestId("node:group:app")).toHaveAttribute("data-node-type", "entityGroup");
      expect(screen.getByTestId("node:group:user")).toHaveAttribute("data-frame-root", "false");
      expect(screen.getByTestId("node:group:app")).toHaveAttribute("data-frame-root", "false");
      expect(screen.getByTestId("node:team|alpha")).toHaveAttribute("data-node-type", "entity");
      expect(screen.getByTestId("node:team|alpha")).toHaveAttribute("data-frame-root", "false");
      // dagre never saw the 314 nodes, and the groups are not written to the layout document.
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length === 3)).toBe(true);
      expect(layoutPuts(mockFetch)).toEqual([]);
      // The flat users' relation is redrawn onto their group (a folded, dashed edge).
      expect(screen.getByTestId("edge:group:user->team|alpha:owner")).toHaveAttribute("data-dash", "6 4");
    });

    test("a group is not draggable, not a link and has no context menu", async () => {
      open();
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      expect(screen.getByTestId("node:group:user")).toHaveAttribute("data-node-draggable", "false");
      await user.click(screen.getByRole("button", { name: /^group:user/ }));
      await user.click(screen.getByTestId("context:group:user"));
      expect(screen.queryByTestId("probe")).not.toBeInTheDocument();
      expect(screen.queryByRole("menu")).not.toBeInTheDocument();

      // A real entity still opens its page.
      await user.click(screen.getByRole("button", { name: /^alpha/ }));
      expect(await screen.findByTestId("probe")).toHaveTextContent("/entities/team/alpha");
    });

    test("a Manual-mode drag never persists a group's position", async () => {
      mockGraph(mockFetch, flatWorkspace(), 200, { mode: "manual", positions: {} }, undefined, [], BPS);
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      await user.click(await screen.findByTestId("drag:group:user"));
      await user.click(screen.getByTestId("drag:team|alpha"));
      await waitFor(() => expect(layoutPuts(mockFetch).length).toBeGreaterThan(0));
      for (const put of layoutPuts(mockFetch) as { positions: Record<string, unknown>; collapsed?: string[] }[]) {
        expect(Object.keys(put.positions)).not.toContain("group:user");
        expect(put.collapsed ?? []).not.toContain("group:user");
      }
    });

    test("expanding a group edits the overlay locally and draws its members", async () => {
      open();
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      await user.click(screen.getByRole("button", { name: "Expand group:user, 150 hidden" }));
      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "153"));
      expect(screen.getByRole("button", { name: /^u0 \[user\]/ })).toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);

      // Expanding the second one pushes the canvas over the limit: the panel, and a way back.
      await user.click(screen.getByRole("button", { name: "Expand group:app, 160 hidden" }));
      expect(await panel()).toHaveTextContent("Nodes: 313");
      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
    });

    test("entities of a blueprint named like a group id stay ordinary nodes: clickable, draggable, entity-typed", async () => {
      // A blueprint identifier may contain `:` — `group:squad` gives node ids `group:squad|alice`.
      mockGraph(mockFetch, {
        nodes: [{ ...entity("group:squad", "alice", 1), id: "group:squad|alice" }],
        edges: [],
      }, 200, undefined, undefined, [], BPS);
      const user = userEvent.setup();
      renderPage();

      const node = await screen.findByTestId("node:group:squad|alice");
      expect(node).toHaveAttribute("data-node-type", "entity");
      expect(node).not.toHaveAttribute("data-node-draggable", "false");
      await user.click(screen.getByRole("button", { name: /^alice/ }));
      expect(await screen.findByTestId("probe")).toBeInTheDocument();
    });

    test("a group left on screen after the overlay resets cannot be toggled, and never reaches the saved fold", async () => {
      FakeWorker.reset();
      vi.stubGlobal("Worker", FakeWorker);
      open();
      const full = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
      // A search narrows the graph to the team alone (under the limit: the overlay resets).
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        url.startsWith("/api/v1/entities/graph") && url.includes("q=alpha")
          ? Promise.resolve(jsonResponse(200, { nodes: [entity("team", "alpha", 1)], edges: [] }))
          : full(url, init),
      );
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => {
        act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
        expect(flow()).toHaveAttribute("data-drawn-nodes", "3");
      });
      expect(screen.getByRole("button", { name: "Expand group:user, 150 hidden" })).toBeEnabled();

      await user.click(screen.getByRole("button", { name: /^Filters/ }));
      await user.type(screen.getByRole("textbox", { name: "Search" }), "alpha");
      // The new layout (one node, no overlay) is never answered: the old canvas stays on screen.
      await waitFor(() => expect(screen.queryByText("Top level")).not.toBeInTheDocument());
      const toggle = screen.getByRole("button", { name: "Expand group:user, 150 hidden" });
      expect(toggle).toBeDisabled();
      await user.click(toggle);
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("Show everything lays out the hierarchy tree only: one cluster, the frame tree's edges, its frames, every edge drawn", async () => {
      open();
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      await user.click(await screen.findByRole("button", { name: "Show everything" }));

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "314"));
      const request = vi.mocked(layoutPositions).mock.calls.at(-1)?.[0];
      expect(request?.nodes).toHaveLength(314);
      expect(new Set(request?.nodes.map((n) => n.cluster)).size).toBe(1);
      expect(request?.edges).toEqual(
        ["s0", "s1", "s2"].map((id) => ({ sourceId: `service|${id}`, targetId: "team|alpha" })),
      );
      // Framed since 2.86.0: the team owning the services is sent framed, the rest is not.
      expect(request?.nodes.filter((n) => n.framed).map((n) => n.id)).toEqual(["team|alpha"]);
      // Every relation and ownership edge is still drawn, though dagre never saw them.
      expect(screen.getByTestId("edge:user|u0->team|alpha:owner")).toBeInTheDocument();
      expect(screen.getByTestId("edge:user|u1->team|alpha:$team")).toBeInTheDocument();
      expect(screen.getAllByTestId(/^edge:/)).toHaveLength(5);
      // No blueprint frames: the layout was not clustered (the stub renders a frame as its label).
      expect(screen.queryByText("Service")).not.toBeInTheDocument();
      expect(screen.queryByText("User")).not.toBeInTheDocument();
      // The real nodes only, none of the groups; the team is the one hierarchy frame's root.
      expect(screen.queryByTestId("node:group:user")).not.toBeInTheDocument();
      expect(screen.getByTestId("node:team|alpha")).toHaveAttribute("data-frame-root", "true");
    });

    test("a Show everything layout that still throws says the graph is too large: same title, no Retry, a way back", async () => {
      open();
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      vi.mocked(layoutPositions).mockImplementationOnce(() => {
        throw new RangeError("Maximum call stack size exceeded");
      });
      await user.click(await screen.findByRole("button", { name: "Show everything" }));

      // The title the capacity probe matches stays; the Retry the generic failure offers does not.
      expect(await screen.findByText("The graph could not be laid out")).toBeInTheDocument();
      expect(screen.getByText(/too large to lay out/)).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Try again" })).not.toBeInTheDocument();
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(flow()).toHaveAttribute("data-drawn-nodes", "3"));
      expect(screen.getByText("Top level")).toBeInTheDocument();
    });
  });

  test("a 400 on saving the layout names the cap and keeps Retry", async () => {
    mockGraph(mockFetch);
    const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
    mockFetch.mockImplementation((url: string, init?: RequestInit) =>
      url === "/api/v1/users/9/entity-graph-layout" && init?.method === "PUT"
        ? Promise.resolve(jsonResponse(400, { title: "Bad Request", status: 400 }))
        : base(url, init),
    );
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/checkout \[service\]/);
    await user.click(screen.getByRole("radio", { name: "Manual" }));

    expect(await screen.findByText("Failed to save the layout")).toBeInTheDocument();
    expect(screen.getByText(/Too many saved positions or collapsed nodes/)).toBeInTheDocument();
    expect(screen.queryByText("Save failed (400)")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Retry saving layout" })).toBeInTheDocument();
  });
});
