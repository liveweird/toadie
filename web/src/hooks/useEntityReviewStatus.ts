import { useCallback, useMemo } from "react";
import { useQuery } from "@tanstack/react-query";
import { getEntityReviewStatus, type EntityReviewStatus } from "../api/entityReview";

/** How long one answer is trusted: a status only moves by the clock or by a write, and every
 *  entity mutation invalidates the `["entities"]` prefix this key sits under. */
const STALE_MS = 60_000;

/**
 * The review-status overlay (2.72.0): the ids of the entities that are due and overdue, in ONE
 * request per screen, answered by the server under the same definition as the list's
 * `reviewStatus` filter — the client never compares a date with a threshold. `statusOf(id)` is
 * `DUE`/`OVERDUE`, or `undefined` for a current entity AND while the overlay has not (or could
 * not) load: a failed or pending request simply shows no icon, it never breaks the page that
 * asked (advisory data, the `useEntityOptions` posture).
 */
export function useEntityReviewStatus(): {
  statusOf: (id: number) => Exclude<EntityReviewStatus, "CURRENT"> | undefined;
} {
  const { data } = useQuery({
    queryKey: ["entities", "reviewStatus"],
    queryFn: getEntityReviewStatus,
    staleTime: STALE_MS,
    retry: false,
  });
  const overdue = useMemo(() => new Set(data?.overdue), [data]);
  const due = useMemo(() => new Set(data?.due), [data]);
  const statusOf = useCallback(
    (id: number) => (overdue.has(id) ? "OVERDUE" : due.has(id) ? "DUE" : undefined),
    [overdue, due],
  );
  return { statusOf };
}
