import { Badge, Group, Stack, Table, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { EntityBulkResult, EntityBulkStatus } from "../api/entities";
import { bulkCounts, formatBulkValue } from "../utils/entityBulk";
import type { BulkPendingRow } from "../utils/entityBulkRun";
import DataTable from "./DataTable";

// The app-wide colour vocabulary: teal = stored (or would be), gray = nothing to do, red = nothing stored.
const STATUS_COLOR: Record<EntityBulkStatus, string> = {
  UPDATED: "teal",
  UNCHANGED: "gray",
  INVALID: "red",
  STALE: "red",
  ERROR: "red",
};

// Literal keys (unusedKeys.test.ts): the dry-run reads as predictions, the real run as outcomes.
const STATUS_LABEL: Record<"check" | "apply", Record<EntityBulkStatus, ParseKeys>> = {
  check: {
    UPDATED: "entityBulk.checkStatus.UPDATED",
    UNCHANGED: "entityBulk.checkStatus.UNCHANGED",
    INVALID: "entityBulk.checkStatus.INVALID",
    STALE: "entityBulk.checkStatus.STALE",
    ERROR: "entityBulk.checkStatus.ERROR",
  },
  apply: {
    UPDATED: "entityBulk.status.UPDATED",
    UNCHANGED: "entityBulk.status.UNCHANGED",
    INVALID: "entityBulk.status.INVALID",
    STALE: "entityBulk.status.STALE",
    ERROR: "entityBulk.status.ERROR",
  },
};

// A run's entities that finished without a verdict: orange = may have been written, gray = nothing was sent.
const PENDING_COLOR: Record<BulkPendingRow["kind"], string> = { unknown: "orange", notSent: "gray" };
const PENDING_LABEL: Record<BulkPendingRow["kind"], ParseKeys> = {
  unknown: "entityBulk.status.UNKNOWN",
  notSent: "entityBulk.status.NOT_SENT",
};
const PENDING_DETAIL: Record<BulkPendingRow["kind"], ParseKeys> = {
  unknown: "entityBulk.pending.unknown",
  notSent: "entityBulk.pending.notSent",
};

/** A selection can now be thousands of rows: the table mounts at most this many (the summary still counts every one). */
const MAX_DISPLAYED_ROWS = 500;

type DisplayRow = { kind: "result"; row: EntityBulkResult } | { kind: "pending"; row: BulkPendingRow };

/** Over the cap the rows with no verdict come first (unknown, then not sent), then the failed ones, then the done ones. */
function attentionRank(entry: DisplayRow): number {
  if (entry.kind === "pending") return entry.row.kind === "unknown" ? 0 : 1;
  return entry.row.status === "INVALID" || entry.row.status === "STALE" || entry.row.status === "ERROR" ? 2 : 3;
}

/** The rows to mount: in request order while they fit, else by `attentionRank` (stable: request order within a rank). */
function displayRows(rows: readonly EntityBulkResult[], pending: readonly BulkPendingRow[]): DisplayRow[] {
  const all: DisplayRow[] = [
    ...rows.map((row): DisplayRow => ({ kind: "result", row })),
    ...pending.map((row): DisplayRow => ({ kind: "pending", row })),
  ];
  if (all.length <= MAX_DISPLAYED_ROWS) return all;
  return all.toSorted((a, b) => attentionRank(a) - attentionRank(b)).slice(0, MAX_DISPLAYED_ROWS);
}

/** A result row's entity as plain text (identifier, then title; `#id` when it is gone) — shared with the bulk review's table. */
export function BulkResultEntity({ row }: { row: { id: number; identifier?: string; title?: string } }) {
  return (
    <Group gap={6} wrap="wrap">
      <Text size="sm" ff="monospace">
        {row.identifier ?? `#${row.id}`}
      </Text>
      {row.title && (
        <Text size="xs" c="dimmed">
          {row.title}
        </Text>
      )}
    </Group>
  );
}

function ValueText({ value }: { value: unknown }) {
  const text = formatBulkValue(value);
  return text === null || text === "" ? (
    <Text span size="xs" c="dimmed">
      —
    </Text>
  ) : (
    <Text span size="xs" title={text}>
      {text}
    </Text>
  );
}

function ChangeCell({ row }: { row: EntityBulkResult }) {
  const { t } = useTranslation();
  if (row.valuesOmitted) {
    return (
      <Text size="xs" c="dimmed">
        {t("entityBulk.valuesOmitted")}
      </Text>
    );
  }
  // A row that never got as far as a diff (stale, gone) carries neither side.
  if (row.before === undefined && row.after === undefined && row.status !== "UPDATED") return null;
  return (
    <Text size="xs" lineClamp={3}>
      <ValueText value={row.before} />
      {" → "}
      <ValueText value={row.after} />
    </Text>
  );
}

/**
 * The bulk-change modal's two result tables (2.38.0) — the `OntologyImportResults` shape for
 * one operation on one field: a summary line, then one row per target in request order with
 * the status Badge, the field's before → after, and the server's message. `mode` picks the
 * wording: `check` (the dry-run preview, "Will update …") or `apply` (the outcome, "Updated").
 * Row identity is plain text on purpose — the modal must not navigate away mid-flow; the tree
 * behind it carries the editor links.
 */
export default function EntityBulkResults({
  rows,
  mode,
  pending = [],
}: {
  rows: readonly EntityBulkResult[];
  mode: "check" | "apply";
  /** 2.85.0: the entities a stopped or failed chunked run left without a verdict. */
  pending?: readonly BulkPendingRow[];
}) {
  const { t } = useTranslation();
  const counts = bulkCounts(rows);
  const failed = counts.INVALID + counts.STALE + counts.ERROR;
  const unknown = pending.filter((row) => row.kind === "unknown").length;
  const shown = displayRows(rows, pending);
  const total = rows.length + pending.length;
  return (
    <Stack gap="xs">
      <Text size="sm" fw={500}>
        {t(mode === "check" ? "entityBulk.summary.check" : "entityBulk.summary.apply", {
          updated: counts.UPDATED,
          unchanged: counts.UNCHANGED,
          failed,
        })}
      </Text>
      {pending.length > 0 && (
        <Text size="sm" fw={500}>
          {t("entityBulk.summary.pending", { unknown, notSent: pending.length - unknown })}
        </Text>
      )}
      {shown.length < total && (
        <Text size="xs" c="dimmed">
          {t("entityBulk.results.limited", { shown: shown.length, total })}
        </Text>
      )}
      <Table.ScrollContainer minWidth={640}>
        <DataTable label={t("entityBulk.resultsTableLabel")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("entityBulk.column.entity")}</Table.Th>
              <Table.Th>{t("entityBulk.column.result")}</Table.Th>
              <Table.Th>{t("entityBulk.column.change")}</Table.Th>
              <Table.Th>{t("entityBulk.column.detail")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {shown.map((entry) =>
              entry.kind === "pending" ? (
                <Table.Tr key={entry.row.id}>
                  <Table.Td>
                    <BulkResultEntity row={entry.row} />
                  </Table.Td>
                  <Table.Td>
                    <Badge variant="light" size="sm" color={PENDING_COLOR[entry.row.kind]}>
                      {t(PENDING_LABEL[entry.row.kind])}
                    </Badge>
                  </Table.Td>
                  <Table.Td />
                  <Table.Td>
                    <Text size="sm" c="dimmed">
                      {t(PENDING_DETAIL[entry.row.kind])}
                    </Text>
                  </Table.Td>
                </Table.Tr>
              ) : (
                <Table.Tr key={entry.row.id}>
                  <Table.Td>
                    <BulkResultEntity row={entry.row} />
                  </Table.Td>
                  <Table.Td>
                    <Badge variant="light" size="sm" color={STATUS_COLOR[entry.row.status]}>
                      {t(STATUS_LABEL[mode][entry.row.status])}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <ChangeCell row={entry.row} />
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c="dimmed">
                      {entry.row.message ?? ""}
                    </Text>
                  </Table.Td>
                </Table.Tr>
              ),
            )}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
    </Stack>
  );
}
