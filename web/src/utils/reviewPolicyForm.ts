import type { TFunction } from "i18next";
import type { EntityReviewPolicy, EntityReviewPolicyRequest } from "../api/entityReview";
import { saveErrorMessage } from "./saveError";

// The review policy form (2.72.0): the two day thresholds as the ADMIN types them. The server's
// rule is `1 <= should < must <= 3650` (one whole-document replace, `403` before `400`); the
// rules here mirror it so a bad pair is named before the request — the server stays the gate.

/** The server's upper bound for the "overdue" period (10 years). */
export const MAX_REVIEW_DAYS = 3650;

/** Mantine's `NumberInput` emits `number | string` (a cleared field is `""`) — never `Number("")`. */
export type ReviewPolicyFormValues = { should: number | string; must: number | string };

export function toReviewPolicyFormValues(policy: EntityReviewPolicy): ReviewPolicyFormValues {
  return { should: policy.shouldReviewAfterDays, must: policy.mustReviewAfterDays };
}

/** A whole number of days, or null for an empty, fractional or non-numeric entry. */
function wholeDays(value: number | string): number | null {
  return typeof value === "number" && Number.isInteger(value) ? value : null;
}

/** The PUT body; only valid values reach it (the form blocks the submit otherwise). */
export function toReviewPolicyRequest(values: ReviewPolicyFormValues): EntityReviewPolicyRequest {
  return { shouldReviewAfterDays: Number(values.should), mustReviewAfterDays: Number(values.must) };
}

export function reviewPolicyValidation(t: TFunction) {
  return {
    should: (value: number | string) => {
      const days = wholeDays(value);
      if (days === null) return t("entityReview.policy.validation.whole");
      return days < 1 ? t("entityReview.policy.validation.shouldMin") : null;
    },
    must: (value: number | string, values: ReviewPolicyFormValues) => {
      const days = wholeDays(value);
      if (days === null) return t("entityReview.policy.validation.whole");
      if (days > MAX_REVIEW_DAYS) return t("entityReview.policy.validation.mustMax");
      const should = wholeDays(values.should);
      return should !== null && days <= should ? t("entityReview.policy.validation.mustAfterShould") : null;
    },
  };
}

export function reviewPolicySaveErrorMessage(err: unknown, t: TFunction): string {
  return saveErrorMessage(err, t, {
    forbidden: "entityReview.policy.error.permission",
    invalid: "entityReview.policy.error.validation",
    failedStatus: "entityReview.policy.error.saveFailedStatus",
    failed: "entityReview.policy.error.saveFailed",
  });
}
