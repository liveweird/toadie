import { MultiSelect, Select, type OptionsFilter } from "@mantine/core";
import type { GetInputPropsReturnType } from "@mantine/form";
import { useMemo, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { useEntityOptionSearch } from "../hooks/useEntityOptionSearch";
import type { Entity } from "../api/entities";

/** Joins an option's identifier and title in its label (`identifier — title`). */
const LABEL_SEPARATOR = " — ";

type FindingProps = { error?: ReactNode; classNames?: { input: string; error: string } };

type SharedProps = {
  /** The target blueprint identifier every option (and this field's value) resolves to. */
  target: string;
  label: ReactNode;
  description?: ReactNode;
  required?: boolean;
  /** Shown (in `description`) when the target search fails to load. */
  failedHint: string;
  /** Shown (in `description`) when the opened, unsearched target list is empty. */
  emptyHint: string;
  /** A soft finding's props (`utils/entityFieldFindings.ts`), spread LAST so it wins over
   *  `inputProps.error` — the plan's "finding props last" rule. Absent for fields that carry
   *  no findings (every `EntityRelationField` today). */
  findingProps?: FindingProps;
};

export type EntityOptionsSelectProps =
  | (SharedProps & { mode: "single"; inputProps: GetInputPropsReturnType; clearable?: boolean })
  | (SharedProps & { mode: "multi"; inputProps: GetInputPropsReturnType });

const labelOf = (e: Pick<Entity, "identifier" | "title">) => `${e.identifier}${LABEL_SEPARATOR}${e.title}`;
const labelsOf = (items: readonly Entity[]) => Object.fromEntries(items.map((e) => [e.identifier, labelOf(e)]));

/** The server already matched the rows it returned (identifier OR title, a different rule than
 *  the label-contains match), so the client never re-filters them — it only keeps the
 *  dropdown to the current result set, leaving the always-present selected values out of a
 *  search they do not match. */
const resultsOnly =
  (resultIds: ReadonlySet<string>): OptionsFilter =>
  ({ options }) =>
    options.filter((o) => "value" in o && resultIds.has(o.value));

/**
 * The server-searched Select/MultiSelect shared by every entity-reference picker: relation
 * fields (`EntityRelationField`), the team ownership picker (`EntityTeamField`), and `format:
 * team|user` properties (`EntityPropertyField`'s `ReferencePropertyField`). Since 2.50.0 it is
 * LAZY: nothing is requested until the dropdown is first opened, then
 * `useEntityOptionSearch` loads the first 50 entities of `target` (labelled `identifier —
 * title`) and re-asks the server as the user types — see `.claude/docs/web/entity-sources.md` "Entity reference
 * pickers". The current value(s) are ALWAYS in `data`, so they keep displaying and can be
 * deselected whether or not a search returned them (the registry-Select idiom used throughout
 * the app); a value no loaded result has carried yet shows its bare identifier.
 * A failed/empty/truncated search is advisory only — shown as a `description` hint, never a
 * blocker.
 *
 * `inputProps` is `form.getInputProps(...)`'s return value, spread first so `onBlur`/`onFocus`
 * (validate-on-blur) keep working; single mode then overrides `value`/`onChange` to bridge
 * Mantine's `string | null` Select contract onto the form's plain-string field. Mantine's
 * single Select writes the selected option's LABEL into its search box, so a search text that
 * is EXACTLY the value's displayed label (`identifier — title`, or the bare identifier while no
 * title is known) is the empty query, never sent as `q`; that label stays frozen while a search
 * is under way, so an arriving result cannot make Mantine overwrite what the user typed.
 */
export default function EntityOptionsSelect(props: EntityOptionsSelectProps) {
  const { t } = useTranslation();
  const { target, label, description, required, failedHint, emptyHint, findingProps, inputProps } = props;
  const [opened, setOpened] = useState(false);
  const [searchText, setSearchText] = useState("");

  const value: string[] = useMemo(() => {
    if (props.mode === "multi") return Array.isArray(inputProps.value) ? (inputProps.value as string[]) : [];
    const single = typeof inputProps.value === "string" ? inputProps.value.trim() : "";
    return single ? [single] : [];
  }, [props.mode, inputProps.value]);

  // Single mode: the selected value's DISPLAYED label. Mantine writes it into the search box
  // and re-writes the box whenever it changes, so while a search is under way it stays frozen
  // (a result that upgrades `zeta` to `zeta — Zeta Service` must not overwrite the typed text);
  // it only follows the freshest label while the box holds no query.
  const current = props.mode === "single" ? (value[0] ?? "") : "";
  const [shown, setShown] = useState({ value: current, label: current });
  // The box holding exactly the selection's displayed label is "no search", never sent as `q`.
  const query = current && shown.value === current && searchText === shown.label ? "" : searchText.trim();

  const { items, total, loading, error, unfiltered } = useEntityOptionSearch(target, query, opened);
  const [seen, setSeen] = useState(() => ({ from: items, labels: labelsOf(items) }));
  const loaded = useMemo(() => new Map(items.map((e) => [e.identifier, labelOf(e)])), [items]);

  // Labels outlive the result that carried them: a picked value keeps `identifier — title`
  // after the next search replaces the rows, with no request of its own to resolve it. Folded in
  // DURING render (React's derive-state-from-props pattern), keyed on the rows' identity.
  if (seen.from !== items) setSeen({ from: items, labels: { ...seen.labels, ...labelsOf(items) } });

  const labelFor = (v: string) => loaded.get(v) ?? seen.labels[v] ?? v;
  if (props.mode === "single" && (shown.value !== current || (query === "" && shown.label !== labelFor(current)))) {
    setShown({ value: current, label: labelFor(current) });
  }
  const displayed = (v: string) => (v === current && shown.value === current ? shown.label : labelFor(v));

  const resultIds = useMemo(() => new Set(items.map((e) => e.identifier)), [items]);
  const selectedOnly = value.filter((v) => !resultIds.has(v));
  const data = [...items.map((e) => e.identifier), ...selectedOnly].map((v) => ({ value: v, label: displayed(v) }));

  let hint: string | undefined;
  if (opened && error) hint = failedHint;
  else if (opened && !loading && unfiltered && total === 0) hint = emptyHint;
  else if (opened && total > items.length) {
    hint = t(unfiltered ? "entities.field.optionsTruncated" : "entities.field.optionsTruncatedSearch", { shown: items.length, total });
  }
  const described = description && hint ? <>{description}<br />{hint}</> : (description ?? hint);

  const shared = {
    label,
    description: described,
    required,
    searchable: true,
    data,
    filter: resultsOnly(resultIds),
    onDropdownOpen: () => setOpened(true),
    onSearchChange: setSearchText,
  };

  if (props.mode === "multi") {
    return <MultiSelect {...shared} {...inputProps} {...findingProps} />;
  }
  return (
    <Select
      {...shared}
      clearable={props.clearable ?? !required}
      {...inputProps}
      value={value[0] ?? null}
      onChange={(v) => inputProps.onChange(v ?? "")}
      {...findingProps}
    />
  );
}
