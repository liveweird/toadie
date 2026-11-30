import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import ConformanceRule from "./ConformanceRule";
import { conformanceLatest, conformanceRecord, conformanceRule, conformanceSummary, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

function PathProbe() {
  return <div data-testid="probe">{useLocation().pathname}</div>;
}

const RECORDS = [
  conformanceRecord({ entity: { id: 5, identifier: "checkout", title: "Checkout", team: "platform" }, status: "UNKNOWN" }),
  conformanceRecord({ entity: { id: 6, blueprint: "api", identifier: "billing-api", title: "Billing", team: null }, status: "ADOPTING" }),
];

const SUMMARY = conformanceSummary({
  total: 3,
  byStatus: { COMPLIANT: 0, NON_COMPLIANT: 0, ADOPTING: 1, EXEMPT: 0, UNKNOWN: 2, STALE: 0 },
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
      <Route path="/entities/:id/edit" element={<PathProbe />} />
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
    const adr = screen.getByRole("link", { name: "Open ADR-0042 in a new tab" });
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

  test("the summary shows the total, all six status counts, the undetermined count and the per-team breakdown", async () => {
    renderRule();
    await waitFor(() => expect(tile("In scope")).toBe("3"));
    expect(tile("Unknown")).toBe("2");
    expect(tile("Adopting")).toBe("1");
    expect(tile("Compliant")).toBe("0");
    expect(tile("Non-compliant")).toBe("0");
    expect(tile("Exempt")).toBe("0");
    expect(tile("Stale")).toBe("0");
    expect(tile("Undetermined")).toBe("4");

    const byTeam = screen.getByRole("table", { name: "By team" });
    const platform = within(byTeam).getByText("platform").closest("tr")!;
    expect(within(platform).getByText("Unknown 2")).toBeInTheDocument();
    const unowned = within(byTeam).getByText("Unowned").closest("tr")!;
    expect(within(unowned).getByText("Adopting 1")).toBeInTheDocument();
  });

  test("the records table lists each entity linked to its editor, with team, status chip and a plain-text title", async () => {
    const user = userEvent.setup();
    renderRule();

    const table = await screen.findByRole("table", { name: "Entities in scope" });
    const checkout = (await within(table).findByRole("link", { name: "checkout" })).closest("tr")!;
    expect(within(checkout).getByRole("link", { name: "checkout" })).toHaveAttribute("href", "/entities/5/edit");
    expect(within(checkout).getByText("platform")).toBeInTheDocument();
    expect(within(checkout).getByText("Unknown")).toBeInTheDocument();
    const billing = within(table).getByRole("link", { name: "billing-api" }).closest("tr")!;
    expect(within(billing).getByText("api")).toBeInTheDocument();
    // One dash (the unowned team); the automated row has no result yet.
    expect(within(billing).getAllByText("—")).toHaveLength(1);
    expect(within(billing).getByText("Not checked yet")).toBeInTheDocument();
    expect(within(billing).getByText("Adopting")).toBeInTheDocument();

    await user.click(within(table).getByRole("link", { name: "checkout" }));
    expect(await screen.findByTestId("probe")).toHaveTextContent("/entities/5/edit");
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
            byStatus: { COMPLIANT: 0, NON_COMPLIANT: 0, ADOPTING: 0, EXEMPT: 0, UNKNOWN: 0, STALE: 0 },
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

  test("values from the rule are plain text and a non-http url is not a link", async () => {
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
    expect(screen.getByText("javascript:alert(1)")).toBeInTheDocument();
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
});
