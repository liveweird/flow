import { accountMenu, axeViolations, expect, expectScheme, login, test } from "./helpers";
import { sharedFixtureFromEnv } from "../shared-fixture";

const REFRESH_PATH = "/api/v1/refresh";

function tutorialStep(page: Parameters<typeof accountMenu>[0]) {
  return page.getByRole("dialog").filter({ has: page.getByText(/^(Step|Krok) \d+ (of|z) \d+$/) });
}

async function expectStep(page: Parameters<typeof accountMenu>[0], progress: string) {
  const step = tutorialStep(page);
  await expect(step).toBeVisible();
  await expect(step).toHaveAccessibleName(/\S/);
  await expect(step.getByText(progress, { exact: true })).toBeVisible();
  return step;
}

async function openLibraryFromGuide(page: Parameters<typeof accountMenu>[0]) {
  await tutorialStep(page).getByRole("button", { name: "All tutorials", exact: true }).click();
  const library = page.getByRole("dialog", { name: "Tutorials", exact: true });
  await expect(library).toBeVisible();
  return library;
}

async function finishQuickTour(page: Parameters<typeof accountMenu>[0]) {
  for (let current = 1; current <= 4; current += 1) {
    const step = await expectStep(page, `Step ${current} of 4`);
    await step.getByRole("button", { name: current === 4 ? "Done" : "Next", exact: true }).click();
  }
  await expect(page.getByRole("dialog")).toHaveCount(0);
}

