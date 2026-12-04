import { Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { formatDateTime } from "../utils/relativeTime";

/**
 * Where a history row comes from when it is not the entity's open record (2.46.0): a dimmed line for a row of a CLOSED record ("From
 * an earlier membership, closed {when}" — the entity left the rule's scope) and one for a row of a DELETED entity that held the same
 * identity. Renders nothing for the open record's own rows. Shared by the attestation and the runner result histories.
 */
export default function ConformanceRecordOrigin({
  recordClosedAt,
  entityDeleted,
}: {
  recordClosedAt: number | null;
  entityDeleted: boolean;
}) {
  const { t, i18n } = useTranslation();
  if (recordClosedAt === null && !entityDeleted) return null;
  return (
    <Stack gap={0}>
      {entityDeleted && (
        <Text size="xs" c="dimmed">
          {t("conformance.history.entityDeleted")}
        </Text>
      )}
      {recordClosedAt !== null && (
        <Text size="xs" c="dimmed">
          {t("conformance.history.closed", { when: formatDateTime(recordClosedAt, i18n.language) })}
        </Text>
      )}
    </Stack>
  );
}
