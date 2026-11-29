import { Anchor, Badge, Group, Stack, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ConformanceLatest, ConformanceRecordStatus } from "../api/conformance";
import { httpsHost, reviewDue } from "../utils/conformance";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/**
 * A MANUAL record's review at a glance (2.40.0): the newest attestation's verdict, who gave it and
 * when, the evidence link and — when the row is a MANUAL one — the due text. The reporter and the
 * note are people's words: they are rendered as plain React text (never through `<Trans>`, whose
 * interpolation is unescaped here), the note pre-wrapped. The evidence address is used ONLY as the
 * `href` of an anchor, and only for an `https` address without credentials; the anchor shows a fixed
 * label plus the host, never the raw URL (which may be long, or carry a query the reviewer pasted).
 * An AUTOMATED row (no attestation, no `dueOn`) reads as a dash.
 */
export default function ConformanceReviewCell({
  latest,
  dueOn = null,
  status,
  note,
}: {
  latest: ConformanceLatest | null;
  dueOn?: string | null;
  status?: ConformanceRecordStatus;
  /** An attestation's own note — the history list passes it, the table cells do not. */
  note?: string;
}) {
  const { t, i18n } = useTranslation();
  const due = status !== undefined ? reviewDue(status, dueOn, t) : null;
  if (latest === null && dueOn === null) {
    return (
      <Text size="sm" c="dimmed">
        —
      </Text>
    );
  }
  const host = latest?.evidenceUrl ? httpsHost(latest.evidenceUrl) : null;
  return (
    <Stack gap={2} align="flex-start">
      {latest === null ? (
        <Text size="xs" c="dimmed">
          {t("conformance.review.never")}
        </Text>
      ) : (
        <>
          <Group gap={6} wrap="wrap">
            <Badge variant="light" color={latest.verdict === "PASS" ? "teal" : "red"} size="sm" tt="none">
              {t(latest.verdict === "PASS" ? "conformance.review.verdict.PASS" : "conformance.review.verdict.FAIL")}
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
      {due !== null && (
        <Text size="xs" c={due.overdue ? "orange.8" : "dimmed"}>
          {due.text}
        </Text>
      )}
    </Stack>
  );
}
