import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import EntityErrors from "./EntityErrors";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";
import { stubVirtualLayout } from "../test/virtualLayout";
import { blueprintResponse, entityErrorsReport } from "../test/fixtures";

const TOKEN_KEY = "toadie.auth.token";
const ROLES_KEY = "toadie.auth.roles";
const USER_ID_KEY = "toadie.auth.userId";

type FetchMock = ReturnType<typeof vi.fn>;

const BLUEPRINTS = [
  blueprintResponse({ id: 1, identifier: "service", title: "Service" }),
  blueprintResponse({ id: 2, identifier: "team", title: "Team" }),
];

const REPORT = entityErrorsReport({
  entities: [
    {
      id: 10,
      blueprintId: 1,
      blueprint: "service",
      blueprintTitle: "Service",
      identifier: "checkout",
      title: "Checkout",
      team: ["platform"],
      findings: [
        { code: "REQUIRED_MISSING", field: "properties.name", message: "name is required on checkout" },
      ],
    },
    {
      id: 11,
      blueprintId: 1,
      blueprint: "service",
      blueprintTitle: "Service",
      identifier: "billing",
      title: "Billing",
      team: [],
      findings: [
        { code: "OWNERSHIP_UNRESOLVED", field: "team", message: "the inherited path resolved to nothing" },
      ],
    },
  ],
  blueprints: [
    {
      id: 2,
      identifier: "team",
      title: "Team",
      findings: [
        {
          code: "CALCULATION_COMPILE_FAILED",
          field: "calculationProperties.cost",
          message: "jq: error: syntax error, unexpected ...",
        },
      ],
    },
  ],
  savedQueries: [
    {
      id: 5,
      name: "broken-query",
      visibility: "PRIVATE",
      createdBy: 1,
      check: false,
      query: "MATCH (n:nope) RETURN n",
      diagnostics: [
        {
          code: "UNKNOWN_LABEL",
          message: "Unknown blueprint 'nope'",
          line: 1,
          column: 8,
          endLine: 1,
          endColumn: 12,
          suggestion: "service",
        },
      ],
    },
  ],
  checkedEntities: 2,
  checkedBlueprints: 2,
  checkedSavedQueries: 1,
});

function mockReport(mockFetch: FetchMock, body: unknown = REPORT, status = 200) {
  mockFetch.mockImplementation((url: string) => {
    if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
    if (url.startsWith("/api/v1/entities/errors")) return Promise.resolve(jsonResponse(status, body));
    return Promise.resolve(jsonResponse(404, {}));
  });
}

function PathProbe() {
  const location = useLocation();
  return <div data-testid="probe">{location.pathname}</div>;
}

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/ontology/errors" element={<EntityErrors />} />
      <Route path="/entity-graph" element={<PathProbe />} />
    </Routes>,
    { route: "/ontology/errors" },
  );
}

/** The number shown on a summary tile, located by the tile's label. */
function tileValue(label: string): string | null {
  const tile = document.querySelector(`[data-tile="${label}"]`)!;
  return tile.firstElementChild?.textContent ?? null;
}

