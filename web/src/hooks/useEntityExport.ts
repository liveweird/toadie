import { useRef, useState } from "react";
import type { Blueprint } from "../api/blueprints";
import { getEntitySyncState, type Entity } from "../api/entities";
import type { SourceScope } from "../components/SourceScopeModal";
import { downloadJson, entityExportFileName, entityExportJson } from "../utils/ontologyExport";
import { useEntitySourceExport } from "./useEntitySourceExport";

/** The open question: export this entity alone, or all of its source. `shared` is null when the source could not be read. */
type ExportQuestion = { entity: Entity; blueprint: Blueprint; sourceUrl: string; shared: { key: string; count: number } | null };

/**
 * One entity's Export JSON (2.91.0). An entity alone at its source, or without one, downloads at once, as before. When other entities
 * share the source the caller shows the question first (`ExportEntityModal`): a file with one of them, committed over the shared
 * source file, would drop the rest.
 */
export function useEntityExport() {
  const source = useEntitySourceExport();
  const [question, setQuestion] = useState<ExportQuestion | null>(null);
  const asking = useRef(false);

  function downloadOne(entity: Entity, blueprint: Blueprint) {
    downloadJson(entityExportJson(entity, blueprint), entityExportFileName(entity));
  }

  async function request(entity: Entity, blueprint: Blueprint) {
    const { sourceUrl } = entity;
    if (sourceUrl == null) return downloadOne(entity, blueprint);
    if (asking.current) return;
    asking.current = true;
    try {
      const state = await getEntitySyncState(entity.id);
      const count = state.sourceEntityCount ?? 1;
      // The list row may be older than the entity: what it is linked to NOW decides.
      if (state.sourceKey === undefined || state.sourceUrl === undefined || count <= 1) return downloadOne(entity, blueprint);
      setQuestion({ entity, blueprint, sourceUrl: state.sourceUrl, shared: { key: state.sourceKey, count } });
    } catch {
      setQuestion({ entity, blueprint, sourceUrl, shared: null });
    } finally {
      asking.current = false;
    }
  }

  function close() {
    source.dismissError();
    setQuestion(null);
  }

  async function confirm(scope: SourceScope) {
    if (question === null) return;
    if (scope === "source" && question.shared !== null) {
      // A refused export (too many entities, changed meanwhile) keeps the question open beside its reason.
      if (await source.exportSource({ key: question.shared.key })) close();
      return;
    }
    downloadOne(question.entity, question.blueprint);
    close();
  }

  return { question, request, confirm, close, exporting: source.exportingKey !== null, ready: source.ready, error: source.error, dismissError: source.dismissError };
}
