import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { listEntities, type EntityPage } from "../api/entities";
import {
  getEntitySource,
  getEntitySourceRemoteState,
  listEntitySources,
  listKnownEntitySources,
  type EntitySource,
  type EntitySourcePage,
  type EntitySourceRemoteState,
  type ListEntitySourcesQuery,
} from "../api/entitySources";
import { createLimiter } from "../utils/limitConcurrency";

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

/** Read by the save flow too (`useEntitySave`): an address already in use is stored in the spelling its other entities have. */
export const KNOWN_ENTITY_SOURCES = ["entities", "sources", "known"] as const;

/** The addresses in use, for the Source URL field; asked for only once the field is opened. */
export function useKnownEntitySources(enabled: boolean) {
  return useQuery<EntitySource[]>({
    queryKey: KNOWN_ENTITY_SOURCES,
    queryFn: listKnownEntitySources,
    enabled,
    staleTime: 60_000,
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

/**
 * The remote key sits OUTSIDE the ["entities"] prefix on purpose (2.64.0): a page of rows must not refetch every file's remote
 * state on each entity save. The server answers repeats from its own cache, so a refetch is cheap, but it is still a request.
 * The verdict also depends on the entities' sync stamps and the review, so an import, a sync and an entity save invalidate
 * ENTITY_SOURCE_REMOTE explicitly (no such query is mounted there, so nothing is asked until the page is opened again).
 */
export const ENTITY_SOURCE_REMOTE = ["entitySourceRemote"] as const;
const entitySourceRemoteKey = (key: string) => [...ENTITY_SOURCE_REMOTE, key] as const;

/** A page of rows asks a few at a time, leaving the browser's other connections to the rest of the app. */
const limitRemote = createLimiter(4);

/** A remote answer is believed for this long in the browser before a remount asks the server again. */
const REMOTE_STALE_MS = 30_000;

/**
 * A `DISABLED` answer (the operator turned provider checks off, 2.67.0) is believed longer, so a focus or a remount does not ask again —
 * but not for ever: an administrator may switch the checks back on, and a tab left open must notice within minutes.
 */
export const REMOTE_DISABLED_STALE_MS = 5 * 60_000;

/**
 * The remote state of one location (2.64.0): the last commit that touched its repository file and whether it changed after the
 * import, loaded lazily — only a row whose address IS a repository file asks, once, when it is shown — plus `checkNow`, which asks the
 * provider again (`refresh=true`) and replaces the cached answer. A transport failure is `failed`, never a thrown error.
 */
export function useEntitySourceRemote(source: Pick<EntitySource, "key" | "reference">) {
  const queryClient = useQueryClient();
  const enabled = source.reference.file;
  const query = useQuery<EntitySourceRemoteState>({
    queryKey: entitySourceRemoteKey(source.key),
    queryFn: ({ signal }) => limitRemote(() => getEntitySourceRemoteState(source.key, false, signal), signal),
    enabled,
    staleTime: (current) => (current.state.data?.status === "DISABLED" ? REMOTE_DISABLED_STALE_MS : REMOTE_STALE_MS),
    retry: false,
    refetchOnWindowFocus: false,
  });
  const check = useMutation({
    mutationFn: () => getEntitySourceRemoteState(source.key, true),
    onSuccess: (state) => queryClient.setQueryData(entitySourceRemoteKey(source.key), state),
  });
  return {
    enabled,
    // The "Check now" action: only for a repository file the server can still look up — not when the operator turned the checks off
    // (`DISABLED`), and not for a file pinned to a commit (`PINNED`: it cannot change, so the server never calls the provider for it).
    canCheck: enabled && query.data?.status !== "DISABLED" && query.data?.status !== "PINNED",
    state: query.data,
    loading: enabled && query.isPending,
    failed: enabled && query.isError && query.data === undefined,
    checking: check.isPending,
    checkNow: () => check.mutate(),
    checkFailed: check.isError && query.dataUpdatedAt <= check.submittedAt,
  };
}
