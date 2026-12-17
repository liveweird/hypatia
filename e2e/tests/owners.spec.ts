import { apiLogin, bearer, createOwner, deleteOwner, schemaOf, seedShop, tableOf } from "./catalog";
import { cardOf, createUserViaUi, deleteUserRow, expect, login, pickOption, readyFormDialog, test, waitForApi } from "./helpers";

// Owns: throwaway owners (key e2e-own-…), in the second journey one throwaway regular user, and in the third one throwaway
// database (e2e-owned-…) with a source schema of its own. Other owners are only read.

test("an administrator adds an owner, edits it and deletes it", async ({ page }) => {
  const stamp = Date.now().toString(36);
  const key = `e2e-own-${stamp}`;
  const name = `E2E owner ${stamp}`;
  let ownerId: number | undefined;
  try {
    await login(page);
    await page.goto("/owners");
    await expect(page.getByRole("heading", { name: "Owners", exact: true })).toBeVisible();

    await page.getByRole("button", { name: "New owner" }).click();
    const form = await readyFormDialog(page, "New owner");
    // The key is the stable handle: the form refuses what is not one.
    await form.getByRole("textbox", { name: "Key" }).fill("Not A Key");
    await expect(form.getByText("Use lowercase letters and digits, with single hyphens between words.")).toBeVisible();
    await expect(form.getByRole("button", { name: "Create", exact: true })).toBeDisabled();
    await form.getByRole("textbox", { name: "Key" }).fill(key);
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await form.getByRole("textbox", { name: "Contact" }).fill("#e2e-owners");
    await form.getByRole("textbox", { name: "Description" }).fill("Made by the end-to-end suite");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/owners" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    ownerId = ((await created.json()) as { id: number }).id;
    await expect(page.getByText("Owner added")).toBeVisible();
    const row = page.getByRole("row").filter({ hasText: key });
    await expect(row).toContainText(name);
    await expect(row).toContainText("#e2e-owners");
    await expect(row).toContainText("Made by the end-to-end suite");
    await expect(row).toContainText("0 assets");

    // The same key twice is refused with its own message.
    await page.getByRole("button", { name: "New owner" }).click();
    const again = await readyFormDialog(page, "New owner");
    await again.getByRole("textbox", { name: "Key" }).fill(key);
    await again.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} again`);
    await again.getByRole("button", { name: "Create", exact: true }).click();
    await expect(again.getByText(/Another owner already has this key or name/)).toBeVisible();
    await again.getByRole("button", { name: "Cancel" }).click();

    // Renamed, and the contact cleared.
    await page.getByRole("button", { name: `Edit ${name}`, exact: true }).click();
    const edit = await readyFormDialog(page, "Edit owner");
    await edit.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} renamed`);
    await edit.getByRole("textbox", { name: "Contact" }).fill("");
    await edit.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Owner saved")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: key })).toContainText(`${name} renamed`);
    await expect(page.getByRole("row").filter({ hasText: key })).not.toContainText("#e2e-owners");

    // Nothing has it, so it goes.
    await page.getByRole("button", { name: `Delete ${name} renamed`, exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this owner?" });
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${ownerId}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(page.getByText("Owner deleted")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: key })).toHaveCount(0);
    ownerId = undefined;
  } finally {
    if (ownerId !== undefined) await deleteOwner(ownerId);
  }
});

