import { Alert } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { ALL_ENTITIES_MAX } from "../api/entities";
import type { EntitySourceExportError } from "../hooks/useEntitySourceExport";

/** The inline red Alert of a failed Export JSON (never a toast — errors stay inline): over the 2,000-entity cap, or any other failure. */
export default function EntitySourceExportAlert({
  error,
  onClose,
}: {
  error: EntitySourceExportError;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("entitySources.export.failedTitle")} withCloseButton onClose={onClose}>
      {error.kind === "tooLarge"
        ? t("entitySources.export.tooLarge", { total: error.total, max: ALL_ENTITIES_MAX })
        : error.kind === "changed"
          ? t("entitySources.export.changed")
          : t("entitySources.export.failed")}
    </Alert>
  );
}
