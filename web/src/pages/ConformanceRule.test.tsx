import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import ConformanceRule from "./ConformanceRule";
import { conformanceLatest, conformanceRecord, conformanceRule, conformanceSummary, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { readStoredJson, writeStoredJson } from "../hooks/useStoredState";
import { renderWithProviders } from "../test/render";

const toast = vi.hoisted(() => vi.fn());
vi.mock("../utils/toast", () => ({ showSuccessToast: toast }));

function PathProbe() {
  return <div data-testid="probe">{useLocation().pathname}</div>;
}

const RECORDS = [
  conformanceRecord({ entity: { id: 5, identifier: "checkout", title: "Checkout", team: "platform" }, status: "UNKNOWN" }),
  conformanceRecord({ entity: { id: 6, blueprint: "api", identifier: "billing-api", title: "Billing", team: null }, status: "ADOPTING" }),
];

const SUMMARY = conformanceSummary({
  total: 3,
  byStatus: { COMPLIANT: 0, NON_COMPLIANT: 0, ADOPTING: 1, EXEMPT: 0, NOT_APPLICABLE: 0, UNKNOWN: 2, STALE: 0 },
  byTeam: [
    { team: "platform", total: 2, byStatus: { UNKNOWN: 2 } },
    { team: null, total: 1, byStatus: { ADOPTING: 1 } },
  ],
  undetermined: 4,
});

function renderRule(routes: MockRoute[] = [], key = "ADR-0042") {
  // The first matching route wins, so a test's own routes go before the defaults.
  const fetchStub = mockFetch([
    ...routes,
    { match: `/api/v1/conformance/rules/${key}`, respond: { status: 200, body: conformanceRule({ key }) } },
    { match: `/api/v1/conformance/rules/${key}/summary`, respond: { status: 200, body: SUMMARY } },
    { match: `/api/v1/conformance/rules/${key}/records`, respond: { status: 200, body: pageOf(RECORDS) } },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  renderWithProviders(
    <Routes>
      <Route path="/ontology/conformance" element={<PathProbe />} />
      <Route path="/ontology/conformance/:key" element={<ConformanceRule />} />
      <Route path="/entities/:blueprint/:identifier" element={<PathProbe />} />
      <Route path="/entity-graph" element={<PathProbe />} />
    </Routes>,
    { route: `/ontology/conformance/${key}` },
  );
  return fetchStub;
}

const tile = (label: string) => document.querySelector(`[data-tile="${label}"]`)!.firstElementChild!.textContent;

describe("ConformanceRule page", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a due or overdue entity in the records table wears the review marker beside its identifier, by entity id", async () => {
    const stub = renderRule([
      {
        match: "/api/v1/entities/review-status",
        respond: { status: 200, body: { generatedAt: 1, due: [6], overdue: [5] } },
      },
    ]);
    const checkout = (await screen.findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(await within(checkout).findByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    const billing = screen.getByRole("link", { name: "billing-api" }).closest("tr")!;
    expect(within(billing).getByRole("img", { name: /^Review due/ })).toBeInTheDocument();
    expect(stub.mock.calls.filter(([url]) => url === "/api/v1/entities/review-status")).toHaveLength(1);
  });

  test("a failed review overlay shows no marker in the records table", async () => {
    const stub = renderRule([{ match: "/api/v1/entities/review-status", respond: { status: 500, body: {} } }]);
    await screen.findByRole("link", { name: "checkout" });
    await waitFor(() => expect(stub.mock.calls.some(([url]) => url === "/api/v1/entities/review-status")).toBe(true));
    expect(screen.queryByRole("img", { name: /^Review / })).not.toBeInTheDocument();
  });

  test("the header names the rule, links out to its ADR and shows the status, health, mode and comply-by date", async () => {
    renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042",
        respond: {
          status: 200,
          body: conformanceRule({
            supersededBy: "ADR-0043",
            scopeHealth: "SCOPE_DROPPED",
            enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "" }, complyBy: "2027-01-31" },
          }),
        },
      },
    ]);

    // The heading is already there while the rule loads; the name only arrives with the rule.
    expect(await screen.findByText("Services expose a health endpoint")).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 2, name: "ADR-0042" })).toBeInTheDocument();
    const adr = screen.getByRole("link", { name: "Open ADR (hammurabi.example): ADR-0042, opens in a new tab" });
    expect(adr).toHaveAttribute("href", "https://hammurabi.example/adr/42");
    expect(adr).toHaveAttribute("target", "_blank");
    expect(adr).toHaveAttribute("rel", "noreferrer");
    expect(screen.getByText("ACTIVE")).toBeInTheDocument();
    expect(screen.getByText("Scope shrank")).toBeInTheDocument();
    // The explanation is printed in full on the rule's own page, not only on hover.
    expect(screen.getByText(/Less than half of the previous entities are still in scope/)).toBeInTheDocument();
    expect(screen.getByText("Manual review")).toBeInTheDocument();
    expect(screen.getByText("2027-01-31")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "ADR-0043" })).toHaveAttribute("href", "/ontology/conformance/ADR-0043");
    expect(screen.getByRole("link", { name: "Back to rules" })).toHaveAttribute("href", "/ontology/conformance");
  });

  test("the summary shows the total, all seven status counts, the undetermined count and the per-team breakdown", async () => {
    renderRule();
    await waitFor(() => expect(tile("In scope")).toBe("3"));
    expect(tile("Unknown")).toBe("2");
    expect(tile("Adopting")).toBe("1");
    expect(tile("Compliant")).toBe("0");
    expect(tile("Non-compliant")).toBe("0");
    expect(tile("Exempt")).toBe("0");
    expect(tile("Not applicable")).toBe("0");
    expect(tile("Stale")).toBe("0");
    expect(tile("Undetermined")).toBe("4");

    const byTeam = screen.getByRole("table", { name: "By team" });
    const platform = within(byTeam).getByText("platform").closest("tr")!;
    expect(within(platform).getByText("Unknown 2")).toBeInTheDocument();
    const unowned = within(byTeam).getByText("Unowned").closest("tr")!;
    expect(within(unowned).getByText("Adopting 1")).toBeInTheDocument();
  });

  test("the records table lists each entity linked to its page, with team, status chip and a plain-text title", async () => {
    const user = userEvent.setup();
    renderRule();

    const table = await screen.findByRole("table", { name: "Entities in scope" });
    const checkout = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(within(checkout).getByRole("link", { name: "checkout" })).toHaveAttribute("href", "/entities/service/checkout");
    expect(within(checkout).getByText("platform")).toBeInTheDocument();
    expect(within(checkout).getByText("Unknown")).toBeInTheDocument();
    const billing = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
    expect(within(billing).getByText("api")).toBeInTheDocument();
    // One dash (the unowned team); the automated row has no result yet.
    expect(within(billing).getAllByText("—")).toHaveLength(1);
    expect(within(billing).getByText("Not checked yet")).toBeInTheDocument();
    expect(within(billing).getByText("Adopting")).toBeInTheDocument();

    await user.click(within(table).getByRole("link", { name: "checkout" }));
    expect(await screen.findByTestId("probe")).toHaveTextContent("/entities/service/checkout");
  });

  describe("waivers, overrides and reach (2.42.0)", () => {
    /** The value under a header fact's caption (the caption and the value share one labelled stack). */
    const findFact = async (caption: string) => {
      const label = await screen.findByText(caption);
      return label.parentElement!;
    };
    const stored = (field: string) => readStoredJson(`entityQuery.account.9.${field}`);

    const WAIVER = {
      waiverId: 7,
      until: "2099-03-13",
      reason: "Migrating off the legacy gateway.",
      approvedBy: "Grace Hopper",
      url: "https://hammurabi.example/waivers/7",
    };

    test("the header counts the rule's overrides", async () => {
      const override = {
        entity: { blueprint: "service", identifier: "checkout" },
        mode: "MANUAL" as const,
        automated: null,
        manual: { cadenceDays: 14, instructions: "Ask." },
      };
      renderRule([
        {
          match: "/api/v1/conformance/rules/ADR-0042",
          respond: { status: 200, body: conformanceRule({ overrides: [override, { ...override, entity: { blueprint: "api", identifier: "billing-api" } }] }) },
        },
      ]);
      expect(await findFact("Overrides")).toHaveTextContent(/^Overrides2$/);
    });

    test("a rule without overrides reads zero", async () => {
      renderRule();
      expect(await findFact("Overrides")).toHaveTextContent(/^Overrides0$/);
    });

    test("the records table has a Mode column that shows each record's own mode", async () => {
      renderRule([
        {
          match: "/api/v1/conformance/rules/ADR-0042/records",
          respond: {
            status: 200,
            body: pageOf([
              conformanceRecord({ entity: { id: 5, identifier: "checkout" }, mode: "AUTOMATED" }),
              conformanceRecord({ entity: { id: 6, identifier: "billing-api", blueprint: "api" }, mode: "MANUAL", dueOn: "2099-01-01" }),
            ]),
          },
        },
      ]);
      const table = await screen.findByRole("table", { name: "Entities in scope" });
      expect(within(table).getByRole("columnheader", { name: "Mode" })).toBeInTheDocument();
      const automated = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
      expect(within(automated).getByText("Automated")).toBeInTheDocument();
      const manual = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
      expect(within(manual).getByText("Manual review")).toBeInTheDocument();
    });

    test("a record whose newest runner result was discounted carries the badge", async () => {
      renderRule([
        {
          match: "/api/v1/conformance/rules/ADR-0042/records",
          respond: {
            status: 200,
            body: pageOf([
              conformanceRecord({ entity: { id: 5, identifier: "checkout" }, mode: "AUTOMATED", discounted: true }),
              conformanceRecord({ entity: { id: 6, identifier: "billing-api", blueprint: "api" }, mode: "AUTOMATED" }),
            ]),
          },
        },
      ]);
      const table = await screen.findByRole("table", { name: "Entities in scope" });
      const flagged = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
      expect(within(flagged).getByText("Discounted result ignored")).toBeInTheDocument();
      const plain = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
      expect(within(plain).queryByText("Discounted result ignored")).not.toBeInTheDocument();
    });

    test("an exempt record shows its waiver note and no due text", async () => {
      renderRule([
        {
          match: "/api/v1/conformance/rules/ADR-0042/records",
          respond: {
            status: 200,
            body: pageOf([
              conformanceRecord({ entity: { id: 5, identifier: "checkout" }, status: "EXEMPT", mode: "MANUAL", waiver: WAIVER }),
              conformanceRecord({ entity: { id: 6, identifier: "billing-api" }, status: "ADOPTING" }),
            ]),
          },
        },
      ]);
      const table = await screen.findByRole("table", { name: "Entities in scope" });
      const exempt = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
      expect(within(exempt).getByText("Exempt")).toBeInTheDocument();
      expect(within(exempt).getByText(/^Waived until /)).toBeInTheDocument();
      expect(within(exempt).getByText("Migrating off the legacy gateway.")).toBeInTheDocument();
      expect(within(exempt).getByText("Approved by")).toHaveTextContent("Approved by Grace Hopper");
      expect(within(exempt).getByRole("link", { name: /Open waiver \(hammurabi\.example\)/ })).toHaveAttribute("href", WAIVER.url);
      const plain = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
      expect(within(plain).queryByText(/Waived until/)).not.toBeInTheDocument();
    });

    test.each([
      ["In scope", "In scope of ADR-0042, shown in the Entity graph", "MATCH (n) WHERE 'ADR-0042' IN n.$rules RETURN n"],
      ["Violations", "Violations of ADR-0042, shown in the Entity graph", "MATCH (n) WHERE 'ADR-0042' IN n.$violations RETURN n"],
    ])("the %s link runs its query in the shared bar and opens the Entity graph", async (_label, name, query) => {
      localStorage.setItem("toadie.auth.userId", "9");
      const user = userEvent.setup();
      renderRule();
      const group = await screen.findByRole("group", { name: "Show in the Entity graph" });
      const link = within(group).getByRole("link", { name });
      expect(link).toHaveAttribute("href", "/entity-graph");

      await user.click(link);
      expect(await screen.findByTestId("probe")).toHaveTextContent("/entity-graph");
      expect(stored("text")).toBe(query);
      expect(stored("applied")).toBe(query);
      expect(stored("open")).toBe(true);
    });

    test("a click replaces a hand-typed draft, and a middle click runs the query too (a right click does not)", async () => {
      localStorage.setItem("toadie.auth.userId", "9");
      writeStoredJson("entityQuery.account.9.text", "MATCH (x) RETURN x");
      writeStoredJson("entityQuery.account.9.applied", "MATCH (x) RETURN x");
      const user = userEvent.setup();
      renderRule();
      const group = await screen.findByRole("group", { name: "Show in the Entity graph" });
      const violations = within(group).getByRole("link", { name: /^Violations/ });

      fireEvent(violations, new MouseEvent("auxclick", { bubbles: true, button: 2 }));
      expect(stored("text")).toBe("MATCH (x) RETURN x");
      fireEvent(violations, new MouseEvent("auxclick", { bubbles: true, button: 1 }));
      expect(stored("text")).toBe("MATCH (n) WHERE 'ADR-0042' IN n.$violations RETURN n");

      writeStoredJson("entityQuery.account.9.text", "MATCH (x) RETURN x");
      await user.click(within(group).getByRole("link", { name: /^In scope/ }));
      expect(stored("text")).toBe("MATCH (n) WHERE 'ADR-0042' IN n.$rules RETURN n");
      expect(stored("applied")).toBe("MATCH (n) WHERE 'ADR-0042' IN n.$rules RETURN n");
    });

    test("a rule that is not ACTIVE has no graph links", async () => {
      renderRule([
        { match: "/api/v1/conformance/rules/ADR-0042", respond: { status: 200, body: conformanceRule({ status: "WITHDRAWN" }) } },
      ]);
      await screen.findByText("WITHDRAWN");
      expect(screen.queryByRole("group", { name: "Show in the Entity graph" })).not.toBeInTheDocument();
    });
  });

  test("filtering by status and by team asks the server, from page 1", async () => {
    const user = userEvent.setup();
    const fetchStub = renderRule();
    await screen.findByRole("link", { name: "checkout" });

    await user.click(screen.getByLabelText("Status", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Unknown" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith(
        "/api/v1/conformance/rules/ADR-0042/records?status=UNKNOWN&page=1&pageSize=20",
        expect.anything(),
      ),
    );

    await user.click(screen.getByLabelText("Team", { selector: "input" }));
    // The unowned bucket is not a team value, so only real teams are offered.
    expect(screen.queryByRole("option", { name: "Unowned" })).not.toBeInTheDocument();
    await user.click(await screen.findByRole("option", { name: "platform" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith(
        "/api/v1/conformance/rules/ADR-0042/records?status=UNKNOWN&team=platform&page=1&pageSize=20",
        expect.anything(),
      ),
    );
  });

  test("a NOT_APPLICABLE record reads 'Not applicable', and the status filter offers it and asks the server for it (A-CR-1)", async () => {
    const user = userEvent.setup();
    const fetchStub = renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042/summary",
        respond: {
          status: 200,
          body: conformanceSummary({
            total: 4,
            byStatus: { COMPLIANT: 1, NON_COMPLIANT: 0, ADOPTING: 0, EXEMPT: 0, NOT_APPLICABLE: 3, UNKNOWN: 0, STALE: 0 },
          }),
        },
      },
      {
        match: "/api/v1/conformance/rules/ADR-0042/records",
        respond: {
          status: 200,
          body: pageOf([
            conformanceRecord({
              status: "NOT_APPLICABLE",
              latest: { verdict: "NOT_APPLICABLE", checkedAt: 1_700_000_000_000, evidenceUrl: null, reporter: "anubis" },
              freshUntil: 1_700_600_000_000,
            }),
          ]),
        },
      },
    ]);
    const row = (await screen.findByRole("link", { name: "checkout" })).closest("tr")!;
    // The status chip and the verdict chip of the latest result.
    expect(within(row).getAllByText("Not applicable")).toHaveLength(2);
    await waitFor(() => expect(tile("Not applicable")).toBe("3"));

    await user.click(screen.getByLabelText("Status", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Not applicable" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith(
        "/api/v1/conformance/rules/ADR-0042/records?status=NOT_APPLICABLE&page=1&pageSize=20",
        expect.anything(),
      ),
    );
  });

  test("moving to another rule (the successor link) resets the team filter, the page and the old rule's rows", async () => {
    const user = userEvent.setup();
    const fetchStub = renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042",
        respond: { status: 200, body: conformanceRule({ supersededBy: "ADR-0043" }) },
      },
      { match: "/api/v1/conformance/rules/ADR-0043", respond: { status: 200, body: conformanceRule({ key: "ADR-0043", name: "The successor" }) } },
      { match: "/api/v1/conformance/rules/ADR-0043/summary", respond: { status: 200, body: conformanceSummary({ key: "ADR-0043" }) } },
      {
        match: "/api/v1/conformance/rules/ADR-0043/records",
        respond: { status: 200, body: pageOf([conformanceRecord({ entity: { id: 9, identifier: "successor-entity", team: "other" } })]) },
      },
    ]);
    await screen.findByRole("link", { name: "checkout" });
    await user.click(screen.getByLabelText("Team", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "platform" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules/ADR-0042/records?team=platform&page=1&pageSize=20", expect.anything()),
    );

    await user.click(screen.getByRole("link", { name: "ADR-0043" }));
    expect(await screen.findByText("The successor")).toBeInTheDocument();
    expect(await screen.findByRole("link", { name: "successor-entity" })).toBeInTheDocument();
    // The old rule's rows are gone, the filter is cleared and the new rule's records were asked for unfiltered.
    expect(screen.queryByRole("link", { name: "checkout" })).not.toBeInTheDocument();
    expect(screen.getByLabelText("Team", { selector: "input" })).toHaveValue("");
    expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules/ADR-0043/records?page=1&pageSize=20", expect.anything());
    expect(fetchStub).not.toHaveBeenCalledWith(
      expect.stringContaining("/rules/ADR-0043/records?team="),
      expect.anything(),
    );
  });

  test("pages through the records and shows the filtered total", async () => {
    const user = userEvent.setup();
    const fetchStub = renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042/records",
        respond: (url) => {
          const page = Number(new URL(url, "http://x").searchParams.get("page"));
          return jsonResponse(
            200,
            pageOf(
              page === 2 ? [conformanceRecord({ entity: { id: 9, identifier: "late-comer" } })] : RECORDS,
              { page, total: 45 },
            ),
          );
        },
      },
    ]);
    await screen.findByRole("link", { name: "checkout" });
    expect(screen.getByText("45 total")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByRole("link", { name: "late-comer" })).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith(
      "/api/v1/conformance/rules/ADR-0042/records?page=2&pageSize=20",
      expect.anything(),
    );
  });

  test("a rule with no entities in scope shows the empty state", async () => {
    renderRule([
      { match: "/api/v1/conformance/rules/ADR-0042/records", respond: { status: 200, body: pageOf([]) } },
      {
        match: "/api/v1/conformance/rules/ADR-0042/summary",
        respond: {
          status: 200,
          body: conformanceSummary({
            total: 0,
            byStatus: { COMPLIANT: 0, NON_COMPLIANT: 0, ADOPTING: 0, EXEMPT: 0, NOT_APPLICABLE: 0, UNKNOWN: 0, STALE: 0 },
            byTeam: [],
          }),
        },
      },
    ]);
    expect(await screen.findByText("No entities are in this rule's scope.")).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "By team" })).not.toBeInTheDocument();
  });

  test("a key that was never pushed is a plain not-found note with the way back", async () => {
    renderRule(
      [
        { match: "/api/v1/conformance/rules/ADR-0999", respond: { status: 404, body: { title: "Not Found", status: 404 } } },
        { match: "/api/v1/conformance/rules/ADR-0999/summary", respond: { status: 404, body: { title: "Not Found", status: 404 } } },
        { match: "/api/v1/conformance/rules/ADR-0999/records", respond: { status: 404, body: { title: "Not Found", status: 404 } } },
      ],
      "ADR-0999",
    );
    expect(await screen.findByText("No rule with this key has been pushed.")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to rules" })).toBeInTheDocument();
  });

  test("a failed rule load is a red alert with the way back, not the not-found note", async () => {
    renderRule([
      { match: "/api/v1/conformance/rules/ADR-0042", respond: { status: 500, body: { title: "x", status: 500 } } },
    ]);
    expect(await screen.findByText(/500/)).toBeInTheDocument();
    expect(screen.queryByText("No rule with this key has been pushed.")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to rules" })).toBeInTheDocument();
  });

  test("failed summary and records loads are named alerts, never an empty table", async () => {
    renderRule([
      { match: "/api/v1/conformance/rules/ADR-0042/summary", respond: { status: 500, body: { title: "x", status: 500 } } },
      { match: "/api/v1/conformance/rules/ADR-0042/records", respond: { status: 500, body: { title: "x", status: 500 } } },
    ]);
    expect(await screen.findByText("Failed to load the summary")).toBeInTheDocument();
    expect(await screen.findByText("Failed to load the entities")).toBeInTheDocument();
    expect(screen.queryByText("No entities are in this rule's scope.")).not.toBeInTheDocument();
  });

  test("values from the rule are plain text and a non-http url is neither a link nor shown", async () => {
    renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042",
        respond: {
          status: 200,
          body: conformanceRule({ name: "<img src=x onerror=alert(1)>", url: "javascript:alert(1)" }),
        },
      },
    ]);
    expect(await screen.findByText("<img src=x onerror=alert(1)>")).toBeInTheDocument();
    expect(document.querySelector("img")).toBeNull();
    expect(screen.queryByRole("link", { name: /Open ADR-0042/ })).not.toBeInTheDocument();
    expect(screen.queryByText("javascript:alert(1)")).not.toBeInTheDocument();
  });

  test("the records' Review column shows the newest attestation and the due text, and offers no Attest here", async () => {
    renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042/records",
        respond: {
          status: 200,
          body: pageOf([
            conformanceRecord({
              entity: { id: 5, identifier: "checkout", title: "Checkout", team: "platform" },
              status: "STALE",
              mode: "MANUAL",
              latest: conformanceLatest({ verdict: "FAIL", reporter: "Grace Hopper" }),
              dueOn: "2020-01-01",
            }),
            conformanceRecord({ entity: { id: 6, identifier: "billing-api", title: "Billing", team: null }, status: "ADOPTING" }),
          ]),
        },
      },
    ]);

    const table = await screen.findByRole("table", { name: "Entities in scope" });
    expect(within(table).getByRole("columnheader", { name: "Review" })).toBeInTheDocument();
    const stale = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(within(stale).getByText("Stale")).toBeInTheDocument();
    expect(within(stale).getByText("Failed")).toBeInTheDocument();
    expect(within(stale).getByText(/by Grace Hopper/)).toBeInTheDocument();
    expect(within(stale).getByText(/Review overdue by \d+ days/)).toBeInTheDocument();
    expect(within(table).queryByRole("button", { name: /Attest/ })).not.toBeInTheDocument();
    const automated = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
    expect(within(automated).getByText("Not checked yet")).toBeInTheDocument();
    expect(within(automated).queryByRole("button")).not.toBeInTheDocument();
  });

  test("an AUTOMATED record shows the runner's result and its freshness, but neither a message nor a re-check button", async () => {
    renderRule([
      {
        match: "/api/v1/conformance/rules/ADR-0042/records",
        respond: {
          status: 200,
          body: pageOf([
            conformanceRecord({
              entity: { id: 5, identifier: "checkout", title: "Checkout", team: "platform" },
              status: "STALE",
              mode: "AUTOMATED",
              latest: conformanceLatest({ verdict: "ERROR", reporter: "runner-ci" }),
              freshUntil: Date.now() - 86_400_000,
            }),
          ]),
        },
      },
    ]);

    const table = await screen.findByRole("table", { name: "Entities in scope" });
    const row = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(within(row).getByText("Check error")).toBeInTheDocument();
    expect(within(row).getByText(/by runner-ci/)).toBeInTheDocument();
    expect(within(row).getByText(/^Stale since /)).toBeInTheDocument();
    expect(within(row).queryByRole("button")).not.toBeInTheDocument();
  });

  describe("the ADMIN revision reset (2.45.0)", () => {
    const RESET = "/api/v1/conformance/rules/ADR-0042/revision-reset";
    const pending = { key: "ADR-0042", revision: 100, waiversRevision: null, resetAt: 1_700_000_000_000 };
    const idle = { key: "ADR-0042", revision: 100, waiversRevision: 7, resetAt: null };
    const stuck = {
      match: "/api/v1/conformance/rules/ADR-0042",
      respond: { status: 200, body: conformanceRule({ key: "ADR-0042", revision: 100 }) },
    };

    beforeEach(() => {
      toast.mockClear();
      localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    });

    test("a signed-in user who is not an admin sees no reset button and the state is never read", async () => {
      localStorage.setItem("toadie.auth.roles", "[]");
      const fetchStub = renderRule([stuck]);
      await screen.findByText("Services expose a health endpoint");
      expect(screen.queryByRole("button", { name: "Reset revision" })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Cancel reset" })).not.toBeInTheDocument();
      expect(fetchStub.mock.calls.some(([url]) => String(url).includes("revision-reset"))).toBe(false);
    });

    test("the dialog names the stored revision, a confirm POSTs, toasts, closes and shows the waiting badge", async () => {
      const user = userEvent.setup();
      let resetDone = false;
      const fetchStub = renderRule([
        stuck,
        {
          method: "POST",
          match: RESET,
          respond: () => {
            resetDone = true;
            return jsonResponse(200, { ...pending, waiversRevision: 7 });
          },
        },
        { match: RESET, respond: () => jsonResponse(200, resetDone ? pending : idle) },
      ]);

      expect(screen.queryByText("Revision reset — waiting for the next push")).not.toBeInTheDocument();
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(within(dialog).getByText(/stored at revision 100/)).toBeInTheDocument();
      await user.click(within(dialog).getByRole("button", { name: "Reset revision" }));

      await waitFor(() => expect(toast).toHaveBeenCalledWith("Revision reset"));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(await screen.findByText("Revision reset — waiting for the next push")).toBeInTheDocument();
      const posts = fetchStub.mock.calls.filter(([, init]) => init?.method === "POST");
      expect(posts).toHaveLength(1);
      expect(posts[0][0]).toBe(RESET);
      expect(JSON.parse(String(posts[0][1]?.body))).toEqual({ floor: "BOTH" });
    });

    test("the choice defaults to rule and waivers and the chosen floor is what is sent", async () => {
      const user = userEvent.setup();
      const fetchStub = renderRule([
        stuck,
        { method: "POST", match: RESET, respond: { status: 200, body: { ...pending, waiversRevision: 7, floor: "RULE" } } },
        { match: RESET, respond: { status: 200, body: idle } },
      ]);
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(within(dialog).getByRole("radio", { name: "Rule and waivers" })).toBeChecked();
      expect(within(dialog).getByRole("radio", { name: "Rule only" })).not.toBeChecked();
      expect(within(dialog).getByRole("radio", { name: "Waivers only" })).not.toBeChecked();
      await user.click(within(dialog).getByRole("radio", { name: "Rule only" }));
      await user.click(within(dialog).getByRole("button", { name: "Reset revision" }));

      await waitFor(() => expect(toast).toHaveBeenCalledWith("Revision reset"));
      const posts = fetchStub.mock.calls.filter(([, init]) => init?.method === "POST");
      expect(JSON.parse(String(posts[0][1]?.body))).toEqual({ floor: "RULE" });

      // A rule-only reset keeps the waiver floor, so the reopened dialog still names it, and the choice starts over at the default.
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const again = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(within(again).getByText(/Stored waiver revision: 7\./)).toBeInTheDocument();
      expect(within(again).getByRole("radio", { name: "Rule and waivers" })).toBeChecked();
    });

    test("the dialog names the stored waiver revision and says a cleared floor cannot be restored", async () => {
      const user = userEvent.setup();
      renderRule([stuck, { match: RESET, respond: { status: 200, body: idle } }]);
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(await within(dialog).findByText(/Stored waiver revision: 7\. A cleared waiver floor cannot be restored/)).toBeInTheDocument();
    });

    test("with no stored waiver revision the dialog says there is no waiver floor", async () => {
      const user = userEvent.setup();
      renderRule([stuck, { match: RESET, respond: { status: 200, body: { ...idle, waiversRevision: null } } }]);
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(await within(dialog).findByText(/No waiver floor is stored/)).toBeInTheDocument();
      expect(within(dialog).queryByText(/Stored waiver revision/)).not.toBeInTheDocument();
    });

    test("a reset that clears the waiver floor leaves the cached state without it", async () => {
      const user = userEvent.setup();
      renderRule([
        stuck,
        { method: "POST", match: RESET, respond: { status: 200, body: { ...pending, waiversRevision: 7, floor: "BOTH" } } },
        { match: RESET, respond: { status: 200, body: idle } },
      ]);
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      await user.click(within(dialog).getByRole("button", { name: "Reset revision" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

      await user.click(screen.getByRole("button", { name: "Reset revision" }));
      const again = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(within(again).getByText(/No waiver floor is stored/)).toBeInTheDocument();
    });

    test("Cancel reset: a confirm sends the DELETE, toasts, closes and the waiting badge goes", async () => {
      const user = userEvent.setup();
      let cancelled = false;
      const fetchStub = renderRule([
        stuck,
        { method: "DELETE", match: RESET, respond: () => ((cancelled = true), new Response(null, { status: 204 })) },
        { match: RESET, respond: () => jsonResponse(200, cancelled ? idle : pending) },
      ]);
      expect(await screen.findByText("Revision reset — waiting for the next push")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Cancel reset" }));
      const dialog = await screen.findByRole("dialog", { name: "Cancel the reset of ADR-0042" });
      expect(within(dialog).getByText(/a push at or below revision 100 is refused again/)).toBeInTheDocument();
      await user.click(within(dialog).getByRole("button", { name: "Cancel reset" }));

      await waitFor(() => expect(toast).toHaveBeenCalledWith("Reset cancelled"));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(screen.queryByText("Revision reset — waiting for the next push")).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Cancel reset" })).not.toBeInTheDocument();
      const deletes = fetchStub.mock.calls.filter(([, init]) => init?.method === "DELETE");
      expect(deletes).toHaveLength(1);
      expect(deletes[0][0]).toBe(RESET);
    });

    test("Cancel reset is not offered while no reset is waiting", async () => {
      const user = userEvent.setup();
      const fetchStub = renderRule([stuck, { match: RESET, respond: { status: 200, body: idle } }]);
      await screen.findByRole("button", { name: "Reset revision" });
      // The state read has to have been answered and rendered before an absence means anything: a dialog line that only the
      // loaded state produces (the stored waiver revision) proves it.
      await user.click(screen.getByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(await within(dialog).findByText(/Stored waiver revision: 7\./)).toBeInTheDocument();
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(fetchStub.mock.calls.some(([url]) => String(url) === RESET)).toBe(true);
      expect(screen.queryByRole("button", { name: "Cancel reset" })).not.toBeInTheDocument();
      expect(screen.queryByText("Revision reset — waiting for the next push")).not.toBeInTheDocument();
    });

    test("a cancel refetches the rule and the reset state, so a cancel that raced an applied push shows what is stored", async () => {
      const user = userEvent.setup();
      let cancelled = false;
      const fetchStub = renderRule([
        {
          match: "/api/v1/conformance/rules/ADR-0042",
          respond: () => jsonResponse(200, conformanceRule({ key: "ADR-0042", revision: cancelled ? 5 : 100 })),
        },
        { method: "DELETE", match: RESET, respond: () => ((cancelled = true), new Response(null, { status: 204 })) },
        {
          match: RESET,
          respond: () => jsonResponse(200, cancelled ? { ...idle, revision: 5, waiversRevision: null } : pending),
        },
      ]);
      const reads = (url: string) => fetchStub.mock.calls.filter(([u, init]) => String(u) === url && (init?.method ?? "GET") === "GET").length;
      await screen.findByText("Revision reset — waiting for the next push");
      expect(reads(RESET)).toBe(1);
      expect(reads("/api/v1/conformance/rules/ADR-0042")).toBe(1);

      await user.click(screen.getByRole("button", { name: "Cancel reset" }));
      const dialog = await screen.findByRole("dialog", { name: "Cancel the reset of ADR-0042" });
      await user.click(within(dialog).getByRole("button", { name: "Cancel reset" }));

      await waitFor(() => expect(toast).toHaveBeenCalledWith("Reset cancelled"));
      await waitFor(() => expect(reads(RESET)).toBe(2));
      await waitFor(() => expect(reads("/api/v1/conformance/rules/ADR-0042")).toBe(2));
      // The refetched state is what the next dialog shows: the stored revision moved on to 5 and no waiver floor remains.
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const reopened = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      expect(await within(reopened).findByText(/stored at revision 5/)).toBeInTheDocument();
      expect(within(reopened).getByText(/No waiver floor is stored/)).toBeInTheDocument();
    });

    test("a refused cancel stays inline in its dialog, keeps the badge and shows no toast", async () => {
      const user = userEvent.setup();
      renderRule([
        stuck,
        { method: "DELETE", match: RESET, respond: { status: 404, body: { title: "Not Found", status: 404 } } },
        { match: RESET, respond: { status: 200, body: pending } },
      ]);
      await user.click(await screen.findByRole("button", { name: "Cancel reset" }));
      const dialog = await screen.findByRole("dialog", { name: "Cancel the reset of ADR-0042" });
      await user.click(within(dialog).getByRole("button", { name: "Cancel reset" }));
      expect(await within(dialog).findByRole("alert")).toHaveTextContent(/its reset cannot be cancelled/);
      expect(toast).not.toHaveBeenCalled();
      expect(screen.getByText("Revision reset — waiting for the next push")).toBeInTheDocument();
    });

    test("the badge shows while the state read says a reset is waiting", async () => {
      renderRule([stuck, { match: RESET, respond: { status: 200, body: pending } }]);
      expect(await screen.findByText("Revision reset — waiting for the next push")).toBeInTheDocument();
    });

    test("a refusal stays inline in the open dialog with no toast", async () => {
      const user = userEvent.setup();
      renderRule([
        stuck,
        { method: "POST", match: RESET, respond: { status: 404, body: { title: "Not Found", status: 404 } } },
        { match: RESET, respond: { status: 200, body: idle } },
      ]);
      await user.click(await screen.findByRole("button", { name: "Reset revision" }));
      const dialog = await screen.findByRole("dialog", { name: "Reset the revision of ADR-0042" });
      await user.click(within(dialog).getByRole("button", { name: "Reset revision" }));
      expect(await within(dialog).findByRole("alert")).toHaveTextContent(/no longer exists/);
      expect(toast).not.toHaveBeenCalled();
    });
  });
});
