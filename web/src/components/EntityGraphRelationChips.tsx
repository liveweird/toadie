import { useTranslation } from "react-i18next";
import { Chip } from "@mantine/core";
import CaptionedChipGroup from "./CaptionedChipGroup";

/**
 * The Entity graph's relation chips (gray, captioned): every relation starts ON — the fold chips
 * are a separate, unpersisted dimension from the filters (the Render page's own posture), so new
 * relations always start shown. `disabled` holds the relations switched OFF.
 */
export default function EntityGraphRelationChips({
  relations,
  disabled,
  onDisabledChange,
}: {
  relations: readonly string[];
  disabled: ReadonlySet<string>;
  onDisabledChange: (disabled: Set<string>) => void;
}) {
  const { t } = useTranslation();
  return (
    <Chip.Group
      multiple
      value={relations.filter((r) => !disabled.has(r))}
      onChange={(values) => onDisabledChange(new Set(relations.filter((r) => !values.includes(r))))}
    >
      <CaptionedChipGroup label={t("entityGraph.relationsLabel")}>
        {relations.map((relation) => (
          <Chip key={relation} value={relation} size="xs" color="gray">
            {relation}
          </Chip>
        ))}
      </CaptionedChipGroup>
    </Chip.Group>
  );
}
