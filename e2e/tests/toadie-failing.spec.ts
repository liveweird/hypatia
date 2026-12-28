import type { APIRequestContext, Page } from "@playwright/test";
import { bearer, createRegularUser, deleteUser, seedShop, tableOf, withOwnApi } from "./catalog";
import { cardOf, expect, login, readyDialog, test, uniqueText, waitForApi } from "./helpers";
import {
  addToadieEntity,
  awaitInCopy,
  changeToadieEntity,
  deleteToadieEntity,
  failToadie,
  lowerToadieRevision,
  needsToadieStub,
  readingOf,
  removeToadieEntities,
  setToadieDown,
  settleReading,
  toadieStubState,
} from "./toadieStub";

// The journeys that make the stand-in Toadie fail. Hypatia has ONE reading of Toadie for everybody, so this file is a Playwright
// project of its own (`toadie-failing` in playwright.config.ts) that runs after every other journey, one test at a time. Owns: per
// journey one throwaway database (e2e-toadie-fail-…, -held-…) with a source schema of its own, entities of the stand-in under a prefix
// of its own, a throwaway user in the second, and while it runs the reading itself; in `finally` the stand-in answers again, nothing is
// held back and all of it is removed.

/** Ends every failure and whatever it left in Hypatia, with a client of its own so that it happens also after a timeout. */
async function restoreToadie(prefix: string): Promise<void> {
  await withOwnApi(async (api, token) => {
    await setToadieDown(api, false);
    await failToadie(api, 0);
    await removeToadieEntities(api, prefix);
    await settleReading(api, token);
  });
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
