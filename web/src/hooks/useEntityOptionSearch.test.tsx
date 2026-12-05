import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import type { ReactNode } from "react";
import { renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useEntityOptionSearch } from "./useEntityOptionSearch";
import { jsonResponse } from "../test/http";

type FetchMock = ReturnType<typeof vi.fn>;

function item(id: number) {
  return { id, blueprint: "service", identifier: `svc-${id}`, title: `Service ${id}`, properties: {}, relations: {}, findings: [] };
}

function createWrapper() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
}

const urls = (mockFetch: FetchMock) => mockFetch.mock.calls.map(([url]) => url as string);

describe("useEntityOptionSearch", () => {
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

  test("stays idle until enabled, then asks for ONE page of 50 sorted by identifier", async () => {
    mockFetch.mockResolvedValue(jsonResponse(200, { items: [item(1), item(2)], page: 1, pageSize: 50, total: 2 }));
    const { result, rerender } = renderHook(({ enabled }) => useEntityOptionSearch("service", "", enabled), {
      wrapper: createWrapper(),
      initialProps: { enabled: false },
    });
    expect(result.current).toMatchObject({ items: [], total: 0, loading: false, error: false });
    expect(mockFetch).not.toHaveBeenCalled();

    rerender({ enabled: true });
    await waitFor(() => expect(result.current.items).toHaveLength(2));
    expect(urls(mockFetch)).toEqual(["/api/v1/entities?blueprint=service&page=1&pageSize=50&sort=identifier"]);
    expect(result.current).toMatchObject({ total: 2, unfiltered: true });
  });

  test("the query text is debounced: only the settled text reaches the server", async () => {
    mockFetch.mockImplementation((url: string) => {
      const q = new URL(url, "http://test").searchParams.get("q");
      return Promise.resolve(jsonResponse(200, { items: [item(q ? 7 : 1)], page: 1, pageSize: 50, total: 1 }));
    });
    const { result, rerender } = renderHook(({ q }) => useEntityOptionSearch("service", q, true), {
      wrapper: createWrapper(),
      initialProps: { q: "" },
    });
    await waitFor(() => expect(result.current.items).toHaveLength(1));

    rerender({ q: "s" });
    rerender({ q: "sv" });
    rerender({ q: "svc-7" });
    // The previous rows stay while the new search is pending, and are not "unfiltered" for it.
    expect(result.current.items[0].identifier).toBe("svc-1");
    await waitFor(() => expect(result.current.items[0].identifier).toBe("svc-7"));
    expect(urls(mockFetch)).toEqual([
      "/api/v1/entities?blueprint=service&page=1&pageSize=50&sort=identifier",
      "/api/v1/entities?blueprint=service&q=svc-7&page=1&pageSize=50&sort=identifier",
    ]);
    expect(result.current.unfiltered).toBe(false);
  });

  test("a cleared query is not 'unfiltered' until its own rows arrive", async () => {
    mockFetch.mockImplementation((url: string) => {
      const q = new URL(url, "http://test").searchParams.get("q");
      return Promise.resolve(jsonResponse(200, q ? { items: [], page: 1, pageSize: 50, total: 0 } : { items: [item(1)], page: 1, pageSize: 50, total: 1 }));
    });
    const { result, rerender } = renderHook(({ q }) => useEntityOptionSearch("service", q, true), {
      wrapper: createWrapper(),
      initialProps: { q: "nope" },
    });
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current).toMatchObject({ total: 0, unfiltered: false });

    rerender({ q: "" });
    expect(result.current.unfiltered).toBe(false);
    await waitFor(() => expect(result.current).toMatchObject({ total: 1, unfiltered: true }));
  });

  test("a blank blueprint never fetches", () => {
    const { result } = renderHook(() => useEntityOptionSearch("  ", "x", true), { wrapper: createWrapper() });
    expect(result.current.loading).toBe(false);
    expect(mockFetch).not.toHaveBeenCalled();
  });

  test("a failed request reports the error", async () => {
    mockFetch.mockResolvedValue(jsonResponse(500, null));
    const { result } = renderHook(() => useEntityOptionSearch("service", "", true), { wrapper: createWrapper() });
    await waitFor(() => expect(result.current.error).toBe(true));
    expect(result.current.items).toEqual([]);
  });

  test("a blueprint change never shows the previous blueprint's rows", async () => {
    mockFetch.mockImplementation((url: string) => {
      const bp = new URL(url, "http://test").searchParams.get("blueprint");
      return Promise.resolve(jsonResponse(200, { items: [{ ...item(bp === "a" ? 1 : 2), blueprint: bp }], page: 1, pageSize: 50, total: 1 }));
    });
    const { result, rerender } = renderHook(({ bp }) => useEntityOptionSearch(bp, "", true), {
      wrapper: createWrapper(),
      initialProps: { bp: "a" },
    });
    await waitFor(() => expect(result.current.items).toHaveLength(1));
    rerender({ bp: "b" });
    expect(result.current.items).toEqual([]);
    await waitFor(() => expect(result.current.items[0]?.blueprint).toBe("b"));
  });
});
