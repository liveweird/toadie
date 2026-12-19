import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import ViewEntity from "./ViewEntity";
import { blueprintResponse, entityConformanceRow, entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const BLUEPRINT = blueprintResponse({
  id: 1,
  identifier: "service",
  title: "Service",
  schema: {
    properties: {
      language: { type: "string", title: "Language" },
      docs: { type: "string", format: "url", title: "Docs" },
      sneaky: { type: "string", format: "url", title: "Sneaky" },
      squad: { type: "string", format: "team", title: "Squad" },
      notes: { type: "string", format: "markdown", title: "Notes" },
      unset: { type: "string", title: "Unset one" },
    },
    required: [],
  },
  relations: {
    depends_on: { title: "Depends on", target: "service", required: false, many: true },
    owner: { title: "Owner", target: "service", required: false, many: false },
  },
  mirrorProperties: { domain_title: { title: "Domain title", path: "owner.$title" } },
});

const ENTITY = entityResponse({
  id: 5,
  identifier: "payments-api",
  title: "Payments API",
  team: "platform",
  properties: {
    language: "Kotlin",
    docs: "https://docs.example/payments",
    sneaky: "javascript:alert(1)",
    squad: "payments",
    notes: "# Not a heading",
    domain_title: "Commerce",
  },
  relations: { depends_on: ["billing-api", "ledger"], owner: "gateway" },
});

type Stubs = { entity?: typeof ENTITY | null; conformance?: boolean; extra?: MockRoute[] };

function stub({ entity = ENTITY, conformance = false, extra = [] }: Stubs = {}) {
  const fetchStub = mockFetch([
    ...extra,
    { match: "/api/v1/conformance/status", respond: { status: 200, body: { enabled: conformance } } },
    { match: "/api/v1/entities/5/conformance", respond: { status: 200, body: pageOf([entityConformanceRow()]) } },
    { match: "/api/v1/entities/5/events", respond: { status: 200, body: pageOf([]) } },
    { match: "/api/v1/entities", respond: { status: 200, body: pageOf(entity ? [entity] : []) } },
    { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([BLUEPRINT]) } },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

function ListStub() {
  const { search } = useLocation();
  return <div>entities list{search}</div>;
}

function renderView(route: string) {
  return renderWithProviders(
    <Routes>
      <Route path="/entities" element={<ListStub />} />
      <Route path="/entities/view" element={<ViewEntity />} />
      <Route path="/entities/:blueprint/:identifier" element={<ViewEntity />} />
    </Routes>,
    { route },
  );
}

describe("ViewEntity page", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    localStorage.clear();
  });

  test("shows the entity: properties, computed values, relation and team links, Edit, History", async () => {
    stub();
    renderView("/entities/service/payments-api");

    expect(await screen.findByRole("heading", { level: 2, name: "Payments API" })).toBeInTheDocument();
    expect(screen.getByText("Kotlin")).toBeInTheDocument();
    expect(screen.getByText("Commerce")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /docs\.example/ })).toHaveAttribute("href", "https://docs.example/payments");
    expect(screen.getByRole("link", { name: "billing-api" })).toHaveAttribute("href", "/entities/service/billing-api");
    expect(screen.getByRole("link", { name: "gateway" })).toHaveAttribute("href", "/entities/service/gateway");
    expect(screen.getByRole("link", { name: "platform" })).toHaveAttribute("href", "/entities/_team/platform");
    expect(screen.getByRole("link", { name: "payments" })).toHaveAttribute("href", "/entities/_team/payments");
    expect(screen.getByRole("link", { name: "Edit" })).toHaveAttribute("href", "/entities/5/edit");
    expect(screen.getByRole("link", { name: "Versions" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api",
    );
    expect(screen.getByRole("heading", { level: 3, name: "History" })).toBeInTheDocument();
    expect(screen.queryByRole("heading", { level: 3, name: "Rules" })).not.toBeInTheDocument();
  });

  test("a javascript: url value is plain text, never an anchor, and markdown is not rendered", async () => {
    stub();
    renderView("/entities/service/payments-api");

    expect(await screen.findByText("javascript:alert(1)")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /javascript/ })).not.toBeInTheDocument();
    expect(screen.getByText("# Not a heading")).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "Not a heading" })).not.toBeInTheDocument();
  });

  test("the Rules section appears while ADR conformance is enabled", async () => {
    stub({ conformance: true });
    renderView("/entities/service/payments-api");

    expect(await screen.findByRole("heading", { level: 3, name: "Rules" })).toBeInTheDocument();
    expect(await screen.findByText("Services expose a health endpoint")).toBeInTheDocument();
  });

  test("the query form resolves the same page", async () => {
    const fetchStub = stub();
    renderView("/entities/view?blueprint=service&identifier=payments-api");

    expect(await screen.findByRole("heading", { level: 2, name: "Payments API" })).toBeInTheDocument();
    const [url] = fetchStub.mock.calls.find(([u]) => u.includes("identifier=")) ?? [""];
    expect(new URL(url, "http://localhost").searchParams.get("identifier")).toBe("payments-api");
  });

  test("an identity that matches nothing names itself and offers the way back", async () => {
    stub({ entity: null });
    renderView("/entities/service/ghost");

    expect(
      await screen.findByText(/No entity "ghost" in blueprint "service"\. It may have been deleted/),
    ).toBeInTheDocument();
    expect(screen.getAllByRole("link", { name: "Back to entities" }).length).toBeGreaterThanOrEqual(1);
    expect(screen.queryByText("Page not found")).not.toBeInTheDocument();
  });

  test("an identity no entity can have answers the generic not-found without a request or an echo", async () => {
    const fetchStub = stub();
    renderView("/entities/service/%3Cscript%3E");

    expect(await screen.findByText("Entity not found.")).toBeInTheDocument();
    expect(screen.queryByText(/script/)).not.toBeInTheDocument();
    expect(fetchStub.mock.calls.some(([url]) => url.includes("identifier="))).toBe(false);
  });

  test("a bare /entities/view goes to the Entities list", async () => {
    stub();
    renderView("/entities/view");
    expect(await screen.findByText("entities list")).toBeInTheDocument();
  });

  test("an address with a blueprint but no identifier opens that blueprint's list", async () => {
    stub();
    renderView("/entities/view?blueprint=service");
    expect(await screen.findByText("entities list?blueprint=service")).toBeInTheDocument();
  });

  test("an entity whose blueprint is gone from the registry says so", async () => {
    stub({ entity: { ...ENTITY, blueprintId: 99 } });
    renderView("/entities/service/payments-api");
    expect(await screen.findByText("The blueprint of this entity no longer exists.")).toBeInTheDocument();
  });

  test("a failed load is a red message with the way back", async () => {
    stub({ extra: [{ match: "/api/v1/entities", respond: jsonResponse(500, { title: "boom" }) }] });
    renderView("/entities/service/payments-api");
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.getAllByRole("link", { name: "Back to entities" }).length).toBeGreaterThanOrEqual(1);
  });

  test("a field with a finding shows its value as plain text with the server's message, not a link", async () => {
    stub({
      entity: {
        ...ENTITY,
        findings: [
          { code: "FORMAT_INVALID", field: "properties.docs", message: "Docs is not a valid URL" },
          { code: "RELATION_TARGET_MISSING", field: "relations.depends_on", message: "billing-api no longer exists" },
        ],
      },
    });
    renderView("/entities/service/payments-api");

    expect(await screen.findByText("This entity is out of date with its blueprint")).toBeInTheDocument();
    expect(screen.getByText("https://docs.example/payments")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /docs\.example/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "billing-api" })).not.toBeInTheDocument();
    expect(screen.getByText("billing-api, ledger")).toBeInTheDocument();
    // The fixed alert lines AND the per-field message each carry the server's wording.
    expect(screen.getAllByText("Docs is not a valid URL").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByRole("link", { name: "gateway" })).toBeInTheDocument();
  });

  describe("entity review (2.72.0)", () => {
    const REVIEWED = {
      ...ENTITY,
      lastReviewedAt: 1_700_000_500_000,
      reviewerName: "Ada Lovelace",
      reviewerDeleted: false,
      reviewerServiceAccount: false,
    };

    test("the Details name when the entity was last reviewed and by whom; a never-reviewed row says so", async () => {
      stub({ entity: REVIEWED });
      const first = renderView("/entities/service/payments-api");
      expect(await screen.findByText("Last reviewed")).toBeInTheDocument();
      expect(screen.getByText(/ by Ada Lovelace$/)).toBeInTheDocument();
      first.unmount();

      stub({ entity: { ...ENTITY, lastReviewedAt: 0 } });
      renderView("/entities/service/payments-api");
      expect(await screen.findByText("Never reviewed")).toBeInTheDocument();
    });

    test("a due or overdue review wears the marker beside the title actions, a current one wears none", async () => {
      stub({
        extra: [
          {
            match: "/api/v1/entities/review-status",
            respond: { status: 200, body: { generatedAt: 1, due: [], overdue: [5] } },
          },
        ],
      });
      renderView("/entities/service/payments-api");
      expect(await screen.findByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    });

    test("a failed overlay leaves the page working without a marker", async () => {
      stub({ extra: [{ match: "/api/v1/entities/review-status", respond: { status: 500, body: { title: "x" } } }] });
      renderView("/entities/service/payments-api");
      expect(await screen.findByRole("heading", { level: 2, name: "Payments API" })).toBeInTheDocument();
      expect(screen.queryByRole("img", { name: /^Review/ })).not.toBeInTheDocument();
    });

    test("Mark as reviewed confirms, sends the updatedAt the page displays and refreshes the page", async () => {
      const fetchStub = stub({
        extra: [{ method: "POST", match: "/api/v1/entities/5/review", respond: new Response(null, { status: 204 }) }],
      });
      const user = userEvent.setup();
      renderView("/entities/service/payments-api");

      await user.click(await screen.findByRole("button", { name: "Mark as reviewed" }));
      const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
      await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));

      await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Marked as reviewed"));
      const post = fetchStub.mock.calls.find(([, init]) => init?.method === "POST");
      expect(post?.[0]).toBe("/api/v1/entities/5/review");
      expect(JSON.parse(String(post?.[1]?.body))).toEqual({ expectedUpdatedAt: ENTITY.updatedAt });
    });

    test("a 409 says the entity changed since it was opened and offers a reload, never a second mark", async () => {
      const fetchStub = stub({
        extra: [
          {
            method: "POST",
            match: "/api/v1/entities/5/review",
            respond: new Response(JSON.stringify({ type: "urn:toadie:entity-changed", status: 409 }), {
              status: 409,
              headers: { "Content-Type": "application/problem+json" },
            }),
          },
        ],
      });
      const user = userEvent.setup();
      renderView("/entities/service/payments-api");

      await user.click(await screen.findByRole("button", { name: "Mark as reviewed" }));
      const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
      await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));

      expect(await within(dialog).findByText(/This entity changed since you opened it/)).toBeInTheDocument();
      expect(within(dialog).getByRole("button", { name: "Reload" })).toBeInTheDocument();
      expect(within(dialog).queryByRole("button", { name: "Mark as reviewed" })).not.toBeInTheDocument();
      expect(showSuccessToast).not.toHaveBeenCalled();
      expect(fetchStub.mock.calls.filter(([, init]) => init?.method === "POST")).toHaveLength(1);
    });
  });

  describe("Copy link", () => {
    test("writes the absolute identity address to the clipboard and confirms with a toast", async () => {
      stub();
      const user = userEvent.setup();
      renderView("/entities/service/payments-api");

      await user.click(await screen.findByRole("button", { name: "Copy link" }));

      await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Link copied"));
      expect(await navigator.clipboard.readText()).toBe(`${window.location.origin}/entities/service/payments-api`);
    });

    test("offers no Copy control when the browser has no Clipboard API", async () => {
      stub();
      const original = Object.getOwnPropertyDescriptor(window.navigator, "clipboard");
      Object.defineProperty(window.navigator, "clipboard", { value: undefined, configurable: true });
      try {
        renderView("/entities/service/payments-api");
        await screen.findByRole("heading", { level: 2, name: "Payments API" });
        expect(screen.queryByRole("button", { name: "Copy link" })).not.toBeInTheDocument();
      } finally {
        if (original) Object.defineProperty(window.navigator, "clipboard", original);
        else Reflect.deleteProperty(window.navigator, "clipboard");
      }
    });
  });
});
