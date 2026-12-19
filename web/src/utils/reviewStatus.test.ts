import { describe, expect, test } from "vitest";
import { asReviewFilter, REVIEW_FILTERS, reviewFilterStatuses } from "./reviewStatus";

describe("reviewStatus filter choices", () => {
  test("each choice stands for the server statuses a person means by it", () => {
    expect(reviewFilterStatuses("overdue")).toEqual(["OVERDUE"]);
    expect(reviewFilterStatuses("due")).toEqual(["DUE"]);
    expect(reviewFilterStatuses("due-or-overdue")).toEqual(["DUE", "OVERDUE"]);
    expect(reviewFilterStatuses("current")).toEqual(["CURRENT"]);
  });

  test("a URL or stored value reads as a choice only when it is one", () => {
    for (const filter of REVIEW_FILTERS) expect(asReviewFilter(filter)).toBe(filter);
    for (const junk of [null, undefined, "", "OVERDUE", "all", "due,overdue"]) expect(asReviewFilter(junk)).toBeNull();
  });
});
