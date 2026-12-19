import { useEffect, useEffectEvent, useState } from "react";
import { Alert, Button, Group, NumberInput, Paper, Stack, Text } from "@mantine/core";
import { useForm } from "@mantine/form";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { getEntityReviewPolicy, replaceEntityReviewPolicy, type EntityReviewPolicy } from "../api/entityReview";
import { isAdmin } from "../api/session";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import { FORM_MAX_WIDTH } from "../utils/layout";
import {
  MAX_REVIEW_DAYS,
  reviewPolicySaveErrorMessage,
  reviewPolicyValidation,
  toReviewPolicyFormValues,
  toReviewPolicyRequest,
  type ReviewPolicyFormValues,
} from "../utils/reviewPolicyForm";
import { loadErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import classes from "../theme.module.css";

const POLICY_KEY = ["entityReviewPolicy"] as const;

/**
 * The review policy (`/review-policy`, 2.72.0) — the two global thresholds of the entity review
 * process: after how many days since its last review an entity is DUE, and after how many it is
 * OVERDUE (always longer). Everyone reads them; the ADMIN-only editor replaces both as one
 * (`PUT /api/v1/entity-review-policy`). Nothing else changes when they do: the status of every
 * entity is computed by the server per request, so the new periods apply at once.
 */
export default function ReviewPolicy() {
  const { t } = useTranslation();
  const { data, isLoading, isError, error } = useQuery({ queryKey: POLICY_KEY, queryFn: getEntityReviewPolicy });

  return (
    <Stack gap="md">
      <PageHeader title={t("entityReview.policy.title")} description={t("entityReview.policy.intro")} />
      <Paper withBorder p="lg" radius="md" maw={FORM_MAX_WIDTH}>
        {isError ? (
          <Alert color="red" variant="light" title={t("entityReview.policy.loadFailed")}>
            {loadErrorMessage(error, t)}
          </Alert>
        ) : isLoading || !data ? (
          <LoadingBlock />
        ) : isAdmin() ? (
          <PolicyEditor policy={data} />
        ) : (
          <PolicyReadOnly policy={data} />
        )}
      </Paper>
    </Stack>
  );
}

/** The non-admin view: the two periods as a sentence each, and who may change them. */
function PolicyReadOnly({ policy }: { policy: EntityReviewPolicy }) {
  const { t } = useTranslation();
  return (
    <Stack gap="sm">
      <Text>
        {t("entityReview.policy.should")} <strong>{t("entityReview.policy.days", { count: policy.shouldReviewAfterDays })}</strong>
      </Text>
      <Text>
        {t("entityReview.policy.must")} <strong>{t("entityReview.policy.days", { count: policy.mustReviewAfterDays })}</strong>
      </Text>
      <Text size="sm" c="dimmed">
        {t("entityReview.policy.readOnly")}
      </Text>
    </Stack>
  );
}

function PolicyEditor({ policy }: { policy: EntityReviewPolicy }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const form = useForm<ReviewPolicyFormValues>({
    initialValues: toReviewPolicyFormValues(policy),
    validate: reviewPolicyValidation(t),
  });

  // Another administrator's change that a refetch brings in moves an untouched form (a save sends BOTH periods, so a
  // stale one would silently put the old value back); typed input always stays.
  const { shouldReviewAfterDays, mustReviewAfterDays } = policy;
  const reseed = useEffectEvent((values: ReviewPolicyFormValues) => {
    if (form.isDirty()) return;
    form.setInitialValues(values);
    form.setValues(values);
  });
  useEffect(() => {
    reseed({ should: shouldReviewAfterDays, must: mustReviewAfterDays });
  }, [shouldReviewAfterDays, mustReviewAfterDays]);

  async function save(values: ReviewPolicyFormValues) {
    setError(null);
    setSubmitting(true);
    try {
      await replaceEntityReviewPolicy(toReviewPolicyRequest(values));
    } catch (err) {
      setError(reviewPolicySaveErrorMessage(err, t));
      setSubmitting(false);
      return;
    }
    // The PUT committed: the submitted pair is the new baseline; the cached policy is refreshed in the background.
    form.setInitialValues(values);
    form.resetDirty();
    showSuccessToast(t("entityReview.toast.policySaved"));
    void queryClient.invalidateQueries({ queryKey: POLICY_KEY });
    // The thresholds moved every entity's status at once: the overlay and any list are stale now.
    void queryClient.invalidateQueries({ queryKey: ["entities"] });
    setSubmitting(false);
  }

  return (
    <form onSubmit={form.onSubmit(save)} noValidate>
      <Stack>
        <NumberInput
          label={t("entityReview.policy.should")}
          description={t("entityReview.policy.shouldDescription")}
          rightSection={<Text size="sm" c="dimmed" pr="sm">{t("entityReview.policy.unit")}</Text>}
          rightSectionWidth={56}
          allowDecimal={false}
          allowNegative={false}
          min={1}
          max={MAX_REVIEW_DAYS}
          {...form.getInputProps("should")}
        />
        <NumberInput
          label={t("entityReview.policy.must")}
          description={t("entityReview.policy.mustDescription")}
          rightSection={<Text size="sm" c="dimmed" pr="sm">{t("entityReview.policy.unit")}</Text>}
          rightSectionWidth={56}
          allowDecimal={false}
          allowNegative={false}
          min={1}
          max={MAX_REVIEW_DAYS}
          {...form.getInputProps("must")}
        />
        {error && (
          <Alert color="red" variant="light">
            {error}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm" className={classes.stickyActions}>
          <Button type="button" variant="default" onClick={() => form.reset()} disabled={submitting || !form.isDirty()}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={submitting} disabled={!form.isDirty()}>
            {t("entityReview.policy.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
