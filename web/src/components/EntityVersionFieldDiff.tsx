import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { ParseKeys } from "i18next";
import { Link as RouterLink } from "react-router-dom";
import { Anchor, Badge, Box, Stack, Table, Text, Title, VisuallyHidden } from "@mantine/core";
import type { Blueprint } from "../api/blueprints";
import { FIELD_HISTORY_FOCUS } from "../utils/entityFieldHistory";
import { fieldLabel } from "../utils/entityFieldLabels";
import type {
  FieldDiff,
  FieldGroup,
  FieldPresentation,
  FieldStatus,
  ListEntry,
  Scalar,
} from "../utils/entityVersionDiff";
import DataTable from "./DataTable";
import YamlDiffView from "./YamlDiffView";

// The field-by-field comparison of two stored versions (2.70.0), one named table per group.
// Every value is rendered as TEXT: nothing stored ever becomes a link or Markdown here. Meaning
// never rests on colour alone — each row names its status, list members carry a visible + or − (and a
// visually hidden word), and line diffs carry YamlDiffView's own prefixes; the colours only reinforce.

const GROUP_ORDER: FieldGroup[] = ["basics", "properties", "relations", "team"];

const GROUP_KEYS: Record<FieldGroup, ParseKeys> = {
  basics: "entityVersions.field.group.basics",
  properties: "entities.section.properties",
  relations: "entities.section.relations",
  team: "entities.field.team",
};

const STATUS_KEYS: Record<FieldStatus, ParseKeys> = {
  added: "entityVersions.field.status.added",
  removed: "entityVersions.field.status.removed",
  changed: "entityVersions.field.status.changed",
  unchanged: "entityVersions.field.status.unchanged",
};

const STATUS_COLORS: Record<FieldStatus, string> = {
  added: "teal",
  removed: "red",
  changed: "orange",
  unchanged: "gray",
};

const BLOCK_STYLE = {
  fontFamily: "var(--mantine-font-family-monospace)",
  fontSize: "var(--mantine-font-size-xs)",
  maxHeight: 240,
  overflow: "auto",
  border: "1px solid light-dark(var(--mantine-color-gray-3), var(--mantine-color-dark-4))",
  borderRadius: "var(--mantine-radius-sm)",
  padding: 8,
} as const;

const WRAP = { overflowWrap: "anywhere" } as const;
/** Stored text keeps every space and line break it was saved with, so two values that differ only there still look different. */
const VERBATIM = { whiteSpace: "pre-wrap", overflowWrap: "anywhere" } as const;

export function ScalarValue({ value }: { value: Scalar }) {
  const { t } = useTranslation();
  if (typeof value === "boolean") return <Text size="sm">{value ? t("entities.field.true") : t("entities.field.false")}</Text>;
  if (value === "") {
    return (
      <Text size="sm" c="dimmed">
        {t("entityVersions.field.empty")}
      </Text>
    );
  }
  return (
    <Text size="sm" style={VERBATIM}>
      {String(value)}
    </Text>
  );
}

/** A stored text or JSON value in a named, keyboard-scrollable block — plain text, never rendered as Markdown. */
export function TextBlock({ text, label }: { text: string; label: string }) {
  return (
    <Box role="group" aria-label={label} tabIndex={0} style={BLOCK_STYLE}>
      <Text component="pre" size="xs" m={0} style={{ whiteSpace: "pre-wrap", fontFamily: "inherit", ...WRAP }}>
        {text}
      </Text>
    </Box>
  );
}

export function ListValue({ entries, side }: { entries: ListEntry[]; side: "older" | "newer" | "same" }) {
  const { t } = useTranslation();
  if (entries.length === 0) {
    return (
      <Text size="sm" c="dimmed">
        {t("entityVersions.field.emptyList")}
      </Text>
    );
  }
  return (
    <Stack gap={2}>
      {entries.map((entry, index) => {
        const mark = side === "older" ? "−" : "+";
        const word = side === "older" ? t("entityVersions.field.listRemoved") : t("entityVersions.field.listAdded");
        return (
          <Text
            key={index}
            size="sm"
            style={{
              ...VERBATIM,
              ...(entry.marked
                ? {
                    backgroundColor: `var(--mantine-color-${side === "older" ? "red" : "teal"}-light)`,
                    color: `var(--mantine-color-${side === "older" ? "red" : "teal"}-light-color)`,
                  }
                : {}),
            }}
          >
            {entry.marked && (
              <>
                <span aria-hidden="true">{mark} </span>
                <VisuallyHidden>{word}: </VisuallyHidden>
              </>
            )}
            {entry.value === "" ? (
              <Text span size="sm" c="dimmed">
                {t("entityVersions.field.empty")}
              </Text>
            ) : typeof entry.value === "boolean" ? (
              entry.value ? t("entities.field.true") : t("entities.field.false")
            ) : (
              String(entry.value)
            )}
          </Text>
        );
      })}
    </Stack>
  );
}

