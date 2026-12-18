import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import { useQueryClient } from "@tanstack/react-query";
import { entitySaveFindings, type EntityBody, type EntityFinding } from "../api/entities";
import { entitySaveErrorMessage, toEntityRequest, type EntityFormValues } from "../utils/entityForm";
import { entitiesPath } from "../utils/entityLinks";
import { normalizeSourceUrl } from "../utils/sourceUrl";
import { showSuccessToast } from "../utils/toast";
import { ENTITY_SOURCE_REMOTE } from "./useEntitySources";
import type { Blueprint } from "../api/blueprints";

/**
 * The entity save flow shared by the create and edit pages — the `useBlueprintSave` shape:
 * no Save-anyway waiver step (an entity's soft findings are reported, never blocked by a
 * client-visible waiver flow — the server 400s a strict save and names the finding, same as
 * any other validation error). Success invalidates the list, toasts, and returns to the
 * blueprint-scoped list.
 */
export function useEntitySave({
  blueprint,
  saveRequest,
  toastKey,
  storedSourceUrl,
}: {
  /** The full blueprint (schema needed to coerce draft values by type) — the page resolves
   *  it before mounting the form (`CreateEntityForm`/`EditEntityForm`'s split from their
   *  loading-state parent, the EditBlueprint pattern). */
  blueprint: Blueprint;
  /** The transport call — create, or update bound to its id. */
  saveRequest: (body: EntityBody) => Promise<unknown>;
  toastKey: "entities.toast.created" | "entities.toast.saved";
  /** The reference the entity already holds (edit only). Sent back verbatim while the field is
   *  untouched: rewriting its spelling would count as a new reference and reset the sync state. */
  storedSourceUrl?: string | null;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [error, setError] = useState<string | null>(null);
  const [findings, setFindings] = useState<EntityFinding[]>([]);
  const [submitting, setSubmitting] = useState(false);

  async function onSubmit(values: EntityFormValues) {
    setError(null);
    setFindings([]);
    setSubmitting(true);
    try {
      const typed = values.sourceUrl.trim();
      // A newly entered GitHub/GitLab browser link is stored in its raw spelling, the one an
      // import from a URL stores, so one file is one source location.
      const sourceUrl = typed === storedSourceUrl ? typed : normalizeSourceUrl(typed);
      await saveRequest({ ...toEntityRequest(values, blueprint), sourceUrl: sourceUrl || undefined });
      await queryClient.invalidateQueries({ queryKey: ["entities"] });
      await queryClient.invalidateQueries({ queryKey: ENTITY_SOURCE_REMOTE });
      showSuccessToast(t(toastKey));
      navigate(entitiesPath(values.blueprint), { replace: true });
    } catch (err) {
      setError(entitySaveErrorMessage(err, t));
      setFindings(entitySaveFindings(err));
    } finally {
      setSubmitting(false);
    }
  }

  return { error, findings, submitting, onSubmit };
}
