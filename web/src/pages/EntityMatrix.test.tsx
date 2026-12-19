import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { EntityGraph, EntityGraphNode } from "../api/entities";
import { blueprintResponse } from "../test/fixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders, screen, within } from "../test/render";
import EntityMatrix from "./EntityMatrix";

const entity = (blueprint: string, identifier: string, title: string, entityId: number): EntityGraphNode => ({
  blueprint, identifier, title, entityId, id: `${blueprint}|${identifier}`, blueprintTitle: blueprint, findings: 0,
});

const alpha = entity("service", "alpha", "Alpha", 1);
const beta = entity("service", "beta", "Beta", 2);
const job = entity("workload", "job", "Worker job", 3);

const graph: EntityGraph = {
  nodes: [beta, job, alpha],
  edges: [
    { sourceId: alpha.id, targetId: beta.id, relation: "peer", hierarchies: [], ownership: false },
    { sourceId: job.id, targetId: alpha.id, relation: "service", hierarchies: ["composition"], ownership: false },
    { sourceId: job.id, targetId: beta.id, relation: "cluster", hierarchies: ["deployment"], ownership: false },
    { sourceId: job.id, targetId: beta.id, relation: "calls", hierarchies: [], ownership: false },
  ],
};

const blueprints = [
  blueprintResponse({ id: 1, title: "Service", identifier: "service" }),
  blueprintResponse({ id: 2, title: "Workload", identifier: "workload", relations: {
    calls: { title: "Calls", target: "service", many: false, required: false },
  } }),
];

const hierarchies = [
  { id: 1, value: "composition", isDefault: false },
  { id: 2, value: "deployment", isDefault: false },
];

function renderMatrix({
  data = graph,
  dictionary = hierarchies,
  status = 200,
  registry = blueprints,
  overlay = { generatedAt: 1, due: [] as number[], overdue: [] as number[] } as {
    generatedAt: number;
    due: number[];
    overdue: number[];
  } | null,
} = {}) {
  const fetch = mockFetch([
    { match: "/api/v1/entities/review-status", respond: overlay ? { status: 200, body: overlay } : { status: 500, body: {} } },
    { match: "/api/v1/blueprints", respond: { status: 200, body: { items: registry } } },
    { match: "/api/v1/dictionaries/hierarchies", respond: { status: 200, body: { items: dictionary } } },
    { match: "/api/v1/entities/graph", respond: { status, body: data } },
  ]);
  vi.stubGlobal("fetch", fetch);
  renderWithProviders(<EntityMatrix />, { route: "/entity-matrix" });
  return fetch;
}

async function chooseService(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole("combobox", { name: "Blueprint" }));
  await user.click(await screen.findByRole("option", { name: "Service (service)" }));
}

