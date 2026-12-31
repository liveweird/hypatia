import type { APIRequestContext, Browser, Locator, Page } from "@playwright/test";
import { apiLogin, bearer, createRegularUser, deleteUser, withOwnApi } from "./catalog";
import {
  accountMenu,
  expect,
  expectNoAccessibilityViolations,
  login,
  readyDialog,
  readyFormDialog,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";
import { settingsOf as mailSettingsOf } from "./mailSetup";
import {
  continueAtStub,
  putBackSso,
  SSO_CLIENT_ID,
  SSO_CLIENT_SECRET,
  SSO_ISSUER,
  SSO_LABEL,
  SSO_NOT_ALLOWED_ALERT,
  SSO_SCOPES,
  SSO_STUB,
  ssoSettingsOf,
  stubRunsHere,
} from "./ssoSetup";
import { TOADIE_LEFT_ALONE } from "./toadieStub";

// Single sign-on as an administrator sets it on the Settings page, against the stub identity provider. It is one setting of the
// whole stack and other journeys sign in through it, so this file belongs to the Playwright project `switches`, which runs after
// `chromium`, one test at a time (README, "The switches"). Every journey starts with single sign-on as the global setup leaves it,
// and `afterEach` puts it back so (`putBackSso`, which never replaces another identity provider).

const SETTINGS_PATH = "/api/v1/sso/settings";
const CALLBACK_PATH = "/api/v1/login/sso/callback";
const SIGN_IN_WITH = `Sign in with ${SSO_LABEL}`;
const PHONE = { width: 390, height: 844 };
const DESKTOP = { width: 1280, height: 720 };

/** Whether the running journey is one that may have changed the settings. */
let mayChange = false;

test.beforeEach(() => {
  mayChange = false;
  // As in `switches.spec.ts`: the global setup sets nothing on a stack it was not told to use.
  const usable = process.env[TOADIE_LEFT_ALONE] === undefined && stubRunsHere();
  if (process.env.CI) expect(usable, "CI must name its stack and run it with the SSO overlay (e2e/compose.sso.yaml)").toBe(true);
  test.skip(!usable, "Single sign-on settings are changed only on a stack of the suite's own that runs the stub provider");
  mayChange = true;
});

// A hook and not a `finally`: it has time of its own where the journey used up all of its.
test.afterEach(async () => {
  if (mayChange) await putBackSso();
});

/** A card of the Settings page, by its heading. */
function cardOfSettings(page: Page, title: string) {
  return page
    .getByRole("main")
    .locator(".mantine-Paper-root")
    .filter({ has: page.getByRole("heading", { level: 3, name: title, exact: true }) });
}

/** From the menu to the Settings page, and there the card of single sign-on. */
async function openSettings(page: Page): Promise<Locator> {
  await page.getByRole("link", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Settings", exact: true })).toBeVisible();
  const card = cardOfSettings(page, "Single sign-on");
  await expect(card.getByRole("switch", { name: "Offer single sign-on" })).toBeVisible();
  return card;
}

async function openForm(page: Page, card: Locator): Promise<Locator> {
  await card.getByRole("button", { name: "Edit single sign-on" }).click();
  return readyFormDialog(page, "Single sign-on settings");
}

async function saveForm(page: Page, dialog: Locator): Promise<void> {
  const [saved] = await Promise.all([
    waitForApi(page, { method: "PUT", path: SETTINGS_PATH }),
    dialog.getByRole("button", { name: "Save", exact: true }).click(),
  ]);
  expect(saved.status()).toBe(200);
  await expect(dialog).toBeHidden();
}

/** The address of the next request to the stub's authorization endpoint, which says what the provider is asked with. */
function nextAuthorization(page: Page): Promise<URL> {
  return page.waitForRequest((sent) => sent.url().startsWith(`${SSO_STUB}/authorize?`)).then((sent) => new URL(sent.url()));
}

/** Presses "Test sign-in" on the card and answers what the stub was asked, on the stub's own page. */
async function startTest(page: Page, card: Locator): Promise<URL> {
  const [asked] = await Promise.all([nextAuthorization(page), card.getByRole("button", { name: "Test sign-in" }).click()]);
  await expect(page.getByRole("heading", { name: "Stub identity provider" })).toBeVisible();
  return asked;
}

/** Runs [leave] on the stub's page and answers where the app's callback sent the browser. */
async function backFromStub(page: Page, leave: () => Promise<void>): Promise<string> {
  const [callback] = await Promise.all([waitForApi(page, { method: "GET", path: CALLBACK_PATH }), leave()]);
  expect(callback.status()).toBe(302);
  await expect(page.getByRole("heading", { level: 2, name: "Settings", exact: true })).toBeVisible();
  // The code of the return is read once and leaves the address.
  await expect(page).toHaveURL((url) => url.pathname === "/settings" && url.hash === "");
  return (await callback.allHeaders())["location"] ?? "";
}

/** The login family of the browser's session, which a renewed token keeps. */
function sessionOf(page: Page): Promise<string> {
  return page.evaluate(() => {
    const payload = (localStorage.getItem("hypatia.auth.token") ?? "").split(".")[1] ?? "";
    return (JSON.parse(atob(payload.replaceAll("-", "+").replaceAll("_", "/"))) as { sid: string }).sid;
  });
}

/** A browser of its own on the sign-in page, for a person beside the administrator. */
async function visitor(browser: Browser): Promise<Page> {
  const page = await (await browser.newContext()).newPage();
  await page.goto("/login");
  return page;
}

/** Presses the single sign-on button and signs in at the stub as [identity]; answers what the stub was asked. */
async function signInAtStub(page: Page, identity: { name: string; email: string }): Promise<URL> {
  const [asked] = await Promise.all([nextAuthorization(page), page.getByRole("button", { name: SIGN_IN_WITH }).click()]);
  await continueAtStub(page, identity);
  return asked;
}

function identity(prefix: string): { name: string; email: string } {
  const name = uniqueText(prefix);
  return { name, email: `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local` };
}

async function accountsOf(api: APIRequestContext, token: string, email: string): Promise<number[]> {
  const response = await api.get(`/api/v1/users?email=${encodeURIComponent(email)}`, { headers: bearer(token) });
  expect(response.status(), "the accounts of an address").toBe(200);
  return ((await response.json()) as { items: { id: number }[] }).items.map((user) => user.id);
}

/** Removes the account a failed journey may have made for an address that should have got none. */
async function removeAccountsOf(email: string): Promise<void> {
  await withOwnApi(async (api, token) => {
    for (const id of await accountsOf(api, token, email)) await api.delete(`/api/v1/users/${id}`, { headers: bearer(token) });
  });
}

/** The page is no wider than the screen. */
async function expectNoSidewaysScrolling(page: Page) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
}

test("the card says what single sign-on is on with, and a change of the scopes waits for a test sign-in that passes", async ({
  page,
  request,
  browser,
}) => {
  const token = await apiLogin(request);
  const before = await ssoSettingsOf(request, token);
  const publicUrl = (await mailSettingsOf(request, token)).publicUrl;
  const changedScopes = `${SSO_SCOPES} offline_access`;
  const person = await createRegularUser(request, token, uniqueText("E2E Sso Settings"));
  const unknown = identity("E2E-SsoTester");
  try {
    let exchanges = 0;
    page.on("request", (sent) => {
      if (new URL(sent.url()).pathname === "/api/v1/login/sso/exchange") exchanges += 1;
    });
    await login(page);
    const card = await openSettings(page);
    await expect(card.getByText("On", { exact: true })).toBeVisible();
    await expect(
      card.getByText(`Single sign-on is on: the sign-in page offers “Sign in with ${SSO_LABEL}” beside the password.`),
    ).toBeVisible();
    await expect(card.getByText(`Name on the sign-in page: ${SSO_LABEL}`)).toBeVisible();
    await expect(card.getByText("Every e-mail domain is admitted.")).toBeVisible();
    await expect(card.getByText("An account is created at the first sign-in.")).toBeVisible();
    await expect(card).toContainText(`Provider ${new URL(SSO_ISSUER).host}, tested by ${before.inUse?.testedByName},`);
    await expect(card.getByText("Changes wait for a test sign-in")).toHaveCount(0);
    await expectNoAccessibilityViolations(page);

    // The form opens with what is stored, and never with the secret, which the server does not send.
    const [read] = await Promise.all([waitForApi(page, { method: "GET", path: SETTINGS_PATH }), page.reload()]);
    expect(await read.text()).not.toContain(SSO_CLIENT_SECRET);
    const dialog = await openForm(page, card);
    await expect(dialog.getByRole("textbox", { name: "Name on the sign-in page" })).toHaveValue(SSO_LABEL);
    await expect(dialog.getByRole("textbox", { name: "Issuer" })).toHaveValue(SSO_ISSUER);
    await expect(dialog.getByRole("textbox", { name: "Client ID" })).toHaveValue(SSO_CLIENT_ID);
    await expect(dialog.getByLabel("Client secret", { exact: true })).toHaveValue("");
    await expect(dialog.getByText("Leave empty to keep the stored one.")).toBeVisible();
    await expect(dialog.getByRole("textbox", { name: "Scopes" })).toHaveValue(SSO_SCOPES);
    await expect(dialog.getByRole("textbox", { name: "Admitted e-mail domains" })).toHaveValue("");
    await expect(dialog.getByRole("switch", { name: "Create an account at the first sign-in" })).toBeChecked();
    // The addresses to register are made from the public address of the mail settings.
    await expect(dialog.getByText(`${publicUrl}${CALLBACK_PATH}`, { exact: true })).toBeVisible();
    await expect(dialog.getByText(`${publicUrl}/login`, { exact: true })).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Copy the redirect address" })).toBeVisible();
    await page.setViewportSize(PHONE);
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await page.setViewportSize(DESKTOP);

    await dialog.getByRole("textbox", { name: "Scopes" }).fill(changedScopes);
    await saveForm(page, dialog);
    await expect(page.getByText("Single sign-on settings saved", { exact: true })).toBeVisible();
    await expect(card.getByText("Changes wait for a test sign-in")).toBeVisible();
    await expect(card.getByText(/^People go on signing in with the tested settings\./)).toBeVisible();
    await expect(card.getByRole("listitem")).toHaveText([`Scopes: ${changedScopes}`]);
    await expect(card.getByText("On", { exact: true })).toBeVisible();

    // People still sign in, and the provider is still asked with the tested scopes.
    const other = await visitor(browser);
    const asked = await signInAtStub(other, { name: "Name From The Provider", email: person.email });
    expect(asked.searchParams.get("scope")).toBe(SSO_SCOPES);
    await expect(accountMenu(other)).toBeVisible({ timeout: 15_000 });
    await other.context().close();

    // The test goes with the settings as saved, at the provider as somebody who has no account here.
    const session = await sessionOf(page);
    const tried = await startTest(page, card);
    expect(tried.searchParams.get("scope")).toBe(changedScopes);
    expect(tried.searchParams.get("redirect_uri")).toBe(`${publicUrl}${CALLBACK_PATH}`);
    expect(await backFromStub(page, () => continueAtStub(page, unknown))).toBe("/settings#sso_test=ok");

    const passed = card.getByRole("note").filter({ hasText: "The test sign-in passed" });
    await expect(passed).toContainText("The settings as saved are the tested ones.");
    await expect(card.getByText("Changes wait for a test sign-in")).toHaveCount(0);
    await expect(accountMenu(page)).toBeVisible();
    expect(await sessionOf(page), "the same sign-in as before the test").toBe(session);
    expect(exchanges, "a test signs nobody in").toBe(0);
    expect(await accountsOf(request, token, unknown.email), "a test creates no account").toEqual([]);
    const after = await ssoSettingsOf(request, token);
    expect(after.tested).toBe(true);
    expect(after.inUse?.scopes).toBe(changedScopes);
    await expectNoAccessibilityViolations(page);
  } finally {
    await removeAccountsOf(unknown.email);
    await deleteUser(person.id);
  }
});

test("a sign-in cancelled at the provider and a wrong client secret are said in words and change nothing of what is in use", async ({
  page,
  request,
  browser,
}) => {
  const token = await apiLogin(request);
  const before = await ssoSettingsOf(request, token);
  const person = await createRegularUser(request, token, uniqueText("E2E Sso Refused"));
  try {
    await login(page);
    const card = await openSettings(page);
    const dialog = await openForm(page, card);
    await dialog.getByLabel("Client secret", { exact: true }).fill("e2e-only-a-wrong-secret");
    await saveForm(page, dialog);
    await expect(card.getByText("Changes wait for a test sign-in")).toBeVisible();
    await expect(card.getByRole("listitem")).toHaveText(["The client secret."]);
    const failed = card.getByRole("note").filter({ hasText: "The test sign-in did not pass" });

    await startTest(page, card);
    const cancel = () => page.getByRole("button", { name: "Cancel" }).click();
    expect(await backFromStub(page, cancel)).toBe("/settings#sso_test=cancelled");
    await expect(failed).toContainText(
      "The sign-in at the provider was cancelled. What people sign in with did not change. Test again.",
    );
    expect((await ssoSettingsOf(request, token)).inUse).toEqual(before.inUse);

    await startTest(page, card);
    const tester = () => continueAtStub(page, identity("E2E-SsoWrongSecret"));
    expect(await backFromStub(page, tester)).toBe("/settings#sso_test=token_refused");
    await expect(failed).toContainText(
      "The provider refused to exchange the sign-in for a token. Check the client ID and the client secret. What people sign in " +
        "with did not change. Test again.",
    );
    await expect(card.getByText("Changes wait for a test sign-in")).toBeVisible();
    await expect(card.getByText("On", { exact: true })).toBeVisible();
    await expect(accountMenu(page)).toBeVisible();
    await expectNoAccessibilityViolations(page);
    const after = await ssoSettingsOf(request, token);
    expect(after.inUse).toEqual(before.inUse);
    expect(after.enabled && after.inEffect).toBe(true);

    // With the tested secret, not the wrong one that is saved.
    const other = await visitor(browser);
    await signInAtStub(other, { name: person.email, email: person.email });
    await expect(accountMenu(other)).toBeVisible({ timeout: 15_000 });
    await other.context().close();
  } finally {
    await deleteUser(person.id);
  }
});

test("with no accounts made at a first sign-in, somebody without one is refused and somebody who has one gets in", async ({
  page,
  request,
  browser,
}) => {
  const token = await apiLogin(request);
  const person = await createRegularUser(request, token, uniqueText("E2E Sso Known"));
  const stranger = identity("E2E-SsoStranger");
  try {
    await login(page);
    const card = await openSettings(page);
    const dialog = await openForm(page, card);
    await dialog.getByRole("switch", { name: "Create an account at the first sign-in" }).uncheck();
    await saveForm(page, dialog);
    await expect(
      card.getByText("No account is created at the first sign-in: only people who have an account can sign in."),
    ).toBeVisible();
    // It counts at the save: there is nothing to test.
    await expect(card.getByText("Changes wait for a test sign-in")).toHaveCount(0);

    const unknown = await visitor(browser);
    await signInAtStub(unknown, stranger);
    await expect(unknown.getByText(SSO_NOT_ALLOWED_ALERT)).toBeVisible();
    await expect(unknown).toHaveURL((url) => url.pathname === "/login");
    await expect(unknown.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await expect(accountMenu(unknown)).toHaveCount(0);
    expect(await accountsOf(request, token, stranger.email), "no account was made").toEqual([]);
    await unknown.context().close();

    // A browser of its own: the stub remembers whom the one before signed in as.
    const known = await visitor(browser);
    await signInAtStub(known, { name: "Name From The Provider", email: person.email });
    await expect(accountMenu(known)).toBeVisible({ timeout: 15_000 });
    await known.context().close();
  } finally {
    await removeAccountsOf(stranger.email);
    await deleteUser(person.id);
  }
});

test("switching single sign-on off and on asks first, and the button of the sign-in page follows", async ({
  page,
  browser,
}) => {
  await login(page);
  const card = await openSettings(page);
  const toggle = card.getByRole("switch", { name: "Offer single sign-on" });
  await expect(toggle).toBeChecked();
  const other = await visitor(browser);
  await expect(other.getByRole("button", { name: SIGN_IN_WITH })).toBeVisible();
  /** Loads the sign-in page anew and answers what the server says it offers. */
  const offered = async () => {
    const [options] = await Promise.all([
      waitForApi(other, { method: "GET", path: "/api/v1/login/options" }),
      other.reload(),
    ]);
    return ((await options.json()) as { sso: { label: string } | null }).sso;
  };
  let saves = 0;
  page.on("request", (sent) => {
    if (sent.method() === "PUT" && new URL(sent.url()).pathname === SETTINGS_PATH) saves += 1;
  });

  await toggle.click();
  const question = await readyDialog(page, "Switch single sign-on off?");
  await expect(question).toContainText("The sign-in page will offer the password only. Whoever is signed in now stays signed in.");
  // The number is of the whole stack, so only its sentence is read.
  await expect(question).toContainText(/ha(s|ve) no password and cannot sign in|Every account has a password/);
  await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
  await question.getByRole("button", { name: "Cancel", exact: true }).click();
  await expect(question).toBeHidden();
  await expect(toggle).toBeChecked();
  expect(saves, "cancelling sends nothing").toBe(0);

  await toggle.click();
  const off = await readyDialog(page, "Switch single sign-on off?");
  const [turnedOff] = await Promise.all([
    waitForApi(page, { method: "PUT", path: SETTINGS_PATH }),
    off.getByRole("button", { name: "Switch off", exact: true }).click(),
  ]);
  expect(turnedOff.status()).toBe(200);
  await expect(off).toBeHidden();
  await expect(page.getByText("Single sign-on switched off", { exact: true })).toBeVisible();
  await expect(toggle).not.toBeChecked();
  await expect(card.getByText("Off", { exact: true })).toBeVisible();
  await expect(card.getByText("Single sign-on is off: people sign in with their password.")).toBeVisible();
  expect(await offered()).toBeNull();
  await expect(other.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await expect(other.getByRole("button", { name: SIGN_IN_WITH })).toHaveCount(0);

  await toggle.click();
  const on = await readyDialog(page, "Switch single sign-on on?");
  await expect(on).toContainText(`The sign-in page will offer “Sign in with ${SSO_LABEL}” beside the password.`);
  await expect(on).toContainText(/\b[1-9]\d* administrators? ha(s|ve) a password and can sign in without single sign-on\./);
  await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
  const [turnedOn] = await Promise.all([
    waitForApi(page, { method: "PUT", path: SETTINGS_PATH }),
    on.getByRole("button", { name: "Switch on", exact: true }).click(),
  ]);
  expect(turnedOn.status()).toBe(200);
  await expect(page.getByText("Single sign-on switched on", { exact: true })).toBeVisible();
  await expect(toggle).toBeChecked();
  await expect(card.getByText("On", { exact: true })).toBeVisible();
  expect(await offered()).toEqual({ label: SSO_LABEL });
  await expect(other.getByRole("button", { name: SIGN_IN_WITH })).toBeVisible();
  await other.context().close();
});

test("the card and the form of single sign-on speak Polish and fit a narrow phone", async ({ page, request }) => {
  const token = await apiLogin(request);
  const publicUrl = (await mailSettingsOf(request, token)).publicUrl;
  // An administrator of its own: the seeded accounts stay English.
  const { name, email } = identity("E2E Sso Polish");
  const password = "e2e-Polish-Passw0rd";
  const created = await request.post("/api/v1/users", {
    headers: bearer(token),
    data: { name, email, password, roles: ["ADMIN"], language: "pl" },
  });
  expect(created.status(), "create the user").toBe(201);
  const { id } = (await created.json()) as { id: number };
  try {
    // The sign-in form is in the language of the browser, which is English; what comes after it in the person's own.
    await page.goto("/login");
    await page.getByRole("textbox", { name: "Email" }).fill(email);
    await page.getByRole("textbox", { name: "Password" }).fill(password);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
    await expect(page.getByRole("heading", { name: "Przegląd", exact: true })).toBeVisible();

    await page.setViewportSize({ width: 360, height: 780 });
    await page.goto("/settings");
    const card = cardOfSettings(page, "Logowanie jednokrotne");
    await expect(
      card.getByText(
        `Logowanie jednokrotne jest włączone: strona logowania oferuje obok hasła przycisk „Zaloguj przez ${SSO_LABEL}”.`,
      ),
    ).toBeVisible();
    await expect(card.getByText("Przy pierwszym logowaniu powstaje konto.")).toBeVisible();
    await expect(card.getByRole("button", { name: "Przetestuj logowanie" })).toBeVisible();
    await expect(card.getByRole("switch", { name: "Oferuj logowanie jednokrotne" })).toBeChecked();
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page);

    await card.getByRole("button", { name: "Edytuj logowanie jednokrotne" }).click();
    const dialog = await readyFormDialog(page, "Ustawienia logowania jednokrotnego");
    for (const label of ["Nazwa na stronie logowania", "Wydawca", "Identyfikator klienta", "Zakresy", "Dopuszczone domeny e-mail"]) {
      await expect(dialog.getByRole("textbox", { name: label })).toBeVisible();
    }
    await expect(dialog.getByLabel("Sekret klienta", { exact: true })).toHaveValue("");
    await expect(dialog.getByRole("switch", { name: "Twórz konto przy pierwszym logowaniu" })).toBeChecked();
    await expect(dialog.getByText(`${publicUrl}${CALLBACK_PATH}`, { exact: true })).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Kopiuj adres przekierowania" })).toBeVisible();
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    const cancel = dialog.getByRole("button", { name: "Anuluj", exact: true });
    await cancel.scrollIntoViewIfNeeded();
    await expect(cancel).toBeInViewport();
    await expect(dialog.getByRole("button", { name: "Zapisz", exact: true })).toBeInViewport();
    await cancel.click();
    await expect(dialog).toBeHidden();
  } finally {
    await deleteUser(id);
  }
});
