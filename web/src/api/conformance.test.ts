import { afterEach, describe, expect, test, vi } from "vitest";
import {
  getConformanceRule,
  getConformanceStatus,
  getConformanceSummary,
  listConformanceRecords,
  listConformanceRules,
  listEntityConformance,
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
});
