import { useState } from "react";
import { Alert, Button, Group, Modal, Stack, Text } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { bulkReviewEntities, type EntityBulkReviewResult } from "../api/entityReview";
import { bulkReviewCounts, isOutcomeUnknown } from "../utils/entityBulk";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import type { BulkTarget } from "./EntityBulkChangeModal";
import EntityBulkReviewResults from "./EntityBulkReviewResults";

/**
 * Bulk "Mark as reviewed" (2.73.0): ONE confirm that names the count, then a result per entity.
 * No preview step — a mark changes nothing in the entity, so there is nothing to preview. The ids
 * go without stamps (the bulk page's tree comes from the Entity graph, whose nodes carry none),
 * so a mark is unguarded: the confirm says what it records. The server marks each entity in its own
 * transaction, so a row that is gone or fails never stops the others; those rows stay selected
 * (`onApplied` receives the rows, the page drops the reviewed ones). A timeout or 5xx leaves the
 * outcome unknown — shown as such, never retried from here.
 */
export default function EntityBulkReviewModal({
  targets,
  onClose,
  onApplied,
}: {
  targets: readonly BulkTarget[];
  onClose: () => void;
  /** Fired once with the real run's rows. */
  onApplied: (results: readonly EntityBulkReviewResult[]) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [outcome, setOutcome] = useState<readonly EntityBulkReviewResult[] | null>(null);
  // The refresh lives in the mutation's OWN options: it must run on success AND on a failure whose
  // outcome is unknown, even if the dialog is gone by then.
  const mark = useMutation({
    mutationFn: bulkReviewEntities,
    onSettled: () => {
      void queryClient.invalidateQueries({ queryKey: ["entities"] });
    },
  });
  const unknown = mark.isError && isOutcomeUnknown(mark.error);

  function close() {
    if (!mark.isPending) onClose();
  }

  function confirm() {
    mark.mutate(
      { entities: targets.map((target) => ({ id: target.id })) },
      {
        onSuccess: (response) => {
          setOutcome(response.results);
          const reviewed = bulkReviewCounts(response.results).REVIEWED;
          if (reviewed > 0) showSuccessToast(t("entityReview.bulk.marked", { count: reviewed }));
          onApplied(response.results);
        },
      },
    );
  }

  const counts = outcome ? bulkReviewCounts(outcome) : null;

  return (
    <Modal opened onClose={close} title={t("entityReview.bulk.title")} size="xl" centered>
      {outcome === null ? (
        <Stack gap="md">
          <Text component="div">{t("entityReview.bulk.body", { count: targets.length })}</Text>
          {mark.isError && (
            <Alert color="red" variant="light" title={t("entityReview.mark.failedTitle")}>
              {unknown
                ? t("entityReview.bulk.error.unknown")
                : saveErrorMessage(mark.error, t, {
                    invalid: "entityReview.bulk.error.invalid",
                    failedStatus: "common.error.actionFailedStatus",
                    failed: "common.error.actionFailed",
                  })}
            </Alert>
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={close} disabled={mark.isPending}>
              {unknown ? t("common.action.close") : t("common.action.cancel")}
            </Button>
            {!unknown && (
              <Button onClick={confirm} loading={mark.isPending}>
                {t("entityReview.bulk.confirm", { count: targets.length })}
              </Button>
            )}
          </Group>
        </Stack>
      ) : (
        <Stack gap="md">
          <EntityBulkReviewResults rows={outcome} />
          {counts && counts.STALE + counts.ERROR > 0 && (
            <Alert color="orange" variant="light">
              {t("entityReview.bulk.failedHint")}
            </Alert>
          )}
          <Group justify="flex-end">
            <Button onClick={onClose}>{t("common.action.close")}</Button>
          </Group>
        </Stack>
      )}
    </Modal>
  );
}
