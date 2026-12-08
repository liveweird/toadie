import { useEffect, useMemo, useRef, useState } from "react";
import { Button, Checkbox, Group, Popover, ScrollArea, Stack, Switch, Text } from "@mantine/core";
import { IconFilter } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { Blueprint } from "../api/blueprints";
import type { EntityGraph } from "../api/entities";
import {
  buildMatrixIndex,
  matrixAxisGroups,
  matrixAxisWindow,
  matrixCounts,
  matrixDependencies,
  matrixEntities,
  matrixRelationKeys,
} from "../utils/entityMatrix";
import EntityMatrixDetails from "./EntityMatrixDetails";
import EntityMatrixTable from "./EntityMatrixTable";
import classes from "./EntityMatrixTable.module.css";

const PAGE_SIZE = 16;

function RelationTypes({
  relationKeys, blueprints, disabled, onToggle,
}: {
  relationKeys: readonly string[];
  blueprints: readonly Blueprint[];
  disabled: ReadonlySet<string>;
  onToggle: (key: string) => void;
}) {
  const { t } = useTranslation();
  const byIdentifier = new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint]));
  const options = relationKeys.map((key) => {
    const [identifier, relation] = JSON.parse(key) as [string, string];
    const blueprint = byIdentifier.get(identifier);
    const label = t("entityMatrix.relationLabel", {
      blueprint: blueprint?.title ?? identifier,
      relation: blueprint?.relations[relation]?.title ?? relation,
      identifier: `${identifier} / ${relation}`,
    });
    return { key, label };
  }).sort((a, b) => a.label.localeCompare(b.label));

  return (
    <Popover position="bottom-start" trapFocus>
      <Popover.Target>
        <Button size="xs" variant="default" leftSection={<IconFilter size={14} />}>
          {t("entityMatrix.relationTypes")}
        </Button>
      </Popover.Target>
      <Popover.Dropdown maw="min(22rem, calc(100vw - 2rem))">
        {options.length > 0 ? (
          <ScrollArea.Autosize mah="min(50dvh, 20rem)" offsetScrollbars>
            <Stack gap="xs">
              {options.map(({ key, label }) => (
                <Checkbox
                  key={key}
                  size="xs"
                  label={label}
                  styles={{ label: { overflowWrap: "anywhere" } }}
                  checked={!disabled.has(key)}
                  onChange={() => onToggle(key)}
                />
              ))}
            </Stack>
          </ScrollArea.Autosize>
        ) : <Text size="sm" c="dimmed">{t("entityMatrix.noRelationTypes")}</Text>}
      </Popover.Dropdown>
    </Popover>
  );
}

export default function EntityMatrixWorkspace({
  graph, blueprint, blueprints, hierarchy,
}: {
  graph: EntityGraph;
  blueprint: string;
  blueprints: readonly Blueprint[];
  hierarchy: string;
}) {
  const { t } = useTranslation();
  const [descendants, setDescendants] = useState(true);
  const [disabled, setDisabled] = useState<ReadonlySet<string>>(() => new Set());
  const [rowPage, setRowPage] = useState(1);
  const [columnPage, setColumnPage] = useState(1);
  const [cell, setCell] = useState<{ rowId: string; columnId: string } | null>(null);
  const cellTrigger = useRef<HTMLButtonElement>(null);

  const includeDescendants = descendants && hierarchy !== "";
  const index = useMemo(() => buildMatrixIndex(graph, hierarchy), [graph, hierarchy]);
  const selectedEntities = useMemo(() => matrixEntities(graph, blueprint), [graph, blueprint]);
  const axisGroups = useMemo(() => matrixAxisGroups(index, selectedEntities), [index, selectedEntities]);
  const showParentGroups = axisGroups.some((group) => group.parent !== null);
  const relationKeys = useMemo(() => matrixRelationKeys(index, selectedEntities, includeDescendants), [index, selectedEntities, includeDescendants]);
  const pages = Math.ceil(selectedEntities.length / PAGE_SIZE);
  const rowOffset = (Math.min(rowPage, pages) - 1) * PAGE_SIZE;
  const columnOffset = (Math.min(columnPage, pages) - 1) * PAGE_SIZE;
  const rowGroups = useMemo(() => matrixAxisWindow(axisGroups, rowOffset, PAGE_SIZE), [axisGroups, rowOffset]);
  const columnGroups = useMemo(() => matrixAxisWindow(axisGroups, columnOffset, PAGE_SIZE), [axisGroups, columnOffset]);
  const rows = useMemo(() => rowGroups.flatMap((group) => group.entities), [rowGroups]);
  const columns = useMemo(() => columnGroups.flatMap((group) => group.entities), [columnGroups]);
  const counts = useMemo(() => matrixCounts(index, rows, columns, includeDescendants, disabled), [index, rows, columns, includeDescendants, disabled]);
  const selectedRow = cell && index.nodesById.get(cell.rowId);
  const selectedColumn = cell && index.nodesById.get(cell.columnId);
  const dependencies = useMemo(() => cell && matrixDependencies(index, cell.rowId, cell.columnId, includeDescendants, disabled), [index, cell, includeDescendants, disabled]);

  useEffect(() => {
    // The drawer unmounts on close, so restore focus after its focus trap is removed.
    if (!cell) {
      cellTrigger.current?.focus({ preventScroll: true });
      cellTrigger.current = null;
    }
  }, [cell]);

  function toggleRelation(key: string) {
    setDisabled((current) => {
      const next = new Set(current);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }

  if (selectedEntities.length === 0) return <Text size="sm" c="dimmed">{t("entityMatrix.empty")}</Text>;

  return (
    <Stack gap="md" miw={0} className={classes.layout}>
      <EntityMatrixTable
        controls={
          <Group gap="md">
            <Switch
              label={t("entityMatrix.descendants")}
              checked={includeDescendants}
              disabled={hierarchy === ""}
              onChange={(event) => setDescendants(event.currentTarget.checked)}
            />
            <RelationTypes relationKeys={relationKeys} blueprints={blueprints} disabled={disabled} onToggle={toggleRelation} />
          </Group>
        }
        rowGroups={rowGroups}
        columnGroups={columnGroups}
        showParentGroups={showParentGroups}
        counts={counts}
        total={selectedEntities.length}
        pageSize={PAGE_SIZE}
        rowPage={Math.min(rowPage, pages)}
        columnPage={Math.min(columnPage, pages)}
        onRowPageChange={setRowPage}
        onColumnPageChange={setColumnPage}
        onSelectCell={(rowId, columnId, trigger) => {
          cellTrigger.current = trigger;
          setCell({ rowId, columnId });
        }}
      />
      {selectedRow && selectedColumn && dependencies && (
        <EntityMatrixDetails
          row={selectedRow}
          column={selectedColumn}
          dependencies={dependencies}
          nodesById={index.nodesById}
          blueprints={blueprints}
          onClose={() => setCell(null)}
        />
      )}
    </Stack>
  );
}
