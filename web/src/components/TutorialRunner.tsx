import { useEffect, useId, useMemo, useState } from "react";
import { ActionIcon, Box, Button, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { useViewportSize } from "@mantine/hooks";
import { IconBooks, IconX } from "@tabler/icons-react";
import { Joyride, STATUS, type Step, type TooltipRenderProps } from "react-joyride";
import { useTranslation } from "react-i18next";
import type { TutorialIllustrationKind, TutorialStep } from "../utils/tutorials";
import TutorialIllustration from "./TutorialIllustration";
import classes from "./Tutorial.module.css";

const PAGE_HEADING = '[data-tour="page-heading"]';

function visibleAnchor(name: TutorialStep["target"], pathname: string, viewport: { width: number; height: number }) {
  if (!name) return undefined;
  return [...document.querySelectorAll<HTMLElement>(`[data-tour="${name}"]`)].find((element) => {
    if (name === "page-heading" && element.dataset.tourPath !== pathname) return false;
    const { top, bottom, left, right, width, height } = element.getBoundingClientRect();
    return width > 0 && height > 0 && right > 0 && left < viewport.width && bottom > 0 && top < viewport.height;
  });
}

// Wait for the destination's lazy page chrome, then use a centered card if the
// heading still isn't available. The tour remains usable on failed or empty pages.
function useTourReady(feature: boolean, pathname: string) {
  const [ready, setReady] = useState(!feature);
  useEffect(() => {
    if (ready) return;
    const reveal = () => setReady(true);
    const check = () => {
      if (document.querySelector<HTMLElement>(PAGE_HEADING)?.dataset.tourPath === pathname) reveal();
    };
    const observer = new MutationObserver(check);
    observer.observe(document.body, { childList: true, subtree: true });
    const frame = requestAnimationFrame(check);
    const timeout = window.setTimeout(reveal, 3500);
    return () => {
      observer.disconnect();
      cancelAnimationFrame(frame);
      window.clearTimeout(timeout);
    };
  }, [pathname, ready]);
  return ready;
}

type TooltipData = { illustration?: TutorialIllustrationKind; onBrowse: () => void };

function TutorialTooltip({ step, index, size, isLastStep, backProps, primaryProps, tooltipProps, skipProps }: TooltipRenderProps) {
  const { t } = useTranslation();
  const titleId = useId();
  const descriptionId = useId();
  const { illustration, onBrowse } = step.data as TooltipData;
  return (
    <Paper
      {...tooltipProps}
      role="dialog"
      aria-labelledby={titleId}
      aria-describedby={descriptionId}
      className={classes.card}
      p="md"
      radius="md"
      shadow="lg"
      withBorder
    >
      <Group align="flex-start" justify="space-between" wrap="nowrap" gap="xs">
        <Stack gap={4}>
          <Text size="xs" c="dimmed">{t("tutorials.progress", { current: index + 1, total: size })}</Text>
          <Title id={titleId} order={2} size="h4">{step.title}</Title>
        </Stack>
        <ActionIcon {...skipProps} size="lg">
          <IconX size={18} aria-hidden />
        </ActionIcon>
      </Group>
      <Box component="section" aria-labelledby={titleId} tabIndex={0} className={classes.details}>
        <Stack gap="sm">
          <Text id={descriptionId} size="sm">{step.content}</Text>
          {illustration && <TutorialIllustration kind={illustration} />}
        </Stack>
      </Box>
      <Group justify="space-between" gap="xs">
        <Button
          variant="subtle"
          color="gray"
          size="compact-sm"
          leftSection={<IconBooks size={16} aria-hidden />}
          onClick={onBrowse}
        >
          {t("tutorials.browse")}
        </Button>
        <Group gap="xs">
          {index > 0 && <Button {...backProps} size="xs" variant="default">{t("tutorials.back")}</Button>}
          <Button {...primaryProps} size="xs">{t(isLastStep ? "tutorials.done" : "tutorials.next")}</Button>
        </Group>
      </Group>
    </Paper>
  );
}

export default function TutorialRunner({ definitions, feature, pathname, onBrowse, onClose }: {
  definitions: readonly TutorialStep[];
  feature: boolean;
  pathname: string;
  onBrowse: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const viewport = useViewportSize();
  const ready = useTourReady(feature, pathname);
  const steps = useMemo<Step[]>(() => {
    if (!ready) return [];
    return definitions.map(({ target, title, body, illustration }) => {
      // On very short viewports, center the card so its controls stay reachable.
      const anchor = viewport.height >= 360 ? visibleAnchor(target, pathname, viewport) : undefined;
      return {
        target: anchor ?? "body",
        placement: anchor ? "auto" : "center",
        title: t(title),
        content: t(body),
        data: { illustration, onBrowse } satisfies TooltipData,
      };
    });
  }, [definitions, onBrowse, pathname, ready, t, viewport]);

  if (!ready) return null;
  return (
    <Joyride
      steps={steps}
      run
      continuous
      tooltipComponent={TutorialTooltip}
      floatingOptions={{ hideArrow: true, shiftOptions: { crossAxis: true } }}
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
