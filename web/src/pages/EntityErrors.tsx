import { useMemo } from "react";
import { useTranslation } from "react-i18next";
import DataTable from "../components/DataTable";
import { Link as RouterLink, useNavigate } from "react-router-dom";
import { Alert, Anchor, Badge, Button, Group, Stack, Table, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconListCheck } from "@tabler/icons-react";
import {
  getEntityErrors,
  type BlueprintErrorRow,
  type EntityErrorRow,
  type EntityFinding,
  type MappingErrorRow,
  type RuleErrorRow,
  type SavedQueryErrorRow,
  type SharedRepositoryRef,
} from "../api/entities";
import type { EntityReviewStatus } from "../api/entityReview";
import { getUserId, isAdmin } from "../api/session";
import AdrLink from "../components/AdrLink";
import BlueprintPills from "../components/BlueprintPills";
import EmptyState from "../components/EmptyState";
import EntityRefLink from "../components/EntityRefLink";
import EntityErrorsSummaryStrip from "../components/EntityErrorsSummaryStrip";
import EntityGraphFilterControls from "../components/EntityGraphFilterControls";
import FilterPanel from "../components/FilterPanel";
import PageHeader from "../components/PageHeader";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import TableLoadingRow from "../components/TableLoadingRow";
import VirtualSpacerRow from "../components/VirtualSpacerRow";
import VirtualTableFrame from "../components/VirtualTableFrame";
import { useBlueprints } from "../hooks/useBlueprints";
import { useConformanceEnabled } from "../hooks/useConformanceEnabled";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useEntityGraphFilterState } from "../hooks/useEntityGraphFilterState";
import { useEntityQuery } from "../hooks/useEntityQuery";
import { useEntityQueryStoredState } from "../hooks/useEntityQueryStoredState";
import { useEntityErrorClasses } from "../hooks/useEntityErrorClasses";
import { useVirtualRows } from "../hooks/useVirtualRows";
import { editBlueprintPath } from "../utils/blueprintLinks";
import { scopeHealthText } from "../utils/conformance";
import { conformanceRulePath } from "../utils/conformanceLinks";
import { editConversionMappingPath } from "../utils/conversionLinks";
import { classOfEntityCode, colorOfEntityClass } from "../utils/entityErrorClasses";
import { editEntityPath, entityGraphPath } from "../utils/entityLinks";
import { loadErrorMessage } from "../utils/saveError";
import { blueprintTierLookup } from "../utils/tiers";

const COLUMN_COUNT = 4;
// `blueprint` is an any-of filter, while an empty array means "no filter". `!` cannot be a
// blueprint identifier, so it asks the server for no entity/blueprint rows while preserving
// the saved-query diagnostics that deliberately ignore these filters.
const NO_BLUEPRINTS_FILTER = ["!"] as const;

/** What a windowed row needs to measure itself (see useVirtualRows); both absent when every row renders. */
interface MeasureProps {
  measureRef: ((node: Element | null) => void) | undefined;
  index: number;
}

/** The row kinds, concatenated into ONE indexed list (entities, blueprints, saved queries, mappings, rules) so it can be windowed. */
type ErrorTableRow =
  | { type: "entity"; key: string; row: EntityErrorRow }
  | { type: "blueprint"; key: string; row: BlueprintErrorRow }
  | { type: "savedQuery"; key: string; row: SavedQueryErrorRow }
  | { type: "mapping"; key: string; row: MappingErrorRow }
  | { type: "rule"; key: string; row: RuleErrorRow };

