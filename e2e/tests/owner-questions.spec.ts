import { annotate, apiLogin, bearer, createOwner, deleteOwner, schemaOf, seedShop, tableOf, withOwnApi } from "./catalog";
import { expect, login, openFilters, pickOption, readyDialog, test, uniqueText, waitForApi } from "./helpers";
import { addToadieEntity, awaitInCopy, needsToadieStub, removeToadieEntities } from "./toadieStub";

// Owns: two throwaway owners (key e2e-own-…), one throwaway database (e2e-ownerlist-…) with a source schema of its own, and a team of
// the stand-in Toadie (identifier e2e-tie-…) with an entity of that team. The list is narrowed to that database, so that no question
// of another journey is on it.

test("two assets whose owners differ from Toadie's are listed, one is kept and one follows Toadie, and the kept one is found under Kept", async ({
  page,
  request,
}) => {
  // Two waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-tie-listed");
  // The owner takes the team's title as its name when it is tied.
  const team = `E2E listing squad ${identifier}`;
  const entity = `${identifier}-db`;
  const entityTitle = `E2E listed store ${identifier}`;
  const stamp = Date.now().toString(36);
  const byHand = `E2E owner before ${stamp}`;
  const token = await apiLogin(request);
  const hand = await createOwner(request, token, { key: `e2e-own-before-${stamp}`, name: byHand });
  const tied = await createOwner(request, token, { key: `e2e-own-listed-${stamp}`, name: `E2E owner listed ${identifier}` });
  const tie = `/api/v1/owners/${tied.id}/toadie-team`;
  const shop = await seedShop(request, "ownerlist");
  try {
    await addToadieEntity(request, { blueprint: "_team", identifier, title: team });
    await addToadieEntity(request, { blueprint: "resource", identifier: entity, title: entityTitle, team: identifier });
    await awaitInCopy(request, token, identifier, team);
    await awaitInCopy(request, token, entity, entityTitle);
    expect((await request.put(tie, { headers: bearer(token), data: { identifier } })).status(), "tie the owner, by API").toBe(204);
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    for (const asset of [schema, table]) {
      const linked = await request.post(`/api/v1/assets/${asset.id}/toadie-references`, {
        headers: bearer(token),
        data: { kind: "SAME", blueprint: "resource", identifier: entity },
      });
      expect(linked.status(), "link to the entity, by API").toBe(201);
      await annotate(request, token, asset, { ownerId: hand.id });
    }
    await login(page);

    // The overview and the menu say that owners wait. How many is not judged: other journeys may have some of their own.
    await expect(page.getByRole("note").filter({ hasText: /assets? waits? for a decision on (its|their) owner/ })).toBeVisible();
    await expect(page.getByRole("link", { name: "Decide on owners", exact: true })).toHaveAttribute("href", "/owner-questions?filters=none");

    // From the menu to the list, narrowed to this journey's database.
    await page.getByRole("link", { name: /^Owners to decide \d+\+? waiting for a decision$/ }).click();
    await expect(page.getByRole("heading", { name: "Owners to decide", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await expect(page).toHaveURL(new RegExp(`databaseId=${shop.databaseId}`));

    const rows = page.getByRole("table", { name: "Owners to decide", exact: true }).locator("tbody tr");
    const tickOf = (path: string) => page.getByRole("checkbox", { name: `Select ${path}`, exact: true });
    const rowOf = (path: string) => rows.filter({ has: tickOf(path) });
    await expect(rows).toHaveCount(2);
    for (const asset of [schema, table]) {
      await expect(rowOf(asset.path).getByRole("link", { name: asset.name, exact: true })).toHaveAttribute("href", `/assets/${asset.id}`);
      await expect(rowOf(asset.path).getByText(byHand, { exact: true })).toBeVisible();
      await expect(rowOf(asset.path).getByText(team, { exact: true })).toBeVisible();
      await expect(rowOf(asset.path).getByText(`Team ${team}`, { exact: true })).toBeVisible();
    }

    // Several owners set by hand are not taken away without a question.
    const bar = page.getByRole("region", { name: "Bulk actions", exact: true });
    await page.getByRole("checkbox", { name: "Select all rows on this page", exact: true }).check();
    await expect(bar).toContainText("2 selected");
    await bar.getByRole("button", { name: "Follow Toadie", exact: true }).click();
    const dialog = await readyDialog(page, "Follow Toadie?");
    await expect(dialog).toContainText("The owners set by hand on 2 assets are removed");
    await dialog.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(dialog).toBeHidden();
    await bar.getByRole("button", { name: "Clear selection", exact: true }).click();

    await tickOf(schema.path).check();
    const [kept] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${schema.id}/owner-question/keep` }),
      bar.getByRole("button", { name: "Keep the owners set by hand", exact: true }).click(),
    ]);
    expect(kept.status()).toBe(204);
    await expect(page.getByText("1 question answered", { exact: true })).toBeVisible();
    await expect(rows).toHaveCount(1);
    // The keyboard is on the row that is left, on the way to its asset.
    await expect(rowOf(table.path).getByRole("link").first()).toBeFocused();

    await tickOf(table.path).check();
    const [followed] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/owner-question/follow` }),
      bar.getByRole("button", { name: "Follow Toadie", exact: true }).click(),
    ]);
    expect(followed.status()).toBe(204);
    await expect(page.getByText("Nothing to decide matches these filters", { exact: true })).toBeVisible();

    await page.getByText("Kept", { exact: true }).click();
    await expect(page.getByRole("radio", { name: "Kept" })).toBeChecked();
    await expect(rows).toHaveCount(1);
    await expect(rowOf(schema.path).getByText(byHand, { exact: true })).toBeVisible();
    await expect(rowOf(schema.path).locator("time")).toBeVisible();
    await tickOf(schema.path).check();
    await expect(bar.getByRole("button", { name: "Follow Toadie", exact: true })).toBeVisible();
    await expect(bar.getByRole("button", { name: "Keep the owners set by hand", exact: true })).toHaveCount(0);
  } finally {
    await shop.cleanup();
    // A tied owner is not deleted, and a team goes only after its tie: both with a client of its own, also after a timeout.
    await withOwnApi(async (api, own) => {
      await api.delete(tie, { headers: bearer(own) });
      await removeToadieEntities(api, identifier);
    });
    await deleteOwner(hand.id);
    await deleteOwner(tied.id);
  }
});
