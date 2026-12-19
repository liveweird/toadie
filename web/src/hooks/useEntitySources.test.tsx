import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { REMOTE_DISABLED_STALE_MS, useEntitySourceRemote } from "./useEntitySources";
import { mockFetch } from "../test/http";
import { entitySourceRemoteStateResponse } from "../test/fixtures";

const KEY = "a".repeat(64);
const SOURCE = { key: KEY, reference: { provider: "GITHUB", file: true } } as const;

const DISABLED = { status: "DISABLED", committedAt: null, revision: null, change: "UNKNOWN", changeBasis: null } as const;

function clientWrapper(client: QueryClient) {
  return ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}

describe("useEntitySourceRemote freshness", () => {
  let client: QueryClient;

  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    // Only the clock: react-query judges staleness by Date.now(), and waitFor keeps its real timers.
    vi.useFakeTimers({ toFake: ["Date"] });
    client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  /** Mounts the hook, waits for its first answer, unmounts — the cache keeps the query, as when a user leaves and returns to the page. */
  async function visit(stub: ReturnType<typeof mockFetch>) {
    vi.stubGlobal("fetch", stub);
    const view = renderHook(() => useEntitySourceRemote(SOURCE), { wrapper: clientWrapper(client) });
    await waitFor(() => expect(view.result.current.state).toBeDefined());
    const state = view.result.current;
    view.unmount();
    return state;
  }

  const calls = (stub: ReturnType<typeof mockFetch>) =>
    stub.mock.calls.filter(([url]) => String(url).includes("/remote-state")).length;

  test("a DISABLED answer is not asked again within five minutes, but is once they have passed", async () => {
    const stub = mockFetch([{ match: /\/remote-state/, respond: () => Response.json(entitySourceRemoteStateResponse(DISABLED)) }]);
    const first = await visit(stub);
    expect(first.canCheck).toBe(false);
    expect(calls(stub)).toBe(1);

    // Past the ordinary 30 seconds: a plain answer would be asked again here (the next test), a DISABLED one is not.
    vi.advanceTimersByTime(31_000);
    await visit(stub);
    expect(calls(stub)).toBe(1);

    // But not for ever: an administrator may have switched the checks back on.
    vi.advanceTimersByTime(REMOTE_DISABLED_STALE_MS);
    await visit(stub);
    expect(calls(stub)).toBe(2);
  });

  test("an ordinary answer is asked again after thirty seconds, and offers Check now", async () => {
    const stub = mockFetch([{ match: /\/remote-state/, respond: () => Response.json(entitySourceRemoteStateResponse()) }]);
    expect((await visit(stub)).canCheck).toBe(true);
    vi.advanceTimersByTime(31_000);
    await visit(stub);
    expect(calls(stub)).toBe(2);
  });

  test("a file pinned to a commit offers no Check now either", async () => {
    const stub = mockFetch([
      {
        match: /\/remote-state/,
        respond: () => Response.json(entitySourceRemoteStateResponse({ status: "PINNED", committedAt: null, revision: null, change: "UNKNOWN", changeBasis: null })),
      },
    ]);
    expect((await visit(stub)).canCheck).toBe(false);
  });
});
