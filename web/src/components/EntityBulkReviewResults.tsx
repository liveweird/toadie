import { Badge, Stack, Table, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { EntityBulkReviewResult, EntityBulkReviewStatus } from "../api/entityReview";
import { bulkReviewCounts } from "../utils/entityBulk";
import DataTable from "./DataTable";
import { BulkResultEntity } from "./EntityBulkResults";

// The app-wide colour vocabulary, the bulk change's: teal = stored, red = nothing stored.
const STATUS_COLOR: Record<EntityBulkReviewStatus, string> = { REVIEWED: "teal", STALE: "red", ERROR: "red" };

// Literal keys (unusedKeys.test.ts).
const STATUS_LABEL: Record<EntityBulkReviewStatus, ParseKeys> = {
  REVIEWED: "entityReview.bulk.status.REVIEWED",
  STALE: "entityReview.bulk.status.STALE",
  ERROR: "entityReview.bulk.status.ERROR",
};

/**
 * The bulk review modal's result table (2.73.0) — the bulk change's `EntityBulkResults` shape
 * for an operation with no before/after: a summary line, then one row per entity in request
 * order with the status Badge and the server's message. Row identity is plain text (the modal
 * must not navigate away mid-flow; the tree behind it carries the editor links).
 */
export default function EntityBulkReviewResults({ rows }: { rows: readonly EntityBulkReviewResult[] }) {
  const { t } = useTranslation();
  const counts = bulkReviewCounts(rows);
  return (
    <Stack gap="xs">
      <Text size="sm" fw={500}>
        {t("entityReview.bulk.summary", { reviewed: counts.REVIEWED, failed: counts.STALE + counts.ERROR })}
      </Text>
      <Table.ScrollContainer minWidth={520}>
        <DataTable label={t("entityReview.bulk.resultsTableLabel")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("entityBulk.column.entity")}</Table.Th>
              <Table.Th>{t("entityBulk.column.result")}</Table.Th>
              <Table.Th>{t("entityBulk.column.detail")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.map((row) => (
              <Table.Tr key={row.id}>
                <Table.Td>
                  <BulkResultEntity row={row} />
                </Table.Td>
                <Table.Td>
                  <Badge variant="light" size="sm" color={STATUS_COLOR[row.status]}>
                    {t(STATUS_LABEL[row.status])}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  <Text size="sm" c="dimmed">
                    {row.message ?? ""}
                  </Text>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
    </Stack>
  );
}
