import { useState, type MouseEvent } from "react";
import { Alert, Anchor, Badge, Button, Group, Paper, Radio, Select, Stack, Table, Text, Title } from "@mantine/core";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconShieldCheck } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useParams } from "react-router-dom";
import {
  cancelConformanceRevisionReset,
  getConformanceRevisionReset,
  getConformanceRule,
  getConformanceSummary,
  listConformanceRecords,
  resetConformanceRevision,
  type ConformanceRecordStatus,
  type ConformanceRevisionFloor,
  type ConformanceRevisionReset,
} from "../api/conformance";
import { ApiError } from "../api/http";
import { isAdmin } from "../api/session";
import AdrLink from "../components/AdrLink";
import ConfirmActionModal from "../components/ConfirmActionModal";
import ConformanceReviewCell from "../components/ConformanceReviewCell";
import ConformanceStatusBadge from "../components/ConformanceStatusBadge";
import ConformanceWaiverNote from "../components/ConformanceWaiverNote";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import Fact from "../components/Fact";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import ScopeHealthBadge from "../components/ScopeHealthBadge";
import TableLoadingRow from "../components/TableLoadingRow";
import { useEntityQuery } from "../hooks/useEntityQuery";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { CONFORMANCE_STATUSES, scopeHealthText, STATUS_COLORS, STATUS_LABEL_KEYS, tileColor } from "../utils/conformance";
import { conformancePath, conformanceRulePath } from "../utils/conformanceLinks";
import { entityGraphPath, entityViewPath } from "../utils/entityLinks";
import { ruleScopeQuery, ruleViolationsQuery } from "../utils/queryTemplates";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const RECORD_COLUMN_COUNT = 7;
// Literal keys (not a template string) so `unusedKeys.test.ts` sees every one of them used.
const FLOORS: readonly { value: ConformanceRevisionFloor; label: ParseKeys; hint: ParseKeys }[] = [
  { value: "BOTH", label: "conformance.reset.floor.BOTH.label", hint: "conformance.reset.floor.BOTH.hint" },
  { value: "RULE", label: "conformance.reset.floor.RULE.label", hint: "conformance.reset.floor.RULE.hint" },
  { value: "WAIVERS", label: "conformance.reset.floor.WAIVERS.label", hint: "conformance.reset.floor.WAIVERS.hint" },
];
const revisionResetKey = (ruleKey: string) => ["conformance", "revisionReset", ruleKey];
const INITIAL_PAGE_SIZE = 20;

/**
 * One rule's drill-down (`/ontology/conformance/:key`): the rule's header (ADR link, status
 * token, scope health, mode, comply-by, successor), the summary (the seven status counts, the
 * undetermined count and a per-team breakdown) and the paged records of the entities currently
 * in its scope, filterable by status and team. Read-only; every string from the rule (name, url,
 * team names) is rendered as text through React, the url only as an anchor's href. The Review
 * column (2.40.0) shows a MANUAL record's newest attestation and due text; attesting itself
 * happens in the entity editor, never here. Since 2.42.0 the header counts the rule's overrides, the records table has a
 * Mode column (a record's mode is the one in force for ITS entity, which an override may change), an exempt record
 * carries its waiver note, and two links ("In scope", "Violations") run the matching `$rules` / `$violations` query in the
 * Entity graph through the shared query bar.
 */
export default function ConformanceRule() {
  const { key = "" } = useParams<{ key: string }>();
  // Keyed on the param, so a move between two rules (the "Superseded by" link) resets the filters,
  // the page and the page size instead of showing the old rule's rows under the new header.
  return <ConformanceRuleView key={key} ruleKey={key} />;
}

