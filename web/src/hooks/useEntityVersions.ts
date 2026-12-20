import { useQuery } from "@tanstack/react-query";
import { checkEntityRestore, getEntityVersion, listAllEntityFieldHistory, listAllEntityVersions } from "../api/entityVersions";

// The Versions page's server state. Every key sits inside the `["entities"]` prefix, so every
// entity save, sync, import and bulk change refreshes the timeline with no extra invalidation
// (the Entity history precedent); an auth boundary clears the whole client anyway.

export const entityVersionListKey = (entityId: number) => ["entities", "versions", entityId, "list"] as const;
export const entityVersionDetailKey = (entityId: number, version: number) =>
  ["entities", "versions", entityId, "detail", version] as const;

/** Every field history of the entity (the prefix the key below sits under). */
export const entityVersionFieldsKey = (entityId: number) => ["entities", "versions", entityId, "field"] as const;
const entityVersionFieldKey = (entityId: number, field: string) => ["entities", "versions", entityId, "field", field] as const;

/** Every stored version of the entity as timeline summaries, newest first. */
export function useEntityVersionList(entityId: number) {
  return useQuery({
    queryKey: entityVersionListKey(entityId),
    queryFn: () => listAllEntityVersions(entityId),
  });
}

/**
 * One stored version with its content. A stored version's content never changes, but it can be DELETED (by an administrator, or by
 * the retention window), so the answer is fresh for a short time only: an open comparison is fetched again on focus, and a version
 * that went away meanwhile answers 404 and shows the "no longer stored" note instead of staying on screen. `null` (nothing selected,
 * or a number the timeline does not hold) sends no request.
 */
export const ENTITY_VERSION_STALE_MS = 30_000;

export function useEntityVersion(entityId: number, version: number | null) {
  return useQuery({
    queryKey: entityVersionDetailKey(entityId, version ?? 0),
    queryFn: () => getEntityVersion(entityId, version ?? 0),
    enabled: version !== null,
    staleTime: ENTITY_VERSION_STALE_MS,
  });
}

/** One field's value in each stored version (2.71.0); `null` (no field chosen) sends no request. */
export function useEntityFieldHistory(entityId: number, field: string | null) {
  return useQuery({
    queryKey: entityVersionFieldKey(entityId, field ?? ""),
    queryFn: () => listAllEntityFieldHistory(entityId, field ?? ""),
    enabled: field !== null,
  });
}

/**
 * What restoring a version would do NOW (2.78.0, the restore dialog and the editor opened from it): never served from the cache, because
 * the answer also depends on the blueprint and on other entities. `null` sends no request.
 */
export function useEntityRestoreCheck(entityId: number, version: number | null) {
  return useQuery({
    queryKey: ["entities", "versions", entityId, "restore", version ?? 0],
    queryFn: () => checkEntityRestore(entityId, version ?? 0),
    enabled: version !== null,
    staleTime: 0,
    gcTime: 0,
    // The person is reading it: a background refetch would swap the comparison under the confirm button.
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
}
