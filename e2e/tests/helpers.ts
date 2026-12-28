import AxeBuilder from "@axe-core/playwright";
import { expect, test, type APIRequestContext, type Locator, type Page, type Response } from "@playwright/test";

export { expect, test };

/**
 * Wait for one API response by exact path and method. Deliberately does NOT bake a status
 * check into the predicate (`.claude/docs/testing.md`: "assert status OUTSIDE the predicate so
 * a failed response fails directly instead of timing out") — a `waitForResponse` predicate that
 * requires `r.ok()` keeps waiting past an error response with the same path/method, so a real
 * failure surfaces only as a confusing timeout instead of a clear status mismatch. Matches the
 * response's URL by exact `pathname` (never a substring/suffix check, which can also match an
 * unrelated longer path) and returns the raw `Response`; callers assert
 * `expect(response.status()).toBe(...)` (or `.ok()`) immediately after resolving.
 */
export function waitForApi(page: Page, { method, path }: { method: string; path: string }): Promise<Response> {
  return page.waitForResponse((r) => new URL(r.url()).pathname === path && r.request().method() === method);
}

/**
 * Replaces the text of a catalog query editor the way a person does. `fill` selects the old text in the page behind the back of
 * CodeMirror, and whatever redraws the editor just then (the answer of the live check marks it) puts CodeMirror's own cursor back:
 * the new text then lands beside the old one. The select-all key is CodeMirror's own command, so its selection holds.
 */
export async function writeQuery(page: Page, editor: Locator, text: string) {
  await editor.focus();
  await page.keyboard.press("ControlOrMeta+a");
  await page.keyboard.insertText(text);
}

/**
 * Visibility alone does not mean a Mantine dialog finished entering: opacity zero still
 * counts as visible to Playwright, and a deferred slide can start AFTER its stability check.
 * Wait for the computed endpoint before interacting; never sleep or retry a destructive click.
 */
export async function readyDialog(page: Page, title: string) {
  const dialog = page.getByRole("dialog", { name: title, exact: true });
  await expect(dialog).toHaveCSS("opacity", "1");
  return dialog;
}

/**
 * [readyDialog] plus the focus trap's own move. A Mantine modal does two things after it
 * mounts: it fades in, and its focus trap moves focus from the opener to the `data-autofocus`
 * field (or the first tabbable one) a tick later. Typing or clicking a field BEFORE that move
 * is undone by it: a combobox dropdown opened by the click closes on the blur, and text typed
 * into a tags input is lost together with the following Enter. Traces of the 2026-10-25
 * failures (annotations "Applies to kinds" option never appearing; tags/types edit steps whose
 * PUT never left): the last snapshot had focus on the modal's FIRST field, the dropdown closed
 * and the typed value missing. Use this, not bare `readyDialog`, before the first interaction
 * with a form modal's fields; the title is the modal's heading.
 */
export async function readyFormDialog(page: Page, title: string) {
  const dialog = await readyDialog(page, title);
  await expect(dialog.locator(":focus")).toHaveCount(1);
  return dialog;
}

/**
 * A panel of a Mantine `Collapse` that is opening already shows its content to Playwright, but keeps it in a box that is still
 * growing and clips it: a click there can land where the content no longer is, so that it is done and nothing happens
 * (`owners.spec.ts` on GitHub, 2026-12-28). The panel is at rest once it clips no more; wait for that before the first click
 * inside it, never sleep or repeat the click.
 */
export async function readyCollapse(page: Page, id: string) {
  const panel = page.locator(`#${id}`);
  await expect(panel).toHaveCSS("overflow", "visible");
  return panel;
}

/** The seeded bootstrap admin (V3) — the compose demo leaves its password unrotated. */
export const ADMIN = "admin@hypatia.local";
const PASSWORD = "changeme";
export const MAILPIT = process.env.E2E_MAILPIT_URL ?? "http://localhost:8032";

/**
 * Navigate to a usable sign-in form. Any leftover session has to go first: while one exists
 * the app's RedirectIfAuthed bounces /login to the home page, so the form never renders and
 * a fill() waits out the whole test timeout.
 */
async function gotoSignInForm(page: Page): Promise<void> {
  if (!page.url().startsWith("http")) await page.goto("/login");
  await page.evaluate(() => localStorage.clear());
  await page.goto("/login");
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
}

