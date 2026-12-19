import { useState } from "react";
import { Alert, Anchor, Badge, Button, Group, Paper, Stack, Table, Text } from "@mantine/core";
import { IconCloudDownload, IconDownload, IconListDetails, IconRefresh, IconTrash } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useParams } from "react-router-dom";
import type { EntitySource as SourceLocation } from "../api/entitySources";
import { ApiError } from "../api/http";
import DataTable from "../components/DataTable";
import DeleteEntitySourceModal from "../components/DeleteEntitySourceModal";
import EmptyState from "../components/EmptyState";
import EntitySourceAddress from "../components/EntitySourceAddress";
import EntitySourceExportAlert from "../components/EntitySourceExportAlert";
import EntitySourceModified from "../components/EntitySourceModified";
import EntitySourceRemoteStatus from "../components/EntitySourceRemoteStatus";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import ReviewStatusIcon from "../components/ReviewStatusIcon";
import SortHeader from "../components/SortHeader";
import SyncEntitySourceModal from "../components/SyncEntitySourceModal";
import SyncStateText, { syncStateSource } from "../components/SyncStateText";
import TableLoadingRow from "../components/TableLoadingRow";
import { useEntitySource, useEntitySourceEntities, useEntitySourceRemote } from "../hooks/useEntitySources";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useEntitySourceExport } from "../hooks/useEntitySourceExport";
import { usePagedSort } from "../hooks/usePagedSort";
import { entityViewPath } from "../utils/entityLinks";
import { isHttpsAddress } from "../utils/entitySourceSync";
import { entitySourcesPath } from "../utils/ontologyLinks";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";
import { loadErrorMessage } from "../utils/saveError";

const SORT_FIELDS = ["identifier", "updatedAt", "lastSyncedAt"] as const;
type SortField = (typeof SORT_FIELDS)[number];

const MEMBER_COLUMN_COUNT = 4;
const MEMBERS_MIN_WIDTH = 640;
const BLUEPRINT_COLUMN_WIDTH = 170;
const UPDATED_COLUMN_WIDTH = 140;
const LAST_SYNC_COLUMN_WIDTH = 170;

/**
 * One source location (`/ontology/sources/:key`, 2.63.0), addressed by its KEY — the SHA-256 of the address, never the
 * address. The header facts (entities, newest and oldest sync, never-synced, what kind of address it is), the Export JSON
 * action, and the entities linked to it, listed through `GET /entities?sourceKey=`. A key no active entity hashes to any more
 * (the last entity was unlinked, edited away or deleted) is the plain "no longer exists" state, not an error.
 */
export default function EntitySource() {
  const { key = "" } = useParams<{ key: string }>();
  // Keyed on the param: moving between two locations resets the sort and the page instead of carrying them over.
  return <EntitySourceView key={key} sourceKey={key} />;
}

