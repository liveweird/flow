import type { ParseKeys } from "i18next";
import type { en } from "../i18n";
import {
  IconAdjustments,
  IconCalendarOff,
  IconCalendarStats,
  IconChartAreaLine,
  IconChartBar,
  IconChecklist,
  IconCoin,
  IconGitMerge,
  IconTarget,
  IconHistory,
  IconHome2,
  IconKey,
  IconPlugConnected,
  IconScale,
  IconTimeline,
  IconToggleLeft,
  IconUsers,
  IconUsersGroup,
  IconZoomScan,
  type Icon,
} from "@tabler/icons-react";
import { capacityPath } from "./capacityLinks";
import { dataSourcesPath } from "./dataSourceLinks";
import { CODE_TABS, codeActivityPath, commitmentsPath, comparePeoplePath, costsPath, dataQualityPath, deepDiveBasePath, DELIVERY_TABS, ESTIMATION_TABS, FLOW_TABS, personTrendPath, taskAccuracyPath, wipPath } from "./reportLinks";
import { publicHolidaysPath } from "./publicHolidayLinks";
import { teamsPath } from "./teamLinks";
import { flowUsersPath } from "./flowUserLinks";
import { serviceTokensPath } from "./serviceTokenLinks";

export type NavLeaf = {
  to: string;
  /** An i18n key, resolved with t() at render time. */
  label: ParseKeys;
  icon: Icon;
  /** When set, the leaf renders only for ADMIN sessions. */
  adminOnly?: boolean;
  /**
   * Further routes this leaf stays highlighted on (a report group's other tabs, each of which
   * is its own route). Prefix-matched like `to`; the leaf itself always links to `to`.
   */
  activeFor?: ReadonlyArray<string>;
  /** Extra palette search terms (raw, language-neutral) — a page renamed since people learned its old name. */
  keywords?: ReadonlyArray<string>;
};

// Every sidebar entry has a guide with the same key suffix. Account and palette-only
// entries can still use any translated label.
type SidebarLeaf = NavLeaf & { label: `appShell.nav.${keyof typeof en.tutorials.features}` };

/** A labelled, always-open block of leaves — a section, never a collapsible group. */
export type NavSection = {
  label: ParseKeys;
  items: ReadonlyArray<SidebarLeaf>;
};

/** The Home route — everyone lands here after sign-in. */
export const homePath = "/";

/**
 * The navigation model, shared by the sidebar and the command palette. Sections are labelled,
 * always-open blocks (never collapsible groups): every leaf is always in the DOM, so tests and
 * deep links address the links directly, and a static label costs less vertical space than a
 * toggle. Home and Reports are visible to everyone (every signed-in user sees every report, D12); the Administration section holds Teams (everyone reads
 * the flat teams list; only its create/edit/delete are ADMIN), Capacity (everyone reads it; the page
 * enables editing only for the team's manager or an ADMIN, and the server is the rule) and Public holidays (everyone reads; add/delete are ADMIN) alongside the
 * ADMIN-only Flow users, Feature flags, Data sources and Metrics settings leaves — a non-admin session sees
 * just Teams, Capacity and Public holidays there.
 */
