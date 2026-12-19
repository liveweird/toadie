import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { useLocation } from "react-router-dom";
import Entities from "./Entities";
import { blueprintResponse, entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

// Entity review on the Entities list (2.72.0): the marker beside the name, the second line and sort in
// the Updated column, the Review status filter and the Mark as reviewed action.

const NOW = Date.now();
const DAY = 24 * 60 * 60 * 1000;

const BLUEPRINT = blueprintResponse({ id: 1, identifier: "service", title: "Service" });
const CURRENT = entityResponse({
  id: 5,
  identifier: "checkout",
  title: "Checkout",
  updatedAt: NOW - 3 * DAY,
  lastReviewedAt: NOW - 2 * DAY,
  reviewerName: "Alice Creator",
  reviewerDeleted: false,
  reviewerServiceAccount: false,
});
const DUE = entityResponse({ id: 6, identifier: "billing", title: "Billing", lastReviewedAt: NOW - 100 * DAY });
const OVERDUE = entityResponse({ id: 7, identifier: "ledger", title: "Ledger", lastReviewedAt: NOW - 400 * DAY });
const NEVER = entityResponse({ id: 8, identifier: "legacy", title: "Legacy", lastReviewedAt: 0 });

function entityListCalls(fetchStub: ReturnType<typeof mockFetch>): string[] {
  return fetchStub.mock.calls
    .map(([url]) => String(url))
    // The Team filter's own pool reads `_team` entities from the same endpoint; only the list's calls matter here.
    .filter((url) => url.startsWith("/api/v1/entities?") && url.includes("blueprint=service"));
}

function stub(options: { overlay?: MockRoute["respond"]; extra?: MockRoute[] } = {}) {
  const fetchStub = mockFetch([
    ...(options.extra ?? []),
    {
      match: "/api/v1/entities/review-status",
      respond: options.overlay ?? { status: 200, body: { generatedAt: NOW, due: [6], overdue: [7] } },
    },
    {
      match: "/api/v1/entities",
      respond: () => jsonResponse(200, pageOf([CURRENT, DUE, OVERDUE, NEVER])),
    },
    { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([BLUEPRINT]) } },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

function WithSearch() {
  const location = useLocation();
  return (
    <>
      <Entities />
      <div data-testid="search">{location.search}</div>
    </>
  );
}

function renderList(route = "/entities?blueprint=service") {
  return renderWithProviders(<WithSearch />, { route });
}

describe("Entities list — entity review", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    localStorage.clear();
  });

  test("a due and an overdue entity wear a marker (two shapes, named), a current one wears nothing", async () => {
    stub();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    const rowOf = (name: string) => screen.getByRole("row", { name: new RegExp(name) });
    await waitFor(() => expect(within(rowOf("billing")).getByRole("img", { name: /^Review due/ })).toBeInTheDocument());
    expect(within(rowOf("ledger")).getByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    expect(within(rowOf("checkout")).queryByRole("img")).not.toBeInTheDocument();
    expect(within(rowOf("legacy")).queryByRole("img")).not.toBeInTheDocument();
    // The status is the server's overlay, never a date comparison: the `never` row (0) wears nothing here
    // because the overlay did not list it.
  });

  test("a failed overlay request leaves the list working, without markers", async () => {
    stub({ overlay: { status: 500, body: { title: "boom" } } });
    renderList();

    expect(await screen.findByRole("link", { name: "checkout" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "ledger" })).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole("img")).not.toBeInTheDocument());
  });

  test("the Updated cell carries the last review as a dimmed second line, never-reviewed says so", async () => {
    stub();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    expect(screen.getByText("Reviewed 2 days ago")).toBeInTheDocument();
    expect(screen.getByText("Reviewed last year")).toBeInTheDocument();
    expect(screen.getByText("Never reviewed")).toBeInTheDocument();
    expect(screen.getByText("Reviewed 2 days ago")).toHaveAttribute("title", expect.stringMatching(/^Last reviewed .+ by Alice Creator$/));
    expect(screen.getByText("Never reviewed")).toHaveAttribute("title", "Never reviewed");
  });

  test("the Updated header's own sort control sorts by lastReviewedAt, ascending then descending", async () => {
    const fetchStub = stub();
    const user = userEvent.setup();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    fetchStub.mockClear();
    await user.click(screen.getByRole("button", { name: "Reviewed" }));
    await waitFor(() => expect(entityListCalls(fetchStub).some((url) => url.includes("sort=lastReviewedAt"))).toBe(true));
    expect(screen.getByRole("button", { name: "Reviewed" })).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByRole("columnheader", { name: /Updated/ })).toHaveAttribute("aria-sort", "ascending");

    await user.click(screen.getByRole("button", { name: "Reviewed" }));
    await waitFor(() => expect(entityListCalls(fetchStub).some((url) => url.includes("sort=-lastReviewedAt"))).toBe(true));
  });

  test("the Review status filter lives in the drawer, rides the URL and sends the repeated server statuses", async () => {
    const fetchStub = stub();
    const user = userEvent.setup();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters");
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    fetchStub.mockClear();
    await user.click(screen.getByLabelText("Review status", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Due or overdue" }));

    await waitFor(() =>
      expect(entityListCalls(fetchStub).some((url) => url.includes("reviewStatus=DUE&reviewStatus=OVERDUE"))).toBe(true),
    );
    expect(screen.getByTestId("search").textContent).toContain("reviewStatus=due-or-overdue");
    await waitFor(() => expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters1"));
  });

  test("a mounted ?reviewStatus=overdue is applied; a junk value is ignored", async () => {
    const fetchStub = stub();
    const first = renderList("/entities?blueprint=service&reviewStatus=overdue");
    await screen.findByRole("link", { name: "checkout" });
    expect(entityListCalls(fetchStub).length).toBeGreaterThan(0);
    expect(entityListCalls(fetchStub).every((url) => url.includes("reviewStatus=OVERDUE"))).toBe(true);
    expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters1");
    first.unmount();

    fetchStub.mockClear();
    renderList("/entities?blueprint=service&reviewStatus=nonsense");
    await screen.findByRole("link", { name: "checkout" });
    expect(entityListCalls(fetchStub).length).toBeGreaterThan(0);
    expect(entityListCalls(fetchStub).every((url) => !url.includes("reviewStatus"))).toBe(true);
    expect(screen.getByRole("button", { name: /^Filters/ }).textContent).toBe("Filters");
  });

  test("the Bulk change link carries the review filter, so Overdue then Bulk change lists the overdue ones", async () => {
    stub();
    renderList("/entities?blueprint=service&reviewStatus=overdue");
    expect(await screen.findByRole("link", { name: "Bulk change" })).toHaveAttribute(
      "href",
      "/entities/bulk-change?blueprint=service&reviewStatus=overdue",
    );
  });

  test("Mark as reviewed confirms, posts the displayed updatedAt, toasts and refreshes the list", async () => {
    const fetchStub = stub({
      extra: [{ method: "POST", match: "/api/v1/entities/5/review", respond: new Response(null, { status: 204 }) }],
    });
    const user = userEvent.setup();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Mark as reviewed: checkout" }));
    const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
    expect(within(dialog).getByText(/Confirm that "checkout" is still correct/)).toBeInTheDocument();
    const before = entityListCalls(fetchStub).length;
    await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));

    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Marked as reviewed"));
    const post = fetchStub.mock.calls.find(([, init]) => init?.method === "POST");
    expect(post?.[0]).toBe("/api/v1/entities/5/review");
    expect(JSON.parse(String(post?.[1]?.body))).toEqual({ expectedUpdatedAt: CURRENT.updatedAt });
    await waitFor(() => expect(entityListCalls(fetchStub).length).toBeGreaterThan(before));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("a 409 entity-changed says the entity changed and offers a reload; it never marks anyway", async () => {
    const fetchStub = stub({
      extra: [
        {
          method: "POST",
          match: "/api/v1/entities/5/review",
          respond: new Response(
            JSON.stringify({ type: "urn:toadie:entity-changed", title: "Conflict", status: 409 }),
            { status: 409, headers: { "Content-Type": "application/problem+json" } },
          ),
        },
      ],
    });
    const user = userEvent.setup();
    renderList();

    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Mark as reviewed: checkout" }));
    const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
    await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));

    expect(await within(dialog).findByText(/This entity changed since you opened it/)).toBeInTheDocument();
    // The confirm button is gone: the only ways forward are Close and Reload.
    expect(within(dialog).queryByRole("button", { name: "Mark as reviewed" })).not.toBeInTheDocument();
    expect(showSuccessToast).not.toHaveBeenCalled();

    const listCallsBefore = entityListCalls(fetchStub).length;
    await user.click(within(dialog).getByRole("button", { name: "Reload" }));
    await waitFor(() => expect(entityListCalls(fetchStub).length).toBeGreaterThan(listCallsBefore));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(fetchStub.mock.calls.filter(([, init]) => init?.method === "POST")).toHaveLength(1);
  });

  test.each([
    { status: 404, text: "This entity no longer exists.", retry: false },
    { status: 500, text: /500/, retry: true },
  ])("a $status says the mark failed and toasts nothing", async ({ status, text, retry }) => {
    stub({
      extra: [{ method: "POST", match: "/api/v1/entities/5/review", respond: { status, body: { status } } }],
    });
    const user = userEvent.setup();
    renderList();

    await user.click(await screen.findByRole("button", { name: "Operations for checkout" }));
    await user.click(await screen.findByRole("menuitem", { name: "Mark as reviewed: checkout" }));
    const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
    await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));

    expect(await within(dialog).findByText("Could not mark as reviewed")).toBeInTheDocument();
    expect(within(dialog).getByText(text)).toBeInTheDocument();
    expect(within(dialog).queryAllByRole("button", { name: "Mark as reviewed" })).toHaveLength(retry ? 1 : 0);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });
});
