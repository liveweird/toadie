import type { ReactNode } from "react";
import { Stack, Text, type StackProps } from "@mantine/core";

/**
 * A dimmed caption over a value: the header facts of the entity-source and conformance-rule pages. `align`
 * is Mantine's `Stack` alignment — left unset the value stretches (the entity source), `"flex-start"` hugs it (the rule).
 */
export default function Fact({ label, align, children }: { label: string; align?: StackProps["align"]; children: ReactNode }) {
  return (
    <Stack gap={2} align={align}>
      <Text size="xs" c="dimmed">
        {label}
      </Text>
      {children}
    </Stack>
  );
}
