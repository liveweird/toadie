import { Alert, Group, Select, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { getEntityGraph } from "../api/entities";
import EntityMatrixWorkspace from "../components/EntityMatrixWorkspace";
import matrixClasses from "../components/EntityMatrixTable.module.css";
import HierarchyPicker from "../components/HierarchyPicker";
import PageHeader from "../components/PageHeader";
import { useEntityReviewStatus } from "../hooks/useEntityReviewStatus";
import { useBlueprints } from "../hooks/useBlueprints";
import { useHierarchies } from "../hooks/useHierarchies";
import { isString, useStoredState } from "../hooks/useStoredState";
import themeClasses from "../theme.module.css";
import { effectiveHierarchyId } from "../utils/entityGraph";
import { loadErrorMessage } from "../utils/saveError";

export default function EntityMatrix() {
  const { t } = useTranslation();
  const registry = useBlueprints();
  // The review overlay (2.74.0): one request for the page, read by entity id in every header.
  const { statusOf } = useEntityReviewStatus();
  const dictionary = useHierarchies();
  const [storedBlueprint, setBlueprint] = useStoredState("entityMatrix.blueprint", "", isString);
  const [storedHierarchy, setHierarchy] = useStoredState("entityMatrix.hierarchy", "", isString);
  const blueprint = registry.blueprints.find((entry) => entry.identifier === storedBlueprint);
  const hierarchy = effectiveHierarchyId(storedHierarchy, dictionary.hierarchies.map((entry) => entry.value));
  const graph = useQuery({
    queryKey: ["entities", "graph", "matrix"],
    // Filtering the wire graph by blueprint would discard the other blueprints' descendants.
    queryFn: () => getEntityGraph(),
    enabled: Boolean(blueprint) && !dictionary.loading && !dictionary.error,
  });
  const failed = registry.error || dictionary.error || graph.isError;
  const loading = registry.loading || dictionary.loading || graph.isLoading;

  return (
    <Stack gap="md" miw={0} className={`${themeClasses.fillPage} ${matrixClasses.page}`}>
      <PageHeader title={t("appShell.nav.entityMatrix")} description={t("entityMatrix.description")} />
      <Group gap="sm" align="flex-start" data-tour="entity-matrix-controls">
        <Select
          size="xs"
          w={220}
          aria-label={t("entityMatrix.blueprint")}
          placeholder={t("entityMatrix.blueprint")}
          searchable
          disabled={registry.blueprints.length === 0}
          data={registry.blueprints.map(({ identifier, title }) => ({
            value: identifier,
            label: t("entityMatrix.namedIdentity", { title, identifier }),
          }))}
          value={blueprint?.identifier ?? null}
          onChange={(value) => setBlueprint(value ?? "")}
          allowDeselect={false}
        />
        <HierarchyPicker value={hierarchy} onChange={setHierarchy} />
      </Group>
      {failed ? (
        <Alert role="alert" color="red" title={t("entityMatrix.loadFailed")}>
          {loadErrorMessage(registry.loadError ?? dictionary.loadError ?? graph.error, t)}
        </Alert>
      ) : loading ? (
        <Text c="dimmed" role="status">{t("common.loading")}</Text>
      ) : blueprint && graph.data ? (
        <EntityMatrixWorkspace
          key={blueprint.identifier}
          graph={graph.data}
          blueprint={blueprint.identifier}
          blueprints={registry.blueprints}
          hierarchy={hierarchy}
          statusOf={statusOf}
        />
      ) : (
        <Text size="sm" c="dimmed">{t(registry.blueprints.length ? "entityMatrix.choose" : "entityMatrix.noBlueprints")}</Text>
      )}
    </Stack>
  );
}
