import { useEffect, useRef, useState } from "react";
import { Alert, Anchor, Badge, Button, Group, Pagination, Stack, Table, Text } from "@mantine/core";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { listEntityConformance, requestEntityConformanceRecheck } from "../api/conformance";
import { ApiError } from "../api/http";
import { conformanceRulePath } from "../utils/conformanceLinks";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage, saveErrorMessage, type SaveErrorKeys } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import AdrLink from "./AdrLink";
import ConformanceAttestModal from "./ConformanceAttestModal";
import ConformanceResultsModal from "./ConformanceResultsModal";
import ConformanceReviewCell from "./ConformanceReviewCell";
import ConformanceStatusBadge from "./ConformanceStatusBadge";
import ConformanceWaiverNote from "./ConformanceWaiverNote";
import DataTable from "./DataTable";
import LoadingBlock from "./LoadingBlock";

const PAGE_SIZE = 10;

/** A refused re-check, in the section's fixed vocabulary (404 / 409 / 429 each have their own wording). */
const RECHECK_ERROR_KEYS: SaveErrorKeys = {
  notFound: "conformance.recheck.error.notFound",
  conflict: "conformance.recheck.error.conflict",
  tooManyRequests: "conformance.recheck.error.tooManyRequests",
  failedStatus: "conformance.recheck.error.failedStatus",
  failed: "conformance.recheck.error.failed",
};

/**
 * The entity editor's **Rules** section (2.39.0): one row per ADR rule whose scope the entity is
 * currently in — the rule (a link to its Conformance page), its status chip, the review (2.40.0:
 * the newest attestation and when the next is due), its mode and the link out to the ADR. Mounted
 * by the Edit page only while conformance is enabled (a brand-new entity has no records). The
 * query key sits inside the `["entities"]` prefix, so an entity save or sync refreshes the rows
 * like the history beside it. A failed load is a red Alert, never the "no rules" note.
 *
 * A MANUAL row also offers an **Attest** button (the only write in the section). The dialog lives
 * HERE, outside the list's loading/failed/empty branches, so a refresh the attest itself triggers
 * can never unmount it — and with it the inline error of a refused review. Closing it puts focus
 * back on the row's Attest button, or, when a refused review has removed the row, on the section
 * itself, never on the page body.
 *
 * An AUTOMATED row (2.41.0) never offers Attest: it offers **Request re-check** — or, while a request is
 * pending (`recheckRequestedAt`), the text "Re-check requested {time}". The mutation and its refusal Alert (404,
 * 409, 429) are held here too, outside the list's branches; its own `onSettled` refreshes exactly the entity's
 * conformance rows and focus moves to the section when the button has been replaced. It also offers **Result
 * history** (2.46.0): a read-only dialog (`ConformanceResultsModal`) of every result the runners reported for this entity
 * and rule, held here beside the Attest dialog and mounted only while open.
 */
