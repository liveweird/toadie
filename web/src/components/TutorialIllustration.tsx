import type { ParseKeys } from "i18next";
import type { ComponentType } from "react";
import { useTranslation } from "react-i18next";
import themeClasses from "../theme.module.css";
import classes from "./TutorialIllustration.module.css";

export type TutorialIllustrationKind =
  | "worlds"
  | "hierarchy"
  | "matrix"
  | "import"
  | "catalogFilters"
  | "blueprintEntities"
  | "entityQuery";

function WorldsIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.worlds} aria-hidden="true">
      <div className={classes.workspace}>{t("tutorials.illustrations.worlds.workspace")}</div>
      <div className={classes.worldCards}>
        <div className={classes.worldCard}>
          <strong>{t("tutorials.illustrations.worlds.backstage")}</strong>
          <span>{t("tutorials.illustrations.worlds.catalog")}</span>
        </div>
        <div className={classes.worldCard}>
          <strong>{t("tutorials.illustrations.worlds.port")}</strong>
          <span>{t("tutorials.illustrations.worlds.ontology")}</span>
        </div>
      </div>
    </div>
  );
}

function HierarchyIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.hierarchy} aria-hidden="true">
      <div className={`${classes.frame} ${classes.domainFrame}`}>
        <span className={classes.frameLabel}>{t("tutorials.illustrations.hierarchy.domain")}</span>
        <div className={`${classes.frame} ${classes.systemFrame}`}>
          <span className={classes.frameLabel}>{t("tutorials.illustrations.hierarchy.system")}</span>
          <div className={classes.services}>
            <span className={classes.node}>{t("tutorials.illustrations.hierarchy.checkout")}</span>
            <span className={classes.node}>{t("tutorials.illustrations.hierarchy.payments")}</span>
          </div>
        </div>
      </div>
    </div>
  );
}

const matrixCells: ReadonlyArray<ReadonlyArray<{ category?: "cohesion" | "coupling"; count: number }>> = [
  [{ count: 0 }, { category: "cohesion", count: 2 }, { category: "coupling", count: 1 }],
  [{ count: 0 }, { count: 0 }, { count: 0 }],
  [{ category: "coupling", count: 3 }, { count: 0 }, { count: 0 }],
] as const;

function MatrixIllustration() {
  const { t } = useTranslation();
  const entities = [
    { name: t("tutorials.illustrations.matrix.checkout"), parent: t("tutorials.illustrations.matrix.parentA") },
    { name: t("tutorials.illustrations.matrix.payments"), parent: t("tutorials.illustrations.matrix.parentA") },
    { name: t("tutorials.illustrations.matrix.search"), parent: t("tutorials.illustrations.matrix.parentB") },
  ];
  const heading = ({ name, parent }: (typeof entities)[number], key: string) => (
    <span key={key} className={classes.matrixHeading}>
      <strong>{name}</strong>
      <small>{parent}</small>
    </span>
  );
  return (
    <div className={`${themeClasses.matrixHeat} ${classes.matrixWrap}`} aria-hidden="true">
      <div className={classes.matrix}>
        <span className={classes.matrixDirection}>{t("tutorials.illustrations.matrix.direction")}</span>
        {entities.map((entity) => heading(entity, `column-${entity.name}`))}
        {matrixCells.map((row, rowIndex) => (
          <div key={entities[rowIndex].name} className={classes.matrixRow}>
            {heading(entities[rowIndex], `row-${entities[rowIndex].name}`)}
            {row.map(({ category, count }, columnIndex) => (
              <span
                key={`${rowIndex}-${columnIndex}`}
                className={`${classes.matrixCell} ${category ? classes[category] : classes.zero}`}
              >
                {category === "cohesion" ? `● ${count}` : category === "coupling" ? `◆ ${count}` : "–"}
              </span>
            ))}
          </div>
        ))}
      </div>
      <div className={classes.legend}>
        <span className={classes.cohesion}>● {t("tutorials.illustrations.matrix.cohesion")}</span>
        <span className={classes.coupling}>◆ {t("tutorials.illustrations.matrix.coupling")}</span>
      </div>
    </div>
  );
}

function ImportIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.importFlow} aria-hidden="true">
      <div className={classes.sourceRow}>
        <div className={classes.source}>
          <strong>{t("tutorials.illustrations.import.port")}</strong>
          <span>{t("tutorials.illustrations.import.direct")}</span>
        </div>
        <div className={classes.source}>
          <strong>{t("tutorials.illustrations.import.backstage")}</strong>
          <span className={classes.mapping}>{t("tutorials.illustrations.import.mapping")}</span>
        </div>
      </div>
      <span className={classes.downArrow}>↓</span>
      <div className={classes.flowStep}>{t("tutorials.illustrations.import.check")}</div>
      <span className={classes.downArrow}>↓</span>
      <div className={`${classes.flowStep} ${classes.importStep}`}>
        {t("tutorials.illustrations.import.store")}
      </div>
    </div>
  );
}

function CatalogFiltersIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.catalogFilters} aria-hidden="true">
      <div className={classes.filterChips}>
        <span>{t("tutorials.illustrations.catalogFilters.kind")}</span>
        <span>{t("tutorials.illustrations.catalogFilters.lifecycle")}</span>
      </div>
      <div className={classes.savedLens}>
        <span className={classes.reuseMark}>↻</span>
        <strong>{t("tutorials.illustrations.catalogFilters.lens")}</strong>
        <small>{t("tutorials.illustrations.catalogFilters.private")}</small>
      </div>
      <span className={classes.downArrow}>↓</span>
      <div className={classes.visibleSlice}>
        <strong>{t("tutorials.illustrations.catalogFilters.visible")}</strong>
        <span>{t("tutorials.illustrations.catalogFilters.checkout")}</span>
        <span>{t("tutorials.illustrations.catalogFilters.payments")}</span>
        <small>{t("tutorials.illustrations.catalogFilters.count")}</small>
      </div>
    </div>
  );
}

function BlueprintEntitiesIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.blueprintEntities} aria-hidden="true">
      <div className={classes.blueprintCard}>
        <strong>{t("tutorials.illustrations.blueprintEntities.blueprint")}</strong>
        <span>{t("tutorials.illustrations.blueprintEntities.properties")}</span>
        <span>{t("tutorials.illustrations.blueprintEntities.relation")}</span>
      </div>
      <span className={classes.forkArrow}>↙ ↓ ↘</span>
      <div className={classes.entityInstances}>
        <div className={classes.entityCard}>
          <strong>{t("tutorials.illustrations.blueprintEntities.checkout")}</strong>
          <span>{t("tutorials.illustrations.blueprintEntities.checkoutValues")}</span>
        </div>
        <div className={classes.entityCard}>
          <strong>{t("tutorials.illustrations.blueprintEntities.payments")}</strong>
          <span>{t("tutorials.illustrations.blueprintEntities.paymentsValues")}</span>
        </div>
      </div>
    </div>
  );
}

function EntityQueryIllustration() {
  const { t } = useTranslation();
  return (
    <div className={classes.entityQuery} aria-hidden="true">
      <div className={classes.queryInputs}>
        <div className={classes.queryCard}>
          <strong>{t("tutorials.illustrations.entityQuery.query")}</strong>
          <span>{t("tutorials.illustrations.entityQuery.match")}</span>
        </div>
        <div className={classes.queryCard}>
          <strong>{t("tutorials.illustrations.entityQuery.filters")}</strong>
          <span>{t("tutorials.illustrations.entityQuery.blueprint")}</span>
        </div>
      </div>
      <div className={classes.runFlow}>
        <span>↓</span>
        <strong>{t("tutorials.illustrations.entityQuery.run")}</strong>
        <span>↓</span>
      </div>
      <div className={classes.queryResult}>
        <small>{t("tutorials.illustrations.entityQuery.result")}</small>
        <div className={classes.resultNodes}>
          <span>{t("tutorials.illustrations.entityQuery.checkout")}</span>
          <b>→</b>
          <span>{t("tutorials.illustrations.entityQuery.payments")}</span>
        </div>
      </div>
    </div>
  );
}

const ILLUSTRATIONS: Record<TutorialIllustrationKind, ComponentType> = {
  worlds: WorldsIllustration,
  hierarchy: HierarchyIllustration,
  matrix: MatrixIllustration,
  import: ImportIllustration,
  catalogFilters: CatalogFiltersIllustration,
  blueprintEntities: BlueprintEntitiesIllustration,
  entityQuery: EntityQueryIllustration,
};

const DESCRIPTIONS: Record<TutorialIllustrationKind, ParseKeys> = {
  worlds: "tutorials.illustrations.worlds.description",
  hierarchy: "tutorials.illustrations.hierarchy.description",
  matrix: "tutorials.illustrations.matrix.description",
  import: "tutorials.illustrations.import.description",
  catalogFilters: "tutorials.illustrations.catalogFilters.description",
  blueprintEntities: "tutorials.illustrations.blueprintEntities.description",
  entityQuery: "tutorials.illustrations.entityQuery.description",
};

export default function TutorialIllustration({ kind }: { kind: TutorialIllustrationKind }) {
  const { t } = useTranslation();
  const Illustration = ILLUSTRATIONS[kind];
  return (
    <figure className={classes.figure}>
      <Illustration />
      <figcaption className={classes.visuallyHidden}>
        {t(DESCRIPTIONS[kind])}
      </figcaption>
    </figure>
  );
}
