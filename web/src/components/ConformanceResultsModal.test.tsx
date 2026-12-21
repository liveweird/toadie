import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import ConformanceResultsModal from "./ConformanceResultsModal";
import { conformanceRunnerResult, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import i18n from "../i18n";

const RESULTS = "/api/v1/entities/5/conformance/ADR-0042/results";

function setup(respond: (url: string) => Response | Promise<Response>) {
  const fetchMock = mockFetch([{ match: RESULTS, respond }]);
  vi.stubGlobal("fetch", fetchMock);
  const onClose = vi.fn();
  renderWithProviders(<ConformanceResultsModal entityId={5} ruleKey="ADR-0042" onClose={onClose} />);
  return { fetchMock, onClose };
}

describe("ConformanceResultsModal", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });
  afterEach(async () => {
    vi.unstubAllGlobals();
    localStorage.clear();
    await i18n.changeLanguage("en");
  });

  test("lists every verdict with the runner's members as plain text, evidence by host only", async () => {
    const { fetchMock } = setup(() =>
      jsonResponse(
        200,
        pageOf([
          conformanceRunnerResult({ id: 3, verdict: "ERROR", runId: "run-3", reporter: "ci-<b>bold</b>" }),
          conformanceRunnerResult({
            id: 2,
            verdict: "FAIL",
            runId: "run-2",
            message: "two <i>violations</i>\nsecond line",
            evidenceUrl: "https://ci.example.com/runs/2?token=secret",
          }),
          conformanceRunnerResult({ id: 1, verdict: "PASS", runId: "run-1", evidenceUrl: "javascript:alert(1)" }),
        ]),
      ),
    );
    const table = await screen.findByRole("table", { name: "Result history ADR-0042" });
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows).toHaveLength(3);
    expect(within(rows[0]).getByText("Check error")).toBeInTheDocument();
    expect(within(rows[0]).getByText("run-3")).toBeInTheDocument();
    // The runner's text is never HTML: the markup shows as characters.
    expect(within(rows[0]).getByText("ci-<b>bold</b>")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Failed")).toBeInTheDocument();
    expect(rows[1]).toHaveTextContent("two <i>violations</i>");
    const evidence = within(rows[1]).getByRole("link", { name: "Evidence (ci.example.com), opens in a new tab" });
    expect(evidence).toHaveAttribute("href", "https://ci.example.com/runs/2?token=secret");
    expect(rows[1]).not.toHaveTextContent("token=secret");
    expect(within(rows[2]).getByText("Passed")).toBeInTheDocument();
    expect(within(rows[2]).queryByRole("link")).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(`${RESULTS}?page=1&pageSize=10`, expect.anything());
  });

  test("a discounted key's row carries the gray badge; the others do not", async () => {
    setup(() =>
      jsonResponse(
        200,
        pageOf([
          conformanceRunnerResult({ id: 2, runId: "run-d", discounted: true }),
          conformanceRunnerResult({ id: 1, runId: "run-h", discounted: false }),
        ]),
      ),
    );
    const table = await screen.findByRole("table", { name: "Result history ADR-0042" });
    const [flagged, plain] = within(table).getAllByRole("row").slice(1);
    expect(within(flagged).getByText("Discounted result ignored")).toBeInTheDocument();
    expect(within(plain).queryByText("Discounted result ignored")).not.toBeInTheDocument();
  });

  test("a discounted row shows its evidence host as plain text with no link; a counted row keeps the anchor", async () => {
    setup(() =>
      jsonResponse(
        200,
        pageOf([
          conformanceRunnerResult({ id: 2, runId: "run-d", discounted: true, evidenceUrl: "https://evil.example.net/x?token=secret" }),
          conformanceRunnerResult({ id: 1, runId: "run-h", discounted: false, evidenceUrl: "https://ci.example.com/runs/1" }),
        ]),
      ),
    );
    const table = await screen.findByRole("table", { name: "Result history ADR-0042" });
    const [flagged, plain] = within(table).getAllByRole("row").slice(1);
    expect(within(flagged).queryByRole("link")).not.toBeInTheDocument();
    expect(within(flagged).getByText("Evidence (evil.example.net)")).toBeInTheDocument();
    expect(flagged).not.toHaveTextContent("token=secret");
    expect(within(plain).getByRole("link", { name: "Evidence (ci.example.com), opens in a new tab" })).toHaveAttribute(
      "href",
      "https://ci.example.com/runs/1",
    );
  });

  test("rows of a closed record and of a deleted twin are labelled", async () => {
    setup(() =>
      jsonResponse(
        200,
        pageOf([
          conformanceRunnerResult({ id: 3, runId: "run-open" }),
          conformanceRunnerResult({ id: 2, runId: "run-closed", recordClosedAt: 1_700_000_500_000 }),
          conformanceRunnerResult({ id: 1, runId: "run-twin", entityDeleted: true, recordClosedAt: 1_700_000_400_000 }),
        ]),
      ),
    );
    const table = await screen.findByRole("table", { name: "Result history ADR-0042" });
    const [open, closed, twin] = within(table).getAllByRole("row").slice(1);
    expect(open).not.toHaveTextContent("earlier membership");
    expect(closed).toHaveTextContent("From an earlier membership, closed");
    expect(twin).toHaveTextContent("Of a deleted entity with the same identifier");
  });

  test("a populated history ends with the retention note (2.88.0)", async () => {
    setup(() => jsonResponse(200, pageOf([conformanceRunnerResult({ id: 1 })])));
    expect(
      await screen.findByText(
        "Only the newest results are kept; older ones are removed automatically. The latest verdict of each kind always stays.",
      ),
    ).toBeInTheDocument();
  });

  test("an empty history reads as the empty note", async () => {
    setup(() => jsonResponse(200, pageOf([])));
    expect(await screen.findByText("No runner has reported a result for this entity and rule yet.")).toBeInTheDocument();
    expect(screen.queryByText(/Only the newest results are kept/)).not.toBeInTheDocument();
  });

  test("a failed load is a red alert, never the empty note", async () => {
    setup(() => jsonResponse(500, { title: "boom", status: 500 }));
    expect(await screen.findByText("The result history could not be loaded")).toBeInTheDocument();
    expect(screen.queryByText("No runner has reported a result for this entity and rule yet.")).not.toBeInTheDocument();
  });

  test("pages through the history ten rows at a time", async () => {
    const user = userEvent.setup();
    const { fetchMock } = setup((url) => {
      const page = Number(new URL(url, "http://x").searchParams.get("page"));
      return jsonResponse(
        200,
        pageOf([conformanceRunnerResult({ id: page, runId: `run-page-${page}` })], { page, pageSize: 10, total: 12 }),
      );
    });
    expect(await screen.findByText("run-page-1")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByText("run-page-2")).toBeInTheDocument();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith(`${RESULTS}?page=2&pageSize=10`, expect.anything()));
  });

  test("reads in Polish", async () => {
    await i18n.changeLanguage("pl");
    setup(() => jsonResponse(200, pageOf([conformanceRunnerResult({ id: 1, discounted: true })])));
    expect(await screen.findByRole("table", { name: "Historia wyników ADR-0042" })).toBeInTheDocument();
    expect(screen.getByText("Wynik wyłączony z oceny")).toBeInTheDocument();
  });
});