describe("EntityErrors page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, "[]");
    localStorage.setItem(USER_ID_KEY, "1");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("renders the summary tiles and class chips from the unfiltered report", async () => {
    mockReport(mockFetch);
    renderPage();

    expect(await screen.findByText("Entities checked")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Errors" })).toBeInTheDocument();
    await waitFor(() => expect(tileValue("Entities checked")).toBe("2"));
    expect(tileValue("Blueprints checked")).toBe("2");
    expect(tileValue("Errors")).toBe("4");
    expect(screen.getByRole("checkbox", { name: "Stale" })).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "Ownership" })).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "Saved queries" })).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: "Computed properties" })).toBeInTheDocument();
  });

  test("a stale entity finding links to its editor and shows the red label", async () => {
    mockReport(mockFetch);
    renderPage();

    const link = await screen.findByRole("link", { name: "Edit checkout" });
    expect(link).toHaveAttribute("href", "/entities/10/edit");
    const badge = screen.getByText("Required property missing").closest("[class*='Badge-root']")!;
    expect(badge.getAttribute("style")).toContain("red");
  });

  test("ownership, computed, and saved-query findings show orange labels", async () => {
    mockReport(mockFetch);
    renderPage();

    expect(
      (await screen.findByText("Ownership unresolved")).closest("[class*='Badge-root']")!.getAttribute("style"),
    ).toContain("orange");
    expect(
      screen.getByText("Calculation does not compile").closest("[class*='Badge-root']")!.getAttribute("style"),
    ).toContain("orange");
    expect(
      screen.getByText("Unknown blueprint").closest("[class*='Badge-root']")!.getAttribute("style"),
    ).toContain("orange");
  });

  test("a stored conversion mapping renders its recomputed findings red and its drift orange, and the Conversion mappings chip hides it", async () => {
    const mappingReport = entityErrorsReport({
      mappings: [
        {
          id: 7,
          name: "Backstage catalog",
          findings: [{ code: "UNKNOWN_BLUEPRINT", path: "/pairs/2/blueprint", message: "no active blueprint 'ghost'" }],
          drift: [
            { code: "VOCABULARY_DRIFT", path: "/pairs/0/rules/5/backstage/label", message: "registry has bronze the rule lacks" },
          ],
        },
      ],
      checkedMappings: 1,
    });
    mockReport(mockFetch, mappingReport);
    renderPage();

    const row = (await screen.findByText("Backstage catalog")).closest("tr")!;
    expect(within(row).getByText("Mapping")).toBeInTheDocument();
    expect(within(row).getByText("/pairs/2/blueprint")).toBeInTheDocument();
    expect(within(row).getByText("/pairs/0/rules/5/backstage/label")).toBeInTheDocument();
    expect(within(row).getByText("Blocking")).toBeInTheDocument();
    expect(within(row).getByText("Drift")).toBeInTheDocument();
    // "Unknown blueprint" is also the saved-query code label in another namespace; scope to the row.
    expect(within(row).getByText("Unknown blueprint").closest("[class*='Badge-root']")!.getAttribute("style")).toContain("red");
    expect(within(row).getByText("Vocabulary drift").closest("[class*='Badge-root']")!.getAttribute("style")).toContain("orange");
    await waitFor(() => expect(tileValue("Errors")).toBe("2"));

    fireEvent.click(screen.getByRole("checkbox", { name: "Conversion mappings" }));
    expect(screen.queryByText("Backstage catalog")).not.toBeInTheDocument();
    expect(await screen.findByText(/no errors/i)).toBeInTheDocument();
  });

  test("a mapping row links to its editor for an admin and is plain text otherwise", async () => {
    const mappingReport = entityErrorsReport({
      mappings: [
        {
          id: 7,
          name: "Backstage catalog",
          findings: [{ code: "UNKNOWN_BLUEPRINT", path: "/pairs/2/blueprint", message: "no active blueprint 'ghost'" }],
          drift: [],
        },
      ],
      checkedMappings: 1,
    });
    mockReport(mockFetch, mappingReport);
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
    const { unmount } = renderPage();

    expect(await screen.findByRole("link", { name: "Edit Backstage catalog" })).toHaveAttribute(
      "href",
      "/ontology/mappings/7/edit",
    );
    unmount();

    localStorage.setItem(ROLES_KEY, "[]");
    mockReport(mockFetch, mappingReport);
    renderPage();
    expect(await screen.findByText("Backstage catalog")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Edit Backstage catalog" })).not.toBeInTheDocument();
  });

  test("a blueprint row links to its editor for an admin", async () => {
    mockReport(mockFetch);
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
    renderPage();

    const link = await screen.findByRole("link", { name: "Edit team" });
    expect(link).toHaveAttribute("href", "/blueprints/2/edit");
  });

  test("a non-admin sees the blueprint identifier as plain text", async () => {
    mockReport(mockFetch);
    renderPage();

    const row = (await screen.findByText("Calculation does not compile")).closest("tr")!;
    expect(screen.queryByRole("link", { name: "Edit team" })).not.toBeInTheDocument();
    expect(within(row).getByText("team")).toBeInTheDocument();
  });

  test("Open in graph writes the shared entity-query state and navigates to the Entity graph", async () => {
    mockReport(mockFetch);
    const user = userEvent.setup();
    renderPage();

    await user.click(await screen.findByRole("button", { name: "Open in graph" }));

    expect(await screen.findByTestId("probe")).toHaveTextContent("/entity-graph");
    expect(localStorage.getItem("toadie.viewSettings.entityQuery.account.1.text")).toBe(
      JSON.stringify("MATCH (n:nope) RETURN n"),
    );
    expect(localStorage.getItem("toadie.viewSettings.entityQuery.account.1.applied")).toBe(
      JSON.stringify("MATCH (n:nope) RETURN n"),
    );
    expect(localStorage.getItem("toadie.viewSettings.entityQuery.account.1.picked")).toBe(JSON.stringify("5"));
  });

  test("toggling the Stale chip filters rows client-side", async () => {
    mockReport(mockFetch);
    renderPage();
    await screen.findByText("Required property missing");

    fireEvent.click(screen.getByRole("checkbox", { name: "Stale" }));
    expect(screen.queryByText("Required property missing")).not.toBeInTheDocument();
    expect(screen.getByText("Ownership unresolved")).toBeInTheDocument();
    expect(tileValue("Errors")).toBe("3");

    fireEvent.click(screen.getByRole("checkbox", { name: "Stale" }));
    expect(await screen.findByText("Required property missing")).toBeInTheDocument();
    expect(tileValue("Errors")).toBe("4");
  });

  test("a check's matched entity is named after the query, its saved-query row is badged Check, and the Checks chip hides the entity row", async () => {
    const checkReport = entityErrorsReport({
      entities: [
        {
          id: 30,
          blueprintId: 1,
          blueprint: "service",
          blueprintTitle: "Service",
          identifier: "matched-service",
          title: "Matched",
          team: [],
          findings: [{ code: "CHECK_MATCHED", field: "Services without an owner", message: "Matched by the check" }],
        },
      ],
      savedQueries: [
        {
          id: 31,
          name: "Too wide check",
          visibility: "PUBLIC",
          createdBy: 9,
          query: "MATCH (n) RETURN n",
          check: true,
          diagnostics: [{ code: "CHECK_TOO_BROAD", message: "returned 1500" }],
        },
      ],
      checkedEntities: 1,
      checkedSavedQueries: 1,
      checkedChecks: 2,
    });
    mockReport(mockFetch, checkReport);
    renderPage();

    const badge = (await screen.findByText("Matched by a check")).closest("[class*='Badge-root']")!;
    expect(badge.getAttribute("style")).toContain("orange");
    expect(screen.getByText("Services without an owner")).toBeInTheDocument();
    expect(screen.getByText("Check too broad")).toBeInTheDocument();
    expect(screen.getByText("Check", { selector: "[class*='Badge-label']" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("checkbox", { name: "Checks" }));
    expect(screen.queryByText("Matched by a check")).not.toBeInTheDocument();
    // The check's own refusal is a saved-query diagnostic: it stays with the Saved queries chip.
    expect(screen.getByText("Check too broad")).toBeInTheDocument();
  });

  test("a SOURCE_MISSING finding renders the gray No source badge and its explanation, and the Source chip hides a row whose only finding it is", async () => {
    const sourceReport = entityErrorsReport({
      entities: [
        {
          id: 20,
          blueprintId: 1,
          blueprint: "service",
          blueprintTitle: "Service",
          identifier: "no-source",
          title: "No Source",
          team: [],
          findings: [{ code: "SOURCE_MISSING", field: "source", message: "This entity has no source reference" }],
        },
      ],
      checkedEntities: 1,
    });
    mockReport(mockFetch, sourceReport);
    renderPage();

    const badge = (await screen.findByText("No source")).closest("[class*='Badge-root']")!;
    expect(badge.getAttribute("style")).toContain("gray");
    expect(
      screen.getByText(
        "This entity or blueprint has no source reference — optional, but without one it cannot be re-synced.",
      ),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole("checkbox", { name: "Source" }));
    expect(screen.queryByText("No source")).not.toBeInTheDocument();
    expect(await screen.findByText(/no errors/i)).toBeInTheDocument();
  });

  test("a blueprint SOURCE_MISSING finding renders the gray No source badge and the Source chip hides that row", async () => {
    const sourceReport = entityErrorsReport({
      blueprints: [
        {
          id: 3,
          identifier: "unsourced",
          title: "Unsourced",
          findings: [{ code: "SOURCE_MISSING", field: "source", message: "This blueprint has no source reference" }],
        },
      ],
      checkedBlueprints: 1,
    });
    mockReport(mockFetch, sourceReport);
    renderPage();

    const badge = (await screen.findByText("No source")).closest("[class*='Badge-root']")!;
    expect(badge.getAttribute("style")).toContain("gray");

    fireEvent.click(screen.getByRole("checkbox", { name: "Source" }));
    expect(screen.queryByText("No source")).not.toBeInTheDocument();
    expect(await screen.findByText(/no errors/i)).toBeInTheDocument();
  });

  test("hiding every blueprint keeps saved-query diagnostics and their class chip independent", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
      if (url.startsWith("/api/v1/entities/errors")) {
        const report = url.includes("blueprint=%21")
          ? { ...REPORT, savedQueries: REPORT.savedQueries.map((row) => ({ ...row, name: "hidden-scope-query" })) }
          : REPORT;
        return Promise.resolve(jsonResponse(200, report));
      }
      return Promise.resolve(jsonResponse(404, {}));
    });
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("checkbox", { name: "service" });

    await user.click(screen.getByRole("checkbox", { name: "service" }));
    await user.click(screen.getByRole("checkbox", { name: "team" }));

    await waitFor(() =>
      expect(mockFetch).toHaveBeenCalledWith(
        expect.stringContaining("/api/v1/entities/errors?blueprint=%21"),
        expect.any(Object),
      ),
    );
    expect(await screen.findByText("hidden-scope-query")).toBeInTheDocument();
    expect(screen.queryByText("broken-query")).not.toBeInTheDocument();
    expect(screen.queryByText("Required property missing")).not.toBeInTheDocument();
    expect(screen.queryByText("Ownership unresolved")).not.toBeInTheDocument();
    expect(screen.queryByText("Calculation does not compile")).not.toBeInTheDocument();
    expect(screen.getByText("Unknown blueprint")).toBeInTheDocument();
    expect(tileValue("Errors")).toBe("1");

    await user.click(screen.getByRole("checkbox", { name: "Saved queries" }));
    expect(screen.queryByText("Unknown blueprint")).not.toBeInTheDocument();
    expect(screen.getByText(/no errors/i)).toBeInTheDocument();
    expect(tileValue("Errors")).toBe("0");

    await user.click(screen.getByRole("checkbox", { name: "Saved queries" }));
    expect(screen.getByText("Unknown blueprint")).toBeInTheDocument();
    expect(tileValue("Errors")).toBe("1");
  });

  describe("tier Focus (2.18.0)", () => {
    function serveTiered(tiers: Record<string, number | undefined>) {
      const blueprints = BLUEPRINTS.map((bp) => {
        const tier = tiers[bp.identifier];
        return tier === undefined ? bp : { ...bp, tiers: { blueprint: tier } };
      });
      mockFetch.mockImplementation((url: string) => {
        if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: blueprints }));
        if (url.startsWith("/api/v1/entities/errors")) return Promise.resolve(jsonResponse(200, REPORT));
        return Promise.resolve(jsonResponse(404, {}));
      });
    }

    function reportUrls(): string[] {
      return mockFetch.mock.calls
        .map(([url]) => url as string)
        .filter((url) => url.startsWith("/api/v1/entities/errors"));
    }

    test("a stored Focus narrows the report to the blueprints within it and dims the other pills", async () => {
      localStorage.setItem("toadie.viewSettings.entityErrors.filter.focusTier", "1");
      serveTiered({ service: 1 });
      renderPage();

      await waitFor(() => expect(reportUrls().length).toBeGreaterThan(0));
      expect(reportUrls().every((url) => url.includes("blueprint=service") && !url.includes("blueprint=team"))).toBe(true);
      expect(screen.getByRole("checkbox", { name: "team" }).closest("[data-out-of-focus]")).not.toBeNull();
      expect(screen.getByRole("checkbox", { name: "service" }).closest("[data-out-of-focus]")).toBeNull();
    });

    test("a Focus that excludes every blueprint asks for the match-nothing scope", async () => {
      localStorage.setItem("toadie.viewSettings.entityErrors.filter.focusTier", "1");
      serveTiered({ service: 3 });
      renderPage();

      await waitFor(() => expect(reportUrls().some((url) => url.includes("blueprint=%21"))).toBe(true));
      expect(await screen.findByText("Unknown blueprint")).toBeInTheDocument();
      expect(screen.queryByText("Required property missing")).not.toBeInTheDocument();
    });
  });

  describe("ADR rule rows (2.39.0)", () => {
    const RULES_REPORT = entityErrorsReport({
      rules: [
        {
          key: "ADR-0042",
          name: "Services expose a health endpoint",
          status: "ACTIVE",
          url: "https://hammurabi.example/adr/42",
          scopeHealth: "SCOPE_EMPTY",
          lastReconciledAt: 1_700_000_000_000,
        },
        {
          key: "ADR-0007",
          name: "<b>Bold</b> rule",
          status: "ACTIVE",
          url: "https://hammurabi.example/adr/7",
          scopeHealth: "SCOPE_INVALID",
        },
      ],
      checkedRules: 2,
    });

    function serve(enabled: boolean, report = RULES_REPORT) {
      mockFetch.mockImplementation((url: string) => {
        if (url.startsWith("/api/v1/blueprints")) return Promise.resolve(jsonResponse(200, { items: BLUEPRINTS }));
        if (url.startsWith("/api/v1/entities/errors")) return Promise.resolve(jsonResponse(200, report));
        if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled }));
        return Promise.resolve(jsonResponse(404, {}));
      });
    }

    test("each rule is a row: the key links to its Conformance page, the localized scope-health code explains itself, and the ADR is linked out", async () => {
      serve(true);
      renderPage();

      const row = (await screen.findByRole("link", { name: "ADR-0042" })).closest("tr")!;
      expect(within(row).getByRole("link", { name: "ADR-0042" })).toHaveAttribute("href", "/ontology/conformance/ADR-0042");
      expect(within(row).getByText("Rule")).toBeInTheDocument();
      expect(within(row).getByText("Services expose a health endpoint")).toBeInTheDocument();
      const badge = within(row).getByText("Scope empty").closest("[class*='Badge-root']")!;
      expect(badge.getAttribute("style")).toContain("orange");
      expect(within(row).getByText(/No entity is in the rule's scope/)).toBeInTheDocument();
      expect(within(row).getByRole("link", { name: "Open ADR (hammurabi.example): ADR-0042, opens in a new tab" })).toHaveAttribute(
        "href",
        "https://hammurabi.example/adr/42",
      );
      const invalid = screen.getByRole("link", { name: "ADR-0007" }).closest("tr")!;
      expect(within(invalid).getByText("Scope invalid")).toBeInTheDocument();
      // A rule's own text is never interpreted as markup.
      expect(within(invalid).getByText("<b>Bold</b> rule")).toBeInTheDocument();
      expect(document.querySelector("b")).toBeNull();
      await waitFor(() => expect(tileValue("Errors")).toBe("2"));
    });

    test("the ADR rules chip counts the rows and hides them when it is switched off", async () => {
      const user = userEvent.setup();
      serve(true);
      renderPage();

      const chip = await screen.findByRole("checkbox", { name: "ADR rules" });
      expect(chip).toBeChecked();
      await screen.findByRole("link", { name: "ADR-0042" });
      await user.click(chip);
      await waitFor(() => expect(screen.queryByRole("link", { name: "ADR-0042" })).not.toBeInTheDocument());
      await waitFor(() => expect(tileValue("Errors")).toBe("0"));
    });

    test("rule rows in a report are not shown while the status probe says disabled", async () => {
      serve(false);
      renderPage();

      await screen.findByRole("checkbox", { name: "Stale" });
      await waitFor(() => expect(mockFetch).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));
      expect(screen.queryByRole("link", { name: "ADR-0042" })).not.toBeInTheDocument();
      await waitFor(() => expect(tileValue("Errors")).toBe("0"));
    });

    test("without conformance there is no ADR rules chip", async () => {
      serve(false, entityErrorsReport());
      renderPage();

      await screen.findByRole("checkbox", { name: "Stale" });
      await waitFor(() => expect(mockFetch).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));
      expect(screen.queryByRole("checkbox", { name: "ADR rules" })).not.toBeInTheDocument();
    });
  });

  test("shows an alert when the report fails to load", async () => {
    mockReport(mockFetch, { title: "boom", status: 500 }, 500);
    renderPage();

    expect(await screen.findByText("Failed to load the ontology errors report")).toBeInTheDocument();
  });

  test("the loading spinner is named for assistive tech, not an aria-label on a bare span", async () => {
    let release!: () => void;
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    mockFetch.mockImplementation(async (url: string) => {
      if (url.startsWith("/api/v1/blueprints")) return jsonResponse(200, { items: BLUEPRINTS });
      if (url.startsWith("/api/v1/entities/errors")) {
        await held;
        return jsonResponse(200, REPORT);
      }
      return jsonResponse(404, {});
    });
    renderPage();

    expect(await screen.findByRole("status")).toBeInTheDocument();
    release();
    await screen.findByText("Required property missing");
  });

  describe("a long report (above the virtualization threshold)", () => {
    const pad = (i: number) => String(i).padStart(3, "0");
    // 250 entity + 100 blueprint + 60 saved-query rows: 410, concatenated into one windowed list.
    const BIG_REPORT = entityErrorsReport({
      entities: Array.from({ length: 250 }, (_, i) => ({
        id: 1000 + i,
        blueprintId: 1,
        blueprint: "service",
        blueprintTitle: "Service",
        identifier: `svc-${pad(i)}`,
        title: `Svc ${pad(i)}`,
        team: [],
        findings: [{ code: "REQUIRED_MISSING", field: "properties.name", message: "name is required" }],
      })),
      blueprints: Array.from({ length: 100 }, (_, i) => ({
        id: 2000 + i,
        identifier: `bp-${pad(i)}`,
        title: `Bp ${pad(i)}`,
        findings: [{ code: "CALCULATION_COMPILE_FAILED", field: "calculationProperties.cost", message: "syntax error" }],
      })),
      savedQueries: Array.from({ length: 60 }, (_, i) => ({
        id: 3000 + i,
        name: `query-${pad(i)}`,
        visibility: "PRIVATE" as const,
        createdBy: 1,
        check: false,
        query: "MATCH (n:nope) RETURN n",
        diagnostics: [{ code: "UNKNOWN_LABEL", message: "Unknown blueprint", line: 1, column: 8, endLine: 1, endColumn: 12 }],
      })),
      checkedEntities: 250,
      checkedBlueprints: 100,
      checkedSavedQueries: 60,
    });

    beforeEach(() => {
      stubVirtualLayout(72);
    });

    afterEach(() => {
      vi.restoreAllMocks();
    });

    test("mounts only the rows in view, with a sticky header and hidden spacers", async () => {
      mockReport(mockFetch, BIG_REPORT);
      renderPage();

      expect(await screen.findByText("svc-000")).toBeInTheDocument();
      const table = screen.getByRole("table", { name: "Errors" });
      expect(table.querySelector("thead")).toHaveAttribute("data-sticky");
      // 250 + 100 + 60 rows plus the header row.
      expect(table).toHaveAttribute("aria-rowcount", "411");
      expect(screen.getByText("svc-000").closest("tr")).toHaveAttribute("aria-rowindex", "2");
      const rendered = within(table).getAllByRole("row").length;
      expect(rendered).toBeGreaterThan(5);
      expect(rendered).toBeLessThan(100);
      // The tail of the concatenated list (saved queries) is not mounted.
      expect(screen.queryByText("query-059")).not.toBeInTheDocument();
      expect(table.querySelectorAll("tbody > tr[aria-hidden='true']").length).toBeGreaterThan(0);
    });

    test("the plain report keeps the unwindowed table", async () => {
      mockReport(mockFetch);
      renderPage();

      await screen.findByText("Required property missing");
      const table = screen.getByRole("table", { name: "Errors" });
      expect(table.querySelector("thead")).not.toHaveAttribute("data-sticky");
      expect(table.querySelectorAll("tr[aria-hidden='true']")).toHaveLength(0);
      expect(table).not.toHaveAttribute("aria-rowcount");
      expect(table.querySelector("[aria-rowindex]")).toBeNull();
    });
  });
});
