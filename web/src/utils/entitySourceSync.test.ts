import { describe, expect, test, vi } from "vitest";
import type { EntitySourceSyncApplyRow, EntitySourceSyncCheckRow, EntitySourceSyncResult } from "../api/entitySources";
import { ApiError } from "../api/http";
import { blueprintResponse } from "../test/fixtures";
import {
  additionDiff,
  changedFields,
  applyWrites,
  changedEntityIds,
  choicesFor,
  entityName,
  groupOf,
  groupRows,
  initialChoices,
  isAlreadyReconciled,
  isDestructive,
  isHttpsAddress,
  leavesNothingOpen,
  planWrites,
  prepareSourceFile,
  rowKey,
  summarizeOutcomes,
  undecidedCount,
  type PlannedWrite,
  type SyncChoice,
} from "./entitySourceSync";

const row = (overrides: Partial<EntitySourceSyncCheckRow>): EntitySourceSyncCheckRow => ({ status: "IN_SYNC", ...overrides });
const doc = (identifier: string) => ({ blueprint: "service", identifier, title: identifier });

describe("prepareSourceFile", () => {
  const blueprints = [blueprintResponse()];

  test("keeps the entity documents in file order and counts the blueprints it ignores", () => {
    const text = JSON.stringify([doc("a"), { identifier: "service", title: "Service", schema: { properties: {} } }, doc("b")]);
    const prepared = prepareSourceFile(text, blueprints);
    expect(prepared).toMatchObject({ ok: true, blueprintCount: 1 });
    if (prepared.ok) expect(prepared.documents.map((d) => d.identifier)).toEqual(["a", "b"]);
  });

  test("a document without a blueprint is sent to the check, not mistaken for a blueprint", () => {
    const file = JSON.stringify([{ blueprint: "service", identifier: "a" }, { identifier: "b", title: "B" }]);
    expect(prepareSourceFile(file, [])).toMatchObject({
      ok: true,
      documents: [{ blueprint: "service", identifier: "a" }, { identifier: "b", title: "B" }],
      blueprintCount: 0,
    });
  });

  test("a blueprint inside the file never changes what its entities are compared by", () => {
    const redefined = { identifier: "service", schema: { properties: {} }, calculationProperties: { risk: { calculation: "1", type: "number" } } };
    const file = JSON.stringify([redefined, { blueprint: "service", identifier: "a", properties: { risk: 3 } }]);
    expect(prepareSourceFile(file, [])).toMatchObject({ ok: true, documents: [{ properties: { risk: 3 } }], blueprintCount: 1 });
  });

  test("refuses text that is not JSON, items that are not objects, and files without entities", () => {
    expect(prepareSourceFile("not json", blueprints)).toMatchObject({ ok: false, reason: "notJson" });
    // A dropped item would make its linked entity look like it left the file, so the whole file is refused.
    expect(prepareSourceFile(JSON.stringify([doc("a"), 5]), blueprints)).toMatchObject({ ok: false, reason: "badItems", count: 1 });
    expect(prepareSourceFile("[]", blueprints)).toMatchObject({ ok: false, reason: "noEntities" });
    expect(prepareSourceFile("", blueprints)).toMatchObject({ ok: false, reason: "noEntities" });
  });

  test("a file of blueprints only says so", () => {
    const text = JSON.stringify({ identifier: "service", title: "Service", schema: { properties: {} } });
    expect(prepareSourceFile(text, blueprints)).toMatchObject({ ok: false, reason: "onlyBlueprints" });
  });

  test("more than 2,000 entities are refused", () => {
    const text = JSON.stringify(Array.from({ length: 2001 }, (_, i) => doc(`e${i}`)));
    expect(prepareSourceFile(text, blueprints)).toMatchObject({ ok: false, reason: "tooMany", count: 2001 });
  });
});

