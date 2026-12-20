import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Link, Route, Routes, useLocation } from "react-router-dom";
import EntityVersions from "./EntityVersions";
import type { EntityVersion } from "../api/entityVersions";
import { blueprintResponse, entityResponse, entityVersion, entityVersionSummary, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const BLUEPRINT = blueprintResponse({
  id: 1,
  identifier: "service",
  title: "Service",
  schema: {
    properties: {
      language: { type: "string", title: "Language" },
      notes: { type: "string", format: "markdown", title: "Notes" },
      tags: { type: "array", title: "Tags", items: { type: "string" } },
      docs: { type: "string", format: "url", title: "Docs" },
    },
    required: [],
  },
});

const ENTITY = entityResponse({ id: 5, identifier: "payments-api", title: "Payments API" });

const STORED: Record<number, EntityVersion> = {
  1: entityVersion({
    version: 1,
    origin: "BASELINE",
    changedFields: undefined,
    eventId: undefined,
    userId: undefined,
    userName: undefined,
    userDeleted: undefined,
    userServiceAccount: undefined,
    identifier: "payments-api",
    title: "Payments API",
    properties: { language: "kotlin", notes: "# Heading\nold line", tags: ["x"], docs: "javascript:alert(1)" },
  }),
  2: entityVersion({
    version: 2,
    origin: "EDIT",
    changedFields: 1,
    identifier: "payments-api",
    title: "Payments API",
    properties: { language: "go", notes: "# Heading\nold line", tags: ["x"], docs: "javascript:alert(1)" },
  }),
  3: entityVersion({
    version: 3,
    origin: "IMPORT",
    changedFields: 2,
    userName: "sync-bot",
    userServiceAccount: true,
    identifier: "payments-api",
    title: "Payments API",
    properties: { language: "go", notes: "# Heading\nnew line", tags: ["x", "y"], docs: "javascript:alert(1)" },
  }),
};

function summaryOf({ version, createdAt, origin, changedFields, eventId, userId, userName, userDeleted, userServiceAccount }: EntityVersion) {
  return entityVersionSummary({ version, createdAt, origin, changedFields, eventId, userId, userName, userDeleted, userServiceAccount });
}

type Stub = { versions?: number[]; admin?: boolean; deleteStatus?: number; listFails?: boolean; extra?: MockRoute[]; source?: boolean };

function stub({ versions = [1, 2, 3], deleteStatus = 204, listFails = false, extra = [], source = false }: Stub = {}) {
  let stored = [...versions];
  const fetchStub = mockFetch([
    ...extra,
    {
      method: "DELETE",
      match: /\/api\/v1\/entities\/5\/versions\/\d+$/,
      respond: (url) => {
        const n = Number(url.split("/").at(-1));
        if (deleteStatus === 204) {
          stored = stored.filter((v) => v !== n);
          return new Response(null, { status: 204 });
        }
        // 404: someone else (a prune, another administrator) already removed it.
        if (deleteStatus === 404) stored = stored.filter((v) => v !== n);
        return jsonResponse(deleteStatus, { type: "about:blank", title: "x", status: deleteStatus });
      },
    },
    {
      match: /\/api\/v1\/entities\/5\/versions\/\d+$/,
      respond: (url) => {
        const n = Number(url.split("/").at(-1));
        return stored.includes(n)
          ? jsonResponse(200, STORED[n])
          : jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404 });
      },
    },
    {
      match: "/api/v1/entities/5/versions",
      respond: () =>
        listFails
          ? jsonResponse(500, { type: "about:blank", title: "Internal", status: 500 })
          : jsonResponse(
              200,
              pageOf(
                [...stored].sort((a, b) => b - a).map((n) => summaryOf(STORED[n])),
                { pageSize: 100 },
              ),
            ),
    },
    { match: "/api/v1/entities", respond: { status: 200, body: pageOf([source ? { ...ENTITY, sourceUrl: "https://example.test/payments.json" } : ENTITY]) } },
    { match: "/api/v1/blueprints", respond: { status: 200, body: pageOf([BLUEPRINT]) } },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

function Location() {
  const { pathname, search } = useLocation();
  return <div data-testid="location">{`${pathname}${search}`}</div>;
}

function ListStub() {
  const { search } = useLocation();
  return <div>entities list{search}</div>;
}

function renderPage(search = "?blueprint=service&identifier=payments-api") {
  return renderWithProviders(
    <>
      <Routes>
        <Route path="/entities" element={<ListStub />} />
        <Route path="/entities/versions" element={<EntityVersions />} />
      </Routes>
      <Location />
      <Link to="/entities">leave</Link>
    </>,
    { route: `/entities/versions${search}` },
  );
}

const timeline = () => screen.getByRole("table", { name: "Stored versions of this entity" });
const calls = (fetchStub: ReturnType<typeof stub>, method: string, pattern: RegExp) =>
  fetchStub.mock.calls.filter(([url, init]) => ((init as RequestInit | undefined)?.method ?? "GET") === method && pattern.test(url as string));

describe("EntityVersions page", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    localStorage.clear();
  });

  test("lists every stored version, newest first, and compares the newest with the one before it", async () => {
    stub();
    renderPage();

    expect(await screen.findByRole("heading", { level: 2, name: "Versions" })).toBeInTheDocument();
    const rows = within(await screen.findByRole("table", { name: "Stored versions of this entity" })).getAllByRole("row");
    // header + three versions
    expect(rows).toHaveLength(4);
    expect(within(rows[1]).getByText("Version 3")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Current")).toBeInTheDocument();
    expect(within(rows[1]).getByText("2 fields changed")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Import or source sync")).toBeInTheDocument();
    expect(within(rows[1]).getByText("sync-bot (integration client)")).toBeInTheDocument();
    expect(within(rows[2]).getByText("1 field changed")).toBeInTheDocument();
    expect(within(rows[3]).getByText("Start of version history")).toBeInTheDocument();
    // The baseline has no account: a dash for the eye, words for a screen reader.
    expect(within(rows[3]).getByText("No user")).toBeInTheDocument();
    expect(within(rows[3]).getByText(/Earlier changes are listed in History/)).toBeInTheDocument();

    // The default comparison: version 2 against version 3.
    expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();
    const properties = screen.getByRole("table", { name: "Properties: fields of version 2 compared with version 3" });
    expect(within(properties).getByRole("rowheader", { name: "Notes" })).toBeInTheDocument();
    expect(within(properties).getByRole("rowheader", { name: "Tags" })).toBeInTheDocument();
    expect(within(properties).queryByRole("rowheader", { name: "Language" })).not.toBeInTheDocument();
    expect(within(properties).getAllByText("Changed")).toHaveLength(2);
    // The notes field is a line comparison, with prefixes, in its own named region.
    const notes = screen.getByRole("group", { name: "Notes: version 2 compared with version 3" });
    expect(notes).toHaveTextContent("- old line");
    expect(notes).toHaveTextContent("+ new line");
    // The list shows the added member with a visible sign and a spoken word.
    expect(within(properties).getByText("added:")).toBeInTheDocument();
  });

  test("an overdue entity wears the review marker beside its identifier in the header; a failed overlay shows none", async () => {
    stub({
      extra: [{ match: "/api/v1/entities/review-status", respond: { status: 200, body: { generatedAt: 1, due: [], overdue: [5] } } }],
    });
    const { unmount } = renderPage();
    const heading = await screen.findByRole("heading", { level: 2, name: "Versions" });
    expect(await screen.findByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    // The heading keeps its name; the marker sits with the identifier, not in the title.
    expect(heading).toHaveAccessibleName("Versions");
    const description = screen.getAllByText("payments-api")[0].closest("p")!;
    expect(within(description).getByRole("img", { name: /^Review overdue/ })).toBeInTheDocument();
    unmount();

    vi.unstubAllGlobals();
    stub({ extra: [{ match: "/api/v1/entities/review-status", respond: { status: 500, body: {} } }] });
    renderPage();
    await screen.findByRole("heading", { level: 2, name: "Versions" });
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
    expect(screen.queryByRole("img", { name: /^Review / })).not.toBeInTheDocument();
  });

  test("a version link compares that version with the one before it; the oldest shows itself", async () => {
    stub();
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");

    await user.click(within(timeline()).getByRole("link", { name: "Compare version 2 with version 1" }));
    expect(screen.getByTestId("location")).toHaveTextContent("to=2");
    expect(await screen.findByText("Comparing version 1 with version 2: 1 field differs")).toBeInTheDocument();
    const language = screen.getByRole("table", { name: "Properties: fields of version 1 compared with version 2" });
    expect(within(language).getByText("kotlin")).toBeInTheDocument();
    expect(within(language).getByText("go")).toBeInTheDocument();

    await user.click(within(timeline()).getByRole("link", { name: "Show version 1" }));
    expect(await screen.findByText("Showing version 1. Nothing earlier is stored to compare this with.")).toBeInTheDocument();
    const single = screen.getByRole("table", { name: "Properties: fields of version 1" });
    expect(within(single).getByRole("columnheader", { name: "Value" })).toBeInTheDocument();
    expect(within(single).queryByRole("columnheader", { name: "Status" })).not.toBeInTheDocument();
  });

  test("the pickers rewrite the address, and the row menu offers the comparison with the current version", async () => {
    stub();
    const user = userEvent.setup();
    renderPage("?blueprint=service&identifier=payments-api&from=1&to=3");
    expect(await screen.findByText("Comparing version 1 with version 3: 3 fields differ")).toBeInTheDocument();

    await user.click(screen.getByRole("combobox", { name: "Older version" }));
    await user.click(await screen.findByRole("option", { name: "Version 2" }));
    expect(screen.getByTestId("location")).toHaveTextContent("from=2&to=3");
    expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Operations for version 1" }));
    await user.click(await screen.findByRole("menuitem", { name: "Compare version 1 with the current version (3)" }));
    expect(screen.getByTestId("location")).toHaveTextContent("from=1&to=3");
  });

  test("an address with the numbers reversed shows the older one on the left", async () => {
    stub();
    renderPage("?blueprint=service&identifier=payments-api&from=3&to=1");
    expect(await screen.findByText("Comparing version 1 with version 3: 3 fields differ")).toBeInTheDocument();
  });

  test("a version in the address that is not stored is named, and the default comparison still shows", async () => {
    stub();
    renderPage("?blueprint=service&identifier=payments-api&to=9");
    expect(await screen.findByText("Version 9 is no longer stored.")).toBeInTheDocument();
    expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();
  });

  test("a deleted number between two stored versions is a row of its own", async () => {
    stub({ versions: [1, 3] });
    renderPage();
    const table = await screen.findByRole("table", { name: "Stored versions of this entity" });
    expect(within(table).getByText("Version 2 was permanently deleted")).toBeInTheDocument();
    expect(within(table).queryByText(/are no longer stored/)).not.toBeInTheDocument();
  });

  test("a missing start says that earlier versions are no longer stored", async () => {
    stub({ versions: [3, 2] });
    renderPage();
    expect(await screen.findByText("Versions before 2 are no longer stored")).toBeInTheDocument();
  });

  test("an entity with one version shows it with the note and has nothing to pick", async () => {
    stub({ versions: [1] });
    renderPage();
    expect(await screen.findByText("Showing version 1. Nothing earlier is stored to compare this with.")).toBeInTheDocument();
    // The single-version case is announced by the same live region as a pair.
    expect(screen.getAllByRole("status")[0]).toHaveTextContent("Showing version 1. Nothing earlier is stored to compare this with.");
    expect(screen.queryByRole("combobox", { name: "Older version" })).not.toBeInTheDocument();
    expect(screen.queryByRole("combobox", { name: "Newer version" })).not.toBeInTheDocument();
    // Neither comparison nor delete is offered for the one and only (current) version.
    expect(screen.queryByRole("button", { name: /Operations for version/ })).not.toBeInTheDocument();
  });

  test("shows unchanged fields on request and the whole entity as JSON", async () => {
    stub();
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");

    const properties = () => screen.getByRole("table", { name: "Properties: fields of version 2 compared with version 3" });
    expect(within(properties()).queryByRole("rowheader", { name: "Language" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("switch", { name: "Show 4 unchanged fields" }));
    expect(within(properties()).getByRole("rowheader", { name: "Language" })).toBeInTheDocument();
    expect(within(properties()).getAllByText("Unchanged").length).toBeGreaterThan(0);

    await user.click(screen.getByRole("radio", { name: "JSON" }));
    const json = await screen.findByRole("group", { name: "The whole entity as JSON: version 2 compared with version 3" });
    expect(json).toHaveTextContent('+ "y"');
    expect(screen.queryByRole("table", { name: /Properties/ })).not.toBeInTheDocument();
  });

  test("stored values are text: a javascript: url value is never a link", async () => {
    stub();
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
    await user.click(screen.getByRole("switch", { name: /Show \d+ unchanged fields/ }));
    expect(screen.getByText("javascript:alert(1)")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /javascript/ })).not.toBeInTheDocument();
  });

  test("Copy link writes the address with both numbers of the comparison on screen", async () => {
    stub();
    const user = userEvent.setup();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", { value: { writeText }, configurable: true });
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    expect(writeText).toHaveBeenCalledWith(
      `${window.location.origin}/entities/versions?blueprint=service&identifier=payments-api&from=2&to=3`,
    );
    expect(showSuccessToast).toHaveBeenCalledWith("Link copied");
  });

  test("Copy link is not offered without a clipboard", async () => {
    stub();
    Object.defineProperty(navigator, "clipboard", { value: undefined, configurable: true });
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
    expect(screen.queryByRole("button", { name: "Copy link" })).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Edit" })).toBeInTheDocument();
  });

  test("a comparison that skips version numbers says its count can differ from the timeline's", async () => {
    stub();
    renderPage("?blueprint=service&identifier=payments-api&from=1&to=3");
    expect(await screen.findByText(/This comparison counts what differs between the two versions/)).toBeInTheDocument();
  });

  test("two neighbouring versions need no such note", async () => {
    stub();
    renderPage();
    await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
    expect(screen.queryByText(/This comparison counts what differs/)).not.toBeInTheDocument();
  });

  test("the comparison's column headers say which side is older and which newer", async () => {
    stub();
    renderPage();
    const properties = await screen.findByRole("table", { name: "Properties: fields of version 2 compared with version 3" });
    expect(within(properties).getByRole("columnheader", { name: "Older: version 2" })).toBeInTheDocument();
    expect(within(properties).getByRole("columnheader", { name: "Newer: version 3" })).toBeInTheDocument();
  });

  test("a failed timeline load is a red alert, never an empty table", async () => {
    stub({ listFails: true });
    renderPage();
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "Stored versions of this entity" })).not.toBeInTheDocument();
  });

  describe("identity", () => {
    test("an unknown identity names itself and requests no versions", async () => {
      const fetchStub = stub({ extra: [{ match: "/api/v1/entities", respond: { status: 200, body: pageOf([]) } }] });
      renderPage("?blueprint=service&identifier=gone");
      expect(await screen.findByText(/No entity "gone" in blueprint "service"/)).toBeInTheDocument();
      expect(calls(fetchStub, "GET", /\/versions/)).toHaveLength(0);
    });

    test("an identity outside the charsets answers the generic not-found without any request", async () => {
      const fetchStub = stub();
      renderPage("?blueprint=service&identifier=a%20b%3Cscript%3E");
      expect(await screen.findByText("Entity not found.")).toBeInTheDocument();
      expect(fetchStub.mock.calls.filter(([url]) => (url as string).startsWith("/api/v1/entities"))).toHaveLength(0);
    });

    test("a bare address goes to the entities list, keeping a blueprint", async () => {
      stub();
      renderPage("?blueprint=service");
      expect(await screen.findByText(/entities list\?blueprint=service/)).toBeInTheDocument();
    });

    test("a version number that is not a positive whole number is ignored", async () => {
      stub();
      renderPage("?blueprint=service&identifier=payments-api&to=abc&from=0");
      expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();
    });
  });

  describe("deleting one stored version", () => {
    const adminRole = () => localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));

    test("a regular user has no delete anywhere", async () => {
      stub();
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      expect(await screen.findByRole("menuitem", { name: "Compare version 2 with version 1" })).toBeInTheDocument();
      expect(screen.queryByRole("menuitem", { name: /Delete version/ })).not.toBeInTheDocument();
    });

    test("an administrator deletes an old version through an honest dialog; the timeline shows the gap", async () => {
      adminRole();
      const fetchStub = stub();
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");

      // The current version offers comparison but never delete.
      await user.click(screen.getByRole("button", { name: "Operations for version 3" }));
      expect(await screen.findByRole("menuitem", { name: "Compare version 3 with version 2" })).toBeInTheDocument();
      expect(screen.queryByRole("menuitem", { name: /Delete version/ })).not.toBeInTheDocument();
      await user.keyboard("{Escape}");

      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      const dialog = await screen.findByRole("dialog", { name: "Delete version 2?" });
      expect(dialog).toHaveTextContent("permanently removes the stored copy of version 2");
      expect(dialog).toHaveTextContent("cannot be undone, and the value may still be readable elsewhere:");
      const remains = within(dialog).getAllByRole("listitem").map((item) => item.textContent);
      expect(remains).toEqual([
        "Every other stored version that holds the value still has it.",
        "History keeps short values (up to 200 characters, list members included) in the entries that set and removed it. Every signed-in user and every integration key can read them until you pick “Remove recorded values…” on those entries.",
        "A password or token must be changed where it comes from.",
      ]);
      expect(dialog).not.toHaveTextContent("last sync");
      await user.click(within(dialog).getByRole("button", { name: "Delete" }));

      await waitFor(() => expect(calls(fetchStub, "DELETE", /\/entities\/5\/versions\/2$/)).toHaveLength(1));
      expect(showSuccessToast).toHaveBeenCalledWith("Version deleted");
      expect(await screen.findByText("Version 2 was permanently deleted")).toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    test("an entity linked to a source adds the line about the copy from the last sync", async () => {
      adminRole();
      stub({ source: true });
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      const dialog = await screen.findByRole("dialog", { name: "Delete version 2?" });
      const remains = within(dialog).getAllByRole("listitem").map((item) => item.textContent);
      expect(remains).toHaveLength(4);
      expect(remains[2]).toBe(
        "The copy from the last sync of this entity's source keeps it until the entity is synced from a cleaned source or its source link is removed.",
      );
      expect(remains[3]).toBe("A password or token must be changed where it comes from.");
    });

    test("after a delete the deleted version is never requested again, the dialog never reads version 0, and focus lands on the timeline heading", async () => {
      adminRole();
      const fetchStub = stub();
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      const before = calls(fetchStub, "GET", /\/entities\/5\/versions\/2$/).length;
      expect(before).toBeGreaterThan(0);

      let sawZero = false;
      const observer = new MutationObserver(() => {
        if (document.body.textContent?.includes("Delete version 0")) sawZero = true;
      });
      observer.observe(document.body, { subtree: true, childList: true, characterData: true });

      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));

      // The default comparison moves to the two versions that remain; that is the settled state.
      expect(await screen.findByText("Comparing version 1 with version 3: 3 fields differ")).toBeInTheDocument();
      await waitFor(() => expect(screen.getByRole("heading", { level: 3, name: "Timeline" })).toHaveFocus());
      observer.disconnect();

      expect(calls(fetchStub, "GET", /\/entities\/5\/versions\/2$/)).toHaveLength(before);
      expect(screen.queryByText("Version 2 is no longer stored.")).not.toBeInTheDocument();
      expect(sawZero).toBe(false);
    });

    test("Cancel closes the dialog and sends nothing", async () => {
      adminRole();
      const fetchStub = stub();
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(calls(fetchStub, "DELETE", /\/versions\/\d+$/)).toHaveLength(0);
      expect(within(timeline()).queryByText(/permanently deleted/)).not.toBeInTheDocument();
    });

    test("a version already gone (404) is explained, and the timeline is refreshed behind the dialog", async () => {
      adminRole();
      stub({ deleteStatus: 404 });
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
      expect(await screen.findByText("This version is no longer stored.", { selector: ".mantine-Alert-message" })).toBeInTheDocument();
      expect(screen.getByRole("dialog")).toBeInTheDocument();
      expect(await within(timeline()).findByText("Version 2 was permanently deleted")).toBeInTheDocument();
      expect(showSuccessToast).not.toHaveBeenCalled();
    });

    test("a version already gone (404) also refreshes the field history that listed it", async () => {
      adminRole();
      const fieldRoute: MockRoute = {
        match: /\/api\/v1\/entities\/5\/versions\?.*field=/,
        respond: () =>
          jsonResponse(200, pageOf([entityVersionSummary({ version: 3, fieldPresent: true, fieldChanged: false, fieldValue: "go" })], { pageSize: 100 })),
      };
      const fetchStub = stub({ deleteStatus: 404, extra: [fieldRoute] });
      const user = userEvent.setup();
      renderPage("?blueprint=service&identifier=payments-api&field=properties.language");
      await screen.findByRole("table", { name: "History of the field Language" });
      expect(calls(fetchStub, "GET", /versions\?.*field=/)).toHaveLength(1);
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
      await screen.findByText("This version is no longer stored.", { selector: ".mantine-Alert-message" });
      await waitFor(() => expect(calls(fetchStub, "GET", /versions\?.*field=/)).toHaveLength(2));
    });

    test("deleting the version on screen returns to the default comparison", async () => {
      adminRole();
      stub();
      const user = userEvent.setup();
      renderPage("?blueprint=service&identifier=payments-api&from=1&to=2");
      await screen.findByText("Comparing version 1 with version 2: 1 field differs");
      // On a slow machine the address changes after the page has placed focus: the comparison must never ask for it at all.
      const comparisonFocus = vi.spyOn(screen.getByRole("heading", { level: 3, name: "Comparison" }), "focus");
      await user.click(screen.getByRole("button", { name: "Operations for version 1" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 1…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
      await waitFor(() => expect(screen.getByTestId("location")).not.toHaveTextContent("from="));
      expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();
      await waitFor(() => expect(screen.getByRole("heading", { level: 3, name: "Timeline" })).toHaveFocus());
      expect(comparisonFocus).not.toHaveBeenCalled();
    });

    test("a refusal is explained in the dialog and keeps it open", async () => {
      adminRole();
      stub({ deleteStatus: 409 });
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 2" }));
      await user.click(await screen.findByRole("menuitem", { name: "Delete version 2…" }));
      await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Delete" }));
      expect(await screen.findByText(/The newest version cannot be deleted/)).toBeInTheDocument();
      expect(screen.getByRole("dialog")).toBeInTheDocument();
    });
  });

  describe("field history (2.71.0)", () => {
    const fieldRoute: MockRoute = {
      match: /\/api\/v1\/entities\/5\/versions\?.*field=/,
      respond: () =>
        jsonResponse(
          200,
          pageOf(
            [
              entityVersionSummary({ version: 3, fieldPresent: true, fieldChanged: false, fieldValue: "go" }),
              entityVersionSummary({ version: 2, fieldPresent: true, fieldChanged: true, fieldValue: "go" }),
              entityVersionSummary({ version: 1, fieldPresent: true, fieldChanged: false, fieldValue: "kotlin", userName: undefined, userId: undefined, userDeleted: undefined, userServiceAccount: undefined }),
            ],
            { pageSize: 100 },
          ),
        ),
    };

    test("the address names the field: its value in each stored version, newest first, with the change marked", async () => {
      const fetchStub = stub({ extra: [fieldRoute] });
      renderPage("?blueprint=service&identifier=payments-api&field=properties.language");
      const table = await screen.findByRole("table", { name: "History of the field Language" });
      const rows = within(table).getAllByRole("row");
      expect(rows).toHaveLength(4);
      expect(within(rows[1]).getByText("Version 3")).toBeInTheDocument();
      expect(within(rows[2]).getByText("Changed here")).toBeInTheDocument();
      expect(within(rows[3]).getByText("Oldest stored version")).toBeInTheDocument();
      expect(within(rows[3]).getByText("kotlin")).toBeInTheDocument();
      expect(calls(fetchStub, "GET", /versions\?.*field=properties\.language/)).toHaveLength(1);
      // the comparison is still there beside it
      expect(await screen.findByText("Comparing version 2 with version 3: 2 fields differ")).toBeInTheDocument();
    });

    test("without a field nothing is requested for one; a bad field says so and sends no request", async () => {
      const fetchStub = stub({ extra: [fieldRoute] });
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      expect(screen.getByText("Choose a field to see its value in each stored version.")).toBeInTheDocument();
      expect(calls(fetchStub, "GET", /field=/)).toHaveLength(0);
    });

    test("a bad field in the address is explained and never requested", async () => {
      const fetchStub = stub({ extra: [fieldRoute] });
      renderPage("?blueprint=service&identifier=payments-api&field=sourceUrl");
      expect(await screen.findByText("The address names a field that does not exist, so none is chosen.")).toBeInTheDocument();
      expect(calls(fetchStub, "GET", /field=/)).toHaveLength(0);
    });

    test("each comparison row links to its field's history, keeping the pair, and focus lands on the Field history heading", async () => {
      stub({ extra: [fieldRoute] });
      const user = userEvent.setup();
      renderPage("?blueprint=service&identifier=payments-api&from=1&to=2");
      await screen.findByText("Comparing version 1 with version 2: 1 field differs");
      await user.click(await screen.findByRole("link", { name: "History of this field: Language" }));
      expect(screen.getByTestId("location")).toHaveTextContent("from=1&to=2&field=properties.language");
      expect(await screen.findByRole("table", { name: "History of the field Language" })).toBeInTheDocument();
      expect(screen.getByRole("heading", { level: 3, name: "Field history" })).toHaveFocus();
      // the comparison on screen did not change
      expect(screen.getByText("Comparing version 1 with version 2: 1 field differs")).toBeInTheDocument();
    });

    test("the link of a field that is already open moves focus to the Field history heading again, and the comparison heading keeps out of it", async () => {
      stub({ extra: [fieldRoute] });
      const user = userEvent.setup();
      // the default pair 2 and 3 holds the field unchanged: its row is shown all the same, because the address names it
      renderPage("?blueprint=service&identifier=payments-api&field=properties.language");
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      const link = await screen.findByRole("link", { name: "History of this field: Language" });
      expect(screen.getByRole("rowheader", { name: "Language" })).toBeInTheDocument();
      expect(screen.getByRole("rowheader", { name: "Tags" })).toBeInTheDocument();
      const heading = screen.getByRole("heading", { level: 3, name: "Field history" });
      const comparisonHeading = screen.getByRole("heading", { level: 3, name: "Comparison" });
      await screen.findByRole("table", { name: "History of the field Language" });
      await user.click(link);
      // the address now names the pair that was already shown
      expect(screen.getByTestId("location")).toHaveTextContent("from=2&to=3&field=properties.language");
      expect(heading).toHaveFocus();
      expect(comparisonHeading).not.toHaveFocus();
      (heading as HTMLElement).blur();
      await user.click(screen.getByRole("link", { name: "History of this field: Language" }));
      expect(heading).toHaveFocus();
    });

    test("the timeline's compare action moves focus to the comparison, also when that pair is already on screen", async () => {
      stub();
      const user = userEvent.setup();
      renderPage();
      await screen.findByText("Comparing version 2 with version 3: 2 fields differ");
      await user.click(screen.getByRole("button", { name: "Operations for version 3" }));
      await user.click(await screen.findByRole("menuitem", { name: /version 2/ }));
      expect(screen.getByTestId("location")).toHaveTextContent("from=2&to=3");
      await waitFor(() => expect(screen.getByRole("heading", { level: 3, name: "Comparison" })).toHaveFocus());
    });

    test("picking a field in the picker navigates to it and keeps the compared pair", async () => {
      stub({ extra: [fieldRoute] });
      const user = userEvent.setup();
      renderPage("?blueprint=service&identifier=payments-api&from=1&to=2");
      await screen.findByText("Comparing version 1 with version 2: 1 field differs");
      await user.click(screen.getByRole("combobox", { name: "Field" }));
      await user.click(await screen.findByRole("option", { name: "Language" }));
      expect(screen.getByTestId("location")).toHaveTextContent("from=1&to=2&field=properties.language");
      expect(await screen.findByRole("table", { name: "History of the field Language" })).toBeInTheDocument();
      // changing the compared pair keeps the field
      await user.click(within(timeline()).getByRole("link", { name: "Compare version 3 with version 2" }));
      expect(screen.getByTestId("location")).toHaveTextContent("field=properties.language");
    });

    test("a version link inside the history opens its comparison and keeps the history open", async () => {
      stub({ extra: [fieldRoute] });
      const user = userEvent.setup();
      renderPage("?blueprint=service&identifier=payments-api&field=properties.language");
      const table = await screen.findByRole("table", { name: "History of the field Language" });
      await user.click(within(table).getByRole("link", { name: "Compare version 2 with version 1" }));
      expect(screen.getByTestId("location")).toHaveTextContent("to=2&field=properties.language");
      expect(await screen.findByText("Comparing version 1 with version 2: 1 field differs")).toBeInTheDocument();
    });
  });
});

