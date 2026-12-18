// Export JSON of one source location (2.63.0): the location's entities as ONE bare JSON array of the importable entity
// documents — the shape of the sample files under `sample-data/port/…/entities/`, which `utils/ontologyImport.ts` accepts back
// unchanged — built on the entities page's own per-entity export (`entityExportDocument`). Client-side like every
// other export: the entities come from the paged list, never from a file the server renders.

import type { Blueprint } from "../api/blueprints";
import type { Entity } from "../api/entities";
import { entityExportDocument } from "./ontologyExport";

/** An entity's blueprint is not in the loaded registry, so its computed ids and ownership rule cannot be applied. */
class UnknownBlueprintError extends Error {
  readonly blueprint: string;
  constructor(blueprint: string) {
    super(`The blueprint ${blueprint} is not loaded`);
    this.name = "UnknownBlueprintError";
    this.blueprint = blueprint;
  }
}

/** The location's entities as a pretty-printed bare array, in the given order. Throws `UnknownBlueprintError` rather than export a document it cannot shape. */
export function entitySourceExportJson(entities: readonly Entity[], blueprints: readonly Blueprint[]): string {
  const byIdentifier = new Map(blueprints.map((blueprint) => [blueprint.identifier, blueprint]));
  const documents = entities.map((entity) => {
    const blueprint = byIdentifier.get(entity.blueprint);
    if (blueprint === undefined) throw new UnknownBlueprintError(entity.blueprint);
    return entityExportDocument(entity, blueprint);
  });
  return JSON.stringify(documents, null, 2);
}

/** `toadie-source-<first 12 hex of the key>.json` — the key, never the address, names the file. */
export function entitySourceExportFileName(key: string): string {
  return `toadie-source-${key.slice(0, 12)}.json`;
}