function ConformanceRuleView({ ruleKey: key }: { ruleKey: string }) {
  const { t, i18n } = useTranslation();
  const [status, setStatus] = useState<ConformanceRecordStatus | null>(null);
  const [team, setTeam] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(INITIAL_PAGE_SIZE);
  const query = useEntityQuery();
  // The review overlay (2.74.0): ONE request for the page, read by entity id in the records table.
  const { statusOf } = useEntityReviewStatus();

  const rule = useQuery({
    queryKey: ["conformance", "rule", key],
    queryFn: () => getConformanceRule(key),
    retry: false,
  });
  const summary = useQuery({
    queryKey: ["conformance", "summary", key],
    queryFn: () => getConformanceSummary(key),
    retry: false,
  });
  const records = useQuery({
    queryKey: ["conformance", "records", key, status, team, page, pageSize],
    queryFn: () => listConformanceRecords(key, { status: status ?? undefined, team: team ?? undefined, page, pageSize }),
    placeholderData: keepPreviousData,
    retry: false,
  });

  const back = { to: conformancePath, label: t("conformance.backToList") };
  if (rule.isError) {
    const gone = rule.error instanceof ApiError && rule.error.status === 404;
    return (
      <Stack gap="md">
        <PageHeader title={key} backTo={back} />
        <Alert color={gone ? "gray" : "red"} variant="light">
          {gone ? t("conformance.rule.notFound") : loadErrorMessage(rule.error, t)}
        </Alert>
      </Stack>
    );
  }
  if (!rule.data) {
    return (
      <Stack gap="md">
        <PageHeader title={key} backTo={back} />
        <LoadingBlock />
      </Stack>
    );
  }

  const { data: ruleData } = rule;
  const { complyBy } = ruleData.enforcement;
  const teamOptions = (summary.data?.byTeam ?? [])
    .filter((entry) => entry.team !== null)
    .map((entry) => ({ value: entry.team as string, label: entry.team as string }));

  const runScope = () => query.runText(ruleScopeQuery(ruleData.key));
  const runViolations = () => query.runText(ruleViolationsQuery(ruleData.key));

  return (
    <Stack gap="md">
      <PageHeader
        title={ruleData.key}
        description={ruleData.name}
        backTo={back}
        actions={
          <>
            {/* Only an ACTIVE rule has records, so only then does either query show anything. The link runs the query in the
                shared bar BEFORE the navigation; the Entity graph reads the bar's stored state when it mounts. */}
            {ruleData.status === "ACTIVE" && (
              <Group gap="md" wrap="nowrap" role="group" aria-label={t("conformance.rule.graph.label")}>
                <Anchor
                  component={RouterLink}
                  to={entityGraphPath}
                  size="sm"
                  aria-label={t("conformance.rule.graph.inScopeAria", { key: ruleData.key })}
                  onClick={runScope}
                  onAuxClick={middleClick(runScope)}
                >
                  {t("conformance.rule.graph.inScope")}
                </Anchor>
                <Anchor
                  component={RouterLink}
                  to={entityGraphPath}
                  size="sm"
                  aria-label={t("conformance.rule.graph.violationsAria", { key: ruleData.key })}
                  onClick={runViolations}
                  onAuxClick={middleClick(runViolations)}
                >
                  {t("conformance.rule.graph.violations")}
                </Anchor>
              </Group>
            )}
            <AdrLink url={ruleData.url} adrKey={ruleData.key} />
            {isAdmin() && <RevisionReset ruleKey={ruleData.key} revision={ruleData.revision} />}
          </>
        }
      />

      <Paper withBorder p="md" radius="md">
        <Group gap="xl" align="flex-start" wrap="wrap">
          <Fact align="flex-start" label={t("conformance.column.status")}>
            <Badge variant="light" color={ruleData.status === "ACTIVE" ? "teal" : "gray"} size="sm" tt="none">
              {ruleData.status}
            </Badge>
          </Fact>
          <Fact align="flex-start" label={t("conformance.column.scopeHealth")}>
            <ScopeHealthBadge code={ruleData.scopeHealth} />
          </Fact>
          <Fact align="flex-start" label={t("conformance.rule.mode")}>
            <Text size="sm">
              {ruleData.enforcement.mode === "AUTOMATED" ? t("conformance.mode.AUTOMATED") : t("conformance.mode.MANUAL")}
            </Text>
          </Fact>
          <Fact align="flex-start" label={t("conformance.rule.overrides")}>
            <Text size="sm" c={ruleData.overrides.length === 0 ? "dimmed" : undefined} style={{ fontVariantNumeric: "tabular-nums" }}>
              {ruleData.overrides.length}
            </Text>
          </Fact>
          <Fact align="flex-start" label={t("conformance.rule.complyBy")}>
            <Text size="sm" c={complyBy ? undefined : "dimmed"}>
              {complyBy ?? t("conformance.rule.noComplyBy")}
            </Text>
          </Fact>
          <Fact align="flex-start" label={t("conformance.column.lastReconciled")}>
            {ruleData.lastReconciledAt === null ? (
              <Text size="sm" c="dimmed">
                {t("conformance.neverReconciled")}
              </Text>
            ) : (
              <Text size="sm" title={formatDateTime(ruleData.lastReconciledAt, i18n.language)}>
                {relativeTimeAgo(ruleData.lastReconciledAt, i18n.language)}
              </Text>
            )}
          </Fact>
          {ruleData.supersededBy !== null && (
            <Fact align="flex-start" label={t("conformance.supersededBy")}>
              <Anchor component={RouterLink} to={conformanceRulePath(ruleData.supersededBy)} size="sm" ff="monospace">
                {ruleData.supersededBy}
              </Anchor>
            </Fact>
          )}
        </Group>
        {ruleData.scopeHealth !== null && scopeHealthText(ruleData.scopeHealth, t).explain && (
          <Text size="sm" c="dimmed" mt="sm">
            {scopeHealthText(ruleData.scopeHealth, t).explain}
          </Text>
        )}
      </Paper>

      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <Title order={3}>{t("conformance.summary.title")}</Title>
          {summary.isError ? (
            <Alert color="red" variant="light" title={t("conformance.summary.loadFailed")}>
              {loadErrorMessage(summary.error, t)}
            </Alert>
          ) : !summary.data ? (
            <LoadingBlock />
          ) : (
            <Stack gap="md">
              <Group gap="sm" wrap="wrap" align="stretch">
                <Tile label={t("conformance.summary.total")} value={summary.data.total} />
                {CONFORMANCE_STATUSES.map((entry) => (
                  <Tile
                    key={entry}
                    label={t(STATUS_LABEL_KEYS[entry])}
                    value={summary.data.byStatus[entry]}
                    color={summary.data.byStatus[entry] > 0 ? tileColor(entry) : undefined}
                  />
                ))}
                <Tile
                  label={t("conformance.summary.undetermined")}
                  value={summary.data.undetermined}
                  hint={t("conformance.summary.undeterminedHint")}
                />
              </Group>
              {summary.data.byTeam.length > 0 && (
                <Table.ScrollContainer minWidth={420}>
                  <DataTable label={t("conformance.summary.byTeam")}>
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th>{t("conformance.records.column.team")}</Table.Th>
                        <Table.Th w={80}>{t("conformance.summary.total")}</Table.Th>
                        <Table.Th>{t("conformance.column.status")}</Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {summary.data.byTeam.map((entry) => (
                        <Table.Tr key={entry.team ?? "—unowned"}>
                          <Table.Td>
                            {entry.team === null ? (
                              <Text size="sm" c="dimmed">
                                {t("conformance.unowned")}
                              </Text>
                            ) : (
                              <Text size="sm">{entry.team}</Text>
                            )}
                          </Table.Td>
                          <Table.Td>
                            <Text size="sm" style={{ fontVariantNumeric: "tabular-nums" }}>
                              {entry.total}
                            </Text>
                          </Table.Td>
                          <Table.Td>
                            <Group gap={6}>
                              {CONFORMANCE_STATUSES.filter((s) => (entry.byStatus[s] ?? 0) > 0).map((s) => (
                                <Badge key={s} variant="light" color={STATUS_COLORS[s]} size="sm" tt="none">
                                  {t(STATUS_LABEL_KEYS[s])} {entry.byStatus[s]}
                                </Badge>
                              ))}
                            </Group>
                          </Table.Td>
                        </Table.Tr>
                      ))}
                    </Table.Tbody>
                  </DataTable>
                </Table.ScrollContainer>
              )}
            </Stack>
          )}
        </Stack>
      </Paper>

      <Stack gap="sm">
        <Group justify="space-between" align="flex-end" wrap="wrap">
          <Title order={3}>{t("conformance.records.title")}</Title>
          <Group gap="sm" align="flex-end" wrap="wrap">
            <Select
              size="xs"
              label={t("conformance.records.filterStatus")}
              placeholder={t("conformance.records.anyStatus")}
              data={CONFORMANCE_STATUSES.map((entry) => ({ value: entry, label: t(STATUS_LABEL_KEYS[entry]) }))}
              value={status}
              onChange={(value) => {
                setStatus(value as ConformanceRecordStatus | null);
                setPage(1);
              }}
              clearable
              w={180}
            />
            <Select
              size="xs"
              label={t("conformance.records.filterTeam")}
              placeholder={t("conformance.records.anyTeam")}
              data={teamOptions}
              value={team}
              onChange={(value) => {
                setTeam(value);
                setPage(1);
              }}
              clearable
              searchable
              nothingFoundMessage={t("conformance.records.noTeams")}
              w={220}
            />
          </Group>
        </Group>

        {records.isError && (
          <Alert color="red" variant="light" title={t("conformance.records.loadFailed")}>
            {loadErrorMessage(records.error, t)}
          </Alert>
        )}

        <Table.ScrollContainer minWidth={960}>
          <DataTable label={t("conformance.records.title")}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("conformance.records.column.entity")}</Table.Th>
                <Table.Th>{t("conformance.records.column.blueprint")}</Table.Th>
                <Table.Th>{t("conformance.records.column.team")}</Table.Th>
                <Table.Th>{t("conformance.column.status")}</Table.Th>
                <Table.Th>{t("conformance.rule.mode")}</Table.Th>
                <Table.Th>{t("conformance.column.review")}</Table.Th>
                <Table.Th>{t("conformance.records.column.entered")}</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {records.isPending ? (
                <TableLoadingRow colSpan={RECORD_COLUMN_COUNT} />
              ) : records.data && records.data.items.length > 0 ? (
                records.data.items.map((record) => (
                  <Table.Tr key={record.entity.id}>
                    <Table.Td>
                      <Stack gap={0}>
                        <Group gap={6} wrap="nowrap" align="center">
                          <Anchor
                            component={RouterLink}
                            to={entityViewPath(record.entity.blueprint, record.entity.identifier)}
                            size="sm"
                            ff="monospace"
                            style={{ minWidth: 0 }}
                          >
                            {record.entity.identifier}
                          </Anchor>
                          <ReviewStatusIcon status={statusOf(record.entity.id)} />
                        </Group>
                        <Text size="xs" c="dimmed">
                          {record.entity.title}
                        </Text>
                      </Stack>
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{record.entity.blueprint}</Text>
                    </Table.Td>
                    <Table.Td>
                      {record.entity.team === null ? (
                        <Text size="sm" c="dimmed">
                          —
                        </Text>
                      ) : (
                        <Text size="sm">{record.entity.team}</Text>
                      )}
                    </Table.Td>
                    <Table.Td>
                      <ConformanceStatusBadge status={record.status} />
                    </Table.Td>
                    <Table.Td>
                      <Badge variant="outline" color="gray" size="sm" tt="none">
                        {record.mode === "AUTOMATED" ? t("conformance.mode.AUTOMATED") : t("conformance.mode.MANUAL")}
                      </Badge>
                    </Table.Td>
                    <Table.Td>
                      <Stack gap={4} align="flex-start">
                        <ConformanceReviewCell
                          latest={record.latest}
                          dueOn={record.dueOn}
                          status={record.status}
                          mode={record.mode}
                          freshUntil={record.freshUntil}
                          discounted={record.discounted === true}
                        />
                        {record.waiver !== null && <ConformanceWaiverNote waiver={record.waiver} />}
                      </Stack>
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm" title={formatDateTime(record.enteredAt, i18n.language)}>
                        {relativeTimeAgo(record.enteredAt, i18n.language)}
                      </Text>
                    </Table.Td>
                  </Table.Tr>
                ))
              ) : !records.isError ? (
                <Table.Tr>
                  <Table.Td colSpan={RECORD_COLUMN_COUNT}>
                    <EmptyState icon={IconShieldCheck} label={t("conformance.records.empty")} />
                  </Table.Td>
                </Table.Tr>
              ) : null}
            </Table.Tbody>
          </DataTable>
        </Table.ScrollContainer>

        <PaginationBar
          total={records.data?.total ?? 0}
          page={page}
          pageSize={pageSize}
          onPageChange={setPage}
          onPageSizeChange={(size) => {
            setPageSize(size);
            setPage(1);
          }}
        />
      </Stack>
    </Stack>
  );
}

