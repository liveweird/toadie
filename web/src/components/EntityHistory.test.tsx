import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import EntityHistory from "./EntityHistory";
import { jsonResponse, mockFetch as routedFetch, type MockRoute } from "../test/http";
import { blueprintResponse, entityResponse, pageOf } from "../test/fixtures";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const TOKEN_KEY = "toadie.auth.token";

type FetchMock = ReturnType<typeof vi.fn>;

const BLUEPRINT = blueprintResponse({
  schema: {
    properties: { stage: { type: "string", title: "Stage" }, tier: { type: "string" } },
    required: [],
  },
  relations: { owner: { title: "Owning team", target: "team", required: false, many: false } },
});

let nextId = 1;

function event(type: string, params: Record<string, string> = {}, who: Record<string, unknown> = {}) {
  return {
    id: nextId++,
    entityId: 5,
    userId: 2,
    userName: "Mona Maintainer",
    userDeleted: false,
    userServiceAccount: false,
    timestamp: Date.UTC(2026, 7, 30, 9, 15),
    type,
    params,
    ...who,
  };
}

function servePage(mockFetch: FetchMock, items: unknown[], total = items.length) {
  mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, pageOf(items, { pageSize: 10, total }))));
}

function renderHistory(entity = entityResponse()) {
  return renderWithProviders(<EntityHistory entity={entity} blueprint={BLUEPRINT} />);
}