function EntitySourceView({ sourceKey }: { sourceKey: string }) {
  const { t, i18n } = useTranslation();
  const source = useEntitySource(sourceKey);
  const exporter = useEntitySourceExport();
  // Snapshots, not flags: the last entity going away makes the location 404 under an open dialog, which must keep its result.
  const [syncTarget, setSyncTarget] = useState<SourceLocation | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<SourceLocation | null>(null);
  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } = usePagedSort<SortField>(
    "identifier",
    [sourceKey],
    { key: "entitySource", sortFields: SORT_FIELDS },
  );
  // The review overlay (2.74.0): ONE request for the page, read by entity id in the member rows.
  const { statusOf } = useEntityReviewStatus();
  const members = useEntitySourceEntities(sourceKey, { page, pageSize, sort: sortParam });
  const remote = useEntitySourceRemote({ key: sourceKey, reference: source.data?.reference ?? { provider: "OTHER", file: false } });
  const sortProps = { activeField: sortField, activeDir: sortDir, onToggle: toggleSort };
  const back = { to: entitySourcesPath, label: t("entitySources.backToList") };

  // One position for the dialogs in every return below, so they stay mounted when the page switches to "no longer exists".
  const dialogs = (
    <>
      <SyncEntitySourceModal target={syncTarget} onClose={() => setSyncTarget(null)} />
      <DeleteEntitySourceModal target={deleteTarget} onClose={() => setDeleteTarget(null)} />
    </>
  );

  if (source.isError) {
    const gone = source.error instanceof ApiError && source.error.status === 404;
    return (
      <>
      <Stack gap="md">
        <PageHeader title={t("entitySources.detailsTitle")} backTo={back} />
        <Alert color={gone ? "gray" : "red"} variant="light">
          {gone ? t("entitySources.notFound") : loadErrorMessage(source.error, t)}
        </Alert>
      </Stack>
      {dialogs}
      </>
    );
  }
  if (!source.data) {
    return (
      <>
      <Stack gap="md">
        <PageHeader title={t("entitySources.detailsTitle")} backTo={back} />
        <LoadingBlock />
      </Stack>
      {dialogs}
      </>
    );
  }

  const location = source.data;
  return (
    <>
    <Stack gap="md">
      <PageHeader
        title={t("entitySources.detailsTitle")}
        toolbar={<EntitySourceAddress source={location} />}
        backTo={back}
        actions={
          <Group gap="xs">
            {remote.canCheck && (
              <Button
                variant="default"
                leftSection={<IconRefresh size={16} />}
                loading={remote.checking}
                onClick={remote.checkNow}
              >
                {t("entitySources.action.checkNow")}
              </Button>
            )}
            <Button
              variant="default"
              leftSection={<IconDownload size={16} />}
              loading={exporter.exportingKey === location.key}
              disabled={!exporter.ready || (exporter.exportingKey !== null && exporter.exportingKey !== location.key)}
              onClick={() => void exporter.exportSource(location)}
            >
              {t("ontology.export.button")}
            </Button>
            <Button
              variant="default"
              leftSection={<IconCloudDownload size={16} />}
              disabled={!isHttpsAddress(location.sourceUrl)}
              onClick={() => setSyncTarget(location)}
            >
              {t("entitySources.action.sync")}
            </Button>
            <Button variant="default" color="red" leftSection={<IconTrash size={16} />} onClick={() => setDeleteTarget(location)}>
              {t("entitySources.action.delete")}
            </Button>
          </Group>
        }
      />

      {exporter.error && <EntitySourceExportAlert error={exporter.error} onClose={exporter.dismissError} />}

      <Paper withBorder p="md" radius="md">
        <Group gap="xl" align="flex-start" wrap="wrap" role="group" aria-label={t("entitySources.facts")}>
          <Fact label={t("entitySources.column.entities")}>
            <Text size="sm" style={{ fontVariantNumeric: "tabular-nums" }}>
              {location.entityCount}
            </Text>
          </Fact>
          <Fact label={t("entitySources.column.lastSynced")}>
            <Stamp value={location.lastSyncedAt} language={i18n.language} never={t("sync.neverSynced")} />
          </Fact>
          <Fact label={t("entitySources.oldestSynced")}>
            <Stamp value={location.oldestSyncedAt} language={i18n.language} never={t("sync.neverSynced")} />
          </Fact>
          <Fact label={t("entitySources.neverSynced")}>
            <Text size="sm" c={location.neverSyncedCount === 0 ? "dimmed" : undefined} style={{ fontVariantNumeric: "tabular-nums" }}>
              {location.neverSyncedCount}
            </Text>
          </Fact>
          <Fact label={t("entitySources.reviewed")}>
            <Stamp value={location.reviewedAt ?? 0} language={i18n.language} never={t("entitySources.neverReviewed")} />
          </Fact>
          <Fact label={t("entitySources.column.modified")}>
            <EntitySourceModified reference={location.reference} remote={remote} />
          </Fact>
          <Fact label={t("entitySources.column.status")}>
            <Stack gap={2}>
              <EntitySourceRemoteStatus reference={location.reference} remote={remote} />
              {remote.checkFailed && (
                <Text size="xs" c="red" role="alert">
                  {t("entitySources.remote.checkFailed")}
                </Text>
              )}
            </Stack>
          </Fact>
        </Group>
      </Paper>

      <Table.ScrollContainer minWidth={MEMBERS_MIN_WIDTH}>
        <DataTable label={t("entitySources.entitiesTitle")} layout="fixed">
          <Table.Thead>
            <Table.Tr>
              <SortHeader field="identifier" label={t("entitySources.member.identifier")} {...sortProps} />
              <Table.Th w={BLUEPRINT_COLUMN_WIDTH}>{t("entitySources.member.blueprint")}</Table.Th>
              <SortHeader field="updatedAt" label={t("entitySources.member.updated")} width={UPDATED_COLUMN_WIDTH} {...sortProps} />
              <SortHeader
                field="lastSyncedAt"
                label={t("entitySources.member.lastSync")}
                width={LAST_SYNC_COLUMN_WIDTH}
                {...sortProps}
              />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {members.isLoading && !members.data ? (
              <TableLoadingRow colSpan={MEMBER_COLUMN_COUNT} />
            ) : members.data && members.data.items.length > 0 ? (
              members.data.items.map((entity) => (
                <Table.Tr key={entity.id}>
                  <Table.Td>
                    <Group gap={6} wrap="nowrap" align="center">
                      <Anchor
                        component={RouterLink}
                        to={entityViewPath(entity.blueprint, entity.identifier)}
                        size="sm"
                        ff="monospace"
                        style={{ overflowWrap: "anywhere", minWidth: 0 }}
                      >
                        {entity.identifier}
                      </Anchor>
                      <ReviewStatusIcon status={statusOf(entity.id)} lastReviewedAt={entity.lastReviewedAt} />
                    </Group>
                    <Text size="xs" c="dimmed" truncate title={entity.title}>
                      {entity.title}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Badge variant="light" color="gray" tt="none" style={{ maxWidth: "100%" }} title={entity.blueprint}>
                      {entity.blueprint}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" title={formatDateTime(entity.updatedAt, i18n.language)}>
                      {relativeTimeAgo(entity.updatedAt, i18n.language)}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <SyncStateText file={syncStateSource(entity)} />
                  </Table.Td>
                </Table.Tr>
              ))
            ) : !members.isError ? (
              <Table.Tr>
                <Table.Td colSpan={MEMBER_COLUMN_COUNT}>
                  <EmptyState icon={IconListDetails} label={t("entitySources.noEntities")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
      {members.isError && (
        <Alert color="red" variant="light" title={t("entitySources.membersFailed")}>
          {loadErrorMessage(members.error, t)}
        </Alert>
      )}

      <PaginationBar
        total={members.data?.total ?? 0}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={setPageSize}
      />
    </Stack>
    {dialogs}
    </>
  );
}

function Fact({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <Stack gap={2}>
      <Text size="xs" c="dimmed">
        {label}
      </Text>
      {children}
    </Stack>
  );
}

/** A sync stamp as "5 minutes ago" with the absolute time as the native title; 0 reads "never". */
function Stamp({ value, language, never }: { value: number; language: string; never: string }) {
  if (value === 0) {
    return (
      <Text size="sm" c="dimmed">
        {never}
      </Text>
    );
  }
  return (
    <Text size="sm" title={formatDateTime(value, language)}>
      {relativeTimeAgo(value, language)}
    </Text>
  );
}
