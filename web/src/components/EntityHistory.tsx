import { useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useQuery } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { Link as RouterLink } from "react-router-dom";
import { Anchor, Group, Text } from "@mantine/core";
import type { Blueprint } from "../api/blueprints";
import { listEntityEvents, type Entity, type EntityEvent } from "../api/entities";
import { isAdmin } from "../api/session";
import { useRedactEvent } from "../hooks/useRedactEvent";
import { actorName, fieldLabel } from "../utils/entityFieldLabels";
import { entityVersionsPath } from "../utils/entityLinks";
import { changedPaths, changeLine, recordsValues } from "../utils/eventChanges";
import { formatDateTime } from "../utils/relativeTime";
import EventTimeline from "./EventTimeline";
import RedactEventModal from "./RedactEventModal";

const PAGE_SIZE = 10;

/** The one localized sentence a timeline entry leads with. */
function describeEvent(event: EntityEvent, fields: string, t: TFunction): string {
  const { params } = event;
  switch (event.type) {
    case "CREATED":
      return params.origin === "import" ? t("entities.event.createdImport") : t("entities.event.created");
    case "UPDATED":
      if (params.origin === "import") return t("entities.event.updatedImport", { fields });
      if (params.origin === "import-deferred") return t("entities.event.updatedImportDeferred", { fields });
      if (params.origin === "bulk") return t("entities.event.updatedBulk", { fields });
      if (params.origin === "restore" && params.restoredVersion) {
        return t("entities.event.updatedRestore", { version: params.restoredVersion, fields });
      }
      if (params.origin === "cascade" && params.causeFrom && params.causeTo) {
        return t("entities.event.updatedCascade", {
          fields,
          blueprint: params.causeBlueprint ?? "",
          from: params.causeFrom,
          to: params.causeTo,
        });
      }
      return t("entities.event.updated", { fields });
    case "SYNCED":
      // 2.65.0: the user declined the file's change; only the stored baseline moved, so there are no changed fields to name.
      if (params.origin === "sync-kept-local") return t("entities.event.syncedKeptLocal");
      return fields ? t("entities.event.syncedChanges", { fields }) : t("entities.event.synced");
    case "REVIEWED":
      // 2.72.0: "mark as reviewed" changes no field; one row of a bulk mark carries `origin: bulk`.
      return params.origin === "bulk" ? t("entities.event.reviewedBulk") : t("entities.event.reviewed");
    case "DELETED":
      return t("entities.event.deleted");
    default:
      // Forward-compat: an event kind this client build doesn't know yet — show the raw type.
      return event.type;
  }
}

/** A positive whole number from a params string, else null (a malformed value adds no line). */
function positiveCount(value: string | undefined): number | null {
  const n = Number(value);
  return Number.isInteger(n) && n > 0 ? n : null;
}

/** The lines under the sentence: one per valued change, then the overflow, cascade and removed-values notes. */
function eventLines(event: EntityEvent, blueprint: Blueprint, t: TFunction, language: string): string[] {
  const lines = changedPaths(event.params)
    .map((path) => changeLine(event.params, path, fieldLabel(path, blueprint, t), t))
    .filter((line): line is string => line !== null);
  const more = positiveCount(event.params.more);
  if (more !== null) lines.push(t("entities.history.more", { count: more }));
  const cascaded = positiveCount(event.params.cascaded);
  if (cascaded !== null) lines.push(t("entities.history.cascaded", { count: cascaded }));
  const redactedAt = positiveCount(event.params.redactedAt);
  if (redactedAt !== null) lines.push(t("entities.redact.note", { date: formatDateTime(redactedAt, language) }));
  return lines;
}

/**
 * An entity's change history: the server's structural events rendered in the viewer's language,
 * newest first (server-ordered — never re-sorted here). The spinner / error / empty / Timeline
 * shell is the shared `EventTimeline`; this component keeps the query, the entity sentences and
 * the blueprint-aware field labels. Entities that predate the history carry no CREATED event, so
 * the last page closes with a footer naming who created the entity and when. An administrator can also remove the
 * values an entry recorded (2.79.0, `RedactEventModal`); the entry then says so.
 */
export default function EntityHistory({ entity, blueprint }: { entity: Entity; blueprint: Blueprint }) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(1);
  const { data, isLoading, isError, error } = useQuery({
    // Inside the ["entities"] prefix, so every entity mutation and sync refreshes the trail.
    queryKey: ["entities", "events", entity.id, page],
    queryFn: () => listEntityEvents(entity.id, page, PAGE_SIZE),
  });

  // The control that opened the dialog goes with the values, so focus moves to the history itself.
  const region = useRef<HTMLDivElement>(null);
  const redaction = useRedactEvent(entity.id, () => region.current?.focus());
  const admin = isAdmin();

  const lastPage = Math.max(1, Math.ceil((data?.total ?? 0) / PAGE_SIZE));
  const oldest = data?.items[data.items.length - 1];
  const preHistory = data !== undefined && page >= lastPage && (oldest === undefined || oldest.type !== "CREATED");
  const footer = preHistory ? (
    <Text size="sm" c="dimmed">
      {t("entities.history.preHistory", {
        name: actorName(entity.creatorName, entity.creatorDeleted, false, t),
        date: formatDateTime(entity.createdAt, i18n.language),
      })}
    </Text>
  ) : undefined;

  return (
    <div ref={region} tabIndex={-1} role="group" aria-label={t("common.history.title")} className="mantine-focus-auto">
      <EventTimeline
        items={data?.items.map((event) => {
          const fields = changedPaths(event.params)
            .map((path) => fieldLabel(path, blueprint, t))
            .join(", ");
          const who = actorName(event.userName, event.userDeleted, event.userServiceAccount, t);
          const removable = admin && recordsValues(event.params);
          return {
            key: event.id,
            title: describeEvent(event, fields, t),
            lines: eventLines(event, blueprint, t, i18n.language),
            who,
            when: event.timestamp,
            action:
              event.version === undefined && !removable ? undefined : (
                <Group gap="md">
                  {/* 2.71.0: only an entry whose version is still stored links to its comparison. */}
                  {event.version !== undefined && (
                    <Anchor
                      component={RouterLink}
                      to={entityVersionsPath(entity.blueprint, entity.identifier, { to: event.version })}
                      size="sm"
                      aria-label={t("entities.history.viewChangesAria", { version: event.version })}
                    >
                      {t("entities.history.viewChanges")}
                    </Anchor>
                  )}
                  {removable && (
                    <Anchor
                      component="button"
                      type="button"
                      size="sm"
                      aria-label={t("entities.redact.actionAria", {
                        date: formatDateTime(event.timestamp, i18n.language),
                        fields,
                      })}
                      onClick={() => redaction.request({ id: event.id, fields, who, when: event.timestamp })}
                    >
                      {t("entities.redact.action")}
                    </Anchor>
                  )}
                </Group>
              ),
          };
        })}
        isLoading={isLoading}
        isError={isError}
        error={error}
        emptyMessage={t("common.history.empty")}
        page={page}
        pageSize={PAGE_SIZE}
        total={data?.total ?? 0}
        onPageChange={setPage}
        footer={footer}
      />
      {admin && <RedactEventModal redaction={redaction} entityId={entity.id} linked={entity.sourceUrl != null} />}
    </div>
  );
}