const NAV_SECTIONS: ReadonlyArray<NavSection> = [
  {
    label: "appShell.section.overview",
    items: [{ to: homePath, label: "appShell.nav.home", icon: IconHome2 }],
  },
  {
    label: "appShell.section.reports",
    items: [
      {
        to: commitmentsPath,
        label: "appShell.nav.reportsDelivery",
        icon: IconChartBar,
        activeFor: DELIVERY_TABS.map((tab) => tab.to),
      },
      {
        to: taskAccuracyPath,
        label: "appShell.nav.reportsEstimation",
        icon: IconTarget,
        activeFor: ESTIMATION_TABS.map((tab) => tab.to),
      },
      // A group of one report, between Estimation and Flow metrics; renamed from "Cost matrix", whose name the palette still finds.
      { to: costsPath, label: "appShell.nav.reportsCost", icon: IconCoin, keywords: ["cost matrix", "macierz kosztów"] },
      {
        to: wipPath,
        label: "appShell.nav.reportsFlow",
        icon: IconChartAreaLine,
        activeFor: FLOW_TABS.map((tab) => tab.to),
      },
      // A group of one report: the leaf is the page, so it needs no tabs and no palette-only twin.
      { to: dataQualityPath, label: "appShell.nav.reportsDataQuality", icon: IconChecklist },
      // Compare people: two people head to head across every team (a table, not a series), so a group of one as well.
      { to: comparePeoplePath, label: "appShell.nav.reportsCompare", icon: IconScale },
      // Person trend: ONE person's figures over rolling windows, "is this person getting better" (a series, where Compare people is a table), a group of one too.
      { to: personTrendPath, label: "appShell.nav.reportsPersonTrend", icon: IconTimeline },
      // Code: Code activity (a team's merge-request flow over the GitLab code layer, A50) and Tasks and code (the done tasks against the merge requests that name them, A51) share a tab group.
      {
        to: codeActivityPath,
        label: "appShell.nav.reportsCode",
        icon: IconGitMerge,
        activeFor: CODE_TABS.map((tab) => tab.to),
        keywords: ["gitlab", "merge requests", "commits"],
      },
      // And the Deep dive: one matrix over a selection the page's own panel makes, so it has no tabs either.
      { to: deepDiveBasePath, label: "appShell.nav.reportsDeepDive", icon: IconZoomScan },
    ],
  },
  {
    label: "appShell.section.administration",
    items: [
      { to: teamsPath, label: "appShell.nav.teams", icon: IconUsersGroup },
      { to: capacityPath, label: "appShell.nav.capacity", icon: IconCalendarStats },
      { to: publicHolidaysPath, label: "appShell.nav.publicHolidays", icon: IconCalendarOff },
      { to: flowUsersPath, label: "appShell.nav.flowUsers", icon: IconUsers, adminOnly: true, keywords: ["users"] },
      { to: "/feature-flags", label: "appShell.nav.featureFlags", icon: IconToggleLeft, adminOnly: true },
      { to: dataSourcesPath, label: "appShell.nav.dataSources", icon: IconPlugConnected, adminOnly: true },
      { to: "/metrics-settings", label: "appShell.nav.metricsSettings", icon: IconAdjustments, adminOnly: true },
      // Read-only credentials for other applications (Astrolabe): an ADMIN registry like Data sources.
      { to: serviceTokensPath, label: "appShell.nav.serviceTokens", icon: IconKey, adminOnly: true, keywords: ["api key", "token", "astrolabe"] },
    ],
  },
];

/** Account-scoped leaves: the header user menu and the palette render them, the sidebar never. */
export const ACCOUNT_NAV: ReadonlyArray<NavLeaf> = [
  { to: "/change-password", label: "appShell.nav.changePassword", icon: IconKey },
  { to: "/changelog", label: "appShell.nav.changelog", icon: IconHistory },
];

/**
 * Palette-only leaves: every report of a nav group is its own route and must be findable by name,
 * but the sidebar carries ONE leaf per group (Delivery, Estimation, Flow, Code). Tabs never appear in a section.
 */
export const REPORT_PALETTE_LEAVES: ReadonlyArray<NavLeaf> = [...DELIVERY_TABS, ...ESTIMATION_TABS, ...FLOW_TABS, ...CODE_TABS].map((tab) => ({
  to: tab.to,
  label: tab.label,
  icon: IconChartBar,
}));

/** The sections a session may see: admin-only leaves filtered, empty sections dropped. */
export function visibleSections(admin: boolean): NavSection[] {
  return NAV_SECTIONS.flatMap((section) => {
    const items = section.items.filter((leaf) => !leaf.adminOnly || admin);
    return items.length > 0 ? [{ ...section, items }] : [];
  });
}

/**
 * Longest-matching-prefix active-link resolution — "/" only matches exactly. A leaf matches on its
 * own `to` and on every `activeFor` route; the answer is always the leaf's `to`.
 */
export function activeNavPath(pathname: string, leaves: ReadonlyArray<NavLeaf>): string | null {
  const matches = (path: string) =>
    path === "/" ? pathname === "/" : pathname === path || pathname.startsWith(`${path}/`);
  return (
    leaves
      .flatMap((leaf) => [leaf.to, ...(leaf.activeFor ?? [])].filter(matches).map((path) => ({ to: leaf.to, length: path.length })))
      .sort((a, b) => b.length - a.length)[0]?.to ?? null
  );
}
