// The ontology-import route — the ONE place `/ontology/import` is spelled out (the
// catalogFileLinks/blueprintLinks/entityLinks rule). Reached from the nav, and linked from
// both the Blueprints and Entities pages, so no single "back to" makes sense for it.

export const ontologyImportPath = "/ontology/import";

// The Port-world Errors report route (v2.5.0) — the ONE place `/ontology/errors` is spelled
// out. Reached from the nav only; the Open-in-graph action navigates AWAY to `entityGraphPath`
// instead of linking back here.
export const ontologyErrorsPath = "/ontology/errors";

// The review policy page (2.72.0) — the ONE place `/review-policy` is spelled out. Reached from the nav only: the
// two day thresholds after which an entity's review is due and overdue.
export const reviewPolicyPath = "/review-policy";

// The Source locations routes (2.63.0) — the ONE place `/ontology/sources` is spelled out. A location is addressed by its
// KEY (the SHA-256 of its source URL, `api/entitySources.ts`), never by the URL, which may carry credentials.
export const entitySourcesPath = "/ontology/sources";

export function entitySourcePath(key: string): string {
  return `${entitySourcesPath}/${encodeURIComponent(key)}`;
}
