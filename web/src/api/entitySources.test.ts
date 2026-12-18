import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse } from "../test/http";
import { ApiError } from "./http";
import {
  getEntitySource,
  getEntitySourceRemoteState,
  listAllEntitiesOfSource,
  listEntitySources,
  applyEntitySourceSync,
  checkEntitySourceSync,
  reviewEntitySource,
  SourceExportChangedError,
  SourceExportTooLargeError,
} from "./entitySources";

const KEY = "ab".repeat(32);

describe("entity sources API wrappers", () => {
  let mockFetch: ReturnType<typeof vi.fn>;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const urls = () => mockFetch.mock.calls.map((call) => call[0] as string);

  test("the list sends q, paging and sort, and drops blank values", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, pageOf([]))));
    await listEntitySources({ q: "", page: 2, pageSize: 20, sort: "-entityCount" });
    expect(urls().at(-1)).toBe("/api/v1/entity-sources?page=2&pageSize=20&sort=-entityCount");
    await listEntitySources({ q: "github", page: 1, pageSize: 10 });
    expect(urls().at(-1)).toBe("/api/v1/entity-sources?q=github&page=1&pageSize=10");
  });

  test("a location is read by its key, never by its address", async () => {
    mockFetch.mockResolvedValue(jsonResponse(200, { key: KEY }));
    await getEntitySource(KEY);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}`);
  });

  test("a missing location is the typed 404", async () => {
    mockFetch.mockResolvedValue(jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404, detail: "Source location not found" }));
    await expect(getEntitySource(KEY)).rejects.toMatchObject({ status: 404 });
    await expect(getEntitySource(KEY)).rejects.toBeInstanceOf(ApiError);
  });

  test("the sync check and apply post their bodies to the key's path", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { rows: [] })));
    await checkEntitySourceSync(KEY, [{ identifier: "a" }]);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}/sync/check`);
    expect(mockFetch.mock.calls.at(-1)?.[1]).toMatchObject({ method: "POST", body: JSON.stringify({ documents: [{ identifier: "a" }] }) });
    await applyEntitySourceSync(KEY, [{ action: "DELETE", id: 1, expectedUpdatedAt: 5 }]);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}/sync`);
    expect(mockFetch.mock.calls.at(-1)?.[1]).toMatchObject({ method: "POST", body: JSON.stringify({ rows: [{ action: "DELETE", id: 1, expectedUpdatedAt: 5 }] }) });
  });

  test("the remote state is read by key, with refresh only when asked", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { status: "OK" })));
    await getEntitySourceRemoteState(KEY);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}/remote-state`);
    await getEntitySourceRemoteState(KEY, true);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}/remote-state?refresh=true`);
  });

  test("a review is a PUT by key whose body carries the age of the read, and the revision only when known", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { key: KEY })));
    await reviewEntitySource(KEY, "abcdef1", 1500);
    expect(urls().at(-1)).toBe(`/api/v1/entity-sources/${KEY}/review`);
    expect(mockFetch.mock.calls.at(-1)?.[1]).toMatchObject({ method: "PUT", body: JSON.stringify({ revision: "abcdef1", readMillisAgo: 1500 }) });
    await reviewEntitySource(KEY, undefined, 0);
    expect(mockFetch.mock.calls.at(-1)?.[1]).toMatchObject({ method: "PUT", body: '{"readMillisAgo":0}' });
  });

  test("a review of a vanished location is the typed 404", async () => {
    mockFetch.mockResolvedValue(jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404, detail: "Source location not found" }));
    await expect(reviewEntitySource(KEY, undefined, 0)).rejects.toMatchObject({ status: 404 });
  });

  describe("listAllEntitiesOfSource", () => {
    test("pools every page of the location through the sourceKey filter", async () => {
      const first = Array.from({ length: 100 }, (_, i) => entityResponse({ id: i + 1, identifier: `e${i}` }));
      const second = Array.from({ length: 5 }, (_, i) => entityResponse({ id: 200 + i, identifier: `f${i}` }));
      mockFetch
        .mockResolvedValueOnce(jsonResponse(200, pageOf(first, { total: 105, pageSize: 100 })))
        .mockResolvedValueOnce(jsonResponse(200, pageOf(second, { total: 105, page: 2, pageSize: 100 })));
      const all = await listAllEntitiesOfSource(KEY);
      expect(all).toHaveLength(105);
      expect(urls()).toHaveLength(2);
      expect(urls()[0]).toContain(`sourceKey=${KEY}`);
      expect(urls()[1]).toContain("page=2");
    });

    test("refuses a location above the export cap before any row is pooled", async () => {
      mockFetch.mockResolvedValue(jsonResponse(200, pageOf([entityResponse()], { total: 2001, pageSize: 100 })));
      const failure = await listAllEntitiesOfSource(KEY).catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(SourceExportTooLargeError);
      expect((failure as SourceExportTooLargeError).total).toBe(2001);
      expect(urls()).toHaveLength(1);
    });

    const rows = (count: number, from = 1) =>
      Array.from({ length: count }, (_, i) => entityResponse({ id: from + i, identifier: `e${from + i}` }));
    test.each([
      // An entity before the page boundary was removed: the row that moved up onto page 1 is never read.
      ["the total shrank between pages", pageOf(rows(100), { total: 150, pageSize: 100 }), pageOf(rows(49, 102), { total: 149, page: 2, pageSize: 100 })],
      // One was added there: the last row of page 1 comes back, and the new one is missing.
      ["a row repeats under an unchanged total", pageOf(rows(100), { total: 101, pageSize: 100 }), pageOf(rows(1, 100), { total: 101, page: 2, pageSize: 100 })],
      ["a page comes back empty too early", pageOf(rows(100), { total: 150, pageSize: 100 }), pageOf([], { total: 150, page: 2, pageSize: 100 })],
    ])("refuses a file with a hole when %s", async (_name, first, second) => {
      mockFetch.mockResolvedValueOnce(jsonResponse(200, first)).mockResolvedValueOnce(jsonResponse(200, second));
      await expect(listAllEntitiesOfSource(KEY)).rejects.toBeInstanceOf(SourceExportChangedError);
      expect(urls()).toHaveLength(2);
    });
  });
});
