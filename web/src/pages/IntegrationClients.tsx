import { useEffect, useRef, useState } from "react";
import type { ParseKeys } from "i18next";
import { Navigate } from "react-router-dom";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Group,
  Menu,
  Modal,
  Paper,
  Select,
  Stack,
  Table,
  TagsInput,
  Text,
  TextInput,
} from "@mantine/core";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconEyeOff, IconKey, IconKeyOff, IconListCheck, IconPlus, IconRotate } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import DataTable from "../components/DataTable";
import {
  createIntegrationClient,
  type IntegrationClient,
  type IntegrationClientCreated,
  type IntegrationScope,
  listIntegrationClients,
  revokeIntegrationClient,
  setIntegrationClientCheckIds,
  setIntegrationClientResultsDiscount,
} from "../api/integrationClients";
import { ownsCurrentSession, sessionBoundary, type SessionBoundary } from "../api/http";
import { isAdmin } from "../api/session";
import { subscribeAuthLifecycle } from "../auth";
import { useConformanceEnabled } from "../hooks/useConformanceEnabled";
import EmptyState from "../components/EmptyState";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import RevealablePassword from "../components/RevealablePassword";
import RowActionsMenu from "../components/RowActionsMenu";
import TableLoadingRow from "../components/TableLoadingRow";
import { charCountDescription } from "../utils/charCount";
import { formatDateTime } from "../utils/relativeTime";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const MAX_NAME = 100;

/**
 * One label and colour per stored scope — literal keys (`unusedKeys.test.ts`), and a record over
 * the whole scope union so a fifth scope cannot compile without its own entry (a key of an
 * unlisted scope must never read as "Read").
 */
const SCOPE_BADGES: Record<IntegrationScope, { label: ParseKeys; color: string }> = {
  read: { label: "integration.scopeRead", color: "gray" },
  write: { label: "integration.scopeWrite", color: "violet" },
  rules: { label: "integration.scopeRules", color: "indigo" },
  report: { label: "integration.scopeReport", color: "cyan" },
};
const COLUMN_COUNT = 7;

/** A `report` key names 1-50 check ids of the push grammar (the server re-checks every bound). */
const CHECK_ID_PATTERN = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const MAX_CHECK_IDS = 50;

/** Why a check-id list cannot be saved yet, as the form's own message key, or null when it can. */
function checkIdsProblem(checkIds: string[]): ParseKeys | null {
  if (checkIds.length === 0) return "integration.checkIdsRequired";
  if (checkIds.length > MAX_CHECK_IDS) return "integration.checkIdsTooMany";
  if (checkIds.some((id) => !CHECK_ID_PATTERN.test(id))) return "integration.checkIdInvalid";
  return null;
}

