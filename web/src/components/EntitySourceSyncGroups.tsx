import { useMemo, useState } from "react";
import { Alert, Badge, Button, Group, Radio, Stack, Text, UnstyledButton } from "@mantine/core";
import { IconChevronRight } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import type { Blueprint } from "../api/blueprints";
import { getEntity, getEntitySyncState } from "../api/entities";
import type { EntitySourceSyncCheckRow } from "../api/entitySources";
import LoadingBlock from "./LoadingBlock";
import YamlDiffView from "./YamlDiffView";
import {
  additionDiff,
  changedFields,
  choicesFor,
  entityName,
  groupRows,
  rowKey,
  SYNC_GROUP_ORDER,
  type SyncChoice,
  type SyncGroupId,
} from "../utils/entitySourceSync";
import { choiceLabel, GROUP_HINT, GROUP_LABEL, STATUS_LABEL } from "../utils/entitySourceSyncLabels";
import { canonicalEntityDocumentJson } from "../utils/entitySync";
import { entityExportDocument } from "../utils/ontologyExport";
import { diffLines } from "../utils/yamlDiff";

/** A long group shows this many rows at a time. */
const PAGE = 20;
/** Up to this many rows in the whole check, every group with rows starts open; above it only the one that needs a decision does. */
const OPEN_ALL_UP_TO = 30;

// Teal = would be written, orange = needs a look, red = cannot be synced, gray = nothing to do (the words always say it too).
const STATUS_COLOR: Record<SyncGroupId, string> = {
  decide: "orange",
  updates: "teal",
  added: "teal",
  localOnly: "gray",
  missing: "orange",
  notYet: "gray",
  notLinked: "gray",
  cannot: "red",
  unchanged: "gray",
};

/** The Toadie side of one row beside the file's, loaded only when the row is opened. */
function RowDiff({ row, document, blueprints }: { row: EntitySourceSyncCheckRow; document: Record<string, unknown>; blueprints: readonly Blueprint[] }) {
  const { t } = useTranslation();
  const id = row.id;
  const stored = useQuery({
    queryKey: ["entities", "detail", id],
    queryFn: () => getEntity(id ?? 0),
    enabled: id !== undefined,
  });
  // Both sides changed: the version of the last sync tells whose change is whose. Best effort, the diff stands without it.
  const lastSynced = useQuery({
    queryKey: ["entities", "syncState", id],
    queryFn: () => getEntitySyncState(id ?? 0),
    enabled: id !== undefined && row.status === "CONFLICT",
  });
  const name = entityName(row);
  const remote = canonicalEntityDocumentJson(document);
  const local = useMemo(() => {
    const blueprint = blueprints.find((candidate) => candidate.identifier === stored.data?.blueprint);
    return stored.data && blueprint ? entityExportDocument(stored.data, blueprint) : null;
  }, [stored.data, blueprints]);
  const diff = useMemo(() => {
    if (id === undefined) return additionDiff(remote);
    return local === null ? null : diffLines(canonicalEntityDocumentJson(local), remote);
  }, [id, remote, local]);
  const baseline = row.status === "CONFLICT" ? lastSynced.data?.syncedDocument : undefined;
  const changes =
    baseline && local
      ? ([
          ["entitySources.sync.details.changedInToadie", changedFields(baseline as Record<string, unknown>, local)],
          ["entitySources.sync.details.changedInFile", changedFields(baseline as Record<string, unknown>, document)],
        ] as const)
      : [];
  if (id !== undefined && stored.isPending) return <LoadingBlock py="xs" />;
  if (diff === null) {
    return (
      <Alert color="red" variant="light">
        {t("entitySources.sync.details.failed")}
      </Alert>
    );
  }
  return (
    <Stack gap={4}>
      {changes.map(([label, fields]) => (
        <Text size="xs" key={label} style={{ overflowWrap: "anywhere" }}>
          {t(label, { fields: fields.join(", ") })}
        </Text>
      ))}
      <Text size="xs" c="dimmed">
        {t(id === undefined ? "entitySources.sync.details.legendNew" : "entitySources.sync.details.legendChange")}
      </Text>
      <YamlDiffView
        diff={diff}
        label={t("entitySources.sync.details.label", { name })}
        fallbackLabels={{
          tooLarge: t("sync.diffTooLarge"),
          stored: t("sync.diffStoredLabel"),
          replacement: t("sync.diffReplacementLabel"),
        }}
      />
    </Stack>
  );
}

