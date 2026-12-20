import type { CSSProperties } from "react";
import { useTranslation } from "react-i18next";
import { Button, Group, Popover, Stack, Text } from "@mantine/core";
import { IconInfoCircle } from "@tabler/icons-react";
import { COLLAPSED_FACE_STYLE, FOLDED_EDGE_STYLE, STATUS_STYLE } from "../utils/graphLayout";
import { OWNERSHIP_EDGE_STYLE } from "../utils/entityGraph";

// Swatches borrow the node's own borders and shadows (STATUS_STYLE, COLLAPSED_FACE_STYLE),
// so the legend cannot lie.
const LEGEND: { key: "entity" | "collapsed"; style: CSSProperties }[] = [
  { key: "entity", style: { border: STATUS_STYLE.STORED.border } },
  { key: "collapsed", style: { border: STATUS_STYLE.STORED.border, ...COLLAPSED_FACE_STYLE.STORED } },
];

/** The Entity graph's Legend popover: the node faces and the three edge styles. */
export default function EntityGraphLegend() {
  const { t } = useTranslation();
  return (
    <Popover position="bottom-end" shadow="md" withArrow>
      <Popover.Target>
        <Button variant="subtle" size="xs" color="gray" leftSection={<IconInfoCircle size={14} />}>
          {t("entityGraph.legend.title")}
        </Button>
      </Popover.Target>
      <Popover.Dropdown>
        <Stack gap="xs">
          {LEGEND.map(({ key, style }) => (
            <Group key={key} gap={8} wrap="nowrap">
              <span
                style={{ width: 14, height: 14, borderRadius: 4, display: "inline-block", flexShrink: 0, ...style }}
              />
              <Text size="xs">{t(`entityGraph.legend.${key}`)}</Text>
            </Group>
          ))}
          <Group gap={8} wrap="nowrap">
            <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
              <line x1={0} y1={4} x2={14} y2={4} stroke="currentColor" strokeWidth={2} />
            </svg>
            <Text size="xs">{t("entityGraph.legend.hierarchyEdge")}</Text>
          </Group>
          <Group gap={8} wrap="nowrap">
            <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
              <line x1={0} y1={4} x2={14} y2={4} stroke="currentColor" strokeWidth={1.5} style={FOLDED_EDGE_STYLE} />
            </svg>
            <Text size="xs">{t("entityGraph.legend.folded")}</Text>
          </Group>
          <Group gap={8} wrap="nowrap">
            <svg width={14} height={8} aria-hidden="true" style={{ display: "inline-block", flexShrink: 0 }}>
              <line x1={0} y1={4} x2={14} y2={4} strokeWidth={1.5} style={OWNERSHIP_EDGE_STYLE} />
            </svg>
            <Text size="xs">{t("entityGraph.legend.ownershipEdge")}</Text>
          </Group>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}
