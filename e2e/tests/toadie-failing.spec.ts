import type { APIRequestContext, Page } from "@playwright/test";
import { apiLogin, bearer, createRegularUser, deleteUser, seedShop, tableOf, toadieAddress, withOwnApi } from "./catalog";
import {
  cardOf,
  expect,
  expectNoAccessibilityViolations,
  login,
  readyDialog,
  readyFormDialog,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";
import {
  addToadieEntity,
  awaitInCopy,
  changeToadieEntity,
  connectionOf,
  type Connection,
  DEFAULT_USAGE_RELATIONS,
  deleteToadieEntity,
  failToadie,
  lowerToadieRevision,
  needsToadieStub,
  readingOf,
  removeToadieEntities,
  saveConnection,
  setToadieDown,
  settleReading,
  TOADIE_STUB_ADDRESS,
  TOADIE_STUB_KEY,
  toadieStubState,
} from "./toadieStub";

// The journeys that make the stand-in Toadie fail or change the connection to it. Hypatia has ONE connection and ONE reading of Toadie
// for everybody, so this file is a Playwright project of its own (`toadie-failing` in playwright.config.ts) that runs after the
// `chromium` project, one test at a time. Owns: per journey one throwaway database (e2e-toadie-fail-…, -held-…, -connection-…, -users-…) with a
// source schema of its own, entities of the stand-in under a prefix of its own, a throwaway user in two of them, and while it runs the
// reading and the connection; in `finally` the stand-in answers again, the connection is as it was found, nothing is held back and all
// of it is removed.

/**
 * Runs every step of a restore whatever the others do: what every journey shares must not stay changed because an earlier step
 * failed. The first failure is reported beside the journey's own, which a throw from a `finally` would replace.
 */
async function restoreAll(...steps: Array<() => Promise<unknown>>): Promise<void> {
  let first: unknown;
  for (const step of steps) {
    await step().catch((error: unknown) => {
      first ??= error;
    });
  }
  expect.soft(first, "the first restore step that failed").toBeUndefined();
}

/** Ends every failure and whatever it left in Hypatia, with a client of its own so that it happens also after a timeout. */
async function restoreToadie(prefix: string): Promise<void> {
  await withOwnApi((api, token) =>
    restoreAll(
      () => setToadieDown(api, false),
      () => failToadie(api, 0),
      () => removeToadieEntities(api, prefix),
      () => settleReading(api, token),
    ),
  );
}

async function awaitProblem(request: APIRequestContext, token: string, problem: string): Promise<void> {
  await expect
    .poll(async () => (await readingOf(request, token)).problem, { message: "the reading fails", timeout: 30_000 })
    .toBe(problem);
}

/**
 * The administrator's "Read now". Hypatia takes one asking in 10 s, whoever asks, and answers 429 with the words to try again: so they
 * press until it is taken.
 */
async function readNow(page: Page): Promise<void> {
  await expect(async () => {
    const [asked] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/toadie/refresh" }),
      page.getByRole("button", { name: "Read now", exact: true }).click(),
    ]);
    expect(asked.status()).toBe(202);
  }).toPass({ timeout: 30_000 });
}

/**
 * Accepts the held reading through its dialog. The same 429 keeps the dialog open; a 409 (the clock was looking at Toadie just then)
 * disables its button, so they close it and open it again.
 */
async function acceptHold(page: Page): Promise<void> {
  await expect(async () => {
    await page.getByRole("button", { name: "Accept Toadie's data" }).click();
    const dialog = await readyDialog(page, "Take this Toadie's data?");
    const [accepted] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/toadie/refresh" }),
      dialog.getByRole("button", { name: "Accept", exact: true }).click(),
    ]);
    if (accepted.status() !== 202) await dialog.getByRole("button", { name: "Cancel" }).click();
    expect(accepted.status()).toBe(202);
  }).toPass({ timeout: 30_000 });
}