function SyncRow({
  row,
  choice,
  onChoice,
  document,
  blueprints,
  group,
}: {
  row: EntitySourceSyncCheckRow;
  choice: SyncChoice | undefined;
  onChoice: (choice: SyncChoice) => void;
  document: Record<string, unknown> | undefined;
  blueprints: readonly Blueprint[];
  group: SyncGroupId;
}) {
  const { t } = useTranslation();
  const [showDiff, setShowDiff] = useState(false);
  const key = rowKey(row);
  const name = entityName(row);
  const choices = choicesFor(row.status);
  // A diff needs the file's document; a linked entity the file no longer holds has none.
  const canDiff = document !== undefined && choices.length > 0;
  const diffId = `sync-diff-${key}`;
  const findings = row.findings ?? [];
  return (
    <Stack gap={6} py="xs" data-testid={`sync-row-${key}`} style={{ borderTop: "1px solid var(--mantine-color-default-border)" }}>
      <Group gap="xs" wrap="wrap" align="baseline">
        <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere" }}>
          {name}
        </Text>
        <Badge variant="light" size="sm" color={STATUS_COLOR[group]}>
          {t(STATUS_LABEL[row.status])}
        </Badge>
      </Group>
      {row.status === "LINKED_ELSEWHERE" && row.linkedSourceUrl && (
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {t("entitySources.sync.linkedTo", { address: row.linkedSourceUrl })}
        </Text>
      )}
      {row.message && (
        <Text size="xs" c="dimmed">
          {row.message}
        </Text>
      )}
      {findings.map((finding, index) => (
        <Text size="xs" c="dimmed" key={`${finding.field}-${finding.code}-${index}`}>
          {finding.field}: {finding.message}
        </Text>
      ))}
      {choices.length > 1 && (
        <Group role="radiogroup" aria-label={t("entitySources.sync.choice.aria", { name })} gap="md" wrap="wrap">
          {/* "Decide later" is the absence of a choice: no radio stands checked while a row is undecided. */}
          {choices
            .filter((option) => option !== "DECIDE_LATER")
            .map((option) => (
              <Radio
                key={option}
                name={`choice-${key}`}
                size="xs"
                value={option}
                checked={choice === option}
                onChange={() => onChoice(option)}
                label={t(choiceLabel(row.status, option))}
              />
            ))}
          {choice === "DECIDE_LATER" ? (
            <Text size="xs" c="orange">
              {t("entitySources.sync.choice.undecided")}
            </Text>
          ) : (
            choices.includes("DECIDE_LATER") && (
              <Button variant="subtle" size="compact-xs" onClick={() => onChoice("DECIDE_LATER")}>
                {t(choiceLabel(row.status, "DECIDE_LATER"))}
              </Button>
            )
          )}
        </Group>
      )}
      {canDiff && (
        <>
          <Button
            variant="subtle"
            size="compact-xs"
            style={{ alignSelf: "flex-start" }}
            aria-expanded={showDiff}
            aria-controls={showDiff ? diffId : undefined}
            onClick={() => setShowDiff((open) => !open)}
          >
            {t(showDiff ? "entitySources.sync.details.hide" : "entitySources.sync.details.show")}
          </Button>
          {showDiff && (
            <div id={diffId}>
              <RowDiff row={row} document={document} blueprints={blueprints} />
            </div>
          )}
        </>
      )}
    </Stack>
  );
}

