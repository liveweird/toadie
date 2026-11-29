import { useQuery } from "@tanstack/react-query";
import { getConformanceStatus } from "../api/conformance";

/** The deployment flag changes only on a restart, so one read per five minutes is plenty. */
const STATUS_STALE_TIME_MS = 5 * 60 * 1000;

/**
 * The probe behind every piece of ADR-conformance UI (`GET /api/v1/conformance/status`, any
 * signed-in user): `enabled` is true only on a successful `{enabled: true}` answer, so while the
 * read is loading or after it failed the feature stays hidden. `loading` lets a page tell
 * "still asking" from "off", `isError` a failed probe from a definite "off". The `["conformance", …]` prefix is shared with the pages' own
 * queries; no SPA mutation touches it, and the auth boundary's cache clear empties it.
 */
export function useConformanceStatus(active = true): { enabled: boolean; loading: boolean; isError: boolean; refetch: () => void } {
  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: ["conformance", "status"],
    queryFn: getConformanceStatus,
    staleTime: STATUS_STALE_TIME_MS,
    enabled: active,
  });
  return { enabled: data?.enabled === true, loading: isLoading, isError, refetch: () => void refetch() };
}

/** Whether ADR conformance is on — `false` while loading and after an error. `active = false` skips the probe (a page that never shows the feature to this session). */
export function useConformanceEnabled(active = true): boolean {
  return useConformanceStatus(active).enabled;
}
