import { useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { ParseKeys, TFunction } from "i18next";
import { Link as RouterLink } from "react-router-dom";
import { Anchor, Badge, Group, Menu, Pagination, Stack, Table, Text, VisuallyHidden } from "@mantine/core";
import { IconGitCompare, IconRestore, IconTrash } from "@tabler/icons-react";
import type { EntityVersionSummary } from "../api/entityVersions";
import { actorName } from "../utils/entityFieldLabels";
import { entityVersionsPath } from "../utils/entityLinks";
import type { TimelineRow } from "../utils/entityVersions";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import DataTable from "./DataTable";
import RowActionsMenu from "./RowActionsMenu";

/** Rows per page of the timeline (the whole list is fetched once; paging is client-side). */
const PAGE_SIZE = 10;

// Literal keys, never a template: `locales/unusedKeys.test.ts` sees only keys named in the source.
// A value a newer server adds renders as itself, so a row is never blanked out.
const ORIGIN_KEYS: Record<string, ParseKeys> = {
  EDIT: "entityVersions.origin.EDIT",
  IMPORT: "entityVersions.origin.IMPORT",
  IMPORT_DEFERRED: "entityVersions.origin.IMPORT_DEFERRED",
  SYNC: "entityVersions.origin.SYNC",
  BULK: "entityVersions.origin.BULK",
  CASCADE: "entityVersions.origin.CASCADE",
  BASELINE: "entityVersions.origin.BASELINE",
  RESTORE: "entityVersions.origin.RESTORE",
};

function originText(origin: string, t: TFunction): string {
  const key = ORIGIN_KEYS[origin];
  return key === undefined ? origin : t(key);
}

function changeText(summary: EntityVersionSummary, t: TFunction): string {
  if (summary.origin === "BASELINE") return t("entityVersions.timeline.baseline");
  if (summary.changedFields === undefined) return t("entityVersions.timeline.created");
  return t("entityVersions.timeline.changed", { count: summary.changedFields });
}

/** A dash on screen and "No user" for a screen reader when the change has no account (the baseline). */
function whoText(summary: EntityVersionSummary, t: TFunction): ReactNode {
  if (summary.userName === undefined) {
    return (
      <>
        <span aria-hidden="true">—</span>
        <VisuallyHidden>{t("entityVersions.timeline.noActor")}</VisuallyHidden>
      </>
    );
  }
  return actorName(summary.userName, summary.userDeleted ?? false, summary.userServiceAccount ?? false, t);
}

type Props = {
  blueprint: string;
  identifier: string;
  rows: TimelineRow[];
  /** The newest stored version, which can be compared with but never deleted. */
  current: number;
  /** An ADMIN's delete of one old version; absent for everyone else (no control at all). */
  onDelete?: (version: number) => void;
  /** Opens the restore dialog for an old version (2.78.0): everyone who can edit, so everyone. */
  onRestore: (version: number) => void;
  /** 2.71.0: the field whose history is open; every link keeps it so choosing a version does not close the history. */
  field?: string | null;
};

function VersionCells({
  summary,
  previous,
  isCurrent,
  props,
}: {
  summary: EntityVersionSummary;
  previous: number | null;
  isCurrent: boolean;
  props: Props;
}) {
  const { t, i18n } = useTranslation();
  const { blueprint, identifier, current, onDelete, onRestore, field } = props;
  const version = summary.version;
  const showTarget = entityVersionsPath(blueprint, identifier, { to: version, field });
  const canDelete = onDelete !== undefined && !isCurrent;
  const hasMenu = previous !== null || !isCurrent || canDelete;
  return (
    <>
      <Table.Td>
        <Group gap="xs" wrap="wrap">
          <Anchor
            component={RouterLink}
            to={showTarget}
            size="sm"
            fw={500}
            aria-label={
              previous === null
                ? t("entityVersions.timeline.showAria", { version })
                : t("entityVersions.timeline.compareAria", { version, other: previous })
            }
          >
            {t("entityVersions.comparison.option", { version })}
          </Anchor>
          {isCurrent && (
            <Badge variant="outline" color="gray" size="sm">
              {t("entityVersions.timeline.current")}
            </Badge>
          )}
        </Group>
      </Table.Td>
      <Table.Td>
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {changeText(summary, t)}
        </Text>
      </Table.Td>
      <Table.Td>
        <Text size="sm">{originText(summary.origin, t)}</Text>
      </Table.Td>
      <Table.Td>
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {whoText(summary, t)}
        </Text>
      </Table.Td>
      <Table.Td>
        <Text size="sm" title={formatDateTime(summary.createdAt, i18n.language)}>
          {relativeTimeAgo(summary.createdAt, i18n.language)}
        </Text>
      </Table.Td>
      <Table.Td style={{ width: 1 }} ta="right">
        {hasMenu && (
          <RowActionsMenu label={t("common.table.operationsAria", { name: t("entityVersions.timeline.operationsName", { version }) })}>
            {previous !== null && (
              <Menu.Item
                component={RouterLink}
                to={entityVersionsPath(blueprint, identifier, { from: previous, to: version, field })}
                leftSection={<IconGitCompare size={14} />}
              >
                {t("entityVersions.timeline.menu.compareBefore", { version, other: previous })}
              </Menu.Item>
            )}
            {!isCurrent && (
              <Menu.Item
                component={RouterLink}
                to={entityVersionsPath(blueprint, identifier, { from: version, to: current, field })}
                leftSection={<IconGitCompare size={14} />}
              >
                {t("entityVersions.timeline.menu.compareCurrent", { version, current })}
              </Menu.Item>
            )}
            {!isCurrent && (
              <Menu.Item leftSection={<IconRestore size={14} />} onClick={() => onRestore(version)}>
                {t("entityVersions.restore.action", { version })}
              </Menu.Item>
            )}
            {canDelete && (
              <>
                <Menu.Divider />
                <Menu.Item color="red" leftSection={<IconTrash size={14} />} onClick={() => onDelete?.(version)}>
                  {t("entityVersions.timeline.menu.delete", { version })}
                </Menu.Item>
              </>
            )}
          </RowActionsMenu>
        )}
      </Table.Td>
    </>
  );
}

/**
 * The versions timeline (2.70.0): one row per stored version, newest first — number (a real link
 * that compares it with the one before), change, origin, who, when, and a row menu. A run of numbers
 * an administrator deleted is its own text row and a missing start says so ("Versions before 12 are
 * no longer stored"), so a gap is never silent. The list is fetched once; ten rows a page client-side.
 */
export default function EntityVersionTimeline(props: Props) {
  const { t } = useTranslation();
  const { rows } = props;
  const [page, setPage] = useState(1);
  const pages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
  const shown = Math.min(page, pages);
  const visible = rows.slice((shown - 1) * PAGE_SIZE, shown * PAGE_SIZE);
  return (
    <Stack gap="sm">
      <Table.ScrollContainer minWidth={760}>
        <DataTable label={t("entityVersions.timeline.tableLabel")} verticalSpacing="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("entityVersions.timeline.column.version")}</Table.Th>
              <Table.Th>{t("entityVersions.timeline.column.change")}</Table.Th>
              <Table.Th>{t("entityVersions.timeline.column.origin")}</Table.Th>
              <Table.Th>{t("entityVersions.timeline.column.who")}</Table.Th>
              <Table.Th>{t("entityVersions.timeline.column.when")}</Table.Th>
              <Table.Th aria-label={t("common.table.operations")} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {visible.map((row) => {
              if (row.kind === "version") {
                return (
                  <Table.Tr key={`v${row.summary.version}`}>
                    <VersionCells summary={row.summary} previous={row.previous} isCurrent={row.current} props={props} />
                  </Table.Tr>
                );
              }
              const text =
                row.kind === "start"
                  ? t("entityVersions.timeline.start", { oldest: row.oldest })
                  : row.from === row.to
                    ? t("entityVersions.timeline.gapOne", { from: row.from })
                    : t("entityVersions.timeline.gapRange", { from: row.from, to: row.to });
              return (
                <Table.Tr key={row.kind === "start" ? "start" : `gap${row.from}`}>
                  <Table.Td colSpan={6}>
                    <Text size="sm" c="dimmed" fs="italic">
                      {text}
                    </Text>
                  </Table.Td>
                </Table.Tr>
              );
            })}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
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