/** Sign in through the real login form. */
export async function login(page: Page, email = ADMIN, password = PASSWORD): Promise<void> {
  await gotoSignInForm(page);
  // Target by textbox role: getByLabel("Password") also matches the visibility-toggle button.
  await page.getByRole("textbox", { name: "Email" }).fill(email);
  await page.getByRole("textbox", { name: "Password" }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await expect(accountMenu(page)).toBeVisible({ timeout: 15_000 });
}

/** The header account-menu trigger — visible only inside the authenticated shell (v1.19.0). */
export function accountMenu(page: Page) {
  return page.getByRole("button", { name: /Account menu$/ });
}

/**
 * Sign out through the account menu (the former header Logout button) and wait for the sign-in
 * page. An SSO session leaves for the identity provider's end-session URL first and only then
 * returns to /login, so the URL is the readiness signal for both kinds of session.
 */
export async function signOut(page: Page): Promise<void> {
  await accountMenu(page).click();
  const logout = page.waitForResponse(
    (r) => r.request().method() === "POST" && new URL(r.url()).pathname === "/api/v1/logout",
  );
  // The SPA routes to /login on its own before it leaves for the provider, so for an SSO session
  // that URL is not the end of the round trip: wait for the document the provider redirects back
  // to (a `load` event — an in-app route change fires none), or a later step races the navigation.
  const reloaded = page.waitForEvent("load");
  // A password session never reloads; keep the unused waiter's rejection on page close handled.
  reloaded.catch(() => undefined);
  await page.getByRole("menuitem", { name: "Sign out" }).click();
  if ((await logout).status() === 200) await reloaded;
  await page.waitForURL(/\/login$/);
}

/**
 * Delete a user from the Users list through its row menu (v1.19.0: the row actions sit under
 * an "Operations for <name>" kebab) — the cleanup step every throwaway-user spec ends with.
 * Filters the list to the name first, then waits for the DELETE to land.
 */
export async function deleteUserRow(page: Page, name: string): Promise<void> {
  await page.goto("/users");
  await openFilters(page);
  await page.getByLabel("Name", { exact: true }).fill(name);
  await rowOperation(page, name, `Delete ${name}`);
  await Promise.all([
    page.waitForResponse((r) => r.request().method() === "DELETE" && r.ok()),
    page.getByRole("dialog").getByRole("button", { name: "Delete", exact: true }).click(),
  ]);
}

/**
 * Create a throwaway user through the real UI (an admin must be signed in) and capture the
 * generated password from the one-time reveal modal. Never mutate seeded accounts — use this.
 * The id comes from the POST response; the password from the dialog after "Show password".
 */
export async function createUserViaUi(
  page: Page,
  namePrefix = "E2E User",
): Promise<{ id: number; name: string; email: string; password: string }> {
  const name = uniqueText(namePrefix);
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  await page.goto("/users/new");
  await page.getByRole("textbox", { name: "Name" }).fill(name);
  await page.getByRole("textbox", { name: "Email" }).fill(email);
  const [created] = await Promise.all([
    page.waitForResponse(
      (r) => r.url().endsWith("/api/v1/users") && r.request().method() === "POST" && r.ok(),
    ),
    page.getByRole("button", { name: "Create" }).click(),
  ]);
  const id: number = (await created.json()).id;
  const password = await revealCreatedPassword(page);
  const dialog = page.getByRole("dialog", { name: "User created", exact: true });
  // Mantine renders both a header X and the footer button named Close.
  await dialog.getByRole("button", { name: "Close", exact: true }).last().click();
  await expect(page).toHaveURL(/\/users$/);
  return { id, name, email, password };
}

/** Wait for the one-time create modal, reveal its password, and reject masked/empty reads. */
export async function revealCreatedPassword(page: Page): Promise<string> {
  const dialog = await readyDialog(page, "User created");
  await dialog.getByRole("button", { name: "Show password" }).click();
  await expect(dialog.getByRole("button", { name: "Hide password" })).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  const password = (await dialog.locator("code").textContent()) ?? "";
  expect(password.length > 0, "the generated password must not be empty").toBe(true);
  expect(/^\*+$/.test(password), "the generated password must be revealed").toBe(false);
  return password;
}

/** Collision-free text so specs never depend on absolute counts or clean state. */
export function uniqueText(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
}

/**
 * Show the page of the Integration clients that holds the client [name], a new one, and answer its row. The list is oldest first
 * and paged, and parallel journeys keep adding clients. So the pager may still count the list of a moment ago ("0 total" while it
 * loads, with "Last page" disabled), and others may have begun another page after the client's: look until the row is there.
 */
export async function showIntegrationClient(page: Page, name: string): Promise<Locator> {
  const row = page.getByRole("row").filter({ hasText: name });
  const pager = (label: string) => page.getByRole("button", { name: label });
  await expect(async () => {
    if (await row.isVisible()) return;
    if (await pager("Last page").isEnabled()) await pager("Last page").click();
    else if (await pager("Previous page").isEnabled()) await pager("Previous page").click();
    await expect(row).toBeVisible({ timeout: 1_000 });
  }).toPass({ timeout: 15_000 });
  return row;
}

/**
 * Ensure a list view's filter panel is expanded. Idempotent on purpose: the open/collapsed
 * state persists per view in localStorage (hypatia.viewSettings.*), so within one test a
 * revisited page restores the panel open — a blind toggle click would close it again.
 */
export async function openFilters(page: Page): Promise<void> {
  // From the start of the name ("Filters 2"): an open panel with a filter set has a "Clear filters" button too.
  const toggle = page.getByRole("button", { name: /^Filters/ });
  await expect(toggle).toBeVisible();
  if ((await toggle.getAttribute("aria-expanded")) !== "true") {
    await toggle.click();
  }
  await expect(toggle).toHaveAttribute("aria-expanded", "true");
}

/**
 * Pick one option of a Mantine Select or MultiSelect by its visible label: open the combobox, optionally
 * type to narrow a long list, click the option. Does NOT close a MultiSelect (more picks may follow).
 */
export async function pickOption(page: Page, combobox: Locator, label: string, { type = false } = {}): Promise<void> {
  await combobox.click();
  if (type) await combobox.fill(label);
  await page.getByRole("option", { name: label, exact: true }).click();
}

/**
 * Drive a list row's action through its "Operations for <name>" kebab menu (Databases, Users and
 * the classification rows). The menu item names are the interpolated aria labels.
 */
export async function rowOperation(page: Page, name: string, operation: string): Promise<void> {
  const trigger = page.getByRole("button", { name: `Operations for ${name}`, exact: true });
  // Ensure THIS row's menu actually opened: a previous row's still-fading dropdown treats
  // the first click as its outside-click and swallows it, leaving the WRONG menu mounted —
  // an unscoped menuitem click would then drive the other row's operation.
  await expect(async () => {
    if ((await trigger.getAttribute("aria-expanded")) !== "true") await trigger.click();
    expect(await trigger.getAttribute("aria-expanded")).toBe("true");
  }).toPass();
  const dropdownId = await trigger.getAttribute("aria-controls");
  await page.locator(`[id="${dropdownId}"]`).getByRole("menuitem", { name: operation, exact: true }).click();
}

/**
 * The part of `color-contrast` that is not waived: the text of every badge and the title of every alert reads at 4.5:1 or better (the
 * theme sees to it, `web/src/utils/readableColor.ts`). One that axe cannot judge (something lies over it) fails too. Answers how many
 * were judged, for a journey that counts on them being there.
 */
export async function expectReadableBadges(page: Page, { include = ["body"] }: { include?: string[] } = {}): Promise<number> {
  const judged = include.flatMap((scope) => [`${scope} .mantine-Badge-root`, `${scope} .mantine-Alert-title`]);
  const present: string[] = [];
  for (const selector of judged) if ((await page.locator(selector).count()) > 0) present.push(selector); // axe refuses one that matches nothing
  if (present.length === 0) return 0;
  const builder = new AxeBuilder({ page }).withRules(["color-contrast"]);
  for (const selector of present) builder.include(selector);
  const { violations, incomplete, passes } = await builder.analyze();
  const pale = [...violations, ...incomplete].flatMap((v) => v.nodes.map((n) => `${n.target.join(" ")}: ${n.any.map((a) => a.message).join(" ")}`));
  expect(pale).toEqual([]);
  return passes.reduce((sum, rule) => sum + rule.nodes.length, 0);
}

/**
 * The accessibility spec's axe scan (WCAG 2.0/2.1 A+AA, its documented `color-contrast` waiver and what is left of that rule),
 * scoped to `<main>` by default and asserted in place — for journeys that REACH a state the
 * page-level scan cannot count on seeing.
 */
export async function expectNoAccessibilityViolations(
  page: Page,
  { include = ["main"] }: { include?: string[] } = {},
): Promise<void> {
  const builder = new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"])
    .disableRules(["color-contrast"]);
  for (const selector of include) builder.include(selector);
  const scan = await builder.analyze();
  expect(scan.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target.join(" ")).join(", ")}`)).toEqual([]);
  await expectReadableBadges(page, { include });
}

/** The bordered card of an asset page that carries the given heading (Metadata, Relationships, History, …). */
export function cardOf(page: Page, heading: string) {
  return page
    .getByRole("heading", { name: heading, exact: true })
    .locator("xpath=ancestor::*[contains(@class,'mantine-Paper-root')][1]");
}

/** A classification badge by its text inside a scope; the variant (`outline` = inherited) is on the badge root, not its label. */
export function badgeIn(scope: Locator, text: string) {
  return scope.locator(".mantine-Badge-root").filter({ hasText: new RegExp(`^${text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}$`) });
}

/** The Suggestions page narrowed to one database; resolves once the list of that database (not the one before it) is on screen. */
export async function openSuggestionsOf(page: Page, database: { databaseId: number; name: string }): Promise<Locator> {
  await page.goto("/suggestions");
  await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
  await openFilters(page);
  const narrowed = page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname === "/api/v1/suggestions" && url.searchParams.get("databaseId") === String(database.databaseId);
  });
  await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), database.name, { type: true });
  expect((await narrowed).status()).toBe(200);
  const table = page.getByRole("table", { name: "Suggestions", exact: true });
  // While the list of the other filter is kept on screen as a picture, the table says it is busy.
  await expect(table).toHaveAttribute("aria-busy", "false");
  return table;
}
