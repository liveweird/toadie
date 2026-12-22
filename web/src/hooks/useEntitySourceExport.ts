import { useRef, useState } from "react";
import {
  listAllEntitiesOfSource,
  SourceExportChangedError,
  SourceExportTooLargeError,
  type EntitySource,
} from "../api/entitySources";
import { entitySourceExportFileName, entitySourceExportJson } from "../utils/entitySourceExport";
import { downloadJson } from "../utils/ontologyExport";
import { useBlueprints } from "./useBlueprints";

/** Why an export produced no file: the location is over the export cap (`total`), it changed while it was read, or anything else. */
export type EntitySourceExportError = { kind: "tooLarge"; total: number } | { kind: "changed" | "failed" };

function exportError(failure: unknown): EntitySourceExportError {
  if (failure instanceof SourceExportTooLargeError) return { kind: "tooLarge", total: failure.total };
  return { kind: failure instanceof SourceExportChangedError ? "changed" : "failed" };
}

/**
 * The Export JSON action of a source location (2.63.0), shared by the list's row menu and the details page: pool every entity
 * of the location, shape them with the blueprint registry, download ONE bare array. One export at a time (a second click while
 * one runs is ignored), and a location above the 2,000-entity cap produces NO file — the failure is reported, never a partial export.
 */
export function useEntitySourceExport() {
  const { blueprints, loaded } = useBlueprints();
  const [exportingKey, setExportingKey] = useState<string | null>(null);
  const [error, setError] = useState<EntitySourceExportError | null>(null);
  const running = useRef(false);

  /** Resolves to whether the file was downloaded. */
  async function exportSource(source: Pick<EntitySource, "key">): Promise<boolean> {
    if (running.current || !loaded) return false;
    running.current = true;
    setExportingKey(source.key);
    setError(null);
    try {
      const entities = await listAllEntitiesOfSource(source.key);
      downloadJson(entitySourceExportJson(entities, blueprints), entitySourceExportFileName(source.key));
      return true;
    } catch (failure) {
      setError(exportError(failure));
      return false;
    } finally {
      running.current = false;
      setExportingKey(null);
    }
  }

  return { exportSource, exportingKey, error, dismissError: () => setError(null), ready: loaded };
}
