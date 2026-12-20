import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { getEntityGraph, type EntityGraph } from "../api/entities";
import { queryProblemDiagnostics } from "../utils/queryDiagnostics";
import type { useEntityGraphFilterState } from "./useEntityGraphFilterState";
import type { useEntityQuery } from "./useEntityQuery";
import { useQueryDiagnostics } from "./useQueryDiagnostics";

/**
 * The Entity graph and hierarchy pages' shared RUN of a query: `GET /api/v1/entities/graph` for the
 * filters' values and the applied query text, plus the diagnostics the query bar shows for it. The
 * pages used to carry this block twice, byte for byte.
 */
export function useEntityGraphQuery(
  filters: Pick<ReturnType<typeof useEntityGraphFilterState>, "values" | "ready" | "noBlueprints">,
  query: Pick<ReturnType<typeof useEntityQuery>, "draft" | "applied">,
) {
  const { diagnostics: liveDiagnostics } = useQueryDiagnostics(query.draft);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["entities", "graph", filters.values, query.applied],
    queryFn: () => getEntityGraph({ ...filters.values, query: query.applied || undefined }),
    enabled: filters.ready && !filters.noBlueprints,
    placeholderData: keepPreviousData,
  });
  // `enabled: false` (every blueprint hidden, or the registry still resolving a stored hidden
  // list — `filters.ready`) does not clear a cached `keepPreviousData` result, so every derived
  // shaping reads THIS, never `data` directly, or toggling every blueprint off would keep
  // showing the last-fetched graph.
  const graph: EntityGraph | undefined = filters.ready && !filters.noBlueprints ? data : undefined;

  // The last RUN query's own diagnostics (a real EntityQueryInvalid 400) win over the live
  // typing-check ones — they're authoritative for the text that was actually applied, and
  // their presence also means the generic load-failed Alert below stays suppressed.
  // A refused run carries `diagnostics`; they describe the APPLIED text, so the bar shows them
  // only while the draft still equals it (afterwards the live check takes over — the run's
  // positions would land on the wrong characters), but the generic load-failed alert stays
  // suppressed either way: the failure is the query, and the bar is its error surface.
  const refusedRun = isError ? queryProblemDiagnostics(error) : [];
  const runDiagnostics = query.draft === query.applied ? refusedRun : [];
  const diagnostics = runDiagnostics.length > 0 ? runDiagnostics : liveDiagnostics;
  const appliedCount = query.applied ? (filters.noBlueprints ? 0 : graph?.nodes.length) : undefined;

  return { graph, isLoading, isError, error, refusedRun, runDiagnostics, diagnostics, appliedCount };
}
