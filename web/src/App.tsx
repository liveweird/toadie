import { lazy, Suspense, useContext } from "react";
import { Anchor, AppShell, Box, Burger, Flex, Group, NavLink, ScrollArea, Text } from "@mantine/core";
import { useDisclosure } from "@mantine/hooks";
import { Link as RouterLink, Outlet, Route, Routes, useLocation } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { isAdmin } from "./api/session";
import { RedirectIfAuthed, RequireAuth } from "./auth";
import BrandLogo from "./components/BrandLogo";
import CommandPalette from "./components/CommandPalette";
import ConformanceGate from "./components/ConformanceGate";
import HomeRedirect from "./components/HomeRedirect";
import LoadingBlock from "./components/LoadingBlock";
import TutorialButton from "./components/TutorialButton";
import TutorialProvider from "./components/TutorialProvider";
import UserMenu from "./components/UserMenu";
import VersionStamp from "./components/VersionStamp";
import WorldSwitch from "./components/WorldSwitch";
import ErrorBoundary, { RouteErrorBoundary } from "./components/ErrorBoundary";
import TelemetryPanelCrash from "./components/TelemetryPanelCrash";
import { setTelemetryPanelOpen, useTelemetryPanelOpen } from "./hooks/useTelemetryPanel";
import { useNavFeatures } from "./hooks/useNavFeatures";
import { useWorld } from "./hooks/useWorld";
import { TutorialContext } from "./tutorials/context";
import { activeNavPath, hierarchyPath, homeOf, sectionsFor, type NavFeature, type NavLeaf } from "./utils/navigation";
import classes from "./theme.module.css";

// The ADMIN telemetry panel: a lazy chunk a non-admin never downloads (it is only mounted for an ADMIN with the panel open).
const TelemetryPanel = lazy(() => import("./components/TelemetryPanel"));
const Login = lazy(() => import("./pages/Login"));
const SsoCallback = lazy(() => import("./pages/SsoCallback"));
const ResetPassword = lazy(() => import("./pages/ResetPassword"));
const ConfirmPasswordReset = lazy(() => import("./pages/ConfirmPasswordReset"));
const Hierarchy = lazy(() => import("./pages/Hierarchy"));
const Blueprints = lazy(() => import("./pages/Blueprints"));
const CreateBlueprint = lazy(() => import("./pages/CreateBlueprint"));
const EditBlueprint = lazy(() => import("./pages/EditBlueprint"));
const Entities = lazy(() => import("./pages/Entities"));
const CreateEntity = lazy(() => import("./pages/CreateEntity"));
const EditEntity = lazy(() => import("./pages/EditEntity"));
const ViewEntity = lazy(() => import("./pages/ViewEntity"));
const EntityBulkChange = lazy(() => import("./pages/EntityBulkChange"));
const EntityVersions = lazy(() => import("./pages/EntityVersions"));
const EntityGraph = lazy(() => import("./pages/EntityGraph"));
const EntityMatrix = lazy(() => import("./pages/EntityMatrix"));
const EntityHierarchy = lazy(() => import("./pages/EntityHierarchy"));
const EntityErrorsPage = lazy(() => import("./pages/EntityErrors"));
const ConformanceRules = lazy(() => import("./pages/ConformanceRules"));
const ConformanceRule = lazy(() => import("./pages/ConformanceRule"));
const EntitySources = lazy(() => import("./pages/EntitySources"));
const EntitySource = lazy(() => import("./pages/EntitySource"));
const ImportOntology = lazy(() => import("./pages/ImportOntology"));
const ExportToBackstage = lazy(() => import("./pages/ExportToBackstage"));
const ConversionMappings = lazy(() => import("./pages/ConversionMappings"));
const CreateConversionMapping = lazy(() => import("./pages/CreateConversionMapping"));
const EditConversionMapping = lazy(() => import("./pages/EditConversionMapping"));
const CatalogFiles = lazy(() => import("./pages/CatalogFiles"));
const CreateCatalogFile = lazy(() => import("./pages/CreateCatalogFile"));
const ImportCatalogFiles = lazy(() => import("./pages/ImportCatalogFiles"));
const EditCatalogFile = lazy(() => import("./pages/EditCatalogFile"));
const ErrorsPage = lazy(() => import("./pages/Errors"));
const Namespaces = lazy(() => import("./pages/Namespaces"));
const Labels = lazy(() => import("./pages/Labels"));
const Tags = lazy(() => import("./pages/Tags"));
const Types = lazy(() => import("./pages/Types"));
const Lifecycles = lazy(() => import("./pages/Lifecycles"));
const Hierarchies = lazy(() => import("./pages/Hierarchies"));
const ReviewPolicy = lazy(() => import("./pages/ReviewPolicy"));
const Annotations = lazy(() => import("./pages/Annotations"));
const Users = lazy(() => import("./pages/Users"));
const UserFeatures = lazy(() => import("./pages/UserFeatures"));
const FeatureFlags = lazy(() => import("./pages/FeatureFlags"));
const IntegrationClients = lazy(() => import("./pages/IntegrationClients"));
const CreateUser = lazy(() => import("./pages/CreateUser"));
const EditUser = lazy(() => import("./pages/EditUser"));
const ChangePassword = lazy(() => import("./pages/ChangePassword"));
const Graph = lazy(() => import("./pages/Graph"));
const Changelog = lazy(() => import("./pages/Changelog"));
const NotFound = lazy(() => import("./pages/NotFound"));

