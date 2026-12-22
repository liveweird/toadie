import { useTranslation } from "react-i18next";
import type { useEntityExport } from "../hooks/useEntityExport";
import EntitySourceExportAlert from "./EntitySourceExportAlert";
import SourceScopeModal from "./SourceScopeModal";

/** The question `useEntityExport` asks when other entities share the entity's source; "all" is preselected, as the safe file to commit. */
export default function ExportEntityModal({ exporter }: { exporter: ReturnType<typeof useEntityExport> }) {
  const { t } = useTranslation();
  const { question } = exporter;
  const shared = question?.shared ?? null;
  return (
    <SourceScopeModal
      opened={question !== null}
      title={t("entities.export.title", { identifier: question?.entity.identifier ?? "" })}
      sourceUrl={question?.sourceUrl ?? ""}
      groupLabel={t("entities.export.groupLabel")}
      labels={{
        entity: t("entities.scope.entity"),
        source: shared === null ? t("entities.scope.source") : t("entities.export.source", { count: shared.count }),
      }}
      hints={{ entity: t("entities.export.entityHint"), source: t("entities.export.sourceHint") }}
      initial="source"
      sourceUnavailable={shared === null ? t("entities.scope.unavailable") : null}
      busy={exporter.exporting}
      loading={!exporter.ready}
      confirmLabel={t("ontology.export.button")}
      error={exporter.error && <EntitySourceExportAlert error={exporter.error} onClose={exporter.dismissError} />}
      onConfirm={(scope) => void exporter.confirm(scope)}
      onClose={exporter.close}
    />
  );
}
