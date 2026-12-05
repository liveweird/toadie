import { useQuery } from "@tanstack/react-query";
import { listAllEntities, type Entity } from "../api/entities";

/**
 * Every active entity of one blueprint, eagerly pooled at mount (`api/entities.ts#listAllEntities`
 * owns the pool loop) — for the Team filters (`pages/Entities.tsx`, `EntityGraphFilterControls`),
 * which need the whole `_team` list on screen. The entity editor's reference pickers do NOT use
 * it: since 2.50.0 they load lazily, server-searched, through `useEntityOptionSearch`. Advisory
 * data: a loading/failed pool still lets the field display its current value.
 */
export function useEntityOptions(blueprint: string): {
  options: Entity[];
  loading: boolean;
  error: boolean;
} {
  const trimmed = blueprint.trim();
  const { data, isLoading, isError } = useQuery({
    queryKey: ["entities", "options", trimmed],
    queryFn: () => listAllEntities({ blueprint: trimmed }),
    enabled: trimmed !== "",
    staleTime: 5 * 60 * 1000,
  });
  return { options: data ?? [], loading: isLoading, error: isError };
}
