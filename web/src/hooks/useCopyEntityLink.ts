import { useCallback } from "react";
import { useTranslation } from "react-i18next";
import { entityVersionsUrl, entityViewUrl, type EntityVersionsRange } from "../utils/entityLinks";
import { showSuccessToast } from "../utils/toast";

/** Writes text to the clipboard; `null` without the Clipboard API (see `useCopyEntityLink`). */
function useCopyToClipboard(): ((text: string) => void) | null {
  const { t } = useTranslation();
  const available = typeof navigator !== "undefined" && typeof navigator.clipboard?.writeText === "function";
  const copy = useCallback(
    (text: string) => {
      navigator.clipboard.writeText(text).then(
        () => showSuccessToast(t("entities.toast.linkCopied")),
        () => undefined,
      );
    },
    [t],
  );
  return available ? copy : null;
}

/**
 * The one place an entity's absolute link reaches the clipboard (2.44.0). `null` when the
 * browser exposes no Clipboard API (an insecure context, an old browser): the caller then renders
 * no Copy control rather than one that cannot work. On success a fixed "Link copied" toast; a
 * write the browser refuses shows nothing — the user simply sees no confirmation and tries again.
 */
export function useCopyEntityLink(): ((blueprint: string, identifier: string) => void) | null {
  const copy = useCopyToClipboard();
  return copy === null ? null : (blueprint, identifier) => copy(entityViewUrl(blueprint, identifier));
}

/**
 * Copies the Versions page's address (2.70.0). The caller passes BOTH numbers of the comparison on
 * screen, so the link keeps meaning that comparison after newer versions arrive.
 */
export function useCopyEntityVersionsLink(): ((blueprint: string, identifier: string, range: EntityVersionsRange) => void) | null {
  const copy = useCopyToClipboard();
  return copy === null ? null : (blueprint, identifier, range) => copy(entityVersionsUrl(blueprint, identifier, range));
}
