import { useTranslation } from "react-i18next";
import { Button, Group, SegmentedControl } from "@mantine/core";
import EntityGraphLegend from "./EntityGraphLegend";
import TopLevelBadge from "./TopLevelBadge";

export type LayoutMode = "auto" | "manual";

/**
 * The Entity graph toolbar's layout row: the Auto/Manual switch, Reset layout (Manual only),
 * Expand all, the "Top level" badge while the large-graph overlay is on, and the Legend. The page
 * decides WHEN each applies; this only renders it.
 */
export default function EntityGraphLayoutControls({
  mode,
  layoutReady,
  onModeChange,
  onResetPositions,
  expandAll,
  onClearTopLevel,
}: {
  mode: LayoutMode;
  /** The layout document loaded: mode, reset and drag stay disabled until then. */
  layoutReady: boolean;
  onModeChange: (mode: LayoutMode) => void;
  onResetPositions: () => void;
  /** `null` hides Expand all (nothing drawn is collapsed, or a Zoom level is chosen). */
  expandAll: { disabled: boolean; onClick: () => void } | null;
  /** `null` while the "Top level" overlay is off. */
  onClearTopLevel: (() => void) | null;
}) {
  const { t } = useTranslation();
  return (
    <Group gap="xs" wrap="wrap">
      <SegmentedControl
        size="xs"
        value={mode}
        disabled={!layoutReady}
        onChange={(value) => onModeChange(value as LayoutMode)}
        data={[
          { value: "auto", label: t("entityGraph.layoutMode.auto") },
          { value: "manual", label: t("entityGraph.layoutMode.manual") },
        ]}
        aria-label={t("entityGraph.layoutMode.label")}
      />
      {mode === "manual" && (
        <Button variant="default" size="xs" disabled={!layoutReady} onClick={onResetPositions}>
          {t("entityGraph.resetLayout")}
        </Button>
      )}
      {expandAll && (
        <Button variant="default" size="xs" disabled={expandAll.disabled} onClick={expandAll.onClick}>
          {t("entityGraph.expandAll")}
        </Button>
      )}
      {onClearTopLevel && <TopLevelBadge onClear={onClearTopLevel} />}
      <EntityGraphLegend />
    </Group>
  );
}
