import { Group, Pagination, Stack, Table, Text, UnstyledButton } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { EntityGraphNode } from "../api/entities";
import DataTable from "./DataTable";
import classes from "./EntityMatrixTable.module.css";

const LEVELS = [
  { minimum: 0, label: "0" },
  { minimum: 1, label: "1" },
  { minimum: 2, label: "2–3" },
  { minimum: 4, label: "4–7" },
  { minimum: 8, label: "8+" },
];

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

function Identity({ entity }: { entity: EntityGraphNode }) {
  return (
    <div title={`${entity.title} (${entity.identifier})`} className={classes.identity}>
      <span>{entity.title}</span>
      <Text component="span" size="xs" c="dimmed">{entity.identifier}</Text>
    </div>
  );
}

export default function EntityMatrixTable({
  rows, columns, counts, total, pageSize, rowPage, columnPage, onRowPageChange, onColumnPageChange, onSelectCell,
}: {
  rows: readonly EntityGraphNode[];
  columns: readonly EntityGraphNode[];
  counts: readonly number[][];
  total: number;
  pageSize: number;
  rowPage: number;
  columnPage: number;
  onRowPageChange: (page: number) => void;
  onColumnPageChange: (page: number) => void;
  onSelectCell: (rowId: string, columnId: string, trigger: HTMLButtonElement) => void;
}) {
  const { t } = useTranslation();
  const label = t("entityMatrix.table");
  return (
    <Stack gap="xs" miw={0}>
      <Group justify="space-between" gap="sm">
        <Group gap={5}>
          <Text size="xs" c="dimmed" mr={4}>{t("entityMatrix.legend")}</Text>
          {LEVELS.map(({ minimum, label: level }) => (
            <span key={minimum} className={classes.legend} data-intensity={minimum}>{level}</span>
          ))}
        </Group>
        {total > pageSize && (
          <Group gap="sm">
            <AxisPager label={t("entityMatrix.rowAxis")} page={rowPage} total={total} pageSize={pageSize} onChange={onRowPageChange} />
            <AxisPager label={t("entityMatrix.columnAxis")} page={columnPage} total={total} pageSize={pageSize} onChange={onColumnPageChange} />
          </Group>
        )}
      </Group>
      <Table.ScrollContainer minWidth="0rem" type="native" role="region" aria-label={label} tabIndex={0} className={classes.viewport}>
        <DataTable label={label} withColumnBorders className={classes.table}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th className={classes.corner}>{t("entityMatrix.axes")}</Table.Th>
              {columns.map((column) => <Table.Th key={column.id} scope="col"><Identity entity={column} /></Table.Th>)}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.map((row, i) => (
              <Table.Tr key={row.id}>
                <Table.Th scope="row"><Identity entity={row} /></Table.Th>
                {columns.map((column, j) => {
                  const count = counts[i][j];
                  const level = LEVELS.findLast(({ minimum }) => count >= minimum);
                  return (
                    <Table.Td key={column.id} className={classes.cell}>
                      <UnstyledButton
                        className={classes.count}
                        data-intensity={level?.minimum}
                        aria-label={t("entityMatrix.cell", {
                          count,
                          source: t("entityMatrix.namedIdentity", row),
                          target: t("entityMatrix.namedIdentity", column),
                        })}
                        onClick={(event) => onSelectCell(row.id, column.id, event.currentTarget)}
                      >
                        {count}
                      </UnstyledButton>
                    </Table.Td>
                  );
                })}
              </Table.Tr>
            ))}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
    </Stack>
  );
}