describe("defaults, groups and choices", () => {
  test("every status is in exactly one group, and cannot-be-synced ones offer no choice", () => {
    expect(groupOf("CONFLICT")).toBe("decide");
    expect(groupOf("UNTRACKED_DIFFERENT")).toBe("decide");
    expect(groupOf("REMOTE_CHANGED")).toBe("updates");
    expect(groupOf("NEW")).toBe("added");
    expect(groupOf("LOCAL_CHANGED")).toBe("localOnly");
    expect(groupOf("MISSING")).toBe("missing");
    expect(groupOf("LINKED_ELSEWHERE")).toBe("notLinked");
    expect(groupOf("DUPLICATE")).toBe("cannot");
    expect(groupOf("IN_SYNC")).toBe("unchanged");
    for (const status of ["AMBIGUOUS", "INVALID", "DUPLICATE", "IN_SYNC", "STALE"] as const) expect(choicesFor(status)).toEqual([]);
  });

  test("the defaults: file changes are taken, Toadie changes kept, nothing chosen for a conflict", () => {
    const rows = [
      row({ index: 0, id: 1, status: "REMOTE_CHANGED" }),
      row({ index: 1, id: 2, status: "LOCAL_CHANGED" }),
      row({ index: 2, id: 3, status: "CONFLICT" }),
      row({ index: 3, id: 4, status: "UNTRACKED_DIFFERENT" }),
      row({ index: 4, status: "NEW" }),
      row({ id: 5, status: "MISSING" }),
      row({ index: 5, id: 6, status: "UNLINKED" }),
      row({ index: 6, id: 7, status: "IN_SYNC" }),
    ];
    expect(initialChoices(rows)).toEqual({
      d0: "TAKE_REMOTE",
      d1: "SKIP",
      d2: "DECIDE_LATER",
      d3: "DECIDE_LATER",
      d4: "CREATE",
      m5: "SKIP",
      d5: "SKIP",
    });
    expect(undecidedCount(rows, initialChoices(rows))).toBe(2);
    expect(undecidedCount(rows, { ...initialChoices(rows), d2: "KEEP_LOCAL" })).toBe(1);
  });

  test("rows are grouped and a missing entity is keyed by its id", () => {
    const rows = [row({ index: 0, status: "NEW" }), row({ id: 9, identifier: "gone", status: "MISSING" })];
    expect(groupRows(rows).added).toHaveLength(1);
    expect(groupRows(rows).missing).toHaveLength(1);
    expect(rowKey(rows[0])).toBe("d0");
    expect(rowKey(rows[1])).toBe("m9");
  });

  test("names read blueprint/identifier, falling back to the id", () => {
    expect(entityName({ blueprint: "service", identifier: "a" })).toBe("service/a");
    expect(entityName({ identifier: "a" })).toBe("a");
    expect(entityName({ id: 4 })).toBe("#4");
    expect(entityName({})).toBe("");
  });

  test("only https addresses are offered", () => {
    expect(isHttpsAddress("https://github.com/a/b/blob/main/x.json")).toBe(true);
    expect(isHttpsAddress("http://example.test/x.json")).toBe(false);
    expect(isHttpsAddress("javascript:alert(1)")).toBe(false);
  });
});

