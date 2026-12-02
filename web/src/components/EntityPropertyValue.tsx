import { Code, Group, Stack, Text } from "@mantine/core";
import type { PropertyDefinitionWire } from "../utils/entityForm";
import { plainValueText, propertyDisplay } from "../utils/entityView";
import { TEAM_BLUEPRINT } from "../utils/systemBlueprints";
import EntityComputedValue from "./EntityComputedValue";
import EntityRefLink from "./EntityRefLink";
import ExternalValueLink from "./ExternalValueLink";

/**
 * One stored property VALUE on the read-only entity page (2.44.0), shaped by its blueprint
 * definition (`utils/entityView.ts#propertyDisplay`): unset is a dimmed dash; `url`/`labeled-url`
 * values are links ONLY when `httpLink` accepts them (a `javascript:` value is plain text);
 * `format: team` values link to the team's page; `yaml`/`markdown`/`proto` are a code block, never
 * rendered as Markdown; the rest goes through `EntityComputedValue`. With [plain] (the field
 * carries a finding) the value is dimmed text and nothing is a link.
 */
export default function EntityPropertyValue({
  value,
  definition,
  plain = false,
}: {
  value: unknown;
  definition: PropertyDefinitionWire;
  plain?: boolean;
}) {
  const display = propertyDisplay(value, definition);

  if (display.kind === "unset") return <Text c="dimmed">—</Text>;
  if (plain) {
    return (
      <Text size="sm" c="dimmed" style={{ overflowWrap: "anywhere" }}>
        {plainValueText(value)}
      </Text>
    );
  }
  switch (display.kind) {
    case "links":
      return (
        <Stack gap={2}>
          {display.items.map((item, index) => (
            <ExternalValueLink key={index} item={item} />
          ))}
        </Stack>
      );
    case "teams":
      return (
        <Group gap="sm">
          {display.values.map((team) => (
            <EntityRefLink key={team} blueprint={TEAM_BLUEPRINT} identifier={team} />
          ))}
        </Group>
      );
    case "code":
      return (
        <Code block style={{ maxWidth: "100%", overflowX: "auto" }}>
          {display.text}
        </Code>
      );
    default:
      return (
        <EntityComputedValue
          value={display.value}
          definition={{ colorized: display.colors !== undefined, colors: display.colors }}
        />
      );
  }
}
