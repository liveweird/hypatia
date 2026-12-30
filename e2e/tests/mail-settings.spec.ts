import type { APIRequestContext, Page } from "@playwright/test";
import { apiLogin, bearer, createRegularUser, deleteUser } from "./catalog";
import { ADMIN, expect, login, MAILPIT, readyDialog, readyFormDialog, signOut, test, uniqueText, waitForApi } from "./helpers";
import { MAILPIT_HOST, mailpitAnswers, putBackMail, settingsOf } from "./mailSetup";

// Outgoing mail on the Settings page. The settings are one row for the whole stack, and the journeys beside this one read mail from
// it, so the only thing ever saved here is another from address, which is put back; a mail server that does not work is never saved.

const SETTINGS_PATH = "/api/v1/mail/settings";

/** The messages Mailpit holds that came from [from], each with whom it went to and its subject. */
async function mailFrom(request: APIRequestContext, from: string): Promise<{ to: string[]; subject: string }[]> {
  const response = await request.get(`${MAILPIT}/api/v1/search?query=${encodeURIComponent(`from:"${from}"`)}`);
  expect(response.status(), "search Mailpit").toBe(200);
  const { messages } = (await response.json()) as { messages: { Subject: string; To: { Address: string }[] }[] };
  return messages.map((message) => ({ to: message.To.map((to) => to.Address), subject: message.Subject }));
}

/** From the menu to the Settings page, and there the dialog of the mail settings. */
async function openMailSettings(page: Page) {
  await page.getByRole("link", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Settings", exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { level: 3, name: "Outgoing mail", exact: true })).toBeVisible();
  await page.getByRole("button", { name: /^(Set up mail|Edit mail settings)$/ }).click();
  return readyFormDialog(page, "Mail settings");
}

test("an administrator tests the typed mail settings, saves them, and the next mail leaves with the new from address", async ({
  page,
  request,
}) => {
  const mailpitUp = await mailpitAnswers(request);
  if (process.env.CI) expect(mailpitUp, "CI must exercise the mail settings against Mailpit").toBeTruthy();
  test.skip(!mailpitUp, "Mailpit (compose stack) is not reachable — no mail to observe");
  const token = await apiLogin(request);
  const before = await settingsOf(request, token);
  const sendsToMailpit = before.transport === "SMTP" && before.host === MAILPIT_HOST;
  if (process.env.CI) expect(sendsToMailpit, "CI's stack sends its mail to Mailpit").toBe(true);
  test.skip(!sendsToMailpit, "this stack's mail settings do not send to Mailpit, and the journey leaves them alone");

  const from = `${uniqueText("e2e-mail-settings")}@localhost`;
  const person = await createRegularUser(request, token, uniqueText("E2E Mail"));
  try {
    await login(page);
    const dialog = await openMailSettings(page);
    await expect(dialog.getByRole("radiogroup", { name: "How mail leaves" }).getByRole("radio", { name: "Mail server" })).toBeChecked();
    await dialog.getByRole("textbox", { name: "From address" }).fill(from);

    // The test goes with what is typed, to the person who asks, and saves nothing.
    await dialog.getByRole("button", { name: "Send a test mail" }).click();
    await expect(dialog.getByText("The mail server took the test mail")).toBeVisible({ timeout: 30_000 });
    await expect.poll(() => mailFrom(request, from), { timeout: 15_000 }).toEqual([{ to: [ADMIN], subject: "Hypatia: test mail" }]);
    expect((await settingsOf(request, token)).from).toBe(before.from);

    // Tested as it is now, so no question stands between Save and the server.
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: SETTINGS_PATH }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(200);
    await expect(page.getByText("Mail settings saved")).toBeVisible();
    await expect(dialog).toBeHidden();
    await expect(page.getByRole("main").getByText(`from ${from}.`)).toBeVisible();

    // The very next mail of the running app leaves with it.
    await signOut(page);
    await page.goto("/reset-password");
    await page.getByRole("textbox", { name: "Email" }).fill(person.email);
    await page.getByRole("button", { name: "Send reset link" }).click();
    await expect(page.getByText(/if an account with this address exists/i)).toBeVisible();
    await expect
      .poll(() => mailFrom(request, from), { timeout: 15_000 })
      .toContainEqual({ to: [person.email], subject: "Reset your Hypatia password" });
  } finally {
    // Reserve cleanup time even when a browser assertion has exhausted the journey budget.
    test.setTimeout(test.info().timeout + 15_000);
    await putBackMail(before);
    await deleteUser(person.id);
  }
});

