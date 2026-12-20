import type { ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { jsonResponse } from "../test/http";
import { useEntityGraphQuery } from "./useEntityGraphQuery";

const GRAPH = {
  nodes: [{ id: "team|a", entityId: 1, blueprint: "team", blueprintTitle: "Team", identifier: "a", title: "A", findings: 0 }],
  edges: [],
};

type Filters = Parameters<typeof useEntityGraphQuery>[0];

const filters = (overrides: Partial<Filters> = {}): Filters => ({
  values: {},
  ready: true,
  noBlueprints: false,
  ...overrides,
});

function wrapper({ children }: { children: ReactNode }) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}

describe("useEntityGraphQuery", () => {
  let fetchMock: ReturnType<typeof vi.fn>;

  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    fetchMock = vi.fn((url: string) => {
      if (url.startsWith("/api/v1/entities/graph")) return Promise.resolve(jsonResponse(200, GRAPH));
      return Promise.resolve(jsonResponse(200, { diagnostics: [] }));
    });
    vi.stubGlobal("fetch", fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const graphCalls = () => fetchMock.mock.calls.map((call) => call[0] as string).filter((url) => url.startsWith("/api/v1/entities/graph"));

  test("loads the graph for the filters and counts the applied query's result", async () => {
    const { result } = renderHook(
      () => useEntityGraphQuery(filters({ values: { team: "core" } }), { draft: "MATCH (a)", applied: "MATCH (a)" }),
      { wrapper },
    );
    await waitFor(() => expect(result.current.graph).toEqual(GRAPH));
    expect(graphCalls()[0]).toContain("team=core");
    expect(graphCalls()[0]).toContain("query=MATCH");
    expect(result.current.appliedCount).toBe(1);
  });

  test("no applied query sends no query param and reports no applied count", async () => {
    const { result } = renderHook(() => useEntityGraphQuery(filters(), { draft: "", applied: "" }), { wrapper });
    await waitFor(() => expect(result.current.graph).toEqual(GRAPH));
    expect(graphCalls()[0]).not.toContain("query=");
    expect(result.current.appliedCount).toBeUndefined();
  });

  test("every blueprint hidden never fetches and reads no graph, with an applied count of zero", () => {
    const { result } = renderHook(
      () => useEntityGraphQuery(filters({ noBlueprints: true }), { draft: "MATCH (a)", applied: "MATCH (a)" }),
      { wrapper },
    );
    expect(graphCalls()).toEqual([]);
    expect(result.current.graph).toBeUndefined();
    expect(result.current.appliedCount).toBe(0);
  });

  test("a refused run's diagnostics win while the draft equals the applied text, then yield to the live check", async () => {
    const diagnostic = { code: "UNKNOWN_LABEL", message: "unknown label", line: 1, column: 8, endLine: 1, endColumn: 11 };
    fetchMock.mockImplementation((url: string) => {
      if (url.startsWith("/api/v1/entities/graph")) {
        return Promise.resolve(jsonResponse(400, { title: "Bad Request", status: 400, diagnostics: [diagnostic] }));
      }
      return Promise.resolve(jsonResponse(200, { diagnostics: [] }));
    });
    const { result, rerender } = renderHook(
      ({ draft }) => useEntityGraphQuery(filters(), { draft, applied: "MATCH (a:srv)" }),
      { wrapper, initialProps: { draft: "MATCH (a:srv)" } },
    );
    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(result.current.refusedRun).toHaveLength(1);
    expect(result.current.runDiagnostics).toHaveLength(1);
    expect(result.current.diagnostics).toEqual(result.current.runDiagnostics);

    rerender({ draft: "MATCH (a:srvc)" });
    expect(result.current.refusedRun).toHaveLength(1);
    expect(result.current.runDiagnostics).toEqual([]);
    expect(result.current.diagnostics).toEqual([]);
  });
});
