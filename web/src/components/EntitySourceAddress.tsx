import { ActionIcon, Anchor, Badge, Group, Text } from "@mantine/core";
import { IconExternalLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { EntitySource } from "../api/entitySources";
import { httpLink } from "../utils/conformance";

/**
 * A source location's address (2.63.0): the stored text (wrapping anywhere, never cut), the provider badge for GitHub and GitLab
 * and — only when `httpLink` accepts the address — an icon link out to it that opens a new tab without an opener or referrer.
 * `to` makes the text itself the link to the location's details (the list); without it the text is plain (the details header).
 * The address reaches an `href` ONLY through `httpLink`: a stored value is never trusted as a link.
 */
export default function EntitySourceAddress({ source, to }: { source: Pick<EntitySource, "sourceUrl" | "reference">; to?: string }) {
  const { t } = useTranslation();
  const link = httpLink(source.sourceUrl);
  const { provider } = source.reference;
  return (
    <Group gap="xs" wrap="nowrap" align="flex-start" style={{ minWidth: 0 }}>
      {to === undefined ? (
        <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere", minWidth: 0 }}>
          {source.sourceUrl}
        </Text>
      ) : (
        <Anchor component={RouterLink} to={to} size="sm" ff="monospace" style={{ overflowWrap: "anywhere", minWidth: 0 }}>
          {source.sourceUrl}
        </Anchor>
      )}
      {provider !== "OTHER" && (
        <Badge variant="light" color="gray" size="sm" tt="none" style={{ flexShrink: 0 }}>
          {provider === "GITHUB" ? t("entitySources.provider.github") : t("entitySources.provider.gitlab")}
        </Badge>
      )}
      {link !== null && (
        <ActionIcon
          component="a"
          href={link.href}
          target="_blank"
          rel="noreferrer"
          size="sm"
          aria-label={t("entitySources.openAria", { host: link.host })}
          style={{ flexShrink: 0 }}
        >
          <IconExternalLink size={14} aria-hidden="true" />
        </ActionIcon>
      )}
    </Group>
  );
}
