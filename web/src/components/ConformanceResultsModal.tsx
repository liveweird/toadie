import { useState } from "react";
import { Alert, Anchor, Badge, Group, Modal, Pagination, Stack, Table, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listEntityConformanceResults, type ConformanceRunnerResult } from "../api/conformance";
import { httpsHost, verdictChip } from "../utils/conformance";
import { formatDateTime } from "../utils/relativeTime";
import { loadErrorMessage } from "../utils/saveError";
import ConformanceRecordOrigin from "./ConformanceRecordOrigin";
import DataTable from "./DataTable";
import LoadingBlock from "./LoadingBlock";

const PAGE_SIZE = 10;

/**
 * The runner's **result history** of one entity against one AUTOMATED rule (2.46.0): a read-only, paged table of every result row the
 * runners reported for the entity's records of the rule, newest first — every verdict (a "Check error" included), with the run id,
 * the check id and the runner's message. The entity's earlier memberships and the records of a deleted entity with the same identity
 * are listed too and labelled (`ConformanceRecordOrigin`). A row from a DISCOUNTED key is shown with the gray "Discounted result
 * ignored" badge — the status never counts it, but the history never hides it.
 *
 * Everything the runner wrote (`reporter`, `message`, `runId`, `checkId`) is plain React text in a `<bdi>` (so a direction override
 * cannot reorder the cell around it), never `<Trans>` or HTML; the evidence address is the `href` of an anchor only when it is a plain
 * `https` URL, and the anchor shows the host, never the raw URL. A DISCOUNTED row (an administrator withdrew its key's trust) offers
 * no link at all: its evidence is the host as plain text, so the page never invites a click through to an address a distrusted key
 * supplied (`security.md` "Stored evidence URLs"). Mounted only while open by its caller, so every open reads afresh.
 */
export default function ConformanceResultsModal({
  entityId,
  ruleKey,
  onClose,
}: {
  entityId: number;
  ruleKey: string;
  onClose: () => void;
}) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(1);
  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["entities", "conformance", entityId, "results", ruleKey, page],
    queryFn: () => listEntityConformanceResults(entityId, ruleKey, page, PAGE_SIZE),
    placeholderData: keepPreviousData,
    retry: false,
  });
  const totalPages = data ? Math.max(1, Math.ceil(data.total / PAGE_SIZE)) : 1;

  return (
    // `returnFocus` is the caller's: the button that opened this is a row of a list that may have refreshed meanwhile.
    <Modal opened onClose={onClose} title={t("conformance.results.title", { key: ruleKey })} size="xl" centered returnFocus={false}>
      <Stack gap="sm">
        {isLoading ? (
          <LoadingBlock />
        ) : isError ? (
          <Alert color="red" variant="light" title={t("conformance.results.loadFailed")}>
            {loadErrorMessage(error, t)}
          </Alert>
        ) : !data || data.total === 0 ? (
          <Text size="sm" c="dimmed">
            {t("conformance.results.empty")}
          </Text>
        ) : (
          <>
            <Table.ScrollContainer minWidth={760}>
              <DataTable label={t("conformance.results.title", { key: ruleKey })}>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>{t("conformance.results.column.verdict")}</Table.Th>
                    <Table.Th>{t("conformance.results.column.checked")}</Table.Th>
                    <Table.Th>{t("conformance.results.column.run")}</Table.Th>
                    <Table.Th>{t("conformance.results.column.reporter")}</Table.Th>
                    <Table.Th>{t("conformance.results.column.detail")}</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {data.items.map((row) => (
                    <ResultRow key={row.id} row={row} locale={i18n.language} />
                  ))}
                </Table.Tbody>
              </DataTable>
            </Table.ScrollContainer>
            {totalPages > 1 && (
              <Group justify="center">
                <Pagination
                  size="sm"
                  value={page}
                  onChange={setPage}
                  total={totalPages}
                  // Icon-only edge/arrow controls need names (WCAG 4.1.2 — the axe e2e spec pins it).
                  getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
                />
              </Group>
            )}
            <Text size="xs" c="dimmed">
              {t("conformance.results.retention")}
            </Text>
          </>
        )}
      </Stack>
    </Modal>
  );
}

function ResultRow({ row, locale }: { row: ConformanceRunnerResult; locale: string }) {
  const { t } = useTranslation();
  const chip = verdictChip(row.verdict, t);
  const host = row.evidenceUrl ? httpsHost(row.evidenceUrl) : null;
  return (
    <Table.Tr>
      <Table.Td>
        <Stack gap={4} align="flex-start">
          <Badge variant="light" color={chip.color} size="sm" tt="none">
            {chip.label}
          </Badge>
          {row.discounted && (
            <Badge variant="light" color="gray" size="sm" tt="none" title={t("conformance.results.discountedHint")}>
              {t("conformance.results.discounted")}
            </Badge>
          )}
        </Stack>
      </Table.Td>
      <Table.Td>
        <Stack gap={0}>
          <Text size="sm">{formatDateTime(row.checkedAt, locale)}</Text>
          <Text size="xs" c="dimmed">
            {t("conformance.results.received", { when: formatDateTime(row.receivedAt, locale) })}
          </Text>
        </Stack>
      </Table.Td>
      <Table.Td>
        <Stack gap={0}>
          {row.runId !== null && (
            <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere" }}>
              <bdi>{row.runId}</bdi>
            </Text>
          )}
          {row.checkId !== null && (
            <Text size="xs" c="dimmed" ff="monospace" style={{ overflowWrap: "anywhere" }}>
              <bdi>{row.checkId}</bdi>
            </Text>
          )}
        </Stack>
      </Table.Td>
      <Table.Td>
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          <bdi>{row.reporter}</bdi>
        </Text>
      </Table.Td>
      <Table.Td>
        <Stack gap={2} align="flex-start">
          {row.message !== null && row.message !== "" && (
            <Text size="sm" style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>
              <bdi>{row.message}</bdi>
            </Text>
          )}
          {host !== null && row.evidenceUrl && row.discounted && (
            <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
              <bdi>{t("conformance.review.evidence", { host })}</bdi>
            </Text>
          )}
          {host !== null && row.evidenceUrl && !row.discounted && (
            <Anchor
              href={row.evidenceUrl}
              target="_blank"
              rel="noreferrer"
              size="xs"
              aria-label={t("conformance.review.evidenceAria", { host })}
              style={{ display: "inline-flex", alignItems: "center", gap: 4, overflowWrap: "anywhere" }}
            >
              {t("conformance.review.evidence", { host })}
              <IconExternalLink size={12} aria-hidden="true" />
            </Anchor>
          )}
          <ConformanceRecordOrigin recordClosedAt={row.recordClosedAt} entityDeleted={row.entityDeleted} />
        </Stack>
      </Table.Td>
    </Table.Tr>
  );
}
