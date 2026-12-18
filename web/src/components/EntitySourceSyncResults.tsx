import { Badge, Stack, Table, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import DataTable from "./DataTable";
import { entityName, isFailedResult, summarizeOutcomes, type ApplyOutcome } from "../utils/entitySourceSync";
import { RESULT_LABEL } from "../utils/entitySourceSyncLabels";

/** Teal = stored, gray = nothing changed, red = nothing stored (the app-wide colour vocabulary). */
function colorOf(outcome: ApplyOutcome): string {
  const status = outcome.result?.status;
  if (status === undefined) return "gray";
  if (isFailedResult(status)) return "red";
  return status === "UNCHANGED" || status === "KEPT" ? "gray" : "teal";
}

function Detail({ outcome }: { outcome: ApplyOutcome }) {
  const { t } = useTranslation();
  const result = outcome.result;
  if (result === null) return null;
  if (result.status === "STALE") return <Text size="sm">{t("entitySources.sync.result.stale")}</Text>;
  if (result.status === "REFERENCED") {
    const list = (result.referrers ?? []).join(", ");
    return <Text size="sm">{list ? t("entitySources.sync.result.referencedBy", { list }) : t("entitySources.sync.result.referencedNoList")}</Text>;
  }
  const findings = result.findings ?? [];
  return (
    <Stack gap={2}>
      {result.message && <Text size="sm" c="dimmed">{result.message}</Text>}
      {findings.map((finding, index) => (
        <Text size="sm" c="dimmed" key={`${finding.field}-${finding.code}-${index}`}>
          {finding.field}: {finding.message}
        </Text>
      ))}
    </Stack>
  );
}

/**
 * What an apply did, one row per request row: the entity, the outcome in words (the colour only repeats it) and the reason a row
 * was refused — a changed entity, or the entities that still refer to one that was not deleted. The summary line gives every count,
 * and the number of rows that were never sent when a request failed.
 */
export default function EntitySourceSyncResults({ outcomes }: { outcomes: readonly ApplyOutcome[] }) {
  const { t } = useTranslation();
  const summary = summarizeOutcomes(outcomes);
  return (
    <Stack gap="xs">
      <Text size="sm" fw={500}>
        {t("entitySources.sync.result.summary", { ...summary })}
      </Text>
      {summary.notSent > 0 && (
        <Text size="sm" c="orange">
          {t("entitySources.sync.result.notSent", { count: summary.notSent })}
        </Text>
      )}
      <Table.ScrollContainer minWidth={560}>
        <DataTable label={t("entitySources.sync.result.tableLabel")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("entitySources.sync.result.column.entity")}</Table.Th>
              <Table.Th>{t("entitySources.sync.result.column.result")}</Table.Th>
              <Table.Th>{t("entitySources.sync.result.column.detail")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {outcomes.map((outcome) => {
              const named = { ...outcome.write.row, ...outcome.result };
              return (
                <Table.Tr key={outcome.write.key}>
                  <Table.Td>
                    <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere" }}>
                      {entityName(named)}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Badge variant="light" size="sm" color={colorOf(outcome)}>
                      {outcome.result === null ? t("entitySources.sync.result.notSentStatus") : t(RESULT_LABEL[outcome.result.status])}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <Detail outcome={outcome} />
                  </Table.Td>
                </Table.Tr>
              );
            })}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
    </Stack>
  );
}
