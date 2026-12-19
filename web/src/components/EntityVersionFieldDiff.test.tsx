import { describe, expect, test } from "vitest";
import { screen, within } from "@testing-library/react";
import EntityVersionFieldDiff from "./EntityVersionFieldDiff";
import { blueprintResponse, entityVersion } from "../test/fixtures";
import { renderWithProviders } from "../test/render";
import { diffVersions, describeVersion, type VersionContent } from "../utils/entityVersionDiff";

const blueprint = blueprintResponse({
  schema: {
    properties: {
      language: { type: "string", title: "Language" },
      notes: { type: "string", format: "markdown", title: "Notes" },
      tags: { type: "array", title: "Tags", items: { type: "string" } },
      links: { type: "object", title: "Links" },
      active: { type: "boolean", title: "Active" },
    },
    required: [],
  },
  relations: { depends: { target: "service", title: "Depends on", many: true, required: false } },
});

function content(overrides: Partial<VersionContent>): VersionContent {
  const { identifier, title, icon, team, properties, relations } = entityVersion();
  return { identifier, title, icon, team, properties, relations, ...overrides };
}

function renderDiff(before: Partial<VersionContent>, after: Partial<VersionContent>, showUnchanged = false) {
  const { fields } = diffVersions(content(before), content(after), blueprint);
  return renderWithProviders(
    <EntityVersionFieldDiff fields={fields} blueprint={blueprint} older={4} newer={5} showUnchanged={showUnchanged} />,
  );
}

