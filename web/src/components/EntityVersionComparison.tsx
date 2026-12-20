import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate } from "react-router-dom";
import { Alert, Button, Group, SegmentedControl, Select, Stack, Switch, Text, Title } from "@mantine/core";
import { IconRestore } from "@tabler/icons-react";
import type { Blueprint } from "../api/blueprints";
import { ApiError } from "../api/http";
import { useEntityVersion } from "../hooks/useEntityVersions";
import { describeVersion, diffVersions, versionDocumentJson } from "../utils/entityVersionDiff";
import { fieldOf } from "../utils/entityFieldHistory";
import { entityVersionsPath, keepsFocus } from "../utils/entityLinks";
import type { ResolvedComparison } from "../utils/entityVersions";
import { loadErrorMessage } from "../utils/saveError";
import { diffLines } from "../utils/yamlDiff";
import EntityVersionFieldDiff from "./EntityVersionFieldDiff";
import LoadingBlock from "./LoadingBlock";
import YamlDiffView from "./YamlDiffView";

type ViewMode = "fields" | "json";

/** The server saying a version is not stored (a delete or a prune raced the page). */
function isNotStored(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404;
}

/**
 * The comparison of two stored versions (2.70.0): two labelled pickers (older, newer), a Fields | JSON
 * switch, a switch for the unchanged fields, a summary line and the body. Everything is URL-driven —
 * a pick navigates to the address that names the pair — so the address in the bar is always the
 * comparison on screen. After a navigation the heading takes focus and the summary (a polite live
 * region) says what is shown. The oldest stored version, or an entity with one, shows its own content
 * with the note that nothing earlier is stored.
 */
