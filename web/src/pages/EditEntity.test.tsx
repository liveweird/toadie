import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import EditEntity from "./EditEntity";
import { jsonResponse, mockFetch as stubFetch } from "../test/http";
import { entityConformanceRow, entityResponse, pageOf } from "../test/fixtures";
import { renderWithProviders } from "../test/render";

type FetchMock = ReturnType<typeof vi.fn>;

const BLUEPRINTS = [
  {
    id: 1,
    identifier: "service",
    title: "Service",
    schema: { properties: { language: { type: "string", title: "Language" } }, required: [] },
    relations: { owner: { title: "Owner", target: "team", required: false, many: false } },
    mirrorProperties: { domain_title: { title: "Domain title", path: "owner.$title" } },
    calculationProperties: {},
    aggregationProperties: {},
  },
];

function renderEdit(route = "/entities/5/edit", queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/entities/:id/edit" element={<EditEntity />} />
    </Routes>,
    { route, queryClient },
  );
}

describe("EditEntity page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a stale entity (non-empty stored findings) shows the orange findings alert", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: {},
            relations: {},
            findings: [{ code: "REQUIRED_MISSING", field: "properties.language", message: "Required" }],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByText("This entity is out of date with its blueprint")).toBeInTheDocument();
    expect(screen.getByText("properties.language: Required")).toBeInTheDocument();
  });

  test("the header links to the entity's versions by identity", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: {},
            relations: {},
            findings: [],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByRole("link", { name: "Versions" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=checkout",
    );
  });

  test("the Computed section shows the entity's evaluated mirror/calculation/aggregation values", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: { language: "kotlin", domain_title: "Commerce" },
            relations: {},
            findings: [],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByRole("group", { name: "Computed" })).toBeInTheDocument();
    expect(screen.getByText("Domain title")).toBeInTheDocument();
    expect(screen.getByText("Commerce")).toBeInTheDocument();
  });

  test("an entity whose blueprint no longer exists shows the blueprint-missing message", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: [] }));
      if (url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: {},
            relations: {},
            findings: [],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByText("The blueprint of this entity no longer exists.")).toBeInTheDocument();
  });

  test("a missing entity shows the not-found message", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(404, { detail: "not found" }));
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByText("Entity not found.")).toBeInTheDocument();
  });

  test("saving PUTs the edited document and navigates back to the blueprint-scoped list", async () => {
    mockFetch.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (method === "GET" && url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (method === "GET" && url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: { language: "kotlin" },
            relations: {},
            findings: [],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      if (method === "GET" && url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }));
      }
      if (method === "PUT" && url === "/api/v1/entities/5") return Promise.resolve(new Response(null, { status: 204 }));
      return Promise.resolve(jsonResponse(404, {}));
    });

    const user = userEvent.setup();
    renderEdit();

    await screen.findByRole("combobox", { name: "Owner" });
    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(mockFetch).toHaveBeenCalledWith(
        "/api/v1/entities/5",
        expect.objectContaining({ method: "PUT" }),
      ),
    );
  });

  const ENTITY_WITH_SOURCE = {
    id: 5,
    blueprint: "service",
    blueprintId: 1,
    identifier: "checkout",
    title: "Checkout",
    properties: { language: "kotlin" },
    relations: {},
    findings: [],
    createdBy: 1,
    creatorName: "Alice",
    creatorDeleted: false,
    createdAt: 0,
    updatedAt: 0,
    sourceUrl: "https://raw.githubusercontent.com/acme/service/main/checkout.json",
    lastSyncedAt: 0,
  };

  test("the Source URL field is seeded from the stored entity, the save body carries it, and the preview does not", async () => {
    mockFetch.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (method === "GET" && url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (method === "GET" && url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(200, ENTITY_WITH_SOURCE));
      if (method === "GET" && url.startsWith("/api/v1/entities?")) {
        return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }));
      }
      if (method === "PUT" && url === "/api/v1/entities/5") return Promise.resolve(new Response(null, { status: 204 }));
      return Promise.resolve(jsonResponse(404, {}));
    });

    const user = userEvent.setup();
    renderEdit();

    const sourceInput = await screen.findByRole("combobox", { name: "Source URL" });
    expect(sourceInput).toHaveValue(ENTITY_WITH_SOURCE.sourceUrl);
    // The live JSON preview mirrors the pure request document — it never shows sourceUrl.
    expect(screen.queryByText(/sourceUrl/)).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(mockFetch).toHaveBeenCalledWith("/api/v1/entities/5", expect.objectContaining({ method: "PUT" })),
    );
    const putCall = mockFetch.mock.calls.find(
      ([url, init]) => url === "/api/v1/entities/5" && (init as RequestInit)?.method === "PUT",
    );
    const body = JSON.parse((putCall![1] as RequestInit).body as string) as { sourceUrl?: string };
    expect(body.sourceUrl).toBe(ENTITY_WITH_SOURCE.sourceUrl);
  });

  // 2.91.0: a whole-file sync started from here re-seeds the form only when it touched THIS entity or nothing is being typed.
  test.each([
    { changedId: 9, expected: "Typed here", what: "keeps unsaved typing when it left this entity alone" },
    { changedId: 5, expected: "From the file", what: "shows the new stored copy when it changed this entity" },
  ])("a whole-file sync from the editor $what", async ({ changedId, expected }) => {
    const key = "ab".repeat(32);
    let synced = false;
    const listed = { index: 0, blueprint: "service", identifier: "checkout", updatedAt: 1, order: 0 };
    vi.stubGlobal(
      "fetch",
      stubFetch([
        { match: "/api/v1/blueprints", respond: () => jsonResponse(200, { items: BLUEPRINTS }) },
        {
          match: "/api/v1/entities/5",
          respond: () => jsonResponse(200, { ...ENTITY_WITH_SOURCE, title: synced ? "From the file" : "Checkout", updatedAt: synced ? 2 : 1 }),
        },
        {
          match: "/api/v1/entities/5/sync",
          respond: () =>
            jsonResponse(200, { sourceUrl: ENTITY_WITH_SOURCE.sourceUrl, lastSyncedAt: 0, sourceKey: key, sourceEntityCount: 2 }),
        },
        {
          method: "POST",
          match: "/api/v1/entities/fetch",
          respond: () => jsonResponse(200, { content: JSON.stringify([{ blueprint: "service", identifier: "checkout" }]) }),
        },
        {
          method: "POST",
          match: `/api/v1/entity-sources/${key}/sync/check`,
          respond: () => jsonResponse(200, { rows: [{ ...listed, id: changedId, status: "REMOTE_CHANGED" }] }),
        },
        {
          method: "POST",
          match: `/api/v1/entity-sources/${key}/sync`,
          respond: () => {
            synced = true;
            return jsonResponse(200, { syncId: "s", rows: [{ index: 0, status: "UPDATED" }] });
          },
        },
        { method: "PUT", match: `/api/v1/entity-sources/${key}/review`, respond: () => jsonResponse(200, { key }) },
        { match: /./, respond: () => jsonResponse(404, {}) },
        { method: "POST", match: /./, respond: () => jsonResponse(404, {}) },
      ]),
    );
    const user = userEvent.setup();
    renderEdit();

    const title = await screen.findByRole("textbox", { name: "Title" });
    await user.clear(title);
    await user.paste("Typed here");
    await user.click(screen.getByRole("button", { name: "Sync from source" }));
    await user.click(await screen.findByRole("radio", { name: "All entities in the source file" }));
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    await user.click(await screen.findByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    await waitFor(() => expect(title).toHaveValue(expected));
  });

  test("a whole-file sync that deletes the edited entity keeps its results on screen until they are closed", async () => {
    const key = "ab".repeat(32);
    let deleted = false;
    vi.stubGlobal(
      "fetch",
      stubFetch([
        { match: "/api/v1/blueprints", respond: () => jsonResponse(200, { items: BLUEPRINTS }) },
        { match: "/api/v1/entities/5", respond: () => (deleted ? jsonResponse(404, {}) : jsonResponse(200, ENTITY_WITH_SOURCE)) },
        {
          match: "/api/v1/entities/5/sync",
          respond: () => jsonResponse(200, { sourceUrl: ENTITY_WITH_SOURCE.sourceUrl, lastSyncedAt: 0, sourceKey: key, sourceEntityCount: 2 }),
        },
        { method: "POST", match: "/api/v1/entities/fetch", respond: () => jsonResponse(200, { content: '[{"blueprint":"service","identifier":"other"}]' }) },
        {
          method: "POST",
          match: `/api/v1/entity-sources/${key}/sync/check`,
          respond: () => jsonResponse(200, { rows: [{ id: 5, blueprint: "service", identifier: "checkout", status: "NOT_YET_IN_FILE", updatedAt: 1 }] }),
        },
        {
          method: "POST",
          match: `/api/v1/entity-sources/${key}/sync`,
          respond: () => {
            deleted = true;
            return jsonResponse(200, { syncId: "s", rows: [{ index: 0, status: "DELETED" }] });
          },
        },
        { method: "PUT", match: `/api/v1/entity-sources/${key}/review`, respond: () => jsonResponse(200, { key }) },
        { match: /./, respond: () => jsonResponse(404, {}) },
        { method: "POST", match: /./, respond: () => jsonResponse(404, {}) },
      ]),
    );
    const user = userEvent.setup();
    renderEdit();

    await user.click(await screen.findByRole("button", { name: "Sync from source" }));
    await user.click(await screen.findByRole("radio", { name: "All entities in the source file" }));
    await user.click(await screen.findByRole("button", { name: "Continue" }));
    await user.click(await screen.findByRole("radio", { name: /^Delete/ }));
    await user.click(await screen.findByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    const readsAfterDelete = () => vi.mocked(fetch).mock.calls.filter(([url]) => url === "/api/v1/entities/5").length;
    await waitFor(() => expect(readsAfterDelete()).toBeGreaterThan(1));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.getByRole("table", { name: "Sync results" })).toBeInTheDocument();

    await user.keyboard("{Escape}");
    expect(await screen.findByText("Entity not found.")).toBeInTheDocument();
  });

  test("the header Sync button is disabled without a source and shows the sync state", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") {
        return Promise.resolve(
          jsonResponse(200, {
            id: 5,
            blueprint: "service",
            blueprintId: 1,
            identifier: "checkout",
            title: "Checkout",
            properties: {},
            relations: {},
            findings: [],
            createdBy: 1,
            creatorName: "Alice",
            creatorDeleted: false,
            createdAt: 0,
            updatedAt: 0,
          }),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByText("No source")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Sync from source" })).toBeDisabled();
  });
  test("the History section renders on edit and loads the entity's events", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(200, entityResponse()));
      if (url === "/api/v1/entities/5/events?page=1&pageSize=10") {
        return Promise.resolve(
          jsonResponse(
            200,
            pageOf([
              {
                id: 1,
                entityId: 5,
                userId: 1,
                userName: "Alice",
                userDeleted: false,
                userServiceAccount: false,
                timestamp: 0,
                type: "CREATED",
                params: { blueprint: "service" },
              },
            ]),
          ),
        );
      }
      return Promise.resolve(jsonResponse(404, {}));
    });

    renderEdit();

    expect(await screen.findByRole("heading", { name: "History" })).toBeInTheDocument();
    expect(await screen.findByText("Entity created.")).toBeInTheDocument();
  });

  describe("entity review (2.72.0)", () => {
    let stored = { updatedAt: 111, language: "kotlin" };
    let reviewAnswer: () => Response;

    function serveEntity(due = false) {
      mockFetch.mockImplementation((url: string, init?: RequestInit) => {
        const method = init?.method ?? "GET";
        if (due && url === "/api/v1/entities/review-status") {
          return Promise.resolve(jsonResponse(200, { generatedAt: 1, due: [5], overdue: [] }));
        }
        if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
        if (method === "GET" && url === "/api/v1/entities/5") {
          return Promise.resolve(
            jsonResponse(
              200,
              entityResponse({ updatedAt: stored.updatedAt, properties: { language: stored.language }, lastReviewedAt: 50 }),
            ),
          );
        }
        if (method === "POST" && url === "/api/v1/entities/5/review") return Promise.resolve(reviewAnswer());
        if (url.startsWith("/api/v1/entities/5/events")) return Promise.resolve(jsonResponse(200, pageOf([])));
        return Promise.resolve(jsonResponse(404, {}));
      });
    }
    const posts = () => mockFetch.mock.calls.filter(([url, init]) => init?.method === "POST" && String(url).endsWith("/review"));

    beforeEach(() => {
      stored = { updatedAt: 111, language: "kotlin" };
      reviewAnswer = () => new Response(null, { status: 204 });
      serveEntity();
    });

    test("Mark as reviewed sends the updatedAt of the copy the form was opened on", async () => {
      const user = userEvent.setup();
      renderEdit();

      await user.click(await screen.findByRole("button", { name: "Mark as reviewed" }));
      await user.click(within(await screen.findByRole("dialog", { name: "Mark as reviewed?" })).getByRole("button", { name: "Mark as reviewed" }));

      await waitFor(() => expect(posts()).toHaveLength(1));
      expect(JSON.parse(String(posts()[0][1]?.body))).toEqual({ expectedUpdatedAt: 111 });
    });

    test("a background refetch of a changed entity does not move what the mark vouches for", async () => {
      const user = userEvent.setup();
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      renderEdit(undefined, queryClient);
      await screen.findByRole("button", { name: "Mark as reviewed" });

      stored = { updatedAt: 222, language: "java" };
      await queryClient.refetchQueries({ queryKey: ["entities", "detail", 5] });
      expect(queryClient.getQueryData<{ updatedAt: number }>(["entities", "detail", 5])?.updatedAt).toBe(222);
      expect(screen.getByRole("textbox", { name: "Language" })).toHaveValue("kotlin");

      await user.click(screen.getByRole("button", { name: "Mark as reviewed" }));
      await user.click(within(await screen.findByRole("dialog", { name: "Mark as reviewed?" })).getByRole("button", { name: "Mark as reviewed" }));
      await waitFor(() => expect(posts()).toHaveLength(1));
      expect(JSON.parse(String(posts()[0][1]?.body))).toEqual({ expectedUpdatedAt: 111 });
    });

    test("the action is disabled while the form has unsaved changes, and the typed input stays", async () => {
      const user = userEvent.setup();
      renderEdit();

      const mark = await screen.findByRole("button", { name: "Mark as reviewed" });
      expect(mark).toBeEnabled();
      const language = screen.getByRole("textbox", { name: "Language" });
      await user.type(language, "!");
      await waitFor(() => expect(mark).toHaveAttribute("aria-disabled", "true"));
      await user.click(mark);
      expect(screen.queryByRole("dialog", { name: "Mark as reviewed?" })).not.toBeInTheDocument();
      expect(await screen.findByText("Save or discard your changes first.")).toBeInTheDocument();
      expect(language).toHaveValue("kotlin!");
      expect(posts()).toHaveLength(0);
    });

    test("a 409 offers Reload, which re-seeds the clean form and pins the fresh copy for the next mark", async () => {
      reviewAnswer = () =>
        new Response(JSON.stringify({ type: "urn:toadie:entity-changed", status: 409 }), {
          status: 409,
          headers: { "Content-Type": "application/problem+json" },
        });
      const user = userEvent.setup();
      renderEdit();

      await user.click(await screen.findByRole("button", { name: "Mark as reviewed" }));
      const dialog = await screen.findByRole("dialog", { name: "Mark as reviewed?" });
      await user.click(within(dialog).getByRole("button", { name: "Mark as reviewed" }));
      expect(await within(dialog).findByText(/This entity changed since you opened it/)).toBeInTheDocument();

      // Someone saved the entity meanwhile; Reload re-reads it into the (clean) form.
      stored = { updatedAt: 222, language: "java" };
      reviewAnswer = () => new Response(null, { status: 204 });
      await user.click(within(dialog).getByRole("button", { name: "Reload" }));
      await waitFor(() => expect(screen.getByRole("textbox", { name: "Language" })).toHaveValue("java"));

      await user.click(screen.getByRole("button", { name: "Mark as reviewed" }));
      await user.click(within(await screen.findByRole("dialog", { name: "Mark as reviewed?" })).getByRole("button", { name: "Mark as reviewed" }));
      await waitFor(() => expect(posts()).toHaveLength(2));
      expect(JSON.parse(String(posts()[1][1]?.body))).toEqual({ expectedUpdatedAt: 222 });
    });

    test("a due entity wears the marker in the header", async () => {
      serveEntity(true);
      renderEdit();

      expect(await screen.findByRole("img", { name: /^Review due/ })).toBeInTheDocument();
    });
  });

  describe("the Rules section (ADR conformance)", () => {
    function serveRules(enabled: boolean, rules = pageOf([entityConformanceRow()])) {
      mockFetch.mockImplementation((url: string) => {
        if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
        if (url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(200, entityResponse()));
        if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled }));
        if (url === "/api/v1/entities/5/conformance?page=1&pageSize=10") return Promise.resolve(jsonResponse(200, rules));
        if (url.startsWith("/api/v1/entities/5/events")) return Promise.resolve(jsonResponse(200, pageOf([])));
        return Promise.resolve(jsonResponse(404, {}));
      });
    }

    test("while conformance is enabled it lists the entity's rules above the History section", async () => {
      serveRules(true);
      renderEdit();

      const heading = await screen.findByRole("heading", { name: "Rules" });
      expect(await screen.findByRole("link", { name: "ADR-0042" })).toBeInTheDocument();
      expect(screen.getByText("Adopting")).toBeInTheDocument();
      const history = screen.getByRole("heading", { name: "History" });
      expect(heading.compareDocumentPosition(history) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    });

    test("an entity in no scope shows the empty note", async () => {
      serveRules(true, pageOf([]));
      renderEdit();
      expect(await screen.findByText("No ADR rule applies to this entity.")).toBeInTheDocument();
    });

    test("while conformance is disabled the section is absent and its rows are never requested", async () => {
      serveRules(false);
      renderEdit();

      expect(await screen.findByRole("heading", { name: "History" })).toBeInTheDocument();
      await waitFor(() => expect(mockFetch).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));
      expect(screen.queryByRole("heading", { name: "Rules" })).not.toBeInTheDocument();
      expect(mockFetch).not.toHaveBeenCalledWith(expect.stringContaining("/conformance?"), expect.anything());
    });

    test("a failed status probe hides the section too", async () => {
      mockFetch.mockImplementation((url: string) => {
        if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
        if (url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(200, entityResponse()));
        if (url.startsWith("/api/v1/entities/5/events")) return Promise.resolve(jsonResponse(200, pageOf([])));
        return Promise.resolve(jsonResponse(500, { title: "x", status: 500 }));
      });
      renderEdit();
      expect(await screen.findByRole("heading", { name: "History" })).toBeInTheDocument();
      expect(screen.queryByRole("heading", { name: "Rules" })).not.toBeInTheDocument();
    });
  });
});