function SyncGroup({
  id,
  rows,
  defaultOpen,
  choices,
  onChoice,
  onChoiceMany,
  documents,
  blueprints,
}: {
  id: SyncGroupId;
  rows: EntitySourceSyncCheckRow[];
  defaultOpen: boolean;
  choices: Readonly<Record<string, SyncChoice>>;
  onChoice: (key: string, choice: SyncChoice) => void;
  onChoiceMany: (keys: string[], choice: SyncChoice) => void;
  documents: readonly Record<string, unknown>[];
  blueprints: readonly Blueprint[];
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(defaultOpen);
  const [shown, setShown] = useState(PAGE);
  const panelId = `sync-group-${id}`;
  const label = t(GROUP_LABEL[id]);
  const bulkKeys = (choice: SyncChoice) =>
    rows.filter((row) => choicesFor(row.status).includes(choice)).map((row) => rowKey(row));
  return (
    <Stack gap={4} role="group" aria-label={label}>
      <UnstyledButton
        onClick={() => setOpen((value) => !value)}
        aria-expanded={open}
        aria-controls={open ? panelId : undefined}
        style={{ alignSelf: "flex-start" }}
      >
        <Group gap={6} wrap="nowrap">
          <IconChevronRight size={16} style={{ transform: open ? "rotate(90deg)" : undefined }} aria-hidden />
          <Text fw={600} size="sm">
            {label}
          </Text>
          <Badge variant="light" size="sm" color={STATUS_COLOR[id]}>
            {rows.length}
          </Badge>
        </Group>
      </UnstyledButton>
      {open && (
        <Stack gap={2} id={panelId}>
          <Text size="xs" c="dimmed">
            {t(GROUP_HINT[id])}
          </Text>
          {id === "decide" && (
            <Group gap="xs">
              <Button variant="default" size="compact-xs" onClick={() => onChoiceMany(bulkKeys("KEEP_LOCAL"), "KEEP_LOCAL")}>
                {t("entitySources.sync.keepAll")}
              </Button>
              <Button variant="default" size="compact-xs" onClick={() => onChoiceMany(bulkKeys("TAKE_REMOTE"), "TAKE_REMOTE")}>
                {t("entitySources.sync.takeAll")}
              </Button>
            </Group>
          )}
          {rows.slice(0, shown).map((row) => (
            <SyncRow
              key={rowKey(row)}
              row={row}
              group={id}
              choice={choices[rowKey(row)]}
              onChoice={(choice) => onChoice(rowKey(row), choice)}
              document={row.index === undefined ? undefined : documents[row.index]}
              blueprints={blueprints}
            />
          ))}
          {rows.length > shown && (
            <Button variant="default" size="compact-sm" style={{ alignSelf: "flex-start" }} onClick={() => setShown((count) => count + PAGE)}>
              {t("entitySources.sync.showMore", { left: rows.length - shown })}
            </Button>
          )}
        </Stack>
      )}
    </Stack>
  );
}

/**
 * The check's rows as named groups, each a disclosure that lists its rows 20 at a time with one radio group per entity. The
 * group that needs a decision starts open (and so does everything when the file is small); "Unchanged" is a count only. A row's
 * differences load only when it is opened and stay inside the shared diff limits.
 */
export default function EntitySourceSyncGroups({
  rows,
  choices,
  onChoice,
  onChoiceMany,
  documents,
  blueprints,
}: {
  rows: readonly EntitySourceSyncCheckRow[];
  choices: Readonly<Record<string, SyncChoice>>;
  onChoice: (key: string, choice: SyncChoice) => void;
  onChoiceMany: (keys: string[], choice: SyncChoice) => void;
  documents: readonly Record<string, unknown>[];
  blueprints: readonly Blueprint[];
}) {
  const { t } = useTranslation();
  const grouped = useMemo(() => groupRows(rows), [rows]);
  const small = rows.length <= OPEN_ALL_UP_TO;
  return (
    <Stack gap="sm">
      {SYNC_GROUP_ORDER.filter((id) => grouped[id].length > 0).map((id) =>
        id === "unchanged" ? (
          <Text key={id} size="sm" c="dimmed">
            {t("entitySources.sync.group.unchanged")}: {grouped[id].length}
          </Text>
        ) : (
          <SyncGroup
            key={id}
            id={id}
            rows={grouped[id]}
            defaultOpen={id === "decide" || small}
            choices={choices}
            onChoice={onChoice}
            onChoiceMany={onChoiceMany}
            documents={documents}
            blueprints={blueprints}
          />
        ),
      )}
    </Stack>
  );
}
