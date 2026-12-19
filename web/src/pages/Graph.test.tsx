import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";
import { fitViewCalls } from "../test/reactFlowStub";
import { FakeWorker } from "../test/fakeWorker";

// React Flow needs real DOM measurement (ResizeObserver, bounding boxes) that happy-dom can't
// give — the canvas is stubbed to a list of node buttons (src/test/reactFlowStub.tsx, shared
// with the Entity graph page's test); the real rendering is e2e's job. The pure shaping
// (filterGraph/layoutGraph) is covered in graphLayout.test.ts.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The dagre half of the layout is spied so the tests can pin WHAT re-runs it: only structural
// inputs (graph, relation chips, fold) — never the layout document arriving or other decoration.
vi.mock("../utils/graphLayout", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../utils/graphLayout")>();
  return { ...actual, layoutPositions: vi.fn(actual.layoutPositions) };
});

import Graph from "./Graph";
import { layoutPositions } from "../utils/graphLayout";

const TOKEN_KEY = "toadie.auth.token";

type FetchMock = ReturnType<typeof vi.fn>;

const GRAPH = {
  nodes: [
    { id: "component:default/a", kind: "component", namespace: "default", name: "svc-a", title: null, fileId: 7, status: "STORED" },
    { id: "component:default/ghost", kind: "component", namespace: "default", name: "ghost", title: null, fileId: null, status: "MISSING" },
    { id: "group:default/team-x", kind: "group", namespace: "default", name: "team-x", title: null, fileId: null, status: "MISSING" },
  ],
  edges: [
    { sourceId: "component:default/a", targetId: "component:default/ghost", field: "spec.dependsOn" },
    { sourceId: "component:default/a", targetId: "group:default/team-x", field: "spec.owner" },
  ],
};

// The namespace filter combo loads its options from the namespaces dictionary.
const NAMESPACE_ENTRIES = {
  items: [
    { id: 1, value: "default", isDefault: true },
    { id: 2, value: "team-a", isDefault: false },
  ],
};

// A System with two components that both depend on one Resource — the fold fixture.
const SHOP = "system:default/shop";
const DB = "resource:default/db";
const FOLD_GRAPH = {
  nodes: [
    { id: SHOP, kind: "system", namespace: "default", name: "shop", title: null, fileId: 20, status: "STORED" },
    { id: "component:default/a", kind: "component", namespace: "default", name: "svc-a", title: null, fileId: 7, status: "STORED" },
    { id: "component:default/b", kind: "component", namespace: "default", name: "svc-b", title: null, fileId: 8, status: "STORED" },
    { id: DB, kind: "resource", namespace: "default", name: "db", title: null, fileId: 30, status: "STORED" },
  ],
  edges: [
    { sourceId: "component:default/a", targetId: SHOP, field: "spec.system" },
    { sourceId: "component:default/b", targetId: SHOP, field: "spec.system" },
    { sourceId: "component:default/a", targetId: DB, field: "spec.dependsOn" },
    { sourceId: "component:default/b", targetId: DB, field: "spec.dependsOn" },
  ],
};

function mockGraph(
  mockFetch: FetchMock,
  body: unknown = GRAPH,
  status = 200,
  layout: unknown = { mode: "auto", positions: {} },
) {
  mockFetch.mockImplementation((url: string, init?: RequestInit) => {
    if (url.startsWith("/api/v1/dictionaries/namespaces"))
      return Promise.resolve(jsonResponse(200, NAMESPACE_ENTRIES));
    if (url === "/api/v1/users/9/graph-layout") {
      return init?.method === "PUT"
        ? Promise.resolve(new Response(null, { status: 204 }))
        : Promise.resolve(jsonResponse(200, layout));
    }
    return url.startsWith("/api/v1/files/graph")
      ? Promise.resolve(jsonResponse(status, body))
      : Promise.resolve(jsonResponse(404, {}));
  });
}

/** Every layout PUT's parsed body, in call order. */
function layoutPuts(mockFetch: FetchMock): unknown[] {
  return mockFetch.mock.calls
    .filter(
      ([url, init]) =>
        url === "/api/v1/users/9/graph-layout" && (init as RequestInit | undefined)?.method === "PUT",
    )
    .map(([, init]) => JSON.parse((init as RequestInit).body as string));
}

function PathProbe() {
  const location = useLocation();
  return <div data-testid="probe">{location.pathname}</div>;
}

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/graph" element={<Graph />} />
      <Route path="/files/:id/edit" element={<PathProbe />} />
    </Routes>,
    { route: "/graph" },
  );
}