test("a refused key and then a Toadie that is away are said in words while the last good names stay, and the reading recovers", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-failing");
  const title = `Payments archive ${identifier}`;
  const newTitle = `Payments vault ${identifier}`;
  const shop = await seedShop(request, "toadie-fail");
  try {
    await settleReading(request, shop.token);
    const entity = await addToadieEntity(request, { blueprint: "resource", identifier, title });
    await awaitInCopy(request, shop.token, identifier);
    const table = await tableOf(request, shop, "customers");
    const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier },
    });
    expect(said.status(), "a reference by API").toBe(201);
    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    const state = toadie.getByRole("group", { name: "State of reading Toadie" });
    const link = toadie.getByRole("link", { name: `Open ${title}, resource / ${identifier} in Toadie (Same as)` });
    await expect(link).toBeVisible();

    // The key is refused.
    await failToadie(request, 1_000_000, 401);
    await awaitProblem(request, shop.token, "AUTHENTICATION_FAILED");
    await page.reload();
    await expect(state).toContainText("The last attempt to read Toadie failed. Toadie refused Hypatia's key.");
    await expect(state).toContainText("Hypatia still shows the last good reading.");
    await expect(state).toContainText("Toadie as of ");
    await expect(link).toBeVisible();

    // Then Toadie is away, and meanwhile renames the entity: the last good name stays. Down first, so that no reading slips through.
    await setToadieDown(request, true);
    await failToadie(request, 0);
    await changeToadieEntity(request, entity, { title: newTitle });
    await awaitProblem(request, shop.token, "UPSTREAM_UNAVAILABLE");
    await page.reload();
    await expect(state).toContainText("The last attempt to read Toadie failed. Toadie could not be reached.");
    await expect(state).toContainText("Hypatia still shows the last good reading.");
    await expect(link).toBeVisible();
    await expect(toadie.getByText(newTitle)).toHaveCount(0);

    // It is back: a reading brings the new name to the page that is open, and the failure is gone.
    await setToadieDown(request, false);
    await readNow(page);
    await expect(toadie.getByRole("link", { name: `Open ${newTitle}, resource / ${identifier} in Toadie (Same as)` })).toHaveText(newTitle, {
      timeout: 30_000,
    });
    await expect(state).not.toContainText("The last attempt to read Toadie failed.");

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await restoreToadie(identifier);
    await shop.cleanup();
  }
});