export default function EntityRules({
  entityId,
  blueprint,
  identifier,
}: {
  entityId: number;
  /** The entity's blueprint and identifier: the Attest dialog matches them against the rule's overrides (2.42.0). */
  blueprint: string;
  identifier: string;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [attesting, setAttesting] = useState<{ key: string; overridden: boolean } | null>(null);
  const attestingKey = attesting?.key ?? null;
  // The runner's result history of one AUTOMATED row (2.46.0): a read-only dialog, held here beside `attesting` for the same reason.
  const [viewingResults, setViewingResults] = useState<string | null>(null);
  const sectionRef = useRef<HTMLDivElement>(null);
  const attestedKey = useRef<string | null>(null);

  useEffect(() => {
    // The dialog does not return focus itself (its trigger may be gone): the row's own button, else the section.
    if (attestingKey === null && attestedKey.current !== null) {
      const key = attestedKey.current;
      const buttons = Array.from(sectionRef.current?.querySelectorAll<HTMLElement>("[data-attest-key]") ?? []);
      (buttons.find((button) => button.dataset.attestKey === key) ?? sectionRef.current)?.focus();
    }
    attestedKey.current = attestingKey;
  }, [attestingKey]);

  const viewingKey = viewingResults;
  const viewedKey = useRef<string | null>(null);
  useEffect(() => {
    // The history dialog is read-only and its button is never replaced, so focus goes back to the row's own button.
    if (viewingKey === null && viewedKey.current !== null) {
      const key = viewedKey.current;
      const buttons = Array.from(sectionRef.current?.querySelectorAll<HTMLElement>("[data-results-key]") ?? []);
      (buttons.find((button) => button.dataset.resultsKey === key) ?? sectionRef.current)?.focus();
    }
    viewedKey.current = viewingKey;
  }, [viewingKey]);

  // The re-check lives HERE, outside the list's loading/failed/empty branches: the refresh it triggers can never
  // unmount its own refusal, and the section (not the body) is where focus lands when the button is replaced.
  const recheck = useMutation({
    mutationFn: (key: string) => requestEntityConformanceRecheck(entityId, key),
    onSuccess: () => {
      showSuccessToast(t("conformance.recheck.toast"));
      // The button is about to be replaced by the pending text: focus moves to the section now, not to the body later.
      sectionRef.current?.focus();
    },
    onError: (error) => {
      // A 404 or 409 means the row is gone or no longer automated (its button is replaced); another failure keeps the button for a retry.
      if (error instanceof ApiError && (error.status === 404 || error.status === 409)) sectionRef.current?.focus();
    },
    onSettled: () =>
      // Exactly the entity's own rows (and history, by prefix): nothing else changed, and the entity read is budgeted. Returned, so the
      // mutation stays pending (the button disabled) until the rows are fresh and a second click cannot spend the per-user bucket again.
      queryClient.invalidateQueries({ queryKey: ["entities", "conformance", entityId] }),
  });

  return (
    <>
      <div
        ref={sectionRef}
        tabIndex={-1}
        role="group"
        aria-label={t("conformance.entityRules.title")}
        style={{ outline: "none" }}
      >
        <Stack gap="sm">
          {recheck.isError && (
            <Alert color="red" variant="light">
              {saveErrorMessage(recheck.error, t, RECHECK_ERROR_KEYS)}
            </Alert>
          )}
          <EntityRulesList
            entityId={entityId}
            onAttest={setAttesting}
            onViewResults={setViewingResults}
            onRecheck={(key) => recheck.mutate(key)}
            rechecking={recheck.isPending ? (recheck.variables ?? null) : null}
          />
        </Stack>
      </div>
      {attesting !== null && (
        <ConformanceAttestModal
          entityId={entityId}
          ruleKey={attesting.key}
          entity={{ blueprint, identifier, overridden: attesting.overridden }}
          onClose={() => setAttesting(null)}
        />
      )}
      {viewingResults !== null && (
        <ConformanceResultsModal entityId={entityId} ruleKey={viewingResults} onClose={() => setViewingResults(null)} />
      )}
    </>
  );
}

function EntityRulesList({
  entityId,
  onAttest,
  onViewResults,
  onRecheck,
  rechecking,
}: {
  entityId: number;
  onAttest: (target: { key: string; overridden: boolean }) => void;
  onViewResults: (key: string) => void;
  onRecheck: (key: string) => void;
  /** The key of the re-check in flight, if any. */
  rechecking: string | null;
}) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(1);
  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["entities", "conformance", entityId, page],
    queryFn: () => listEntityConformance(entityId, page, PAGE_SIZE),
    placeholderData: keepPreviousData,
  });

  if (isLoading) return <LoadingBlock />;
  if (isError) {
    return (
      <Alert color="red" variant="light" title={t("conformance.entityRules.loadFailed")}>
        {loadErrorMessage(error, t)}
      </Alert>
    );
  }
  if (!data || data.total === 0) {
    return (
      <Text size="sm" c="dimmed">
        {t("conformance.entityRules.empty")}
      </Text>
    );
  }

  const totalPages = Math.max(1, Math.ceil(data.total / PAGE_SIZE));
  return (
    <Stack gap="sm">
      <Table.ScrollContainer minWidth={880}>
        <DataTable label={t("conformance.entityRules.title")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("conformance.entityRules.column.rule")}</Table.Th>
              <Table.Th>{t("conformance.column.status")}</Table.Th>
              <Table.Th>{t("conformance.column.review")}</Table.Th>
              <Table.Th>{t("conformance.rule.mode")}</Table.Th>
              <Table.Th>{t("conformance.entityRules.column.adr")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {data.items.map((row) => (
              <Table.Tr key={row.key}>
                <Table.Td>
                  <Group gap={6} wrap="nowrap" align="baseline">
                    <Anchor component={RouterLink} to={conformanceRulePath(row.key)} size="sm" ff="monospace">
                      {row.key}
                    </Anchor>
                    <Text size="sm">{row.name}</Text>
                  </Group>
                </Table.Td>
                <Table.Td>
                  <ConformanceStatusBadge status={row.status} />
                </Table.Td>
                <Table.Td>
                  <Stack gap={4} align="flex-start">
                    <ConformanceReviewCell
                      latest={row.latest}
                      dueOn={row.dueOn}
                      status={row.status}
                      mode={row.mode}
                      freshUntil={row.freshUntil}
                      message={row.message}
                      discounted={row.discounted === true}
                    />
                    {row.waiver !== null && <ConformanceWaiverNote waiver={row.waiver} />}
                    {row.mode === "AUTOMATED" &&
                      (typeof row.recheckRequestedAt === "number" ? (
                        <Text size="xs" c="dimmed" title={formatDateTime(row.recheckRequestedAt, i18n.language)}>
                          {t("conformance.recheck.pending", { when: relativeTimeAgo(row.recheckRequestedAt, i18n.language) })}
                        </Text>
                      ) : (
                        <Button
                          size="compact-xs"
                          variant="light"
                          aria-label={t("conformance.recheck.aria", { key: row.key })}
                          loading={rechecking === row.key}
                          disabled={rechecking !== null}
                          onClick={() => onRecheck(row.key)}
                        >
                          {t("conformance.recheck.button")}
                        </Button>
                      ))}
                    {row.mode === "AUTOMATED" && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        data-results-key={row.key}
                        aria-label={t("conformance.results.aria", { key: row.key })}
                        onClick={() => onViewResults(row.key)}
                      >
                        {t("conformance.results.button")}
                      </Button>
                    )}
                    {row.mode === "MANUAL" && (
                      <Button
                        size="compact-xs"
                        variant="light"
                        data-attest-key={row.key}
                        aria-label={t("conformance.attest.title", { key: row.key })}
                        onClick={() => onAttest({ key: row.key, overridden: row.overridden })}
                      >
                        {t("conformance.attest.button")}
                      </Button>
                    )}
                  </Stack>
                </Table.Td>
                <Table.Td>
                  <Badge variant="outline" color="gray" size="sm" tt="none">
                    {row.mode === "AUTOMATED" ? t("conformance.mode.AUTOMATED") : t("conformance.mode.MANUAL")}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  <AdrLink url={row.url} adrKey={row.key} />
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
      {totalPages > 1 && (
        <Group justify="center">
          <Pagination
            size="sm"
            value={page}
            onChange={setPage}
            total={totalPages}
            // Icon-only edge/arrow controls need names (WCAG 4.1.2 — the axe e2e spec pins it).
            getControlProps={(control) => ({ "aria-label": t(`common.table.${control}Page`) })}
          />
        </Group>
      )}
    </Stack>
  );
}