/** A dash on screen, "Not set" for a screen reader. */
const NOT_SET = (label: string) => (
  <Text size="sm" c="dimmed">
    <span aria-hidden="true">—</span>
    <VisuallyHidden>{label}</VisuallyHidden>
  </Text>
);

type Cells = { older: ReactNode; newer: ReactNode } | { both: ReactNode };

/** The value cells of one row, from its status and presentation. */
function useCells(field: FieldDiff, label: string, older: number | null, newer: number): Cells {
  const { t } = useTranslation();
  const dash = NOT_SET(t("entityVersions.field.notSet"));
  const p: FieldPresentation = field.presentation;
  const blockLabel = (version: number) => t("entityVersions.field.valueLabel", { field: label, version });
  const fallbackLabels = {
    tooLarge: t("entityVersions.field.tooLarge"),
    stored: t("entityVersions.comparison.jsonOldLabel", { version: older ?? newer }),
    replacement: t("entityVersions.comparison.jsonNewLabel", { version: newer }),
  };

  if (field.status === "changed" && (p.kind === "text" || p.kind === "json") && p.diff) {
    return {
      both: (
        <YamlDiffView
          diff={p.diff}
          label={t("entityVersions.field.diffLabel", { field: label, older: older ?? newer, newer })}
          fallbackLabels={fallbackLabels}
        />
      ),
    };
  }
  if (field.status === "unchanged") {
    switch (p.kind) {
      case "scalar":
        return { both: p.after === undefined ? dash : <ScalarValue value={p.after} /> };
      case "list":
        return { both: <ListValue entries={p.after ?? []} side="same" /> };
      default:
        return { both: p.after === undefined ? dash : <TextBlock text={p.after} label={blockLabel(newer)} /> };
    }
  }
  const sideCell = (version: number, which: "before" | "after"): ReactNode => {
    switch (p.kind) {
      case "scalar": {
        const value = p[which];
        return value === undefined ? dash : <ScalarValue value={value} />;
      }
      case "list": {
        const entries = p[which];
        return entries === undefined ? dash : <ListValue entries={entries} side={which === "before" ? "older" : "newer"} />;
      }
      default: {
        const text = p[which];
        return text === undefined ? dash : <TextBlock text={text} label={blockLabel(version)} />;
      }
    }
  };
  return { older: sideCell(older ?? newer, "before"), newer: sideCell(newer, "after") };
}