/** A middle click opens the link in a new tab without a `click` event: it runs the query too (a right click does not). */
function middleClick(run: () => void) {
  return (event: MouseEvent) => {
    if (event.button === 1) run();
  };
}

function Tile({ label, value, color, hint }: { label: string; value: number; color?: string; hint?: string }) {
  return (
    <Paper withBorder radius="md" px="md" py={6} data-tile={label} title={hint}>
      <Text size="lg" fw={700} lh={1.2} c={color} style={{ fontVariantNumeric: "tabular-nums" }}>
        {value}
      </Text>
      <Text size="xs" c="dimmed">
        {label}
      </Text>
    </Paper>
  );
}

/**
 * The ADMIN revision reset (2.45.0, V57): a default-variant "Reset revision" button behind a confirm dialog that names the stored
 * revision, and a gray badge while a reset waits for its next push. Since 2.89.0 the dialog asks WHICH floor to lift (rule and
 * waivers by default, rule only, waivers only) and the badge carries a "Cancel reset" action. Rendered by admins only (the reads are
 * `403` otherwise), so the state query never fires for anyone else. A refusal stays inline in the open dialog; success toasts and closes.
 */
function RevisionReset({ ruleKey, revision }: { ruleKey: string; revision: number }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [opened, setOpened] = useState(false);
  const [floor, setFloor] = useState<ConformanceRevisionFloor>("BOTH");
  const [error, setError] = useState<string | null>(null);
  const queryKey = revisionResetKey(ruleKey);
  const state = useQuery({
    queryKey,
    queryFn: () => getConformanceRevisionReset(ruleKey),
    enabled: isAdmin(),
    retry: false,
  });
  const reset = useMutation({
    mutationFn: (lifted: ConformanceRevisionFloor) => resetConformanceRevision(ruleKey, lifted),
    onSuccess: (data, lifted) => {
      // The POST names the waiver revision the reset CLEARED; the cached state is the CURRENT one, so a lifted waiver floor reads null.
      queryClient.setQueryData<ConformanceRevisionReset>(queryKey, {
        ...data,
        waiversRevision: lifted === "RULE" ? data.waiversRevision : null,
      });
      setOpened(false);
      showSuccessToast(t("conformance.reset.toast"));
    },
    onError: (err) =>
      setError(
        saveErrorMessage(err, t, {
          notFound: "conformance.reset.error.notFound",
          failedStatus: "common.error.actionFailedStatus",
          failed: "conformance.reset.error.failed",
        }),
      ),
  });
  const waiversRevision = state.data?.waiversRevision;

  return (
    <>
      {state.data?.resetAt != null && (
        <>
          <Badge variant="light" color="gray" size="sm" tt="none" title={formatDateTime(state.data.resetAt, i18n.language)}>
            {t("conformance.reset.pending")}
          </Badge>
          <CancelRevisionReset ruleKey={ruleKey} revision={revision} />
        </>
      )}
      <Button
        variant="default"
        size="xs"
        onClick={() => {
          setError(null);
          setFloor("BOTH");
          setOpened(true);
        }}
      >
        {t("conformance.reset.action")}
      </Button>
      <ConfirmActionModal
        opened={opened}
        onClose={() => setOpened(false)}
        title={t("conformance.reset.title", { key: ruleKey })}
        message={
          <Stack gap="sm">
            <Text>{t("conformance.reset.body", { key: ruleKey, revision })}</Text>
            <Radio.Group
              label={t("conformance.reset.floor.label")}
              value={floor}
              onChange={(next) => setFloor(next as ConformanceRevisionFloor)}
            >
              <Stack gap="xs" mt="xs">
                {FLOORS.map((option) => (
                  <Radio key={option.value} value={option.value} label={t(option.label)} description={t(option.hint)} />
                ))}
              </Stack>
            </Radio.Group>
            {waiversRevision !== undefined && (
              <Text size="sm" c="dimmed">
                {waiversRevision === null
                  ? t("conformance.reset.waiversNone")
                  : t("conformance.reset.waiversStored", { revision: waiversRevision })}
              </Text>
            )}
            {error && (
              <Text c="red" role="alert">
                {error}
              </Text>
            )}
          </Stack>
        }
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("conformance.reset.confirm")}
        confirmColor="orange"
        onConfirm={() => reset.mutate(floor)}
        loading={reset.isPending}
      />
    </>
  );
}

