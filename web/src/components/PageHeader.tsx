import { type ReactNode } from "react";
import { Anchor, Group, Stack, Text, Title } from "@mantine/core";
import { IconArrowLeft } from "@tabler/icons-react";
import { Link as RouterLink, useLocation } from "react-router-dom";

/**
 * Every page's first row (v1.19.0): the title (an `order={2}` heading — the name tests and
 * the e2e accessibility scan locate pages by), an optional dimmed description, an optional
 * back link above the title, the page's primary action(s) right-aligned on the SAME row,
 * and an optional toolbar row underneath (the list pages' filter/lens/kind row). One
 * component, so a "New …" button can only ever be in one place.
 */
export default function PageHeader({
  title,
  titleMarker,
  description,
  backTo,
  actions,
  toolbar,
}: {
  title: string;
  /** A small marker right after the title (the review icon); beside the heading, never part of its name. */
  titleMarker?: ReactNode;
  description?: ReactNode;
  backTo?: { to: string; label: string };
  actions?: ReactNode;
  toolbar?: ReactNode;
}) {
  const { pathname } = useLocation();
  return (
    <Stack gap="sm">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
        {/* An identifier can be one long token: let it break, so it never widens a narrow page. */}
        <Stack gap={2} style={{ overflowWrap: "anywhere" }}>
          {backTo && (
            <Anchor component={RouterLink} to={backTo.to} size="xs" c="dimmed">
              <Group gap={4} wrap="nowrap" component="span">
                <IconArrowLeft size={12} />
                {backTo.label}
              </Group>
            </Anchor>
          )}
          <Group gap="xs" wrap="nowrap">
            <Title order={2} data-tour="page-heading" data-tour-path={pathname}>{title}</Title>
            {titleMarker}
          </Group>
          {description && (
            <Text c="dimmed" size="sm">
              {description}
            </Text>
          )}
        </Stack>
        {actions && (
          <Group gap="sm" wrap="wrap">
            {actions}
          </Group>
        )}
      </Group>
      {toolbar}
    </Stack>
  );
}
