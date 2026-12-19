import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { reviewedTitle } from "./entityReview";

const t = i18n.t.bind(i18n);
const WHEN = Date.UTC(2026, 2, 12, 9, 30);

describe("reviewedTitle", () => {
  test("a row written without a reviewer was never reviewed", () => {
    expect(reviewedTitle({ lastReviewedAt: 0 }, t, "en")).toBe("Never reviewed");
  });

  test("names the reviewer and the date, with the account state that matters", () => {
    const base = { lastReviewedAt: WHEN, reviewerName: "Ada", reviewerDeleted: false, reviewerServiceAccount: false };
    expect(reviewedTitle(base, t, "en")).toMatch(/^Last reviewed .*2026.* by Ada$/);
    expect(reviewedTitle({ ...base, reviewerDeleted: true }, t, "en")).toMatch(/by Ada \(deleted\)$/);
    expect(reviewedTitle({ ...base, reviewerServiceAccount: true }, t, "en")).toMatch(/by Ada \(integration client\)$/);
  });

  test("without a reviewer name the date stands alone", () => {
    expect(reviewedTitle({ lastReviewedAt: WHEN }, t, "en")).toMatch(/^Last reviewed .*2026/);
    expect(reviewedTitle({ lastReviewedAt: WHEN }, t, "en")).not.toContain(" by ");
  });
});