test("a regular user reads the owners over the API but neither sees nor changes the list", async ({ page, request }) => {
  const stamp = Date.now().toString(36);
  const owner = await createOwner(request, await apiLogin(request), { key: `e2e-own-user-${stamp}`, name: `E2E owner user ${stamp}` });
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    await login(page);
    throwaway = await createUserViaUi(page, "E2E Owner Reader");

    await login(page, throwaway.email, throwaway.password);
    await expect(page.getByRole("link", { name: "Owners", exact: true })).toHaveCount(0);
    await page.goto("/owners");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
    const token = await apiLogin(request, throwaway.email, throwaway.password);
    const read = await request.get(`/api/v1/owners/${owner.id}`, { headers: bearer(token) });
    expect(read.status()).toBe(200);
    const refused = await request.post("/api/v1/owners", { headers: bearer(token), data: { key: `e2e-own-nope-${stamp}`, name: "Nope" } });
    expect(refused.status()).toBe(403);
    const removed = await request.delete(`/api/v1/owners/${owner.id}`, { headers: bearer(token) });
    expect(removed.status()).toBe(403);
  } finally {
    await deleteOwner(owner.id);
    if (throwaway) {
      await login(page);
      await deleteUserRow(page, throwaway.name);
    }
  }
});

test("an owner set on a schema shows on its table as inherited, the table gets its own, clearing goes back, and an owner in use is not deleted", async ({
  page,
  request,
}) => {
  const stamp = Date.now().toString(36);
  const schemaOwner = { key: `e2e-own-schema-${stamp}`, name: `E2E schema owner ${stamp}` };
  const tableOwner = { key: `e2e-own-table-${stamp}`, name: `E2E table owner ${stamp}` };
  const token = await apiLogin(request);
  const ownerIds = [await createOwner(request, token, schemaOwner), await createOwner(request, token, tableOwner)];
  const shop = await seedShop(request, "owned");
  try {
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    await login(page);

    // On the schema.
    await page.goto(`/assets/${schema.id}`);
    let metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No owner")).toBeVisible();
    await metadata.getByRole("button", { name: "Edit" }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), schemaOwner.name);
    const [onSchema] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${schema.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(onSchema.status()).toBe(204);
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();

    // The table has none of its own and shows the schema's, with a way to it.
    await page.goto(`/assets/${table.id}`);
    metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();
    await expect(metadata.getByText(/^Inherited from schema/)).toBeVisible();
    await expect(metadata.getByRole("link", { name: shop.schema, exact: true })).toHaveAttribute("href", `/assets/${schema.id}`);

    // Its own replaces it: the form says what it falls back to, and the inheritance note is gone.
    await metadata.getByRole("button", { name: "Edit" }).click();
    const picker = page.getByRole("combobox", { name: "Owner", exact: true });
    await expect(picker).toHaveAttribute("placeholder", `None of its own (${schemaOwner.name})`);
    await pickOption(page, picker, tableOwner.name);
    const [onTable] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${table.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(onTable.status()).toBe(204);
    await expect(metadata.getByText(tableOwner.name)).toBeVisible();
    await expect(metadata.getByText(schemaOwner.name)).toHaveCount(0);
    await expect(metadata.getByText(/^Inherited from/)).toHaveCount(0);
    await expect(cardOf(page, "History")).toContainText(`Owner: ${tableOwner.key}`);

    // An owner that assets have is not deleted, and the list counts them.
    await page.goto("/owners");
    const row = page.getByRole("row").filter({ hasText: tableOwner.key });
    await expect(row).toContainText("1 asset");
    await page.getByRole("button", { name: `Delete ${tableOwner.name}`, exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this owner?" });
    const [refused] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${ownerIds[1].id}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    await expect(confirm.getByText(/Assets still have this owner/)).toBeVisible();
    await confirm.getByRole("button", { name: "Cancel" }).click();

    // Cleared, the table is back to the schema's.
    await page.goto(`/assets/${table.id}`);
    metadata = cardOf(page, "Metadata");
    await metadata.getByRole("button", { name: "Edit" }).click();
    await expect(page.getByRole("combobox", { name: "Owner", exact: true })).toBeEnabled();
    await page.getByLabel("Clear the owner").click();
    const [cleared] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${table.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(cleared.status()).toBe(204);
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();
    await expect(metadata.getByText(/^Inherited from schema/)).toBeVisible();
    await expect(metadata.getByText(tableOwner.name)).toHaveCount(0);
  } finally {
    await shop.cleanup();
    for (const owner of ownerIds) await deleteOwner(owner.id);
  }
});
