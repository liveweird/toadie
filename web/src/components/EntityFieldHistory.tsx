import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { ParseKeys, TFunction } from "i18next";
import { Link as RouterLink, useLocation, useNavigationType } from "react-router-dom";
import { Alert, Anchor, Badge, Button, Group, Pagination, Select, Stack, Table, Text, Title, VisuallyHidden } from "@mantine/core";
import type { Blueprint } from "../api/blueprints";
import type { EntityVersionSummary } from "../api/entityVersions";
import { ApiError } from "../api/http";
import { useEntityFieldHistory } from "../hooks/useEntityVersions";
import { actorName, fieldLabel } from "../utils/entityFieldLabels";
import { fieldChoices, fieldChangeCounts, fieldValueView, wantsFieldHistoryFocus, type FieldChoiceGroup } from "../utils/entityFieldHistory";
import { entityVersionsPath } from "../utils/entityLinks";
import { timelineRows, type TimelineRow } from "../utils/entityVersions";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage } from "../utils/saveError";
import DataTable from "./DataTable";
import { ListValue, ScalarValue, TextBlock } from "./EntityVersionFieldDiff";
import LoadingBlock from "./LoadingBlock";

/** Rows per page of the field history (the whole list is fetched once; paging is client-side). */
const PAGE_SIZE = 10;

const GROUP_KEYS: Record<FieldChoiceGroup, ParseKeys> = {
  basics: "entityVersions.field.group.basics",
  properties: "entities.section.properties",
  relations: "entities.section.relations",
  team: "entities.field.team",
};

/** One version's stored value, as TEXT: nothing stored ever becomes a link or Markdown here. */
function FieldValue({
  row,
  label,
  compareTo,
}: {
  row: EntityVersionSummary;
  label: string;
  /** The address of the comparison that shows this version in full. */
  compareTo: string;
}) {
  const { t } = useTranslation();
  const view = fieldValueView(row);
  switch (view.kind) {
    case "absent":
      return (
        <Text size="sm" c="dimmed">
          <span aria-hidden="true">—</span>
          <VisuallyHidden>{t("entityVersions.field.notSet")}</VisuallyHidden>
        </Text>
      );
    case "null":
      return (
        <Text size="sm" c="dimmed">
          {t("entityVersions.fieldHistory.nullValue")}
        </Text>
      );
    case "unreadable":
      return (
        <Text size="sm" c="dimmed">
          {t("entityVersions.fieldHistory.cannotShow")}
        </Text>
      );
    case "omitted":
      return (
        <Stack gap={2}>
          <Text size="sm" c="dimmed">
            {t("entityVersions.fieldHistory.omitted")}
          </Text>
          <Anchor
            component={RouterLink}
            to={compareTo}
            size="sm"
            aria-label={t("entityVersions.fieldHistory.openComparisonAria", { version: row.version })}
          >
            {t("entityVersions.fieldHistory.openComparison")}
          </Anchor>
        </Stack>
      );
    case "scalar":
      return <ScalarValue value={view.value} />;
    case "list":
      return <ListValue entries={view.entries.map((value) => ({ value, marked: false }))} side="same" />;
    case "text":
    case "json":
      return <TextBlock text={view.text} label={t("entityVersions.field.valueLabel", { field: label, version: row.version })} />;
  }
}

function summaryText(rows: readonly EntityVersionSummary[], label: string, t: TFunction): string {
  const { changed, total, unknown } = fieldChangeCounts(rows);
  const summary = t("entityVersions.fieldHistory.summary", { field: label, changed, count: total });
  return unknown === 0 ? summary : `${summary}. ${t("entityVersions.fieldHistory.unknown", { count: unknown })}`;
}

type RowsProps = {
  blueprint: string;
  identifier: string;
  field: string;
  label: string;
  rows: TimelineRow[];
};

