import { Badge, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { EntitySource } from "../api/entitySources";

/**
 * What a location's address is, read from its text alone (2.63.0 — no request is ever made to it): a GitHub or GitLab file, a
 * GitHub or GitLab address that is NOT one file (a repository or tree page — with the hint on what to do instead), or any other
 * host, which is never tracked. All three are the neutral gray of the app's colour vocabulary: none is a defect, and the
 * meaning is carried by the words, never the colour.
 */
export default function EntitySourceStatus({ reference }: { reference: EntitySource["reference"] }) {
  const { t } = useTranslation();
  if (reference.provider === "OTHER") {
    return (
      <Badge variant="light" color="gray" size="sm" tt="none">
        {t("entitySources.status.notTracked")}
      </Badge>
    );
  }
  if (reference.file) {
    return (
      <Badge variant="light" color="gray" size="sm" tt="none">
        {t("entitySources.status.file")}
      </Badge>
    );
  }
  return (
    <Stack gap={4} align="flex-start">
      <Badge variant="light" color="gray" size="sm" tt="none">
        {t("entitySources.status.notAFile")}
      </Badge>
      <Text size="xs" c="dimmed">
        {t("entitySources.status.notAFileHint")}
      </Text>
    </Stack>
  );
}