describe("Entity matrix", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  it("marks a due or overdue entity in its row and column headers, with one overlay request and unchanged names", async () => {
    const fetch = renderMatrix({ overlay: { generatedAt: 1, due: [2], overdue: [1] } });
    const user = userEvent.setup();
    await chooseService(user);
    const table = await screen.findByRole("table", { name: "Entity dependencies" });

    // Alpha (overdue) and Beta (due) each head one row and one column.
    await within(table).findAllByRole("img", { name: "Review overdue" });
    expect(within(table).getAllByRole("img", { name: "Review overdue" })).toHaveLength(2);
    expect(within(table).getAllByRole("img", { name: "Review due" })).toHaveLength(2);
    const [alphaRow] = within(table).getAllByRole("rowheader");
    expect(within(alphaRow).getByRole("img", { name: "Review overdue" })).toBeInTheDocument();
    // Text, native titles and the cell names do not move.
    expect(within(table).getAllByRole("rowheader").map((header) => header.textContent)).toEqual(["Alphaalpha", "Betabeta"]);
    expect(alphaRow.querySelector("[title]")).toHaveAttribute("title", "Alpha (alpha)");
    expect(within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 3 dependencies" })).toBeVisible();
    expect(fetch.mock.calls.filter(([url]) => url === "/api/v1/entities/review-status")).toHaveLength(1);
  });

  it("a failed review overlay leaves the matrix drawn without markers", async () => {
    renderMatrix({ overlay: null });
    const user = userEvent.setup();
    await chooseService(user);
    const table = await screen.findByRole("table", { name: "Entity dependencies" });
    expect(within(table).getAllByRole("rowheader")).toHaveLength(2);
    expect(within(table).queryByRole("img")).not.toBeInTheDocument();
  });

  it("loads the entire graph only after blueprint selection and shows directional counts", async () => {
    const fetch = renderMatrix();
    expect(await screen.findByText("Choose a blueprint to compare its entities.")).toBeInTheDocument();
    expect(fetch.mock.calls.map(([url]) => url)).not.toContain("/api/v1/entities/graph");
    const user = userEvent.setup();
    await chooseService(user);
    const table = await screen.findByRole("table", { name: "Entity dependencies" });
    expect(fetch.mock.calls.map(([url]) => url)).toContain("/api/v1/entities/graph");
    expect(within(table).getAllByRole("rowheader").map((header) => header.textContent)).toEqual(["Alphaalpha", "Betabeta"]);
    expect(within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 3 dependencies" })).toBeVisible();
    expect(within(table).getByRole("button", { name: "Beta (beta) → Alpha (alpha): 0 dependencies" })).toBeVisible();

    await user.click(screen.getByRole("button", { name: "Relation types" }));
    await user.click(screen.getByRole("checkbox", { name: "Workload · Calls (workload / calls)" }));
    expect(within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 2 dependencies" })).toBeVisible();
    await user.keyboard("{Escape}");
    await user.click(screen.getByRole("switch", { name: "Include descendant relations" }));
    expect(within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 1 dependency" })).toBeVisible();
  });

  it("uses the picked hierarchy and opens the filtered cell as a dialog", async () => {
    renderMatrix();
    const user = userEvent.setup();
    await chooseService(user);
    await screen.findByRole("table");
    await user.click(screen.getByRole("combobox", { name: "Hierarchy" }));
    await user.click(screen.getByRole("option", { name: "deployment" }));
    await user.click(screen.getByRole("button", { name: "Beta (beta) → Alpha (alpha): 1 dependency" }));
    const details = await screen.findByRole("dialog", { name: "Beta (beta) → Alpha (alpha)" });
    expect(within(details).getByText("Worker job")).toBeVisible();
    expect(within(details).getByRole("link", { name: "job" })).toHaveAttribute("href", "/entities/workload/job");
    expect(within(details).getByRole("link", { name: "alpha" })).toHaveAttribute("href", "/entities/service/alpha");
  });

  it("counts direct relations without a configured hierarchy", async () => {
    renderMatrix({ dictionary: [] });
    await chooseService(userEvent.setup());
    expect(await screen.findByRole("button", { name: "Alpha (alpha) → Beta (beta): 1 dependency" })).toBeVisible();
    expect(screen.getByRole("switch", { name: "Include descendant relations" })).toBeDisabled();
  });

  it("allows different windows on the same axis list", async () => {
    const nodes = Array.from({ length: 41 }, (_, i) => {
      const name = `Item ${String(i + 1).padStart(2, "0")}`;
      return entity("service", `item-${i + 1}`, name, i + 1);
    });
    renderMatrix({ data: { nodes, edges: [{ sourceId: nodes[0].id, targetId: nodes.at(-1)!.id,
      relation: "peer", hierarchies: [], ownership: false }] } });
    const user = userEvent.setup();
    await chooseService(user);
    const table = await screen.findByRole("table");
    expect(within(table).queryByRole("columnheader", { name: /Item 41/ })).not.toBeInTheDocument();
    const columnPages = screen.getByRole("navigation", { name: "Target columns" });
    await user.click(within(columnPages).getByRole("button", { name: "Last page" }));
    expect(within(table).getByRole("button", { name: "Item 01 (item-1) → Item 41 (item-41): 1 dependency" })).toBeVisible();
  });

  it("uses the chosen hierarchy to group both axes and associate all headers with a dependency cell", async () => {
    const gamma = entity("service", "gamma", "Gamma", 3);
    const orion = entity("system", "orion", "Orion", 4);
    const vega = entity("system", "vega", "Vega", 5);
    const parent = (source: EntityGraphNode, target: EntityGraphNode, hierarchy: string) => ({
      sourceId: source.id, targetId: target.id, relation: hierarchy, hierarchies: [hierarchy], ownership: false,
    });
    renderMatrix({ data: {
      nodes: [alpha, beta, gamma, orion, vega],
      edges: [
        graph.edges[0],
        parent(alpha, vega, "composition"),
        parent(beta, orion, "composition"),
        parent(gamma, orion, "composition"),
        parent(alpha, vega, "deployment"),
        parent(beta, vega, "deployment"),
      ],
    } });
    const user = userEvent.setup();
    await chooseService(user);
    const table = await screen.findByRole("table", { name: "Entity dependencies" });
    const axisHeaders = (scope: string) => [...table.querySelectorAll(`th[scope="${scope}"]`)];
    const titles = (scope: string) => axisHeaders(scope).map((header) => header.textContent);

    expect(titles("colgroup")).toEqual(["Orionorion", "Vegavega"]);
    expect(titles("rowgroup")).toEqual(["Orionorion", "Vegavega"]);
    expect(titles("col")).toEqual(["Betabeta", "Gammagamma", "Alphaalpha"]);
    expect(titles("row")).toEqual(titles("col"));
    expect(axisHeaders("colgroup")[0]).toHaveAttribute("colspan", "2");
    expect(axisHeaders("rowgroup")[0]).toHaveAttribute("rowspan", "2");
    const dependency = within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 1 dependency" });
    expect(dependency).toHaveAccessibleDescription("Coupling · No shared parent");
    const cell = dependency.closest("td");
    expect(cell).toHaveAttribute("data-category", "coupling");
    const headerIds = cell?.getAttribute("headers")?.split(" ") ?? [];
    expect(headerIds.map((id) => document.getElementById(id)?.textContent)).toEqual([
      "Vegavega", "Alphaalpha", "Orionorion", "Betabeta",
    ]);

    // Both headers remain grouped when only direct dependencies are counted.
    await user.click(screen.getByRole("switch", { name: "Include descendant relations" }));
    expect(titles("rowgroup")).toEqual(["Orionorion", "Vegavega"]);
    await user.click(screen.getByRole("combobox", { name: "Hierarchy" }));
    await user.click(screen.getByRole("option", { name: "deployment" }));
    expect(titles("colgroup")).toEqual(["Vegavega", "No parent"]);
    expect(titles("rowgroup")).toEqual(["Vegavega", "No parent"]);
    expect(titles("row")).toEqual(["Alphaalpha", "Betabeta", "Gammagamma"]);
    const cohesion = within(table).getByRole("button", { name: "Alpha (alpha) → Beta (beta): 1 dependency" });
    expect(cohesion).toHaveAccessibleDescription("Cohesion · Shared parent");
    expect(cohesion.closest("td")).toHaveAttribute("data-category", "cohesion");
    await user.click(cohesion);
    expect(within(await screen.findByRole("dialog")).getByText("Cohesion · Shared parent")).toBeVisible();
  });

  it("hides empty axes before paging and updates them when filters change", async () => {
    const nodes = Array.from({ length: 41 }, (_, i) => {
      const name = `Item ${String(i + 1).padStart(2, "0")}`;
      return entity("service", `item-${i + 1}`, name, i + 1);
    });
    renderMatrix({ data: { nodes, edges: [{ sourceId: nodes[0].id, targetId: nodes[40].id,
      relation: "peer", hierarchies: [], ownership: false }] } });
    const user = userEvent.setup();
    await chooseService(user);
    const hideEmpty = await screen.findByRole("checkbox", { name: "Hide empty rows and columns" });
    expect(hideEmpty).not.toBeChecked();
    await user.click(within(screen.getByRole("navigation", { name: "Source rows" })).getByRole("button", { name: "Last page" }));
    await user.click(hideEmpty);
    const table = screen.getByRole("table");
    expect([...table.querySelectorAll('th[scope="row"]')].map((header) => header.textContent)).toEqual(["Item 01item-1"]);
    expect([...table.querySelectorAll('th[scope="col"]')].map((header) => header.textContent)).toEqual(["Item 41item-41"]);
    expect(within(table).getByRole("button", { name: "Item 01 (item-1) → Item 41 (item-41): 1 dependency" })).toBeVisible();
    expect(screen.queryByRole("navigation", { name: "Source rows" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Relation types" }));
    await user.click(screen.getByRole("checkbox", { name: "Service · peer (service / peer)" }));
    await user.keyboard("{Escape}");
    expect(screen.getByRole("status")).toHaveTextContent("No dependencies match the current filters.");
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    await user.click(hideEmpty);
    expect(screen.getByRole("table")).toBeVisible();
  });

  it("disambiguates repeated blueprint, relation and entity titles by identifier", async () => {
    const relation = { title: "Uses", target: "service", many: false, required: false };
    renderMatrix({
      registry: [
        blueprintResponse({ id: 1, title: "Service", identifier: "service", relations: { peer: relation, fallback: relation } }),
        blueprintResponse({ id: 2, title: "Service", identifier: "external-service" }),
      ],
      data: {
        nodes: [{ ...alpha, title: "API" }, { ...beta, title: "API" }],
        edges: [graph.edges[0], { ...graph.edges[0], relation: "fallback" }],
      },
    });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("combobox", { name: "Blueprint" }));
    expect(screen.getByRole("option", { name: "Service (external-service)" })).toBeVisible();
    await user.click(screen.getByRole("option", { name: "Service (service)" }));
    expect(await screen.findByRole("button", { name: "API (alpha) → API (beta): 2 dependencies" })).toBeVisible();
    expect(screen.getByRole("button", { name: "API (beta) → API (alpha): 0 dependencies" })).toBeVisible();
    await user.click(screen.getByRole("button", { name: "Relation types" }));
    expect(screen.getByRole("checkbox", { name: "Service · Uses (service / fallback)" })).toBeChecked();
    await user.click(screen.getByRole("checkbox", { name: "Service · Uses (service / peer)" }));
    await user.keyboard("{Escape}");
    await user.click(screen.getByRole("button", { name: "API (alpha) → API (beta): 1 dependency" }));
    const details = await screen.findByRole("dialog", { name: "API (alpha) → API (beta)" });
    expect(within(details).getByText("service / fallback")).toBeVisible();
  });

  it("distinguishes an empty blueprint from a failed graph load", async () => {
    renderMatrix({ data: { nodes: [], edges: [] } });
    await chooseService(userEvent.setup());
    expect(await screen.findByText("There are no entities for this blueprint.")).toBeVisible();
  });

  it("shows a safe graph read failure", async () => {
    renderMatrix({ status: 429 });
    await chooseService(userEvent.setup());
    expect(await screen.findByRole("alert")).toHaveTextContent("429");
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });
});
