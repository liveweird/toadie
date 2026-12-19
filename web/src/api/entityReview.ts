// Entity review (2.72.0, V65) — the periodic "is this still right?" process over Port entities:
// the two global thresholds (`GET`/`PUT /api/v1/entity-review-policy`, the write ADMIN only), the
// overlay of the entities that are due or overdue (`GET /api/v1/entities/review-status`), and the
// "mark as reviewed" action (`POST /api/v1/entities/{id}/review`). The server is the ONLY source
// of a status: nothing here compares a date with a threshold.
// Thin endpoint wrappers: transport (authedFetch/ApiError) in ./http, types from ./schema.

import { jsonRequest, voidRequest } from "./http";
import type { components, paths } from "./schema";

export type EntityReviewStatus = components["schemas"]["EntityReviewStatus"];
export type EntityReviewPolicy = components["schemas"]["EntityReviewPolicy"];
export type EntityReviewPolicyRequest = components["schemas"]["EntityReviewPolicyRequest"];
export type EntityReviewStatusResponse =
  paths["/api/v1/entities/review-status"]["get"]["responses"]["200"]["content"]["application/json"];

/** The thresholds in force; any authenticated user may read them. */
export async function getEntityReviewPolicy(): Promise<EntityReviewPolicy> {
  return jsonRequest<EntityReviewPolicy>("/api/v1/entity-review-policy");
}

/** Replace both thresholds as one (ADMIN): `1 <= should < must <= 3650`, else `400`. */
export async function replaceEntityReviewPolicy(body: EntityReviewPolicyRequest): Promise<void> {
  await voidRequest("/api/v1/entity-review-policy", { method: "PUT", body: JSON.stringify(body) });
}

/** The ids of every active entity that is due or overdue right now (identity only). */
export async function getEntityReviewStatus(): Promise<EntityReviewStatusResponse> {
  return jsonRequest<EntityReviewStatusResponse>("/api/v1/entities/review-status");
}

/**
 * Mark one entity as reviewed. `expectedUpdatedAt` is the `updatedAt` of the copy the caller
 * looked at: when the entity changed since, the server answers a typed `409`
 * (`urn:toadie:entity-changed`) and writes nothing — the SPA always sends it, so a mark never
 * vouches for something the person did not see.
 */
export async function markEntityReviewed(id: number, expectedUpdatedAt: number): Promise<void> {
  await voidRequest(`/api/v1/entities/${id}/review`, {
    method: "POST",
    body: JSON.stringify({ expectedUpdatedAt }),
  });
}
