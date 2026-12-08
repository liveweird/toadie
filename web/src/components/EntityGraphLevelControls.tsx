import { Button, Checkbox, Group, Popover, ScrollArea, Select, Stack, Text } from "@mantine/core";
import { IconLayersIntersect, IconZoomScan } from "@tabler/icons-react";
import { useMemo, useRef } from "react";
import { useTranslation } from "react-i18next";
import type { EntityGraphLevelOption } from "../utils/entityGraphLevels";

type Props = {
  levels: readonly EntityGraphLevelOption[];
  visibleFrameLevels: ReadonlySet<string> | null;
  onFrameLevelChange: (id: string, visible: boolean) => void;
  zoomLevel: string | null;
  onZoomLevelChange: (id: string | null) => void;
};

/** Compact, fork-aware controls for the Entity graph title row. */
export default function EntityGraphLevelControls({
  levels,
  visibleFrameLevels,
  onFrameLevelChange,
  zoomLevel,
  onZoomLevelChange,
}: Props) {
  const { t } = useTranslation();
  const zoomInput = useRef<HTMLInputElement>(null);
  const options = useMemo(() => {
    const baseLabels = levels.map((level) => {
      const path = level.path.length > 0 ? level.path.join(" › ") : level.title;
      return level.recursive ? t("entityGraph.levelControls.recursive", { path }) : path;
    });
    const occurrences = new Map<string, number>();
    baseLabels.forEach((label) => occurrences.set(label, (occurrences.get(label) ?? 0) + 1));

    return levels.map((level, index) => {
      const baseLabel = baseLabels[index];
      return {
        value: level.value,
        label: occurrences.get(baseLabel) === 1 ? baseLabel : `${baseLabel} (${level.value})`,
      };
    });
  }, [levels, t]);

  if (levels.length === 0) return null;

  const visibleCount = visibleFrameLevels === null
    ? levels.length
    : levels.filter((level) => visibleFrameLevels.has(level.value)).length;
  const selectedLabel = options.find((option) => option.value === zoomLevel)?.label;

  return (
    <Group gap="xs" wrap="wrap" miw={0}>
      <Popover position="bottom-start" shadow="md" withArrow trapFocus returnFocus>
        <Popover.Target>
          <Button
            size="xs"
            variant="default"
            leftSection={<IconLayersIntersect size={14} />}
            rightSection={<span>{visibleCount}/{levels.length}</span>}
          >
            {t("entityGraph.levelControls.frames")}
          </Button>
        </Popover.Target>
        <Popover.Dropdown maw="min(28rem, calc(100vw - 2rem))">
          <ScrollArea.Autosize mah="min(50dvh, 20rem)" offsetScrollbars>
            <Stack gap={0}>
              {options.map((option) => (
                <Checkbox
                  key={option.value}
                  size="xs"
                  label={option.label}
                  checked={visibleFrameLevels === null || visibleFrameLevels.has(option.value)}
                  onChange={(event) => onFrameLevelChange(option.value, event.currentTarget.checked)}
                  styles={{
                    body: { minHeight: 44, alignItems: "stretch" },
                    inner: { alignSelf: "center" },
                    labelWrapper: { flex: 1 },
                    label: {
                      alignItems: "center",
                      display: "flex",
                      minHeight: 44,
                      overflowWrap: "anywhere",
                    },
                  }}
                />
              ))}
            </Stack>
          </ScrollArea.Autosize>
        </Popover.Dropdown>
      </Popover>

      <Select
        ref={zoomInput}
        size="xs"
        w={280}
        maw="100%"
        style={{ flex: "1 1 14rem" }}
        aria-label={t("entityGraph.levelControls.zoom")}
        title={selectedLabel}
        placeholder={t("entityGraph.levelControls.zoom")}
        leftSection={<IconZoomScan size={14} />}
        data={options}
        value={zoomLevel}
        onChange={onZoomLevelChange}
        searchable
        clearable
        clearButtonProps={{
          "aria-label": t("entityGraph.levelControls.clearZoom"),
          "aria-hidden": false,
          tabIndex: 0,
        }}
        onClear={() => zoomInput.current?.focus()}
        nothingFoundMessage={t("entityGraph.levelControls.noMatches")}
        maxDropdownHeight={280}
        renderOption={({ option }) => (
          <Text size="xs" style={{ whiteSpace: "normal", overflowWrap: "anywhere" }}>
            {option.label}
          </Text>
        )}
      />
    </Group>
  );
}
