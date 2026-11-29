// The conformance link builders — the ONE place the /ontology/conformance route family is
// spelled out (the entityLinks/blueprintLinks rule).

export const conformancePath = "/ontology/conformance";

/** A rule's drill-down; the key is Hammurabi's (`ADR-0042`), encoded anyway. */
export function conformanceRulePath(key: string): string {
  return `${conformancePath}/${encodeURIComponent(key)}`;
}
