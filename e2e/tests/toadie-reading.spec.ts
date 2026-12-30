import type { Locator, Page } from "@playwright/test";
import { bearer, createRegularUser, deleteUser, seedShop, tableOf, toadieAddress, withOwnApi } from "./catalog";
import {
  cardOf,
  expect,
  expectNoAccessibilityViolations,
  login,
  readyFormDialog,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";
import {
  addToadieEntity,
  awaitInCopy,
  awaitReferenceStates,
  changeToadieEntity,
  deleteToadieEntity,
  needsToadieStub,
  removeToadieEntities,
  toadieStubState,
} from "./toadieStub";

// The journeys on what Hypatia reads of Toadie, against the stand-in (e2e/compose.toadie.yaml). Owns: per journey one throwaway database
// (e2e-toadie-read-…, -gone-…, -unknown-…, -long-…) with a source schema of its own, entities of the stand-in whose identifiers start
// with a prefix of the journey's own, and in the last one a throwaway user; all removed in `finally`. Nothing here makes the stand-in
// fail: that acts on everybody (toadie-failing.spec.ts).

/** The entities a journey added; with a client of its own, so that it happens also after a timeout. */
async function removeEntities(prefix: string): Promise<void> {
  await withOwnApi((api) => removeToadieEntities(api, prefix));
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
 * Reads until the page shows [shown]. Journeys that run side by side change the stand-in, and a reading that saw it change twice fails
 * and says so. Hypatia reads again by itself, but an open page looks for that only every 30 s: so they press again, as the page says.
 */
async function readUntilShown(page: Page, shown: Locator): Promise<void> {
  await expect(async () => {
    await readNow(page);
    await expect(shown).toBeVisible({ timeout: 12_000 });
  }).toPass({ timeout: 90_000 });
}

test("an entity found by searching is linked to a table, is followed through a rename in Toadie, and the page Toadie opens finds the table under the new identifier only", async ({
  page,
  request,
}) => {
  // A reading that has to be asked for again takes its time.
  test.setTimeout(150_000);
  await needsToadieStub(request);
  const address = await toadieAddress(request);
  expect(address, "the global setup gives an address for links into Toadie").not.toBeNull();
  const identifier = uniqueText("e2e-rename");
  const renamed = `${identifier}-moved`;
  const title = `Customer store ${identifier}`;
  const newTitle = `Customer vault ${identifier}`;
  // A team of the journey's own, so that no owner is ever tied to it.
  const team = `${identifier}-team`;
  const teamTitle = `E2E squad ${identifier}`;
  const shop = await seedShop(request, "toadie-read");
  try {
    await addToadieEntity(request, { blueprint: "_team", identifier: team, title: teamTitle });
    const entity = await addToadieEntity(request, { blueprint: "resource", identifier, title, team });
    await awaitInCopy(request, shop.token, identifier);
    const table = await tableOf(request, shop, "customers");
    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    await expect(toadie.getByText("Nothing is said about Toadie yet.")).toBeVisible();
    await expect(toadie.getByText(/^Toadie as of /)).toBeVisible();

    // Found by its title; picking fills in the two names.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("combobox", { name: "Find in Toadie" }).fill(title);
    await page.getByRole("option", { name: `${title}, resource / ${identifier}`, exact: true }).click();
    await expect(form.getByRole("textbox", { name: "Blueprint" })).toHaveValue("resource");
    await expect(form.getByRole("textbox", { name: "Identifier" })).toHaveValue(identifier);
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);

    // The title leads, the two names below it, and the link goes by the names.
    const link = toadie.getByRole("link", { name: `Open ${title}, resource / ${identifier} in Toadie (Same as)` });
    await expect(link).toHaveText(title);
    await expect(link).toHaveAttribute("href", `${address}/entities/resource/${identifier}`);
    await expect(toadie.getByText(`resource / ${identifier}`, { exact: true })).toBeVisible();

    // No owner follows from it: its team is tied to none, which an administrator can do on Owners.
    const untied = toadie.getByText(`Team ${teamTitle} is not tied to an owner`, { exact: true });
    await expect(untied).toBeVisible();
    await expect(toadie.getByRole("link", { name: "Owners", exact: true })).toHaveAttribute("href", "/owners");

    // Renamed in Toadie: after a reading the card that is on screen says the new names, with no reload of the page.
    await page.evaluate(() => {
      (window as unknown as { notReloaded?: boolean }).notReloaded = true;
    });
    await changeToadieEntity(request, entity, { identifier: renamed, title: newTitle, team: [team, "retail-tribe"] });
    const moved = toadie.getByRole("link", { name: `Open ${newTitle}, resource / ${renamed} in Toadie (Same as)` });
    await readUntilShown(page, moved);
    await expect(moved).toHaveText(newTitle);
    await expect(moved).toHaveAttribute("href", `${address}/entities/resource/${renamed}`);
    await expect(toadie.getByText(`resource / ${renamed}`, { exact: true })).toBeVisible();
    await expect(toadie.getByText(title)).toHaveCount(0);
    // With a second team no owner follows whatever is tied, so there is nothing to do on Owners.
    await expect(toadie.getByText("Names several teams, so no owner follows", { exact: true })).toBeVisible();
    await expect(untied).toHaveCount(0);
    await expect(toadie.getByRole("link", { name: "Owners", exact: true })).toHaveCount(0);
    expect(await page.evaluate(() => (window as unknown as { notReloaded?: boolean }).notReloaded), "the page was not loaded again").toBe(true);
    // The history keeps the names as they were given.
    await expect(cardOf(page, "History")).toContainText(`Toadie reference added: the same as resource / ${identifier}`);

    // The page Toadie opens: the new identifier finds the table, the old one nothing.
    await page.goto(`/toadie/resource/${renamed}`);
    await expect(page.getByRole("heading", { level: 2, name: `${newTitle} in Hypatia`, exact: true })).toBeVisible();
    await expect(page.getByRole("table", { name: "Same as" }).getByRole("link", { name: "customers", exact: true })).toHaveAttribute(
      "href",
      `/assets/${table.id}`,
    );
    await page.goto(`/toadie/resource/${identifier}`);
    await expect(page.getByText(`Nothing is linked to resource / ${identifier} yet.`)).toBeVisible();
    await expect(page.getByRole("table", { name: "Same as" })).toHaveCount(0);
    await expect(page.getByText("Not found in Toadie", { exact: true })).toBeVisible();

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await removeEntities(identifier);
    await shop.cleanup();
  }
});

test("an entity deleted in Toadie reads as gone with no link, and one made again under its name is another, linked beside it", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const address = await toadieAddress(request);
  const identifier = uniqueText("e2e-deleted");
  const title = `Old ledger ${identifier}`;
  const newTitle = `New ledger ${identifier}`;
  const shop = await seedShop(request, "toadie-gone");
  try {
    const entity = await addToadieEntity(request, { blueprint: "resource", identifier, title });
    await awaitInCopy(request, shop.token, identifier);
    const table = await tableOf(request, shop, "customers");
    const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier },
    });
    expect(said.status(), "a reference by API").toBe(201);

    await deleteToadieEntity(request, entity);
    await awaitReferenceStates(request, shop.token, table.id, ["GONE"]);
    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    await expect(toadie.getByText(title, { exact: true })).toBeVisible();
    await expect(toadie.getByText(/^No longer in Toadie since /)).toBeVisible();
    await expect(toadie.getByRole("link", { name: /in Toadie \(/ })).toHaveCount(0);

    // The page Toadie opens says so too, lists what is still said, and has nothing to open.
    await page.goto(`/toadie/resource/${identifier}`);
    await expect(page.getByRole("heading", { level: 2, name: `${title} in Hypatia`, exact: true })).toBeVisible();
    await expect(page.getByText(/^No longer in Toadie since /)).toBeVisible();
    await expect(page.getByRole("link", { name: "Open in Toadie" })).toHaveCount(0);
    await expect(page.getByRole("table", { name: "Same as" }).getByRole("link", { name: "customers", exact: true })).toBeVisible();

    // Made again under the same names: the old reference is not taken for it.
    await addToadieEntity(request, { blueprint: "resource", identifier, title: newTitle });
    await awaitInCopy(request, shop.token, identifier, newTitle);
    await page.goto(`/assets/${table.id}`);
    await expect(toadie.getByText(/^No longer in Toadie since /)).toBeVisible();
    await expect(toadie.getByText(title, { exact: true })).toBeVisible();
    await expect(toadie.getByRole("link", { name: /in Toadie \(/ })).toHaveCount(0);

    // The new one can be linked beside it, and the search offers only that one.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("combobox", { name: "Find in Toadie" }).fill(identifier);
    await expect(page.getByRole("option")).toHaveText([`${newTitle}, resource / ${identifier}`]);
    await page.getByRole("option", { name: `${newTitle}, resource / ${identifier}`, exact: true }).click();
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    const link = toadie.getByRole("link", { name: `Open ${newTitle}, resource / ${identifier} in Toadie (Same as)` });
    await expect(link).toHaveAttribute("href", `${address}/entities/resource/${identifier}`);
    await expect(toadie.getByText(title, { exact: true })).toBeVisible();
    await expect(toadie.getByText(/^No longer in Toadie since /)).toHaveCount(1);
    // The menus of the two rows tell them apart.
    await expect(
      toadie.getByRole("button", { name: `Operations for ${title}, resource / ${identifier} (Same as, no longer in Toadie)`, exact: true }),
    ).toBeVisible();
    await expect(
      toadie.getByRole("button", { name: `Operations for ${newTitle}, resource / ${identifier} (Same as)`, exact: true }),
    ).toBeVisible();

    // Whoever asks for the name asks for the one that is there.
    await page.goto(`/toadie/resource/${identifier}`);
    await expect(page.getByRole("heading", { level: 2, name: `${newTitle} in Hypatia`, exact: true })).toBeVisible();
    await expect(page.getByRole("table", { name: "Same as" }).getByRole("row")).toHaveCount(1 + 1);
    await expect(page.getByText(/^No longer in Toadie/)).toHaveCount(0);

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await removeEntities(identifier);
    await shop.cleanup();
  }
});

