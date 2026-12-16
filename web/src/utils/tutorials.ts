import type { ParseKeys } from "i18next";
import type { en } from "../i18n";
import type { NavSection } from "./navigation";

type TutorialId = keyof typeof en.tutorials.features;

export type TutorialIllustrationKind = keyof typeof en.tutorials.figures;

export type TutorialStep = {
  title: ParseKeys;
  body: ParseKeys;
  target?: "navigation" | "search" | "account" | "page-heading";
  illustration?: TutorialIllustrationKind;
};

export const appTour: readonly TutorialStep[] = [
  { title: "tutorials.app.welcome.title", body: "tutorials.app.welcome.body" },
  { title: "tutorials.app.navigation.title", body: "tutorials.app.navigation.body", target: "navigation" },
  { title: "tutorials.app.search.title", body: "tutorials.app.search.body", target: "search" },
  { title: "tutorials.app.account.title", body: "tutorials.app.account.body", target: "account" },
];

const illustrations: Partial<Record<TutorialId, TutorialIllustrationKind>> = {
  home: "homeWindows",
  reportsDelivery: "sprintScope",
  reportsFlow: "workItemFlow",
  reportsPersonTrend: "rollingWindows",
  reportsCode: "issueLink",
  reportsDeepDive: "effortMeasures",
  dataSources: "syncPipeline",
};

export function featureTutorial(label: NavSection["items"][number]["label"]): readonly TutorialStep[] {
  // The sidebar label type guarantees this prefix and a corresponding tutorial key.
  const id = label.slice("appShell.nav.".length) as TutorialId;
  return [
    { title: `tutorials.features.${id}.overview.title`, body: `tutorials.features.${id}.overview.body`, target: "page-heading" },
    { title: `tutorials.features.${id}.actions.title`, body: `tutorials.features.${id}.actions.body`, illustration: illustrations[id] },
  ];
}
