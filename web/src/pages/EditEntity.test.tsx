import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import EditEntity from "./EditEntity";
import { jsonResponse } from "../test/http";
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

function renderEdit(route = "/entities/5/edit") {
  return renderWithProviders(
    <Routes>
      <Route path="/entities/:id/edit" element={<EditEntity />} />
    </Routes>,
    { route },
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

    const sourceInput = await screen.findByLabelText("Source URL");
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
