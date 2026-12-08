import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import type { EntityGraphEdge, EntityGraphNode } from "../api/entities";
import { blueprintResponse, entityResponse } from "../test/fixtures";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, within } from "../test/render";
import EntityMatrixDetails from "./EntityMatrixDetails";

function node(id: string, blueprint: string, identifier: string, title: string, entityId = 1): EntityGraphNode {
  return { id, entityId, blueprint, blueprintTitle: blueprint, identifier, title, findings: 0 };
}

function edge(sourceId: string, targetId: string, relation: string): EntityGraphEdge {
  return { sourceId, targetId, relation, hierarchies: [], ownership: false };
}

const ROW = node("service|checkout", "service", "checkout", "Checkout");
const COLUMN = node("service|payments", "service", "payments", "Payments");
const WORKLOAD = node("workload|checkout-api", "workload", "checkout-api", "Checkout API");
const API = node("api|payments-v1", "api", "payments-v1", "Payments API", 2);
const NODES = new Map([ROW, COLUMN, WORKLOAD, API].map((item) => [item.id, item]));
const BLUEPRINTS = [
  blueprintResponse({
    identifier: "workload",
    title: "Workload",
    relations: {
      consumes: {
        title: "Consumes API",
        description: "Calls this API at runtime.",
        target: "api",
        required: false,
        many: true,
      },
    },
    calculationProperties: {
      risk: { title: "Risk", type: "string", calculation: ".properties.risk", colorized: false },
    },
  }),
  blueprintResponse({ id: 2, identifier: "api", title: "API" }),
];

function renderDetails(
  dependencies: readonly EntityGraphEdge[] = [edge(WORKLOAD.id, API.id, "consumes")],
  onClose = vi.fn(),
) {
  return {
    onClose,
    ...renderWithProviders(
      <EntityMatrixDetails
        row={ROW}
        column={COLUMN}
        dependencies={dependencies}
        nodesById={NODES}
        blueprints={BLUEPRINTS}
        onClose={onClose}
      />,
      { route: "/entity-matrix" },
    ),
  };
}

describe("EntityMatrixDetails", () => {
  beforeEach(() => vi.clearAllMocks());
  afterEach(() => vi.unstubAllGlobals());

  test("describes an aggregated relation using its concrete endpoints and blueprint definition", () => {
    renderDetails();
    const dialog = screen.getByRole("dialog", { name: "Checkout (checkout) → Payments (payments)" });

    expect(within(dialog).getByText("1 dependency")).toBeInTheDocument();
    expect(within(dialog).getByRole("heading", { name: "Consumes API" })).toBeInTheDocument();
    expect(within(dialog).getByText("workload / consumes", { selector: "code" })).toBeInTheDocument();
    expect(within(dialog).getByText("Calls this API at runtime.")).toBeInTheDocument();
    expect(within(dialog).getByText("Multiple targets allowed")).toBeInTheDocument();
    expect(within(dialog).getByText("Optional")).toBeInTheDocument();
    expect(within(dialog).getByRole("link", { name: "checkout-api" })).toHaveAttribute("href", "/entities/workload/checkout-api");
    expect(within(dialog).getByRole("link", { name: "payments-v1" })).toHaveAttribute("href", "/entities/api/payments-v1");
  });

  test("shows an explicit empty result and closes with Escape", async () => {
    const user = userEvent.setup();
    const { onClose } = renderDetails([]);

    expect(screen.getByText("There are no dependencies in this direction with the current filters.")).toBeInTheDocument();
    await user.keyboard("{Escape}");
    expect(onClose).toHaveBeenCalledOnce();
  });

  test("loads concrete endpoint properties only when expanded", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn((url: string) => {
      if (url === "/api/v1/entities/1") {
        return Promise.resolve(jsonResponse(200, entityResponse({ id: 1, blueprint: "workload", identifier: "checkout-api", properties: { contractVersion: "2026-10", risk: "high" } })));
      }
      if (url === "/api/v1/entities/2") {
        return Promise.resolve(jsonResponse(200, entityResponse({ id: 2, blueprint: "api", identifier: "payments-v1", properties: {} })));
      }
      throw new Error(`Unexpected request: ${url}`);
    });
    vi.stubGlobal("fetch", fetchMock);
    renderDetails([edge(WORKLOAD.id, API.id, "consumes"), edge(WORKLOAD.id, API.id, "observes")]);

    expect(fetchMock).not.toHaveBeenCalled();
    const showButtons = screen.getAllByRole("button", { name: "Show entity properties" });
    await user.click(showButtons[0]);
    expect(await screen.findByText("2026-10")).toBeInTheDocument();
    expect(screen.getByText("Risk")).toBeInTheDocument();
    expect(screen.getByText("Properties of checkout-api")).toBeInTheDocument();
    expect(screen.getByText("Properties of payments-v1")).toBeInTheDocument();
    expect(screen.getByText("This entity has no properties.")).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: "Hide entity properties" })).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Show entity properties" }));
    expect(screen.getAllByRole("button", { name: "Hide entity properties" })).toHaveLength(1);
  });

  test("keeps stale graph edges understandable when their definition or endpoint is unavailable", () => {
    const unknownTarget = edge(WORKLOAD.id, "api|gone", "removedRelation");
    renderDetails([unknownTarget]);
    const dialog = screen.getByRole("dialog");

    expect(within(dialog).getByRole("heading", { name: "removedRelation" })).toBeInTheDocument();
    expect(within(dialog).getByText("The relation definition is unavailable.")).toBeInTheDocument();
    expect(within(dialog).getByText("api|gone")).toBeInTheDocument();
  });

  test("paginates a long dependency list so only one bounded page is mounted", async () => {
    const user = userEvent.setup();
    const dependencies = Array.from({ length: 26 }, (_, index) => edge(WORKLOAD.id, API.id, `relation-${index + 1}`));
    renderDetails(dependencies);

    expect(screen.getAllByRole("article")).toHaveLength(20);
    await user.click(screen.getByRole("button", { name: "2" }));
    expect(screen.getAllByRole("article")).toHaveLength(6);
    expect(screen.queryByRole("heading", { name: "relation-1" })).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "relation-26" })).toBeInTheDocument();
  });
});
