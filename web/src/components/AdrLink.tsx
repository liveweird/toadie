import { Anchor, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { isHttpUrl } from "../utils/conformance";

/**
 * The link out to an ADR in Hammurabi. `url` comes from another application: it is used ONLY as
 * the `href` of an anchor (React escapes it, never as markup), only when it is an http(s)
 * address, and the new tab gets no opener or referrer. Anything else shows as plain dimmed text.
 */
export default function AdrLink({ url, adrKey }: { url: string; adrKey: string }) {
  const { t } = useTranslation();
  if (!isHttpUrl(url)) {
    return (
      <Text size="sm" c="dimmed">
        {url}
      </Text>
    );
  }
  return (
    <Anchor
      href={url}
      target="_blank"
      rel="noreferrer"
      size="sm"
      aria-label={t("conformance.openAdrAria", { key: adrKey })}
      style={{ display: "inline-flex", alignItems: "center", gap: 4 }}
    >
      {t("conformance.openAdr")}
      <IconExternalLink size={14} aria-hidden="true" />
    </Anchor>
  );
}
