import type { ParseKeys, TFunction } from "i18next";
import type { ConformanceLatest, ConformanceRecordStatus, ConformanceRule } from "../api/conformance";

/** The record statuses, worst first — the server's own sort order, so the summary tiles and the
 *  status filter read in the order the records table does. `CLOSED` is history and never appears. */
export const CONFORMANCE_STATUSES: readonly ConformanceRecordStatus[] = [
  "NON_COMPLIANT",
  "STALE",
  "UNKNOWN",
  "ADOPTING",
  "EXEMPT",
  "NOT_APPLICABLE",
  "COMPLIANT",
];

/** Literal keys, never a template (`locales/unusedKeys.test.ts` reads them as used). */
export const STATUS_LABEL_KEYS: Record<ConformanceRecordStatus, ParseKeys> = {
  COMPLIANT: "conformance.status.COMPLIANT",
  NON_COMPLIANT: "conformance.status.NON_COMPLIANT",
  ADOPTING: "conformance.status.ADOPTING",
  EXEMPT: "conformance.status.EXEMPT",
  NOT_APPLICABLE: "conformance.status.NOT_APPLICABLE",
  UNKNOWN: "conformance.status.UNKNOWN",
  STALE: "conformance.status.STALE",
};

/**
 * The app-wide colour vocabulary: teal = fine, red = failing, orange = needs attention, blue = on its way, gray = not known (violet = exempt,
 * dark = not applicable: neutral and no defect, and unlike UNKNOWN's gray it is a judgement the runner made).
 */
export const STATUS_COLORS: Record<ConformanceRecordStatus, string> = {
  COMPLIANT: "teal",
  NON_COMPLIANT: "red",
  ADOPTING: "blue",
  EXEMPT: "violet",
  NOT_APPLICABLE: "dark",
  UNKNOWN: "gray",
  STALE: "orange",
};

/**
 * The colour of a summary TILE's count (`c` on the text, not a badge): the badge colours above are theme-aware pairs, but `c="dark"` resolves
 * to the dark-4 text colour, nearly invisible on the dark body and no different from the default text in light mode. NOT_APPLICABLE
 * therefore gets an explicit light/dark pair; every other status keeps its badge colour.
 */
export const TILE_NOT_APPLICABLE_COLOR = "light-dark(var(--mantine-color-dark-6), var(--mantine-color-dark-0))";

export function tileColor(status: ConformanceRecordStatus): string {
  return status === "NOT_APPLICABLE" ? TILE_NOT_APPLICABLE_COLOR : STATUS_COLORS[status];
}

/** A result's verdict: a person's attestation is PASS/FAIL; an automated row can also be NOT_APPLICABLE (the check does not apply) or ERROR (the check could not run). */
type ConformanceVerdict = ConformanceLatest["verdict"];

const VERDICT_LABEL_KEYS: Record<ConformanceVerdict, ParseKeys> = {
  PASS: "conformance.review.verdict.PASS",
  FAIL: "conformance.review.verdict.FAIL",
  NOT_APPLICABLE: "conformance.review.verdict.NOT_APPLICABLE",
  ERROR: "conformance.review.verdict.ERROR",
};

/** Teal = fine, red = failing, dark = does not apply (neutral), orange = needs attention (the check itself could not run). */
const VERDICT_COLORS: Record<ConformanceVerdict, string> = { PASS: "teal", FAIL: "red", NOT_APPLICABLE: "dark", ERROR: "orange" };

/** A verdict in the viewer's language and colour; a verdict this build does not know reads as itself, gray (forward-compat). */
export function verdictChip(verdict: string, t: TFunction): { label: string; color: string } {
  // Own keys only: "constructor" or "__proto__" must read as the raw text, not an inherited member.
  if (!Object.hasOwn(VERDICT_LABEL_KEYS, verdict)) return { label: verdict, color: "gray" };
  const known = verdict as ConformanceVerdict;
  return { label: t(VERDICT_LABEL_KEYS[known]), color: VERDICT_COLORS[known] };
}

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

/**
 * The host of an evidence link, only for an absolute `https` address without credentials — otherwise null (nothing to
 * link to). The raw text must itself start `https://`: `new URL` also accepts `https:foo`, whose host the browser would
 * not use (as an `href` it is a relative link).
 */