export default function EntityVersionComparison({
  entityId,
  blueprint,
  identifier,
  storedVersions,
  resolved,
  onRestore,
}: {
  entityId: number;
  blueprint: Blueprint;
  identifier: string;
  /** Every stored version number, any order. */
  storedVersions: number[];
  resolved: ResolvedComparison;
  /** Opens the restore dialog (2.78.0): a button for each shown version that is not the current one. */
  onRestore: (version: number) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { search, state } = useLocation();
  const [view, setView] = useState<ViewMode>("fields");
  const [showUnchanged, setShowUnchanged] = useState(false);

  const olderQuery = useEntityVersion(entityId, resolved.older);
  const newerQuery = useEntityVersion(entityId, resolved.newer);

  const headingRef = useRef<HTMLHeadingElement>(null);
  // Only a change of the compared pair moves focus here: choosing a field (2.71.0) has its own heading to land on.
  const pairInAddress = (() => {
    const params = new URLSearchParams(search);
    return `${params.get("from") ?? ""}|${params.get("to") ?? ""}`;
  })();
  const lastPair = useRef(pairInAddress);
  useEffect(() => {
    // Only a navigation the user made moves focus — never the first render, never a background refetch.
    if (lastPair.current === pairInAddress) return;
    lastPair.current = pairInAddress;
    // A caller that places focus itself says so: this effect can run after it.
    if (!keepsFocus(state)) headingRef.current?.focus();
  }, [pairInAddress, state]);

  const olderData = olderQuery.data;
  const newerData = newerQuery.data;
  const comparison = useMemo(
    () => (olderData && newerData ? diffVersions(olderData, newerData, blueprint) : null),
    [olderData, newerData, blueprint],
  );
  const single = useMemo(
    () => (resolved.older === null && newerData ? describeVersion(newerData, blueprint) : null),
    [resolved.older, newerData, blueprint],
  );
  const jsonDiff = useMemo(
    () => (view === "json" && olderData && newerData ? diffLines(versionDocumentJson(olderData), versionDocumentJson(newerData)) : null),
    [view, olderData, newerData],
  );

  const ascending = [...storedVersions].sort((a, b) => a - b);
  const current = ascending.at(-1);
  const optionFor = (version: number) => ({
    value: String(version),
    label: t(version === current ? "entityVersions.comparison.optionCurrent" : "entityVersions.comparison.option", { version }),
  });
  const field = fieldOf(new URLSearchParams(search));
  const go = (from: number | null, to: number | null) =>
    void navigate(entityVersionsPath(blueprint.identifier, identifier, { from, to, field }));
  // 2.71.0: each row links to that field's history, keeping the pair on screen in the address.
  const historyTo = (path: string) =>
    entityVersionsPath(blueprint.identifier, identifier, { from: resolved.older, to: resolved.newer, field: path });

  const { older, newer } = resolved;
  const changedCount = comparison ? comparison.counts.added + comparison.counts.removed + comparison.counts.changed : 0;
  const pairKnown = older !== null && newer !== null;
  // One live region says what is on screen: the pair and its count, or the single version with nothing earlier.
  const summary =
    comparison && pairKnown
      ? t("entityVersions.comparison.summary", { older, newer, count: changedCount })
      : single && newer !== null
        ? t("entityVersions.comparison.single", { version: newer })
        : null;
  const skipsVersions = older !== null && newer !== null && newer - older > 1;

  const failed = [olderQuery, newerQuery].find((q) => q.isError);
  const renderBody = (): ReactNode => {
    if (newer === null) return null;
    if (olderQuery.isLoading || newerQuery.isLoading) return <LoadingBlock />;
    if (failed !== undefined) {
      return isNotStored(failed.error) ? (
        <Alert color="orange" variant="light">
          {t("entityVersions.comparison.missing", { version: failed === olderQuery && older !== null ? older : newer })}
        </Alert>
      ) : (
        <Alert color="red" variant="light">
          {loadErrorMessage(failed.error, t)}
        </Alert>
      );
    }
    if (single) {
      return (
        <EntityVersionFieldDiff fields={single} blueprint={blueprint} older={null} newer={newer} showUnchanged historyTo={historyTo} />
      );
    }
    if (!comparison || older === null) return null;
    if (view === "json" && jsonDiff) {
      return (
        <YamlDiffView
          diff={jsonDiff}
          label={t("entityVersions.comparison.jsonLabel", { older, newer })}
          fallbackLabels={{
            tooLarge: t("entityVersions.comparison.jsonTooLarge"),
            stored: t("entityVersions.comparison.jsonOldLabel", { version: older }),
            replacement: t("entityVersions.comparison.jsonNewLabel", { version: newer }),
          }}
        />
      );
    }
    return (
      <Stack gap="md">
        {changedCount === 0 && (
          <Stack gap={2}>
            <Text size="sm" fw={500}>
              {t("entityVersions.comparison.noDifference")}
            </Text>
            <Text size="sm" c="dimmed">
              {t("entityVersions.comparison.noDifferenceHint")}
            </Text>
          </Stack>
        )}
        <EntityVersionFieldDiff
          fields={comparison.fields}
          blueprint={blueprint}
          older={older}
          newer={newer}
          showUnchanged={showUnchanged}
          historyTo={historyTo}
          pinnedPath={field}
        />
      </Stack>
    );
  };

  return (
    <Stack gap="md">
      <Title order={3} tabIndex={-1} ref={headingRef} className="mantine-focus-auto">
        {t("entityVersions.comparison.title")}
      </Title>
      {resolved.missing.map((version) => (
        <Alert key={version} color="orange" variant="light">
          {t("entityVersions.comparison.missing", { version })}
        </Alert>
      ))}
      {newer !== null && (
        <Group align="flex-end" gap="md" wrap="wrap">
          {older !== null && (
            <Select
              label={t("entityVersions.comparison.older")}
              data={ascending.filter((v) => v < newer).map(optionFor)}
              value={String(older)}
              onChange={(value) => value && go(Number(value), newer)}
              allowDeselect={false}
              w={190}
            />
          )}
          {ascending.length > 1 && (
            <Select
              label={t("entityVersions.comparison.newer")}
              data={ascending.filter((v) => older === null || v > older).map(optionFor)}
              value={String(newer)}
              onChange={(value) => value && go(older, Number(value))}
              allowDeselect={false}
              w={190}
            />
          )}
          {pairKnown && (
            <SegmentedControl
              aria-label={t("entityVersions.comparison.view")}
              value={view}
              onChange={(value) => setView(value === "json" ? "json" : "fields")}
              data={[
                { value: "fields", label: t("entityVersions.comparison.viewFields") },
                { value: "json", label: t("entityVersions.comparison.viewJson") },
              ]}
            />
          )}
          {pairKnown && view === "fields" && comparison !== null && comparison.counts.unchanged > 0 && (
            <Switch
              checked={showUnchanged}
              onChange={(event) => setShowUnchanged(event.currentTarget.checked)}
              label={t("entityVersions.comparison.showUnchanged", { count: comparison.counts.unchanged })}
            />
          )}
          {[older, newer]
            .filter((version): version is number => version !== null && version !== current)
            .map((version) => (
              <Button key={version} variant="default" leftSection={<IconRestore size={14} />} onClick={() => onRestore(version)}>
                {t("entityVersions.restore.action", { version })}
              </Button>
            ))}
        </Group>
      )}
      <Text size="sm" role="status" aria-live="polite" c="dimmed" mih="1.2em">
        {summary}
      </Text>
      {skipsVersions && (
        <Text size="xs" c="dimmed">
          {t("entityVersions.comparison.countNote")}
        </Text>
      )}
      {renderBody()}
    </Stack>
  );
}
