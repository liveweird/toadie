// The literal i18n keys of the source-sync dialogs (unusedKeys.test.ts only sees literal keys), mapped from the wire vocabulary.

import type { ParseKeys } from "i18next";
import type { EntitySourceSyncResultStatus, EntitySourceSyncStatus } from "../api/entitySources";
import type { SyncChoice, SyncGroupId } from "./entitySourceSync";

export const GROUP_LABEL: Record<SyncGroupId, ParseKeys> = {
  decide: "entitySources.sync.group.decide",
  updates: "entitySources.sync.group.updates",
  added: "entitySources.sync.group.added",
  localOnly: "entitySources.sync.group.localOnly",
  missing: "entitySources.sync.group.missing",
  notYet: "entitySources.sync.group.notYet",
  notLinked: "entitySources.sync.group.notLinked",
  cannot: "entitySources.sync.group.cannot",
  unchanged: "entitySources.sync.group.unchanged",
};

export const GROUP_HINT: Record<SyncGroupId, ParseKeys> = {
  decide: "entitySources.sync.groupHint.decide",
  updates: "entitySources.sync.groupHint.updates",
  added: "entitySources.sync.groupHint.added",
  localOnly: "entitySources.sync.groupHint.localOnly",
  missing: "entitySources.sync.groupHint.missing",
  notYet: "entitySources.sync.groupHint.notYet",
  notLinked: "entitySources.sync.groupHint.notLinked",
  cannot: "entitySources.sync.groupHint.cannot",
  unchanged: "entitySources.sync.groupHint.unchanged",
};

export const STATUS_LABEL: Record<EntitySourceSyncStatus, ParseKeys> = {
  CONFLICT: "entitySources.sync.status.CONFLICT",
  UNTRACKED_DIFFERENT: "entitySources.sync.status.UNTRACKED_DIFFERENT",
  REMOTE_CHANGED: "entitySources.sync.status.REMOTE_CHANGED",
  CONVERGED: "entitySources.sync.status.CONVERGED",
  UNTRACKED_SAME: "entitySources.sync.status.UNTRACKED_SAME",
  NEW: "entitySources.sync.status.NEW",
  LOCAL_CHANGED: "entitySources.sync.status.LOCAL_CHANGED",
  MISSING: "entitySources.sync.status.MISSING",
  NOT_YET_IN_FILE: "entitySources.sync.status.NOT_YET_IN_FILE",
  UNLINKED: "entitySources.sync.status.UNLINKED",
  LINKED_ELSEWHERE: "entitySources.sync.status.LINKED_ELSEWHERE",
  AMBIGUOUS: "entitySources.sync.status.AMBIGUOUS",
  INVALID: "entitySources.sync.status.INVALID",
  DUPLICATE: "entitySources.sync.status.DUPLICATE",
  STALE: "entitySources.sync.status.STALE",
  IN_SYNC: "entitySources.sync.status.IN_SYNC",
};

export const RESULT_LABEL: Record<EntitySourceSyncResultStatus, ParseKeys> = {
  CREATED: "entitySources.sync.result.status.CREATED",
  UPDATED: "entitySources.sync.result.status.UPDATED",
  KEPT: "entitySources.sync.result.status.KEPT",
  UNLINKED: "entitySources.sync.result.status.UNLINKED",
  DELETED: "entitySources.sync.result.status.DELETED",
  UNCHANGED: "entitySources.sync.result.status.UNCHANGED",
  INVALID: "entitySources.sync.result.status.INVALID",
  STALE: "entitySources.sync.result.status.STALE",
  REFERENCED: "entitySources.sync.result.status.REFERENCED",
  CONFLICT: "entitySources.sync.result.status.CONFLICT",
  ERROR: "entitySources.sync.result.status.ERROR",
};

/** The words of one choice; what it means depends on the row it sits on (taking the file's version of an unlinked entity also links it). */
export function choiceLabel(status: EntitySourceSyncStatus, choice: SyncChoice): ParseKeys {
  switch (choice) {
    case "TAKE_REMOTE":
      if (status === "UNLINKED") return "entitySources.sync.choice.overwriteLink";
      if (status === "LINKED_ELSEWHERE") return "entitySources.sync.choice.overwriteMove";
      if (status === "CONVERGED" || status === "UNTRACKED_SAME") return "entitySources.sync.choice.markUpToDate";
      return "entitySources.sync.choice.takeRemote";
    case "KEEP_LOCAL":
      return "entitySources.sync.choice.keepToadie";
    case "DECIDE_LATER":
      return "entitySources.sync.choice.decideLater";
    case "CREATE":
      return "entitySources.sync.choice.create";
    case "UNLINK":
      return "entitySources.sync.choice.unlink";
    case "DELETE":
      return "entitySources.sync.choice.delete";
    default:
      if (status === "LOCAL_CHANGED") return "entitySources.sync.choice.keepToadie";
      if (status === "MISSING" || status === "NOT_YET_IN_FILE") return "entitySources.sync.choice.keepLinked";
      return status === "NEW" ? "entitySources.sync.choice.skipNew" : "entitySources.sync.choice.leave";
  }
}