/**
 * The Port-world Errors report at /ontology/errors (v2.5.0) — `pages/Errors.tsx`'s twin one
 * level over: a workspace-wide sweep over the active entity/blueprint/saved-query registries
 * (`GET /api/v1/entities/errors`) instead of the catalog's stored files. Five classes in ONE
 * table: stale entities (the same `EntityFindingCode`s a strict save already enforces),
 * unresolved ownership, computed-property health (both report-only, always on a BLUEPRINT
 * row), broken saved queries (the caller's own + everyone's PUBLIC, re-parsed against the
 * CURRENT active blueprints/hierarchies), and missing source references (2.9.1, report-only;
 * since 2.10.0 on either an ENTITY or a BLUEPRINT row — gray, an optional reference's absence
 * rather than a defect), and stored Backstage <-> Port conversion mappings that went
 * stale (blocking findings) or drifted from the registries (report-only drift), and (2.39.0, only
 * while ADR conformance is on) ADR rules whose scope carries a health code, each linking to the
 * rule's Conformance page — both never narrowed by the filters either. Two classes exist only while ADR conformance is on: `rules`
 * and (2.68.0) `repository`, the entity finding `REPOSITORY_SHARED` — their chips are hidden otherwise
 * (`EntityErrorsSummaryStrip`). The shown classes are stored (`useEntityErrorClasses`), and a class the stored list did not know yet is
 * shown. `blueprint`/`q`/`team` narrow which entity AND
 * blueprint rows are REPORTED — reference resolution stays workspace-wide, so narrowing never
 * manufactures a finding a wider view wouldn't also show (the catalog Errors report's own
 * REPORTED-vs-SHOWN asymmetry); saved queries are never narrowed by these filters. The
 * error-class chips in the summary strip filter the fetched findings/diagnostics client-side.
 */
