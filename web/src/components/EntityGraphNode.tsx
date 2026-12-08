import { memo } from "react";
import { useTranslation } from "react-i18next";
import { Badge, Group, Stack, Text, Tooltip } from "@mantine/core";
import { Handle, Position, type NodeProps } from "@xyflow/react";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { LaidOutNode } from "../utils/graphLayout";
import { asTier } from "../utils/tiers";
import { COLLAPSED_FACE_STYLE, GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, STATUS_STYLE } from "../utils/graphLayout";
import EntityFindingsBadge from "./EntityFindingsBadge";
import GraphFoldToggle from "./GraphFoldToggle";
import TierDot from "./TierDot";
import classes from "../theme.module.css";

/** What the fixed-width node cannot show: the identifier, blueprint, and icon. */
function NodeTooltipLabel({ node }: { node: EntityGraphNodeApi }) {
  return (
    <Stack gap={4}>
      <Text size="sm" fw={600}>
        {node.title}
      </Text>
      <Text size="xs" ff="monospace">
        {node.identifier}
      </Text>
      <Text size="xs" c="dimmed">
        {node.blueprintTitle}
      </Text>
      {node.icon && (
        <Text size="xs" c="dimmed">
          {node.icon}
        </Text>
      )}
    </Stack>
  );
}

/**
 * The Entity graph page's node (v1.25.0): title (truncated, with the tooltip above), the
 * identifier in monospace as ONE intact text node (the e2e locators' `getByText(identifier,
 * { exact: true })`), a neutral blueprint badge, and `EntityFindingsBadge`. A selected hierarchy
 * root also carries a compact neutral Root badge beside its title; it is plain text, not another
 * interactive control. Every entity node
 * navigates to its editor (`editEntityPath`), so — unlike the catalog graph's MISSING nodes —
 * there is no non-interactive variant: every drawn entity node is `role="button"`. The fold
 * pill (`GraphFoldToggle`, shared with `CatalogGraphNode`) is a SIBLING of the face, never a
 * child — the same axe `nested-interactive` rule.
 */
function EntityGraphNode({ data }: NodeProps<LaidOutNode<EntityGraphNodeApi>>) {
  const { t } = useTranslation();
  const node = data.apiNode;
  const fold = data.fold;
  // The owning blueprint's fill-in tier, stamped on the node data by the page (2.18.0).
  const tier = asTier(data.tier);
  return (
    <div style={{ position: "relative", width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT }}>
      <Handle type="target" position={Position.Left} />
      {/* Named by its visible face (title, identifier, blueprint), not an "Open …" label that would
          not contain that text (WCAG 2.5.3, axe label-content-name-mismatch). */}
      <div
        role="button"
        tabIndex={0}
        onKeyDown={(event) => {
          if (event.key === "Enter" || event.key === " ") {
            event.preventDefault();
            event.currentTarget.click();
          }
        }}
        style={{
          width: "100%",
          height: "100%",
          borderRadius: "var(--mantine-radius-md)",
          padding: fold ? "8px 36px 8px 12px" : "8px 12px",
          overflow: "hidden",
          cursor: "pointer",
          ...STATUS_STYLE.STORED,
          ...(fold?.collapsed ? COLLAPSED_FACE_STYLE.STORED : {}),
        }}
      >
        <Tooltip label={<NodeTooltipLabel node={node} />} multiline w={240} withArrow position="top">
          <Group gap={4} wrap="nowrap" align="center">
            <Text size="sm" fw={600} truncate style={{ flex: 1, minWidth: 0 }}>
              {node.title}
            </Text>
            {data.hierarchyRoot === true && (
              <Badge
                variant="outline"
                color="gray"
                size="xs"
                px={5}
                // Visually lead the row so the variable-width collapsed fold pill, anchored on
                // the right, can never cover this marker. DOM order stays title then marker, so
                // the entity face's accessible name still begins with its full title.
                style={{ flex: "0 0 auto", order: -1 }}
              >
                {t("entityGraph.rootMarker")}
              </Badge>
            )}
          </Group>
        </Tooltip>
        <Group gap={6} wrap="nowrap" align="center" mt={2}>
          <Text size="xs" ff="monospace" truncate className={classes.entityGraphIdentifier}>
            {node.identifier}
          </Text>
          <Badge
            variant="light"
            color="gray"
            size="xs"
            className={classes.entityGraphBlueprintBadge}
            leftSection={tier === null ? undefined : <TierDot tier={tier} />}
          >
            {node.blueprintTitle}
          </Badge>
          <EntityFindingsBadge findings={node.findings} />
        </Group>
      </div>
      {fold && <GraphFoldToggle name={node.title} fold={fold} />}
      <Handle type="source" position={Position.Right} />
    </div>
  );
}

export default memo(EntityGraphNode);
