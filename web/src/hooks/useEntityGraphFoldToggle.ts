import { useCallback, useEffect, useRef } from "react";
import { isGroupId } from "../utils/graphGroups";
import { toggleCollapsed } from "../utils/entityGraphCanvas";
import type { useGraphLayout } from "./useGraphLayout";

/**
 * The Entity graph's ONE fold toggle, stable for the page's lifetime. Manual folds apply to the
 * temporary view while zoomed or on the top-level overlay (`toggleTemporary`), otherwise they edit
 * the saved `collapsed` list and persist at once. A synthetic group root folds only on the
 * top-level overlay. Reached through a ref so the node callbacks stay stable as the active view
 * changes — the layout memo must not depend on it.
 */
export function useEntityGraphFoldToggle(
  updateLayout: ReturnType<typeof useGraphLayout>["update"],
  topLevelActive: boolean,
  toggleTemporary: ((id: string) => void) | null,
): (id: string) => void {
  const toggleRef = useRef<(id: string) => void>(() => {});
  useEffect(() => {
    toggleRef.current = (id: string) => {
      if (isGroupId(id) && !topLevelActive) return;
      if (toggleTemporary) {
        toggleTemporary(id);
        return;
      }
      updateLayout((current) => ({ ...current, collapsed: toggleCollapsed(current, id) }));
    };
  }, [updateLayout, topLevelActive, toggleTemporary]);
  return useCallback((id: string) => toggleRef.current(id), []);
}
