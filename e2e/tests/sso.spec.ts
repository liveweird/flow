import type { APIRequestContext, Page } from "@playwright/test";
import { accountMenu, apiAsAdmin, deleteViaApi, expect, test, uniqueText } from "./helpers";

const SIGN_IN_WITH_OKTA = "Sign in with Okta";
const NOT_APPROVED = "This Flow account is not approved for single sign-on. Contact your administrator.";
const PASSWORD = "e2e-password-123";
let ownedUserPaths: string[] = [];

test.beforeEach(async ({ request }) => {
  test.skip(process.env.E2E_SSO !== "1", "Run the disposable stack with `npm run test:sso`");
  ownedUserPaths = [];
  const response = await request.get("/api/v1/login/options");
  expect(response.ok(), await response.text()).toBe(true);
  expect(((await response.json()) as { sso: unknown }).sso, "the SSO overlay is active").not.toBeNull();
});

test.afterEach(async () => {
  await deleteViaApi(ownedUserPaths);
});

function identity(prefix: string): { name: string; email: string } {
  const name = uniqueText(prefix);
  return { name, email: `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@flow.local` };
}

async function createUser(api: APIRequestContext, person: { name: string; email: string }, allowed: boolean): Promise<void> {
  const created = await api.post("/api/v1/flow-users", {
    data: { name: person.name, email: person.email, password: PASSWORD, roles: [] },
  });
  expect(created.ok(), await created.text()).toBe(true);
  const body = (await created.json()) as { id: number };
  ownedUserPaths.push(`/api/v1/flow-users/${body.id}`);
  if (allowed) {
    const approved = await api.put(`/api/v1/flow-users/${body.id}`, {
      data: { name: person.name, email: person.email, roles: [], ssoAllowed: true },
    });
    expect(approved.ok(), await approved.text()).toBe(true);
  }
}

async function openProvider(page: Page): Promise<void> {
  await page.getByRole("button", { name: SIGN_IN_WITH_OKTA }).click();
  await expect(page.getByRole("heading", { name: "Stub identity provider" })).toBeVisible();
}

async function continueAs(page: Page, person: { name: string; email: string }): Promise<void> {
  await page.getByRole("textbox", { name: "Email" }).fill(person.email);
  await page.getByRole("textbox", { name: "Name" }).fill(person.name);
  await page.getByRole("button", { name: "Continue" }).click();
}

test("an approved Flow user signs in with Okta and returns to the guarded deep link", async ({ page }) => {
  const person = identity("E2E-Sso-Approved");
  const { api } = await apiAsAdmin();
  try {
    await createUser(api, person, true);
  } finally {
    await api.dispose();
  }

  await page.goto("/teams?name=e2e-sso#registry");
  await expect(page).toHaveURL(/\/login$/);
  await openProvider(page);
  await continueAs(page, person);

  await expect(accountMenu(page)).toBeVisible({ timeout: 15_000 });
  await expect(page).toHaveURL(/\/teams\?name=e2e-sso#registry$/);
});

test("unapproved and unknown identities are refused without receiving a Flow session", async ({ page }) => {
  const unapproved = identity("E2E-Sso-Unapproved");
  const unknown = identity("E2E-Sso-Unknown");
  const { api } = await apiAsAdmin();
  try {
    await createUser(api, unapproved, false);
  } finally {
    await api.dispose();
  }

  for (const person of [unapproved, unknown]) {
    await page.goto("/login");
    await openProvider(page);
    await continueAs(page, person);
    await expect(page.getByText(NOT_APPROVED)).toBeVisible();
    await expect(accountMenu(page)).toHaveCount(0);
  }
});
