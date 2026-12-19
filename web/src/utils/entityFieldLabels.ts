import type { ParseKeys, TFunction } from "i18next";
import type { Blueprint } from "../api/blueprints";

// The wording shared by the entity History and the entity Versions page: how a wire field path is
// named (the way the editor's form names it) and how an acting account reads. Extracted from
// `components/EntityHistory.tsx` verbatim when the Versions page became its second consumer.

const PROPERTIES_PREFIX = "properties.";
const RELATIONS_PREFIX = "relations.";

/** The envelope fields, named exactly as the editor's form names them. */
const FIELD_LABELS: Record<string, ParseKeys> = {
  identifier: "entities.field.identifier",
  title: "entities.field.title",
  icon: "entities.field.icon",
  team: "entities.field.team",
  sourceUrl: "entities.field.sourceUrl",
};

/**
 * A wire path as the editor labels it: the envelope fields through `entities.field.*`, a
 * property or relation by the TITLE its blueprint gives it (what the form shows), falling back
 * to the raw id once the blueprint no longer declares it. A path this build does not know
 * renders raw (the forward-compat rule: a newer server must never blank a line out).
 */
export function fieldLabel(
  path: string,
  blueprint: Pick<Blueprint, "schema" | "relations">,
  t: TFunction,
): string {
  if (path.startsWith(PROPERTIES_PREFIX)) {
    const id = path.slice(PROPERTIES_PREFIX.length);
    return blueprint.schema.properties[id]?.title ?? id;
  }
  if (path.startsWith(RELATIONS_PREFIX)) {
    const id = path.slice(RELATIONS_PREFIX.length);
    return blueprint.relations[id]?.title ?? id;
  }
  const key = FIELD_LABELS[path];
  return key ? t(key) : path;
}

/** A name with the account state that matters when reading history: revoked or deleted accounts stay named. */
export function actorName(name: string, deleted: boolean, serviceAccount: boolean, t: TFunction): string {
  if (serviceAccount && deleted) return t("common.history.actor.serviceAccountRevoked", { name });
  if (serviceAccount) return t("common.history.actor.serviceAccount", { name });
  if (deleted) return t("common.history.actor.deleted", { name });
  return name;
}
