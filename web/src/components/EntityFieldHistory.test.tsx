import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { useLocation, useNavigate } from "react-router-dom";
import EntityFieldHistory from "./EntityFieldHistory";
import { FIELD_HISTORY_FOCUS } from "../utils/entityFieldHistory";
import { blueprintResponse, entityVersionSummary, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const blueprint = blueprintResponse({
  identifier: "service",
  schema: { properties: { language: { type: "string", title: "Language" }, tier: { type: "number", title: "Tier" } }, required: [] },
  relations: { owner: { target: "team", many: false, required: false, title: "Owner" } },
  calculationProperties: { double: { title: "Double", type: "number", calculation: ".properties.tier * 2" } },
});

const NOW = Date.now();
const LONG_TEXT = "line one\nline two";

/** Newest first, as the server answers: v5 added a value, v4 left it, v3 changed it, v2 the same, v1 the oldest. */
const ROWS = [
  entityVersionSummary({ version: 5, createdAt: NOW - 1000, fieldPresent: true, fieldChanged: true, fieldValue: LONG_TEXT }),
  entityVersionSummary({ version: 4, createdAt: NOW - 2000, fieldPresent: true, fieldChanged: true, fieldValueOmitted: true }),
  entityVersionSummary({ version: 3, createdAt: NOW - 3000, fieldPresent: false, fieldChanged: true }),
  entityVersionSummary({ version: 2, createdAt: NOW - 4000, fieldPresent: true, fieldChanged: false, fieldValue: null, userName: undefined, userId: undefined, userDeleted: undefined, userServiceAccount: undefined, origin: "BASELINE" }),
  entityVersionSummary({ version: 1, createdAt: NOW - 5000, fieldPresent: true, fieldChanged: false, fieldValue: ["a", "b"] }),
];

function serve(items = ROWS, fails = false) {
  const stub = mockFetch([
    {
      match: /\/api\/v1\/entities\/5\/versions\?/,
      respond: () =>
        fails ? jsonResponse(500, { type: "about:blank", title: "x", status: 500 }) : jsonResponse(200, pageOf(items, { pageSize: 100 })),
    },
  ]);
  vi.stubGlobal("fetch", stub);
  return stub;
}

function renderHistory(props: Partial<React.ComponentProps<typeof EntityFieldHistory>> = {}) {
  const onPick = vi.fn();
  const view = renderWithProviders(
    <EntityFieldHistory entityId={5} blueprint={blueprint} identifier="payments-api" field="properties.language" extraFields={[]} unreadable={false} onPick={onPick} {...props} />,
  );
  return { onPick, ...view };
}

describe("EntityFieldHistory", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows the value of the field in each stored version, newest first, as text, with who, when and 'Changed here'", async () => {
    const stub = serve();
    renderHistory();
    const table = await screen.findByRole("table", { name: "History of the field Language" });
    expect(stub.mock.calls[0][0]).toContain("field=properties.language");
    const rows = within(table).getAllByRole("row");
    expect(rows).toHaveLength(6);
    expect(within(rows[1]).getByText("Version 5")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Current")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Changed here")).toBeInTheDocument();
    expect(within(rows[1]).getByRole("group", { name: "Language, version 5" })).toHaveTextContent("line one line two");
    // omitted: marked, with a link to that version's comparison, never an inline value
    expect(within(rows[2]).getByText("Too long to show here.")).toBeInTheDocument();
    expect(within(rows[2]).getByRole("link", { name: "Open the comparison of version 4" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=service&identifier=payments-api&to=4&field=properties.language",
    );
    // absent is not null
    expect(within(rows[3]).getByText("Not set")).toBeInTheDocument();
    expect(within(rows[4]).getByText("Empty value (null)")).toBeInTheDocument();
    expect(within(rows[4]).getByText("No user")).toBeInTheDocument();
    expect(within(rows[4]).getByText("Not changed here")).toBeInTheDocument();
    // the oldest stored version claims no change and says so in words
    expect(within(rows[5]).getByText("Oldest stored version")).toBeInTheDocument();
    expect(within(rows[5]).queryByText("Changed here")).not.toBeInTheDocument();
    expect(within(rows[5]).getByText("a")).toBeInTheDocument();
    expect(within(rows[5]).getByText("b")).toBeInTheDocument();
    // a version link compares it with the one before and keeps the field open
    expect(within(rows[2]).getByRole("link", { name: "Compare version 4 with version 3" })).toHaveAttribute("href", expect.stringContaining("&to=4&field="));
    expect(within(rows[5]).getByRole("link", { name: "Show version 1" })).toBeInTheDocument();
    // a polite summary names the count
    expect(screen.getByRole("status")).toHaveTextContent("Language: changed in 3 of 5 stored versions");
  });

  test("a stored value is never a link or Markdown, whatever it looks like", async () => {
    serve([entityVersionSummary({ version: 1, fieldPresent: true, fieldChanged: false, fieldValue: "[x](javascript:alert(1)) https://example.com **b**" })]);
    renderHistory();
    const table = await screen.findByRole("table", { name: "History of the field Language" });
    expect(within(table).getByText("[x](javascript:alert(1)) https://example.com **b**")).toBeInTheDocument();
    expect(within(table).queryAllByRole("link").map((l) => l.getAttribute("href"))).toEqual([
      "/entities/versions?blueprint=service&identifier=payments-api&to=1&field=properties.language",
    ]);
  });

  test("a deleted version in between and a missing start are spelled out in the rows", async () => {
    serve([
      entityVersionSummary({ version: 6, fieldPresent: true, fieldChanged: true, fieldValue: 2 }),
      entityVersionSummary({ version: 3, fieldPresent: true, fieldChanged: false, fieldValue: 1 }),
    ]);
    renderHistory();
    const table = await screen.findByRole("table", { name: "History of the field Language" });
    expect(within(table).getByText("Versions 4 to 5 were permanently deleted")).toBeInTheDocument();
    expect(within(table).getByText("Versions before 3 are no longer stored")).toBeInTheDocument();
  });

  test("picking a field reports it; the options are grouped and include undeclared stored keys, never computed ones", async () => {
    serve();
    const user = userEvent.setup();
    const { onPick } = renderHistory({ field: null, extraFields: ["properties.legacy"] });
    expect(screen.getByText("Choose a field to see its value in each stored version.")).toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "Field" }));
    const listbox = await screen.findByRole("listbox");
    expect(within(listbox).getByRole("option", { name: "Language" })).toBeInTheDocument();
    expect(within(listbox).getByRole("option", { name: "legacy" })).toBeInTheDocument();
    expect(within(listbox).getByRole("option", { name: "Owner" })).toBeInTheDocument();
    // the blueprint declares a computed property: it is never stored, so it is never offered
    expect(within(listbox).queryByRole("option", { name: "Double" })).not.toBeInTheDocument();
    await user.click(within(listbox).getByRole("option", { name: "Tier" }));
    expect(onPick).toHaveBeenCalledWith("properties.tier");
  });

  test("clearing the chosen field reports null", async () => {
    serve();
    const user = userEvent.setup();
    const { onPick } = renderHistory();
    await screen.findByRole("table", { name: "History of the field Language" });
    await user.click(screen.getByLabelText("Clear the chosen field"));
    expect(onPick).toHaveBeenCalledTimes(1);
    expect(onPick).toHaveBeenCalledWith(null);
  });

  test("a version that cannot be read says so, claims no change, and leaves the next one unclaimed", async () => {
    serve([
      entityVersionSummary({ version: 3, fieldPresent: true, fieldValue: "ok" }),
      entityVersionSummary({ version: 2, fieldUnreadable: true }),
      entityVersionSummary({ version: 1, fieldPresent: true, fieldChanged: false, fieldValue: "ok" }),
    ]);
    renderHistory();
    const table = await screen.findByRole("table", { name: "History of the field Language" });
    const rows = within(table).getAllByRole("row");
    expect(within(rows[2]).getByText("Cannot be shown here.")).toBeInTheDocument();
    expect(within(rows[2]).queryByText("Too long to show here.")).not.toBeInTheDocument();
    for (const row of [rows[1], rows[2]]) {
      expect(within(row).getByText("Not compared")).toBeInTheDocument();
      expect(within(row).queryByText("Changed here")).not.toBeInTheDocument();
    }
    // the note under the table explains where "Changed here" and the comparison can differ
    expect(screen.getByText(/1 and 1\.0 count as different here/)).toBeInTheDocument();
    // the summary does not pass "unknown" off as "unchanged"
    expect(screen.getByRole("status")).toHaveTextContent("changed in 0 of 3 stored versions. 2 versions could not be compared");
  });

  test("the status line stays one mounted live region while its text changes", async () => {
    serve();
    const { rerender } = renderHistory({ field: null });
    const status = screen.getByRole("status");
    expect(status).toBeEmptyDOMElement();
    rerender(
      <EntityFieldHistory entityId={5} blueprint={blueprint} identifier="payments-api" field="properties.language" extraFields={[]} unreadable={false} onPick={vi.fn()} />,
    );
    expect(await screen.findByText("Language: changed in 3 of 5 stored versions")).toBe(status);
    expect(screen.getByRole("status")).toBe(status);
  });

  describe("focus", () => {
    /** The history beside two buttons that navigate to the SAME address, one asking for the heading's focus and one not. */
    function Harness() {
      const navigate = useNavigate();
      const location = useLocation();
      return (
        <>
          <button onClick={() => void navigate("/v?field=properties.language", { state: FIELD_HISTORY_FOCUS })}>ask</button>
          <button onClick={() => void navigate("/v?field=properties.language&to=2")}>other</button>
          <button onClick={() => void navigate(-1)}>back</button>
          <output data-testid="at">{location.search}</output>
          <EntityFieldHistory
            entityId={5}
            blueprint={blueprint}
            identifier="payments-api"
            field="properties.language"
            extraFields={[]}
            unreadable={false}
            onPick={vi.fn()}
          />
        </>
      );
    }

    test("a click asking for the heading moves focus to it every time, also when the field is already open; another navigation does not", async () => {
      serve();
      const user = userEvent.setup();
      renderWithProviders(<Harness />, { route: "/v?field=properties.language" });
      const heading = screen.getByRole("heading", { name: "Field history" });
      await screen.findByRole("table", { name: "History of the field Language" });
      expect(heading).not.toHaveFocus();

      await user.click(screen.getByRole("button", { name: "ask" }));
      expect(heading).toHaveFocus();
      (heading as HTMLElement).blur();
      await user.click(screen.getByRole("button", { name: "ask" }));
      expect(heading).toHaveFocus();

      (heading as HTMLElement).blur();
      await user.click(screen.getByRole("button", { name: "other" }));
      expect(heading).not.toHaveFocus();

      // Back restores the entry of the asking click, state included: the reader only went back, so focus stays where it was
      await user.click(screen.getByRole("button", { name: "back" }));
      expect(screen.getByTestId("at")).not.toHaveTextContent("to=2");
      expect(heading).not.toHaveFocus();
    });
  });
  test("an address naming an unreadable field says so and sends no request", () => {
    const stub = serve();
    renderHistory({ field: null, unreadable: true });
    expect(screen.getByText("The address names a field that does not exist, so none is chosen.")).toBeInTheDocument();
    expect(stub).not.toHaveBeenCalled();
  });

  test("a failed load is an inline alert, never an empty table", async () => {
    serve(ROWS, true);
    renderHistory();
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("a busy server (429) says so in words and offers another try", async () => {
    let busy = true;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: /\/api\/v1\/entities\/5\/versions\?/,
          respond: () => (busy ? jsonResponse(429, { type: "about:blank", title: "x", status: 429 }) : jsonResponse(200, pageOf(ROWS, { pageSize: 100 }))),
        },
      ]),
    );
    const user = userEvent.setup();
    renderHistory();
    expect(await screen.findByText("The server is busy reading other data. Try again in a moment.")).toBeInTheDocument();
    busy = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByRole("table", { name: "History of the field Language" })).toBeInTheDocument();
  });

  test("a long history pages ten rows at a time", async () => {
    const many = Array.from({ length: 12 }, (_, i) =>
      entityVersionSummary({ version: 12 - i, fieldPresent: true, fieldChanged: i === 0, fieldValue: 12 - i }),
    );
    serve(many);
    const user = userEvent.setup();
    renderHistory();
    const table = await screen.findByRole("table", { name: "History of the field Language" });
    expect(within(table).getAllByRole("row")).toHaveLength(11);
    expect(screen.getByRole("button", { name: "Previous page" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(within(screen.getByRole("table", { name: "History of the field Language" })).getAllByRole("row")).toHaveLength(3);
  });
});
