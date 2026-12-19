import { Select } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { asReviewFilter, REVIEW_FILTERS, type ReviewFilter } from "../utils/reviewStatus";

/**
 * The Review status filter (2.72.0): a clearable Select over the four choices a person thinks
 * in — Overdue, Due, Due or overdue, Current. Which entities each one keeps is the server's
 * decision (the list sends the matching statuses as the repeatable `reviewStatus` parameter).
 */
export default function ReviewStatusSelect({
  value,
  onChange,
}: {
  value: ReviewFilter | null;
  onChange: (value: ReviewFilter | null) => void;
}) {
  const { t } = useTranslation();
  const labels: Record<ReviewFilter, string> = {
    overdue: t("entityReview.filter.overdue"),
    due: t("entityReview.filter.due"),
    "due-or-overdue": t("entityReview.filter.dueOrOverdue"),
    current: t("entityReview.filter.current"),
  };
  return (
    <Select
      label={t("entityReview.filter.label")}
      placeholder={t("entityReview.filter.any")}
      data={REVIEW_FILTERS.map((filter) => ({ value: filter, label: labels[filter] }))}
      value={value}
      onChange={(next) => onChange(asReviewFilter(next))}
      clearable
      clearButtonProps={{ "aria-label": t("entityReview.filter.clear") }}
      w={200}
    />
  );
}
