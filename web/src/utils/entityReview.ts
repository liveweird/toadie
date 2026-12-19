import type { TFunction } from "i18next";
import type { Entity } from "../api/entities";
import { actorName } from "./entityFieldLabels";
import { formatDateTime } from "./relativeTime";

/**
 * The native-tooltip sentence for an entity's last review (2.72.0): when and by whom, "Never
 * reviewed" for a row written without a reviewer (`lastReviewedAt` 0), and the date alone when
 * the server named no reviewer (the three `reviewer*` members are present together or absent).
 */
export function reviewedTitle(
  entity: Pick<Entity, "lastReviewedAt" | "reviewerName" | "reviewerDeleted" | "reviewerServiceAccount">,
  t: TFunction,
  locale: string,
): string {
  if (entity.lastReviewedAt <= 0) return t("entityReview.list.tooltipNever");
  const date = formatDateTime(entity.lastReviewedAt, locale);
  if (entity.reviewerName === undefined) return t("entityReview.list.tooltipNoName", { date });
  const name = actorName(entity.reviewerName, entity.reviewerDeleted ?? false, entity.reviewerServiceAccount ?? false, t);
  return t("entityReview.list.tooltip", { date, name });
}
