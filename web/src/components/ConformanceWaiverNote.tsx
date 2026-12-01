import { Anchor, Group, Stack, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ConformanceWaiver } from "../api/conformance";
import { daysUntilDue, formatUtcDate, httpLink } from "../utils/conformance";

/**
 * The waiver behind an `EXEMPT` row (2.42.0): "Waived until {date}" with the days left, the reason, who approved it and a
 * link to the waiver in Hammurabi. Everything in a waiver comes from another application: `reason` and `approvedBy` are
 * plain React text (the reason pre-wrapped, never `<Trans>`, Markdown or HTML) inside a `<bdi>`, so a bidirectional
 * control in the third-party text cannot reorder the translated words around it, and the `url` is ONLY ever an anchor's `href` — and
 * only when the raw text starts `http://` or `https://` (`httpLink`); the anchor shows a fixed label plus the HOST, never
 * the address itself (which may carry invisible characters). A waiver whose address fails that check shows no link at all.
 * `until` is the last exempt day (UTC, inclusive): "ends today" on that day, never a negative count.
 */
export default function ConformanceWaiverNote({ waiver }: { waiver: ConformanceWaiver }) {
  const { t, i18n } = useTranslation();
  const days = daysUntilDue(waiver.until);
  const link = httpLink(waiver.url);
  return (
    <Stack gap={2} align="flex-start" data-waiver-note>
      <Group gap={6} wrap="wrap">
        <Text size="xs" fw={500}>
          {t("conformance.waiver.until", { date: formatUtcDate(waiver.until, i18n.language) })}
        </Text>
        {days !== null && days >= 0 && (
          <Text size="xs" c="dimmed">
            {days === 0 ? t("conformance.waiver.endsToday") : t("conformance.waiver.daysLeft", { count: days })}
          </Text>
        )}
      </Group>
      <Text size="sm" style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>
        <bdi>{waiver.reason}</bdi>
      </Text>
      <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
        {t("conformance.waiver.approvedBy")} <bdi>{waiver.approvedBy}</bdi>
      </Text>
      {link !== null && (
        <Anchor
          href={link.href}
          target="_blank"
          rel="noreferrer"
          size="xs"
          aria-label={t("conformance.waiver.openAria", { host: link.host })}
          style={{ display: "inline-flex", alignItems: "center", gap: 4, overflowWrap: "anywhere" }}
        >
          {t("conformance.waiver.open", { host: link.host })}
          <IconExternalLink size={12} aria-hidden="true" />
        </Anchor>
      )}
    </Stack>
  );
}
