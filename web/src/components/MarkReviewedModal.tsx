import { Alert, Button, Group, Modal, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { MarkReviewed } from "../hooks/useMarkReviewed";
import { isEntityChanged, saveErrorMessage } from "../utils/saveError";

/**
 * The confirm modal behind every "Mark as reviewed" action (2.72.0), driven by `useMarkReviewed`.
 * Confirming records that the person looked at the entity and it is still right. When the entity
 * changed since they opened it the server refuses (`409`): the modal then says so and offers
 * Reload instead of the confirm button — there is no way to mark a copy the person did not see.
 */
export default function MarkReviewedModal({ review }: { review: MarkReviewed }) {
  const { t } = useTranslation();
  const { target, opened, cancel, confirm, reload, mutation } = review;
  const changed = mutation.isError && isEntityChanged(mutation.error);
  const gone = mutation.isError && mutation.error instanceof ApiError && mutation.error.status === 404;
  const failed = mutation.isError && !changed && !gone;
  return (
    <Modal opened={opened} onClose={cancel} title={t("entityReview.mark.title")} centered>
      <Stack gap="md">
        {target && !changed && !gone && (
          <Text component="div">{t("entityReview.mark.body", { identifier: target.identifier })}</Text>
        )}
        {changed && (
          <Alert color="orange" variant="light" title={t("entityReview.mark.changedTitle")}>
            {t("entityReview.mark.changed")}
          </Alert>
        )}
        {gone && (
          <Alert color="red" variant="light" title={t("entityReview.mark.failedTitle")}>
            {t("entityReview.mark.gone")}
          </Alert>
        )}
        {failed && (
          <Alert color="red" variant="light" title={t("entityReview.mark.failedTitle")}>
            {saveErrorMessage(mutation.error, t, {
              failedStatus: "common.error.actionFailedStatus",
              failed: "common.error.actionFailed",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={cancel} disabled={mutation.isPending}>
            {changed || gone ? t("common.action.close") : t("common.action.cancel")}
          </Button>
          {changed ? (
            <Button onClick={reload}>{t("entityReview.mark.reload")}</Button>
          ) : (
            !gone && (
              <Button onClick={confirm} loading={mutation.isPending}>
                {t("entityReview.mark.confirm")}
              </Button>
            )
          )}
        </Group>
      </Stack>
    </Modal>
  );
}