describe("planWrites", () => {
  const documents = [doc("a"), doc("b"), doc("c"), doc("d")];

  test("sends what was chosen with the document, id and stamp; skipped and undecided rows send nothing", () => {
    const rows = [
      row({ index: 0, id: 1, status: "REMOTE_CHANGED", updatedAt: 10, order: 1 }),
      row({ index: 1, status: "NEW", order: 0 }),
      row({ index: 2, id: 3, status: "CONFLICT", updatedAt: 30, order: 2 }),
      row({ index: 3, id: 4, status: "LOCAL_CHANGED", updatedAt: 40, order: 3 }),
    ];
    const writes = planWrites(rows, initialChoices(rows), documents);
    expect(writes.map((w) => w.request)).toEqual([
      { action: "CREATE", document: documents[1] },
      { action: "TAKE_REMOTE", document: documents[0], id: 1, expectedUpdatedAt: 10 },
    ]);
    const decided = planWrites(rows, { ...initialChoices(rows), d2: "KEEP_LOCAL" }, documents);
    expect(decided.map((w) => w.request.action)).toEqual(["CREATE", "TAKE_REMOTE", "KEEP_LOCAL"]);
    expect(decided[2].request).toEqual({ action: "KEEP_LOCAL", document: documents[2], id: 3, expectedUpdatedAt: 30 });
  });

  test("follows the check's apply order, keeps the returned order otherwise, and sends deletes last", () => {
    const rows = [
      row({ id: 9, status: "MISSING", updatedAt: 90 }),
      row({ index: 0, id: 1, status: "REMOTE_CHANGED", updatedAt: 10, order: 1 }),
      row({ id: 8, status: "MISSING", updatedAt: 80 }),
      row({ index: 1, status: "NEW", order: 0 }),
    ];
    const choices: Record<string, SyncChoice> = { ...initialChoices(rows), m9: "DELETE", m8: "UNLINK" };
    const writes = planWrites(rows, choices, documents);
    expect(writes.map((w) => `${w.request.action}${w.request.id ?? ""}`)).toEqual(["CREATE", "TAKE_REMOTE1", "UNLINK8", "DELETE9"]);
  });

  test("ignores a choice the row's status does not offer and rows without what the request needs", () => {
    const rows = [row({ index: 0, id: 1, status: "IN_SYNC" }), row({ index: 9, id: 2, status: "REMOTE_CHANGED" }), row({ status: "MISSING" })];
    expect(planWrites(rows, { d0: "TAKE_REMOTE", d9: "TAKE_REMOTE", m: "DELETE" }, documents)).toEqual([]);
  });

  test("an overwrite or a delete is destructive; a create, a keep, an unlink and a record are not", () => {
    const write = (request: EntitySourceSyncApplyRow, sameContent?: boolean): PlannedWrite => ({ key: "k", row: row({ sameContent }), request });
    expect(isDestructive(write({ action: "DELETE", id: 1 }))).toBe(true);
    expect(isDestructive(write({ action: "TAKE_REMOTE", id: 1 }))).toBe(true);
    expect(isDestructive(write({ action: "TAKE_REMOTE", id: 1 }, true))).toBe(false);
    expect(isDestructive(write({ action: "CREATE" }))).toBe(false);
    expect(isDestructive(write({ action: "KEEP_LOCAL", id: 1 }))).toBe(false);
    expect(isDestructive(write({ action: "UNLINK", id: 1 }))).toBe(false);
  });
});

