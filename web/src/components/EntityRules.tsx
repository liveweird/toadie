import { useEffect, useRef, useState } from "react";
import { Alert, Anchor, Badge, Button, Group, Pagination, Stack, Table, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { listEntityConformance } from "../api/conformance";
import { conformanceRulePath } from "../utils/conformanceLinks";
import { loadErrorMessage } from "../utils/saveError";
import AdrLink from "./AdrLink";
import ConformanceAttestModal from "./ConformanceAttestModal";
import ConformanceReviewCell from "./ConformanceReviewCell";
import ConformanceStatusBadge from "./ConformanceStatusBadge";
import DataTable from "./DataTable";
import LoadingBlock from "./LoadingBlock";

const PAGE_SIZE = 10;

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
 */
export default function EntityRules({ entityId }: { entityId: number }) {
  const { t } = useTranslation();
  const [attesting, setAttesting] = useState<string | null>(null);
  const sectionRef = useRef<HTMLDivElement>(null);
  const attestedKey = useRef<string | null>(null);

  useEffect(() => {
    // The dialog does not return focus itself (its trigger may be gone): the row's own button, else the section.
    if (attesting === null && attestedKey.current !== null) {
      const key = attestedKey.current;
      const buttons = Array.from(sectionRef.current?.querySelectorAll<HTMLElement>("[data-attest-key]") ?? []);
      (buttons.find((button) => button.dataset.attestKey === key) ?? sectionRef.current)?.focus();
    }
    attestedKey.current = attesting;
  }, [attesting]);

  return (
    <>
      <div
        ref={sectionRef}
        tabIndex={-1}
        role="group"
        aria-label={t("conformance.entityRules.title")}
        style={{ outline: "none" }}
      >
        <EntityRulesList entityId={entityId} onAttest={setAttesting} />
      </div>
      {attesting !== null && (
        <ConformanceAttestModal entityId={entityId} ruleKey={attesting} onClose={() => setAttesting(null)} />
      )}
    </>
  );
}

function EntityRulesList({ entityId, onAttest }: { entityId: number; onAttest: (key: string) => void }) {
  const { t } = useTranslation();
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
                    <ConformanceReviewCell latest={row.latest} dueOn={row.dueOn} status={row.status} />
                    {row.mode === "MANUAL" && (
                      <Button
                        size="compact-xs"
                        variant="light"
                        data-attest-key={row.key}
                        aria-label={t("conformance.attest.title", { key: row.key })}
                        onClick={() => onAttest(row.key)}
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
