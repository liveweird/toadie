import { Loader, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { EntitySource, EntitySourceRemoteState } from "../api/entitySources";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/** Abbreviated commit id shown beside the date (the full id stays in the title). */
const SHORT_REVISION = 7;

/**
 * The "Last modified in repository" cell (2.64.0): the committer date of the last commit that touched the file, as "5 minutes ago"
 * with the absolute time as the title, and the short commit id beneath. A state without a commit (an address never looked up, a
 * failed check with nothing remembered) reads an em dash; a failed check that still remembers the last good commit shows it dimmed
 * with when it was read.
 */
export default function EntitySourceModified({
  reference,
  remote,
}: {
  reference: EntitySource["reference"];
  remote: { state: EntitySourceRemoteState | undefined; loading: boolean };
}) {
  const { t, i18n } = useTranslation();
  if (!reference.file) return <Dash />;
  // Decorative: the Status cell beside it announces the check.
  if (remote.loading) return <Loader size="xs" aria-hidden />;
  const state = remote.state;
  if (state?.committedAt == null) return <Dash />;
  const stale = state.status !== "OK";
  return (
    <Stack gap={2}>
      <Text size="sm" c={stale ? "dimmed" : undefined} title={formatDateTime(state.committedAt, i18n.language)}>
        {relativeTimeAgo(state.committedAt, i18n.language)}
      </Text>
      {state.revision != null && (
        <Text size="xs" c="dimmed" ff="monospace" title={state.revision}>
          {state.revision.slice(0, SHORT_REVISION)}
        </Text>
      )}
      {stale && (
        <Text size="xs" c="dimmed">
          {t("entitySources.remote.readAt", { when: formatDateTime(state.checkedAt, i18n.language) })}
        </Text>
      )}
    </Stack>
  );
}

function Dash() {
  return (
    <Text size="sm" c="dimmed">
      —
    </Text>
  );
}
