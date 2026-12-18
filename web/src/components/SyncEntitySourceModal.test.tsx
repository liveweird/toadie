import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import SyncEntitySourceModal, { type SourceLocationTarget } from "./SyncEntitySourceModal";
import type { EntitySourceSyncCheckRow } from "../api/entitySources";
import { blueprintResponse, entityResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const KEY = "ab".repeat(32);
const ADDRESS = "https://raw.githubusercontent.com/acme/catalog/main/services.json";
const TARGET: SourceLocationTarget = { key: KEY, sourceUrl: ADDRESS, entityCount: 3 };
const REVISION = "0123456789abcdef0123456789abcdef01234567";

const doc = (identifier: string, title = identifier) => ({ blueprint: "service", identifier, title });
const FILE = [doc("pay", "Payments v2"), doc("checkout", "Checkout v2"), doc("fresh")];

const rows = (overrides: Partial<EntitySourceSyncCheckRow>[] = []): EntitySourceSyncCheckRow[] =>
  overrides.map((row, index) => ({ index, blueprint: "service", identifier: FILE[index]?.identifier, ...row }) as EntitySourceSyncCheckRow);

const DEFAULT_ROWS = [
  ...rows([
    { id: 1, status: "REMOTE_CHANGED", updatedAt: 100, order: 1 },
    { id: 2, status: "CONFLICT", updatedAt: 200, order: 2 },
    { status: "NEW", order: 0 },
  ]),
  { id: 4, blueprint: "service", identifier: "legacy", status: "MISSING", updatedAt: 400 } as EntitySourceSyncCheckRow,
];

type Handlers = {
  content?: string;
  fetch?: () => Response;
  check?: (body: { documents: unknown[] }) => Response;
  apply?: (body: { rows: Record<string, unknown>[] }) => Response;
  detail?: () => Response;
  state?: () => Response;
  review?: () => Response;
  source?: { key: string; provider: "GITHUB"; revision?: string };
};

function setup(handlers: Handlers = {}) {
  const stub = mockFetch([
    { match: "/api/v1/blueprints", respond: () => Response.json(pageOf([blueprintResponse()])) },
    {
      method: "POST",
      match: "/api/v1/entities/fetch",
      respond: handlers.fetch ?? (() => Response.json({ content: handlers.content ?? JSON.stringify(FILE), source: handlers.source ?? { key: KEY, provider: "GITHUB", revision: REVISION } })),
    },
    {
      method: "POST",
      match: `/api/v1/entity-sources/${KEY}/sync/check`,
      respond: (_url, init) => (handlers.check ?? (() => Response.json({ rows: DEFAULT_ROWS })))(JSON.parse(init?.body as string)),
    },
    {
      method: "POST",
      match: `/api/v1/entity-sources/${KEY}/sync`,
      respond: (_url, init) =>
        (
          handlers.apply ??
          ((body) => Response.json({ syncId: "s1", rows: body.rows.map((_, index) => ({ index, status: "UPDATED" })) }))
        )(JSON.parse(init?.body as string)),
    },
    { method: "PUT", match: `/api/v1/entity-sources/${KEY}/review`, respond: handlers.review ?? (() => Response.json({ key: KEY })) },
    {
      match: /\/api\/v1\/entities\/\d+\/sync$/,
      respond: handlers.state ?? (() => Response.json({ sourceUrl: ADDRESS, lastSyncedAt: 1, syncedDocument: doc("checkout", "Checkout") })),
    },
    {
      match: /\/api\/v1\/entities\/\d+$/,
      respond: handlers.detail ?? (() => Response.json(entityResponse({ id: 2, identifier: "checkout", title: "Checkout (Toadie)" }))),
    },
  ]);
  vi.stubGlobal("fetch", stub);
  return stub;
}

const callsTo = (stub: ReturnType<typeof setup>, method: string, suffix: string) =>
  stub.mock.calls.filter(([url, init]) => String(url).endsWith(suffix) && ((init as RequestInit | undefined)?.method ?? "GET") === method);
const bodyOf = (call: unknown[]) => JSON.parse((call[1] as RequestInit).body as string);

describe("SyncEntitySourceModal", () => {
  const onClose = vi.fn();

  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    onClose.mockReset();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const open = (target: SourceLocationTarget | null = TARGET) => renderWithProviders(<SyncEntitySourceModal target={target} onClose={onClose} />);

  test("fetches the file, checks its entity documents by key, and shows named groups with the defaults", async () => {
    const stub = setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    expect(within(decide).getByRole("radiogroup", { name: "Decision for service/checkout" })).toBeInTheDocument();
    // Nothing is preselected for an entity changed in both places.
    for (const radio of within(decide).getAllByRole("radio")) expect(radio).not.toBeChecked();
    expect(within(decide).getByText("Not decided yet")).toBeInTheDocument();
    expect(within(decide).getByText("Changed in both places")).toBeInTheDocument();

    const updates = screen.getByRole("group", { name: "Updates from the file" });
    expect(within(updates).getByRole("radio", { name: "Take version from file" })).toBeChecked();
    const added = screen.getByRole("group", { name: "New in the file" });
    expect(within(added).getByRole("radio", { name: "Add to Toadie" })).toBeChecked();
    const missing = screen.getByRole("group", { name: "No longer in the file" });
    expect(within(missing).getByRole("radio", { name: "Keep, stays linked" })).toBeChecked();
    expect(within(missing).getByRole("radio", { name: "Unlink from this file" })).not.toBeChecked();
    expect(within(missing).getByRole("radio", { name: "Delete from Toadie" })).not.toBeChecked();

    // The address is only ever in the body of the fetch, never in a path or a query string.
    expect(stub.mock.calls.every(([url]) => !String(url).includes("githubusercontent"))).toBe(true);
    expect(bodyOf(callsTo(stub, "POST", "/entities/fetch")[0])).toEqual({ url: ADDRESS });
    expect(bodyOf(callsTo(stub, "POST", "/sync/check")[0]).documents).toEqual(FILE);
    expect(screen.getByText("1 entity is still undecided. It is left alone and asked about again next time.")).toBeInTheDocument();
  });

  test("an undecided conflict is left alone: apply sends the rest in dependency order and the location is not recorded", async () => {
    const stub = setup();
    const user = userEvent.setup();
    open();
    await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(screen.getByRole("button", { name: "Apply sync" }));

    await screen.findByRole("table", { name: "Sync results" });
    expect(bodyOf(callsTo(stub, "POST", "/entity-sources/" + KEY + "/sync")[0]).rows).toEqual([
      { action: "CREATE", document: FILE[2] },
      { action: "TAKE_REMOTE", document: FILE[0], id: 1, expectedUpdatedAt: 100 },
    ]);
    expect(screen.getByText(/Added or changed: 2\./)).toBeInTheDocument();
    expect(callsTo(stub, "PUT", "/review")).toHaveLength(0);
  });

  test("deciding every conflict and the missing entity lets the apply record the location at the revision it read", async () => {
    const stub = setup();
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("radio", { name: "Keep Toadie version" }));
    expect(within(decide).queryByText("Not decided yet")).not.toBeInTheDocument();
    const missing = screen.getByRole("group", { name: "No longer in the file" });
    await user.click(within(missing).getByRole("radio", { name: "Unlink from this file" }));
    await user.click(screen.getByRole("button", { name: "Apply sync" }));

    await screen.findByRole("table", { name: "Sync results" });
    expect(bodyOf(callsTo(stub, "POST", "/entity-sources/" + KEY + "/sync")[0]).rows).toEqual([
      { action: "CREATE", document: FILE[2] },
      { action: "TAKE_REMOTE", document: FILE[0], id: 1, expectedUpdatedAt: 100 },
      { action: "KEEP_LOCAL", document: FILE[1], id: 2, expectedUpdatedAt: 200 },
      { action: "UNLINK", id: 4, expectedUpdatedAt: 400 },
    ]);
    await waitFor(() => expect(callsTo(stub, "PUT", "/review")).toHaveLength(1));
    expect(bodyOf(callsTo(stub, "PUT", "/review")[0])).toEqual({ revision: REVISION, readMillisAgo: expect.any(Number) });
  });

  test("a failed or changed row keeps the location unrecorded and says why", async () => {
    const stub = setup({
      apply: (body) =>
        Response.json({
          syncId: "s",
          rows: body.rows.map((row, index) => ({ index, status: row.action === "CREATE" ? "CREATED" : "STALE", identifier: "x" })),
        }),
    });
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("button", { name: "Take all file versions" }));
    await user.click(within(screen.getByRole("group", { name: "No longer in the file" })).getByRole("radio", { name: "Unlink from this file" }));
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    expect(await screen.findAllByText("Changed in Toadie since the preview. Check again.")).not.toHaveLength(0);
    expect(callsTo(stub, "PUT", "/review")).toHaveLength(0);
  });

  test("a decision can be taken back with Decide later", async () => {
    setup();
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("radio", { name: "Take version from file" }));
    expect(screen.queryByText(/still undecided/)).not.toBeInTheDocument();
    await user.click(within(decide).getByRole("button", { name: "Decide later" }));
    expect(within(decide).getByRole("radio", { name: "Take version from file" })).not.toBeChecked();
    expect(screen.getByText(/1 entity is still undecided/)).toBeInTheDocument();
  });

  test("Keep all and Take all decide every conflict at once", async () => {
    setup();
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("button", { name: "Keep all Toadie versions" }));
    expect(within(decide).getByRole("radio", { name: "Keep Toadie version" })).toBeChecked();
    expect(screen.queryByText(/still undecided/)).not.toBeInTheDocument();
    await user.click(within(decide).getByRole("button", { name: "Take all file versions" }));
    expect(within(decide).getByRole("radio", { name: "Take version from file" })).toBeChecked();
  });

  test("choosing to delete a missing entity warns and sends a delete last", async () => {
    const stub = setup();
    const user = userEvent.setup();
    open();
    const missing = await screen.findByRole("group", { name: "No longer in the file" });
    await user.click(within(missing).getByRole("radio", { name: "Delete from Toadie" }));
    expect(screen.getByText("Applying overwrites or deletes entities in Toadie.")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    const sent = bodyOf(callsTo(stub, "POST", "/entity-sources/" + KEY + "/sync")[0]).rows;
    expect(sent.at(-1)).toEqual({ action: "DELETE", id: 4, expectedUpdatedAt: 400 });
  });

  test("a refused delete is listed with the entities that still refer to it", async () => {
    setup({
      apply: (body) =>
        Response.json({
          syncId: "s",
          rows: body.rows.map((row, index) =>
            row.action === "DELETE" ? { index, status: "REFERENCED", identifier: "legacy", blueprint: "service", referrers: ["system/shop", "system/pay"] } : { index, status: "UPDATED" },
          ),
        }),
    });
    const user = userEvent.setup();
    open();
    const missing = await screen.findByRole("group", { name: "No longer in the file" });
    await user.click(within(missing).getByRole("radio", { name: "Delete from Toadie" }));
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    expect(await screen.findByText("Still referenced by: system/shop, system/pay")).toBeInTheDocument();
    expect(screen.getByText("Still referenced")).toBeInTheDocument();
  });

  test("an apply with an unknown outcome blocks applying again until a fresh check", async () => {
    let applies = 0;
    const stub = setup({
      apply: () => {
        applies += 1;
        return jsonResponse(503, { title: "Service Unavailable", status: 503 });
      },
    });
    const user = userEvent.setup();
    open();
    await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    expect(await screen.findByText(/The result of the last request is unknown/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Apply sync" })).not.toBeInTheDocument();
    expect(applies).toBe(1);

    await user.click(screen.getByRole("button", { name: "Check again" }));
    await screen.findByRole("button", { name: "Apply sync" });
    expect(callsTo(stub, "POST", "/entities/fetch")).toHaveLength(2);
  });

  test("a request the server refused saved nothing: the decisions stay and can be sent again", async () => {
    let refuse = true;
    const stub = setup({
      apply: () =>
        refuse ? jsonResponse(429, { title: "Too Many Requests", status: 429 }) : Response.json({ syncId: "s", rows: [] }),
    });
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("radio", { name: "Keep Toadie version" }));
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    expect(await screen.findByText(/nothing was saved\. Your choices are kept/)).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "Keep Toadie version" })).toBeChecked();
    refuse = false;
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    const sent = callsTo(stub, "POST", "/sync").map(bodyOf);
    expect(sent[1]).toEqual(sent[0]);
    expect(callsTo(stub, "POST", "/entities/fetch")).toHaveLength(1);
  });

  test("after any write the entity reads and the remote states are refreshed, without fetching the file again", async () => {
    const invalidate = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const stub = setup();
    const user = userEvent.setup();
    open();
    await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(screen.getByRole("button", { name: "Apply sync" }));
    await screen.findByRole("table", { name: "Sync results" });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entitySourceRemote"] });
    expect(callsTo(stub, "POST", "/entities/fetch")).toHaveLength(1);
    invalidate.mockRestore();
  });

  test("a row's differences load only when it is opened, Toadie version against the file's", async () => {
    const stub = setup();
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    expect(callsTo(stub, "GET", "/api/v1/entities/2")).toHaveLength(0);
    await user.click(within(decide).getByRole("button", { name: "Show differences" }));
    const diff = await screen.findByRole("group", { name: "Differences for service/checkout" });
    expect(diff).toHaveTextContent("Checkout (Toadie)");
    expect(diff).toHaveTextContent("Checkout v2");
    expect(screen.getByText(/Lines marked − are the Toadie version/)).toBeInTheDocument();
    await user.click(within(decide).getByRole("button", { name: "Hide differences" }));
    expect(screen.queryByRole("group", { name: "Differences for service/checkout" })).not.toBeInTheDocument();
  });

  test("a conflict says which side changed which fields, and the diff stands without it", async () => {
    setup();
    const user = userEvent.setup();
    const first = open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("button", { name: "Show differences" }));
    expect(await screen.findByText(/^Changed in Toadie since the last sync: title/)).toBeInTheDocument();
    expect(screen.getByText("Changed in the file since the last sync: title")).toBeInTheDocument();
    first.unmount();

    setup({ state: () => jsonResponse(500, { status: 500 }) });
    open();
    await user.click(within(await screen.findByRole("group", { name: "Needs your decision" })).getByRole("button", { name: "Show differences" }));
    expect(await screen.findByRole("group", { name: "Differences for service/checkout" })).toBeInTheDocument();
    expect(screen.queryByText(/since the last sync/)).not.toBeInTheDocument();
  });

  test("the review is dated by when the file was read, however long the decisions took", async () => {
    const missing = DEFAULT_ROWS[DEFAULT_ROWS.length - 1];
    const stub = setup({ check: () => Response.json({ rows: [missing] }) });
    const user = userEvent.setup();
    open();
    const finish = await screen.findByRole("button", { name: "Keep them and finish" });
    const now = Date.now();
    const clock = vi.spyOn(Date, "now").mockReturnValue(now + 20 * 60_000);
    await user.click(finish);
    await waitFor(() => expect(callsTo(stub, "PUT", "/review")).toHaveLength(1));
    clock.mockRestore();
    expect(bodyOf(callsTo(stub, "PUT", "/review")[0]).readMillisAgo).toBeGreaterThanOrEqual(20 * 60_000);
  });

  test("a new document's differences are the document itself, without asking for a stored side", async () => {
    const stub = setup();
    const user = userEvent.setup();
    open();
    const added = await screen.findByRole("group", { name: "New in the file" });
    await user.click(within(added).getByRole("button", { name: "Show differences" }));
    expect(await screen.findByRole("group", { name: "Differences for service/fresh" })).toHaveTextContent('"identifier": "fresh"');
    expect(callsTo(stub, "GET", "/api/v1/entities/0")).toHaveLength(0);
  });

  test("a stored side that cannot be read says so", async () => {
    setup({ detail: () => jsonResponse(500, { status: 500 }) });
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    await user.click(within(decide).getByRole("button", { name: "Show differences" }));
    expect(await screen.findByText("Could not load the Toadie version of this entity.")).toBeInTheDocument();
  });

  test("a long group shows 20 rows at a time and starts closed in a big file", async () => {
    const many = Array.from({ length: 45 }, (_, index) => ({ index, id: index + 1, blueprint: "service", identifier: `svc-${index}`, status: "REMOTE_CHANGED" as const, updatedAt: 1, order: index }));
    setup({ content: JSON.stringify(many.map((row) => doc(row.identifier))), check: () => Response.json({ rows: [...many, { index: 45, status: "CONFLICT", id: 99, identifier: "c", blueprint: "service", updatedAt: 1 }] }) });
    const user = userEvent.setup();
    open();
    const decide = await screen.findByRole("group", { name: "Needs your decision" });
    const updates = screen.getByRole("group", { name: "Updates from the file" });
    expect(within(decide).getAllByRole("radiogroup")).toHaveLength(1);
    // Closed: no rows mounted, the toggle says so.
    const toggle = within(updates).getByRole("button", { name: /Updates from the file/ });
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(within(updates).queryAllByRole("radiogroup")).toHaveLength(0);
    await user.click(toggle);
    expect(toggle).toHaveAttribute("aria-expanded", "true");
    expect(toggle).toHaveAttribute("aria-controls");
    expect(within(updates).getAllByRole("radiogroup")).toHaveLength(20);
    await user.click(within(updates).getByRole("button", { name: "Show more (25 left)" }));
    expect(within(updates).getAllByRole("radiogroup")).toHaveLength(40);
    await user.click(within(updates).getByRole("button", { name: "Show more (5 left)" }));
    expect(within(updates).getAllByRole("radiogroup")).toHaveLength(45);
  });

  test("a check that finds everything in sync records the location without an apply", async () => {
    const stub = setup({ check: () => Response.json({ rows: [0, 1, 2].map((index) => ({ index, status: "IN_SYNC", id: index + 1 })) }) });
    open();
    expect(await screen.findByText("Everything is up to date.")).toBeInTheDocument();
    await waitFor(() => expect(callsTo(stub, "PUT", "/review")).toHaveLength(1));
    expect(bodyOf(callsTo(stub, "PUT", "/review")[0])).toEqual({ revision: REVISION, readMillisAgo: expect.any(Number) });
    expect(screen.getByRole("button", { name: "Apply sync" })).toBeDisabled();
  });

  test("when only entities that left the file remain, keeping them records the location without an apply", async () => {
    const missing = DEFAULT_ROWS[DEFAULT_ROWS.length - 1];
    const inSync = [0, 1, 2].map((index) => ({ index, status: "IN_SYNC", id: index + 1 }));
    const stub = setup({ check: () => Response.json({ rows: [...inSync, missing] }) });
    const user = userEvent.setup();
    open();
    const finish = await screen.findByRole("button", { name: "Keep them and finish" });
    expect(callsTo(stub, "PUT", "/review")).toHaveLength(0);
    await user.click(finish);
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(bodyOf(callsTo(stub, "PUT", "/review")[0])).toEqual({ revision: REVISION, readMillisAgo: expect.any(Number) });
    expect(callsTo(stub, "POST", "/sync")).toHaveLength(0);
  });

  test("no revision is sent when the fetch did not name it or named another location", async () => {
    const stub = setup({
      source: { key: "cd".repeat(32), provider: "GITHUB", revision: REVISION },
      check: () => Response.json({ rows: [{ index: 0, status: "IN_SYNC", id: 1 }] }),
    });
    open();
    await screen.findByText("Everything is up to date.");
    await waitFor(() => expect(callsTo(stub, "PUT", "/review")).toHaveLength(1));
    expect(bodyOf(callsTo(stub, "PUT", "/review")[0])).toEqual({ readMillisAgo: expect.any(Number) });
  });

  test("a failed review never fails the sync", async () => {
    setup({ review: () => jsonResponse(500, { status: 500 }), check: () => Response.json({ rows: [{ index: 0, status: "IN_SYNC", id: 1 }] }) });
    open();
    expect(await screen.findByText("Everything is up to date.")).toBeInTheDocument();
  });

  test("blueprints in the file are ignored with a note", async () => {
    setup({
      content: JSON.stringify([...FILE, { identifier: "service", title: "Service", schema: { properties: {} } }]),
      check: () => Response.json({ rows: [{ index: 0, status: "IN_SYNC", id: 1 }, { index: 1, status: "IN_SYNC", id: 2 }, { index: 2, status: "IN_SYNC", id: 3 }] }),
    });
    open();
    expect(await screen.findByText("1 blueprint in the file is ignored. Blueprints are never synced here.")).toBeInTheDocument();
  });

  test.each([
    ["not json", "The file is not valid JSON."],
    ["[]", "The file holds no entities."],
    [JSON.stringify({ identifier: "service", title: "Service", schema: { properties: {} } }), "The file holds only blueprints. Blueprints are never synced here."],
    [JSON.stringify([doc("a"), 3]), "The file holds items that are not entities. Fix the file and try again."],
  ])("a file that is not usable (%s) is explained and nothing is checked", async (content, message) => {
    const stub = setup({ content });
    open();
    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(callsTo(stub, "POST", "/sync/check")).toHaveLength(0);
    expect(screen.queryByRole("button", { name: "Apply sync" })).not.toBeInTheDocument();
  });

  test("a file with too many entities is refused before the check", async () => {
    const stub = setup({ content: JSON.stringify(Array.from({ length: 2001 }, (_, i) => doc(`e${i}`))) });
    open();
    expect(await screen.findByText("The file holds 2001 entities. At most 2000 can be synced at once.")).toBeInTheDocument();
    expect(callsTo(stub, "POST", "/sync/check")).toHaveLength(0);
  });

  test("a fetch that fails gets the shared address message and can be retried", async () => {
    let attempts = 0;
    const stub = setup({
      fetch: () => {
        attempts += 1;
        return attempts === 1 ? jsonResponse(502, { status: 502 }) : Response.json({ content: JSON.stringify(FILE) });
      },
    });
    const user = userEvent.setup();
    open();
    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(callsTo(stub, "POST", "/sync/check")).toHaveLength(0);
    await user.click(screen.getByRole("button", { name: "Check again" }));
    await screen.findByRole("group", { name: "Needs your decision" });
  });

  test("a check that fails is a clear message", async () => {
    setup({ check: () => jsonResponse(500, { status: 500 }) });
    open();
    expect(await screen.findByText("Toadie could not compare the file. Try again.")).toBeInTheDocument();
  });

  test("Cancel takes the initial focus and closes", async () => {
    setup();
    const user = userEvent.setup();
    open();
    await screen.findByRole("group", { name: "Needs your decision" });
    expect(screen.getByRole("button", { name: "Cancel" })).toHaveFocus();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalled();
  });

  test("a closed modal renders nothing and fetches nothing", () => {
    const stub = setup();
    open(null);
    expect(stub).not.toHaveBeenCalled();
  });
});
