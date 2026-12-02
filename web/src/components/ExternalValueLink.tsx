import { Anchor, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ExternalItem } from "../utils/entityView";

/**
 * A stored address as a link out (the `AdrLink` idiom): the `href` is the parser's normalised form
 * `httpLink` produced — this component never sees the raw value as an href — the new tab gets no
 * opener or referrer, and the accessible name carries the host. When the visible text is not the
 * address itself (a `labeled-url`'s display text), the real host follows it as a visible hint too, so a
 * label naming one site can never hide a link to another. An item `httpLink` refused (`link` is null) is
 * plain text, never an anchor.
 */
export default function ExternalValueLink({ item }: { item: ExternalItem }) {
  const { t } = useTranslation();
  const { link, text } = item;
  if (link === null) return <span style={{ overflowWrap: "anywhere" }}>{text}</span>;
  return (
    <Anchor
      href={link.href}
      target="_blank"
      rel="noreferrer"
      size="sm"
      aria-label={t("entities.view.externalLinkAria", { text, host: link.host })}
      style={{ display: "inline-flex", alignItems: "center", gap: 4, overflowWrap: "anywhere" }}
    >
      {text}
      {text !== link.href && (
        <Text component="bdi" dir="ltr" size="xs" c="dimmed" aria-hidden="true">
          ({link.host})
        </Text>
      )}
      <IconExternalLink size={14} aria-hidden="true" />
    </Anchor>
  );
}
