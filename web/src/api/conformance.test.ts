import { afterEach, describe, expect, test, vi } from "vitest";
import {
  createEntityConformanceAttestation,
  getConformanceRule,
  getConformanceStatus,
  getConformanceSummary,
  listConformanceRecords,
  listConformanceRules,
  listEntityConformance,
  listEntityConformanceAttestations,
  listEntityConformanceResults,
  requestEntityConformanceRecheck,
  cancelConformanceRevisionReset,
  getConformanceRevisionReset,
  resetConformanceRevision,
} from "./conformance";
import { jsonResponse } from "../test/http";

afterEach(() => vi.unstubAllGlobals());

function stub(body: unknown = {}) {
  const fetchMock = vi.fn(() => Promise.resolve(jsonResponse(200, body)));
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

describe("conformance API", () => {
  test("reads the status flag and a page of rules with its sort", async () => {
    const fetchMock = stub({ enabled: true });
    await expect(getConformanceStatus()).resolves.toEqual({ enabled: true });
    await listConformanceRules({ page: 2, pageSize: 40, sort: "-lastReconciledAt" });
    expect(fetchMock).toHaveBeenNthCalledWith(1, "/api/v1/conformance/status", expect.any(Object));
    expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      "/api/v1/conformance/rules?page=2&pageSize=40&sort=-lastReconciledAt",
      expect.any(Object),
    );
  });

  test("a rule's key is encoded into the path of every per-rule read", async () => {
    const fetchMock = stub();
    await getConformanceRule("ADR-0042/../x");
    await getConformanceSummary("ADR-0042");
    expect(fetchMock).toHaveBeenNthCalledWith(1, "/api/v1/conformance/rules/ADR-0042%2F..%2Fx", expect.any(Object));
    expect(fetchMock).toHaveBeenNthCalledWith(2, "/api/v1/conformance/rules/ADR-0042/summary", expect.any(Object));
  });

  test("records send only the filters that are set, the team verbatim", async () => {
    const fetchMock = stub();
    await listConformanceRecords("ADR-0042", { page: 1, pageSize: 20 });
    await listConformanceRecords("ADR-0042", { status: "STALE", team: "Platform & Co", page: 3, pageSize: 60 });
    expect(fetchMock).toHaveBeenNthCalledWith(1, "/api/v1/conformance/rules/ADR-0042/records?page=1&pageSize=20", expect.any(Object));
    expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      "/api/v1/conformance/rules/ADR-0042/records?status=STALE&team=Platform+%26+Co&page=3&pageSize=60",
      expect.any(Object),
    );
  });

  test("an entity's rules are read from its own path", async () => {
    const fetchMock = stub();
    await listEntityConformance(5, 2, 10);
    expect(fetchMock).toHaveBeenCalledWith("/api/v1/entities/5/conformance?page=2&pageSize=10", expect.any(Object));
  });

  test("an entity's attestation history is read from the rule's own path, the key encoded", async () => {
    const fetchMock = stub();
    await listEntityConformanceAttestations(5, "ADR-0042/../x", 1, 5);
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/entities/5/conformance/ADR-0042%2F..%2Fx/attestations?page=1&pageSize=5",
      expect.any(Object),
    );
  });

  test("an entity's runner result history is read from the rule's results path, the key encoded", async () => {
    const fetchMock = stub();
    await listEntityConformanceResults(5, "ADR-0042/../x", 2, 10);
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/entities/5/conformance/ADR-0042%2F..%2Fx/results?page=2&pageSize=10",
      expect.any(Object),
    );
  });

  test("an attestation is POSTed as JSON to the same path and answers the stored row", async () => {
    const stored = { id: 9, verdict: "PASS", checkedAt: 1, note: "ok", evidenceUrl: null, reporter: "Ada" };
    const fetchMock = vi.fn(() => Promise.resolve(jsonResponse(201, stored)));
    vi.stubGlobal("fetch", fetchMock);

    await expect(
      createEntityConformanceAttestation(5, "ADR-0007", { verdict: "PASS", note: "ok", evidenceUrl: "https://e.example/x" }),
    ).resolves.toEqual(stored);

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v1/entities/5/conformance/ADR-0007/attestations");
    expect(init.method).toBe("POST");
    expect(JSON.parse(init.body as string)).toEqual({ verdict: "PASS", note: "ok", evidenceUrl: "https://e.example/x" });
    expect(new Headers(init.headers).get("Content-Type")).toBe("application/json");
  });

  test("a re-check is a bodyless POST to the rule's recheck path, the key encoded, and answers the pending instant", async () => {
    const fetchMock = vi.fn(() => Promise.resolve(jsonResponse(200, { recheckRequestedAt: 1700000000000 })));
    vi.stubGlobal("fetch", fetchMock);

    await expect(requestEntityConformanceRecheck(5, "ADR-0042/../x")).resolves.toEqual({ recheckRequestedAt: 1700000000000 });

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v1/entities/5/conformance/ADR-0042%2F..%2Fx/recheck");
    expect(init.method).toBe("POST");
    expect(init.body).toBeUndefined();
  });

  test("the revision reset reads its state with a GET and resets with a body-less POST on the encoded key", async () => {
    const state = { key: "ADR-1", revision: 100, waiversRevision: null, resetAt: 1700000000000 };
    const fetchMock = vi.fn(() => Promise.resolve(jsonResponse(200, state)));
    vi.stubGlobal("fetch", fetchMock);

    await expect(getConformanceRevisionReset("ADR-0042/../x")).resolves.toEqual(state);
    await expect(resetConformanceRevision("ADR-0042/../x")).resolves.toEqual(state);

    const [readUrl, readInit] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(readUrl).toBe("/api/v1/conformance/rules/ADR-0042%2F..%2Fx/revision-reset");
    expect(readInit.method ?? "GET").toBe("GET");
    const [postUrl, postInit] = fetchMock.mock.calls[1] as unknown as [string, RequestInit];
    expect(postUrl).toBe("/api/v1/conformance/rules/ADR-0042%2F..%2Fx/revision-reset");
    expect(postInit.method).toBe("POST");
    expect(postInit.body).toBeUndefined();
  });

  test("a named floor rides the POST body as {floor}", async () => {
    const state = { key: "ADR-1", revision: 100, waiversRevision: 7, resetAt: 1700000000000, floor: "RULE" };
    const fetchMock = vi.fn(() => Promise.resolve(jsonResponse(200, state)));
    vi.stubGlobal("fetch", fetchMock);

    await expect(resetConformanceRevision("ADR-1", "RULE")).resolves.toEqual(state);

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v1/conformance/rules/ADR-1/revision-reset");
    expect(init.method).toBe("POST");
    expect(JSON.parse(String(init.body))).toEqual({ floor: "RULE" });
  });

  test("cancelling a pending reset is a DELETE on the encoded key that resolves on 204", async () => {
    const fetchMock = vi.fn(() => Promise.resolve(new Response(null, { status: 204 })));
    vi.stubGlobal("fetch", fetchMock);

    await expect(cancelConformanceRevisionReset("ADR-0042/../x")).resolves.toBeUndefined();

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v1/conformance/rules/ADR-0042%2F..%2Fx/revision-reset");
    expect(init.method).toBe("DELETE");
    expect(init.body).toBeUndefined();
  });
});
