import type { ParseKeys, TFunction } from "i18next";
import { ApiError, isTimeoutError } from "../api/http";

export interface SaveErrorKeys {
  /** 401 — omit to route it through the generic fallbacks (the login page's wrong-credentials). */
  unauthorized?: ParseKeys;
  /** 429 — omit to route it through the generic fallbacks (the login page's account lockout). */
  tooManyRequests?: ParseKeys;
  /** 403. Omit only when the page routes a 403 through the generic fallbacks. */
  forbidden?: ParseKeys;
  /** 404 — omit to route it through the generic fallbacks. */
  notFound?: ParseKeys;
  /** 409 — omit to route it through the generic fallbacks. */
  conflict?: ParseKeys;
  /** 400 — omit to route it through the generic fallbacks. */
  invalid?: ParseKeys;
  /** 503 — omit to route it through the generic fallbacks (mail-less deployments answer 503). */
  unavailable?: ParseKeys;
  /** Any otherwise-unmatched ApiError status; interpolates {{status}}. */
  failedStatus?: ParseKeys;
  /** Generic + network fallback. */
  failed: ParseKeys;
}

/** Maps a mutation failure to the page's fixed vocabulary — never render error.message. */
export function saveErrorMessage(err: unknown, t: TFunction, keys: SaveErrorKeys): string {
  if (err instanceof ApiError) {
    if (err.status === 401 && keys.unauthorized) return t(keys.unauthorized);
    if (err.status === 429 && keys.tooManyRequests) return t(keys.tooManyRequests);
    if (err.status === 403 && keys.forbidden) return t(keys.forbidden);
    if (err.status === 404 && keys.notFound) return t(keys.notFound);
    if (err.status === 409 && keys.conflict) return t(keys.conflict);
    if (err.status === 400 && keys.invalid) return t(keys.invalid);
    if (err.status === 503 && keys.unavailable) return t(keys.unavailable);
    if (keys.failedStatus) return t(keys.failedStatus, { status: err.status });
  }
  if (isTimeoutError(err)) return t("common.error.timeout");
  return t(keys.failed);
}

/** The catalog-file save vocabulary — shared by the edit page and the sync modal's
 *  overwrite (one wording for the same failure everywhere). */
export const CATALOG_SAVE_ERROR_KEYS: SaveErrorKeys = {
  notFound: "catalog.fileGone",
  invalid: "catalog.validationError",
  conflict: "catalog.conflictError",
  failedStatus: "common.error.saveFailedStatus",
  failed: "common.error.saveFailedNetwork",
};

/** The catalog revision conflict has its own stable problem type; an ordinary 409 is an identity clash. */
export function isCatalogRevisionConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    err.type === "urn:toadie:catalog-revision-conflict";
}

/** An ADMIN's check mark refused because the saved query changed after the admin read it (2.46.0). */
export function isEntityQueryChanged(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    err.type === "urn:toadie:entity-query-changed";
}

/** A "mark as reviewed" refused because the entity changed after the person opened it (2.72.0): nothing was written, and the answer is to reload, never to mark anyway. */
export function isEntityChanged(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    err.type === "urn:toadie:entity-changed";
}

/** A saved entity query refused because the caller already has 100 active ones (2.67.0): a `400` with its own problem type. */
export function isSavedQueryLimit(err: unknown): boolean {
  return err instanceof ApiError && err.status === 400 &&
    err.type === "urn:toadie:saved-query-limit";
}

/** A guarded Port sync fetched from a source reference that changed before the write lock. */
export function isSourceReferenceConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    err.type === "urn:toadie:source-reference-conflict";
}

export function catalogMutationErrorMessage(err: unknown, t: TFunction): string {
  return isCatalogRevisionConflict(err)
    ? t("catalog.staleRevision")
    : saveErrorMessage(err, t, CATALOG_SAVE_ERROR_KEYS);
}

/** The create page's variant: a create has no 404, and fails with the create wording. */
export const CATALOG_CREATE_ERROR_KEYS: SaveErrorKeys = {
  invalid: "catalog.validationError",
  conflict: "catalog.conflictError",
  failedStatus: "common.error.createFailedStatus",
  failed: "common.error.createFailedNetwork",
};

/** The fetch-from-URL vocabulary — shared by the import page and the sync modal's repo
 *  fetch (the server's SSRF-guarded POST /files/fetch behind both). */
export const FETCH_URL_ERROR_KEYS: SaveErrorKeys = {
  invalid: "catalog.import.urlInvalid",
  failedStatus: "catalog.import.urlFailedStatus",
  failed: "catalog.import.urlFailedNetwork",
};

/** The user-save 409 disambiguator: last-admin demotion vs an email already in use. */
export function isLastAdminConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    (err.detail?.toLowerCase().includes("administrator") ?? false);
}

/** The list-load counterpart: status-tagged for ApiErrors, generic otherwise. */
export function loadErrorMessage(err: unknown, t: TFunction): string {
  if (err instanceof ApiError) return t("common.error.loadFailedStatus", { status: err.status });
  if (isTimeoutError(err)) return t("common.error.timeout");
  return t("common.error.network");
}
