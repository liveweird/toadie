import { describe, expect, test } from "vitest";
import { entityBulkChangePath, entityVersionsPath, entityVersionsUrl, entityViewPath, entityViewUrl } from "./entityLinks";

describe("entityBulkChangePath", () => {
  test("is the bare page without a scope", () => {
    expect(entityBulkChangePath()).toBe("/entities/bulk-change");
    expect(entityBulkChangePath({ blueprint: " ", q: null, team: "" })).toBe("/entities/bulk-change");
  });
  test("carries blueprint, q and team as encoded params", () => {
    expect(entityBulkChangePath({ blueprint: "service", q: "pay ments", team: "t&1" })).toBe(
      "/entities/bulk-change?blueprint=service&q=pay+ments&team=t%261",
    );
  });
});

describe("entityBulkChangePath review scope", () => {
  test("carries the review-status filter after the other params, and drops a blank one", () => {
    expect(entityBulkChangePath({ blueprint: "service", reviewStatus: "overdue" })).toBe(
      "/entities/bulk-change?blueprint=service&reviewStatus=overdue",
    );
    expect(entityBulkChangePath({ blueprint: "service", q: "x", team: "t", reviewStatus: "due-or-overdue" })).toBe(
      "/entities/bulk-change?blueprint=service&q=x&team=t&reviewStatus=due-or-overdue",
    );
    expect(entityBulkChangePath({ reviewStatus: " " })).toBe("/entities/bulk-change");
  });
});

describe("entityViewPath", () => {
  test("is the readable path for an ordinary identity", () => {
    expect(entityViewPath("service", "payments-api")).toBe("/entities/service/payments-api");
  });
  test("encodes each part, the five characters encodeURIComponent leaves bare included", () => {
    expect(entityViewPath("service", "it's+1")).toBe("/entities/service/it%27s%2B1");
    expect(entityViewPath("service", "a(b)*!")).toBe("/entities/service/a%28b%29%2A%21");
    expect(entityViewPath("service", "zażółć")).toBe("/entities/service/za%C5%BC%C3%B3%C5%82%C4%87");
  });
  test("writes a trailing dot of the identifier as %2E", () => {
    expect(entityViewPath("service", "v1.")).toBe("/entities/service/v1%2E");
    expect(entityViewPath("service", "v1.2")).toBe("/entities/service/v1.2");
  });
  test("falls back to the query form for a slash or backslash", () => {
    expect(entityViewPath("repository", "org/repo")).toBe("/entities/view?blueprint=repository&identifier=org%2Frepo");
    expect(entityViewPath("a/b", "x")).toBe("/entities/view?blueprint=a%2Fb&identifier=x");
    expect(entityViewPath("service", "a\\b")).toBe("/entities/view?blueprint=service&identifier=a%5Cb");
  });
  test("falls back to the query form for the identifier edit, in any case", () => {
    expect(entityViewPath("service", "Edit")).toBe("/entities/view?blueprint=service&identifier=Edit");
    expect(entityViewPath("5", "EDIT")).toBe("/entities/view?blueprint=5&identifier=EDIT");
  });
  test("falls back to the query form for a dot segment", () => {
    expect(entityViewPath("..", "x")).toBe("/entities/view?blueprint=..&identifier=x");
    expect(entityViewPath("service", ".")).toBe("/entities/view?blueprint=service&identifier=%2E");
  });
  test("keeps reserved-looking blueprint names in the path form", () => {
    expect(entityViewPath("new", "x")).toBe("/entities/new/x");
    expect(entityViewPath("view", "x")).toBe("/entities/view/x");
    expect(entityViewPath("bulk-change", "x")).toBe("/entities/bulk-change/x");
  });
  test("entityViewUrl prefixes this origin", () => {
    expect(entityViewUrl("service", "payments-api")).toBe(`${window.location.origin}/entities/service/payments-api`);
  });
});

describe("entityVersionsPath", () => {
  test("is one query form that carries the identity", () => {
    expect(entityVersionsPath("service", "payments-api")).toBe("/entities/versions?blueprint=service&identifier=payments-api");
  });
  test("carries every identity the path form cannot, encoded", () => {
    expect(entityVersionsPath("repository", "org/repo")).toBe("/entities/versions?blueprint=repository&identifier=org%2Frepo");
    expect(entityVersionsPath("service", "edit")).toBe("/entities/versions?blueprint=service&identifier=edit");
    expect(entityVersionsPath("..", "it's+1")).toBe("/entities/versions?blueprint=..&identifier=it%27s%2B1");
    expect(entityVersionsPath("service", "v1.")).toBe("/entities/versions?blueprint=service&identifier=v1%2E");
  });
  test("writes from and to only when they are positive whole numbers", () => {
    expect(entityVersionsPath("service", "x", { from: 3, to: 5 })).toBe("/entities/versions?blueprint=service&identifier=x&from=3&to=5");
    expect(entityVersionsPath("service", "x", { to: 5 })).toBe("/entities/versions?blueprint=service&identifier=x&to=5");
    expect(entityVersionsPath("service", "x", { from: null, to: undefined })).toBe("/entities/versions?blueprint=service&identifier=x");
    for (const bad of [0, -1, 1.5, Number.NaN, Number.POSITIVE_INFINITY]) {
      expect(entityVersionsPath("service", "x", { from: bad, to: bad })).toBe("/entities/versions?blueprint=service&identifier=x");
    }
  });
  test("writes the field of a field history after the numbers, encoded like an identifier (2.71.0)", () => {
    expect(entityVersionsPath("service", "x", { from: 3, to: 5, field: "properties.tier" })).toBe(
      "/entities/versions?blueprint=service&identifier=x&from=3&to=5&field=properties.tier",
    );
    expect(entityVersionsPath("service", "x", { field: "team" })).toBe("/entities/versions?blueprint=service&identifier=x&field=team");
    // an id may hold anything: quotes, braces, ampersands, unicode and a trailing dot stay inside the one parameter
    expect(entityVersionsPath("service", "x", { field: "properties.a&b=\"{c}'ü." })).toBe(
      "/entities/versions?blueprint=service&identifier=x&field=properties.a%26b%3D%22%7Bc%7D%27%C3%BC%2E",
    );
    expect(entityVersionsPath("service", "x", { field: "" })).toBe("/entities/versions?blueprint=service&identifier=x");
    expect(entityVersionsPath("service", "x", { field: null })).toBe("/entities/versions?blueprint=service&identifier=x");
  });
  test("never collides with the entity page or the editor, and the entity page address is unchanged", () => {
    expect(entityVersionsPath("service", "x").startsWith("/entities/versions?")).toBe(true);
    expect(entityViewPath("service", "x")).toBe("/entities/service/x");
  });
  test("entityVersionsUrl prefixes this origin", () => {
    expect(entityVersionsUrl("service", "x", { to: 2 })).toBe(`${window.location.origin}/entities/versions?blueprint=service&identifier=x&to=2`);
  });
});