describe("Graph page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    // The layout document is loaded and saved per user — the mock serves user 9.
    localStorage.setItem("toadie.auth.userId", "9");
    fitViewCalls.length = 0;
    vi.mocked(layoutPositions).mockClear();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("renders the graph's nodes with their statuses", async () => {
    mockGraph(mockFetch);
    renderPage();

    expect(await screen.findByText(/svc-a \[STORED\]/)).toBeInTheDocument();
    expect(screen.getByText(/ghost \[MISSING\]/)).toBeInTheDocument();
    expect(screen.getByText(/team-x \[MISSING\]/)).toBeInTheDocument();
  });

  test("the namespace filter refetches with namespace=", async () => {
    mockGraph(mockFetch);
    renderPage();

    await screen.findByText(/svc-a/);
    // The filter set lives behind the collapsed FilterPanel now (the Files list's surface).
    fireEvent.click(screen.getByRole("button", { name: /Filters/ }));
    fireEvent.click(screen.getByLabelText("Namespace", { selector: "input" }));
    fireEvent.click(await screen.findByRole("option", { name: "team-a" }));

    await waitFor(() => {
      const called = mockFetch.mock.calls.some(
        ([url]) => typeof url === "string" && url.includes("graph?namespace=team-a"),
      );
      expect(called).toBe(true);
    });
  });

  test("toggling a relation family off prunes its virtual nodes", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/team-x \[MISSING\]/);
    // The kind/relation pills now sit behind the Visibility toggle (2.4.2).
    await user.click(screen.getByRole("button", { name: /^Visibility/ }));
    await user.click(screen.getByRole("checkbox", { name: "Owned by" }));

    expect(screen.queryByText(/team-x/)).not.toBeInTheDocument();
    // The other family's virtual node and the stored node stay.
    expect(screen.getByText(/ghost \[MISSING\]/)).toBeInTheDocument();
    expect(screen.getByText(/svc-a \[STORED\]/)).toBeInTheDocument();
  });

  test("clicking a stored node opens its editor; virtual nodes don't navigate", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await user.click(await screen.findByText(/ghost \[MISSING\]/));
    expect(screen.queryByTestId("probe")).not.toBeInTheDocument();

    await user.click(screen.getByText(/svc-a \[STORED\]/));
    await waitFor(() =>
      expect(screen.getByTestId("probe")).toHaveTextContent("/files/7/edit"),
    );
  });

  test("an empty workspace shows the empty state instead of the canvas", async () => {
    mockGraph(mockFetch, { nodes: [], edges: [] });
    renderPage();

    expect(await screen.findByText(/nothing to render/i)).toBeInTheDocument();
    expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
  });

  test("shows an alert when the graph fails to load", async () => {
    mockGraph(mockFetch, { title: "boom", status: 500 }, 500);
    renderPage();

    expect(await screen.findByText("Failed to load the graph")).toBeInTheDocument();
  });

  test("blocks layout controls while the saved layout is loading", async () => {
    let resolveLayout!: (response: Response) => void;
    const layoutResponse = new Promise<Response>((resolve) => {
      resolveLayout = resolve;
    });
    mockFetch.mockImplementation((url: string, init?: RequestInit) => {
      if (url.startsWith("/api/v1/dictionaries/namespaces"))
        return Promise.resolve(jsonResponse(200, NAMESPACE_ENTRIES));
      if (url === "/api/v1/users/9/graph-layout" && init?.method !== "PUT") return layoutResponse;
      if (url.startsWith("/api/v1/files/graph")) return Promise.resolve(jsonResponse(200, FOLD_GRAPH));
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderPage();

    await screen.findByText(/shop \[STORED\]/);
    // A small graph keeps mounting every node.
    expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "false");
    expect(screen.getByRole("status", { name: "Loading saved layout…" })).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "Manual" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Collapse shop" })).toBeDisabled();
    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "false");

    resolveLayout(jsonResponse(200, { mode: "auto", positions: {}, collapsed: [] }));
    await waitFor(() => expect(screen.getByRole("radio", { name: "Manual" })).toBeEnabled());
  });

  test("shows a safe saved-layout load error and retries only on request", async () => {
    let layoutGets = 0;
    mockFetch.mockImplementation((url: string, init?: RequestInit) => {
      if (url.startsWith("/api/v1/dictionaries/namespaces"))
        return Promise.resolve(jsonResponse(200, NAMESPACE_ENTRIES));
      if (url === "/api/v1/users/9/graph-layout" && init?.method !== "PUT") {
        layoutGets += 1;
        return Promise.resolve(layoutGets === 1
          ? jsonResponse(503, { detail: "secret upstream detail" })
          : jsonResponse(200, { mode: "auto", positions: {}, collapsed: [] }));
      }
      if (url.startsWith("/api/v1/files/graph")) return Promise.resolve(jsonResponse(200, GRAPH));
      return Promise.resolve(jsonResponse(404, {}));
    });
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("Failed to load the saved layout")).toBeInTheDocument();
    expect(screen.getByText("Load failed (503)")).toBeInTheDocument();
    expect(screen.queryByText("secret upstream detail")).not.toBeInTheDocument();
    expect(layoutGets).toBe(1);
    await user.click(screen.getByRole("button", { name: "Retry loading layout" }));
    await waitFor(() => expect(screen.queryByText("Failed to load the saved layout")).not.toBeInTheDocument());
    expect(layoutGets).toBe(2);
  });

  test("switching to Manual persists the mode, enables dragging, and reveals Reset", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "false");
    expect(screen.queryByRole("button", { name: "Reset layout" })).not.toBeInTheDocument();

    await user.click(screen.getByRole("radio", { name: "Manual" }));

    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "true");
    expect(screen.getByRole("button", { name: "Reset layout" })).toBeInTheDocument();
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "manual", positions: {}, collapsed: [] }]),
    );
  });

  test("a drag moves the node, persists the FULL merged map, and never navigates", async () => {
    // The stored map carries an id NOT in the current graph — a save must keep it (merge,
    // never prune to the visible nodes).
    mockGraph(mockFetch, GRAPH, 200, {
      mode: "manual",
      positions: { "component:default/zzz": { x: 1, y: 2 } },
    });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "true");

    await user.click(screen.getByTestId("drag:component:default/a"));

    expect(screen.getByTestId("pos:component:default/a").textContent).toBe("111,222");
    // The click that rode the drag gesture was swallowed — no navigation.
    expect(screen.queryByTestId("probe")).not.toBeInTheDocument();
    await waitFor(
      () =>
        expect(layoutPuts(mockFetch).at(-1)).toEqual({
          mode: "manual",
          positions: {
            "component:default/zzz": { x: 1, y: 2 },
            "component:default/a": { x: 111, y: 222 },
          },
          collapsed: [],
        }),
      { timeout: 2000 },
    );
  });

  test("a multi-select drag persists BOTH nodes' positions in one save", async () => {
    mockGraph(mockFetch, GRAPH, 200, { mode: "manual", positions: {} });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    await user.click(screen.getByTestId("drag-multi"));

    expect(screen.getByTestId("pos:component:default/a").textContent).toBe("11,12");
    expect(screen.getByTestId("pos:component:default/ghost").textContent).toBe("21,22");
    await waitFor(
      () =>
        expect(layoutPuts(mockFetch)).toEqual([
          {
            mode: "manual",
            positions: {
              "component:default/a": { x: 11, y: 12 },
              "component:default/ghost": { x: 21, y: 22 },
            },
            collapsed: [],
          },
        ]),
      { timeout: 2000 },
    );
  });

  test("stored positions apply in manual mode and are ignored back in auto", async () => {
    mockGraph(mockFetch, GRAPH, 200, {
      mode: "manual",
      positions: { "component:default/a": { x: 5, y: 6 } },
    });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    expect(screen.getByTestId("pos:component:default/a").textContent).toBe("5,6");

    await user.click(screen.getByRole("radio", { name: "Auto" }));

    expect(screen.getByTestId("pos:component:default/a").textContent).not.toBe("5,6");
    expect(screen.getByTestId("flow")).toHaveAttribute("data-draggable", "false");
  });

  test("a 400 on saving the layout names the cap and keeps Retry", async () => {
    mockGraph(mockFetch);
    const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
    mockFetch.mockImplementation((url: string, init?: RequestInit) =>
      url === "/api/v1/users/9/graph-layout" && init?.method === "PUT"
        ? Promise.resolve(jsonResponse(400, { title: "Bad Request", status: 400 }))
        : base(url, init),
    );
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    await user.click(screen.getByRole("radio", { name: "Manual" }));

    expect(await screen.findByText("Failed to save the layout")).toBeInTheDocument();
    expect(screen.getByText(/Too many saved positions or collapsed nodes/)).toBeInTheDocument();
    expect(screen.queryByText("Save failed (400)")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Retry saving layout" })).toBeInTheDocument();
  });

  test("Reset layout clears the stored positions and persists the empty map", async () => {
    mockGraph(mockFetch, GRAPH, 200, {
      mode: "manual",
      positions: { "component:default/a": { x: 5, y: 6 } },
    });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a/);
    expect(screen.getByTestId("pos:component:default/a").textContent).toBe("5,6");

    await user.click(screen.getByRole("button", { name: "Reset layout" }));

    expect(screen.getByTestId("pos:component:default/a").textContent).not.toBe("5,6");
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "manual", positions: {}, collapsed: [] }]),
    );
  });

  test("collapsing a System hides its components, folds their relations onto it, and saves at once", async () => {
    mockGraph(mockFetch, FOLD_GRAPH);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a \[STORED\]/);
    // Leaves have nothing to fold; the System and nothing else offers a toggle.
    expect(screen.queryByRole("button", { name: /Collapse svc-a/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Expand all" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Collapse shop" }));

    expect(screen.queryByText(/svc-a/)).not.toBeInTheDocument();
    expect(screen.queryByText(/svc-b/)).not.toBeInTheDocument();
    expect(screen.getByText(/shop \[STORED\]/)).toBeInTheDocument();
    // Both hidden components' dependsOn edges now leave the System as ONE counted edge, and
    // the containment edges are gone with their sources.
    expect(screen.getByTestId(`edge:${SHOP}->${DB}:spec.dependsOn`)).toHaveTextContent("dependsOn ×2");
    expect(screen.queryByTestId("edge:component:default/a->resource:default/db:spec.dependsOn")).not.toBeInTheDocument();
    expect(screen.queryByTestId(`edge:component:default/a->${SHOP}:spec.system`)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Expand shop, 2 hidden" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Expand all" })).toBeInTheDocument();
    // Persisted immediately (not debounced like a drag), as the whole document.
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "auto", positions: {}, collapsed: [SHOP] }]),
    );

    await user.click(screen.getByRole("button", { name: "Expand shop, 2 hidden" }));
    expect(screen.getByText(/svc-a \[STORED\]/)).toBeInTheDocument();
    expect(screen.getByTestId("edge:component:default/a->resource:default/db:spec.dependsOn")).toHaveTextContent("dependsOn");
    await waitFor(() =>
      expect(layoutPuts(mockFetch).at(-1)).toEqual({ mode: "auto", positions: {}, collapsed: [] }),
    );
  });

  test("re-fits the viewport only after the expanded node set has reached React Flow", async () => {
    mockGraph(mockFetch, FOLD_GRAPH);
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/svc-a \[STORED\]/);
    await user.click(screen.getByRole("button", { name: "Collapse shop" }));
    await screen.findByRole("button", { name: "Expand shop, 2 hidden" });

    const callsBeforeExpand = fitViewCalls.length;
    await user.click(screen.getByRole("button", { name: "Expand shop, 2 hidden" }));
    await screen.findByText(/svc-a \[STORED\]/);

    // At least one more fit was requested after the expand…
    await waitFor(() => expect(fitViewCalls.length).toBeGreaterThan(callsBeforeExpand));
    // …and the LAST one recorded the node set AFTER the re-added components reached the stub's
    // `nodes` prop — never the stale, still-collapsed set a fit queued too early would see.
    expect(fitViewCalls.at(-1)).toEqual(
      [SHOP, DB, "component:default/a", "component:default/b"].sort(),
    );
  });

  test("a stored collapsed list applies on mount, and Expand all clears the whole list", async () => {
    // The stored list also carries an id NOT in this graph — Expand all must drop it too
    // (the reset for this dimension), while a mere toggle would have kept it.
    mockGraph(mockFetch, FOLD_GRAPH, 200, {
      mode: "auto",
      positions: {},
      collapsed: [SHOP, "system:default/elsewhere"],
    });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/shop \[STORED\]/);
    expect(screen.queryByText(/svc-a/)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Expand all" }));

    expect(screen.getByText(/svc-a \[STORED\]/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Expand all" })).not.toBeInTheDocument();
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "auto", positions: {}, collapsed: [] }]),
    );
  });

  test("Reset layout and a drag save both carry the collapsed list through", async () => {
    mockGraph(mockFetch, FOLD_GRAPH, 200, { mode: "manual", positions: {}, collapsed: [SHOP] });
    const user = userEvent.setup();
    renderPage();

    await screen.findByText(/shop \[STORED\]/);
    await user.click(screen.getByRole("button", { name: "Reset layout" }));
    await waitFor(() =>
      expect(layoutPuts(mockFetch)).toEqual([{ mode: "manual", positions: {}, collapsed: [SHOP] }]),
    );

    await user.click(screen.getByTestId(`drag:${SHOP}`));
    await waitFor(
      () =>
        expect(layoutPuts(mockFetch).at(-1)).toEqual({
          mode: "manual",
          positions: { [SHOP]: { x: 111, y: 222 } },
          collapsed: [SHOP],
        }),
      { timeout: 2000 },
    );
  });

  describe("the layout re-runs only on structural inputs", () => {
    const layoutRuns = () => vi.mocked(layoutPositions).mock.calls.length;
    const flush = () => act(async () => {});

    test("the layout document arriving after the graph does not re-run it", async () => {
      mockGraph(mockFetch, FOLD_GRAPH);
      let release!: () => void;
      const gate = new Promise<void>((resolve) => {
        release = resolve;
      });
      const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        url === "/api/v1/users/9/graph-layout" && init?.method !== "PUT"
          ? gate.then(() => base(url, init))
          : base(url, init),
      );
      renderPage();

      await screen.findByText(/svc-a \[STORED\]/);
      await flush();
      const before = layoutRuns();
      expect(before).toBeGreaterThan(0);
      expect(screen.getByRole("radio", { name: "Manual" })).toBeDisabled();

      release();
      await waitFor(() => expect(screen.getByRole("radio", { name: "Manual" })).toBeEnabled());
      await flush();
      expect(layoutRuns()).toBe(before);
    });

    test("a relation chip toggle re-runs it", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/team-x \[MISSING\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByRole("button", { name: /^Visibility/ }));
      await user.click(screen.getByRole("checkbox", { name: "Owned by" }));
      expect(layoutRuns()).toBeGreaterThan(before);
    });

    test("a fold toggle re-runs it", async () => {
      mockGraph(mockFetch, FOLD_GRAPH);
      const user = userEvent.setup();
      renderPage();

      await screen.findByText(/svc-a \[STORED\]/);
      await flush();
      const before = layoutRuns();
      await user.click(screen.getByRole("button", { name: "Collapse shop" }));
      await waitFor(() => expect(layoutRuns()).toBeGreaterThan(before));
    });
  });

  describe("the layout worker", () => {
    beforeEach(() => {
      FakeWorker.reset();
      vi.stubGlobal("Worker", FakeWorker);
    });

    test("shows a named 'Laying out' status until the worker answers, then the nodes", async () => {
      mockGraph(mockFetch);
      renderPage();

      const status = await screen.findByText("Laying out the graph…");
      expect(status).toHaveAttribute("role", "status");
      expect(screen.queryByText(/svc-a/)).not.toBeInTheDocument();
      expect(screen.queryByText(/nothing to render/i)).not.toBeInTheDocument();

      await waitFor(() => {
        act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
        expect(screen.getByText(/svc-a \[STORED\]/)).toBeInTheDocument();
      });
    });

    test("an empty graph shows the empty state at once, never the layout status", async () => {
      mockGraph(mockFetch, { nodes: [], edges: [] });
      renderPage();

      expect(await screen.findByText(/nothing to render/i)).toBeInTheDocument();
      expect(screen.queryByText("Laying out the graph…")).not.toBeInTheDocument();
      expect(FakeWorker.instances).toHaveLength(0);
    });

    test("keeps the previous nodes while a newer layout computes", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      await waitFor(() => {
        act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
        expect(screen.getByText(/team-x \[MISSING\]/)).toBeInTheDocument();
      });

      await user.click(screen.getByRole("button", { name: /^Visibility/ }));
      await user.click(screen.getByRole("checkbox", { name: "Owned by" }));

      // Unanswered: the old canvas stays, no spinner replaces it.
      expect(screen.getByText(/team-x \[MISSING\]/)).toBeInTheDocument();
      expect(screen.queryByText("Laying out the graph…")).not.toBeInTheDocument();

      act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
      await waitFor(() => expect(screen.queryByText(/team-x/)).not.toBeInTheDocument());
    });

    test("a worker that fails to load falls back to laying out on the main thread", async () => {
      mockGraph(mockFetch);
      renderPage();
      await screen.findByText("Laying out the graph…");
      await waitFor(() => expect(FakeWorker.instances.at(-1)?.posted.length).toBeGreaterThan(0));
      act(() => FakeWorker.instances.at(-1)!.fail());

      // No error, no waiting out the deadline: the nodes arrive from the synchronous fallback.
      expect(await screen.findByText(/svc-a \[STORED\]/)).toBeInTheDocument();
      expect(screen.queryByText(/The graph (layout did not finish|could not be laid out)/)).not.toBeInTheDocument();
    });

    test("a failed layout offers a retry", async () => {
      mockGraph(mockFetch);
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Laying out the graph…");
      await waitFor(() => expect(FakeWorker.instances.at(-1)?.posted.length).toBeGreaterThan(0));
      const worker = FakeWorker.instances.at(-1)!;
      act(() => worker.reply({ id: worker.posted[0].id, error: "boom" }));

      expect(await screen.findByText("The graph could not be laid out")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Try again" }));
      await waitFor(() => {
        act(() => FakeWorker.instances.forEach((w) => w.answerPending()));
        expect(screen.getByText(/svc-a \[STORED\]/)).toBeInTheDocument();
      });
    });
  });

  describe("the large-graph gate", () => {
    /** Two systems (`sys-a`, `sys-b`) and `total - 2` components split between them. */
    function bigCatalog(total: number) {
      const systems = ["sys-a", "sys-b"];
      const leaves = total - systems.length;
      return {
        nodes: [
          ...systems.map((name, i) => ({
            id: `system:default/${name}`, kind: "system", namespace: "default", name, title: null, fileId: i + 1, status: "STORED",
          })),
          ...Array.from({ length: leaves }, (_, i) => ({
            id: `component:default/c${i}`, kind: "component", namespace: "default", name: `c${i}`, title: null, fileId: 100 + i, status: "STORED",
          })),
        ],
        edges: Array.from({ length: leaves }, (_, i) => ({
          sourceId: `component:default/c${i}`, targetId: `system:default/${systems[i % 2]}`, field: "spec.system",
        })),
      };
    }
    const drawn = () => screen.queryAllByText(/\[STORED\]/).length;
    const panel = () => screen.findByRole("region", { name: "Large graph" });

    test("a graph over 300 nodes opens on the top-level overlay: only the roots are laid out, nothing is saved", async () => {
      mockGraph(mockFetch, bigCatalog(301));
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.getByText("Top level")).toBeInTheDocument();
      // The way to Show everything runs through the badge's clear button, and its tooltip says so.
      expect(screen.getByRole("button", { name: "Leave the top-level view" })).toHaveAttribute(
        "title",
        "Leave the top-level view to show everything",
      );
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "2");
      // dagre never saw the 301-node graph; the overlay is not written to the layout document.
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length === 2)).toBe(true);
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("a graph whose top level is still over 300 nodes keeps the panel: no layout, no canvas, no empty state", async () => {
      // 301 systems with one component each: 602 nodes, and the top level still draws 301.
      const systems = Array.from({ length: 301 }, (_, i) => `sys${i}`);
      mockGraph(mockFetch, {
        nodes: [
          ...systems.map((name, i) => ({
            id: `system:default/${name}`, kind: "system", namespace: "default", name, title: null, fileId: i + 1, status: "STORED",
          })),
          ...systems.map((name, i) => ({
            id: `component:default/c-${name}`, kind: "component", namespace: "default", name: `c-${name}`, title: null, fileId: 1000 + i, status: "STORED",
          })),
        ],
        edges: systems.map((name) => ({
          sourceId: `component:default/c-${name}`, targetId: `system:default/${name}`, field: "spec.system",
        })),
      });
      renderPage();

      expect(await panel()).toHaveTextContent("Nodes: 602, relations: 301");
      expect(screen.getByRole("button", { name: "Show top level" })).toBeInTheDocument();
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
      expect(screen.queryByText(/nothing to render/i)).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();
    });

    test("a graph without a hierarchy keeps the panel and offers only Show everything", async () => {
      const flat = bigCatalog(301);
      flat.edges = [];
      mockGraph(mockFetch, flat);
      renderPage();

      expect(await panel()).toHaveTextContent("Nodes: 301, relations: 0");
      expect(screen.queryByRole("button", { name: "Show top level" })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Show everything" })).toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();
    });

    test("exactly 300 nodes lay out as usual, with the 0.05 zoom floor", async () => {
      mockGraph(mockFetch, bigCatalog(300));
      renderPage();

      await waitFor(() => expect(drawn()).toBe(300));
      expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      // At the limit (not over it) every node is mounted.
      expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "false");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "300");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-min-zoom", "0.05");
    });

    test("toggling the overlay saves nothing; Expand all and the badge's clear bring the panel back", async () => {
      mockGraph(mockFetch, bigCatalog(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      await user.click(screen.getByRole("button", { name: "Expand sys-a, 150 hidden" }));
      await waitFor(() => expect(drawn()).toBe(152));
      expect(layoutPuts(mockFetch)).toEqual([]);

      await user.click(screen.getByRole("button", { name: "Expand all" }));
      expect(await panel()).toBeInTheDocument();
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);

      // The panel's Show top level brings the overlay back; the badge's clear leaves it again.
      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(drawn()).toBe(2));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      expect(await panel()).toBeInTheDocument();
    });

    test("Expand all on the default overlay only leaves it: the saved fold is neither cleared nor PUT", async () => {
      // 700 nodes; the saved fold hides sys-b's 349 descendants (351 left, still over 300), so
      // the top level (two systems) opens by default.
      mockGraph(mockFetch, bigCatalog(700), 200, { mode: "auto", positions: {}, collapsed: ["system:default/sys-b"] });
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      expect(screen.getByText("Top level")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Expand all" }));

      expect(await panel()).toHaveTextContent("Nodes: 351");
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("a saved fold arriving late never flashes the default overlay or lays it out", async () => {
      // The layout GET is held: the fold it carries brings 301 nodes down to 151.
      let release: (value: Response) => void = () => {};
      mockGraph(mockFetch, bigCatalog(301));
      const base = mockFetch.getMockImplementation() as unknown as (url: string, init?: RequestInit) => Promise<Response>;
      mockFetch.mockImplementation((url: string, init?: RequestInit) =>
        url === "/api/v1/users/9/graph-layout" && init?.method !== "PUT"
          ? new Promise<Response>((resolve) => {
              release = resolve;
            })
          : base(url, init),
      );
      renderPage();

      // Held: the panel of old, no top-level canvas and no layout run at all.
      expect(await panel()).toHaveTextContent("Nodes: 301");
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions)).not.toHaveBeenCalled();

      act(() =>
        release(jsonResponse(200, { mode: "auto", positions: {}, collapsed: ["system:default/sys-a"] })),
      );
      await waitFor(() => expect(drawn()).toBe(151));
      expect(screen.queryByText("Top level")).not.toBeInTheDocument();
      expect(vi.mocked(layoutPositions).mock.calls.every(([request]) => request.nodes.length === 151)).toBe(true);
    });

    test("an expand over the limit offers Show top level again, and it returns to the roots", async () => {
      mockGraph(mockFetch, bigCatalog(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      // Expanding both systems draws all 301 nodes: gated again, with the top level on offer.
      await user.click(screen.getByRole("button", { name: "Expand sys-a, 150 hidden" }));
      await waitFor(() => expect(drawn()).toBe(152));
      await user.click(screen.getByRole("button", { name: "Expand sys-b, 149 hidden" }));
      expect(await panel()).toHaveTextContent("Nodes: 301");
      await user.click(screen.getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(drawn()).toBe(2));
      expect(layoutPuts(mockFetch)).toEqual([]);
    });

    test("Show everything, reached through the panel, draws all of it with dagre's crossing heuristic switched off", async () => {
      mockGraph(mockFetch, bigCatalog(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      await user.click(await screen.findByRole("button", { name: "Show everything" }));

      await waitFor(() => expect(drawn()).toBe(301));
      const request = vi.mocked(layoutPositions).mock.calls.at(-1)?.[0];
      expect(request?.options).toEqual({ ranker: "tight-tree", disableOptimalOrderHeuristic: true });
      // Only a canvas that needed the gate mounts just what is in view.
      expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "true");
      expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "301");
    });

    /** The 301-node catalog, one system moved to another namespace, plus one relation edge. */
    function twoNamespaceCatalog() {
      const catalog = bigCatalog(301);
      catalog.nodes = catalog.nodes.map((n) =>
        n.name === "sys-b" ? { ...n, id: "system:external/sys-b", namespace: "external" } : n,
      );
      catalog.edges = catalog.edges.map((e) =>
        e.targetId === "system:default/sys-b" ? { ...e, targetId: "system:external/sys-b" } : e,
      );
      catalog.edges.push({ sourceId: "component:default/c0", targetId: "component:default/c1", field: "spec.dependsOn" });
      return catalog;
    }

    test("Show everything lays out the containment tree only: one cluster, containment edges, no namespace frames, every edge drawn", async () => {
      mockGraph(mockFetch, twoNamespaceCatalog());
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
      await user.click(screen.getByRole("button", { name: "Leave the top-level view" }));
      await user.click(await screen.findByRole("button", { name: "Show everything" }));

      await waitFor(() => expect(screen.getByTestId("flow")).toHaveAttribute("data-drawn-nodes", "301"));
      const request = vi.mocked(layoutPositions).mock.calls.at(-1)?.[0];
      expect(request?.nodes).toHaveLength(301);
      expect(new Set(request?.nodes.map((n) => n.cluster)).size).toBe(1);
      // 299 containment edges; the dependsOn edge never reaches dagre.
      expect(request?.edges).toHaveLength(299);
      expect(request?.edges.some((e) => e.sourceId === "component:default/c0" && e.targetId === "component:default/c1")).toBe(false);
      // ... yet it is still drawn, with every containment edge.
      expect(screen.getByTestId("edge:component:default/c0->component:default/c1:spec.dependsOn")).toBeInTheDocument();
      expect(screen.getAllByTestId(/^edge:/)).toHaveLength(300);
      // No namespace frames (the stub renders a frame as its label).
      expect(screen.queryByText("default")).not.toBeInTheDocument();
      expect(screen.queryByText("external")).not.toBeInTheDocument();
    });

    test("at or below the gate the namespace frames and the full compound request stay", async () => {
      mockGraph(mockFetch, {
        nodes: [
          ...GRAPH.nodes,
          { id: "system:external/acq", kind: "system", namespace: "external", name: "acq", title: null, fileId: 9, status: "STORED" },
        ],
        edges: [...GRAPH.edges, { sourceId: "component:default/a", targetId: "system:external/acq", field: "spec.system" }],
      });
      renderPage();

      await screen.findByText(/svc-a/);
      expect(screen.getByText("external")).toBeInTheDocument();
      const request = vi.mocked(layoutPositions).mock.calls.at(-1)?.[0];
      expect(new Set(request?.nodes.map((n) => n.cluster)).size).toBe(2);
      expect(request?.edges).toHaveLength(3);
    });

    test("a Show everything layout that still throws says the graph is too large: same title, no Retry, a way back", async () => {
      mockGraph(mockFetch, bigCatalog(301));
      const user = userEvent.setup();
      renderPage();

      await waitFor(() => expect(drawn()).toBe(2));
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
      await waitFor(() => expect(drawn()).toBe(2));
      expect(screen.getByText("Top level")).toBeInTheDocument();
    });

    test("a layout that fails below the gate keeps the generic failure and its Retry", async () => {
      mockGraph(mockFetch);
      vi.mocked(layoutPositions).mockImplementationOnce(() => {
        throw new RangeError("boom");
      });
      renderPage();

      expect(await screen.findByText("The graph could not be laid out")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Try again" })).toBeInTheDocument();
      expect(screen.queryByText(/too large to lay out/)).not.toBeInTheDocument();
    });
  });

  test("a graph spanning two namespaces draws a frame per namespace", async () => {
    mockGraph(mockFetch, {
      nodes: [
        ...GRAPH.nodes,
        { id: "system:external/acq", kind: "system", namespace: "external", name: "acq", title: null, fileId: 9, status: "STORED" },
      ],
      edges: [...GRAPH.edges, { sourceId: "component:default/a", targetId: "system:external/acq", field: "spec.system" }],
    });
    renderPage();

    await screen.findByText(/svc-a/);
    expect(screen.getByText("default")).toBeInTheDocument();
    expect(screen.getByText("external")).toBeInTheDocument();
  });

  test("a single-namespace graph draws no frame at all", async () => {
    mockGraph(mockFetch, GRAPH);
    renderPage();

    await screen.findByText(/svc-a/);
    // A lone box around the whole canvas says nothing, so it is not drawn — and `default`
    // must therefore appear nowhere on the canvas.
    expect(screen.queryByText("default")).not.toBeInTheDocument();
  });
  test("the legend opens from the toolbar button", async () => {
    mockGraph(mockFetch);
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Legend" }));
    expect(await screen.findByText("Stored file")).toBeInTheDocument();
    expect(screen.getByText("Relation of a hidden entity")).toBeInTheDocument();
  });

  test("the layout controls sit on the title row, outside any collapsible section", async () => {
    mockGraph(mockFetch);
    renderPage();

    expect(await screen.findByRole("heading", { name: "Graph" })).toBeInTheDocument();
    // Filters and Visibility both start collapsed — a first visit is exactly the title row.
    expect(screen.queryByRole("group", { name: "Kind" })).not.toBeInTheDocument();
    expect(screen.queryByRole("group", { name: "Relations" })).not.toBeInTheDocument();
    // The layout controls and Legend are the view's own `children` — rendered regardless.
    expect(screen.getByRole("radio", { name: "Auto" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Legend" })).toBeInTheDocument();
  });
});
