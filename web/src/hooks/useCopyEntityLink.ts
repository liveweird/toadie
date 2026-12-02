import { useCallback } from "react";
import { useTranslation } from "react-i18next";
import { entityViewUrl } from "../utils/entityLinks";
import { showSuccessToast } from "../utils/toast";

/**
 * The one place an entity's absolute link reaches the clipboard (2.44.0). `null` when the
 * browser exposes no Clipboard API (an insecure context, an old browser): the caller then renders
 * no Copy control rather than one that cannot work. On success a fixed "Link copied" toast; a
 * write the browser refuses shows nothing — the user simply sees no confirmation and tries again.
 */
export function useCopyEntityLink(): ((blueprint: string, identifier: string) => void) | null {
  const { t } = useTranslation();
  const available = typeof navigator !== "undefined" && typeof navigator.clipboard?.writeText === "function";
  const copy = useCallback(
    (blueprint: string, identifier: string) => {
      navigator.clipboard.writeText(entityViewUrl(blueprint, identifier)).then(
        () => showSuccessToast(t("entities.toast.linkCopied")),
        () => undefined,
      );
    },
    [t],
  );
  return available ? copy : null;
}