test("a mail server that cannot be reached is said in words, and saving it is asked about first", async ({ page, request }) => {
  const token = await apiLogin(request);
  const before = await settingsOf(request, token);
  // The other journeys need their mail: whatever the page does here, no save leaves the browser.
  let saves = 0;
  await page.route(`**${SETTINGS_PATH}`, (route) => {
    if (route.request().method() !== "PUT") return route.continue();
    saves += 1;
    return route.abort();
  });
  await login(page);
  const dialog = await openMailSettings(page);
  await dialog.getByRole("radiogroup", { name: "How mail leaves" }).getByRole("radio", { name: "Mail server" }).check();
  await dialog.getByRole("textbox", { name: "Host" }).fill(MAILPIT_HOST);
  await dialog.getByRole("radiogroup", { name: "Encryption" }).getByRole("radio", { name: "None" }).check();
  // Nothing listens on this port.
  await dialog.getByRole("textbox", { name: "Port" }).fill("2");
  await dialog.getByRole("textbox", { name: "Username" }).fill("");
  await dialog.getByRole("textbox", { name: "From address" }).fill("e2e-unreachable@localhost");

  await dialog.getByRole("button", { name: "Send a test mail" }).click();
  await expect(dialog.getByText("The test mail did not go")).toBeVisible({ timeout: 30_000 });
  await expect(dialog.getByText(/^The mail server could not be reached/)).toBeVisible();

  const save = dialog.getByRole("button", { name: "Save", exact: true });
  await save.click();
  const question = dialog.getByRole("alertdialog", { name: "Save without a successful test?" });
  await expect(question).toBeVisible();
  await expect(question.getByRole("button", { name: "Save anyway" })).toBeVisible();
  await question.getByRole("button", { name: "Go back" }).click();
  await expect(question).toHaveCount(0);
  await expect(save).toBeFocused();
  await expect(dialog.getByRole("textbox", { name: "Port" })).toHaveValue("2");

  await dialog.getByRole("button", { name: "Cancel", exact: true }).click();
  await expect(dialog).toBeHidden();
  expect(saves, "no save was sent").toBe(0);
  // By the revision, which every save raises: the counts beside the settings move with other journeys' accounts.
  expect((await settingsOf(request, token)).revision).toBe(before.revision);
});

test("a person who is no administrator gets neither the Settings entry nor the page", async ({ page, request }) => {
  const token = await apiLogin(request);
  const person = await createRegularUser(request, token, uniqueText("E2E Mail Regular"));
  try {
    let asked = 0;
    page.on("request", (sent) => {
      if (new URL(sent.url()).pathname === SETTINGS_PATH) asked += 1;
    });
    await login(page, person.email, person.password);
    await expect(page.getByRole("link", { name: "Overview", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: "Settings", exact: true })).toHaveCount(0);

    await page.goto("/settings");
    await expect(page).toHaveURL((url) => url.pathname === "/");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Outgoing mail" })).toHaveCount(0);
    expect(asked, "the page asked for no settings").toBe(0);
  } finally {
    await deleteUser(person.id);
  }
});

test("the Settings page and the dialog of the mail settings speak Polish", async ({ page, request }) => {
  const token = await apiLogin(request);
  // An administrator of its own: the seeded accounts stay English.
  const name = uniqueText("E2E Mail Polish");
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  const password = "e2e-Polish-Passw0rd";
  const created = await request.post("/api/v1/users", { headers: bearer(token), data: { name, email, password, roles: ["ADMIN"], language: "pl" } });
  expect(created.status(), "create the user").toBe(201);
  const { id } = (await created.json()) as { id: number };
  try {
    // The sign-in form is in the language of the browser, which is English; what comes after it in the person's own.
    await page.goto("/login");
    await page.getByRole("textbox", { name: "Email" }).fill(email);
    await page.getByRole("textbox", { name: "Password" }).fill(password);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();

    await page.getByRole("link", { name: "Ustawienia", exact: true }).click();
    await expect(page.getByRole("heading", { level: 2, name: "Ustawienia", exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { level: 3, name: "Poczta wychodząca", exact: true })).toBeVisible();
    await page.getByRole("button", { name: /^(Skonfiguruj pocztę|Edytuj ustawienia poczty)$/ }).click();
    const dialog = await readyDialog(page, "Ustawienia poczty");
    const transport = dialog.getByRole("radiogroup", { name: "Sposób wysyłania e-maili" });
    await expect(transport.getByRole("radio", { name: "Wyłączone" })).toBeVisible();
    await transport.getByRole("radio", { name: "Serwer pocztowy" }).check();
    await expect(dialog.getByRole("radiogroup", { name: "Szyfrowanie" }).getByRole("radio", { name: "Brak" })).toBeVisible();
    for (const label of ["Host", "Port", "Nazwa użytkownika", "Adres nadawcy", "Adres publiczny"]) {
      await expect(dialog.getByRole("textbox", { name: label })).toBeVisible();
    }
    await expect(dialog.getByRole("button", { name: "Wyślij testowy e-mail" })).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Zapisz", exact: true })).toBeVisible();
    await dialog.getByRole("button", { name: "Anuluj", exact: true }).click();
    await expect(dialog).toBeHidden();
  } finally {
    await deleteUser(id);
  }
});
