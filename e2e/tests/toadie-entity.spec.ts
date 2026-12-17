import { bearer, classificationByKey, createOwner, deleteOwner, schemaOf, seedShop, tableOf, toadieAddress } from "./catalog";
import { accountMenu, expect, login, readyFormDialog, test, waitForApi } from "./helpers";

// Owns: one throwaway database per journey (e2e-entity-…, e2e-link-it-…) with a source schema of its own, in the first one a throwaway owner,
// and identifiers of entities of Toadie that are unique to the run. Hypatia never calls Toadie; the address of its pages is checked, never followed.
//
// `/toadie/<blueprint>/<identifier>` is a PUBLIC, STABLE address: Toadie shows it on its own entity pages as a calculated property, so this
// suite is the end-to-end guard on it continuing to work.

test("an entity that tables are linked to opens a page that shows them in two groups, with their classifications and owners, and never redirects", async ({
  page,
  request,
}) => {
  const address = await toadieAddress(request);
  const stamp = Date.now().toString(36);
  const entity = `e2e-entity-${stamp}`;
  const owner = { key: `e2e-ent-owner-${stamp}`, name: `E2E entity owner ${stamp}` };
  const shop = await seedShop(request, "entity");
  const ownerId = (await createOwner(request, shop.token, owner)).id;
  try {
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    const sensitive = await classificationByKey(request, shop.token, "pci-dss-sensitive");
    const saved = await request.put(`/api/v1/assets/${table.id}/metadata`, {
      headers: bearer(shop.token),
      data: { description: null, origin: null, classificationIds: [sensitive.id], revision: table.revision, ownerId },
    });
    expect(saved.status(), "classify and own the table").toBe(204);
    for (const [asset, kind, note] of [
      [table.id, "SAME", "the store of the customers"],
      [schema.id, "USED_BY", null],
    ] as const) {
      const said = await request.post(`/api/v1/assets/${asset}/toadie-references`, {
        headers: bearer(shop.token),
        data: { kind, blueprint: "resource", identifier: entity, note },
      });
      expect(said.status(), "say it by API").toBe(201);
    }
    await login(page);

    // Both keys compare without case, and the one match is shown, not redirected to.
    await page.goto(`/toadie/RESOURCE/${encodeURIComponent(entity.toUpperCase())}`);
    await expect(page.getByRole("heading", { level: 2, name: `RESOURCE / ${entity.toUpperCase()} in Hypatia`, exact: true })).toBeVisible();
    const same = page.getByRole("table", { name: "Same as" });
    const row = same.getByRole("row").filter({ hasText: "customers" });
    await expect(row.getByRole("link", { name: "customers", exact: true })).toHaveAttribute("href", `/assets/${table.id}`);
    await expect(row).toContainText("Table");
    await expect(row).toContainText(sensitive.name);
    await expect(row).toContainText(owner.name);
    await expect(row).toContainText("#e2e");
    await expect(row).toContainText("the store of the customers");
    await expect(row).toContainText("Said by");
    const used = page.getByRole("table", { name: "Used by" });
    await expect(used.getByRole("link", { name: shop.schema, exact: true })).toHaveAttribute("href", `/assets/${schema.id}`);
    await expect(used).toContainText("Schema");
    expect(new URL(page.url()).pathname, "the page stays where Toadie sent the person").toBe(`/toadie/RESOURCE/${encodeURIComponent(entity.toUpperCase())}`);

    // The address of Toadie gives a link out, in a new tab; without it the page offers nothing it could not finish.
    const open = page.getByRole("link", { name: "Open in Toadie" });
    if (address) {
      await expect(open).toHaveAttribute("href", `${address}/entities/RESOURCE/${encodeURIComponent(entity.toUpperCase())}`);
      await expect(open).toHaveAttribute("target", "_blank");
      await expect(open).toHaveAttribute("rel", "noopener noreferrer");
      await expect(page.getByRole("button", { name: "Link it" })).toBeVisible();
    } else {
      await expect(open).toHaveCount(0);
      await expect(page.getByRole("button", { name: "Link it" })).toHaveCount(0);
    }

    // The way to the asset leads to its own page.
    await row.getByRole("link", { name: "customers", exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/assets/${table.id}$`));
  } finally {
    await shop.cleanup();
    await deleteOwner(ownerId);
  }
});

test("an entity with nothing linked says so, and a table is linked to it from there", async ({ page, request }) => {
  const address = await toadieAddress(request);
  if (process.env.CI) expect(address, "CI must run the stack with TOADIE_BROWSER_URL (.github/workflows/e2e.yml sets it)").not.toBeNull();
  test.skip(!address, "TOADIE_BROWSER_URL is not set on this stack, so the page cannot link");

  const entity = `e2e-link-it-${Date.now().toString(36)}`;
  const shop = await seedShop(request, "link-it");
  try {
    const table = await tableOf(request, shop, "customers");
    await login(page);
    await page.goto(`/toadie/resource/${encodeURIComponent(entity)}`);

    // Not an error and not a 404: "nothing is linked yet" is an answer.
    await expect(page.getByRole("heading", { level: 2, name: `resource / ${entity} in Hypatia`, exact: true })).toBeVisible();
    await expect(page.getByText(`Nothing is linked to resource / ${entity} yet.`)).toBeVisible();
    await expect(page.getByRole("alert")).toHaveCount(0);

    await page.getByRole("button", { name: "Link it" }).click();
    const form = await readyFormDialog(page, "Link this entity to an asset");
    await expect(form.getByRole("textbox", { name: "Entity of Toadie" })).toHaveValue(`resource / ${entity}`);
    await expect(form.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    await form.getByRole("combobox", { name: /^Asset/ }).fill("customers");
    await page.getByRole("option", { name: new RegExp(`\\.${shop.schema}\\.customers$`) }).click();
    await form.getByRole("textbox", { name: "Note" }).fill("linked from Toadie's page");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    await expect(page.getByText("Reference added")).toBeVisible();

    // The page reads again and shows it, with the entity unchanged; the asset's own page shows it too.
    const same = page.getByRole("table", { name: "Same as" });
    await expect(same.getByRole("link", { name: "customers", exact: true })).toHaveAttribute("href", `/assets/${table.id}`);
    await expect(same).toContainText("linked from Toadie's page");
    await expect(page.getByText(/Nothing is linked to/)).toHaveCount(0);
    await page.goto(`/assets/${table.id}`);
    await expect(page.getByRole("link", { name: `Open resource / ${entity} in Toadie (Same as)` })).toHaveAttribute(
      "href",
      `${address}/entities/resource/${encodeURIComponent(entity)}`,
    );
  } finally {
    await shop.cleanup();
  }
});

test("an address of Toadie survives the sign-in round trip with its percent-encoding, and loads hard whatever the identifier holds", async ({
  page,
  request,
}) => {
  const entity = `team/e2e-${Date.now().toString(36)}`;
  const encoded = encodeURIComponent(entity);

  // Somebody following the link from Toadie with no session: the sign-in comes first, and the same address after it.
  await page.goto(`/toadie/resource/${encoded}`);
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill("admin@hypatia.local");
  await page.getByRole("textbox", { name: "Password" }).fill("changeme");
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await expect(accountMenu(page)).toBeVisible({ timeout: 15_000 });
  await expect(page).toHaveURL((url) => url.pathname === `/toadie/resource/${encoded}`);
  // One identifier, decoded exactly once: had the %2F been a separator the page would have asked for `team`.
  await expect(page.getByRole("heading", { level: 2, name: `resource / ${entity} in Hypatia`, exact: true })).toBeVisible();
  await expect(page.getByText(`Nothing is linked to resource / ${entity} yet.`)).toBeVisible();

  // A hard load (the server answers every such path with the app) of an identifier with a trailing dot, a plus and a colon.
  for (const identifier of ["v1.", "a+b:c", "it's"]) {
    const answered = page.waitForResponse((response) => new URL(response.url()).pathname === `/toadie/resource/${encodeURIComponent(identifier)}`);
    await page.goto(`/toadie/resource/${encodeURIComponent(identifier)}`);
    expect((await answered).status()).toBe(200);
    await expect(page.getByRole("heading", { level: 2, name: `resource / ${identifier} in Hypatia`, exact: true })).toBeVisible();
  }
  expect((await request.get("/api/v1/toadie-references?blueprint=resource&identifier=x")).status(), "the API wants a sign-in").toBe(401);
});
