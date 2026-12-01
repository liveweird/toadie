import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import ConformanceRules from "./ConformanceRules";
import { conformanceRuleListItem, pageOf } from "../test/fixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

function PathProbe() {
  return <div data-testid="probe">{useLocation().pathname}</div>;
}

const RULES = [
  conformanceRuleListItem({ key: "ADR-0042", name: "Services expose a health endpoint", recordCount: 3 }),
  conformanceRuleListItem({
    key: "ADR-0007",
    name: "Use <b>TLS</b> everywhere",
    url: "https://hammurabi.example/adr/7",
    status: "WITHDRAWN",
    supersededBy: "ADR-0043",
    scopeHealth: "SCOPE_EMPTY",
    lastReconciledAt: null,
    recordCount: 0,
  }),
];

function renderPage(respond: (url: string) => Response | Promise<Response>) {
  const fetchStub = mockFetch([{ match: "/api/v1/conformance/rules", respond }]);
  vi.stubGlobal("fetch", fetchStub);
  renderWithProviders(
    <Routes>
      <Route path="/ontology/conformance" element={<ConformanceRules />} />
      <Route path="/ontology/conformance/:key" element={<PathProbe />} />
    </Routes>,
    { route: "/ontology/conformance" },
  );
  return fetchStub;
}

const ok = (items = RULES, extra: Partial<{ page: number; total: number }> = {}) =>
  Response.json(pageOf(items, extra));

describe("ConformanceRules page", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("lists every rule with its key, name, status token, scope health, last reconciliation and record count", async () => {
    renderPage(() => ok());

    expect(await screen.findByRole("heading", { level: 2, name: "ADR conformance" })).toBeInTheDocument();
    const active = (await screen.findByText("Services expose a health endpoint")).closest("tr")!;
    expect(within(active).getByRole("link", { name: "ADR-0042" })).toHaveAttribute("href", "/ontology/conformance/ADR-0042");
    expect(within(active).getByText("ACTIVE")).toBeInTheDocument();
    expect(within(active).getByText("Healthy")).toBeInTheDocument();
    expect(within(active).getByTitle(/\d{4}/)).toBeInTheDocument();
    expect(within(active).getByText("3")).toBeInTheDocument();

    const withdrawn = screen.getByText("Use <b>TLS</b> everywhere").closest("tr")!;
    expect(within(withdrawn).getByText("WITHDRAWN")).toBeInTheDocument();
    expect(within(withdrawn).getByText("Scope empty")).toBeInTheDocument();
    expect(within(withdrawn).getByText("Not reconciled yet")).toBeInTheDocument();
    expect(screen.getByText("2 total")).toBeInTheDocument();
  });

  test("a rule's name is plain text: markup in it is never interpreted", async () => {
    renderPage(() => ok());
    await screen.findByText("Use <b>TLS</b> everywhere");
    expect(document.querySelector("b")).toBeNull();
  });

  test("links out to the ADR in a new tab, and to the successor's drill-down", async () => {
    renderPage(() => ok());
    const row = (await screen.findByText("Use <b>TLS</b> everywhere")).closest("tr")!;
    const adr = within(row).getByRole("link", { name: "Open ADR (hammurabi.example): ADR-0007, opens in a new tab" });
    expect(adr).toHaveAttribute("href", "https://hammurabi.example/adr/7");
    expect(adr).toHaveAttribute("target", "_blank");
    expect(adr).toHaveAttribute("rel", "noreferrer");
    expect(within(row).getByText(/Superseded by/)).toBeInTheDocument();
    expect(within(row).getByRole("link", { name: "ADR-0043" })).toHaveAttribute("href", "/ontology/conformance/ADR-0043");
    // A rule nothing supersedes has no such note.
    const active = screen.getByText("Services expose a health endpoint").closest("tr")!;
    expect(within(active).queryByText(/Superseded by/)).not.toBeInTheDocument();
  });

  test("a key opens the rule's drill-down", async () => {
    const user = userEvent.setup();
    renderPage(() => ok());
    await user.click(await screen.findByRole("link", { name: "ADR-0042" }));
    expect(await screen.findByTestId("probe")).toHaveTextContent("/ontology/conformance/ADR-0042");
  });

  test("an empty mirror shows the empty state", async () => {
    renderPage(() => ok([]));
    expect(await screen.findByText("No rules yet — Hammurabi has not pushed any ADR.")).toBeInTheDocument();
  });

  test("a failed load is a red alert, not the empty state", async () => {
    renderPage(() => Response.json({ title: "x", status: 500 }, { status: 500 }));
    expect(await screen.findByText("Failed to load the conformance rules")).toBeInTheDocument();
    expect(screen.queryByText("No rules yet — Hammurabi has not pushed any ADR.")).not.toBeInTheDocument();
  });

  test("sorting asks the server: the key column is ascending first, a second click flips it, another column starts ascending", async () => {
    const user = userEvent.setup();
    const fetchStub = renderPage(() => ok());
    await screen.findByText("Services expose a health endpoint");
    expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules?page=1&pageSize=20&sort=key", expect.anything());

    await user.click(screen.getByRole("button", { name: "Rule" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules?page=1&pageSize=20&sort=-key", expect.anything()),
    );
    await user.click(screen.getByRole("button", { name: "Last reconciled" }));
    await waitFor(() =>
      expect(fetchStub).toHaveBeenCalledWith(
        "/api/v1/conformance/rules?page=1&pageSize=20&sort=lastReconciledAt",
        expect.anything(),
      ),
    );
  });

  test("pages through the list with the shared footer", async () => {
    const user = userEvent.setup();
    const fetchStub = renderPage((url) => {
      const page = new URL(url, "http://x").searchParams.get("page") === "2" ? 2 : 1;
      return Response.json(
        pageOf(page === 1 ? RULES : [conformanceRuleListItem({ key: "ADR-0099", name: "Second page rule" })], {
          page,
          pageSize: 20,
          total: 41,
        }),
      );
    });
    await screen.findByText("Services expose a health endpoint");
    expect(screen.getByText("41 total")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByText("Second page rule")).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/rules?page=2&pageSize=20&sort=key", expect.anything());
    expect(screen.queryByText("Services expose a health endpoint")).not.toBeInTheDocument();
  });
});
