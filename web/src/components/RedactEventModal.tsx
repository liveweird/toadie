import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Checkbox, Group, List, Modal, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { countRelatedEvents } from "../api/entities";
import type { RedactEvent } from "../hooks/useRedactEvent";
import { formatDateTime } from "../utils/relativeTime";
import { saveErrorMessage } from "../utils/saveError";
import LoadingBlock from "./LoadingBlock";

/** The dialog's content, mounted only while it is open: every opening counts anew and starts with the box unticked. */
function RedactBody({ redaction, entityId, linked }: { redaction: RedactEvent; entityId: number; linked: boolean }) {
  const { t, i18n } = useTranslation();
  const [includeRelated, setIncludeRelated] = useState(false);
  const { target, cancel, confirm, mutation } = redaction;
  const check = useQuery({
    queryKey: ["entities", "events", entityId, "related", target?.id],
    queryFn: () => countRelatedEvents(entityId, target!.id),
    enabled: target !== null,
    gcTime: 0,
  });
  if (target === null) return null;
  const related = check.data;

  return (
    <Stack gap="md">
      {related === undefined && !check.isError ? (
        <LoadingBlock />
      ) : (
        <>
          <Text style={{ overflowWrap: "anywhere" }}>{t("entities.redact.lead", { fields: target.fields })}</Text>
          <Text size="sm" c="dimmed">
            {t("entities.redact.entry", { who: target.who, date: formatDateTime(target.when, i18n.language) })}
          </Text>
          {related === undefined ? (
            <Alert color="orange" variant="light">
              {t("entities.redact.countFailed")}
            </Alert>
          ) : related > 0 ? (
            <Checkbox
              checked={includeRelated}
              onChange={(event) => setIncludeRelated(event.currentTarget.checked)}
              disabled={mutation.isPending}
              label={t("entities.redact.related", { count: related })}
              description={t("entities.redact.relatedHint")}
            />
          ) : (
            <Text size="sm">{t("entities.redact.noRelated")}</Text>
          )}
          <Stack gap="xs">
            <Text size="sm">{t("entities.redact.elsewhere")}</Text>
            <List size="sm" spacing={4}>
              <List.Item>{t("entities.redact.entity")}</List.Item>
              <List.Item>{t("entities.redact.versions")}</List.Item>
              <List.Item>{t("entities.redact.others")}</List.Item>
              {linked && <List.Item>{t("entities.redact.source")}</List.Item>}
              <List.Item>{t("entities.redact.backups")}</List.Item>
              <List.Item>{t("entities.redact.origin")}</List.Item>
            </List>
          </Stack>
        </>
      )}
      {mutation.isError && (
        <Alert color="red" variant="light" title={t("entities.redact.errorTitle")}>
          {saveErrorMessage(mutation.error, t, {
            forbidden: "entities.redact.forbidden",
            notFound: "entities.redact.notFound",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })}
        </Alert>
      )}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={cancel} disabled={mutation.isPending}>
          {t("common.action.cancel")}
        </Button>
        {/* Never before the count is on screen, so the person decides knowing it; a count that failed is said and blocks nothing. */}
        <Button
          color="red"
          disabled={check.isFetching}
          loading={mutation.isPending}
          onClick={() => confirm(includeRelated)}
        >
          {t("entities.redact.confirm")}
        </Button>
      </Group>
    </Stack>
  );
}

/** The confirm dialog of "Remove recorded values…" on an entity's History (2.79.0, ADMIN), driven by `useRedactEvent`. */
export default function RedactEventModal({
  redaction,
  entityId,
  linked,
}: {
  redaction: RedactEvent;
  entityId: number;
  /** The entity has a source link, so a synced copy may hold the value too. */
  linked: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={redaction.opened}
      onClose={redaction.cancel}
      title={t("entities.redact.title")}
      returnFocus={!redaction.done}
      centered
    >
      <RedactBody redaction={redaction} entityId={entityId} linked={linked} />
    </Modal>
  );
}