function RouteFallback() {
  return (
    <LoadingBlock mih={200} />
  );
}

function Shell() {
  const navFeatures = useNavFeatures();
  return (
    <TutorialProvider admin={isAdmin()} features={navFeatures}>
      <ShellLayout navFeatures={navFeatures} />
    </TutorialProvider>
  );
}

function ShellLayout({ navFeatures }: { navFeatures: ReadonlySet<NavFeature> }) {
  const { t } = useTranslation();
  const [opened, { toggle, close }] = useDisclosure();
  const showTourNavigation = useContext(TutorialContext)?.showTourNavigation ?? false;
  const navbarOpened = opened || showTourNavigation;
  const { pathname } = useLocation();
  const { world, switchTo } = useWorld();
  // The telemetry panel: the stored flag is device-level, but a stored `true` shows nothing to a non-admin.
  const panelStored = useTelemetryPanelOpen();
  const showPanel = isAdmin() && panelStored;
  const closePanel = () => setTelemetryPanelOpen(false);

  // The nav model lives in utils/navigation.ts (shared with the command palette): ONE
  // world's sections plus the global ones, admin-only leaves filtered per session (the
  // routes are guarded too), an empty section disappearing with them.
  const sections = sectionsFor(world, isAdmin(), navFeatures);
  const activeTo = activeNavPath(
    pathname,
    sections.flatMap((section) => section.items),
  );

  const renderLeaf = (leaf: NavLeaf) => {
    const active = leaf.to === activeTo;
    const Icon = leaf.icon;
    return (
      <NavLink
        key={leaf.to}
        component={RouterLink}
        to={leaf.to}
        active={active}
        aria-current={active ? "page" : undefined}
        label={t(leaf.label)}
        leftSection={<Icon size={18} stroke={1.5} />}
        onClick={close}
      />
    );
  };

  return (
    <AppShell
      header={{ height: 48 }}
      navbar={{ width: 240, breakpoint: "sm", collapsed: { mobile: !navbarOpened } }}
      transitionDuration={showTourNavigation ? 0 : undefined}
      // 420 px beside the page from `lg` up (the content gives way: at 1200 px the 240 px navbar and the panel still leave ~540 px);
      // below it the panel covers the page edge to edge, since a pushed 420 px next to the navbar would leave a sliver.
      aside={{ width: 420, breakpoint: "lg", collapsed: { desktop: !showPanel, mobile: !showPanel } }}
      padding="md"
    >
      <AppShell.Header>
        <a href="#main-content" className="skip-link">
          {t("appShell.skipToContent")}
        </a>
        <Group h={48} px={{ base: "xs", sm: "md" }} justify="space-between" wrap="nowrap">
          <Group gap="sm" wrap="nowrap">
            <Burger opened={navbarOpened} onClick={toggle} hiddenFrom="sm" size="sm" aria-label={t("appShell.navigation")} />
            <Anchor component={RouterLink} to={homeOf(world)} underline="never" c="inherit">
              <Group gap="sm" wrap="nowrap">
                <BrandLogo />
                <Text fw={600} size="md" className={classes.brandText}>
                  {t("appShell.brand")}
                </Text>
              </Group>
            </Anchor>
          </Group>
          <Flex gap={{ base: "xs", sm: "sm" }} align="center" wrap="nowrap">
            <TutorialButton />
            <CommandPalette world={world} />
            <UserMenu />
          </Flex>
        </Group>
      </AppShell.Header>

      <AppShell.Navbar p="xs">
        {/* The world switch is always the first thing in the navbar, above the scrolling
            sections — closing the mobile drawer is the leaf-click idiom applied to a switch. */}
        <AppShell.Section
          pb="xs"
          data-tour="world-switch"
          style={{ borderBottom: "1px solid var(--mantine-color-default-border)" }}
        >
          <WorldSwitch
            world={world}
            onChange={(next) => {
              close();
              switchTo(next);
            }}
          />
        </AppShell.Section>
        {/* The link list scrolls when it outgrows the viewport; the version stamp stays pinned. */}
        <AppShell.Section grow component={ScrollArea} type="hover" scrollbarSize={6} offsetScrollbars>
          {sections.map((section, index) => (
            // A labelled, always-open block — never a toggle, so every leaf stays in the DOM
            // for tests and deep links.
            <Box key={section.label} role="group" aria-label={t(section.label)}>
              <Text component="div" className={classes.navSectionLabel} data-tour={index === 0 ? "navigation" : undefined}>
                {t(section.label)}
              </Text>
              {section.items.map(renderLeaf)}
            </Box>
          ))}
        </AppShell.Section>
        <AppShell.Section pt="xs" style={{ borderTop: "1px solid var(--mantine-color-default-border)" }}>
          <VersionStamp to="/changelog" ta="center" pt={4} />
        </AppShell.Section>
      </AppShell.Navbar>

      <AppShell.Main id="main-content" tabIndex={-1}>
        {/* A page crash stays inside the main area — header/nav keep working, and navigating
            anywhere remounts the boundary (see components/ErrorBoundary.tsx). The inner
            Suspense keeps the shell mounted while a lazy page chunk loads. */}
        <RouteErrorBoundary>
          <Suspense fallback={<RouteFallback />}>
            <Outlet />
          </Suspense>
        </RouteErrorBoundary>
      </AppShell.Main>

      {showPanel && (
        <AppShell.Aside aria-label={t("telemetry.title")}>
          {/* Outside every route boundary: its own, with a way to close it (the open flag survives a reload). */}
          <ErrorBoundary fallback={<TelemetryPanelCrash onClose={closePanel} />}>
            <Suspense fallback={<LoadingBlock />}>
              <TelemetryPanel onClose={closePanel} />
            </Suspense>
          </ErrorBoundary>
        </AppShell.Aside>
      )}
    </AppShell>
  );
}

