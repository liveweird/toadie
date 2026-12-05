import { memo } from "react";
import { Text } from "@mantine/core";
import { Handle, Position, type NodeProps } from "@xyflow/react";
import { useTranslation } from "react-i18next";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import { COLLAPSED_FACE_STYLE, GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, STATUS_STYLE, type LaidOutNode } from "../utils/graphLayout";
import GraphFoldToggle from "./GraphFoldToggle";

/**
 * The face of a synthetic GROUP root on the Entity graph's top-level view (2.51.0,
 * `utils/graphGroups.ts`): one blueprint's flat entities folded under one node. It is NOT an
 * entity — no link, no context menu, never dragged or saved — so unlike `EntityGraphNode` it is a
 * plain `role="group"` named "<Blueprint> group, N entities"; the shared fold toggle is a SIBLING
 * of that face (the axe `nested-interactive` rule) and expands the group in the top-level overlay.
 * The member count is the fold's own `descendants`, so it is the drawn count the pill shows too.
 */
function EntityGroupNode({ data }: NodeProps<LaidOutNode<EntityGraphNodeApi>>) {
  const { t } = useTranslation();
  const title = data.apiNode.blueprintTitle;
  const fold = data.fold;
  const count = fold?.descendants ?? 0;
  return (
    <div style={{ position: "relative", width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT }}>
      <Handle type="target" position={Position.Left} />
      <div
        role="group"
        aria-label={t("entityGraph.group.aria", { title, count })}
        style={{
          width: "100%",
          height: "100%",
          borderRadius: "var(--mantine-radius-md)",
          padding: "8px 36px 8px 12px",
          overflow: "hidden",
          ...STATUS_STYLE.STORED,
          background: "var(--mantine-color-default-hover)",
          ...(fold?.collapsed ? COLLAPSED_FACE_STYLE.STORED : {}),
        }}
      >
        <Text size="sm" fw={600} truncate>
          {title}
        </Text>
        <Text size="xs" c="dimmed" mt={2}>
          {t("entityGraph.group.count", { count })}
        </Text>
      </div>
      {fold && <GraphFoldToggle name={t("entityGraph.group.name", { title })} fold={fold} />}
      <Handle type="source" position={Position.Right} />
    </div>
  );
}

export default memo(EntityGroupNode);