// Tutorials are an on-demand explanation layer. This journey records every API mutation after
// sign-in so its read-only product promise and its parallel-suite ownership remain black-boxed.
test("tutorials explain every sidebar section from the header without changing application data", async ({ page }) => {
  await login(page);
  const writes: string[] = [];
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith("/api/v1/") && request.method() !== "GET" && url.pathname !== REFRESH_PATH) {
      writes.push(`${request.method()} ${url.pathname}`);
    }
  });

  // The new launcher fits before search at phone width, and opens the guide for the current page.
  await page.setViewportSize({ width: 320, height: 844 });
  const header = page.getByRole("banner");
  const help = header.getByRole("button", { name: "How this page works", exact: true });
  const search = header.getByRole("button", { name: "Search and jump to…", exact: true });
  await expect.poll(async () => {
    const [helpBox, searchBox, accountBox] = await Promise.all([
      help.boundingBox(), search.boundingBox(), accountMenu(page).boundingBox(),
    ]);
    return Boolean(helpBox && searchBox && accountBox &&
      helpBox.x + helpBox.width <= searchBox.x && searchBox.x + searchBox.width <= accountBox.x &&
      accountBox.x + accountBox.width <= 320);
  }).toBe(true);

  await help.click();
  let step = await expectStep(page, "Step 1 of 2");
  await expect(step.getByRole("button", { name: "Exit tutorial", exact: true })).toBeVisible();
  await expect(step.getByRole("button", { name: "All tutorials", exact: true })).toBeVisible();
  await expect(step.getByRole("button", { name: "Next", exact: true })).toBeFocused();
  await step.getByRole("button", { name: "Next", exact: true }).click();
  step = await expectStep(page, "Step 2 of 2");
  await expect(step.getByRole("figure")).toBeVisible();
  await expect(step.getByRole("button", { name: "Back", exact: true })).toBeVisible();
  await expect(step.getByRole("button", { name: "Done", exact: true })).toBeVisible();

  // The library is generated from the same three-section navigation model as the sidebar. The
  // seed admin sees every leaf, so this one ordered assertion catches missing or misplaced guides.
  let library = await openLibraryFromGuide(page);
  const expectedGroups = [
    { heading: "Overview", buttons: ["Home"] },
    {
      heading: "Reports",
      buttons: ["Delivery", "Estimation", "Costs", "Flow metrics", "Data quality", "Compare people", "Person trend", "Code", "Deep dive"],
    },
    {
      heading: "Administration",
      buttons: ["Teams", "Capacity", "Public holidays", "Flow users", "Feature flags", "Data sources", "Metrics settings", "Service tokens"],
    },
  ];
  for (const group of expectedGroups) {
    const section = library.getByRole("heading", { name: group.heading, exact: true }).locator("..");
    await expect(section.getByRole("button")).toHaveText(group.buttons);
  }
  await expect(library.getByRole("button", { name: "Quick app tour", exact: true })).toBeVisible();

  // The shell overview is replayable. Escape and completion both close it and return focus to
  // the stable header launcher that opened the guide/library sequence.
  await library.getByRole("button", { name: "Quick app tour", exact: true }).click();
  await expectStep(page, "Step 1 of 4");
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(help).toBeFocused();

  await help.click();
  library = await openLibraryFromGuide(page);
  await library.getByRole("button", { name: "Quick app tour", exact: true }).click();
  await finishQuickTour(page);
  await expect(help).toBeFocused();

  // A library choice crosses to an unvisited lazy route before presenting its page guide. The
  // Data sources guide contains a visual explanation in one of its two compact steps.
  await help.click();
  library = await openLibraryFromGuide(page);
  await library.getByRole("button", { name: "Data sources", exact: true }).click();
  await expect(page).toHaveURL(/\/data-sources$/);
  await expect(page.getByRole("heading", { name: "Data sources", exact: true })).toBeVisible();
  step = await expectStep(page, "Step 1 of 2");
  const firstStepHasFigure = await step.getByRole("figure").count() > 0;
  await step.getByRole("button", { name: "Next", exact: true }).click();
  step = await expectStep(page, "Step 2 of 2");
  if (!firstStepHasFigure) await expect(step.getByRole("figure")).toBeVisible();
  await step.getByRole("button", { name: "Done", exact: true }).click();
  await expect(help).toBeFocused();

  // A child route of a grouped sidebar leaf uses that group's tutorial in place. Starting it
  // must preserve the report route and its shareable filter query.
  const backlog = `/reports/backlog?teamId=${sharedFixtureFromEnv().teamId}&touchedWithinDays=7`;
  await page.goto(backlog);
  await expect(page.getByRole("heading", { name: "Estimated backlog", exact: true })).toBeVisible();
  const reportUrl = page.url();
  await help.click();
  await expectStep(page, "Step 1 of 2");
  expect(page.url()).toBe(reportUrl);
  await tutorialStep(page).getByRole("button", { name: "Next", exact: true }).click();
  step = await expectStep(page, "Step 2 of 2");
  await expect(step.getByRole("figure")).toBeVisible();
  await step.getByRole("button", { name: "Done", exact: true }).click();
  expect(page.url()).toBe(reportUrl);

  // Pages outside the sidebar have no current-page guide, so the same icon names and opens the
  // complete library directly. Its modal Escape path also restores the trigger.
  await page.goto("/changelog");
  await expect(page.getByRole("heading", { name: "Changelog", exact: true })).toBeVisible();
  const libraryLauncher = header.getByRole("button", { name: "Tutorials", exact: true });
  await libraryLauncher.click();
  await expect(page.getByRole("dialog", { name: "Tutorials", exact: true })).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(libraryLauncher).toBeFocused();

  // Read the Polish bundle through device-local storage. The account menu is deliberately not
  // used: it would sync the seed admin's language to the server and disturb parallel specs.
  await page.evaluate(() => localStorage.setItem("flow.lang", "pl"));
  await page.goto(backlog);
  const polishHelp = header.getByRole("button", { name: "Jak działa ta strona", exact: true });
  await polishHelp.click();
  await expectStep(page, "Krok 1 z 2");
  await page.keyboard.press("Escape");
  await expect(polishHelp).toBeFocused();

  expect(writes).toEqual([]);
});

test("the illustrated guide and library are accessible on a short dark viewport", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 256 });
  await page.emulateMedia({ colorScheme: "dark" });
  await login(page);
  await expectScheme(page, "dark");
  await page.goto("/reports/wip");
  const help = page.getByRole("button", { name: "How this page works", exact: true });
  await help.click();
  let step = await expectStep(page, "Step 1 of 2");
  const next = step.getByRole("button", { name: "Next", exact: true });
  await expect(next).toBeFocused();
  await expect(next).toBeInViewport({ ratio: 1 });
  await page.keyboard.press("Control+k");
  await expect(page.getByRole("dialog")).toHaveCount(1);
  await next.click();
  step = await expectStep(page, "Step 2 of 2");
  const done = step.getByRole("button", { name: "Done", exact: true });
  await expect(done).toBeFocused();
  await expect(done).toBeInViewport({ ratio: 1 });
  await expect(step.getByRole("figure")).toBeAttached();
  expect(await axeViolations(page, 'div[role="dialog"]')).toEqual([]);
  await openLibraryFromGuide(page);
  expect(await axeViolations(page, "dialog[open]")).toEqual([]);
  await page.keyboard.press("Escape");
  await expect(help).toBeFocused();
});