export default function EntityErrors() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { blueprints, loading: blueprintsLoading } = useBlueprints();
  const activeBlueprints = useMemo(() => blueprints.map((b) => b.identifier), [blueprints]);
  const tierOf = useMemo(() => blueprintTierLookup(blueprints), [blueprints]);
  const filters = useEntityGraphFilterState("entityErrors", activeBlueprints, blueprintsLoading, tierOf, { review: true });
  const [classes, setClasses] = useEntityErrorClasses();
  const query = useEntityQuery();
  // Rule rows (and the chip beside them) exist only while the status probe says ADR conformance is on.
  const conformanceEnabled = useConformanceEnabled();
  // The review overlay (2.74.0): ONE request for the page, read by entity id in the entity rows.
  const { statusOf } = useEntityReviewStatus();
  const [, setPickedQuery] = useEntityQueryStoredState<string | null>(
    "picked",
    null,
    (v) => v === null || typeof v === "string",
  );

  const noBlueprints = filters.noBlueprints;
  const reportFilters = noBlueprints ? { ...filters.values, blueprints: NO_BLUEPRINTS_FILTER } : filters.values;
  const { data, isPending, isError, error } = useQuery({
    queryKey: ["entities", "errors", reportFilters],
    queryFn: () => getEntityErrors(reportFilters),
    placeholderData: keepPreviousData,
    enabled: filters.ready,
  });

  const report = data && noBlueprints
    ? { ...data, entities: [], blueprints: [], checkedEntities: 0, checkedBlueprints: 0 }
    : data;

  const classFilter = new Set(classes);
  const entityRows = (report?.entities ?? [])
    .map((row) => ({ ...row, findings: row.findings.filter((f) => classFilter.has(classOfEntityCode(f.code))) }))
    .filter((row) => row.findings.length > 0);
  const blueprintRows = (report?.blueprints ?? [])
    .map((row) => ({ ...row, findings: row.findings.filter((f) => classFilter.has(classOfEntityCode(f.code))) }))
    .filter((row) => row.findings.length > 0);
  const savedQueryRows = classFilter.has("queries")
    ? (report?.savedQueries ?? []).filter((row) => row.diagnostics.length > 0)
    : [];
  const mappingRows = classFilter.has("mappings")
    ? (report?.mappings ?? []).filter((row) => row.findings.length + row.drift.length > 0)
    : [];
  const ruleRows = conformanceEnabled && classFilter.has("rules") ? (report?.rules ?? []) : [];
  const shownErrors =
    entityRows.reduce((sum, row) => sum + row.findings.length, 0) +
    blueprintRows.reduce((sum, row) => sum + row.findings.length, 0) +
    savedQueryRows.reduce((sum, row) => sum + row.diagnostics.length, 0) +
    mappingRows.reduce((sum, row) => sum + row.findings.length + row.drift.length, 0) +
    ruleRows.length;
  const tableRows: ErrorTableRow[] = [
    ...entityRows.map((row): ErrorTableRow => ({ type: "entity", key: `entity-${row.id}`, row })),
    ...blueprintRows.map((row): ErrorTableRow => ({ type: "blueprint", key: `blueprint-${row.id}`, row })),
    ...savedQueryRows.map((row): ErrorTableRow => ({ type: "savedQuery", key: `savedQuery-${row.id}`, row })),
    ...mappingRows.map((row): ErrorTableRow => ({ type: "mapping", key: `mapping-${row.id}`, row })),
    ...ruleRows.map((row): ErrorTableRow => ({ type: "rule", key: `rule-${row.key}`, row })),
  ];
  const rowCount = tableRows.length;
  // Above the virtualization threshold only the rows in view are mounted (see useVirtualRows);
  // below it every row renders and the table is exactly the plain one.
  const { attachList, measureRow, enabled: virtualized, items, paddingTop, paddingBottom } =
    useVirtualRows<HTMLTableSectionElement>(rowCount, (index) => tableRows[index]?.key ?? `#${index}`, 72);
  // A fixed layout keeps the columns from reflowing as different rows mount.
  const fixedWidth = (width: string) => (virtualized ? { width } : undefined);

  function openInGraph(row: SavedQueryErrorRow) {
    setPickedQuery(String(row.id));
    query.runText(row.query);
    navigate(entityGraphPath);
  }

  return (
    <Stack gap="md">
      <PageHeader
        title={t("entityErrors.title")}
        toolbar={
          <>
            <FilterPanel
              activeFilterCount={filters.activeFilterCount}
              storageKey="entityErrors"
              trailing={
                <BlueprintPills
                  active={filters.blueprintPills.active}
                  hidden={filters.blueprintPills.hidden}
                  onChange={filters.blueprintPills.setHidden}
                  tierOf={filters.blueprintPills.tierOf}
                  focus={filters.blueprintPills.focus}
                />
              }
            >
              <EntityGraphFilterControls controls={filters.controls} />
            </FilterPanel>
            <Group gap="sm" wrap="wrap" align="center">
              <EntityErrorsSummaryStrip
                report={report}
                classes={classes}
                setClasses={setClasses}
                shownErrors={shownErrors}
              />
            </Group>
          </>
        }
      />

      {isError && (
        <Alert color="red" variant="light" title={t("entityErrors.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <VirtualTableFrame virtualized={virtualized} minWidth={860}>
        <DataTable
          label={t("entityErrors.title")}
          stickyHeader={virtualized}
          aria-rowcount={virtualized ? rowCount + 1 : undefined}
          stickyHeaderOffset={48}
          layout={virtualized ? "fixed" : undefined}
          miw={virtualized ? 860 : undefined}
        >
          <Table.Thead>
            <Table.Tr aria-rowindex={virtualized ? 1 : undefined}>
              <Table.Th style={fixedWidth("30%")}>{t("entityErrors.field.subject")}</Table.Th>
              <Table.Th style={fixedWidth("16%")}>{t("entityErrors.field.blueprint")}</Table.Th>
              <Table.Th style={fixedWidth("14%")}>{t("entityErrors.field.team")}</Table.Th>
              <Table.Th>{t("entityErrors.field.findings")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody ref={attachList}>
            {isPending && !data ? (
              <TableLoadingRow colSpan={COLUMN_COUNT} />
            ) : rowCount > 0 ? (
              <>
                {paddingTop > 0 && <VirtualSpacerRow height={paddingTop} colSpan={COLUMN_COUNT} />}
                {items.map(({ index }) => {
                  const entry = tableRows[index];
                  const measure = { measureRef: measureRow, index };
                  switch (entry.type) {
                    case "entity":
                      return <EntityRow key={entry.key} row={entry.row} statusOf={statusOf} {...measure} />;
                    case "blueprint":
                      return <BlueprintRow key={entry.key} row={entry.row} {...measure} />;
                    case "savedQuery":
                      return <SavedQueryRow key={entry.key} row={entry.row} onOpenInGraph={openInGraph} {...measure} />;
                    case "mapping":
                      return <MappingRow key={entry.key} row={entry.row} {...measure} />;
                    case "rule":
                      return <RuleRow key={entry.key} row={entry.row} {...measure} />;
                  }
                })}
                {paddingBottom > 0 && <VirtualSpacerRow height={paddingBottom} colSpan={COLUMN_COUNT} />}
              </>
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={COLUMN_COUNT}>
                  <EmptyState icon={IconListCheck} label={t("entityErrors.noFindings")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </VirtualTableFrame>
    </Stack>
  );
}

/**
 * The structured form of a `REPOSITORY_SHARED` finding (2.68.0): the address and the other holders, each a link to its entity page,
 * then "and N more" — read from the row's `sharedRepository` member, never parsed out of the finding's English message. Every part
 * wraps (`overflowWrap: anywhere`), so a long address never widens the table, and it sits in the row's flow, so the virtualized row
 * is measured with it.
 */
function SharedRepositoryDetail({ value }: { value: SharedRepositoryRef }) {
  const { t } = useTranslation();
  return (
    <Stack gap={2} data-testid="shared-repository" style={{ minWidth: 0 }}>
      <Text size="xs" style={{ overflowWrap: "anywhere" }}>
        <Text span size="xs" c="dimmed">
          {t("entityErrors.sharedRepository.address")}:{" "}
        </Text>
        <Text span size="xs" ff="monospace">
          {value.repository}
        </Text>
      </Text>
      <Group gap={6} align="baseline">
        <Text size="xs" c="dimmed">
          {t("entityErrors.sharedRepository.others")}:
        </Text>
        {value.others.map((other) => (
          <Group key={other.id} gap={0} wrap="wrap" style={{ minWidth: 0 }}>
            <Text size="xs" c="dimmed" ff="monospace" style={{ overflowWrap: "anywhere" }}>
              {other.blueprint}/
            </Text>
            <EntityRefLink blueprint={other.blueprint} identifier={other.identifier} size="xs" />
          </Group>
        ))}
        {value.more > 0 && (
          <Text size="xs" c="dimmed">
            {t("entityErrors.sharedRepository.more", { count: value.more })}
          </Text>
        )}
      </Group>
    </Stack>
  );
}

function FindingsList({
  findings,
  sharedRepository,
}: {
  findings: readonly EntityFinding[];
  /** The entity row's structured shared address, shown under its `REPOSITORY_SHARED` finding. */
  sharedRepository?: SharedRepositoryRef;
}) {
  const { t } = useTranslation();
  return (
    <Stack gap={4}>
      {findings.map((f, index) => (
        <Stack gap={2} key={`${f.field}-${f.code}-${index}`}>
          <Group gap={6} wrap="nowrap" align="flex-start">
            <Badge
              variant="light"
              size="xs"
              color={colorOfEntityClass(classOfEntityCode(f.code))}
              title={f.message}
              style={{ flexShrink: 0 }}
            >
              {t(`entityErrors.code.${f.code}`)}
            </Badge>
            <Text size="xs" c="dimmed" style={{ flexShrink: 0 }}>
              {f.field}
            </Text>
            <Text size="xs">{t(`entityErrors.explain.${f.code}`)}</Text>
          </Group>
          {f.code === "REPOSITORY_SHARED" && sharedRepository && <SharedRepositoryDetail value={sharedRepository} />}
        </Stack>
      ))}
    </Stack>
  );
}

function EntityRow({
  row,
  statusOf,
  measureRef,
  index,
}: {
  row: EntityErrorRow;
  /** The review overlay's lookup (2.74.0), read by entity id. */
  statusOf: (id: number) => EntityReviewStatus | undefined;
} & MeasureProps) {
  const { t } = useTranslation();
  return (
    <Table.Tr ref={measureRef} data-index={measureRef ? index : undefined} aria-rowindex={measureRef ? index + 2 : undefined}>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Group gap={6} wrap="nowrap">
          <Anchor
            component={RouterLink}
            to={editEntityPath(row.id)}
            size="sm"
            ff="monospace"
            aria-label={t("common.action.editAria", { name: row.identifier })}
          >
            {row.identifier}
          </Anchor>
          <ReviewStatusIcon status={statusOf(row.id)} />
          <Badge variant="outline" color="gray" size="sm">
            {t("entityErrors.subject.entity")}
          </Badge>
        </Group>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text size="sm">{row.blueprintTitle}</Text>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        {row.team.length > 0 ? (
          <Group gap={4}>
            {row.team.map((value) => (
              <Badge key={value} variant="light" color="gray">
                {value}
              </Badge>
            ))}
          </Group>
        ) : (
          <Text c="dimmed">—</Text>
        )}
      </Table.Td>
      <Table.Td>
        <FindingsList findings={row.findings} sharedRepository={row.sharedRepository} />
      </Table.Td>
    </Table.Tr>
  );
}

function BlueprintRow({ row, measureRef, index }: { row: BlueprintErrorRow } & MeasureProps) {
  const { t } = useTranslation();
  return (
    <Table.Tr ref={measureRef} data-index={measureRef ? index : undefined} aria-rowindex={measureRef ? index + 2 : undefined}>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Group gap={6} wrap="nowrap">
          {isAdmin() ? (
            <Anchor
              component={RouterLink}
              to={editBlueprintPath(row.id)}
              size="sm"
              ff="monospace"
              aria-label={t("common.action.editAria", { name: row.identifier })}
            >
              {row.identifier}
            </Anchor>
          ) : (
            <Text size="sm" ff="monospace">
              {row.identifier}
            </Text>
          )}
          <Badge variant="outline" color="gray" size="sm">
            {t("entityErrors.subject.blueprint")}
          </Badge>
        </Group>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text size="sm">{row.title}</Text>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text c="dimmed">—</Text>
      </Table.Td>
      <Table.Td>
        <FindingsList findings={row.findings} />
      </Table.Td>
    </Table.Tr>
  );
}

function SavedQueryRow({
  row,
  onOpenInGraph,
  measureRef,
  index,
}: {
  row: SavedQueryErrorRow;
  onOpenInGraph: (row: SavedQueryErrorRow) => void;
} & MeasureProps) {
  const { t } = useTranslation();
  const mine = row.createdBy === getUserId();
  return (
    <Table.Tr ref={measureRef} data-index={measureRef ? index : undefined} aria-rowindex={measureRef ? index + 2 : undefined}>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Group gap={6} wrap="nowrap">
          <Text size="sm">{row.name}</Text>
          <Badge variant="outline" color="gray" size="sm">
            {t("entityErrors.subject.savedQuery")}
          </Badge>
          {row.check && (
            <Badge variant="light" color="violet" size="sm">
              {t("entityErrors.subject.check")}
            </Badge>
          )}
          {mine && (
            <Badge variant="light" color="teal" size="sm">
              {t("entityErrors.yours")}
            </Badge>
          )}
        </Group>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Badge variant="light" color="gray" size="sm">
          {row.visibility === "PRIVATE"
            ? t("entityQueries.visibility.private")
            : t("entityQueries.visibility.public")}
        </Badge>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text c="dimmed">—</Text>
      </Table.Td>
      <Table.Td>
        <Stack gap={4} align="flex-start">
          {row.diagnostics.map((d, index) => (
            <Group gap={6} wrap="nowrap" key={`${d.code}-${index}`} align="flex-start">
              <Badge variant="light" size="xs" color="orange" title={d.message} style={{ flexShrink: 0 }}>
                {t(`entityErrors.code.${d.code}`)}
              </Badge>
              <Text size="xs">{t(`entityErrors.explain.${d.code}`)}</Text>
              {d.line != null && d.column != null && (
                <Text size="xs" c="dimmed" style={{ flexShrink: 0 }}>
                  {t("entityQuery.position", { line: d.line, column: d.column })}
                </Text>
              )}
              {d.suggestion && (
                <Text size="xs" c="dimmed" style={{ flexShrink: 0 }}>
                  {t("entityQuery.didYouMean", { name: d.suggestion })}
                </Text>
              )}
            </Group>
          ))}
          <Button variant="subtle" size="xs" px={0} onClick={() => onOpenInGraph(row)}>
            {t("entityErrors.openInGraph")}
          </Button>
        </Stack>
      </Table.Td>
    </Table.Tr>
  );
}

/**
 * A stored conversion mapping flagged by the report: its recomputed blocking findings
 * (red — HARD on the mapping's next save) and its report-only drift (orange), each with the JSON
 * pointer into the mapping document. An ADMIN's row name links to the mapping's editor (the only
 * role that can fix it); everyone else reads it as plain text.
 */
function MappingRow({ row, measureRef, index }: { row: MappingErrorRow } & MeasureProps) {
  const { t } = useTranslation();
  const entries = [
    ...row.findings.map((f) => ({ ...f, color: "red", kind: "finding" as const })),
    ...row.drift.map((d) => ({ ...d, color: "orange", kind: "drift" as const })),
  ];
  return (
    <Table.Tr ref={measureRef} data-index={measureRef ? index : undefined} aria-rowindex={measureRef ? index + 2 : undefined}>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Group gap={6} wrap="nowrap">
          {isAdmin() ? (
            <Anchor
              component={RouterLink}
              to={editConversionMappingPath(row.id)}
              size="sm"
              aria-label={t("common.action.editAria", { name: row.name })}
            >
              {row.name}
            </Anchor>
          ) : (
            <Text size="sm">{row.name}</Text>
          )}
          <Badge variant="outline" color="gray" size="sm">
            {t("entityErrors.subject.mapping")}
          </Badge>
        </Group>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text c="dimmed">—</Text>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text c="dimmed">—</Text>
      </Table.Td>
      <Table.Td>
        <Stack gap={4}>
          {entries.map((entry, i) => (
            <Group gap={6} wrap="nowrap" key={`${entry.kind}-${entry.code}-${entry.path}-${i}`} align="flex-start">
              <Badge variant="light" size="xs" color={entry.color} title={entry.message} style={{ flexShrink: 0 }}>
                {t(`entityErrors.mapping.code.${entry.code}`)}
              </Badge>
              <Text size="xs" c="dimmed" style={{ flexShrink: 0 }}>
                {t(`entityErrors.mapping.${entry.kind}`)}
              </Text>
              <Text size="xs" c="dimmed" ff="monospace" style={{ flexShrink: 0 }}>
                {entry.path || "/"}
              </Text>
              <Text size="xs">{t(`entityErrors.mapping.explain.${entry.code}`)}</Text>
            </Group>
          ))}
        </Stack>
      </Table.Td>
    </Table.Tr>
  );
}

/**
 * An ADR rule whose scope carries a health code (2.39.0, report-only, orange): the key links to
 * the rule's Conformance page, the name sits in the blueprint column, and the finding is the
 * localized code with its explanation and the link out to the ADR. The rule's own strings are
 * rendered as plain text.
 */
function RuleRow({ row, measureRef, index }: { row: RuleErrorRow } & MeasureProps) {
  const { t } = useTranslation();
  const { label, explain } = scopeHealthText(row.scopeHealth, t);
  return (
    <Table.Tr ref={measureRef} data-index={measureRef ? index : undefined} aria-rowindex={measureRef ? index + 2 : undefined}>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Group gap={6} wrap="nowrap">
          <Anchor component={RouterLink} to={conformanceRulePath(row.key)} size="sm" ff="monospace">
            {row.key}
          </Anchor>
          <Badge variant="outline" color="gray" size="sm">
            {t("entityErrors.subject.rule")}
          </Badge>
        </Group>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text size="sm">{row.name}</Text>
      </Table.Td>
      <Table.Td style={{ verticalAlign: "top" }}>
        <Text c="dimmed">—</Text>
      </Table.Td>
      <Table.Td>
        <Group gap={6} wrap="nowrap" align="flex-start">
          <Badge variant="light" size="xs" color="orange" style={{ flexShrink: 0 }}>
            {label}
          </Badge>
          {explain && <Text size="xs">{explain}</Text>}
          <AdrLink url={row.url} adrKey={row.key} />
        </Group>
      </Table.Td>
    </Table.Tr>
  );
}
