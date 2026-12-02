import { Alert, Stack, Text } from "@mantine/core";
import type { EntityFinding } from "../api/entities";

/**
 * The orange findings Alert shared by the entity editor and the entity page (2.44.0): a [title],
 * one sentence of [body], then one `field: message` line per finding, the server's message
 * verbatim. The caller decides the wording (stale vs. just-rejected) and passes the deduped list.
 */
export default function EntityFindingsAlert({
  title,
  body,
  findings,
}: {
  title: string;
  body: string;
  findings: readonly EntityFinding[];
}) {
  return (
    <Alert color="orange" variant="light" title={title}>
      <Stack gap={4}>
        <Text size="sm">{body}</Text>
        {findings.map((finding, i) => (
          <Text size="sm" key={`${finding.field}-${finding.code}-${i}`}>
            {finding.field}: {finding.message}
          </Text>
        ))}
      </Stack>
    </Alert>
  );
}
