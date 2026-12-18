import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { listEntities, type EntityPage } from "../api/entities";
import {
  getEntitySource,
  listEntitySources,
  type EntitySource,
  type EntitySourcePage,
  type ListEntitySourcesQuery,
} from "../api/entitySources";

// Every key sits INSIDE the ["entities"] prefix on purpose (2.63.0): a location is derived from the entities'
// own source references, so any entity mutation — a save, a sync, a delete, an import — refreshes these reads too.

/** The paged Source locations list behind `pages/EntitySources.tsx`; `keepPreviousData` so paging and sorting never flash a spinner. */
export function useEntitySources(params: ListEntitySourcesQuery) {
  return useQuery<EntitySourcePage>({
    queryKey: ["entities", "sources", "list", params.q ?? "", params.page, params.pageSize, params.sort],
    queryFn: () => listEntitySources(params),
    placeholderData: keepPreviousData,
  });
}

/** One location by key. Never retried: the typed 404 (the location is gone) is a final answer. */
export function useEntitySource(key: string) {
  return useQuery<EntitySource>({
    queryKey: ["entities", "sources", "detail", key],
    queryFn: () => getEntitySource(key),
    retry: false,
  });
}

export type UseEntitySourceEntitiesParams = { page: number; pageSize: number; sort?: string };

const LOCATION_KEY = /^[0-9a-f]{64}$/;

/** The entities linked to one location (`GET /entities?sourceKey=`), paged and sorted like any entity list. */
export function useEntitySourceEntities(key: string, params: UseEntitySourceEntitiesParams) {
  return useQuery<EntityPage>({
    queryKey: ["entities", "sources", "members", key, params.page, params.pageSize, params.sort],
    queryFn: () => listEntities({ sourceKey: key, ...params }),
    // A malformed key names no location (the detail read says so); asking for its entities is only a hidden 400.
    enabled: LOCATION_KEY.test(key),
    placeholderData: keepPreviousData,
  });
}
