import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { act, screen, waitFor } from "@testing-library/react";
import ReviewPolicy from "./ReviewPolicy";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const POLICY = { shouldReviewAfterDays: 90, mustReviewAfterDays: 180, updatedAt: 0 };

function stub(extra: MockRoute[] = [], policy: object = POLICY) {
  const fetchStub = mockFetch([
    ...extra,
    { match: "/api/v1/entity-review-policy", respond: { status: 200, body: policy } },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

function puts(fetchStub: ReturnType<typeof mockFetch>) {
  return fetchStub.mock.calls.filter(([, init]) => init?.method === "PUT");
}

describe("ReviewPolicy page", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    localStorage.clear();
  });

  test("a regular user reads the two periods and who may change them, with no inputs", async () => {
    stub();
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    expect(await screen.findByText("90 days")).toBeInTheDocument();
    expect(screen.getByText("180 days")).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2, name: "Review policy" })).toBeInTheDocument();
    expect(screen.getByText("Only administrators can change these periods.")).toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Save" })).not.toBeInTheDocument();
  });

  test("one day reads in the singular", async () => {
    stub([], { shouldReviewAfterDays: 1, mustReviewAfterDays: 2, updatedAt: 5 });
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    expect(await screen.findByText("1 day")).toBeInTheDocument();
    expect(screen.getByText("2 days")).toBeInTheDocument();
  });

  test("an ADMIN edits both periods and saves them as one PUT, then the page is clean again", async () => {
    localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    const fetchStub = stub([{ method: "PUT", match: "/api/v1/entity-review-policy", respond: new Response(null, { status: 204 }) }]);
    const user = userEvent.setup();
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    const should = await screen.findByLabelText("Review due after");
    const must = screen.getByLabelText("Review overdue after");
    expect(should).toHaveValue("90");
    expect(must).toHaveValue("180");
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

    await user.clear(should);
    await user.type(should, "30");
    await user.clear(must);
    await user.type(must, "60");
    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Review policy saved"));
    expect(puts(fetchStub)).toHaveLength(1);
    expect(JSON.parse(String(puts(fetchStub)[0][1]?.body))).toEqual({ shouldReviewAfterDays: 30, mustReviewAfterDays: 60 });
    await waitFor(() => expect(screen.getByRole("button", { name: "Save" })).toBeDisabled());
  });

  test.each([
    { typed: false, expected: "60" },
    { typed: true, expected: "45" },
  ])("another administrator's change reaches an untouched form only (typed: $typed)", async ({ typed, expected }) => {
    localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    const policy = { ...POLICY };
    stub([], policy);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const user = userEvent.setup();
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy", queryClient });

    const should = await screen.findByLabelText("Review due after");
    if (typed) {
      await user.clear(should);
      await user.type(should, "45");
    }
    Object.assign(policy, { shouldReviewAfterDays: 60, mustReviewAfterDays: 120, updatedAt: 9 });
    await act(() => queryClient.refetchQueries());

    await waitFor(() => expect(should).toHaveValue(expected));
    expect(screen.getByLabelText("Review overdue after")).toHaveValue(typed ? "180" : "120");
  });

  test("a due period that is not shorter than the overdue one is refused before any request", async () => {
    localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    const fetchStub = stub();
    const user = userEvent.setup();
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    const should = await screen.findByLabelText("Review due after");
    await user.clear(should);
    await user.type(should, "200");
    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Must be longer than the due period")).toBeInTheDocument();
    expect(puts(fetchStub)).toHaveLength(0);
  });

  test("a rejected save keeps the typed values and names the failure inline", async () => {
    localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    stub([{ method: "PUT", match: "/api/v1/entity-review-policy", respond: () => jsonResponse(403, { title: "Forbidden", status: 403 }) }]);
    const user = userEvent.setup();
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    const should = await screen.findByLabelText("Review due after");
    await user.clear(should);
    await user.type(should, "30");
    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByText("Only administrators can change the review policy")).toBeInTheDocument();
    expect(screen.getByLabelText("Review due after")).toHaveValue("30");
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test("a failed policy load is an inline error", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/entity-review-policy", respond: { status: 500, body: { title: "x" } } }]));
    renderWithProviders(<ReviewPolicy />, { route: "/review-policy" });

    expect(await screen.findByText("Could not load the review policy")).toBeInTheDocument();
  });
});
