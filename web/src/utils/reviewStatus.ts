import type { EntityReviewStatus } from "../api/entityReview";

// The Review status filter (2.72.0). One picker value per CHOICE the user sees — "Due or overdue"
// is a choice of its own, not a pair of ticks — mapped to the server's repeatable `reviewStatus`
// parameter. The status itself is always the server's: this file only names the choices.

/** The choices of the Review status filter, in the order the picker shows them. */
export const REVIEW_FILTERS = ["overdue", "due", "due-or-overdue", "current"] as const;
export type ReviewFilter = (typeof REVIEW_FILTERS)[number];

const STATUSES_OF: Record<ReviewFilter, readonly EntityReviewStatus[]> = {
  overdue: ["OVERDUE"],
  due: ["DUE"],
  "due-or-overdue": ["DUE", "OVERDUE"],
  current: ["CURRENT"],
};

/** The server statuses a filter choice stands for (what the list sends as repeated `reviewStatus`). */
export function reviewFilterStatuses(filter: ReviewFilter): readonly EntityReviewStatus[] {
  return STATUSES_OF[filter];
}

/** A stored or URL value as a filter choice; anything else (junk, a stale link) reads as no filter. */
export function asReviewFilter(raw: string | null | undefined): ReviewFilter | null {
  return (REVIEW_FILTERS as readonly string[]).includes(raw ?? "") ? (raw as ReviewFilter) : null;
}
