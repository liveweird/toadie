import { Anchor } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { httpLink } from "../utils/conformance";

/**
 * The link out to an ADR in Hammurabi. `url` comes from another application: it is used ONLY as the `href` of an anchor
 * (React escapes it, never as markup), and only when the raw text starts `http://` or `https://` and parses to a host
 * without credentials (`httpLink`, the waiver link's own gate). The anchor shows a fixed label plus the HOST, never the
 * address itself (which may carry invisible characters), and the new tab gets no opener or referrer. An address that fails
 * the check shows nothing clickable at all.
 */
export default function AdrLink({ url, adrKey }: { url: string; adrKey: string }) {
  const { t } = useTranslation();
  const link = httpLink(url);
  if (link === null) return null;
  return (
    <Anchor
      href={link.href}
      target="_blank"
      rel="noreferrer"
      size="sm"
      aria-label={t("conformance.openAdrAria", { key: adrKey, host: link.host })}
      style={{ display: "inline-flex", alignItems: "center", gap: 4, overflowWrap: "anywhere" }}
    >
      {t("conformance.openAdr", { host: link.host })}
      <IconExternalLink size={14} aria-hidden="true" />
    </Anchor>
  );
}
