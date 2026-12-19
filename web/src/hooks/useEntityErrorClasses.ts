import { isStringArray, useStoredState } from "./useStoredState";
import { effectiveEntityErrorClasses, ENTITY_ERROR_CLASSES } from "../utils/entityErrorClasses";

/**
 * The Port Errors report's SHOWN error classes (the summary strip's chips), persisted per browser. Two stored values keep a class
 * added by a later release from being hidden by a list written before it existed: the shown list and the classes the list was
 * written knowing (`knownClasses`). A class the stored list does not know yet is shown (`effectiveEntityErrorClasses`); any change
 * writes both, so a class the user hides stays hidden across reloads.
 */
export function useEntityErrorClasses(): [string[], (next: string[]) => void] {
  const [shown, setShown] = useStoredState<string[]>("entityErrors.filter.classes", [...ENTITY_ERROR_CLASSES], isStringArray);
  const [known, setKnown] = useStoredState<string[] | null>(
    "entityErrors.filter.knownClasses",
    null,
    (v) => v === null || isStringArray(v),
  );
  function set(next: string[]) {
    setShown(next);
    setKnown([...ENTITY_ERROR_CLASSES]);
  }
  return [effectiveEntityErrorClasses(shown, known), set];
}