test("an older Toadie is held back until an administrator accepts it, and an ordinary person sees the hold without the button", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const prefix = uniqueText("e2e-held");
  const kept = `${prefix}-kept`;
  const lost = `${prefix}-lost`;
  const title = `Kept store ${prefix}`;
  const olderTitle = `Kept store as it was ${prefix}`;
  const lostTitle = `Lost store ${prefix}`;
  const shop = await seedShop(request, "toadie-held");
  let userId: number | undefined;
  try {
    await settleReading(request, shop.token);
    const keptId = await addToadieEntity(request, { blueprint: "resource", identifier: kept, title });
    const lostId = await addToadieEntity(request, { blueprint: "resource", identifier: lost, title: lostTitle });
    await awaitInCopy(request, shop.token, kept);
    await awaitInCopy(request, shop.token, lost);
    const table = await tableOf(request, shop, "customers");
    for (const identifier of [kept, lost]) {
      const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
        headers: bearer(shop.token),
        data: { kind: "SAME", blueprint: "resource", identifier },
      });
      expect(said.status(), "a reference by API").toBe(201);
    }
    const person = await createRegularUser(request, shop.token, uniqueText("E2E Toadie Bystander"));
    userId = person.id;

    // Toadie as a restore from a backup would leave it: an older revision, one title as before, one entity not there yet.
    await lowerToadieRevision(request, 1_000_000);
    await changeToadieEntity(request, keptId, { title: olderTitle });
    await deleteToadieEntity(request, lostId);
    await expect
      .poll(async () => (await readingOf(request, shop.token)).heldBack, { message: "the reading is held back", timeout: 30_000 })
      .toBe("REVISION_WENT_BACK");

    const toadie = cardOf(page, "Toadie");
    const state = toadie.getByRole("group", { name: "State of reading Toadie" });
    const before = toadie.getByRole("link", { name: `Open ${title}, resource / ${kept} in Toadie (Same as)` });
    const asBefore = toadie.getByRole("link", { name: `Open ${lostTitle}, resource / ${lost} in Toadie (Same as)` });

    // An ordinary person reads why the copy is kept, and has nothing to press.
    await login(page, person.email, person.password);
    await page.goto(`/assets/${table.id}`);
    await expect(state).toContainText("Hypatia keeps its last copy of Toadie");
    await expect(state).toContainText("Toadie's data is older than Hypatia's copy");
    await expect(state.getByRole("button")).toHaveCount(0);
    await expect(before).toBeVisible();
    await expect(asBefore).toBeVisible();

    // The administrator has "Accept" in the place of "Read now", and is asked first.
    await login(page);
    await page.goto(`/assets/${table.id}`);
    await expect(state).toContainText("Hypatia keeps its last copy of Toadie");
    await expect(state.getByRole("button", { name: "Read now" })).toHaveCount(0);
    await state.getByRole("button", { name: "Accept Toadie's data" }).click();
    const asked = await readyDialog(page, "Take this Toadie's data?");
    await expect(asked).toContainText("References it cannot find for certain stay");
    await asked.getByRole("button", { name: "Cancel" }).click();
    await expect(before).toBeVisible();

    // Accepted: the older data is taken. What is found by its name stays, what is not reads as gone, and nothing is thrown away.
    await acceptHold(page);
    await expect(toadie.getByRole("link", { name: `Open ${olderTitle}, resource / ${kept} in Toadie (Same as)` })).toHaveText(olderTitle, {
      timeout: 30_000,
    });
    await expect(toadie.getByText(`resource / ${lost}`, { exact: true })).toBeVisible();
    await expect(toadie.getByText("No longer in Toadie", { exact: true })).toBeVisible();
    await expect(asBefore).toHaveCount(0);
    await expect(state).not.toContainText("Hypatia keeps its last copy of Toadie");
    await expect(state.getByRole("button", { name: "Read now" })).toBeVisible();

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await restoreToadie(prefix);
    await shop.cleanup();
    if (userId !== undefined) await deleteUser(userId);
  }
});

/** The card's "Edit connection", and its dialog once it is at rest. */
async function editConnection(page: Page) {
  await cardOf(page, "Reading Toadie").getByRole("button", { name: "Edit connection", exact: true }).click();
  return readyFormDialog(page, "Connection to Toadie");
}

type ConnectionDialog = Awaited<ReturnType<typeof editConnection>>;

/** Saves the dialog and answers the body of what the server said. */
async function saveDialog(page: Page, dialog: ConnectionDialog): Promise<string> {
  const [saved] = await Promise.all([
    waitForApi(page, { method: "PUT", path: "/api/v1/toadie/connection" }),
    dialog.getByRole("button", { name: "Save", exact: true }).click(),
  ]);
  expect(saved.status(), "save the connection").toBe(200);
  const body = await saved.text();
  await expect(dialog).toBeHidden();
  return body;
}

/** Presses "Test connection" and answers the body of the outcome. */
async function testConnection(page: Page, dialog: ConnectionDialog): Promise<string> {
  const [tested] = await Promise.all([
    waitForApi(page, { method: "POST", path: "/api/v1/toadie/connection-test" }),
    dialog.getByRole("button", { name: "Test connection", exact: true }).click(),
  ]);
  expect(tested.status(), "test the connection").toBe(200);
  return tested.text();
}

