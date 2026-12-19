import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { reviewPolicyValidation, toReviewPolicyFormValues, toReviewPolicyRequest } from "./reviewPolicyForm";

const t = i18n.t.bind(i18n);
const rules = reviewPolicyValidation(t);

describe("reviewPolicyForm", () => {
  test("the form mirrors the stored policy and the request is plain numbers", () => {
    const values = toReviewPolicyFormValues({ shouldReviewAfterDays: 90, mustReviewAfterDays: 180, updatedAt: 7 });
    expect(values).toEqual({ should: 90, must: 180 });
    expect(toReviewPolicyRequest(values)).toEqual({ shouldReviewAfterDays: 90, mustReviewAfterDays: 180 });
  });

  test("the due period must be a whole number of at least one day", () => {
    expect(rules.should(30)).toBeNull();
    expect(rules.should(1)).toBeNull();
    expect(rules.should("")).toBe("Enter a whole number of days");
    expect(rules.should(2.5)).toBe("Enter a whole number of days");
    expect(rules.should(0)).toBe("Must be at least 1 day");
  });

  test("the overdue period must be whole, at most 3650 and longer than the due one", () => {
    expect(rules.must(60, { should: 30, must: 60 })).toBeNull();
    expect(rules.must(3650, { should: 30, must: 3650 })).toBeNull();
    expect(rules.must("", { should: 30, must: "" })).toBe("Enter a whole number of days");
    expect(rules.must(3651, { should: 30, must: 3651 })).toBe("Must be at most 3650 days");
    expect(rules.must(30, { should: 30, must: 30 })).toBe("Must be longer than the due period");
    expect(rules.must(10, { should: 30, must: 10 })).toBe("Must be longer than the due period");
    // An unreadable due period leaves that comparison to the due field's own message.
    expect(rules.must(10, { should: "", must: 10 })).toBeNull();
  });
});
