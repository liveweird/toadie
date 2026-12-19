import type { ReactNode } from "react";
import { Badge, Loader, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { EntitySource, EntitySourceRemoteState } from "../api/entitySources";
import { formatDateTime } from "../utils/relativeTime";
import EntitySourceStatus from "./EntitySourceStatus";

type Remote = { state: EntitySourceRemoteState | undefined; loading: boolean; failed: boolean };

/**
 * The Status cell of a location (2.64.0). An address that is not one repository file (a repository or tree page, another host) is
 * never looked up, so it keeps the text-only status of `EntitySourceStatus`. A repository file shows what the remote check
 * found: orange "Changed in repository", gray "Up to date" (with "by commit date" when no recorded commit id could be compared),
 * gray for pinned, unknown, rate-limited, unavailable or turned off by the administrator (2.67.0), red for not found or no access. A
 * known change stays orange when a later check fails, with the failure beneath. The meaning is always in the words,
 * never the colour alone.
 */
export default function EntitySourceRemoteStatus({ reference, remote }: { reference: EntitySource["reference"]; remote: Remote }) {
  const { t, i18n } = useTranslation();
  if (!reference.file) return <EntitySourceStatus reference={reference} />;
  if (remote.loading) return <Loader size="xs" role="status" aria-label={t("entitySources.remote.checking")} />;
  const failureText = (failed: EntitySourceRemoteState) => {
    switch (failed.status) {
      case "NOT_FOUND":
      case "FORBIDDEN":
        return t("entitySources.remote.notFound");
      case "RATE_LIMITED":
        return t("entitySources.remote.rateLimited");
      case "UNAVAILABLE":
        return t("entitySources.remote.unavailable");
      default:
        return null;
    }
  };
  const state = remote.state;
  if (state === undefined) {
    return (
      <Badge variant="light" color="gray" size="sm" tt="none">
        {t("entitySources.remote.unavailable")}
      </Badge>
    );
  }
  // A change already known outlives a check that failed: the server still compares the last good commit.
  const failure = failureText(state);
  if (state.change === "CHANGED") {
    return (
      <Stack gap={2} align="flex-start">
        <Badge variant="light" color="orange" size="sm" tt="none">
          {t("entitySources.remote.changed")}
        </Badge>
        {state.changeBasis === "DATE" && <Note>{t("entitySources.remote.byDate")}</Note>}
        {failure && <Note>{failure}</Note>}
      </Stack>
    );
  }
  switch (state.status) {
    case "NOT_FOUND":
    case "FORBIDDEN":
      return (
        <Badge variant="light" color="red" size="sm" tt="none">
          {failure}
        </Badge>
      );
    case "PINNED":
      return <Gray label={t("entitySources.remote.pinned")} />;
    case "RATE_LIMITED":
      return (
        <Stack gap={2} align="flex-start">
          <Gray label={t("entitySources.remote.rateLimited")} />
          {state.retryAt != null && (
            <Note>{t("entitySources.remote.nextCheck", { when: formatDateTime(state.retryAt, i18n.language) })}</Note>
          )}
        </Stack>
      );
    case "UNAVAILABLE":
      return <Gray label={t("entitySources.remote.unavailable")} />;
    case "DISABLED":
      return (
        <Stack gap={2} align="flex-start">
          <Gray label={t("entitySources.remote.disabled")} />
          <Note>{t("entitySources.remote.disabledHint")}</Note>
        </Stack>
      );
    case "NOT_A_FILE":
    case "UNSUPPORTED_HOST":
      return <EntitySourceStatus reference={reference} />;
    case "OK":
      break;
  }
  if (state.change === "UNCHANGED") {
    return <Gray label={state.changeBasis === "DATE" ? t("entitySources.remote.upToDateByDate") : t("entitySources.remote.upToDate")} />;
  }
  return (
    <Stack gap={2} align="flex-start">
      <Gray label={t("entitySources.remote.unknown")} />
      <Note>{t("entitySources.remote.unknownHint")}</Note>
    </Stack>
  );
}

function Note({ children }: { children: ReactNode }) {
  return (
    <Text size="xs" c="dimmed">
      {children}
    </Text>
  );
}

function Gray({ label }: { label: string }) {
  return (
    <Badge variant="light" color="gray" size="sm" tt="none">
      {label}
    </Badge>
  );
}
