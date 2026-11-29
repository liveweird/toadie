import { useMemo } from "react";
import type { NavFeature } from "../utils/navigation";
import { useConformanceEnabled } from "./useConformanceEnabled";

/** The deployment features currently on, for `sectionsFor` — the sidebar and the command
 *  palette both read it, so a feature-tagged leaf shows (or hides) in both at once. */
export function useNavFeatures(): ReadonlySet<NavFeature> {
  const conformance = useConformanceEnabled();
  return useMemo(() => new Set<NavFeature>(conformance ? ["conformance"] : []), [conformance]);
}
