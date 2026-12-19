import { Tooltip } from "@mantine/core";
import { IconClock, IconClockExclamation } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { EntityReviewStatus } from "../api/entityReview";
import { formatDateTime } from "../utils/relativeTime";
import classes from "../theme.module.css";

/**
 * The small review marker beside an entity's name (2.72.0): nothing while the review is current
 * (or the status is unknown — the overlay has not loaded or failed), a clock when a review is
 * DUE, a clock with an exclamation mark when it is OVERDUE — a different shape, not only a
 * different colour. The status is the server's (`useEntityReviewStatus` or the list's own
 * filter); this component never compares a date. It is a named image with a tooltip carrying the
 * same words, plus — where the row knows it — when the entity was last reviewed. It is neither a
 * tier dot (a circled numeral) nor the findings badge (an orange count).
 */
export default function ReviewStatusIcon({
  status,
  lastReviewedAt,
}: {
  status: EntityReviewStatus | undefined;
  /** Epoch millis of the last review where the surface holds it; 0 or absent = not stated. */
  lastReviewedAt?: number;
}) {
  const { t, i18n } = useTranslation();
  if (status === undefined || status === "CURRENT") return null;
  const overdue = status === "OVERDUE";
  const state = overdue ? t("entityReview.overdue") : t("entityReview.due");
  const label = lastReviewedAt
    ? t("entityReview.statusWithDate", { state, date: formatDateTime(lastReviewedAt, i18n.language) })
    : state;
  const Icon = overdue ? IconClockExclamation : IconClock;
  return (
    <Tooltip label={label} multiline maw={320}>
      <span
        role="img"
        aria-label={label}
        data-review-status={status}
        className={`${classes.reviewIcon} ${overdue ? classes.reviewOverdue : classes.reviewDue}`}
      >
        <Icon size={16} stroke={1.75} aria-hidden="true" />
      </span>
    </Tooltip>
  );
}