describe("applyWrites", () => {
  const writeOf = (n: number, action: EntitySourceSyncApplyRow["action"] = "TAKE_REMOTE"): PlannedWrite => ({
    key: `d${n}`,
    row: row({ index: n, id: n }),
    request: { action, id: n },
  });
  const okSend = (status: EntitySourceSyncResult["status"] = "UPDATED") =>
    vi.fn(async (rows: EntitySourceSyncApplyRow[]) => ({ syncId: "s", rows: rows.map((_, index) => ({ index, status })) }));

  test("sends 200 rows per request in order and reports progress", async () => {
    const send = okSend();
    const progress = vi.fn();
    const run = await applyWrites(Array.from({ length: 450 }, (_, i) => writeOf(i)), send, progress);
    expect(send.mock.calls.map((call) => call[0].length)).toEqual([200, 200, 50]);
    expect(send.mock.calls[1][0][0].id).toBe(200);
    expect(progress).toHaveBeenLastCalledWith(450, 450);
    expect(run.failure).toBeNull();
    expect(summarizeOutcomes(run.outcomes)).toMatchObject({ written: 450, failed: 0, notSent: 0 });
  });

  test("a failed request stops the run: earlier rows keep their results, later ones are not sent, and the outcome is unknown unless it was a 4xx", async () => {
    const send = vi
      .fn<(rows: EntitySourceSyncApplyRow[]) => Promise<{ syncId: string; rows: EntitySourceSyncResult[] }>>()
      .mockResolvedValueOnce({ syncId: "s", rows: Array.from({ length: 200 }, (_, index) => ({ index, status: "UPDATED" as const })) })
      .mockRejectedValueOnce(new ApiError(503, null));
    const run = await applyWrites(Array.from({ length: 450 }, (_, i) => writeOf(i)), send);
    expect(send).toHaveBeenCalledTimes(2);
    expect(run.failure).toMatchObject({ unknown: true });
    expect(summarizeOutcomes(run.outcomes)).toMatchObject({ written: 200, notSent: 250 });

    const refused = await applyWrites([writeOf(1)], vi.fn().mockRejectedValue(new ApiError(400, null)));
    expect(refused.failure).toMatchObject({ unknown: false });
    const network = await applyWrites([writeOf(1)], vi.fn().mockRejectedValue(new TypeError("Failed to fetch")));
    expect(network.failure).toMatchObject({ unknown: true });
  });

  test("a row the response leaves out is an error, not silence", async () => {
    const send = vi.fn(async () => ({ syncId: "s", rows: [{ index: 0, status: "UPDATED" as const }] }));
    const run = await applyWrites([writeOf(1), writeOf(2)], send);
    expect(run.outcomes.map((o) => o.result?.status)).toEqual(["UPDATED", "ERROR"]);
  });

  test("a referenced delete is retried while a pass deleted something, and never when nothing was", async () => {
    // Entity 1 is referenced by 2: the first pass deletes 2 and refuses 1, the second pass deletes 1.
    let pass = 0;
    const send = vi.fn(async (rows: EntitySourceSyncApplyRow[]) => {
      pass += 1;
      return {
        syncId: "s",
        rows: rows.map((r, index) => ({
          index,
          status: r.id === 1 && pass === 1 ? ("REFERENCED" as const) : ("DELETED" as const),
          referrers: r.id === 1 ? ["service/two"] : undefined,
        })),
      };
    });
    const run = await applyWrites([writeOf(1, "DELETE"), writeOf(2, "DELETE")], send);
    expect(send).toHaveBeenCalledTimes(2);
    expect(send.mock.calls[1][0].map((r) => r.id)).toEqual([1]);
    expect(summarizeOutcomes(run.outcomes)).toMatchObject({ deleted: 2, failed: 0 });

    const stuck = vi.fn(async (rows: EntitySourceSyncApplyRow[]) => ({ syncId: "s", rows: rows.map((_, index) => ({ index, status: "REFERENCED" as const })) }));
    const mutual = await applyWrites([writeOf(1, "DELETE"), writeOf(2, "DELETE")], stuck);
    expect(stuck).toHaveBeenCalledTimes(1);
    expect(summarizeOutcomes(mutual.outcomes)).toMatchObject({ failed: 2 });
  });

  test("summarizes every kind of result", () => {
    const outcome = (status: EntitySourceSyncResult["status"] | null) => ({
      write: writeOf(1),
      result: status === null ? null : { index: 0, status },
    });
    expect(
      summarizeOutcomes(
        (["CREATED", "UPDATED", "KEPT", "UNLINKED", "DELETED", "UNCHANGED", "STALE", "REFERENCED", "INVALID", null] as const).map(outcome),
      ),
    ).toEqual({ written: 2, kept: 1, unlinked: 1, deleted: 1, unchanged: 1, failed: 3, notSent: 1 });
  });
});

describe("changedFields", () => {
  test("names the fields that differ; an absent field, null and an empty section are the same", () => {
    const before = { blueprint: "service", identifier: "a", title: "A", icon: null, properties: { tier: "gold", tags: ["x"] } };
    const after = { blueprint: "service", identifier: "A", title: "B", properties: { tags: ["x"], cost: 1 }, relations: { system: "s" } };
    expect(changedFields(before, after)).toEqual(["title", "properties.tier", "properties.cost", "relations.system"]);
    expect(changedFields(before, { title: "A", properties: before.properties, relations: {} })).toEqual([]);
  });
});

