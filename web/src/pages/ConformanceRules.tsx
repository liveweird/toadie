import { Alert, Anchor, Badge, Group, Stack, Table, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconShieldCheck } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { listConformanceRules } from "../api/conformance";
import AdrLink from "../components/AdrLink";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import ScopeHealthBadge from "../components/ScopeHealthBadge";
import SortHeader from "../components/SortHeader";
import TableLoadingRow from "../components/TableLoadingRow";
import { usePagedSort } from "../hooks/usePagedSort";
import { conformanceRulePath } from "../utils/conformanceLinks";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage } from "../utils/saveError";

const COLUMN_COUNT = 6;
/** The server's sort whitelist for the rule list (`id` is its own tiebreaker). */
const SORT_FIELDS = ["key", "name", "status", "lastReconciledAt"] as const;

/**
 * The ADR rules Hammurabi pushed (`/ontology/conformance`, Port world): key, name with its ADR
 * link and successor, status token, scope health, last reconciliation and the number of entities
 * currently in scope. Read-only — everything on it is written by the machine surface. The page
 * is mounted only while the feature is on (`ConformanceGate`).
 */
export default function ConformanceRules() {
  const { t, i18n } = useTranslation();
  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } = usePagedSort<
    (typeof SORT_FIELDS)[number]
  >("key", [], { key: "conformanceRules", sortFields: SORT_FIELDS });
  const { data, isPending, isError, error } = useQuery({
    queryKey: ["conformance", "rules", page, pageSize, sortParam],
    queryFn: () => listConformanceRules({ page, pageSize, sort: sortParam }),
    placeholderData: keepPreviousData,
  });
  const sortProps = { activeField: sortField, activeDir: sortDir, onToggle: toggleSort };

  return (
    <Stack gap="md">
      <PageHeader title={t("conformance.title")} description={t("conformance.intro")} />

      {isError && (
        <Alert color="red" variant="light" title={t("conformance.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <Table.ScrollContainer minWidth={860}>
        <DataTable label={t("conformance.title")}>
          <Table.Thead>
            <Table.Tr>
              <SortHeader field="key" label={t("conformance.column.key")} {...sortProps} />
              <SortHeader field="name" label={t("conformance.column.name")} {...sortProps} />
              <SortHeader field="status" label={t("conformance.column.status")} {...sortProps} />
              <Table.Th>{t("conformance.column.scopeHealth")}</Table.Th>
              <SortHeader field="lastReconciledAt" label={t("conformance.column.lastReconciled")} {...sortProps} />
              <Table.Th>{t("conformance.column.records")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isPending ? (
              <TableLoadingRow colSpan={COLUMN_COUNT} />
            ) : data && data.items.length > 0 ? (
              data.items.map((rule) => (
                <Table.Tr key={rule.key}>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <Anchor component={RouterLink} to={conformanceRulePath(rule.key)} size="sm" ff="monospace">
                      {rule.key}
                    </Anchor>
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <Stack gap={2} align="flex-start">
                      <Text size="sm">{rule.name}</Text>
                      <Group gap="sm">
                        <AdrLink url={rule.url} adrKey={rule.key} />
                        {rule.supersededBy !== null && (
                          <Text size="xs" c="dimmed">
                            {t("conformance.supersededBy")}{" "}
                            <Anchor
                              component={RouterLink}
                              to={conformanceRulePath(rule.supersededBy)}
                              size="xs"
                              ff="monospace"
                            >
                              {rule.supersededBy}
                            </Anchor>
                          </Text>
                        )}
                      </Group>
                    </Stack>
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    {/* Hammurabi's own token — shown as sent, not translated (it is not a closed enum). */}
                    <Badge variant="light" color={rule.status === "ACTIVE" ? "teal" : "gray"} size="sm" tt="none">
                      {rule.status}
                    </Badge>
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <ScopeHealthBadge code={rule.scopeHealth} />
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    {rule.lastReconciledAt === null ? (
                      <Text size="sm" c="dimmed">
                        {t("conformance.neverReconciled")}
                      </Text>
                    ) : (
                      <Text size="sm" title={formatDateTime(rule.lastReconciledAt, i18n.language)}>
                        {relativeTimeAgo(rule.lastReconciledAt, i18n.language)}
                      </Text>
                    )}
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <Text size="sm" style={{ fontVariantNumeric: "tabular-nums" }}>
                      {rule.recordCount}
                    </Text>
                  </Table.Td>
                </Table.Tr>
              ))
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={COLUMN_COUNT}>
                  <EmptyState icon={IconShieldCheck} label={t("conformance.empty")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>

      <PaginationBar
        total={data?.total ?? 0}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={setPageSize}
      />
    </Stack>
  );
}