describe("restoring a version (2.78.0)", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    localStorage.clear();
  });

  const RESTORE = /\/versions\/\d+\/restore$/;
  const contentOf = (version: number, overrides: object = {}) => {
    const { identifier, title, properties, relations } = STORED[version];
    return { identifier, title, properties, relations, ...overrides };
  };
  const checkOf = (version: number, overrides: object = {}) => ({
    updatedAt: 77,
    currentVersion: 3,
    changedFields: 2,
    findings: [],
    content: contentOf(version),
    ...overrides,
  });
  const FINDING = { code: "UNRESOLVED_RELATION", field: "relations.owner", message: "team/payments does not exist" };

  /** `GET` answers come from [checks] in turn (the last one repeats), `POST` answers likewise. */
  function stubRestore(checks: object[], posts: { status: number; body: unknown }[] = [], extra: Stub = {}) {
    let reads = 0;
    let writes = 0;
    return stub({
      ...extra,
      extra: [
        {
          method: "POST",
          match: RESTORE,
          respond: () => {
            const { status, body } = posts[Math.min(writes++, posts.length - 1)];
            return jsonResponse(status, body);
          },
        },
        { match: RESTORE, respond: () => jsonResponse(200, checks[Math.min(reads++, checks.length - 1)]) },
      ],
    });
  }

  async function openDialog(version: number) {
    await userEvent.click(await screen.findByRole("button", { name: `Operations for version ${version}` }));
    await userEvent.click(await screen.findByRole("menuitem", { name: `Restore version ${version}…` }));
    return screen.findByRole("dialog", { name: `Restore version ${version}?` });
  }

  test("compares now with the restored state, then restores with the checked stamp", async () => {
    const fetchStub = stubRestore([checkOf(1)], [{ status: 200, body: { version: 4 } }]);
    renderPage("?blueprint=service&identifier=payments-api&from=1&to=2");
    const dialog = await openDialog(1);

    expect(await within(dialog).findByText("3 fields will change:")).toBeInTheDocument();
    const table = within(dialog).getByRole("table", { name: "Properties: fields of version 3 compared with version 1" });
    expect(within(table).getByRole("columnheader", { name: "Now: version 3" })).toBeInTheDocument();
    expect(within(table).getByRole("columnheader", { name: "After the restore: version 1" })).toBeInTheDocument();
    expect(within(table).getByText("kotlin")).toBeInTheDocument();
    expect(within(dialog).getByText(/the current state stays in the list/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/link to the source/)).not.toBeInTheDocument();
    expect(within(dialog).queryByText(/identifier was/)).not.toBeInTheDocument();
    expect(calls(fetchStub, "POST", RESTORE)).toHaveLength(0);

    await userEvent.click(within(dialog).getByRole("button", { name: "Restore" }));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Version 1 restored as version 4"));
    const [, init] = calls(fetchStub, "POST", /\/versions\/1\/restore$/)[0];
    expect(JSON.parse((init as RequestInit).body as string)).toEqual({ expectedUpdatedAt: 77 });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    // Back to the default comparison, with focus on the timeline the new version landed in.
    expect(screen.getByTestId("location")).toHaveTextContent("/entities/versions?blueprint=service&identifier=payments-api");
    await waitFor(() => expect(screen.getByRole("heading", { name: "Timeline" })).toHaveFocus());
  });

  test("the current version offers no restore; the comparison offers each older one it shows", async () => {
    stubRestore([checkOf(2)]);
    renderPage();
    expect(await screen.findByRole("button", { name: "Restore version 2…" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Restore version 3…" })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Operations for version 3" }));
    expect(await screen.findByRole("menuitem", { name: "Compare version 3 with version 2" })).toBeInTheDocument();
    expect(screen.queryByRole("menuitem", { name: /^Restore version/ })).not.toBeInTheDocument();
  });

  test("a renamed, linked entity is told what stays as it is", async () => {
    stubRestore([checkOf(1, { content: contentOf(1, { identifier: "payments-v2" }) })], [], { source: true });
    renderPage();
    const dialog = await openDialog(1);
    expect(
      await within(dialog).findByText("In that version the identifier was payments-api. The entity keeps its current identifier, payments-v2."),
    ).toBeInTheDocument();
    expect(within(dialog).getByText(/The link to the source stays/)).toBeInTheDocument();
  });

  test("a version that no longer fits lists the reasons and offers the editor instead of the restore", async () => {
    stubRestore([checkOf(1, { findings: [FINDING] })]);
    renderPage();
    const dialog = await openDialog(1);
    expect(await within(dialog).findByText("Version 1 no longer fits")).toBeInTheDocument();
    expect(within(dialog).queryByText(/is saved as a new version/)).not.toBeInTheDocument();
    expect(within(dialog).getByText("relations.owner: team/payments does not exist")).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
    expect(within(dialog).getByRole("link", { name: "Open in the editor" })).toHaveAttribute("href", "/entities/5/edit?restore=1");
  });

  test("findings that appear only when restoring are shown the same way", async () => {
    stubRestore([checkOf(1)], [{ status: 400, body: { title: "Bad Request", status: 400, findings: [FINDING] } }]);
    renderPage();
    const dialog = await openDialog(1);
    await userEvent.click(await within(dialog).findByRole("button", { name: "Restore" }));
    expect(await within(dialog).findByText("relations.owner: team/payments does not exist")).toBeInTheDocument();
    expect(within(dialog).getByRole("link", { name: "Open in the editor" })).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
  });

  test("an entity changed meanwhile must be compared again before it can be restored", async () => {
    const conflict = { type: "urn:toadie:entity-changed", title: "Conflict", status: 409 };
    const fetchStub = stubRestore(
      [checkOf(1), checkOf(1, { updatedAt: 99 })],
      [{ status: 409, body: conflict }, { status: 200, body: { version: 5 } }],
    );
    renderPage();
    const dialog = await openDialog(1);
    await userEvent.click(await within(dialog).findByRole("button", { name: "Restore" }));
    expect(await within(dialog).findByText("The entity has changed")).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Compare again" }));
    await userEvent.click(await within(dialog).findByRole("button", { name: "Restore" }));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Version 1 restored as version 5"));
    const bodies = calls(fetchStub, "POST", RESTORE).map(([, init]) => JSON.parse((init as RequestInit).body as string));
    expect(bodies).toEqual([{ expectedUpdatedAt: 77 }, { expectedUpdatedAt: 99 }]);
  });

  test("nothing to restore says so, and a version gone meanwhile is named", async () => {
    stubRestore([checkOf(1, { changedFields: 0 })]);
    const { unmount } = renderPage();
    const dialog = await openDialog(1);
    expect(await within(dialog).findByText("The entity already matches version 1, so there is nothing to restore.")).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
    unmount();

    stub({ extra: [{ match: RESTORE, respond: () => jsonResponse(404, { title: "Not Found", status: 404 }) }] });
    renderPage();
    const gone = await openDialog(2);
    expect(await within(gone).findByText("Version 2 is no longer stored.")).toBeInTheDocument();
    expect(within(gone).queryByRole("button", { name: "Restore" })).not.toBeInTheDocument();
  });

  test("a version found gone refreshes the timeline behind the dialog", async () => {
    const fetchStub = stub({ extra: [{ match: RESTORE, respond: () => jsonResponse(404, { title: "Not Found", status: 404 }) }] });
    renderPage("?blueprint=service&identifier=payments-api&from=1&to=3");
    const lists = () => calls(fetchStub, "GET", /\/entities\/5\/versions\?/).length;
    await screen.findByRole("button", { name: "Operations for version 2" });
    const before = lists();
    const dialog = await openDialog(2);
    expect(await within(dialog).findByText("Version 2 is no longer stored.")).toBeInTheDocument();
    await waitFor(() => expect(lists()).toBe(before + 1));
  });

  test("a page left while the restore runs stays left", async () => {
    let answer: ((response: Response) => void) | undefined;
    const pending = new Promise<Response>((resolve) => {
      answer = resolve;
    });
    const fetchStub = stubRestore([checkOf(1)]);
    renderPage();
    const dialog = await openDialog(1);
    const button = await within(dialog).findByRole("button", { name: "Restore" });
    vi.stubGlobal("fetch", vi.fn((url: string, init?: RequestInit) => (init?.method === "POST" ? pending : fetchStub(url, init))));
    await userEvent.click(button);
    await userEvent.click(screen.getByText("leave"));
    expect(await screen.findByText(/^entities list/)).toBeInTheDocument();
    answer?.(jsonResponse(200, { version: 4 }));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Version 1 restored as version 4"));
    expect(screen.getByTestId("location")).toHaveTextContent(/^\/entities$/);
  });
});