test("an administrator edits the connection to Toadie in the app, where a wrong key fails its test, another address asks for the key and switching reading off and on acts at once, while an ordinary person is refused", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-connection");
  const title = `Billing store ${identifier}`;
  const wrongKey = uniqueText("e2e-wrong-key");
  const shop = await seedShop(request, "toadie-connection");
  let userId: number | undefined;
  let found: Connection | undefined;
  try {
    await settleReading(request, shop.token);
    found = await connectionOf(request, shop.token);
    expect(found, "the global setup connected the stack").toMatchObject({
      baseUrl: TOADIE_STUB_ADDRESS,
      enabled: true,
      hasApiKey: true,
      apiKeyUnreadable: false,
    });
    await addToadieEntity(request, { blueprint: "resource", identifier, title });
    await awaitInCopy(request, shop.token, identifier);
    const table = await tableOf(request, shop, "customers");
    const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier },
    });
    expect(said.status(), "a reference by API").toBe(201);

    // An ordinary person may neither read the connection, nor set it, nor try one. The bodies are empty: the guard comes first.
    const person = await createRegularUser(request, shop.token, uniqueText("E2E Toadie Outsider"));
    userId = person.id;
    const personToken = await apiLogin(request, person.email, person.password);
    for (const [method, path] of [
      ["GET", "/api/v1/toadie/connection"],
      ["PUT", "/api/v1/toadie/connection"],
      ["POST", "/api/v1/toadie/connection-test"],
    ] as const) {
      const refused = await request.fetch(path, { method, headers: bearer(personToken), data: method === "GET" ? undefined : {} });
      expect(refused.status(), `${method} ${path} of an ordinary person`).toBe(403);
    }

    // Every answer of the API the page gets from here on, to look for the keys in at the end.
    const answers: Promise<string>[] = [];
    page.on("response", (response) => {
      if (new URL(response.url()).pathname.startsWith("/api/")) answers.push(response.text().catch(() => ""));
    });
    /** The answers the journey waited for, which are surely read. */
    const waitedFor: string[] = [];

    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    const titled = toadie.getByRole("link", { name: `Open ${title}, resource / ${identifier} in Toadie (Same as)` });
    const bare = toadie.getByRole("link", { name: `Open resource / ${identifier} in Toadie (Same as)` });
    await expect(titled).toBeVisible();

    await page.goto("/integration-clients");
    const card = cardOf(page, "Reading Toadie");
    await expect(card.getByRole("group", { name: "State of reading Toadie" })).toContainText("Toadie as of ");

    // The form shows the connection, without the key; the stored one can be tried as it is.
    let dialog = await editConnection(page);
    const server = dialog.getByRole("textbox", { name: "Server address" });
    const key = dialog.getByLabel(/^API key/);
    await expect(server).toHaveValue(TOADIE_STUB_ADDRESS);
    await expect(dialog.getByRole("textbox", { name: "Address for links" })).toHaveValue(found.browserUrl ?? "");
    await expect(dialog.getByRole("textbox", { name: "Read every (seconds)" })).toHaveValue(String(found.refreshSeconds));
    await expect(dialog.getByRole("switch", { name: "Read Toadie" })).toBeChecked();
    await expect(key).toHaveValue("");
    waitedFor.push(await testConnection(page, dialog));
    await expect(dialog.getByText("The connection works", { exact: true })).toBeVisible();

    // A wrong key fails the test in words, and the right one passes.
    await key.fill(wrongKey);
    const failed = await testConnection(page, dialog);
    waitedFor.push(failed);
    expect(JSON.parse(failed)).toEqual({ ok: false, problem: "AUTHENTICATION_FAILED" });
    await expect(dialog.getByText("The connection does not work", { exact: true })).toBeVisible();
    await expect(dialog.getByText(/Toadie refused Hypatia's key\./)).toBeVisible();
    await key.fill(TOADIE_STUB_KEY);
    const passed = await testConnection(page, dialog);
    waitedFor.push(passed);
    expect(JSON.parse(passed)).toEqual({ ok: true, problem: null });
    await expect(dialog.getByText("The connection works", { exact: true })).toBeVisible();
    await expect(dialog.getByText("The connection does not work", { exact: true })).toHaveCount(0);

    // Another server address asks for the key: without one the form can be neither tried nor saved, and the server refuses the same.
    await key.fill("");
    await server.fill(`${TOADIE_STUB_ADDRESS}/moved`);
    await expect(dialog.getByText(/^The server address changed, so enter the key again/)).toBeVisible();
    await expect(dialog.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    await expect(dialog.getByRole("button", { name: "Test connection", exact: true })).toBeDisabled();
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(dialog).toBeHidden();
    const moved = await request.put("/api/v1/toadie/connection", {
      headers: bearer(shop.token),
      data: {
        baseUrl: `${TOADIE_STUB_ADDRESS}/moved`,
        browserUrl: found.browserUrl,
        enabled: true,
        refreshSeconds: found.refreshSeconds,
        usageRelations: found.usageRelations,
        revision: found.revision,
      },
    });
    expect(moved.status(), "another address without the key").toBe(400);
    expect(await moved.text()).toContain("apiKey");
    const tried = await request.post("/api/v1/toadie/connection-test", {
      headers: bearer(shop.token),
      data: { baseUrl: `${TOADIE_STUB_ADDRESS}/moved` },
    });
    expect(tried.status(), "the stored key is tried at its own address only").toBe(400);
    expect((await connectionOf(request, shop.token)).revision, "nothing was saved").toBe(found.revision);

    // Reading switched off, with the key field left blank: the reference loses the entity's title, with no restart of anything.
    dialog = await editConnection(page);
    await dialog.getByRole("switch", { name: "Read Toadie" }).uncheck();
    waitedFor.push(await saveDialog(page, dialog));
    await expect(card.getByText("Reading Toadie is switched off.", { exact: true })).toBeVisible();
    await page.goto(`/assets/${table.id}`);
    await expect(bare).toBeVisible();
    await expect(toadie.getByText(title)).toHaveCount(0);
    await expect(toadie.getByRole("group", { name: "State of reading Toadie" })).toHaveCount(0);

    // Switched on again, the stored key still there: the title is back.
    await page.goto("/integration-clients");
    dialog = await editConnection(page);
    await expect(dialog.getByRole("switch", { name: "Read Toadie" })).not.toBeChecked();
    await expect(key).toHaveValue("");
    await dialog.getByRole("switch", { name: "Read Toadie" }).check();
    waitedFor.push(await saveDialog(page, dialog));
    await expect(card.getByRole("group", { name: "State of reading Toadie" })).toBeVisible();
    await expect(card.getByText("Reading Toadie is switched off.", { exact: true })).toHaveCount(0);
    await page.goto(`/assets/${table.id}`);
    await expect(titled).toBeVisible();
    await settleReading(request, shop.token);

    // Neither key is in any answer.
    for (const path of ["/api/v1/toadie/connection", "/api/v1/toadie"]) {
      const answered = await request.get(path, { headers: bearer(shop.token) });
      expect(answered.status(), path).toBe(200);
      waitedFor.push(await answered.text());
    }
    for (const answer of [...waitedFor, ...(await Promise.all(answers))]) {
      expect(answer).not.toContain(TOADIE_STUB_KEY);
      expect(answer).not.toContain(wrongKey);
    }

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await restoreAll(
      async () => {
        if (!found) return;
        const { baseUrl, browserUrl, enabled, refreshSeconds } = found;
        await withOwnApi(async (api, token) => {
          await saveConnection(api, token, { baseUrl, browserUrl, enabled, refreshSeconds, apiKey: TOADIE_STUB_KEY });
        });
      },
      () => restoreToadie(identifier),
      () => shop.cleanup(),
      async () => {
        if (userId !== undefined) await deleteUser(userId);
      },
    );
  }
});

