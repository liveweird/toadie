import i18n from "i18next";
import { initReactI18next } from "react-i18next";
import LanguageDetector from "i18next-browser-languagedetector";

// Per-namespace resource files (one folder per language). Each area file is merged into a single
// `translation` namespace keyed by area, so keys read as e.g. `common.action.logout`,
// `auth.signIn`. Only EN is imported statically: the typed `en` tree below is the canonical key
// set (src/i18next.d.ts) AND the runtime fallback bundle; every other language is
// auto-discovered from its `locales/<lang>/` folder by the glob further down.
import enCommon from "./locales/en/common.json";
import enAppShell from "./locales/en/appShell.json";
import enAnnotations from "./locales/en/annotations.json";
import enAuth from "./locales/en/auth.json";
import enBlueprints from "./locales/en/blueprints.json";
import enCatalog from "./locales/en/catalog.json";
import enChangelog from "./locales/en/changelog.json";
import enConformance from "./locales/en/conformance.json";
import enConversion from "./locales/en/conversion.json";
import enEntities from "./locales/en/entities.json";
import enEntityBulk from "./locales/en/entityBulk.json";
import enEntityErrors from "./locales/en/entityErrors.json";
import enEntityGraph from "./locales/en/entityGraph.json";
import enEntityHierarchy from "./locales/en/entityHierarchy.json";
import enEntityMatrix from "./locales/en/entityMatrix.json";
import enEntityReview from "./locales/en/entityReview.json";
import enEntityQueries from "./locales/en/entityQueries.json";
import enEntityQuery from "./locales/en/entityQuery.json";
import enEntitySources from "./locales/en/entitySources.json";
import enEntityVersions from "./locales/en/entityVersions.json";
import enErrors from "./locales/en/errors.json";
import enGraph from "./locales/en/graph.json";
import enHierarchy from "./locales/en/hierarchy.json";
import enHierarchies from "./locales/en/hierarchies.json";
import enIntegration from "./locales/en/integration.json";
import enLabels from "./locales/en/labels.json";
import enLenses from "./locales/en/lenses.json";
import enLifecycles from "./locales/en/lifecycles.json";
import enNamespaces from "./locales/en/namespaces.json";
import enOntology from "./locales/en/ontology.json";
import enSync from "./locales/en/sync.json";
import enTags from "./locales/en/tags.json";
import enTelemetry from "./locales/en/telemetry.json";
import enTutorials from "./locales/en/tutorials.json";
import enTypes from "./locales/en/types.json";
import enUsers from "./locales/en/users.json";

/**
 * The build-time supported-language set. Adding a language: a complete `locales/<lang>/`
 * folder (parity-gated), one code here, and one NATIVE_LANGUAGE_NAMES line. English is THE
 * default and the display fallback everywhere.
 */
export const SUPPORTED_LANGUAGES = ["en", "pl"] as const;

export type SupportedLanguage = (typeof SUPPORTED_LANGUAGES)[number];

/**
 * Each language names itself — deliberate constants, not translations (a switcher entry must
 * be readable BEFORE switching) and not Intl.DisplayNames (which yields lowercase "polski"
 * and varies across engines). The Record enforces one line per supported language.
 */
export const NATIVE_LANGUAGE_NAMES: Record<SupportedLanguage, string> = {
  en: "English",
  pl: "Polski",
};

/** Narrow an arbitrary language tag to a supported one, defaulting to English. */
export function asSupportedLanguage(lang: string | undefined): SupportedLanguage {
  return (SUPPORTED_LANGUAGES as readonly string[]).includes(lang ?? "")
    ? (lang as SupportedLanguage)
    : "en";
}

const LANGUAGE_STORAGE_KEY = "toadie.lang";

/**
 * Exported for the i18next type augmentation (src/i18next.d.ts): the EN tree is the
 * canonical key set every t() call is checked against. Knip cannot trace the d.ts
 * consumer, hence the public tag.
 * @public
 */
export const en = {
  common: enCommon,
  appShell: enAppShell,
  annotations: enAnnotations,
  auth: enAuth,
  blueprints: enBlueprints,
  catalog: enCatalog,
  changelog: enChangelog,
  conformance: enConformance,
  conversion: enConversion,
  entities: enEntities,
  entityBulk: enEntityBulk,
  entityErrors: enEntityErrors,
  entityGraph: enEntityGraph,
  entityHierarchy: enEntityHierarchy,
  entityMatrix: enEntityMatrix,
  entityReview: enEntityReview,
  entityQueries: enEntityQueries,
  entityQuery: enEntityQuery,
  entitySources: enEntitySources,
  entityVersions: enEntityVersions,
  errors: enErrors,
  graph: enGraph,
  hierarchy: enHierarchy,
  hierarchies: enHierarchies,
  integration: enIntegration,
  labels: enLabels,
  lenses: enLenses,
  lifecycles: enLifecycles,
  namespaces: enNamespaces,
  ontology: enOntology,
  sync: enSync,
  tags: enTags,
  telemetry: enTelemetry,
  tutorials: enTutorials,
  types: enTypes,
  users: enUsers,
};

// Every non-EN bundle is assembled from its locales/<lang>/ folder — adding a language never
// adds imports here. Eager on purpose: at 2 shipped languages the whole set rides the main
// chunk; move non-EN to lazy loading when a 3rd language ships or a bundle grows large.
const NON_EN_MODULES = import.meta.glob<Record<string, unknown>>(
  ["./locales/*/*.json", "!./locales/en/**"],
  { eager: true, import: "default" },
);

function bundleFor(lang: SupportedLanguage): Record<string, unknown> {
  const bundle: Record<string, unknown> = {};
  for (const [path, module] of Object.entries(NON_EN_MODULES)) {
    const match = /\/([^/]+)\/([^/]+)\.json$/.exec(path);
    if (!match || match[1] !== lang) continue;
    bundle[match[2]] = module;
  }
  return bundle;
}

i18n
  .use(LanguageDetector)
  .use(initReactI18next)
  .init({
    resources: Object.fromEntries(
      SUPPORTED_LANGUAGES.map((lang) => [
        lang,
        { translation: lang === "en" ? en : bundleFor(lang) },
      ]),
    ),
    fallbackLng: "en",
    supportedLngs: SUPPORTED_LANGUAGES,
    // Map e.g. pl-PL -> pl.
    nonExplicitSupportedLngs: true,
    interpolation: {
      // React already escapes interpolated values.
      escapeValue: false,
    },
    detection: {
      order: ["localStorage", "navigator"],
      caches: ["localStorage"],
      lookupLocalStorage: LANGUAGE_STORAGE_KEY,
    },
  });

// Keep the document language in sync so assistive tech and the browser pick the right locale.
function syncDocumentLang(lng: string) {
  if (typeof document !== "undefined") {
    document.documentElement.lang = lng;
  }
}
syncDocumentLang(i18n.resolvedLanguage ?? "en");
i18n.on("languageChanged", syncDocumentLang);

export default i18n;
