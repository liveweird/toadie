import type { ParseKeys } from "i18next";
import type { TutorialIllustrationKind } from "../components/TutorialIllustration";
import { blueprintsPath } from "../utils/blueprintLinks";
import { catalogFilesPath } from "../utils/catalogFileLinks";
import { conformancePath } from "../utils/conformanceLinks";
import {
  conversionMappingsPath,
  exportBackstagePath,
} from "../utils/conversionLinks";
import {
  entitiesBasePath,
  entityGraphPath,
  entityHierarchyPath,
  entityMatrixPath,
} from "../utils/entityLinks";
import { hierarchyPath } from "../utils/navigation";
import { entitySourcesPath, ontologyErrorsPath, ontologyImportPath, reviewPolicyPath } from "../utils/ontologyLinks";

export type TutorialStep = {
  title: ParseKeys;
  body: ParseKeys;
  /** A stable `data-tour` token. Omitted steps are presented in the centre of the page. */
  target?: string;
  illustration?: TutorialIllustrationKind;
};

export const appTour: readonly TutorialStep[] = [
  { title: "tutorials.app.welcome.title", body: "tutorials.app.welcome.body" },
  {
    title: "tutorials.app.worlds.title",
    body: "tutorials.app.worlds.body",
    target: "world-switch",
    illustration: "worlds",
  },
  {
    title: "tutorials.app.navigation.title",
    body: "tutorials.app.navigation.body",
    target: "navigation",
  },
  { title: "tutorials.app.search.title", body: "tutorials.app.search.body", target: "search" },
  {
    title: "tutorials.app.account.title",
    body: "tutorials.app.account.body",
    target: "user-menu",
  },
];

/**
 * Read-only, on-demand introductions for every leaf in the shared navigation model. The first
 * step identifies the current page; concept-heavy second steps stay centred so they never depend
 * on data rows or on optional controls being present.
 */