test("a name that Toadie does not have reads as not found, and resolves once an entity of that name appears there", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const address = await toadieAddress(request);
  const identifier = uniqueText("e2e-later");
  const title = `Audit trail ${identifier}`;
  const shop = await seedShop(request, "toadie-unknown");
  try {
    const table = await tableOf(request, shop, "customers");
    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");

    // Nothing to pick: typed by hand.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("combobox", { name: "Find in Toadie" }).fill(identifier);
    await expect(page.getByText("No matching entity in Toadie", { exact: true })).toBeVisible();
    await form.getByRole("textbox", { name: "Blueprint" }).fill("resource");
    await form.getByRole("textbox", { name: "Identifier" }).fill(identifier);
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    const link = toadie.getByRole("link", { name: `Open resource / ${identifier} in Toadie (Same as)` });
    await expect(link).toHaveAttribute("href", `${address}/entities/resource/${identifier}`);
    // Whether Toadie has it is for the next reading to say: this one was entered after the last.
    await awaitReferenceStates(request, shop.token, table.id, ["UNKNOWN"]);
    await page.reload();
    await expect(toadie.getByText("Not found in Toadie", { exact: true })).toBeVisible();
    await expect(toadie.getByText(/the blueprint or identifier may be mistyped/)).toBeVisible();

    await addToadieEntity(request, { blueprint: "resource", identifier, title });
    await awaitReferenceStates(request, shop.token, table.id, ["CURRENT"]);
    await page.reload();
    await expect(toadie.getByRole("link", { name: `Open ${title}, resource / ${identifier} in Toadie (Same as)` })).toHaveText(title);
    await expect(toadie.getByText("Not found in Toadie", { exact: true })).toHaveCount(0);

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await removeEntities(identifier);
    await shop.cleanup();
  }
});