function FieldRow({
  field,
  blueprint,
  older,
  newer,
  single,
  historyTo,
}: {
  field: FieldDiff;
  blueprint: Blueprint;
  older: number | null;
  newer: number;
  single: boolean;
  historyTo?: (path: string) => string;
}) {
  const { t } = useTranslation();
  const label = fieldLabel(field.path, blueprint, t);
  const cells = useCells(field, label, older, newer);
  const reorder = field.presentation.kind === "list" && field.status === "changed" && field.presentation.reorderOnly;
  const note = field.reshaped
    ? t("entityVersions.field.reshaped")
    : field.whitespaceOnly
      ? t("entityVersions.field.whitespaceOnly")
      : reorder
        ? t("entityVersions.field.reorder")
        : null;
  const historyLink = historyTo ? (
    <Anchor
      component={RouterLink}
      to={historyTo(field.path)}
      // The click moves focus to the Field history heading, every time (the address may already name that field).
      state={FIELD_HISTORY_FOCUS}
      size="xs"
      aria-label={t("entityVersions.fieldHistory.openAria", { field: label })}
    >
      {t("entityVersions.fieldHistory.open")}
    </Anchor>
  ) : null;
  return (
    <Table.Tr>
      <Table.Th scope="row" style={{ verticalAlign: "top", ...WRAP }}>
        <Text size="sm" fw={500} style={WRAP}>
          {label}
        </Text>
        {!field.declared && (
          <Text size="xs" c="dimmed" fw={400}>
            {t("entities.view.unknownProperty")}
          </Text>
        )}
      </Table.Th>
      {!single && (
        <Table.Td style={{ verticalAlign: "top" }}>
          <Badge variant="light" color={STATUS_COLORS[field.status]}>
            {t(STATUS_KEYS[field.status])}
          </Badge>
          {note && (
            <Text size="xs" c="dimmed" mt={4}>
              {note}
            </Text>
          )}
          {historyLink && <Box mt={4}>{historyLink}</Box>}
        </Table.Td>
      )}
      {"both" in cells ? (
        <Table.Td colSpan={single ? 1 : 2} style={{ verticalAlign: "top" }}>
          {cells.both}
          {single && historyLink && <Box mt={4}>{historyLink}</Box>}
        </Table.Td>
      ) : (
        <>
          <Table.Td style={{ verticalAlign: "top" }}>{cells.older}</Table.Td>
          <Table.Td style={{ verticalAlign: "top" }}>{cells.newer}</Table.Td>
        </>
      )}
    </Table.Tr>
  );
}

/**
 * The comparison's field tables. With an `older` version the columns are Field | Status | older |
 * newer; without one (the oldest stored version, or an entity with a single version) the page shows
 * that version's own content in one value column and no status. Unchanged fields appear only when
 * `showUnchanged` — or is the pinned field.
 */
export default function EntityVersionFieldDiff({
  fields,
  blueprint,
  older,
  newer,
  showUnchanged,
  historyTo,
  pinnedPath,
  columnLabels,
}: {
  fields: FieldDiff[];
  blueprint: Blueprint;
  older: number | null;
  newer: number;
  showUnchanged: boolean;
  /** 2.71.0: the field the address's field history names — its row is shown even when unchanged, so a link to the comparison lands on it. */
  pinnedPath?: string | null;
  /** 2.71.0: the address of a field's history; absent = no "History of this field" link on the rows. */
  historyTo?: (path: string) => string;
  /** 2.78.0: the two value columns' headers when the pair is not an older and a newer version (the restore: now and after). */
  columnLabels?: { older: string; newer: string };
}) {
  const { t } = useTranslation();
  const single = older === null;
  return (
    <Stack gap="lg">
      {GROUP_ORDER.map((group) => {
        const rows = fields.filter((f) => f.group === group && (single || showUnchanged || f.status !== "unchanged" || f.path === pinnedPath));
        if (rows.length === 0) return null;
        const groupName = t(GROUP_KEYS[group]);
        const tableLabel = single
          ? t("entityVersions.field.singleTableLabel", { group: groupName, version: newer })
          : t("entityVersions.field.tableLabel", { group: groupName, older, newer });
        return (
          <Stack key={group} gap="xs">
            <Title order={4}>{groupName}</Title>
            <Table.ScrollContainer minWidth={single ? 420 : 640}>
              <DataTable label={tableLabel} layout="fixed" verticalSpacing="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col" w={single ? "30%" : "22%"}>
                      {t("entityVersions.field.column.field")}
                    </Table.Th>
                    {single ? (
                      <Table.Th scope="col">{t("entityVersions.field.column.value")}</Table.Th>
                    ) : (
                      <>
                        <Table.Th scope="col" w={150}>
                          {t("entityVersions.field.column.status")}
                        </Table.Th>
                        <Table.Th scope="col">{columnLabels?.older ?? t("entityVersions.field.column.older", { version: older })}</Table.Th>
                        <Table.Th scope="col">{columnLabels?.newer ?? t("entityVersions.field.column.newer", { version: newer })}</Table.Th>
                      </>
                    )}
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {rows.map((field) => (
                    <FieldRow key={field.path} field={field} blueprint={blueprint} older={older} newer={newer} single={single} historyTo={historyTo} />
                  ))}
                </Table.Tbody>
              </DataTable>
            </Table.ScrollContainer>
          </Stack>
        );
      })}
    </Stack>
  );
}
