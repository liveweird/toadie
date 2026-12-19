import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { entityVersionSummary, pageOf } from "../test/fixtures";
import { jsonResponse } from "../test/http";
import { ApiError } from "./http";
import { deleteEntityVersion, getEntityVersion, listAllEntityVersions } from "./entityVersions";

describe("entity versions API wrappers", () => {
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

  const call = (index: number) => mockFetch.mock.calls[index] as [string, RequestInit | undefined];

  test("listAllEntityVersions reads the whole timeline in one request of 100", async () => {
    const items = [entityVersionSummary({ version: 2 }), entityVersionSummary({ version: 1 })];
    mockFetch.mockResolvedValue(jsonResponse(200, pageOf(items, { pageSize: 100 })));
    expect(await listAllEntityVersions(5)).toEqual(items);
    expect(mockFetch).toHaveBeenCalledTimes(1);
    expect(call(0)[0]).toBe("/api/v1/entities/5/versions?page=1&pageSize=100");
  });

  test("listAllEntityVersions keeps reading while the answer is short of the total, and stops on an empty page", async () => {
    mockFetch
      .mockResolvedValueOnce(jsonResponse(200, pageOf([entityVersionSummary({ version: 3 })], { pageSize: 100, total: 3 })))
      .mockResolvedValueOnce(jsonResponse(200, pageOf([entityVersionSummary({ version: 2 })], { page: 2, pageSize: 100, total: 3 })))
      .mockResolvedValueOnce(jsonResponse(200, pageOf([], { page: 3, pageSize: 100, total: 3 })));
    expect((await listAllEntityVersions(5)).map((v) => v.version)).toEqual([3, 2]);
    expect(call(1)[0]).toBe("/api/v1/entities/5/versions?page=2&pageSize=100");
    expect(mockFetch).toHaveBeenCalledTimes(3);
  });

  test("getEntityVersion reads one version by entity id and number", async () => {
    mockFetch.mockResolvedValue(jsonResponse(200, { version: 4 }));
    await getEntityVersion(5, 4);
    expect(call(0)[0]).toBe("/api/v1/entities/5/versions/4");
  });

  test("deleteEntityVersion sends a DELETE and surfaces the refusal as an ApiError", async () => {
    mockFetch.mockResolvedValueOnce(new Response(null, { status: 204 }));
    await deleteEntityVersion(5, 2);
    expect(call(0)[0]).toBe("/api/v1/entities/5/versions/2");
    expect(call(0)[1]?.method).toBe("DELETE");

    mockFetch.mockResolvedValueOnce(jsonResponse(409, { type: "about:blank", title: "Conflict", status: 409 }));
    const refused = await deleteEntityVersion(5, 9).catch((error: unknown) => error);
    expect(refused).toBeInstanceOf(ApiError);
    expect((refused as ApiError).status).toBe(409);
  });
});
