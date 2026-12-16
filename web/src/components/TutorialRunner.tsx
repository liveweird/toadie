import { useEffect, useId, useMemo, useState } from "react";
import { ActionIcon, Button, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { useViewportSize } from "@mantine/hooks";
import { IconX } from "@tabler/icons-react";
import { Joyride, STATUS, type Step, type TooltipRenderProps } from "react-joyride";
import { useTranslation } from "react-i18next";
import type { TutorialStep } from "../tutorials/definitions";
import TutorialIllustration, { type TutorialIllustrationKind } from "./TutorialIllustration";

const PAGE_HEADING = '[data-tour="page-heading"]';

function visibleAnchor(name: string | undefined, pathname: string, viewport: { width: number; height: number }) {
  if (!name) return undefined;
  return [...document.querySelectorAll<HTMLElement>(`[data-tour="${name}"]`)].find((element) => {
    if (name === "page-heading" && element.dataset.tourPath !== pathname) return false;
    const { top, bottom, left, right, width, height } = element.getBoundingClientRect();
    return width > 0 && height > 0 && right > 0 && left < viewport.width && bottom > 0 && top < viewport.height;
  });
}

// Account-menu launches can cross a cold lazy route. Wait for its chrome, with a
// centered fallback if the destination failed to render a header within the deadline.
function useTourReady(feature: boolean, pathname: string) {
  const [ready, setReady] = useState(false);
  useEffect(() => {
    if (ready) return;
    const reveal = () => setReady(true);
    const check = () => {
      const heading = document.querySelector<HTMLElement>(PAGE_HEADING);
      if (!feature || heading?.dataset.tourPath === pathname) reveal();
    };
    const observer = new MutationObserver(check);
    if (feature) observer.observe(document.body, { childList: true, subtree: true });
    const timeout = window.setTimeout(reveal, 3500);
    // Let the shell commit before measuring the mobile navbar or the new page.
    const frame = requestAnimationFrame(check);
    return () => {
      observer.disconnect();
      window.clearTimeout(timeout);
      cancelAnimationFrame(frame);
    };
  }, [feature, pathname, ready]);
  return ready;
}

function TutorialTooltip({ step, index, size, isLastStep, backProps, primaryProps, tooltipProps, skipProps, controls }: TooltipRenderProps) {
  const { t } = useTranslation();
  const titleId = useId();
  const descriptionId = useId();
  const illustration = step.data as TutorialIllustrationKind | undefined;
  return (
    <Paper
      {...tooltipProps}
      role="dialog"
      aria-labelledby={titleId}
      aria-describedby={descriptionId}
      p="md"
      radius="md"
      shadow="lg"
      withBorder
      w="min(390px, calc(100vw - 24px))"
      mah="calc(100dvh - 24px)"
      style={{ overflow: "auto" }}
      onKeyDown={(event) => {
        if (event.key === "Escape") {
          event.stopPropagation();
          controls.skip();
        }
        // The global command palette would otherwise open behind the tour's modal.
        if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k") {
          event.preventDefault();
          event.stopPropagation();
        }
      }}
    >
      <Stack gap="sm">
        <Group align="flex-start" justify="space-between" wrap="nowrap" gap="xs">
          <Stack gap={4}>
            <Text size="xs" c="dimmed">{t("tutorials.progress", { current: index + 1, total: size })}</Text>
            <Title id={titleId} order={2} size="h4">{step.title}</Title>
          </Stack>
          <ActionIcon {...skipProps} variant="subtle" color="gray" size="md">
            <IconX size={18} />
          </ActionIcon>
        </Group>
        <Text id={descriptionId} size="sm">{step.content}</Text>
        {illustration && <TutorialIllustration kind={illustration} />}
        <Group justify="flex-end" gap="xs">
          {index > 0 && <Button {...backProps} size="xs" variant="default">{t("tutorials.back")}</Button>}
          <Button {...primaryProps} size="xs">{t(isLastStep ? "tutorials.done" : "tutorials.next")}</Button>
        </Group>
      </Stack>
    </Paper>
  );
}

export default function TutorialRunner({ definitions, feature, pathname, onClose }: {
  definitions: readonly TutorialStep[];
  feature: boolean;
  pathname: string;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const viewport = useViewportSize();
  const ready = useTourReady(feature, pathname);
  const steps = useMemo<Step[]>(() => {
    if (!ready) return [];
    return definitions.map(({ target, title, body, illustration }) => {
      const anchor = visibleAnchor(target, pathname, viewport);
      return {
        target: anchor ?? "body",
        placement: anchor ? "auto" : "center",
        title: t(title),
        content: t(body),
        data: illustration,
      };
    });
  }, [definitions, pathname, ready, t, viewport]);

  if (!ready) return null;
  return (
    <Joyride
      steps={steps}
      run
      continuous
      tooltipComponent={TutorialTooltip}
      floatingOptions={{ hideArrow: true }}
      options={{
        zIndex: 10000,
        skipBeacon: true,
        skipScroll: true,
        blockTargetInteraction: true,
        overlayClickAction: false,
        dismissKeyAction: false,
      }}
      locale={{ back: t("tutorials.back"), next: t("tutorials.next"), last: t("tutorials.done"), skip: t("tutorials.close") }}
      onEvent={(_, controls) => {
        const { status } = controls.info();
        if (status === STATUS.FINISHED || status === STATUS.SKIPPED) onClose();
      }}
    />
  );
}
