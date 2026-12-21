import { describe, expect, test } from "vitest";
import { renderWithProviders, screen, within } from "../test/render";
import type { EntityBulkResult } from "../api/entities";
import EntityBulkResults from "./EntityBulkResults";

const ROWS: EntityBulkResult[] = [
  { id: 1, identifier: "checkout", title: "Checkout", status: "UPDATED", updatedAt: 5, before: "beta", after: "live" },
  { id: 2, identifier: "billing", title: "Billing", status: "UNCHANGED", updatedAt: 6, before: "live", after: "live" },
  { id: 3, identifier: "search", title: "Search", status: "INVALID", message: "properties.stage: not allowed", before: undefined, after: "x" },
  { id: 4, status: "STALE", message: "the entity no longer exists" },
  { id: 5, identifier: "long", status: "UPDATED", valuesOmitted: true },
  { id: 6, identifier: "list", status: "UPDATED", before: ["a"], after: ["a", "b"] },
];

describe("EntityBulkResults", () => {
  test("the dry-run reads as predictions and summarizes the counts", () => {
    renderWithProviders(<EntityBulkResults rows={ROWS} mode="check" />);
    expect(screen.getByText("Will be updated: 3, unchanged: 1, cannot be changed: 2.")).toBeInTheDocument();
    const table = screen.getByRole("table", { name: "Bulk change results" });
    expect(within(table).getAllByText("Will update")).toHaveLength(3);
    expect(within(table).getByText("Invalid")).toBeInTheDocument();
    expect(within(table).getByText("Stale")).toBeInTheDocument();
  });

  test("the real run reads as outcomes", () => {
    renderWithProviders(<EntityBulkResults rows={ROWS} mode="apply" />);
    expect(screen.getByText("Updated: 3, unchanged: 1, not changed: 2.")).toBeInTheDocument();
    expect(screen.getAllByText("Updated")).toHaveLength(3);
  });

  test("shows identity, before → after, withheld values and the server's message", () => {
    renderWithProviders(<EntityBulkResults rows={ROWS} mode="check" />);
    const checkoutRow = screen.getByText("checkout").closest("tr")!;
    expect(within(checkoutRow).getByText("beta")).toBeInTheDocument();
    expect(within(checkoutRow).getByText("live")).toBeInTheDocument();
    expect(screen.getByText("properties.stage: not allowed")).toBeInTheDocument();
    expect(screen.getByText("#4")).toBeInTheDocument();
    expect(screen.getByText("Values not shown (too long, or the key is no longer declared)")).toBeInTheDocument();
    expect(screen.getByText("a")).toBeInTheDocument();
    expect(screen.getByText("a, b")).toBeInTheDocument();
  });
  test("entities a stopped run left without a verdict are listed apart and counted on their own line", () => {
    renderWithProviders(
      <EntityBulkResults
        rows={ROWS.slice(0, 2)}
        mode="apply"
        pending={[
          { id: 7, identifier: "unsure", title: "Unsure", kind: "unknown" },
          { id: 8, identifier: "later", kind: "notSent" },
        ]}
      />,
    );
    expect(screen.getByText("Updated: 1, unchanged: 1, not changed: 0.")).toBeInTheDocument();
    expect(screen.getByText("Result unknown: 1, not sent: 1.")).toBeInTheDocument();
    const table = screen.getByRole("table", { name: "Bulk change results" });
    expect(within(screen.getByText("unsure").closest("tr")!).getByText("Result unknown")).toBeInTheDocument();
    expect(within(table).getByText("Not sent")).toBeInTheDocument();
  });

  test("over the cap the unknown and not-sent rows come before the failed ones and the done ones", () => {
    const rows: EntityBulkResult[] = Array.from({ length: 600 }, (_, i) => ({
      id: i + 1,
      identifier: `e${i + 1}`,
      status: i === 10 ? "ERROR" : "UPDATED",
    }));
    const pending = [
      { id: 701, identifier: "late-unknown", kind: "unknown" as const },
      ...Array.from({ length: 5 }, (_, i) => ({ id: 800 + i, identifier: `late-${i}`, kind: "notSent" as const })),
    ];
    renderWithProviders(<EntityBulkResults rows={rows} mode="apply" pending={pending} />);
    const names = screen.getAllByRole("row").slice(1, 9).map((r) => within(r).getAllByRole("cell")[0].textContent);
    expect(names).toEqual(["late-unknown", "late-0", "late-1", "late-2", "late-3", "late-4", "e11", "e1"]);
    expect(screen.getByText("Showing 500 of 606 rows, those needing attention first. The summary counts all of them.")).toBeInTheDocument();
  });

  test("above 500 rows the table mounts the ones needing attention first and says so; the summary counts all", () => {
    const rows: EntityBulkResult[] = Array.from({ length: 700 }, (_, i) => ({
      id: i + 1,
      identifier: `e${i + 1}`,
      status: i === 650 ? "ERROR" : "UPDATED",
    }));
    renderWithProviders(<EntityBulkResults rows={rows} mode="check" />);
    expect(screen.getByText("Will be updated: 699, unchanged: 0, cannot be changed: 1.")).toBeInTheDocument();
    expect(screen.getByText("Showing 500 of 700 rows, those needing attention first. The summary counts all of them.")).toBeInTheDocument();
    expect(screen.getByText("e651")).toBeInTheDocument();
    expect(screen.queryByText("e700")).not.toBeInTheDocument();
  });
});
