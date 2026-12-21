import { afterEach, describe, expect, test, vi } from "vitest";
import { ApiError } from "../api/http";
import type { EntityBulkChangeRequest, EntityBulkResult } from "../api/entities";
import { clearSession } from "../api/session";
import { jsonResponse, mockFetch } from "../test/http";
import { applyInChunks, checkInChunks, staleFieldsInChunks, type SendBulk } from "./entityBulkRun";

const BASE: Omit<EntityBulkChangeRequest, "entities"> = { blueprint: "service", field: "properties.stage", operation: "SET", value: "live" };

const ids = (count: number) => Array.from({ length: count }, (_, i) => i + 1);
const request = (count: number): EntityBulkChangeRequest => ({ ...BASE, entities: ids(count).map((id) => ({ id })) });
const row = (id: number, status: EntityBulkResult["status"] = "UPDATED"): EntityBulkResult => ({
  id,
  identifier: `e${id}`,
  title: `E ${id}`,
  status,
  updatedAt: id * 10,
});

/** A sender that answers every entity of its request with [status] and records the ids of each request. */
function sender(statusOf: (id: number) => EntityBulkResult["status"] = () => "UPDATED") {
  const calls: number[][] = [];
  const send: SendBulk = async (req) => {
    calls.push(req.entities.map((entity) => entity.id));
    return { results: req.entities.map((entity) => row(entity.id, statusOf(entity.id))) };
  };
  return { send, calls };
}

describe("checkInChunks", () => {
  test("201 entities go out as 200 + 1, in order, and the rows come back in the original order", async () => {
    const { send, calls } = sender();
    const run = await checkInChunks(request(201), send);
    expect(calls.map((chunk) => chunk.length)).toEqual([200, 1]);
    expect(calls.flat()).toEqual(ids(201));
    expect(run.rows.map((r) => r.id)).toEqual(ids(201));
    expect(run.stopped).toBe(false);
  });

  test("a selection within the cap is exactly one request", async () => {
    const { send, calls } = sender();
    await checkInChunks(request(200), send);
    expect(calls).toHaveLength(1);
  });

  test("requests are sequential: the next one starts only after the previous answered", async () => {
    let inFlight = 0;
    let peak = 0;
    const send: SendBulk = async (req) => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await new Promise((resolve) => setTimeout(resolve, 5));
      inFlight -= 1;
      return { results: req.entities.map((entity) => row(entity.id)) };
    };
    await checkInChunks(request(450), send);
    expect(peak).toBe(1);
  });

  test("progress is reported at the start and after every request", async () => {
    const { send } = sender();
    const onProgress = vi.fn();
    await checkInChunks(request(450), send, { onProgress });
    expect(onProgress.mock.calls).toEqual([
      [0, 450],
      [200, 450],
      [400, 450],
      [450, 450],
    ]);
  });

  test("a failed request rejects the whole preview", async () => {
    const send: SendBulk = vi.fn().mockResolvedValueOnce({ results: [row(1)] }).mockRejectedValueOnce(new ApiError(503, {}));
    await expect(checkInChunks(request(250), send)).rejects.toBeInstanceOf(ApiError);
  });

  test("Stop is read between requests: the one in flight completes, then the preview is dropped", async () => {
    const { send, calls } = sender();
    let stop = false;
    const run = await checkInChunks(request(450), send, {
      onProgress: (done) => {
        if (done === 200) stop = true;
      },
      shouldStop: () => stop,
    });
    expect(calls).toHaveLength(1);
    expect(run).toEqual({ rows: [], stopped: true });
  });
});