export const featureTutorials: Readonly<Partial<Record<string, readonly TutorialStep[]>>> = {
  [hierarchyPath]: [
    {
      title: "tutorials.features.catalogHierarchy.overview.title",
      body: "tutorials.features.catalogHierarchy.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.catalogHierarchy.actions.title",
      body: "tutorials.features.catalogHierarchy.actions.body",
    },
  ],
  [catalogFilesPath]: [
    {
      title: "tutorials.features.catalogFiles.overview.title",
      body: "tutorials.features.catalogFiles.overview.body",
      target: "page-heading",
      illustration: "catalogFilters",
    },
    {
      title: "tutorials.features.catalogFiles.actions.title",
      body: "tutorials.features.catalogFiles.actions.body",
    },
  ],
  "/errors": [
    {
      title: "tutorials.features.catalogErrors.overview.title",
      body: "tutorials.features.catalogErrors.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.catalogErrors.actions.title",
      body: "tutorials.features.catalogErrors.actions.body",
    },
  ],
  "/graph": [
    {
      title: "tutorials.features.catalogGraph.overview.title",
      body: "tutorials.features.catalogGraph.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.catalogGraph.actions.title",
      body: "tutorials.features.catalogGraph.actions.body",
    },
  ],
  "/namespaces": [
    {
      title: "tutorials.features.namespaces.overview.title",
      body: "tutorials.features.namespaces.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.namespaces.rules.title",
      body: "tutorials.features.namespaces.rules.body",
    },
  ],
  "/types": [
    {
      title: "tutorials.features.types.overview.title",
      body: "tutorials.features.types.overview.body",
      target: "page-heading",
    },
    { title: "tutorials.features.types.rules.title", body: "tutorials.features.types.rules.body" },
  ],
  "/lifecycles": [
    {
      title: "tutorials.features.lifecycles.overview.title",
      body: "tutorials.features.lifecycles.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.lifecycles.rules.title",
      body: "tutorials.features.lifecycles.rules.body",
    },
  ],
  "/labels": [
    {
      title: "tutorials.features.labels.overview.title",
      body: "tutorials.features.labels.overview.body",
      target: "page-heading",
    },
    { title: "tutorials.features.labels.rules.title", body: "tutorials.features.labels.rules.body" },
  ],
  "/tags": [
    {
      title: "tutorials.features.tags.overview.title",
      body: "tutorials.features.tags.overview.body",
      target: "page-heading",
    },
    { title: "tutorials.features.tags.rules.title", body: "tutorials.features.tags.rules.body" },
  ],
  "/annotations": [
    {
      title: "tutorials.features.annotations.overview.title",
      body: "tutorials.features.annotations.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.annotations.rules.title",
      body: "tutorials.features.annotations.rules.body",
    },
  ],
  [blueprintsPath]: [
    {
      title: "tutorials.features.blueprints.overview.title",
      body: "tutorials.features.blueprints.overview.body",
      target: "page-heading",
      illustration: "blueprintEntities",
    },
    {
      title: "tutorials.features.blueprints.rules.title",
      body: "tutorials.features.blueprints.rules.body",
    },
  ],
  [entitiesBasePath]: [
    {
      title: "tutorials.features.entities.overview.title",
      body: "tutorials.features.entities.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.entities.actions.title",
      body: "tutorials.features.entities.actions.body",
    },
  ],
  [entityGraphPath]: [
    {
      title: "tutorials.features.entityGraph.overview.title",
      body: "tutorials.features.entityGraph.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.entityGraph.actions.title",
      body: "tutorials.features.entityGraph.actions.body",
      target: "entity-graph-controls",
      illustration: "hierarchy",
    },
    {
      title: "tutorials.features.entityQuery.title",
      body: "tutorials.features.entityQuery.body",
      illustration: "entityQuery",
    },
  ],
  [entityHierarchyPath]: [
    {
      title: "tutorials.features.entityHierarchy.overview.title",
      body: "tutorials.features.entityHierarchy.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.entityHierarchy.actions.title",
      body: "tutorials.features.entityHierarchy.actions.body",
      target: "entity-hierarchy-controls",
    },
    {
      title: "tutorials.features.entityQuery.title",
      body: "tutorials.features.entityQuery.body",
      illustration: "entityQuery",
    },
  ],
  [entityMatrixPath]: [
    {
      title: "tutorials.features.entityMatrix.overview.title",
      body: "tutorials.features.entityMatrix.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.entityMatrix.selection.title",
      body: "tutorials.features.entityMatrix.selection.body",
      target: "entity-matrix-controls",
    },
    {
      title: "tutorials.features.entityMatrix.reading.title",
      body: "tutorials.features.entityMatrix.reading.body",
      illustration: "matrix",
    },
    {
      title: "tutorials.features.entityMatrix.scope.title",
      body: "tutorials.features.entityMatrix.scope.body",
    },
  ],
  [ontologyErrorsPath]: [
    {
      title: "tutorials.features.ontologyErrors.overview.title",
      body: "tutorials.features.ontologyErrors.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.ontologyErrors.actions.title",
      body: "tutorials.features.ontologyErrors.actions.body",
    },
  ],
  [conformancePath]: [
    {
      title: "tutorials.features.conformance.overview.title",
      body: "tutorials.features.conformance.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.conformance.actions.title",
      body: "tutorials.features.conformance.actions.body",
    },
  ],
  [conversionMappingsPath]: [
    {
      title: "tutorials.features.conversionMappings.overview.title",
      body: "tutorials.features.conversionMappings.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.conversionMappings.rules.title",
      body: "tutorials.features.conversionMappings.rules.body",
    },
  ],
  [exportBackstagePath]: [
    {
      title: "tutorials.features.exportBackstage.overview.title",
      body: "tutorials.features.exportBackstage.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.exportBackstage.actions.title",
      body: "tutorials.features.exportBackstage.actions.body",
    },
  ],
  [entitySourcesPath]: [
    {
      title: "tutorials.features.entitySources.overview.title",
      body: "tutorials.features.entitySources.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.entitySources.rows.title",
      body: "tutorials.features.entitySources.rows.body",
    },
    {
      title: "tutorials.features.entitySources.export.title",
      body: "tutorials.features.entitySources.export.body",
    },
  ],
  [ontologyImportPath]: [
    {
      title: "tutorials.features.ontologyImport.overview.title",
      body: "tutorials.features.ontologyImport.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.ontologyImport.source.title",
      body: "tutorials.features.ontologyImport.source.body",
      target: "ontology-import-source",
    },
    {
      title: "tutorials.features.ontologyImport.safety.title",
      body: "tutorials.features.ontologyImport.safety.body",
      illustration: "import",
    },
    {
      title: "tutorials.features.ontologyImport.roles.title",
      body: "tutorials.features.ontologyImport.roles.body",
    },
  ],
  "/hierarchies": [
    {
      title: "tutorials.features.hierarchies.overview.title",
      body: "tutorials.features.hierarchies.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.hierarchies.rules.title",
      body: "tutorials.features.hierarchies.rules.body",
    },
  ],
  [reviewPolicyPath]: [
    {
      title: "tutorials.features.reviewPolicy.overview.title",
      body: "tutorials.features.reviewPolicy.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.reviewPolicy.rules.title",
      body: "tutorials.features.reviewPolicy.rules.body",
    },
  ],
  "/users": [
    {
      title: "tutorials.features.users.overview.title",
      body: "tutorials.features.users.overview.body",
      target: "page-heading",
    },
    { title: "tutorials.features.users.safety.title", body: "tutorials.features.users.safety.body" },
  ],
  "/feature-flags": [
    {
      title: "tutorials.features.featureFlags.overview.title",
      body: "tutorials.features.featureFlags.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.featureFlags.actions.title",
      body: "tutorials.features.featureFlags.actions.body",
    },
  ],
  "/integration-clients": [
    {
      title: "tutorials.features.integrationClients.overview.title",
      body: "tutorials.features.integrationClients.overview.body",
      target: "page-heading",
    },
    {
      title: "tutorials.features.integrationClients.safety.title",
      body: "tutorials.features.integrationClients.safety.body",
    },
  ],
};
