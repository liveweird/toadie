import type { ParseKeys, TFunction } from "i18next";
import type { ConformanceRecordStatus } from "../api/conformance";

/** The record statuses, worst first — the server's own sort order, so the summary tiles and the
 *  status filter read in the order the records table does. `CLOSED` is history and never appears. */
export const CONFORMANCE_STATUSES: readonly ConformanceRecordStatus[] = [
  "NON_COMPLIANT",
  "STALE",
  "UNKNOWN",
  "ADOPTING",
  "EXEMPT",
  "COMPLIANT",
];

/** Literal keys, never a template (`locales/unusedKeys.test.ts` reads them as used). */
export const STATUS_LABEL_KEYS: Record<ConformanceRecordStatus, ParseKeys> = {
  COMPLIANT: "conformance.status.COMPLIANT",
  NON_COMPLIANT: "conformance.status.NON_COMPLIANT",
  ADOPTING: "conformance.status.ADOPTING",
  EXEMPT: "conformance.status.EXEMPT",
  UNKNOWN: "conformance.status.UNKNOWN",
  STALE: "conformance.status.STALE",
};

/** The app-wide colour vocabulary: teal = fine, red = failing, orange = needs attention, blue = on its way, gray = not known. */
export const STATUS_COLORS: Record<ConformanceRecordStatus, string> = {
  COMPLIANT: "teal",
  NON_COMPLIANT: "red",
  ADOPTING: "blue",
  EXEMPT: "violet",
  UNKNOWN: "gray",
  STALE: "orange",
};

const SCOPE_HEALTH_KEYS: Record<string, { label: ParseKeys; explain: ParseKeys }> = {
  SCOPE_INVALID: { label: "conformance.scopeHealth.SCOPE_INVALID", explain: "conformance.scopeHealthExplain.SCOPE_INVALID" },
  SCOPE_EMPTY: { label: "conformance.scopeHealth.SCOPE_EMPTY", explain: "conformance.scopeHealthExplain.SCOPE_EMPTY" },
  SCOPE_TOO_LARGE: {
    label: "conformance.scopeHealth.SCOPE_TOO_LARGE",
    explain: "conformance.scopeHealthExplain.SCOPE_TOO_LARGE",
  },
  SCOPE_DROPPED: { label: "conformance.scopeHealth.SCOPE_DROPPED", explain: "conformance.scopeHealthExplain.SCOPE_DROPPED" },
  SCOPE_EVALUATION_FAILED: {
    label: "conformance.scopeHealth.SCOPE_EVALUATION_FAILED",
    explain: "conformance.scopeHealthExplain.SCOPE_EVALUATION_FAILED",
  },
};

/** A scope-health code in the viewer's language; a code this build does not know reads as itself (forward-compat). */
export function scopeHealthText(code: string, t: TFunction): { label: string; explain: string } {
  // Own keys only: "constructor" or "__proto__" from another app must read as the raw code, not an inherited member.
  const keys = Object.hasOwn(SCOPE_HEALTH_KEYS, code) ? SCOPE_HEALTH_KEYS[code] : undefined;
  return keys ? { label: t(keys.label), explain: t(keys.explain) } : { label: code, explain: "" };
}

/** Only an absolute http(s) address without credentials becomes a link — the server validates the same, this is the second line. */
export function isHttpUrl(value: string): boolean {
  try {
    const { protocol, username, password } = new URL(value);
    return (protocol === "http:" || protocol === "https:") && username === "" && password === "";
  } catch {
    return false;
  }
}
