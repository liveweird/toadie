import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import EntityVersionTimeline from "./EntityVersionTimeline";
import { entityVersionSummary } from "../test/fixtures";
import { renderWithProviders } from "../test/render";
import { timelineRows } from "../utils/entityVersions";

const rowsOf = (versions: number[], overrides: Record<number, Parameters<typeof entityVersionSummary>[0]> = {}) =>
  timelineRows(versions.map((version) => entityVersionSummary({ version, ...overrides[version] })));

function renderTimeline(versions: number[], onDelete?: (version: number) => void, overrides = {}) {
  const rows = rowsOf(versions, overrides);
  return renderWithProviders(
    <EntityVersionTimeline onRestore={() => undefined} blueprint="service" identifier="payments-api" rows={rows} current={Math.max(...versions)} onDelete={onDelete} />,
  );
}

const table = () => screen.getByRole("table", { name: "Stored versions of this entity" });

describe("EntityVersionTimeline", () => {
  test("every version number is a real link to its comparison with the one before", () => {
    renderTimeline([3, 2, 1]);
    expect(within(table()).getByRole("link", { name: "Compare version 3 with version 2" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api&to=3",
    );
    expect(within(table()).getByRole("link", { name: "Show version 1" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api&to=1",
    );
  });

  test("names the change, origin and actor, and falls back to the raw text for an origin it does not know", () => {
    renderTimeline([4, 3, 2, 1], undefined, {
      4: { origin: "SOMETHING_NEW" },
      3: { origin: "CASCADE", changedFields: 1 },
      2: { origin: "EDIT", changedFields: undefined },
      1: { origin: "BASELINE", changedFields: undefined, userId: undefined, userName: undefined, userDeleted: undefined, userServiceAccount: undefined, eventId: undefined },
    });
    expect(within(table()).getByText("SOMETHING_NEW")).toBeInTheDocument();
    expect(within(table()).getByText("Rename of a referenced entity")).toBeInTheDocument();
    expect(within(table()).getByText("Created")).toBeInTheDocument();
    expect(within(table()).getByText("Start of version history")).toBeInTheDocument();
    expect(within(table()).getByText(/The entity as it was when Toadie started keeping versions/)).toBeInTheDocument();
  });

  test("marks a deleted account and an integration client", () => {
    renderTimeline([3, 2], undefined, {
      3: { userName: "Bob", userDeleted: true },
      2: { userName: "bot", userServiceAccount: true },
    });
    expect(within(table()).getByText("Bob (deleted)")).toBeInTheDocument();
    expect(within(table()).getByText("bot (integration client)")).toBeInTheDocument();
  });

  test("the row menu offers comparisons, and delete only when a handler is given and never on the current version", async () => {
    const user = userEvent.setup();
    const onDelete = vi.fn();
    renderTimeline([3, 2, 1], onDelete);

    await user.click(screen.getByRole("button", { name: "Operations for version 3" }));
    expect(await screen.findByRole("menuitem", { name: "Compare version 3 with version 2" })).toBeInTheDocument();
    expect(screen.queryByRole("menuitem", { name: /Delete/ })).not.toBeInTheDocument();
    await user.keyboard("{Escape}");

    await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
    expect(await screen.findByRole("menuitem", { name: "Compare version 2 with version 1" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api&from=1&to=2",
    );
    expect(screen.getByRole("menuitem", { name: "Compare version 2 with the current version (3)" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api&from=2&to=3",
    );
    await user.click(screen.getByRole("menuitem", { name: "Delete version 2…" }));
    expect(onDelete).toHaveBeenCalledWith(2);
  });

  test("without a delete handler (a regular user) no delete item exists", async () => {
    const user = userEvent.setup();
    renderTimeline([3, 2, 1]);
    await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
    expect(await screen.findByRole("menuitem", { name: "Compare version 2 with version 1" })).toBeInTheDocument();
    expect(screen.queryByRole("menuitem", { name: /Delete/ })).not.toBeInTheDocument();
  });

  test("the only version has no menu at all", () => {
    renderTimeline([1], vi.fn());
    expect(screen.queryByRole("button", { name: /Operations for/ })).not.toBeInTheDocument();
    expect(within(table()).getByText("Current")).toBeInTheDocument();
  });

  test("pages client-side, ten rows at a time, gap rows included in the count", async () => {
    const user = userEvent.setup();
    renderTimeline(Array.from({ length: 12 }, (_, i) => 12 - i));
    expect(within(table()).getAllByRole("row")).toHaveLength(11); // header + 10
    expect(within(table()).queryByText("Version 1")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Previous page" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(within(table()).getByText("Version 1")).toBeInTheDocument();
    expect(within(table()).queryByText("Version 12")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Previous page" }));
    expect(within(table()).getByText("Version 12")).toBeInTheDocument();
  });
});