export default function App() {
  return (
    <Suspense fallback={<RouteFallback />}>
      <Routes>
        <Route
          path="/login"
          element={
            <RedirectIfAuthed>
              <Login />
            </RedirectIfAuthed>
          }
        />
        {/* Public and deliberately NOT inside RedirectIfAuthed: a signed-in browser finishing an SSO
            attempt must still consume its one-time code (switching accounts, or replacing a stale session). */}
        <Route path="/login/sso" element={<SsoCallback />} />
        <Route path="/reset-password" element={<ResetPassword />} />
        <Route path="/reset-password/confirm" element={<ConfirmPasswordReset />} />
        <Route element={<RequireAuth />}>
          <Route element={<Shell />}>
            <Route index element={<HomeRedirect />} />
            <Route path={hierarchyPath.slice(1)} element={<Hierarchy />} />
            <Route path="files" element={<CatalogFiles />} />
            <Route path="files/new" element={<CreateCatalogFile />} />
            <Route path="files/import" element={<ImportCatalogFiles />} />
            <Route path="files/:id/edit" element={<EditCatalogFile />} />
            <Route path="blueprints" element={<Blueprints />} />
            <Route path="blueprints/new" element={<CreateBlueprint />} />
            <Route path="blueprints/:id/edit" element={<EditBlueprint />} />
            <Route path="entities" element={<Entities />} />
            <Route path="entities/new" element={<CreateEntity />} />
            <Route path="entities/bulk-change" element={<EntityBulkChange />} />
            <Route path="entities/versions" element={<EntityVersions />} />
            <Route path="entities/:id/edit" element={<EditEntity />} />
            {/* The entity page (2.44.0), by identity: the path form and the query form share one element. */}
            <Route path="entities/view" element={<ViewEntity />} />
            <Route path="entities/:blueprint/:identifier" element={<ViewEntity />} />
            <Route path="entity-graph" element={<EntityGraph />} />
            <Route path="entity-matrix" element={<EntityMatrix />} />
            <Route path="entity-hierarchy" element={<EntityHierarchy />} />
            <Route path="ontology/errors" element={<EntityErrorsPage />} />
            {/* The Conformance pages render only while the status probe says the feature is on. */}
            <Route
              path="ontology/conformance"
              element={
                <ConformanceGate>
                  <ConformanceRules />
                </ConformanceGate>
              }
            />
            <Route
              path="ontology/conformance/:key"
              element={
                <ConformanceGate>
                  <ConformanceRule />
                </ConformanceGate>
              }
            />
            <Route path="ontology/sources" element={<EntitySources />} />
            <Route path="ontology/sources/:key" element={<EntitySource />} />
            <Route path="ontology/import" element={<ImportOntology />} />
            <Route path="ontology/export-backstage" element={<ExportToBackstage />} />
            <Route path="ontology/mappings" element={<ConversionMappings />} />
            <Route path="ontology/mappings/new" element={<CreateConversionMapping />} />
            <Route path="ontology/mappings/:id/edit" element={<EditConversionMapping />} />
            <Route path="errors" element={<ErrorsPage />} />
            <Route path="graph" element={<Graph />} />
            <Route path="namespaces" element={<Namespaces />} />
            <Route path="labels" element={<Labels />} />
            <Route path="tags" element={<Tags />} />
            <Route path="types" element={<Types />} />
            <Route path="lifecycles" element={<Lifecycles />} />
            <Route path="hierarchies" element={<Hierarchies />} />
            <Route path="review-policy" element={<ReviewPolicy />} />
            <Route path="annotations" element={<Annotations />} />
            <Route path="users" element={<Users />} />
            <Route path="users/new" element={<CreateUser />} />
            <Route path="users/:id/edit" element={<EditUser />} />
            <Route path="users/:id/features" element={<UserFeatures />} />
            <Route path="feature-flags" element={<FeatureFlags />} />
            <Route path="integration-clients" element={<IntegrationClients />} />
            <Route path="change-password" element={<ChangePassword />} />
            <Route path="changelog" element={<Changelog />} />
            {/* The authenticated catch-all — LAST child, never feature-gated. */}
            <Route path="*" element={<NotFound />} />
          </Route>
        </Route>
      </Routes>
    </Suspense>
  );
}