export function httpsHost(value: string): string | null {
  if (!/^https:\/\//i.test(value)) return null;
  try {
    const { protocol, username, password, host } = new URL(value);
    return protocol === "https:" && username === "" && password === "" && host !== "" ? host : null;
  } catch {
    return null;
  }
}

/**
 * An ADR's or a waiver's link, for an anchor: `{ href, host }` only when the RAW text starts `http://` or `https://` and the address
 * has a host and no credentials — otherwise null (nothing to link to). A bare `new URL` check is not enough: it also
 * accepts `https:foo`, which as an `href` is a same-origin relative link. The `href` is the parser's normalised form
 * (ASCII, an invisible character percent-encoded) and the `host` is what the viewer is shown: the raw text itself is never displayed.
 */
export function httpLink(value: string): { href: string; host: string } | null {
  if (!/^https?:\/\//i.test(value)) return null;
  try {
    const { protocol, username, password, host, href } = new URL(value);
    return (protocol === "http:" || protocol === "https:") && username === "" && password === "" && host !== "" ? { href, host } : null;
  } catch {
    return null;
  }
}

/** The evidence-link bounds the server enforces (`ConformanceAttestation.kt`): https, no credentials, plain ASCII, at most 2000 characters. */
const EVIDENCE_URL_MAX = 2000;
export function isEvidenceUrl(value: string): boolean {
  return value.length <= EVIDENCE_URL_MAX && /^[\x21-\x7e]+$/.test(value) && httpsHost(value) !== null;
}

/** The note bound the server enforces (after trimming). */
export const NOTE_MAX = 2000;

const DAY_MS = 24 * 60 * 60 * 1000;

/**
 * Whole UTC calendar days from today to a review's `dueOn` (`YYYY-MM-DD`): 0 on the due day itself, negative once
 * it has passed. Both sides are UTC dates, so the answer does not depend on the viewer's time zone and flips at
 * 00:00 UTC exactly when the server turns the record STALE. `null` for a value that is not a real date.
 */
export function daysUntilDue(dueOn: string, now = Date.now()): number | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(dueOn);
  if (!match) return null;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const due = new Date(Date.UTC(year, month - 1, day));
  if (due.getUTCFullYear() !== year || due.getUTCMonth() !== month - 1 || due.getUTCDate() !== day) return null;
  const today = Math.floor(now / DAY_MS) * DAY_MS;
  return Math.round((due.getTime() - today) / DAY_MS);
}

/** A UTC calendar date (`YYYY-MM-DD`) rendered for the viewer's language without a time-zone shift; anything that is not a real date reads as itself. */
export function formatUtcDate(value: string, locale: string): string {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(value);
  if (!match || daysUntilDue(value) === null) return value;
  const instant = new Date(Date.UTC(Number(match[1]), Number(match[2]) - 1, Number(match[3])));
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeZone: "UTC" }).format(instant);
}

/**
 * An identity folded the way the server's PostgreSQL `lower()` folds it: per code point, so V8's contextual Final_Sigma
 * rule (`ΟΔΟΣ` -> `οδος`; PostgreSQL gives `οδοσ`) never applies, and the dotted capital I (U+0130, which
 * `toLowerCase` turns into `i` plus a combining dot) is a plain `i`, as the libc fold has it.
 */
function foldIdentity(value: string): string {
  return Array.from(value, (c) => (c === "\u0130" ? "i" : c.toLowerCase())).join("");
}

/**
 * The MANUAL instructions of the override that names an entity, matched on `blueprint` and `identifier` folded as the
 * server folds identities (`foldIdentity`). `null` when no override names it or the match is not a
 * MANUAL one — the caller must not fall back to the rule's own instructions then, an override replaces them.
 */
export function overrideInstructions(
  rule: Pick<ConformanceRule, "overrides">,
  entity: { blueprint: string; identifier: string },
): string | null {
  const blueprint = foldIdentity(entity.blueprint);
  const identifier = foldIdentity(entity.identifier);
  const match = rule.overrides.find(
    (candidate) => foldIdentity(candidate.entity.blueprint) === blueprint && foldIdentity(candidate.entity.identifier) === identifier,
  );
  return match?.mode === "MANUAL" && match.manual ? match.manual.instructions : null;
}

/**
 * The review-due line of a MANUAL row, chosen by the status FIRST so the chip and the text never contradict each
 * other: STALE is always "overdue" (with the day count once the UTC date shows it), and any other status reads
 * "due today" / "due in N days" — a viewer's clock that runs ahead cannot turn a COMPLIANT row overdue. `null` when
 * there is nothing to say (an AUTOMATED row has no `dueOn`; an EXEMPT one is not reviewed).
 */
export function reviewDue(
  status: ConformanceRecordStatus,
  dueOn: string | null,
  t: TFunction,
  now = Date.now(),
): { text: string; overdue: boolean } | null {
  if (dueOn === null || status === "EXEMPT") return null;
  const days = daysUntilDue(dueOn, now);
  if (days === null) return null;
  if (status === "STALE") {
    return { text: days < 0 ? t("conformance.review.overdue", { count: -days }) : t("conformance.review.overdueNoCount"), overdue: true };
  }
  return { text: days <= 0 ? t("conformance.review.dueToday") : t("conformance.review.due", { count: days }), overdue: false };
}

/**
 * The freshness line of an AUTOMATED row, chosen by the status FIRST (the `reviewDue` precedent, so the chip and the
 * text never contradict each other and a viewer's clock cannot flip a row): STALE reads "Stale since {when}", every
 * other status "Fresh until {when}". `freshUntil` is an INSTANT (epoch millis, not a UTC date like `dueOn`) and is null
 * until a decisive result (PASS, FAIL or NOT_APPLICABLE) exists — then there is nothing to say. `format` renders the instant for the viewer.
 */
export function freshnessLine(
  status: ConformanceRecordStatus,
  freshUntil: number | null,
  t: TFunction,
  format: (instant: number) => string,
): { text: string; stale: boolean } | null {
  if (freshUntil === null) return null;
  const when = format(freshUntil);
  return status === "STALE"
    ? { text: t("conformance.review.staleSince", { when }), stale: true }
    : { text: t("conformance.review.freshUntil", { when }), stale: false };
}