function HistoryRows({ blueprint, identifier, field, label, rows }: RowsProps) {
  const { t, i18n } = useTranslation();
  return (
    <Table.Tbody>
      {rows.map((row) => {
        if (row.kind !== "version") {
          const text =
            row.kind === "start"
              ? t("entityVersions.timeline.start", { oldest: row.oldest })
              : row.from === row.to
                ? t("entityVersions.timeline.gapOne", { from: row.from })
                : t("entityVersions.timeline.gapRange", { from: row.from, to: row.to });
          return (
            <Table.Tr key={row.kind === "start" ? "start" : `gap${row.from}`}>
              <Table.Td colSpan={5}>
                <Text size="sm" c="dimmed" fs="italic">
                  {text}
                </Text>
              </Table.Td>
            </Table.Tr>
          );
        }
        const { summary } = row;
        const version = summary.version;
        // The comparison with the stored version before it, the field history staying open below.
        const compareTo = entityVersionsPath(blueprint, identifier, { to: version, field });
        return (
          <Table.Tr key={`v${version}`}>
            <Table.Td style={{ verticalAlign: "top" }}>
              <Group gap="xs" wrap="wrap">
                <Anchor
                  component={RouterLink}
                  to={compareTo}
                  size="sm"
                  fw={500}
                  aria-label={
                    row.previous === null
                      ? t("entityVersions.timeline.showAria", { version })
                      : t("entityVersions.timeline.compareAria", { version, other: row.previous })
                  }
                >
                  {t("entityVersions.comparison.option", { version })}
                </Anchor>
                {row.current && (
                  <Badge variant="outline" color="gray" size="sm">
                    {t("entityVersions.timeline.current")}
                  </Badge>
                )}
              </Group>
            </Table.Td>
            <Table.Td style={{ verticalAlign: "top" }}>
              <Text size="sm" title={formatDateTime(summary.createdAt, i18n.language)}>
                {relativeTimeAgo(summary.createdAt, i18n.language)}
              </Text>
            </Table.Td>
            <Table.Td style={{ verticalAlign: "top" }}>
              <Text size="sm" style={{ overflowWrap: "anywhere" }}>
                {summary.userName === undefined ? (
                  <>
                    <span aria-hidden="true">—</span>
                    <VisuallyHidden>{t("entityVersions.timeline.noActor")}</VisuallyHidden>
                  </>
                ) : (
                  actorName(summary.userName, summary.userDeleted ?? false, summary.userServiceAccount ?? false, t)
                )}
              </Text>
            </Table.Td>
            <Table.Td style={{ verticalAlign: "top", overflowWrap: "anywhere" }}>
              <FieldValue row={summary} label={label} compareTo={compareTo} />
            </Table.Td>
            <Table.Td style={{ verticalAlign: "top" }}>
              {summary.fieldChanged === true ? (
                <Badge variant="light" color="orange">
                  {t("entityVersions.fieldHistory.changedHere")}
                </Badge>
              ) : row.previous === null ? (
                <Text size="sm" c="dimmed">
                  {t("entityVersions.fieldHistory.oldestStored")}
                </Text>
              ) : summary.fieldChanged === undefined ? (
                // Unknown: this version or the one before it cannot be read, so nothing is claimed either way.
                <Text size="sm" c="dimmed">
                  <span aria-hidden="true">—</span>
                  <VisuallyHidden>{t("entityVersions.fieldHistory.notCompared")}</VisuallyHidden>
                </Text>
              ) : (
                <Text size="sm" c="dimmed">
                  <span aria-hidden="true">—</span>
                  <VisuallyHidden>{t("entityVersions.fieldHistory.notChangedHere")}</VisuallyHidden>
                </Text>
              )}
            </Table.Td>
          </Table.Tr>
        );
      })}
    </Table.Tbody>
  );
}

/**
 * The history of ONE field (2.71.0): its value in each stored version, newest first, with who and when and a "Changed here" mark
 * (against the nearest older STORED version; the oldest stored version claims nothing). The field is the address's `field=`; a pick
 * navigates, so the address is always what is on screen, and the heading takes focus after a pick (never on first render). The
 * values are the stored ones only — never computed — and are rendered as text. A value too long for the server to send inline links
 * to that version's comparison.
 */