describe("EntityHistory", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    nextId = 1;
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("renders every sentence type localized, with the actor and timestamp", async () => {
    servePage(mockFetch, [
      event("DELETED"),
      event("SYNCED", { changed: "title", "title.to": "From the source" }),
      event("SYNCED"),
      event("SYNCED", { origin: "sync-kept-local" }),
      event("UPDATED", { changed: "properties.stage,team", origin: "import-deferred" }),
      event("UPDATED", { changed: "properties.stage", origin: "import" }),
      event("UPDATED", { changed: "properties.stage", origin: "bulk", bulkId: "b-1" }),
      event("UPDATED", { changed: "title", origin: "restore", restoredVersion: "4" }),
      event("UPDATED", {
        changed: "relations.owner",
        origin: "cascade",
        causeEntityId: "9",
        causeBlueprint: "team",
        causeFrom: "payments",
        causeTo: "billing",
      }),
      event("UPDATED", { changed: "properties.stage,relations.owner" }),
      event("CREATED", { blueprint: "service", origin: "import" }),
      event("CREATED", { blueprint: "service" }),
    ]);
    renderHistory();

    expect(await screen.findByText("Entity deleted.")).toBeInTheDocument();
    expect(screen.getByText("Synced from the source: Title.")).toBeInTheDocument();
    expect(screen.getByText("Version 4 restored: Title.")).toBeInTheDocument();
    expect(screen.getByText("Synced from the source — no changes.")).toBeInTheDocument();
    expect(
      screen.getByText("Kept the Toadie version; the change in the source file was not applied."),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Entity updated by import (deferred references): Stage, Team."),
    ).toBeInTheDocument();
    expect(screen.getByText("Entity updated by import: Stage.")).toBeInTheDocument();
    expect(screen.getByText("Entity updated by a bulk change: Stage.")).toBeInTheDocument();
    expect(
      screen.getByText("Entity updated after team “payments” was renamed to “billing”: Owning team."),
    ).toBeInTheDocument();
    expect(screen.getByText("Entity updated: Stage, Owning team.")).toBeInTheDocument();
    expect(screen.getByText("Entity created by import.")).toBeInTheDocument();
    expect(screen.getByText("Entity created.")).toBeInTheDocument();
    expect(screen.getAllByText(/Mona Maintainer ·/)).toHaveLength(12);
    expect(screen.getByText("Only the newest entries are kept; older ones are removed automatically.")).toBeInTheDocument();
  });

  test("a mark as reviewed reads as its own sentence, names its reviewer, and a bulk mark says so (2.72.0)", async () => {
    servePage(mockFetch, [
      event("REVIEWED", { origin: "bulk", bulkId: "b-7" }, { userName: "Bulk Reviewer" }),
      event("REVIEWED", {}, { userName: "Ada Reviewer" }),
    ]);
    renderHistory();

    expect(await screen.findByText("Marked as reviewed.")).toBeInTheDocument();
    expect(screen.getByText(/Ada Reviewer ·/)).toBeInTheDocument();
    expect(screen.getByText("Marked as reviewed in a bulk action.")).toBeInTheDocument();
    expect(screen.getByText(/Bulk Reviewer ·/)).toBeInTheDocument();
    // A mark stores no version, so it never links to a comparison.
    expect(screen.queryByRole("link", { name: /View changes/ })).not.toBeInTheDocument();
  });

  test("an entry whose version is still stored links to that version's comparison; the others carry no link (2.71.0)", async () => {
    servePage(mockFetch, [
      event("DELETED"),
      event("UPDATED", { changed: "properties.stage" }, { version: 7 }),
      event("SYNCED"),
      event("CREATED", { blueprint: "service" }, { version: 1 }),
    ]);
    renderHistory(entityResponse({ blueprint: "service", identifier: "check/out" }));

    await screen.findByText("Entity deleted.");
    const links = screen.getAllByRole("link", { name: /View changes/ });
    expect(links.map((link) => link.getAttribute("href"))).toEqual([
      "/entities/versions?blueprint=service&identifier=check%2Fout&to=7",
      "/entities/versions?blueprint=service&identifier=check%2Fout&to=1",
    ]);
    expect(links.map((link) => link.textContent)).toEqual(["View changes", "View changes"]);
    expect(links[0]).toHaveAccessibleName("View changes made in version 7");
    expect(screen.getAllByText(/Mona Maintainer ·/)).toHaveLength(4);
  });

  describe("removing recorded values (2.79.0)", () => {
    const REDACT = "/api/v1/entities/5/events/1/redact";
    const admin = () => localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
    const paste = { changed: "properties.stage", "properties.stage.from": "a", "properties.stage.to": "PASTED" };

    /** The history (its values gone after the POST), the count and the removal, each replaceable. */
    function serve(related: MockRoute["respond"], removal: MockRoute["respond"]) {
      let removed = false;
      const pasted = event("UPDATED", paste, { version: 2 });
      const fetch = routedFetch([
        {
          match: "/api/v1/entities/5/events",
          respond: () =>
            jsonResponse(
              200,
              pageOf(
                [
                  removed
                    ? { ...pasted, params: { changed: "properties.stage", redactedAt: String(Date.UTC(2026, 11, 20, 9, 0)) } }
                    : pasted,
                  event("UPDATED", { changed: "properties.tier" }),
                  event("CREATED"),
                ],
                { pageSize: 10, total: 3 },
              ),
            ),
        },
        { match: REDACT, respond: related },
        {
          method: "POST",
          match: REDACT,
          respond: (url, init) => {
            removed = true;
            return typeof removal === "function" ? removal(url, init) : jsonResponse((removal as { status: number }).status, (removal as { body: unknown }).body);
          },
        },
      ]);
      vi.stubGlobal("fetch", fetch);
      return fetch;
    }

    const opener = () => screen.findByRole("button", { name: /^Remove the values recorded on .*: Stage$/ });

    test("only an administrator sees it, and only on an entry that records a value", async () => {
      serve({ status: 200, body: { relatedEvents: 0 } }, { status: 200, body: { redactedEvents: 1 } });
      const { unmount } = renderHistory();
      await screen.findByText("Stage: a → PASTED");
      expect(screen.queryByRole("button", { name: /Remove the values/ })).toBeNull();
      unmount();

      admin();
      renderHistory();
      expect(await opener()).toHaveTextContent("Remove recorded values…");
      expect(screen.getAllByRole("button", { name: /Remove the values/ })).toHaveLength(1);
      expect(screen.getAllByRole("link", { name: /View changes/ })).toHaveLength(1);
    });

    test("removes the entry's values and, when ticked, the related entries'; the entry then says so", async () => {
      admin();
      const user = userEvent.setup();
      const fetch = serve({ status: 200, body: { relatedEvents: 2 } }, { status: 200, body: { redactedEvents: 3 } });
      renderHistory(entityResponse({ sourceUrl: "https://example.com/x.yaml" }));
      await user.click(await opener());

      const dialog = await screen.findByRole("dialog", { name: "Remove the recorded values?" });
      const box = await within(dialog).findByRole("checkbox", {
        name: "Also remove all values from 2 other entries that record these fields",
      });
      expect(box).not.toBeChecked();
      expect(dialog).toHaveTextContent("will be removed from this History entry for good: Stage.");
      expect(dialog).toHaveTextContent("The copy from the last sync of this entity's source keeps it");
      expect(dialog).toHaveTextContent("A password or token must be changed where it comes from.");
      expect(dialog).toHaveTextContent("If it still holds the value, correct it first");
      expect(dialog).toHaveTextContent("An entry that says a field was cleared still holds the old value.");
      expect(dialog).not.toHaveTextContent("PASTED");
      await user.click(box);
      await user.click(within(dialog).getByRole("button", { name: "Remove values" }));

      await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Values removed from 3 entries"));
      expect(await screen.findByText(/^Values removed by an administrator on /)).toBeInTheDocument();
      expect(screen.getByText("Entity updated: Stage.")).toBeInTheDocument();
      expect(screen.queryByText(/PASTED/)).toBeNull();
      expect(screen.queryByRole("button", { name: /Remove the values/ })).toBeNull();
      await waitFor(() => expect(screen.getByRole("group", { name: "History" })).toHaveFocus());
      const post = fetch.mock.calls.find(([, init]) => init?.method === "POST");
      expect(JSON.parse(String(post?.[1]?.body))).toEqual({ includeRelated: true });
    });

    test("with no related entry there is no tick box, and cancelling sends nothing", async () => {
      admin();
      const user = userEvent.setup();
      const fetch = serve({ status: 200, body: { relatedEvents: 0 } }, { status: 200, body: { redactedEvents: 1 } });
      renderHistory();
      await user.click(await opener());
      const dialog = await screen.findByRole("dialog");
      expect(await within(dialog).findByText("No other entry of this entity records values for these fields.")).toBeInTheDocument();
      expect(within(dialog).queryByRole("checkbox")).toBeNull();
      expect(dialog).not.toHaveTextContent("The copy from the last sync");
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
      const control = await opener();
      await waitFor(() => expect(control).toHaveFocus());
      expect(fetch.mock.calls.some(([, init]) => init?.method === "POST")).toBe(false);
    });

    test("a count that fails is said and still lets this entry be cleaned; a refusal keeps the dialog open and says why", async () => {
      admin();
      const user = userEvent.setup();
      const problem = (status: number) => ({ status, body: { title: "x", status } });
      const fetch = serve(problem(500), { status: 200, body: { redactedEvents: 1 } });
      const { unmount } = renderHistory();
      await user.click(await opener());
      const dialog = await screen.findByRole("dialog");
      expect(await within(dialog).findByText(/^Could not check which other entries record these fields\./)).toBeInTheDocument();
      expect(within(dialog).queryByRole("checkbox")).toBeNull();
      await user.click(within(dialog).getByRole("button", { name: "Remove values" }));
      await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Values removed from 1 entry"));
      const post = fetch.mock.calls.find(([, init]) => init?.method === "POST");
      expect(JSON.parse(String(post?.[1]?.body))).toEqual({ includeRelated: false });
      unmount();

      nextId = 1;
      serve({ status: 200, body: { relatedEvents: 0 } }, problem(403));
      renderHistory();
      await user.click(await opener());
      const second = await screen.findByRole("dialog");
      await within(second).findByText(/^No other entry/);
      await user.click(within(second).getByRole("button", { name: "Remove values" }));
      expect(await within(second).findByText("Only an administrator can remove recorded values.")).toBeInTheDocument();
    });
  });

  test("an unknown origin falls back to the plain sentence; an incomplete cascade does too", async () => {
    servePage(mockFetch, [
      event("UPDATED", { changed: "title", origin: "teleport" }),
      event("UPDATED", { changed: "icon", origin: "cascade" }),
      event("CREATED", { origin: "teleport" }),
    ]);
    renderHistory();

    expect(await screen.findByText("Entity updated: Title.")).toBeInTheDocument();
    expect(screen.getByText("Entity updated: Icon.")).toBeInTheDocument();
    expect(screen.getByText("Entity created.")).toBeInTheDocument();
  });

  test("a valued change gets its own line; a name-only one leaves the sentence to say it", async () => {
    servePage(mockFetch, [
      event("UPDATED", {
        changed: "title,properties.tags,identifier,properties.stage",
        "title.from": "Checkout",
        "title.to": "Checkout service",
        "properties.tags.added": "billing",
        "properties.tags.removed": "legacy",
        "identifier.to": "checkout-svc",
      }),
    ]);
    renderHistory();

    expect(await screen.findByText("Title: Checkout → Checkout service")).toBeInTheDocument();
    expect(screen.getByText("tags: +billing −legacy")).toBeInTheDocument();
    expect(screen.getByText("Identifier: set to checkout-svc")).toBeInTheDocument();
    // Stage changed by name only — the sentence names it, no body line repeats it.
    expect(screen.queryByText(/^Stage:/)).toBeNull();
  });

  test("properties and relations are named by their blueprint title, else by the raw id", async () => {
    servePage(mockFetch, [
      event("UPDATED", {
        changed: "properties.stage,properties.tier,properties.gone,relations.owner,relations.vanished",
        "properties.stage.from": "dev",
        "properties.stage.to": "prod",
        "properties.gone.to": "x",
        "relations.vanished.to": "y",
      }),
    ]);
    renderHistory();

    expect(
      await screen.findByText("Entity updated: Stage, tier, gone, Owning team, vanished."),
    ).toBeInTheDocument();
    expect(screen.getByText("Stage: dev → prod")).toBeInTheDocument();
    expect(screen.getByText("gone: set to x")).toBeInTheDocument();
    expect(screen.getByText("vanished: set to y")).toBeInTheDocument();
  });

  test("an unknown field and an unknown event kind render raw", async () => {
    servePage(mockFetch, [event("RESTORED"), event("UPDATED", { changed: "somethingNew" })]);
    renderHistory();

    expect(await screen.findByText("RESTORED")).toBeInTheDocument();
    expect(screen.getByText("Entity updated: somethingNew.")).toBeInTheDocument();
  });

  test("the overflow and cascade notes pluralize", async () => {
    servePage(mockFetch, [
      event("UPDATED", { changed: "title", more: "1", cascaded: "1" }),
      event("UPDATED", { changed: "icon", more: "12", cascaded: "3" }),
      event("UPDATED", { changed: "team", more: "nope", cascaded: "0" }),
    ]);
    renderHistory();

    expect(await screen.findByText("…and 1 more field")).toBeInTheDocument();
    expect(screen.getByText("1 referring entity updated")).toBeInTheDocument();
    expect(screen.getByText("…and 12 more fields")).toBeInTheDocument();
    expect(screen.getByText("3 referring entities updated")).toBeInTheDocument();
    expect(screen.getAllByText(/more field/)).toHaveLength(2);
    expect(screen.getAllByText(/referring entit/)).toHaveLength(2);
  });

  test("the actor carries its account state", async () => {
    servePage(mockFetch, [
      event("UPDATED", { changed: "title" }, { userName: "ci-bot", userServiceAccount: true, userDeleted: true }),
      event("UPDATED", { changed: "title" }, { userName: "mcp-writer", userServiceAccount: true }),
      event("UPDATED", { changed: "title" }, { userName: "Gone Gary", userDeleted: true }),
      event("UPDATED", { changed: "title" }),
    ]);
    renderHistory();

    expect(await screen.findByText(/^ci-bot \(revoked integration client\) ·/)).toBeInTheDocument();
    expect(screen.getByText(/^mcp-writer \(integration client\) ·/)).toBeInTheDocument();
    expect(screen.getByText(/^Gone Gary \(deleted\) ·/)).toBeInTheDocument();
    expect(screen.getByText(/^Mona Maintainer ·/)).toBeInTheDocument();
  });

  test("an entity that predates the history ends in a created-by footer", async () => {
    servePage(mockFetch, [event("UPDATED", { changed: "title" })]);
    renderHistory(entityResponse({ creatorName: "Alice Creator", createdAt: Date.UTC(2026, 0, 5, 8, 30) }));

    expect(await screen.findByText("Entity updated: Title.")).toBeInTheDocument();
    expect(
      screen.getByText(/^Created by Alice Creator on .*2026.*, before change history was recorded\. Earlier changes are not shown\.$/),
    ).toBeInTheDocument();
  });

  test("the footer names a deleted creator and is absent once a CREATED event is shown", async () => {
    servePage(mockFetch, [event("CREATED", { blueprint: "service" })]);
    renderHistory(entityResponse({ creatorDeleted: true }));

    expect(await screen.findByText("Entity created.")).toBeInTheDocument();
    expect(screen.queryByText(/before change history was recorded/)).toBeNull();
  });

  test("with no events at all the footer sits under the empty note", async () => {
    servePage(mockFetch, [], 0);
    renderHistory(entityResponse({ creatorName: "Alice Creator", creatorDeleted: true }));

    expect(await screen.findByText("No history yet.")).toBeInTheDocument();
    expect(screen.getByText(/^Created by Alice Creator \(deleted\) on /)).toBeInTheDocument();
  });

  test("the footer belongs to the last page only", async () => {
    mockFetch.mockImplementation((url: string) =>
      Promise.resolve(
        jsonResponse(
          200,
          url.includes("page=2")
            ? pageOf([event("UPDATED", { changed: "icon" })], { page: 2, pageSize: 10, total: 11 })
            : pageOf([event("UPDATED", { changed: "title" })], { page: 1, pageSize: 10, total: 11 }),
        ),
      ),
    );
    const user = userEvent.setup();
    renderHistory();

    expect(await screen.findByText("Entity updated: Title.")).toBeInTheDocument();
    expect(screen.queryByText(/before change history was recorded/)).toBeNull();
    // The whole URL, not a substring: buildQuery returns no leading "?".
    expect(mockFetch.mock.calls[0][0]).toBe("/api/v1/entities/5/events?page=1&pageSize=10");

    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByText("Entity updated: Icon.")).toBeInTheDocument();
    expect(screen.getByText(/before change history was recorded/)).toBeInTheDocument();
  });

  test("a failed load shows an error instead of the empty note or the footer", async () => {
    mockFetch.mockResolvedValue(jsonResponse(500, { status: 500 }));
    renderHistory();

    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.queryByText("No history yet.")).toBeNull();
    expect(screen.queryByText(/before change history was recorded/)).toBeNull();
  });

  test("a pending load shows the named status", () => {
    mockFetch.mockImplementation(() => new Promise(() => {}));
    renderHistory();

    expect(screen.getByRole("status")).toBeInTheDocument();
  });
});