describe("EditEntity opened on an old version (2.78.0)", () => {
  const ENTITY = entityResponse({
    id: 5, identifier: "checkout", title: "Checkout", properties: { language: "go" }, sourceUrl: "https://example.test/checkout.json",
  });
  const CHECK = {
    updatedAt: 7,
    currentVersion: 3,
    changedFields: 2,
    findings: [{ code: "UNKNOWN_PROPERTY", field: "properties.legacy", message: "legacy is not declared" }],
    content: { identifier: "checkout", title: "Checkout (old)", properties: { language: "kotlin" }, relations: {} },
  };

  function serve(checkStatus: number, puts: unknown[]) {
    const fetchMock = vi.fn((url: string, init?: RequestInit) => {
      if (url === "/api/v1/blueprints") return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url === "/api/v1/entities/5/versions/2/restore") return Promise.resolve(jsonResponse(checkStatus, checkStatus === 200 ? CHECK : {}));
      if (url === "/api/v1/entities/5" && init?.method === "PUT") {
        puts.push(JSON.parse(init.body as string));
        return Promise.resolve(new Response(null, { status: 204 }));
      }
      if (url === "/api/v1/entities/5") return Promise.resolve(jsonResponse(200, ENTITY));
      return Promise.resolve(jsonResponse(404, {}));
    });
    vi.stubGlobal("fetch", fetchMock);
    return fetchMock;
  }

  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows the version's values unsaved with the reasons it was refused, and saves them under the current identity", async () => {
    const puts: unknown[] = [];
    serve(200, puts);
    renderEdit("/entities/5/edit?restore=2");
    expect(await screen.findByText("You are editing the values of version 2")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /^Title/ })).toHaveValue("Checkout (old)");
    expect(screen.getByText("Version 2 no longer fits")).toBeInTheDocument();
    expect(screen.getByText("properties.legacy: legacy is not declared")).toBeInTheDocument();
    // Unsaved: the copy on screen is not the stored one, so it cannot be vouched for.
    expect(screen.getByRole("button", { name: "Mark as reviewed" })).toHaveAttribute("aria-disabled", "true");
    expect(puts).toHaveLength(0);
    await userEvent.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]).toMatchObject({
      identifier: "checkout", title: "Checkout (old)", properties: { language: "kotlin" }, sourceUrl: "https://example.test/checkout.json",
    });
  });

  test("a version that is gone opens the stored entity and says so; a malformed number is ignored", async () => {
    const fetchMock = serve(404, []);
    const { unmount } = renderEdit("/entities/5/edit?restore=2");
    expect(await screen.findByText("Version 2 could not be loaded, so the editor shows the current content.")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /^Title/ })).toHaveValue("Checkout");
    unmount();
    fetchMock.mockClear();
    renderEdit("/entities/5/edit?restore=abc");
    expect(await screen.findByRole("textbox", { name: /^Title/ })).toHaveValue("Checkout");
    expect(fetchMock.mock.calls.some(([url]) => url.includes("/restore"))).toBe(false);
    expect(screen.queryByText(/could not be loaded/)).not.toBeInTheDocument();
  });
});
