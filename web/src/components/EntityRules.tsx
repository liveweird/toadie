import { useState } from "react";
import { Alert, Anchor, Badge, Group, Pagination, Stack, Table, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { listEntityConformance } from "../api/conformance";
import { conformanceRulePath } from "../utils/conformanceLinks";
import { loadErrorMessage } from "../utils/saveError";
import AdrLink from "./AdrLink";
import ConformanceStatusBadge from "./ConformanceStatusBadge";
import DataTable from "./DataTable";
import LoadingBlock from "./LoadingBlock";

const PAGE_SIZE = 10;

/**
 * The entity editor's read-only **Rules** section (2.39.0): one row per ADR rule whose scope the
 * entity is currently in — the rule (a link to its Conformance page), its status chip, its mode
 * and the link out to the ADR. Mounted by the Edit page only while conformance is enabled (a
 * brand-new entity has no records). The query key sits inside the `["entities"]` prefix, so an
 * entity save or sync refreshes the rows like the history beside it. A failed load is a red
 * Alert, never the "no rules" note.
 */
export default function EntityRules({ entityId }: { entityId: number }) {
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
      <Table.ScrollContainer minWidth={560}>
        <DataTable label={t("conformance.entityRules.title")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("conformance.entityRules.column.rule")}</Table.Th>
              <Table.Th>{t("conformance.column.status")}</Table.Th>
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
