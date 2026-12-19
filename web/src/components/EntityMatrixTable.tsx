import { useId, type CSSProperties, type ReactNode } from "react";
import { Group, Pagination, Stack, Table, Text, UnstyledButton } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { EntityGraphNode } from "../api/entities";
import type { EntityReviewStatus } from "../api/entityReview";
import themeClasses from "../theme.module.css";
import type { MatrixAxisGroup, MatrixCellCategory } from "../utils/entityMatrix";
import DataTable from "./DataTable";
import ReviewStatusIcon from "./ReviewStatusIcon";
import classes from "./EntityMatrixTable.module.css";

const LEVELS = [
  { minimum: 0, label: "0" },
  { minimum: 1, label: "1" },
  { minimum: 2, label: "2–3" },
  { minimum: 4, label: "4–7" },
  { minimum: 8, label: "8+" },
];
const CATEGORIES = [
  { category: "cohesion", label: "entityMatrix.category.cohesion" },
  { category: "coupling", label: "entityMatrix.category.coupling" },
] as const;

function HeatLegend() {
  const { t } = useTranslation();
  return (
    <Group gap="sm" role="group" aria-label={t("entityMatrix.legend")}>
      <span className={classes.legend} data-intensity={0}>{LEVELS[0].label}</span>
      {CATEGORIES.map(({ category, label }) => (
        <Group key={category} gap={4} wrap="nowrap" className={classes.legendScale} data-category={category}>
          <span aria-hidden="true" className={classes.categoryMark} />
          <Text size="xs" mr={2}>{t(label)}</Text>
          {LEVELS.slice(1).map(({ minimum, label }) => (
            <span key={minimum} className={classes.legend} data-intensity={minimum}>{label}</span>
          ))}
        </Group>
      ))}
    </Group>
  );
}

function AxisPager({ label, page, total, pageSize, onChange }: {
  label: string;
  page: number;
  total: number;
  pageSize: number;
  onChange: (page: number) => void;
}) {
  const { t } = useTranslation();
  return (
    <Group component="nav" aria-label={label} gap="xs">
      <Text size="xs" c="dimmed">
        {label} · {t("entityMatrix.axisRange", {
          first: (page - 1) * pageSize + 1,
          last: Math.min(page * pageSize, total),
          total,
        })}
      </Text>
      <Pagination
        size="xs"
        value={page}
        onChange={onChange}
        total={Math.ceil(total / pageSize)}
        siblings={0}
        withEdges
        getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
      />
    </Group>
  );
}

/** The review overlay's lookup (2.74.0), read by entity id; the page owns the one request. */
type StatusOf = (id: number) => EntityReviewStatus | undefined;

function Identity({ entity, statusOf }: { entity: EntityGraphNode; statusOf: StatusOf }) {
  return (
    <div title={`${entity.title} (${entity.identifier})`} className={classes.identity}>
      {/* The marker takes the title line's own height: no row or column changes size. */}
      <div className={classes.identityTitle}>
        <span>{entity.title}</span>
        <ReviewStatusIcon status={statusOf(entity.entityId)} />
      </div>
      <Text component="span" size="xs" className={classes.mutedLabel}>{entity.identifier}</Text>
    </div>
  );
}

function ParentIdentity({ parent, statusOf }: { parent: EntityGraphNode | null; statusOf: StatusOf }) {
  const { t } = useTranslation();
  return parent ? <Identity entity={parent} statusOf={statusOf} /> : <Text size="xs" truncate className={classes.mutedLabel}>{t("entityMatrix.noParent")}</Text>;
}

function axisHeaders(groups: readonly MatrixAxisGroup[], prefix: string) {
  let index = 0;
  return groups.map(({ parent, entities }, groupIndex) => {
    const groupId = `${prefix}-parent-${groupIndex}`;
    return {
      id: groupId,
      parent,
      leaves: entities.map((entity) => {
        const leaf = { id: `${prefix}-${index}`, index, entity, groupId };
        index += 1;
        return leaf;
      }),
    };
  });
}