/**
 * The "Cancel reset" action beside the waiting badge (2.89.0): withdraws a pending rule reset behind its own confirm and, on success,
 * clears `resetAt` in the cached state, then refetches the rule and the reset state: a cancel that races an applied push is a no-op
 * 204, so the DELETE alone cannot say what is stored now. A cleared waiver floor stays cleared, which the dialog says. A refusal
 * stays inline in the open dialog.
 */
function CancelRevisionReset({ ruleKey, revision }: { ruleKey: string; revision: number }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [opened, setOpened] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const cancel = useMutation({
    mutationFn: () => cancelConformanceRevisionReset(ruleKey),
    onSuccess: () => {
      queryClient.setQueryData<ConformanceRevisionReset>(revisionResetKey(ruleKey), (state) =>
        state ? { ...state, resetAt: null } : state,
      );
      void queryClient.invalidateQueries({ queryKey: revisionResetKey(ruleKey) });
      void queryClient.invalidateQueries({ queryKey: ["conformance", "rule", ruleKey] });
      setOpened(false);
      showSuccessToast(t("conformance.reset.cancel.toast"));
    },
    onError: (err) =>
      setError(
        saveErrorMessage(err, t, {
          notFound: "conformance.reset.cancel.error.notFound",
          failedStatus: "common.error.actionFailedStatus",
          failed: "conformance.reset.cancel.error.failed",
        }),
      ),
  });

  return (
    <>
      <Button
        variant="subtle"
        size="compact-xs"
        onClick={() => {
          setError(null);
          setOpened(true);
        }}
      >
        {t("conformance.reset.cancel.action")}
      </Button>
      <ConfirmActionModal
        opened={opened}
        onClose={() => setOpened(false)}
        title={t("conformance.reset.cancel.title", { key: ruleKey })}
        message={
          <>
            {t("conformance.reset.cancel.body", { key: ruleKey, revision })}
            {error && (
              <Text span c="red" display="block" mt="sm" role="alert">
                {error}
              </Text>
            )}
          </>
        }
        cancelLabel={t("conformance.reset.cancel.keep")}
        confirmLabel={t("conformance.reset.cancel.confirm")}
        confirmColor="orange"
        onConfirm={() => cancel.mutate()}
        loading={cancel.isPending}
      />
    </>
  );
}