const PHONE = { width: 390, height: 844 };

/** The page is no wider than the phone, and nothing of [shown] lies beyond its right edge. */
async function expectWithinPhone(page: Page, ...shown: Locator[]): Promise<void> {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  for (const element of shown) {
    await expect(element).toBeVisible();
    await expect
      .poll(async () => {
        const box = await element.boundingBox();
        return box ? Math.ceil(box.x + box.width) : Number.POSITIVE_INFINITY;
      })
      .toBeLessThanOrEqual(PHONE.width);
  }
}

test("an ordinary person sees how the reading of Toadie goes without its buttons, and a title of 200 characters wraps on a phone", async ({
  page,
  request,
}) => {
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-long");
  // One word with no place to break at: the longest a title may be.
  const title = `E2E${identifier.replace(/\D/g, "")}`.padEnd(200, "w");
  expect(title).toHaveLength(200);
  const shop = await seedShop(request, "toadie-long");
  let userId: number | undefined;
  try {
    await addToadieEntity(request, { blueprint: "resource", identifier, title });
    await awaitInCopy(request, shop.token, identifier, title);
    const table = await tableOf(request, shop, "customers");
    const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier },
    });
    expect(said.status(), "a reference by API").toBe(201);
    const person = await createRegularUser(request, shop.token, uniqueText("E2E Toadie Reader"));
    userId = person.id;
    await login(page, person.email, person.password);

    // The card: the state of the reading in words, and nothing to press about it.
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    const state = toadie.getByRole("group", { name: "State of reading Toadie" });
    await expect(state).toContainText("Toadie as of ");
    await expect(state.getByRole("button")).toHaveCount(0);
    const link = toadie.getByRole("link", { name: `Open ${title}, resource / ${identifier} in Toadie (Same as)` });
    await expect(link).toHaveText(title);
    await expectNoAccessibilityViolations(page);

    await page.setViewportSize(PHONE);
    await expectWithinPhone(page, link, toadie);
    await expectNoAccessibilityViolations(page, { include: ["body"] });

    // The search of the dialog, with the long title as its option.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("combobox", { name: "Find in Toadie" }).fill(identifier);
    const option = page.getByRole("option", { name: `${title}, resource / ${identifier}`, exact: true });
    await expectWithinPhone(page, option);
    await option.click();
    await expectWithinPhone(page, form);
    await expectNoAccessibilityViolations(page, { include: ["body"] });
    await form.getByRole("button", { name: "Cancel" }).click();

    // The page Toadie opens, named after the title.
    await page.goto(`/toadie/resource/${identifier}`);
    const heading = page.getByRole("heading", { level: 2, name: `${title} in Hypatia`, exact: true });
    await expectWithinPhone(page, heading);
    await expect(page.getByRole("table", { name: "Same as" }).getByRole("link", { name: "customers", exact: true })).toBeVisible();
    const reading = page.getByRole("group", { name: "State of reading Toadie" });
    await expect(reading).toContainText("Toadie as of ");
    await expect(reading.getByRole("button")).toHaveCount(0);
    await expectNoAccessibilityViolations(page, { include: ["body"] });

    expect((await toadieStubState(request)).violations).toEqual([]);
  } finally {
    await removeEntities(identifier);
    await shop.cleanup();
    if (userId !== undefined) await deleteUser(userId);
  }
});