export default function EntityMatrixTable({
  controls, rowGroups, columnGroups, showParentGroups, counts, rowTotal, columnTotal, pageSize, rowPage, columnPage,
  onRowPageChange, onColumnPageChange, categoryFor, onSelectCell, statusOf,
}: {
  controls: ReactNode;
  rowGroups: readonly MatrixAxisGroup[];
  columnGroups: readonly MatrixAxisGroup[];
  showParentGroups: boolean;
  counts: readonly number[][];
  rowTotal: number;
  columnTotal: number;
  pageSize: number;
  rowPage: number;
  columnPage: number;
  onRowPageChange: (page: number) => void;
  onColumnPageChange: (page: number) => void;
  categoryFor: (rowId: string, columnId: string) => MatrixCellCategory;
  onSelectCell: (rowId: string, columnId: string, trigger: HTMLButtonElement) => void;
  statusOf: StatusOf;
}) {
  const { t } = useTranslation();
  const tableId = useId();
  const label = t("entityMatrix.table");
  const rowHeaders = axisHeaders(rowGroups, `${tableId}-row`);
  const columnHeaders = axisHeaders(columnGroups, `${tableId}-column`);
  const columns = columnHeaders.flatMap((group) => group.leaves);
  const corner = (
    <Table.Th className={classes.corner} rowSpan={showParentGroups ? 2 : 1} colSpan={showParentGroups ? 2 : 1}>
      {t("entityMatrix.axes")}
    </Table.Th>
  );
  return (
    <Stack gap="xs" miw={0} className={`${themeClasses.matrixHeat} ${classes.layout}`}>
      <Group gap="md" justify="space-between" className={classes.toolbar}>
        {controls}
        <HeatLegend />
      </Group>
      {(rowTotal > pageSize || columnTotal > pageSize) && (
        <Group gap="sm" className={classes.toolbar}>
          {rowTotal > pageSize && <AxisPager label={t("entityMatrix.rowAxis")} page={rowPage} total={rowTotal} pageSize={pageSize} onChange={onRowPageChange} />}
          {columnTotal > pageSize && <AxisPager label={t("entityMatrix.columnAxis")} page={columnPage} total={columnTotal} pageSize={pageSize} onChange={onColumnPageChange} />}
        </Group>
      )}
      {rowTotal === 0 || columnTotal === 0 ? (
        <Text size="sm" c="dimmed" role="status">{t("entityMatrix.noFilteredDependencies")}</Text>
      ) : <Table.ScrollContainer
        minWidth="0rem"
        type="native"
        role="region"
        aria-label={label}
        tabIndex={0}
        className={classes.viewport}
        data-parent-headers={showParentGroups || undefined}
        style={{ "--matrix-columns": columns.length } as CSSProperties}
      >
        <DataTable
          label={label}
          withColumnBorders
          className={classes.table}
        >
          <colgroup>
            {showParentGroups && <col className={classes.parentColumn} />}
            <col className={classes.rowColumn} />
          </colgroup>
          {columnHeaders.map((group) => <colgroup key={group.id} span={group.leaves.length} />)}
          <Table.Thead className={classes.head}>
            {showParentGroups && (
              <Table.Tr>
                {corner}
                {columnHeaders.map((group) => (
                  <Table.Th key={group.id} id={group.id} scope="colgroup" colSpan={group.leaves.length} className={classes.columnGroup}>
                    <ParentIdentity parent={group.parent} statusOf={statusOf} />
                  </Table.Th>
                ))}
              </Table.Tr>
            )}
            <Table.Tr>
              {!showParentGroups && corner}
              {columns.map((column) => (
                <Table.Th key={column.entity.id} id={column.id} scope="col" className={classes.columnHeader}>
                  <div className={classes.columnIdentity}><Identity entity={column.entity} statusOf={statusOf} /></div>
                </Table.Th>
              ))}
            </Table.Tr>
          </Table.Thead>
          {rowHeaders.map((group) => (
            <Table.Tbody key={group.id}>
              {group.leaves.map((row, groupIndex) => (
                <Table.Tr key={row.entity.id}>
                  {showParentGroups && groupIndex === 0 && (
                    <Table.Th id={group.id} scope="rowgroup" rowSpan={group.leaves.length} className={classes.rowGroup}>
                      <ParentIdentity parent={group.parent} statusOf={statusOf} />
                    </Table.Th>
                  )}
                  <Table.Th id={row.id} scope="row" className={classes.rowHeader}><Identity entity={row.entity} statusOf={statusOf} /></Table.Th>
                  {columns.map((column) => {
                    const count = counts[row.index][column.index];
                    const level = LEVELS.findLast(({ minimum }) => count >= minimum);
                    const category = count > 0 ? categoryFor(row.entity.id, column.entity.id) : undefined;
                    const headers = showParentGroups
                      ? `${row.groupId} ${row.id} ${column.groupId} ${column.id}`
                      : `${row.id} ${column.id}`;
                    return (
                      <Table.Td key={column.entity.id} headers={headers} className={classes.cell} data-intensity={level?.minimum} data-category={category}>
                        <UnstyledButton
                          className={classes.count}
                          aria-description={category && t(category === "cohesion"
                            ? "entityMatrix.categoryDescription.cohesion"
                            : "entityMatrix.categoryDescription.coupling")}
                          aria-label={t("entityMatrix.cell", {
                            count,
                            source: t("entityMatrix.namedIdentity", row.entity),
                            target: t("entityMatrix.namedIdentity", column.entity),
                          })}
                          onClick={(event) => onSelectCell(row.entity.id, column.entity.id, event.currentTarget)}
                        >
                          {count}
                          {category && <span aria-hidden="true" className={classes.categoryMark} />}
                        </UnstyledButton>
                      </Table.Td>
                    );
                  })}
                </Table.Tr>
              ))}
            </Table.Tbody>
          ))}
        </DataTable>
      </Table.ScrollContainer>}
    </Stack>
  );
}