describe("applyInChunks", () => {
  const previewed = (count: number) => ids(count).map((id) => row(id));

  test("every row goes out with its own stamp, none when the preview had none", async () => {
    const { send, calls } = sender();
    const rows = [...previewed(2), { id: 3, status: "UPDATED" as const }];
    const bodies: EntityBulkChangeRequest[] = [];
    await applyInChunks({ ...BASE, entities: [] }, rows, async (req) => {
      bodies.push(req);
      return send(req);
    });
    expect(bodies[0].entities).toEqual([{ id: 1, updatedAt: 10 }, { id: 2, updatedAt: 20 }, { id: 3 }]);
    expect(calls).toHaveLength(1);
  });

  test("201 rows: 200 + 1, merged in order, per-row failures never stop the run", async () => {
    const { send, calls } = sender((id) => (id % 2 === 0 ? "STALE" : "UPDATED"));
    const run = await applyInChunks({ ...BASE, entities: [] }, previewed(201), send);
    expect(calls.map((chunk) => chunk.length)).toEqual([200, 1]);
    expect(run.rows.map((r) => r.id)).toEqual(ids(201));
    expect(run.rows.filter((r) => r.status === "STALE")).toHaveLength(100);
    expect(run.pending).toEqual([]);
    expect(run.failure).toBeNull();
    expect(run.total).toBe(201);
  });

  test("Stop after the request in flight: later rows are not sent", async () => {
    const { send, calls } = sender();
    let stop = false;
    const run = await applyInChunks({ ...BASE, entities: [] }, previewed(450), send, {
      onProgress: (done) => {
        if (done === 0) stop = true;
      },
      shouldStop: () => stop,
    });
    // Stop was asked while the first request was in flight: it completed, nothing after it went out.
    expect(calls.map((chunk) => chunk.length)).toEqual([200]);
    expect(run.stopped).toBe(true);
    expect(run.rows).toHaveLength(200);
    expect(run.pending).toHaveLength(250);
    expect(run.pending.every((p) => p.kind === "notSent")).toBe(true);
    expect(run.pending[0]).toEqual({ id: 201, identifier: "e201", title: "E 201", kind: "notSent" });
  });

  test("a request that times out or 5xxs stops the run: its rows are unknown, the later ones not sent", async () => {
    for (const error of [new DOMException("timed out", "TimeoutError"), new ApiError(503, {})]) {
      const calls: number[] = [];
      const send: SendBulk = async (req) => {
        calls.push(req.entities.length);
        if (calls.length === 2) throw error;
        return { results: req.entities.map((entity) => row(entity.id)) };
      };
      const run = await applyInChunks({ ...BASE, entities: [] }, previewed(650), send);
      expect(calls).toEqual([200, 200]);
      expect(run.rows).toHaveLength(200);
      expect(run.failure?.error).toBe(error);
      expect(run.pending.filter((p) => p.kind === "unknown").map((p) => p.id)).toEqual(ids(400).slice(200));
      expect(run.pending.filter((p) => p.kind === "notSent")).toHaveLength(250);
      expect(run.stopped).toBe(false);
    }
  });

  test("a refused request (429) wrote nothing: its rows are not sent, not unknown", async () => {
    let n = 0;
    const send: SendBulk = async (req) => {
      n += 1;
      if (n === 2) throw new ApiError(429, {});
      return { results: req.entities.map((entity) => row(entity.id)) };
    };
    const run = await applyInChunks({ ...BASE, entities: [] }, previewed(450), send);
    expect(run.pending.filter((p) => p.kind === "unknown")).toHaveLength(0);
    expect(run.pending).toHaveLength(250);
    expect(run.rows).toHaveLength(200);
  });

  test("a replaced login stops the run before the next request: the rest is not sent", async () => {
    const calls: number[] = [];
    const send: SendBulk = async (req) => {
      calls.push(req.entities.length);
      // Another tab signed out / in while this request was in flight.
      clearSession();
      return { results: req.entities.map((entity) => row(entity.id)) };
    };
    const run = await applyInChunks({ ...BASE, entities: [] }, previewed(450), send);
    expect(calls).toEqual([200]);
    expect(run.stopped).toBe(true);
    expect(run.rows).toHaveLength(200);
    expect(run.pending).toHaveLength(250);
    expect(run.pending.every((p) => p.kind === "notSent")).toBe(true);
  });

  test("a failure of the FIRST request throws, like the single request always did", async () => {
    const send: SendBulk = async () => {
      throw new ApiError(503, {});
    };
    await expect(applyInChunks({ ...BASE, entities: [] }, previewed(450), send)).rejects.toBeInstanceOf(ApiError);
  });
});

describe("staleFieldsInChunks", () => {
  afterEach(() => vi.unstubAllGlobals());

  test("counts add up per key across 200-id requests, sorted by name", async () => {
    const bodies: { entities: number[] }[] = [];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/entities/bulk-change/stale-fields",
          respond: (_url, init) => {
            const body = JSON.parse(init?.body as string) as { entities: number[] };
            bodies.push(body);
            return jsonResponse(200, {
              fields: bodies.length === 1 ? [{ field: "properties.b", entities: 5 }, { field: "properties.a", entities: 1 }] : [{ field: "properties.b", entities: 2 }],
              truncated: false,
            });
          },
        },
      ]),
    );
    const merged = await staleFieldsInChunks("service", ids(201));
    expect(bodies.map((b) => b.entities.length)).toEqual([200, 1]);
    expect(merged).toEqual({
      fields: [
        { field: "properties.a", entities: 1 },
        { field: "properties.b", entities: 7 },
      ],
      truncated: false,
    });
  });

  test("an aborted query or a replaced login stops the discovery before the next request", async () => {
    const controller = new AbortController();
    let calls = 0;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/entities/bulk-change/stale-fields",
          respond: () => {
            calls += 1;
            controller.abort();
            return jsonResponse(200, { fields: [], truncated: false });
          },
        },
      ]),
    );
    await expect(staleFieldsInChunks("service", ids(450), controller.signal)).rejects.toBeDefined();
    expect(calls).toBe(1);

    calls = 0;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/entities/bulk-change/stale-fields",
          respond: () => {
            calls += 1;
            clearSession();
            return jsonResponse(200, { fields: [], truncated: false });
          },
        },
      ]),
    );
    await expect(staleFieldsInChunks("service", ids(450))).rejects.toThrow(/session changed/);
    expect(calls).toBe(1);
  });

  test("the merged list is cut at the server's 100-key cap and says so", async () => {
    let n = 0;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/entities/bulk-change/stale-fields",
          respond: () => {
            n += 1;
            const offset = n === 1 ? 0 : 60;
            return jsonResponse(200, {
              fields: Array.from({ length: 60 }, (_, i) => ({ field: `properties.k${String(offset + i).padStart(3, "0")}`, entities: 1 })),
              truncated: false,
            });
          },
        },
      ]),
    );
    const merged = await staleFieldsInChunks("service", ids(201));
    expect(merged.fields).toHaveLength(100);
    expect(merged.truncated).toBe(true);
  });
});
