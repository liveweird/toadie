import { describe, expect, test } from "vitest";
import { blueprintResponse, entityResponse } from "../test/fixtures";
import { entitySourceExportFileName, entitySourceExportJson } from "./entitySourceExport";

describe("entitySourceExportJson", () => {
  const blueprints = [blueprintResponse({ identifier: "service" }), blueprintResponse({ id: 2, identifier: "team" })];

  test("is a bare array of importable entity documents, in the given order", () => {
    const json = entitySourceExportJson(
      [entityResponse({ identifier: "b", title: "B" }), entityResponse({ id: 6, blueprint: "team", identifier: "a", title: "A" })],
      blueprints,
    );
    const parsed = JSON.parse(json) as Array<Record<string, unknown>>;
    expect(parsed.map((doc) => `${doc.blueprint}/${doc.identifier}`)).toEqual(["service/b", "team/a"]);
    expect(json.startsWith("[")).toBe(true);
  });

  test("never carries the source address or the sync stamps", () => {
    const json = entitySourceExportJson(
      [entityResponse({ sourceUrl: "https://example.test/x.json", lastSyncedAt: 5 })],
      blueprints,
    );
    expect(json).not.toContain("example.test");
    expect(json).not.toContain("lastSyncedAt");
  });

  test("an entity whose blueprint is not loaded refuses the whole export instead of skipping it", () => {
    expect(() => entitySourceExportJson([entityResponse({ blueprint: "gone" })], blueprints)).toThrow(/gone/);
  });

  test("an empty location exports an empty array", () => {
    expect(JSON.parse(entitySourceExportJson([], blueprints))).toEqual([]);
  });
});

describe("entitySourceExportFileName", () => {
  test("is named by the first 12 hex digits of the key, never by the address", () => {
    expect(entitySourceExportFileName("0123456789abcdef".repeat(4))).toBe("toadie-source-0123456789ab.json");
  });
});
