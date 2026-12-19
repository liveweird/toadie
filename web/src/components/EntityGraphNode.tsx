import { memo } from "react";
import { Badge, Group, Stack, Text, Tooltip } from "@mantine/core";
import { Handle, Position, type NodeProps } from "@xyflow/react";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { LaidOutNode } from "../utils/graphLayout";
import { asTier } from "../utils/tiers";
import { COLLAPSED_FACE_STYLE, GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, STATUS_STYLE } from "../utils/graphLayout";
import EntityFindingsBadge from "./EntityFindingsBadge";
import GraphFoldToggle from "./GraphFoldToggle";
import ReviewStatusIcon from "./ReviewStatusIcon";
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
 * { exact: true })`), a neutral blueprint badge, and `EntityFindingsBadge`. A node that anchors an
 * expanded frame uses a subtle surface tint while its named frame and fold control convey the
 * same topology without relying on colour alone. Every entity node
 * navigates to its editor (`editEntityPath`), so — unlike the catalog graph's MISSING nodes —
 * there is no non-interactive variant: every drawn entity node is `role="button"`. The fold
 * pill (`GraphFoldToggle`, shared with `CatalogGraphNode`) is a SIBLING of the face, never a
 * child — the same axe `nested-interactive` rule.
 */
function EntityGraphNode({ data }: NodeProps<LaidOutNode<EntityGraphNodeApi>>) {
  const node = data.apiNode;
  const fold = data.fold;
  // The owning blueprint's fill-in tier, stamped on the node data by the page (2.18.0).
  const tier = asTier(data.tier);
  // The review status, stamped on the node data by the page's decoration step (2.74.0) from the
  // page's one overlay request; absent while it is pending, failed or the entity is current.
  const review = data.review === "DUE" || data.review === "OVERDUE" ? data.review : undefined;
  return (
    <div style={{ position: "relative", width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT }}>
      <Handle type="target" position={Position.Left} />
      {/* Named by its visible face (title, identifier, blueprint), not an "Open …" label that would
          not contain that text (WCAG 2.5.3, axe label-content-name-mismatch). */}
      <div
        role="button"
        tabIndex={0}
        className={classes.entityGraphNodeFace}
        data-frame-root={data.frameRoot === true}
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
          background: "var(--entity-graph-node-face-background)",
          ...(fold?.collapsed ? COLLAPSED_FACE_STYLE.STORED : {}),
        }}
      >
        {/* The marker has a tooltip of its own, so it sits outside the details tooltip's target: one opens, never both. */}
        <Group gap={4} wrap="nowrap" align="center">
          <Tooltip label={<NodeTooltipLabel node={node} />} multiline w={240} withArrow position="top">
            <Text size="sm" fw={600} truncate style={{ flex: 1, minWidth: 0 }}>
              {node.title}
            </Text>
          </Tooltip>
          <ReviewStatusIcon status={review} />
        </Group>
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
