import { useMemo, useState } from "react";
import { Autocomplete, Fieldset, Stack, Text, type AutocompleteProps, type ComboboxItem } from "@mantine/core";
import type { UseFormReturnType } from "@mantine/form";
import { useTranslation } from "react-i18next";
import { useKnownEntitySources } from "../hooks/useEntitySources";
import { BELOW_INPUT } from "../utils/charCount";
import type { EntityFormValues } from "../utils/entityForm";
import { MAX_SOURCE_URL_LENGTH, sourceUrlToStore } from "../utils/sourceUrl";

/** How many suggestions the open list shows at once; typing narrows them. */
const SHOWN = 20;

/**
 * The entity editor's Source URL (2.91.0): `SourceFieldset` with the addresses other entities already use as suggestions, so an entity
 * can join an existing source without a second spelling of it. Any other address may still be typed. The suggestions are loaded when the
 * field is first opened and filtered here; what is typed never leaves the browser until the save.
 */
export default function EntitySourceFieldset({ form }: { form: UseFormReturnType<EntityFormValues> }) {
  const { t } = useTranslation();
  const [opened, setOpened] = useState(false);
  const known = useKnownEntitySources(opened);
  const items = known.data;
  const counts = useMemo(() => new Map((items ?? []).map((source) => [source.sourceUrl, source.entityCount])), [items]);
  const addresses = useMemo(() => [...counts.keys()], [counts]);
  // The address the entity was loaded with, empty for a new one: keeping it is not joining anything.
  const storedSourceUrl = form.getInitialValues().sourceUrl;
  const target = sourceUrlToStore(form.values.sourceUrl, storedSourceUrl, addresses);
  const joined = target === undefined || target === storedSourceUrl ? undefined : counts.get(target);

  const renderOption: AutocompleteProps["renderOption"] = ({ option }) => (
    <Stack gap={0}>
      <Text size="sm" style={{ overflowWrap: "anywhere" }}>
        {option.value}
      </Text>
      <Text size="xs" c="dimmed">
        {t("entities.source.usedBy", { count: counts.get(option.value) ?? 0 })}
      </Text>
    </Stack>
  );
  // A field that already holds a complete known address offers the others too, instead of only itself.
  const filter: AutocompleteProps["filter"] = ({ options, search, limit }) => {
    const query = search.trim().toLowerCase();
    const all = options as ComboboxItem[];
    const matching = counts.has(search.trim()) ? all : all.filter((option) => option.value.toLowerCase().includes(query));
    return matching.slice(0, limit);
  };

  return (
    <Fieldset legend={t("entities.section.source")}>
      <Stack gap="xs">
        <Autocomplete
          label={t("entities.field.sourceUrl")}
          placeholder="https://raw.githubusercontent.com/acme/service/main/entity.json"
          maxLength={MAX_SOURCE_URL_LENGTH}
          description={t("entities.hint.sourceUrl")}
          inputWrapperOrder={[...BELOW_INPUT]}
          data={addresses}
          limit={SHOWN}
          filter={filter}
          renderOption={renderOption}
          onDropdownOpen={() => setOpened(true)}
          {...form.getInputProps("sourceUrl")}
        />
        {joined !== undefined && (
          <Text size="sm" role="status">
            {t("entities.source.joins", { count: joined })}
          </Text>
        )}
      </Stack>
    </Fieldset>
  );
}