export default function EntityFieldHistory({
  entityId,
  blueprint,
  identifier,
  field,
  extraFields,
  unreadable,
  onPick,
}: {
  entityId: number;
  blueprint: Blueprint;
  identifier: string;
  /** The field the address names (already validated), or null. */
  field: string | null;
  /** Stored keys the blueprint no longer declares, found in the compared versions. */
  extraFields: readonly string[];
  /** The address carries a `field=` this page cannot read. */
  unreadable: boolean;
  onPick: (field: string | null) => void;
}) {
  const { t } = useTranslation();
  const query = useEntityFieldHistory(entityId, field);
  const [page, setPage] = useState(1);
  const headingRef = useRef<HTMLHeadingElement>(null);
  const location = useLocation();
  const navigationType = useNavigationType();
  const lastField = useRef(field);
  useEffect(() => {
    if (lastField.current === field) return;
    lastField.current = field;
    setPage(1);
  }, [field]);
  // A click that ASKS for this heading (a comparison row's link, a pick) carries a navigation state and a fresh `location.key`, so
  // it lands here every time — also when the address already names that field. Never the first render, never another
  // navigation, and never Back or Forward: the browser's history keeps the state of the click, but the reader only went back.
  const lastKey = useRef(location.key);
  useEffect(() => {
    if (lastKey.current === location.key) return;
    lastKey.current = location.key;
    if (field !== null && navigationType !== "POP" && wantsFieldHistoryFocus(location.state)) headingRef.current?.focus();
  }, [location.key, location.state, navigationType, field]);

  const choices = useMemo(() => fieldChoices(blueprint, extraFields, field), [blueprint, extraFields, field]);
  const data = useMemo(() => {
    const groups = new Map<FieldChoiceGroup, { value: string; label: string }[]>();
    for (const choice of choices) {
      const options = groups.get(choice.path === "team" ? "team" : choice.group) ?? [];
      options.push({ value: choice.path, label: fieldLabel(choice.path, blueprint, t) });
      groups.set(choice.path === "team" ? "team" : choice.group, options);
    }
    return (["basics", "properties", "relations", "team"] as const)
      .filter((group) => groups.has(group))
      .map((group) => ({ group: t(GROUP_KEYS[group]), items: groups.get(group) ?? [] }));
  }, [choices, t, blueprint]);

  const label = field === null ? "" : fieldLabel(field, blueprint, t);
  const rows = useMemo(() => timelineRows(query.data ?? []), [query.data]);
  const pages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
  const shown = Math.min(page, pages);
  const visible = rows.slice((shown - 1) * PAGE_SIZE, shown * PAGE_SIZE);

  let body: ReactNode = null;
  if (field === null) {
    body = (
      <Text size="sm" c="dimmed">
        {unreadable ? t("entityVersions.fieldHistory.unreadable") : t("entityVersions.fieldHistory.hint")}
      </Text>
    );
  } else if (query.isLoading) {
    body = <LoadingBlock />;
  } else if (query.isError) {
    body = (
      <Alert color="red" variant="light">
        <Stack gap="xs" align="flex-start">
          <Text size="sm">
            {query.error instanceof ApiError && query.error.status === 429 ? t("entityVersions.fieldHistory.busy") : loadErrorMessage(query.error, t)}
          </Text>
          <Button size="xs" variant="default" loading={query.isFetching} onClick={() => void query.refetch()}>
            {t("entityVersions.fieldHistory.retry")}
          </Button>
        </Stack>
      </Alert>
    );
  } else if (query.data) {
    body = (
      <Stack gap="sm">
        <Table.ScrollContainer minWidth={720}>
          <DataTable label={t("entityVersions.fieldHistory.tableLabel", { field: label })} verticalSpacing="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col">{t("entityVersions.timeline.column.version")}</Table.Th>
                <Table.Th scope="col">{t("entityVersions.timeline.column.when")}</Table.Th>
                <Table.Th scope="col">{t("entityVersions.timeline.column.who")}</Table.Th>
                <Table.Th scope="col">{t("entityVersions.field.column.value")}</Table.Th>
                <Table.Th scope="col">{t("entityVersions.fieldHistory.changedHere")}</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <HistoryRows blueprint={blueprint.identifier} identifier={identifier} field={field} label={label} rows={visible} />
          </DataTable>
        </Table.ScrollContainer>
        <Text size="xs" c="dimmed">
          {t("entityVersions.fieldHistory.note")}
        </Text>
        {pages > 1 && (
          <Group justify="center">
            <Pagination
              size="sm"
              value={shown}
              onChange={setPage}
              total={pages}
              getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
            />
          </Group>
        )}
      </Stack>
    );
  }

  return (
    <Stack gap="md">
      <Title order={3} tabIndex={-1} ref={headingRef} className="mantine-focus-auto">
        {t("entityVersions.fieldHistory.title")}
      </Title>
      <Select
        label={t("entityVersions.fieldHistory.field")}
        placeholder={t("entityVersions.fieldHistory.placeholder")}
        data={data}
        value={field}
        onChange={(value) => onPick(value)}
        searchable
        clearable
        clearButtonProps={{ "aria-label": t("entityVersions.fieldHistory.clear") }}
        maw={420}
        nothingFoundMessage={t("entityVersions.fieldHistory.nothingFound")}
      />
      {/* One live region, mounted from the first render: its text changes (a pick, the load) and is announced; a region that
          appears together with its text is often not. */}
      <Text size="sm" role="status" aria-live="polite" c="dimmed" mih="1.2em">
        {field !== null && query.data ? summaryText(query.data, label, t) : null}
      </Text>
      {body}
    </Stack>
  );
}
