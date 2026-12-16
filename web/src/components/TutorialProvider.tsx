import { lazy, Suspense, useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { Button, Modal, SimpleGrid, Stack, Title } from "@mantine/core";
import { IconPlayerPlay } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate } from "react-router-dom";
import { TutorialContext } from "../tutorials/context";
import { appTour, featureTutorials, type TutorialStep } from "../tutorials/definitions";
import { sectionsFor, WORLD_INFO, WORLDS, type NavFeature } from "../utils/navigation";
import ErrorBoundary from "./ErrorBoundary";

const TutorialRunner = lazy(() => import("./TutorialRunner"));

type Launch = { path: string; steps: readonly TutorialStep[]; awaitingNavigation: boolean };

export default function TutorialProvider({ children, admin, features }: {
  children: ReactNode;
  admin: boolean;
  features: ReadonlySet<NavFeature>;
}) {
  const { t } = useTranslation();
  const location = useLocation();
  const path = location.pathname.replace(/\/$/, "") || "/";
  const navigate = useNavigate();
  const [libraryOpen, setLibraryOpen] = useState(false);
  const [launch, setLaunch] = useState<Launch | null>(null);
  const [locationKey, setLocationKey] = useState(location.key);
  const origin = useRef<HTMLButtonElement | null>(null);
  const previous = useRef({ locationKey: location.key, active: false });
  const groups = WORLDS.map((world) => ({
    label: WORLD_INFO[world].label,
    leaves: sectionsFor(world, admin, features).filter((section) => section.world === world).flatMap((section) => section.items),
  }));
  for (const section of sectionsFor(WORLDS[0], admin, features)) {
    if (section.world === "global") groups.push({ label: section.label, leaves: [...section.items] });
  }
  const allowed = new Set(groups.flatMap((group) => group.leaves.map((leaf) => leaf.to)));

  // Only an expected navigation from the chooser can carry a launch across a location change.
  // This also ends a running tour on browser Back/Forward without remounting the app shell.
  if (locationKey !== location.key) {
    setLocationKey(location.key);
    setLibraryOpen(false);
    setLaunch(launch?.awaitingNavigation && launch.path === path ? { ...launch, awaitingNavigation: false } : null);
  }

  const restoreFocus = useCallback(() => {
    const trigger = origin.current;
    requestAnimationFrame(() => {
      if (trigger?.isConnected) trigger.focus({ preventScroll: true });
    });
  }, []);

  // Joyride's own focus return may point at the library button that launched it. The
  // help or account trigger survives client-side navigation in the shared shell.
  useEffect(() => {
    const from = previous.current;
    const active = libraryOpen || launch !== null;
    previous.current = { locationKey: location.key, active };
    if (from.locationKey !== location.key && from.active && !active) restoreFocus();
  }, [launch, libraryOpen, location.key, restoreFocus]);

  function closeLibrary() {
    setLibraryOpen(false);
    restoreFocus();
  }

  function closeTutorial() {
    setLaunch(null);
    restoreFocus();
  }

  function startFeature(to: string) {
    const steps = allowed.has(to) ? featureTutorials[to] : undefined;
    if (!steps) return;
    setLibraryOpen(false);
    setLaunch({ path: to, steps, awaitingNavigation: to !== path });
    if (to !== path) void navigate(to);
  }

  const startCurrent = allowed.has(path) && featureTutorials[path] ? (trigger: HTMLButtonElement) => {
    origin.current = trigger;
    startFeature(path);
  } : undefined;
  const running = launch && !launch.awaitingNavigation && (launch.steps === appTour || allowed.has(path));

  return (
    <TutorialContext.Provider value={{
      openLibrary: (trigger) => {
        origin.current = trigger;
        setLibraryOpen(true);
      },
      startCurrent,
      showTourNavigation: Boolean(running && launch.steps === appTour),
    }}>
      {children}
      {libraryOpen && (
        <Modal opened onClose={closeLibrary} title={t("tutorials.label")} size="xl" centered returnFocus={false}>
          <Stack gap="lg">
            <Button
              data-autofocus
              style={{ alignSelf: "start" }}
              leftSection={<IconPlayerPlay size={16} />}
              onClick={() => {
                setLibraryOpen(false);
                setLaunch({ path, steps: appTour, awaitingNavigation: false });
              }}
            >
              {t("tutorials.quickTour")}
            </Button>
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="lg">
              {groups.map(({ label, leaves }) => (
                <Stack key={label} gap={4}>
                  <Title order={3} size="sm" mb={4}>{t(label)}</Title>
                  {leaves.filter((leaf) => featureTutorials[leaf.to]).map((leaf) => (
                    <Button
                      key={leaf.to}
                      variant="subtle"
                      color="gray"
                      size="compact-sm"
                      justify="flex-start"
                      styles={{ root: { height: "auto", minHeight: 28 }, label: { whiteSpace: "normal", textAlign: "start" } }}
                      onClick={() => startFeature(leaf.to)}
                    >
                      {t(leaf.label)}
                    </Button>
                  ))}
                </Stack>
              ))}
            </SimpleGrid>
          </Stack>
        </Modal>
      )}
      {running && (
        <ErrorBoundary fallback={<Modal opened onClose={closeTutorial} title={t("common.errorBoundary.title")}>
          {t("common.errorBoundary.message")}
        </Modal>}>
          <Suspense fallback={null}>
            <TutorialRunner
              definitions={launch.steps}
              feature={launch.steps !== appTour}
              pathname={location.pathname}
              onClose={closeTutorial}
            />
          </Suspense>
        </ErrorBoundary>
      )}
    </TutorialContext.Provider>
  );
}
