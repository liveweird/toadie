import { useDebouncedValue } from "@mantine/hooks";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { listEntities, type Entity } from "../api/entities";

/** Rows a picker's dropdown shows — one server page, never the whole target pool. */
const ENTITY_OPTION_PAGE_SIZE = 50;
/** One shared array, so "no rows yet" is referentially stable across renders. */
const NO_ITEMS: Entity[] = [];
/** How long typing must pause before the server is asked (the other filter texts use 300). */
const SEARCH_DEBOUNCE_MS = 250;

/**
 * The lazy, server-searched options behind an entity-reference picker (2.50.0): ONE
 * `listEntities` call — the first {@link ENTITY_OPTION_PAGE_SIZE} entities of `blueprint`
 * whose identifier or title contains the (debounced) `query`, sorted by identifier. `enabled`
 * is the caller's "the dropdown has been opened" gate: until then nothing is requested, so an
 * editor with a dozen pickers opens without loading a single target pool.
 *
 * The previous result stays on screen while the next one loads (`keepPreviousData`, but never
 * across a blueprint change), so typing does not flash an empty list. `unfiltered` is true only
 * when the rows on hand answer an EMPTY query — the one case where `total === 0` means the
 * target blueprint has no entities at all. The eager whole-pool `useEntityOptions` stays for the
 * Team filters and exports, which need every row.
 */
export function useEntityOptionSearch(
  blueprint: string,
  query: string,
  enabled: boolean,
): {
  items: Entity[];
  /** The server's match count for the query — may exceed `items.length`. */
  total: number;
  loading: boolean;
  error: boolean;
  unfiltered: boolean;
} {
  const trimmed = blueprint.trim();
  const [debounced] = useDebouncedValue(query.trim(), SEARCH_DEBOUNCE_MS);
  const { data, isLoading, isError, isPlaceholderData } = useQuery({
    queryKey: ["entities", "options", trimmed, "search", debounced],
    queryFn: () =>
      listEntities({
        blueprint: trimmed,
        q: debounced || undefined,
        page: 1,
        pageSize: ENTITY_OPTION_PAGE_SIZE,
        sort: "identifier",
      }),
    enabled: enabled && trimmed !== "",
    staleTime: 60 * 1000,
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[2] === trimmed ? keepPreviousData(previous) : undefined,
  });
  return {
    items: data?.items ?? NO_ITEMS,
    total: data?.total ?? 0,
    loading: isLoading,
    error: isError,
    unfiltered: debounced === "" && !isPlaceholderData,
  };
}
