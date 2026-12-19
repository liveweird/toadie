import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { jsonResponse } from "../test/http";
import { ApiError } from "./http";
import { getEntityReviewPolicy, getEntityReviewStatus, markEntityReviewed, replaceEntityReviewPolicy } from "./entityReview";
import { listEntities } from "./entities";

describe("entity review API wrappers", () => {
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

  test("reads the policy and the due/overdue overlay", async () => {
    mockFetch.mockResolvedValueOnce(jsonResponse(200, { shouldReviewAfterDays: 90, mustReviewAfterDays: 180, updatedAt: 0 }));
    expect(await getEntityReviewPolicy()).toEqual({ shouldReviewAfterDays: 90, mustReviewAfterDays: 180, updatedAt: 0 });
    expect(call(0)[0]).toBe("/api/v1/entity-review-policy");

    mockFetch.mockResolvedValueOnce(jsonResponse(200, { generatedAt: 5, due: [1], overdue: [2, 3] }));
    expect(await getEntityReviewStatus()).toEqual({ generatedAt: 5, due: [1], overdue: [2, 3] });
    expect(call(1)[0]).toBe("/api/v1/entities/review-status");
  });

  test("replaces the policy with one PUT of both periods", async () => {
    mockFetch.mockResolvedValueOnce(new Response(null, { status: 204 }));
    await replaceEntityReviewPolicy({ shouldReviewAfterDays: 30, mustReviewAfterDays: 60 });
    expect(call(0)[0]).toBe("/api/v1/entity-review-policy");
    expect(call(0)[1]?.method).toBe("PUT");
    expect(JSON.parse(String(call(0)[1]?.body))).toEqual({ shouldReviewAfterDays: 30, mustReviewAfterDays: 60 });
  });

  test("marks an entity reviewed with the updatedAt the caller saw; a typed 409 stays an ApiError", async () => {
    mockFetch.mockResolvedValueOnce(new Response(null, { status: 204 }));
    await markEntityReviewed(5, 1234);
    expect(call(0)[0]).toBe("/api/v1/entities/5/review");
    expect(call(0)[1]?.method).toBe("POST");
    expect(JSON.parse(String(call(0)[1]?.body))).toEqual({ expectedUpdatedAt: 1234 });

    mockFetch.mockResolvedValueOnce(jsonResponse(409, { type: "urn:toadie:entity-changed", status: 409 }));
    const error = await markEntityReviewed(5, 1234).catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).type).toBe("urn:toadie:entity-changed");
  });

  test("the list repeats reviewStatus once per status and omits it when empty", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 20, total: 0 })));
    await listEntities({ blueprint: "service", reviewStatus: ["DUE", "OVERDUE"], page: 1, pageSize: 20, sort: "-lastReviewedAt" });
    expect(call(0)[0]).toBe("/api/v1/entities?blueprint=service&reviewStatus=DUE&reviewStatus=OVERDUE&page=1&pageSize=20&sort=-lastReviewedAt");
    await listEntities({ blueprint: "service", reviewStatus: [], page: 1, pageSize: 20 });
    expect(call(1)[0]).not.toContain("reviewStatus");
  });
});
