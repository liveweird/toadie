import { Alert, Menu, Stack, Table, Text } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { IconDownload, IconListDetails, IconMapPin } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import ClearableTextInput from "../components/ClearableTextInput";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import EntitySourceAddress from "../components/EntitySourceAddress";
import EntitySourceExportAlert from "../components/EntitySourceExportAlert";
import EntitySourceStatus from "../components/EntitySourceStatus";
import FilterPanel from "../components/FilterPanel";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import RowActionsMenu from "../components/RowActionsMenu";
import SortHeader from "../components/SortHeader";
import TableLoadingRow from "../components/TableLoadingRow";
import { useEntitySourceExport } from "../hooks/useEntitySourceExport";
import { useEntitySources } from "../hooks/useEntitySources";
import { usePagedSort } from "../hooks/usePagedSort";
import { isString, useStoredState } from "../hooks/useStoredState";
import { entitySourcePath } from "../utils/ontologyLinks";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "entitySources";
const SORT_FIELDS = ["sourceUrl", "entityCount", "lastSyncedAt"] as const;
type SortField = (typeof SORT_FIELDS)[number];

const COLUMN_COUNT = 5;
const TABLE_MIN_WIDTH = 760;
const COUNT_COLUMN_WIDTH = 110;
const LAST_SYNCED_COLUMN_WIDTH = 170;
const STATUS_COLUMN_WIDTH = 240;
const OPERATIONS_COLUMN_WIDTH = 48;

/** A pasted address is searched without its query string and fragment: `q` rides a request URL, and those may carry credentials. */
const searchText = (value: string) => value.split(/[?#]/)[0].trim();

/**
 * The Source locations list (`/ontology/sources`, Port world, 2.63.0): one row per distinct `sourceUrl` the active entities are
 * linked to — the address (a link to its details, with the provider badge and a link out), how many entities share it, when
 * they were last synced and what kind of address it is. Read-only apart from the client-side Export JSON in the row menu;
 * nothing on this page calls the address, GitHub or GitLab. A location lives exactly as long as one active entity carries its
 * address, so an entity save, sync or delete refreshes the list (the `["entities", "sources", …]` keys).
 */
export default function EntitySources() {
  const { t, i18n } = useTranslation();
  const [q, setQ] = useStoredState(`${SETTINGS_KEY}.filter.q`, "", isString);
  const [debouncedQ] = useDebouncedValue(q, 300);
  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } = usePagedSort<SortField>(
    "sourceUrl",
    [debouncedQ],
    { key: SETTINGS_KEY, sortFields: SORT_FIELDS },
  );
  const { data, isLoading, isError, error } = useEntitySources({ q: searchText(debouncedQ) || undefined, page, pageSize, sort: sortParam });
  const exporter = useEntitySourceExport();
  const sortProps = { activeField: sortField, activeDir: sortDir, onToggle: toggleSort };

  return (
    <Stack gap="md">
      <PageHeader
        title={t("entitySources.title")}
        description={t("entitySources.intro")}
        toolbar={
          <FilterPanel storageKey={SETTINGS_KEY} activeFilterCount={debouncedQ ? 1 : 0}>
            <ClearableTextInput
              label={t("entitySources.filter.q")}
              value={q}
              onChange={setQ}
              clearLabel={t("entitySources.filter.clearQ")}
            />
          </FilterPanel>
        }
      />

      {isError && (
        <Alert color="red" variant="light" title={t("entitySources.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}
      {exporter.error && <EntitySourceExportAlert error={exporter.error} onClose={exporter.dismissError} />}

      <Table.ScrollContainer minWidth={TABLE_MIN_WIDTH}>
        <DataTable label={t("entitySources.title")} layout="fixed">
          <Table.Thead>
            <Table.Tr>
              <SortHeader field="sourceUrl" label={t("entitySources.column.source")} {...sortProps} />
              <SortHeader
                field="entityCount"
                label={t("entitySources.column.entities")}
                width={COUNT_COLUMN_WIDTH}
                {...sortProps}
              />
              <SortHeader
                field="lastSyncedAt"
                label={t("entitySources.column.lastSynced")}
                width={LAST_SYNCED_COLUMN_WIDTH}
                {...sortProps}
              />
              <Table.Th w={STATUS_COLUMN_WIDTH}>{t("entitySources.column.status")}</Table.Th>
              <Table.Th aria-label={t("common.table.operations")} w={OPERATIONS_COLUMN_WIDTH} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isLoading && !data ? (
              <TableLoadingRow colSpan={COLUMN_COUNT} />
            ) : data && data.items.length > 0 ? (
              data.items.map((source) => (
                <Table.Tr key={source.key}>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <EntitySourceAddress source={source} to={entitySourcePath(source.key)} />
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <Text size="sm" style={{ fontVariantNumeric: "tabular-nums" }}>
                      {source.entityCount}
                    </Text>
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <Stack gap={2}>
                      {source.lastSyncedAt === 0 ? (
                        <Text size="sm" c="dimmed">
                          {t("sync.neverSynced")}
                        </Text>
                      ) : (
                        <Text size="sm" title={formatDateTime(source.lastSyncedAt, i18n.language)}>
                          {relativeTimeAgo(source.lastSyncedAt, i18n.language)}
                        </Text>
                      )}
                      {source.lastSyncedAt !== 0 && source.neverSyncedCount > 0 && (
                        <Text size="xs" c="dimmed">
                          {t("entitySources.neverSyncedCount", { count: source.neverSyncedCount })}
                        </Text>
                      )}
                    </Stack>
                  </Table.Td>
                  <Table.Td style={{ verticalAlign: "top" }}>
                    <EntitySourceStatus reference={source.reference} />
                  </Table.Td>
                  <Table.Td style={{ width: 1, verticalAlign: "top" }} ta="right">
                    <RowActionsMenu
                      label={t("common.table.operationsAria", { name: source.sourceUrl })}
                      loading={exporter.exportingKey === source.key}
                    >
                      <Menu.Item
                        component={RouterLink}
                        to={entitySourcePath(source.key)}
                        leftSection={<IconListDetails size={14} />}
                      >
                        {t("entitySources.action.details")}
                      </Menu.Item>
                      <Menu.Item
                        leftSection={<IconDownload size={14} />}
                        disabled={!exporter.ready || exporter.exportingKey !== null}
                        onClick={() => void exporter.exportSource(source)}
                      >
                        {t("ontology.export.button")}
                      </Menu.Item>
                    </RowActionsMenu>
                  </Table.Td>
                </Table.Tr>
              ))
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={COLUMN_COUNT}>
                  <EmptyState icon={IconMapPin} label={t("entitySources.empty")} />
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