const PHONE = { width: 390, height: 844 };

test("a linked database shows who uses it with their team, taking the relation out of the connection removes them without a new reading, and putting it back brings them back", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const address = await toadieAddress(request);
  const prefix = uniqueText("e2e-users");
  const team = `${prefix}-team`;
  const resource = `${prefix}-db`;
  const service = `${prefix}-service`;
  const teamTitle = `Ledger crew ${prefix}`;
  const serviceTitle = `Billing service ${prefix}`;
  const shop = await seedShop(request, "toadie-users");
  let found: Connection | undefined;
  try {
    await settleReading(request, shop.token);
    found = await connectionOf(request, shop.token);
    expect(found.usageRelations, "the global setup connected the stack").toEqual(DEFAULT_USAGE_RELATIONS);
    await addToadieEntity(request, { blueprint: "_team", identifier: team, title: teamTitle });
    await addToadieEntity(request, { blueprint: "resource", identifier: resource, title: `Shop store ${prefix}` });
    await addToadieEntity(request, { blueprint: "service", identifier: service, title: serviceTitle, team, relations: { uses: [resource] } });
    // The last one added: a reading that has it has all three.
    await awaitInCopy(request, shop.token, service);
    const said = await request.post(`/api/v1/assets/${shop.assetId}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier: resource },
    });
    expect(said.status(), "a reference by API").toBe(201);

    // The database's page: who uses it, with the team, the relation and a link into Toadie.
    await login(page);
    await page.goto(`/assets/${shop.assetId}`);
    const toadie = cardOf(page, "Toadie");
    const users = toadie.getByRole("list", { name: "Uses it, according to Toadie:" });
    const user = users.getByRole("link", { name: `Open ${serviceTitle}, service / ${service} in Toadie`, exact: true });
    const line = users.getByRole("listitem").filter({ hasText: serviceTitle });
    await expect(user).toHaveText(serviceTitle);
    await expect(user).toHaveAttribute("href", `${address}/entities/service/${service}`);
    await expect(user).toHaveAttribute("target", "_blank");
    await expect(user).toHaveAttribute("rel", "noopener noreferrer");
    await expect(line).toContainText(`${serviceTitle}, ${teamTitle} (uses)`);
    await expect(line.getByText(`service / ${service}`, { exact: true })).toBeVisible();
    await expectNoAccessibilityViolations(page);
    const desktop = page.viewportSize();
    await page.setViewportSize(PHONE);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
    await expect
      .poll(async () => {
        const box = await user.boundingBox();
        return box ? Math.ceil(box.x + box.width) : Number.POSITIVE_INFINITY;
      })
      .toBeLessThanOrEqual(PHONE.width);
    if (desktop) await page.setViewportSize(desktop);

    const readings = (await toadieStubState(request)).requests.HypatiaToadieEntities;

    // "uses" is the first of the three: all are taken out from the end, and the two others are typed back.
    await page.goto("/integration-clients");
    let dialog = await editConnection(page);
    let relations = dialog.getByRole("combobox", { name: "Relations that mean use" });
    await relations.click();
    for (let i = 0; i < DEFAULT_USAGE_RELATIONS.length; i += 1) await relations.press("Backspace");
    for (const name of DEFAULT_USAGE_RELATIONS.filter((it) => it !== "uses")) {
      await relations.fill(name);
      await relations.press("Enter");
    }
    // Away from the field, so that the dialog is checked without its list of names.
    await relations.press("Tab");
    await expectNoAccessibilityViolations(page, { include: ["body"] });
    const without = JSON.parse(await saveDialog(page, dialog)) as Connection;
    expect(without.usageRelations).toEqual(["produces_datasets", "consumes_datasets"]);

    await page.goto(`/assets/${shop.assetId}`);
    await expect(toadie.getByText("Toadie names nobody who uses it.", { exact: true })).toBeVisible();
    await expect(users).toHaveCount(0);
    expect((await toadieStubState(request)).requests.HypatiaToadieEntities, "no entity was read again").toBe(readings);

    // Put back, picked from the names that the copy has.
    await page.goto("/integration-clients");
    dialog = await editConnection(page);
    relations = dialog.getByRole("combobox", { name: "Relations that mean use" });
    await relations.click();
    await page.getByRole("option", { name: /^uses \d+ links?$/ }).click();
    // The list of names is still open here, and must not cover the button that saves.
    await expect(page.getByRole("option").first()).toBeVisible();
    const back = JSON.parse(await saveDialog(page, dialog)) as Connection;
    expect(back.usageRelations).toEqual(["produces_datasets", "consumes_datasets", "uses"]);

    await page.goto(`/assets/${shop.assetId}`);
    await expect(line).toContainText(`${serviceTitle}, ${teamTitle} (uses)`);
    await expect(toadie.getByText("Toadie names nobody who uses it.", { exact: true })).toHaveCount(0);

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await restoreAll(
      async () => {
        if (!found) return;
        const { usageRelations } = found;
        await withOwnApi(async (api, token) => {
          await saveConnection(api, token, { usageRelations });
        });
      },
      () => restoreToadie(prefix),
      () => shop.cleanup(),
    );
  }
});