describe("EntityVersionFieldDiff", () => {
  test("one named table per group, field labels as row headers, a status in words on every row", () => {
    renderDiff(
      { properties: { language: "kotlin" }, relations: { depends: ["a"] }, team: "t1" },
      { title: "Checkout 2", properties: { language: "go", active: true }, relations: {}, team: ["t1"] },
    );
    const basics = screen.getByRole("table", { name: "Basics: fields of version 4 compared with version 5" });
    expect(within(basics).getByRole("rowheader", { name: "Title" })).toBeInTheDocument();
    expect(within(basics).getByText("Changed")).toBeInTheDocument();
    // identifier did not change, so it is not listed
    expect(within(basics).queryByRole("rowheader", { name: "Identifier" })).not.toBeInTheDocument();

    const properties = screen.getByRole("table", { name: "Properties: fields of version 4 compared with version 5" });
    expect(within(properties).getByRole("rowheader", { name: "Language" })).toBeInTheDocument();
    expect(within(properties).getByRole("rowheader", { name: "Active" })).toBeInTheDocument();
    expect(within(properties).getByText("Added")).toBeInTheDocument();
    expect(within(properties).getByText("True")).toBeInTheDocument();

    const relations = screen.getByRole("table", { name: "Relations: fields of version 4 compared with version 5" });
    expect(within(relations).getByText("Removed")).toBeInTheDocument();

    const team = screen.getByRole("table", { name: "Team: fields of version 4 compared with version 5" });
    expect(within(team).getByText("Same value, written differently")).toBeInTheDocument();
    expect(within(team).getByText("Changed")).toBeInTheDocument();
    // column headers name both versions
    expect(within(team).getByRole("columnheader", { name: "Older: version 4" })).toBeInTheDocument();
    expect(within(team).getByRole("columnheader", { name: "Newer: version 5" })).toBeInTheDocument();
  });

  test("list members carry a visible sign and a spoken word, the older side −, the newer side +", () => {
    renderDiff({ properties: { tags: ["a", "b"] } }, { properties: { tags: ["b", "c"] } });
    const table = screen.getByRole("table", { name: /Properties/ });
    expect(within(table).getByText("removed:")).toBeInTheDocument();
    expect(within(table).getByText("added:")).toBeInTheDocument();
    expect(table).toHaveTextContent("− removed: a");
    expect(table).toHaveTextContent("+ added: c");
  });

  test("a list with the same members says the order moved", () => {
    renderDiff({ properties: { tags: ["a", "b"] } }, { properties: { tags: ["b", "a"] } });
    expect(screen.getByText("Same values, different order")).toBeInTheDocument();
  });

  test("a long text is a line comparison in a named region; an unset side reads as a dash", () => {
    renderDiff(
      { properties: { notes: "one\ntwo" } },
      { properties: { notes: "one\nthree", links: { a: 1 } } },
    );
    const region = screen.getByRole("group", { name: "Notes: version 4 compared with version 5" });
    expect(region).toHaveTextContent("- two");
    expect(region).toHaveTextContent("+ three");
    const links = screen.getByRole("group", { name: "Links, version 5" });
    expect(links).toHaveTextContent('"a": 1');
    expect(screen.getAllByText("—").length).toBeGreaterThan(0);
  });

  test("a key the blueprint no longer declares shows under its technical id with the note", () => {
    renderDiff({ properties: { legacy_flag: "x" } }, { properties: { legacy_flag: "y" } });
    expect(screen.getByRole("rowheader", { name: /legacy_flag/ })).toHaveTextContent("This key is no longer part of the blueprint's schema.");
  });

  test("unchanged fields are listed only on request, once, in one cell", () => {
    const props = { properties: { language: "go" } };
    renderDiff(props, { ...props, title: "Renamed" });
    expect(screen.queryByRole("rowheader", { name: "Language" })).not.toBeInTheDocument();
    renderDiff(props, { ...props, title: "Renamed" }, true);
    expect(screen.getAllByRole("rowheader", { name: "Language" })).toHaveLength(1);
    expect(screen.getAllByText("Unchanged").length).toBeGreaterThan(0);
  });

  test("stored values are text: HTML and Markdown are shown as written, never rendered or linked", () => {
    renderDiff({ properties: { notes: "x" } }, { properties: { notes: "[link](https://evil.example)\n<img src=x onerror=alert(1)>" } });
    const region = screen.getByRole("group", { name: "Notes: version 4 compared with version 5" });
    expect(region).toHaveTextContent("[link](https://evil.example)");
    expect(region).toHaveTextContent("<img src=x onerror=alert(1)>");
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(document.querySelector("img")).toBeNull();
  });

  test("an empty text and booleans read in words", () => {
    renderDiff({ properties: { language: "x", active: true } }, { properties: { language: "", active: false } });
    expect(screen.getByText("(empty text)")).toBeInTheDocument();
    expect(screen.getByText("True")).toBeInTheDocument();
    expect(screen.getByText("False")).toBeInTheDocument();
  });

  test("an unset side is a dash for the eye and \"Not set\" for a screen reader", () => {
    renderDiff({ properties: {} }, { properties: { language: "go" } });
    const table = screen.getByRole("table", { name: /Properties/ });
    expect(within(table).getByText("—")).toHaveAttribute("aria-hidden", "true");
    expect(within(table).getByText("Not set")).toBeInTheDocument();
  });

  test("values keep their spaces and line breaks, and a difference only there is called out", () => {
    renderDiff({ properties: { language: "a  b" } }, { properties: { language: "a b" } });
    const spaced = screen.getByText((_, node) => node?.textContent === "a  b" && node.children.length === 0);
    expect(spaced).toHaveStyle({ whiteSpace: "pre-wrap" });
    // The doubled space is visible in the value itself, so it needs no note.
    expect(screen.queryByText("Differs only in spaces or line endings")).not.toBeInTheDocument();
  });

  test.each([
    ["trailing spaces", { language: "x" }, { language: "x " }],
    ["line endings in a long text", { notes: "one\r\ntwo" }, { notes: "one\ntwo" }],
    ["a list member", { tags: ["x"] }, { tags: ["x "] }],
  ])("%s: the two sides look alike, so a note says so", (_name, before, after) => {
    renderDiff({ properties: before }, { properties: after });
    expect(screen.getByText("Differs only in spaces or line endings")).toBeInTheDocument();
  });

  test("an empty member of a list reads as the empty-text label", () => {
    renderDiff({ properties: { tags: ["a", ""] } }, { properties: { tags: ["a"] } });
    const table = screen.getByRole("table", { name: /Properties/ });
    expect(table).toHaveTextContent("− removed: (empty text)");
  });

  test("with no older version it shows one version's content in a Value column and no status", () => {
    const fields = describeVersion(content({ properties: { language: "go", tags: ["a"] } }), blueprint);
    renderWithProviders(<EntityVersionFieldDiff fields={fields} blueprint={blueprint} older={null} newer={1} showUnchanged />);
    const table = screen.getByRole("table", { name: "Properties: fields of version 1" });
    expect(within(table).getByRole("columnheader", { name: "Value" })).toBeInTheDocument();
    expect(within(table).queryByRole("columnheader", { name: "Status" })).not.toBeInTheDocument();
    expect(within(table).getByText("go")).toBeInTheDocument();
    expect(within(table).getByText("a")).toBeInTheDocument();
  });

  test("renders nothing for an empty set of rows", () => {
    const { container } = renderWithProviders(
      <EntityVersionFieldDiff fields={[]} blueprint={blueprint} older={1} newer={2} showUnchanged={false} />,
    );
    expect(container.querySelector("table")).toBeNull();
  });

  test("with a history address builder every row links to its field's history, outside the row header (2.71.0)", () => {
    const { fields } = diffVersions(content({ properties: { language: "kotlin" } }), content({ title: "Checkout 2", properties: { language: "go" } }), blueprint);
    renderWithProviders(
      <EntityVersionFieldDiff
        fields={fields}
        blueprint={blueprint}
        older={4}
        newer={5}
        showUnchanged={false}
        historyTo={(path) => `/history?field=${path}`}
      />,
    );
    const language = screen.getByRole("link", { name: "History of this field: Language" });
    expect(language).toHaveAttribute("href", "/history?field=properties.language");
    expect(language).toHaveTextContent("History of this field");
    expect(screen.getByRole("link", { name: "History of this field: Title" })).toHaveAttribute("href", "/history?field=title");
    // the row header stays the bare label
    expect(screen.getByRole("rowheader", { name: "Language" })).toBeInTheDocument();
  });

  test("the pinned field's row is shown even when it is unchanged, and only that one", () => {
    const { fields } = diffVersions(
      content({ title: "A", properties: { language: "go", notes: "same" } }),
      content({ title: "B", properties: { language: "go", notes: "same" } }),
      blueprint,
    );
    const { unmount } = renderWithProviders(
      <EntityVersionFieldDiff fields={fields} blueprint={blueprint} older={1} newer={2} showUnchanged={false} pinnedPath="properties.language" />,
    );
    expect(screen.getByRole("rowheader", { name: "Language" })).toBeInTheDocument();
    expect(screen.getByRole("rowheader", { name: "Title" })).toBeInTheDocument();
    expect(screen.queryByRole("rowheader", { name: "Notes" })).not.toBeInTheDocument();
    unmount();
    renderWithProviders(<EntityVersionFieldDiff fields={fields} blueprint={blueprint} older={1} newer={2} showUnchanged={false} />);
    expect(screen.queryByRole("rowheader", { name: "Language" })).not.toBeInTheDocument();
  });

  test("without an address builder there is no history link", () => {
    renderDiff({ properties: { language: "kotlin" } }, { properties: { language: "go" } });
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
