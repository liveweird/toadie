import { Anchor, Badge, Group, Stack, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ConformanceLatest, ConformanceRecordStatus } from "../api/conformance";
import { freshnessLine, httpsHost, reviewDue, verdictChip } from "../utils/conformance";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/**
 * A MANUAL record's review at a glance (2.40.0): the newest attestation's verdict, who gave it and
 * when, the evidence link and — when the row is a MANUAL one — the due text. The reporter and the
 * note are people's words: they are rendered as plain React text (never through `<Trans>`, whose
 * interpolation is unescaped here), the note pre-wrapped. The evidence address is used ONLY as the
 * `href` of an anchor, and only for an `https` address without credentials; the anchor shows a fixed
 * label plus the host, never the raw URL (which may be long, or carry a query the reviewer pasted).
 *
 * An AUTOMATED row (2.41.0, `mode`) shows the runner's newest result the same way — the verdict chip (an
 * `ERROR` is orange: the check could not run), the runner's client name as the reporter, the freshness line
 * ("Fresh until" / "Stale since", chosen by the status) and the runner's plain-text `message` — or "Not checked
 * yet" while there is none. Without `mode` a result-less, due-less row is a dash (the pre-2.41.0 shape).
 *
 * `discounted` (2.45.0) says the record's newest decisive runner result came from a DISCOUNTED report key and is ignored by the
 * status: a gray badge whose `title` explains it, shown beside whatever else the cell holds (an older honest result, or "Not checked yet").
 */
export default function ConformanceReviewCell({
  latest,
  dueOn = null,
  status,
  note,
  mode,
  freshUntil = null,
  message = null,
  discounted = false,
}: {
  latest: ConformanceLatest | null;
  dueOn?: string | null;
  status?: ConformanceRecordStatus;
  /** An attestation's own note — the history list passes it, the table cells do not. */
  note?: string;
  /** The rule's mode: an AUTOMATED row without a result reads "Not checked yet" instead of a dash. */
  mode?: "AUTOMATED" | "MANUAL";
  /** An AUTOMATED row's freshness instant (epoch millis); null until a decisive result exists. */
  freshUntil?: number | null;
  /** The runner's own message of `latest` — plain text, only the entity's Rules section passes it. */
  message?: string | null;
  /** The newest decisive runner result came from a discounted key and is ignored (the people's views only). */
  discounted?: boolean;
}) {
  const { t, i18n } = useTranslation();
  const due = status !== undefined ? reviewDue(status, dueOn, t) : null;
  const fresh =
    status !== undefined ? freshnessLine(status, freshUntil, t, (instant) => formatDateTime(instant, i18n.language)) : null;
  const automated = mode === "AUTOMATED";
  if (latest === null && dueOn === null && !automated && !discounted) {
    return (
      <Text size="sm" c="dimmed">
        —
      </Text>
    );
  }
  const host = latest?.evidenceUrl ? httpsHost(latest.evidenceUrl) : null;
  const chip = latest !== null ? verdictChip(latest.verdict, t) : null;
  return (
    <Stack gap={2} align="flex-start">
      {latest === null ? (
        <Text size="xs" c="dimmed">
          {t(automated ? "conformance.review.notChecked" : "conformance.review.never")}
        </Text>
      ) : (
        <>
          <Group gap={6} wrap="wrap">
            <Badge variant="light" color={chip?.color} size="sm" tt="none">
              {chip?.label}
            </Badge>
            <Text size="xs" c="dimmed" title={formatDateTime(latest.checkedAt, i18n.language)}>
              {t("conformance.review.byLine", {
                reporter: latest.reporter,
                when: relativeTimeAgo(latest.checkedAt, i18n.language),
              })}
            </Text>
          </Group>
          {host !== null && latest.evidenceUrl && (
            <Anchor
              href={latest.evidenceUrl}
              target="_blank"
              rel="noreferrer"
              size="xs"
              aria-label={t("conformance.review.evidenceAria", { host })}
              style={{ display: "inline-flex", alignItems: "center", gap: 4, overflowWrap: "anywhere" }}
            >
              {t("conformance.review.evidence", { host })}
              <IconExternalLink size={12} aria-hidden="true" />
            </Anchor>
          )}
          {note !== undefined && (
            <Text size="sm" style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>
              {note}
            </Text>
          )}
        </>
      )}
      {discounted && (
        <Badge variant="light" color="gray" size="sm" tt="none" title={t("conformance.review.discountedHint")}>
          {t("conformance.review.discounted")}
        </Badge>
      )}
      {message !== null && message !== "" && (
        <Text size="sm" style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>
          {message}
        </Text>
      )}
      {fresh !== null && (
        <Text size="xs" c={fresh.stale ? "orange.8" : "dimmed"}>
          {fresh.text}
        </Text>
      )}
      {due !== null && (
        <Text size="xs" c={due.overdue ? "orange.8" : "dimmed"}>
          {due.text}
        </Text>
      )}
    </Stack>
  );
}
