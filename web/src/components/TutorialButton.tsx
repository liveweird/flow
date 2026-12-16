import { lazy, Suspense, useCallback, useEffect, useRef, useState } from "react";
import { ActionIcon, Modal, Tooltip } from "@mantine/core";
import { IconHelpCircle } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate } from "react-router-dom";
import type { NavSection } from "../utils/navigation";
import { appTour, featureTutorial, type TutorialStep } from "../utils/tutorials";
import ErrorBoundary from "./ErrorBoundary";
import TutorialLibrary from "./TutorialLibrary";

const TutorialRunner = lazy(() => import("./TutorialRunner"));

type Leaf = NavSection["items"][number];
type Overlay =
  | { kind: "library" }
  | { kind: "tour"; steps: readonly TutorialStep[]; leaf?: string; awaitingPath?: string };

export default function TutorialButton({ sections, activeTo }: { sections: NavSection[]; activeTo: string | null }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { pathname } = useLocation();
  const [lastPath, setLastPath] = useState(pathname);
  const [overlay, setOverlay] = useState<Overlay | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const wasOpen = useRef(false);
  const leaves = sections.flatMap((section) => section.items);
  const current = leaves.find((leaf) => leaf.to === activeTo);

  // Library launches may cross a lazy route. Other page changes end the tour.
  // Query-only changes can be the destination restoring saved filters.
  if (pathname !== lastPath) {
    setLastPath(pathname);
    setOverlay(overlay?.kind === "tour" && overlay.awaitingPath === pathname
      ? { ...overlay, awaitingPath: undefined }
      : null);
  }
  if (overlay?.kind === "tour" && overlay.leaf && !leaves.some((leaf) => leaf.to === overlay.leaf)) {
    setOverlay(null);
  }

  const close = useCallback(() => setOverlay(null), []);
  const browse = useCallback(() => setOverlay({ kind: "library" }), []);
  const open = overlay !== null;
  const runningTour = overlay?.kind === "tour";

  useEffect(() => {
    const restore = wasOpen.current && !open;
    wasOpen.current = open;
    if (!restore) return;
    // The library/runner may have focused a control that no longer exists.
    const frame = requestAnimationFrame(() => trigger.current?.focus({ preventScroll: true }));
    return () => cancelAnimationFrame(frame);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    function onKeyDown(event: KeyboardEvent) {
      const palette = (event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k";
      const exit = runningTour && event.key === "Escape";
      if (!palette && !exit) return;
      event.preventDefault();
      event.stopPropagation();
      if (exit) close();
    }
    // Also cover the interval before the lazy runner or the destination mounts.
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [close, open, runningTour]);

  function startFeature(leaf: Leaf) {
    const awaitingPath = leaf.to === activeTo ? undefined : leaf.to;
    setOverlay({ kind: "tour", leaf: leaf.to, steps: featureTutorial(leaf.label), awaitingPath });
    if (awaitingPath) void navigate(awaitingPath);
  }

  const label = t(current ? "tutorials.launch" : "tutorials.label");
  return (
    <>
      <Tooltip label={label} events={{ hover: true, focus: true, touch: false }}>
        <ActionIcon
          ref={trigger}
          size={44}
          aria-label={label}
          aria-haspopup="dialog"
          onClick={() => current ? startFeature(current) : browse()}
        >
          <IconHelpCircle size={20} stroke={1.5} aria-hidden />
        </ActionIcon>
      </Tooltip>
      {overlay?.kind === "library" && (
        <TutorialLibrary
          sections={sections}
          onClose={close}
          onQuickTour={() => setOverlay({ kind: "tour", steps: appTour })}
          onSelect={startFeature}
        />
      )}
      {overlay?.kind === "tour" && !overlay.awaitingPath && (
        <ErrorBoundary fallback={(
          <Modal
            opened
            onClose={close}
            title={t("common.errorBoundary.title")}
            closeButtonProps={{ "aria-label": t("common.action.close") }}
            returnFocus={false}
          >
            {t("common.errorBoundary.message")}
          </Modal>
        )}>
          <Suspense fallback={null}>
            <TutorialRunner
              definitions={overlay.steps}
              feature={Boolean(overlay.leaf)}
              pathname={pathname}
              onBrowse={browse}
              onClose={close}
            />
          </Suspense>
        </ErrorBoundary>
      )}
    </>
  );
}