describe("what is left open", () => {
  const rows = [
    row({ index: 0, id: 1, status: "REMOTE_CHANGED" }),
    row({ index: 1, id: 2, status: "CONFLICT" }),
    row({ index: 2, status: "NEW" }),
    row({ id: 3, status: "MISSING" }),
    row({ index: 3, id: 4, status: "LOCAL_CHANGED" }),
    row({ index: 4, id: 5, status: "IN_SYNC" }),
    row({ index: 5, id: 6, status: "UNLINKED" }),
  ];
  const settled = { d0: "TAKE_REMOTE", d1: "KEEP_LOCAL", d2: "CREATE", m3: "UNLINK", d3: "SKIP", d5: "SKIP" } as Record<string, SyncChoice>;

  test("nothing is open when every change was taken or decided, whatever happens to a row that is not part of the file", () => {
    expect(leavesNothingOpen(rows, settled, null)).toBe(true);
    expect(leavesNothingOpen(rows, { ...settled, m3: "DELETE" }, null)).toBe(true);
    expect(leavesNothingOpen(rows, { ...settled, m3: "SKIP" }, null)).toBe(true);
  });

  test("an undecided conflict and a skipped file change stay open", () => {
    expect(leavesNothingOpen(rows, { ...settled, d1: "DECIDE_LATER" }, null)).toBe(false);
    expect(leavesNothingOpen(rows, { ...settled, d0: "SKIP" }, null)).toBe(false);
    expect(leavesNothingOpen(rows, { ...settled, d2: "SKIP" }, null)).toBe(false);
  });

  test("a document that cannot be synced always stays open", () => {
    for (const status of ["INVALID", "AMBIGUOUS", "DUPLICATE", "STALE"] as const) {
      expect(leavesNothingOpen([row({ index: 0, status })], {}, null)).toBe(false);
    }
  });

  test("a failed, stale or never-sent row stays open after the apply", () => {
    const outcomes = (status: EntitySourceSyncResult["status"] | null) => [
      { write: { key: "d0", row: rows[0], request: { action: "TAKE_REMOTE" as const } }, result: status === null ? null : { index: 0, status } },
    ];
    expect(leavesNothingOpen(rows, settled, outcomes("UPDATED"))).toBe(true);
    expect(leavesNothingOpen(rows, settled, outcomes("STALE"))).toBe(false);
    expect(leavesNothingOpen(rows, settled, outcomes("ERROR"))).toBe(false);
    expect(leavesNothingOpen(rows, settled, outcomes(null))).toBe(false);
  });

  test("an empty check records nothing; a check with nothing to do and nothing open records the location", () => {
    expect(leavesNothingOpen([], {}, null)).toBe(false);
    expect(isAlreadyReconciled([row({ index: 0, status: "IN_SYNC" }), row({ index: 1, id: 1, status: "LOCAL_CHANGED" })])).toBe(true);
    expect(isAlreadyReconciled([row({ index: 0, status: "IN_SYNC" }), row({ index: 1, id: 1, status: "REMOTE_CHANGED" })])).toBe(false);
    expect(isAlreadyReconciled([row({ index: 0, status: "IN_SYNC" }), row({ id: 3, status: "MISSING" })])).toBe(false);
  });
});

describe("additionDiff", () => {
  test("marks every line as added, and falls back to the whole document above the diff budget", () => {
    expect(additionDiff("a\nb")).toEqual({
      kind: "detailed",
      lines: [
        { kind: "added", text: "a" },
        { kind: "added", text: "b" },
      ],
    });
    expect(additionDiff("x\n".repeat(2500))).toMatchObject({ kind: "fallback", before: "" });
  });
});

describe("an entity the file does not hold yet (2.91.0)", () => {
  const added = row({ id: 7, identifier: "added", status: "NOT_YET_IN_FILE", updatedAt: 70 });

  test("has its own group, is kept by default and can be unlinked or deleted", () => {
    expect(groupOf("NOT_YET_IN_FILE")).toBe("notYet");
    expect(initialChoices([added])).toEqual({ m7: "SKIP" });
    expect(planWrites([added], { m7: "SKIP" }, [])).toEqual([]);
    expect(planWrites([added], { m7: "UNLINK" }, []).map((write) => write.request)).toEqual([{ action: "UNLINK", id: 7, expectedUpdatedAt: 70 }]);
    expect(leavesNothingOpen([added], { m7: "SKIP" }, null)).toBe(true);
    expect(isAlreadyReconciled([added])).toBe(false);
  });
});

describe("changedEntityIds", () => {
  const outcome = (id: number | undefined, status: string | null) => ({
    write: { key: `k${id}`, row: row({ id }), request: { action: "TAKE_REMOTE" } },
    result: status === null ? null : { index: 0, status },
  });

  test("names what a run wrote or may have written, never a kept, unchanged or refused row", () => {
    const outcomes = [outcome(1, "UPDATED"), outcome(2, "KEPT"), outcome(3, "UNCHANGED"), outcome(4, "STALE"), outcome(5, "UNLINKED"), outcome(6, null), outcome(undefined, "CREATED")];
    expect([...changedEntityIds({ outcomes, failure: null } as unknown as Parameters<typeof changedEntityIds>[0])]).toEqual([1, 5, 6]);
  });
});