export default function IntegrationClients() {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [name, setName] = useState("");
  const [scope, setScope] = useState<IntegrationScope>("read");
  const [checkIds, setCheckIds] = useState<string[]>([]);
  const [checkIdsTouched, setCheckIdsTouched] = useState(false);
  const [created, setCreated] = useState<IntegrationClientCreated | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<IntegrationClient | null>(null);
  const [revokeAlsoDiscount, setRevokeAlsoDiscount] = useState(false);
  const [revokedNotice, setRevokedNotice] = useState<string | null>(null);
  const [editTarget, setEditTarget] = useState<IntegrationClient | null>(null);
  const [editCheckIds, setEditCheckIds] = useState<string[]>([]);
  const [discountTarget, setDiscountTarget] = useState<IntegrationClient | null>(null);
  const admin = isAdmin();
  const conformanceEnabled = useConformanceEnabled(admin);

  /** Everything a revoke or a discount can have moved: the registry, the rule pages and every entity's Rules section. */
  async function refreshAfterChange() {
    await queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
    void queryClient.invalidateQueries({ queryKey: ["conformance"] });
    void queryClient.invalidateQueries({ queryKey: ["entities", "conformance"] });
  }

  /**
   * The discount that follows a revoke that already committed (the server allows it on a revoked key): null when it went through,
   * else the sentence saying the key IS revoked but its results are still counted. A login that replaced the one that asked never
   * sends it (it would go out under another account), and says so just the same.
   */
  async function discountRevoked(target: IntegrationClient, owner: SessionBoundary): Promise<string | null> {
    const failure = t("integration.error.revokedNotDiscounted", { name: target.name });
    if (!ownsCurrentSession(owner)) return failure;
    try {
      await setIntegrationClientResultsDiscount(target.id, true);
      return null;
    } catch {
      return failure;
    }
  }

  // Each write carries the session it was asked under in its variables (never the API key: see `create`). On the success path it
  // re-checks `ownsCurrentSession` after every await, so a late success from a replaced login changes nothing. The failure path
  // relies on `reset()` on the auth lifecycle (below), which detaches an in-flight write from the page, so its late error never
  // renders. The pending and failed states are the mutation's own.
  //
  // `isPending` reaches this component one scheduler tick after `mutate()`, so it cannot stop a second click in that window: this
  // synchronous in-flight set does (set before `mutate`, cleared in the write's `onSettled` and on the auth-change reset; a
  // late settle of a write the reset detached may clear a newer one's flag, which is the only way two could overlap).
  const inFlight = useRef(new Set<"create" | "revoke" | "saveIds" | "discount">());
  function begin(write: "create" | "revoke" | "saveIds" | "discount"): boolean {
    if (inFlight.current.has(write)) return false;
    inFlight.current.add(write);
    return true;
  }
  const create = useMutation({
    // The response holds the only copy of the API key. It goes straight to component state and the mutation resolves with
    // nothing, so the key is never in the mutation cache (which keeps `data` after a success).
    mutationFn: async (input: { name: string; scope: IntegrationScope; checkIds: string[]; owner: SessionBoundary }) => {
      const response = await createIntegrationClient(input.name, input.scope, input.scope === "report" ? input.checkIds : undefined);
      if (!ownsCurrentSession(input.owner)) return;
      // Show the only copy immediately. A slow or failed list refresh must never hide it.
      setCreated(response);
      setName("");
      setScope("read");
      setCheckIds([]);
      setCheckIdsTouched(false);
      // Ownership was checked immediately before this call. A response arriving after a
      // replacement session never invalidates that session's cache.
      void queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
    },
    onSettled: () => inFlight.current.delete("create"),
  });

  const revoke = useMutation({
    mutationFn: async (input: { target: IntegrationClient; alsoDiscount: boolean; owner: SessionBoundary }) => {
      await revokeIntegrationClient(input.target.id);
      return { notice: input.alsoDiscount ? await discountRevoked(input.target, input.owner) : null };
    },
    onSuccess: async ({ notice }, { target, owner }) => {
      // The revoke committed whatever happened to the discount, and the session may have changed meanwhile: never silent.
      if (notice !== null) setRevokedNotice(notice);
      if (!ownsCurrentSession(owner)) return;
      setCreated((current) => (current?.client.id === target.id ? null : current));
      await refreshAfterChange();
      if (!ownsCurrentSession(owner)) return;
      if (notice === null) showSuccessToast(t("integration.toast.revoked"));
      setRevokeTarget(null);
    },
    onSettled: () => inFlight.current.delete("revoke"),
  });

  const saveIds = useMutation({
    mutationFn: (input: { target: IntegrationClient; checkIds: string[]; owner: SessionBoundary }) =>
      setIntegrationClientCheckIds(input.target.id, input.checkIds),
    onSuccess: async (_client, { owner }) => {
      if (!ownsCurrentSession(owner)) return;
      await queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
      if (!ownsCurrentSession(owner)) return;
      showSuccessToast(t("integration.toast.saved"));
      setEditTarget(null);
    },
    onSettled: () => inFlight.current.delete("saveIds"),
  });

  const discount = useMutation({
    mutationFn: (input: { target: IntegrationClient; discounted: boolean; owner: SessionBoundary }) =>
      setIntegrationClientResultsDiscount(input.target.id, input.discounted),
    onSuccess: async (_client, { discounted, owner }) => {
      if (!ownsCurrentSession(owner)) return;
      // The status of every record may have moved: the rule pages and entity rules read it fresh.
      await refreshAfterChange();
      if (!ownsCurrentSession(owner)) return;
      showSuccessToast(t(discounted ? "integration.toast.discounted" : "integration.toast.counted"));
      setDiscountTarget(null);
    },
    onSettled: () => inFlight.current.delete("discount"),
  });

  const { reset: resetCreate } = create;
  const { reset: resetRevoke } = revoke;
  const { reset: resetSaveIds } = saveIds;
  const { reset: resetDiscount } = discount;

  useEffect(() => subscribeAuthLifecycle(() => {
    // The one-time key and every pending form/modal belong to the login family that created
    // them. The shell may stay mounted across a cross-tab admin-to-admin replacement.
    setPage(1);
    setPageSize(20);
    setName("");
    setScope("read");
    setCheckIds([]);
    setCheckIdsTouched(false);
    setCreated(null);
    setRevokeTarget(null);
    setRevokeAlsoDiscount(false);
    setRevokedNotice(null);
    setEditTarget(null);
    setEditCheckIds([]);
    setDiscountTarget(null);
    inFlight.current.clear();
    resetCreate();
    resetRevoke();
    resetSaveIds();
    resetDiscount();
  }), [resetCreate, resetRevoke, resetSaveIds, resetDiscount]);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["integrationClients", page, pageSize],
    queryFn: () => listIntegrationClients(page, pageSize),
    placeholderData: keepPreviousData,
    enabled: admin,
  });

  if (!admin) return <Navigate to="/" replace />;

  const trimmedName = name.trim();
  const nameValid = trimmedName.length > 0 && trimmedName.length <= MAX_NAME && !/[\r\n]/.test(trimmedName);
  // A Report key must be bound to its check ids at creation; every other scope sends none.
  const createCheckIdsProblem = scope === "report" ? checkIdsProblem(checkIds) : null;

  function addClient() {
    if (!begin("create")) return;
    create.mutate({ name: trimmedName, scope, checkIds, owner: sessionBoundary() });
  }

  function revokeClient() {
    if (!revokeTarget) return;
    // A Report key may be discounted in the same step: the revoke FIRST (a failure leaves the key live and untouched), then the
    // discount (a failure leaves it revoked, which the page then says outright).
    const alsoDiscount = revokeAlsoDiscount && revokeTarget.scope === "report" && revokeTarget.resultsDiscountedAt == null;
    if (!begin("revoke")) return;
    revoke.mutate({ target: revokeTarget, alsoDiscount, owner: sessionBoundary() });
  }

  function saveCheckIds() {
    if (!editTarget || checkIdsProblem(editCheckIds) !== null) return;
    if (!begin("saveIds")) return;
    saveIds.mutate({ target: editTarget, checkIds: editCheckIds, owner: sessionBoundary() });
  }

  function changeDiscount() {
    if (!discountTarget || !begin("discount")) return;
    discount.mutate({
      target: discountTarget,
      discounted: discountTarget.resultsDiscountedAt == null,
      owner: sessionBoundary(),
    });
  }

  const total = data?.total ?? 0;

  return (
    <Stack gap="md">
      <PageHeader title={t("integration.title")} description={t("integration.hint")} />

      {revokedNotice && (
        <Alert color="red" variant="light" title={t("integration.revokedNoticeTitle")} withCloseButton onClose={() => setRevokedNotice(null)}>
          {revokedNotice}
        </Alert>
      )}

      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <Group align="flex-end" gap="md" wrap="wrap">
            <TextInput
              label={t("integration.name")}
              value={name}
              onChange={(event) => {
                setName(event.currentTarget.value);
                if (create.isError) create.reset();
              }}
              maxLength={MAX_NAME}
              description={charCountDescription(name.length, MAX_NAME)}
              w={280}
            />
            <Select
              label={t("integration.scope")}
              description={t("integration.scopeHint")}
              data={[
                { value: "read", label: t("integration.scopeRead") },
                { value: "write", label: t("integration.scopeWrite") },
                // `rules` (Hammurabi's key) and `report` (a conformance runner's key, 2.41.0) only while
                // ADR conformance is on.
                ...(conformanceEnabled
                  ? [
                      { value: "rules", label: t("integration.scopeRules") },
                      { value: "report", label: t("integration.scopeReport") },
                    ]
                  : []),
              ]}
              value={scope}
              onChange={(value) => setScope((value as IntegrationScope | null) ?? "read")}
              allowDeselect={false}
              w={280}
            />
            {scope === "report" && (
              <TagsInput
                label={t("integration.checkIds")}
                description={t("integration.checkIdsHint")}
                value={checkIds}
                onChange={(value) => {
                  setCheckIds(value);
                  setCheckIdsTouched(true);
                  if (create.isError) create.reset();
                }}
                splitChars={[",", " "]}
                maxTags={MAX_CHECK_IDS}
                error={checkIdsTouched && createCheckIdsProblem ? t(createCheckIdsProblem) : undefined}
                w={420}
              />
            )}
            <Button
              leftSection={<IconPlus size={16} />}
              onClick={addClient}
              loading={create.isPending}
              disabled={!nameValid || createCheckIdsProblem !== null}
            >
              {t("integration.addClient")}
            </Button>
          </Group>
          {create.isError && (
            <Alert color="red" variant="light">
              {saveErrorMessage(create.error, t, {
                forbidden: "integration.error.permission",
                invalid: "integration.error.invalidName",
                failedStatus: "integration.error.createFailedStatus",
                failed: "integration.error.createFailed",
              })}
            </Alert>
          )}
        </Stack>
      </Paper>

      {created && (
        <Alert
          key={created.client.id}
          color="orange"
          variant="light"
          title={t("integration.keyPanelTitle", { name: created.client.name })}
          withCloseButton
          closeButtonLabel={t("common.action.close")}
          onClose={() => setCreated(null)}
          styles={{ body: { minWidth: 0 }, title: { overflowWrap: "anywhere" } }}
        >
          <Stack gap="xs">
            <Text size="sm">{t("integration.keyPanelWarning")}</Text>
            <RevealablePassword password={created.apiKey} copyLabel={t("integration.copyKey")} />
          </Stack>
        </Alert>
      )}

      {isError && (
        <Alert color="red" variant="light" title={t("integration.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <Table.ScrollContainer minWidth={760}>
        <DataTable label={t("integration.title")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("integration.name")}</Table.Th>
              <Table.Th>{t("integration.column.status")}</Table.Th>
              <Table.Th>{t("integration.column.scope")}</Table.Th>
              <Table.Th>{t("integration.column.checkIds")}</Table.Th>
              <Table.Th>{t("integration.column.createdBy")}</Table.Th>
              <Table.Th>{t("integration.column.lastUsed")}</Table.Th>
              <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isLoading && !data ? (
              <TableLoadingRow colSpan={COLUMN_COUNT} />
            ) : data && data.items.length > 0 ? (
              data.items.map((client) => (
                <Table.Tr key={client.id}>
                  <Table.Td><Text size="sm" fw={500}>{client.name}</Text></Table.Td>
                  <Table.Td>
                    <Group gap={4} wrap="wrap">
                      <Badge variant="light" color={client.revoked ? "gray" : "teal"} size="sm">
                        {t(client.revoked ? "integration.status.revoked" : "integration.status.active")}
                      </Badge>
                      {client.resultsDiscountedAt != null && (
                        <Badge variant="light" color="orange" size="sm">
                          {t("integration.resultsDiscounted")}
                        </Badge>
                      )}
                    </Group>
                  </Table.Td>
                  <Table.Td>
                    <ScopeBadge scope={client.scope} />
                  </Table.Td>
                  <Table.Td>
                    <CheckIdsCell client={client} />
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm">{client.createdByName}</Text>
                    <Text size="xs" c="dimmed">{formatDateTime(client.createdAt, i18n.language)}</Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c={client.lastUsedAt == null ? "dimmed" : undefined}>
                      {client.lastUsedAt == null
                        ? t("integration.neverUsed")
                        : formatDateTime(client.lastUsedAt, i18n.language)}
                    </Text>
                  </Table.Td>
                  <Table.Td style={{ width: 1 }} ta="right">
                    {(!client.revoked || client.scope === "report") && (
                      <RowActionsMenu label={t("common.table.operationsAria", { name: client.name })}>
                        {!client.revoked && client.scope === "report" && (
                          <Menu.Item
                            leftSection={<IconListCheck size={14} />}
                            aria-label={t("integration.editCheckIdsAria", { name: client.name })}
                            onClick={() => {
                              saveIds.reset();
                              setEditCheckIds(client.checkIds ?? []);
                              setEditTarget(client);
                            }}
                          >
                            {t("integration.editCheckIds")}
                          </Menu.Item>
                        )}
                        {client.scope === "report" && (
                          <Menu.Item
                            leftSection={client.resultsDiscountedAt == null ? <IconEyeOff size={14} /> : <IconRotate size={14} />}
                            aria-label={t(
                              client.resultsDiscountedAt == null ? "integration.discountResultsAria" : "integration.countResultsAria",
                              { name: client.name },
                            )}
                            onClick={() => {
                              discount.reset();
                              setDiscountTarget(client);
                            }}
                          >
                            {t(client.resultsDiscountedAt == null ? "integration.discountResults" : "integration.countResults")}
                          </Menu.Item>
                        )}
                        {!client.revoked && (
                          <Menu.Item
                            color="red"
                            leftSection={<IconKeyOff size={14} />}
                            aria-label={t("integration.revokeAria", { name: client.name })}
                            onClick={() => {
                              revoke.reset();
                              setRevokeAlsoDiscount(false);
                              setRevokeTarget(client);
                            }}
                          >
                            {t("integration.revoke")}
                          </Menu.Item>
                        )}
                      </RowActionsMenu>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={COLUMN_COUNT}>
                  <EmptyState icon={IconKey} label={t("integration.empty")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>

      <PaginationBar
        total={total}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={(size) => { setPageSize(size); setPage(1); }}
      />

      <Modal
        opened={revokeTarget !== null}
        onClose={() => { if (!revoke.isPending) setRevokeTarget(null); }}
        title={t("integration.revokeTitle")}
        centered
      >
        <Stack gap="md">
          {revokeTarget && <Text>{t("integration.revokeMessage", { name: revokeTarget.name })}</Text>}
          {revokeTarget?.scope === "report" && revokeTarget.resultsDiscountedAt == null && (
            <Checkbox
              label={t("integration.revokeAlsoDiscount")}
              checked={revokeAlsoDiscount}
              onChange={(event) => setRevokeAlsoDiscount(event.currentTarget.checked)}
              disabled={revoke.isPending}
            />
          )}
          {revoke.isError && (
            <Alert color="red" variant="light" title={t("integration.revokeFailed")}>
              {saveErrorMessage(revoke.error, t, {
                forbidden: "integration.error.permission",
                notFound: "integration.error.gone",
                conflict: "integration.error.alreadyRevoked",
                failedStatus: "integration.error.revokeFailedStatus",
                failed: "integration.error.revokeFailed",
              })}
            </Alert>
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={() => setRevokeTarget(null)} disabled={revoke.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button color="red" onClick={revokeClient} loading={revoke.isPending}>
              {t("integration.revoke")}
            </Button>
          </Group>
        </Stack>
      </Modal>

      <Modal
        opened={editTarget !== null}
        onClose={() => { if (!saveIds.isPending) setEditTarget(null); }}
        title={t("integration.editCheckIdsTitle")}
        centered
      >
        <Stack gap="md">
          {editTarget && <Text size="sm" fw={500}>{editTarget.name}</Text>}
          <TagsInput
            label={t("integration.checkIds")}
            description={t("integration.checkIdsHint")}
            value={editCheckIds}
            onChange={(value) => { setEditCheckIds(value); if (saveIds.isError) saveIds.reset(); }}
            splitChars={[",", " "]}
            maxTags={MAX_CHECK_IDS}
            error={checkIdsProblem(editCheckIds) ? t(checkIdsProblem(editCheckIds) as ParseKeys) : undefined}
            disabled={saveIds.isPending}
          />
          {saveIds.isError && (
            <Alert color="red" variant="light">
              {saveErrorMessage(saveIds.error, t, {
                forbidden: "integration.error.permission",
                notFound: "integration.error.gone",
                conflict: "integration.error.notEditable",
                invalid: "integration.error.invalidCheckIds",
                failedStatus: "integration.error.saveFailedStatus",
                failed: "integration.error.saveFailed",
              })}
            </Alert>
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={() => setEditTarget(null)} disabled={saveIds.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button onClick={saveCheckIds} loading={saveIds.isPending} disabled={checkIdsProblem(editCheckIds) !== null}>
              {t("common.action.save")}
            </Button>
          </Group>
        </Stack>
      </Modal>

      <Modal
        opened={discountTarget !== null}
        onClose={() => { if (!discount.isPending) setDiscountTarget(null); }}
        title={t(discountTarget?.resultsDiscountedAt == null ? "integration.discountTitle" : "integration.countTitle")}
        centered
      >
        <Stack gap="md">
          {discountTarget && (
            <Text>
              {t(discountTarget.resultsDiscountedAt == null ? "integration.discountMessage" : "integration.countMessage", {
                name: discountTarget.name,
              })}
            </Text>
          )}
          {discount.isError && (
            <Alert color="red" variant="light">
              {saveErrorMessage(discount.error, t, {
                forbidden: "integration.error.permission",
                notFound: "integration.error.gone",
                conflict: "integration.error.notEditable",
                failedStatus: "integration.error.saveFailedStatus",
                failed: "integration.error.saveFailed",
              })}
            </Alert>
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={() => setDiscountTarget(null)} disabled={discount.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button onClick={changeDiscount} loading={discount.isPending}>
              {t(discountTarget?.resultsDiscountedAt == null ? "integration.discountResults" : "integration.countResults")}
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  );
}

/**
 * The Check ids column: a Report key's bound ids as gray badges, or an orange "Unrestricted" badge for a Report key created
 * before 2.45.0 (`checkIds` null: it may still name any check id); a dash for every other scope.
 */
function CheckIdsCell({ client }: { client: IntegrationClient }) {
  const { t } = useTranslation();
  if (client.scope !== "report") return <Text size="sm" c="dimmed">—</Text>;
  if (client.checkIds == null) {
    return (
      <Badge variant="light" color="orange" size="sm" title={t("integration.unrestrictedHint")}>
        {t("integration.unrestricted")}
      </Badge>
    );
  }
  return (
    <Group gap={4} wrap="wrap" maw={320}>
      {client.checkIds.map((id) => (
        <Badge key={id} variant="light" color="gray" size="sm" tt="none">
          {id}
        </Badge>
      ))}
    </Group>
  );
}

/** The Scope column badge. A scope this build does not know (a newer server) shows its raw text in a neutral badge rather than crashing the page. */
function ScopeBadge({ scope }: { scope: string }) {
  const { t } = useTranslation();
  const known = Object.hasOwn(SCOPE_BADGES, scope) ? SCOPE_BADGES[scope as IntegrationScope] : undefined;
  return (
    <Badge variant="light" color={known?.color ?? "gray"} size="sm">
      {known ? t(known.label) : scope}
    </Badge>
  );
}
