import { annotate, apiLogin, bearer, columnOf, seedShop, withOwnApi } from "./catalog";
import { cardOf, createUserViaUi, deleteUserRow, expect, login, pickOption, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

// Owns: one throwaway classification per journey (key e2e-cls-…), one throwaway database and, in the second journey,
// one throwaway regular user. The seeded classifications are only read.

test("an administrator creates a classification, applies it, and can delete it only once nothing carries it", async ({ page, request }) => {
  const shop = await seedShop(request, "classes");
  const stamp = Date.now().toString(36);
  const key = `e2e-cls-${stamp}`;
  const name = `E2E class ${stamp}`;
  let classificationId: number | undefined;
  try {
    await login(page);
    await page.goto("/classifications");
    await expect(page.getByRole("heading", { name: "Classifications", exact: true })).toBeVisible();
    // The seeded vocabulary is grouped by category.
    await expect(page.getByRole("table", { name: "Confidentiality" }).getByRole("row", { name: /Confidential/ }).first()).toBeVisible();
    await expect(page.getByRole("table", { name: "Regulation" })).toBeVisible();

    await page.getByRole("button", { name: "New classification" }).click();
    const form = await readyFormDialog(page, "New classification");
    // The key is the handle queries and agents use: the form refuses what is not one.
    await form.getByRole("textbox", { name: "Key" }).fill("Not A Key");
    await expect(form.getByText("Use lowercase letters and digits, with single hyphens between words.")).toBeVisible();
    await expect(form.getByRole("button", { name: "Create", exact: true })).toBeDisabled();
    await form.getByRole("textbox", { name: "Key" }).fill(key);
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await pickOption(page, form.getByRole("combobox", { name: "Category" }), "Regulation");
    await form.getByRole("textbox", { name: "Description" }).fill("Made by the end-to-end suite");
    await pickOption(page, form.getByRole("combobox", { name: "Colour" }), "Teal");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/classifications" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    classificationId = ((await created.json()) as { id: number }).id;
    await expect(page.getByText("Classification added")).toBeVisible();
    const row = page.getByRole("table", { name: "Regulation" }).getByRole("row").filter({ hasText: key });
    await expect(row).toContainText(name);
    await expect(row).toContainText("0 assets");

    // The same key twice is refused with its own message.
    await page.getByRole("button", { name: "New classification" }).click();
    const again = await readyFormDialog(page, "New classification");
    await again.getByRole("textbox", { name: "Key" }).fill(key);
    await again.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} again`);
    await again.getByRole("button", { name: "Create", exact: true }).click();
    await expect(again.getByText("Another classification already uses this key.")).toBeVisible();
    await again.getByRole("button", { name: "Cancel" }).click();

    // Applied to a column (as anybody could), it is counted and offered everywhere.
    const email = await columnOf(request, shop, "customers", "email");
    await annotate(request, shop.token, email, { classificationIds: [classificationId] });
    await page.goto("/classifications");
    await expect(page.getByRole("table", { name: "Regulation" }).getByRole("row").filter({ hasText: key })).toContainText("1 asset");

    // While something carries it, it cannot be deleted, and the dialog says why.
    await page.getByRole("button", { name: `Delete ${name}`, exact: true }).click();
    let confirm = page.getByRole("dialog", { name: "Delete this classification?" });
    await confirm.getByRole("button", { name: "Delete", exact: true }).click();
    await expect(confirm).toContainText("Assets still carry this classification, so it cannot be deleted.");
    await confirm.getByRole("button", { name: "Cancel" }).click();

    // Renamed, it reads so everywhere.
    await page.getByRole("button", { name: `Edit ${name}`, exact: true }).click();
    const edit = await readyFormDialog(page, "Edit classification");
    await edit.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} renamed`);
    await edit.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Classification saved")).toBeVisible();
    await page.goto(`/assets/${email.id}`);
    await expect(cardOf(page, "Metadata").getByText(`${name} renamed`, { exact: true })).toBeVisible();

    // Nothing carries it any more: now it goes.
    await annotate(request, shop.token, email, { classificationIds: [] });
    await page.goto("/classifications");
    await page.getByRole("button", { name: `Delete ${name} renamed`, exact: true }).click();
    confirm = page.getByRole("dialog", { name: "Delete this classification?" });
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/classifications/${classificationId}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(page.getByText("Classification deleted")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: key })).toHaveCount(0);
    classificationId = undefined;
  } finally {
    // Deleting the database takes its assets out of the count, so the classification can then go.
    await shop.cleanup();
    if (classificationId !== undefined) {
      const id = classificationId;
      await withOwnApi(async (api, token) => {
        await api.delete(`/api/v1/classifications/${id}`, { headers: bearer(token) });
      });
    }
  }
});

test("a regular user can apply a classification but neither sees nor changes the list", async ({ page, request }) => {
  const shop = await seedShop(request, "classuser");
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    const column = await columnOf(request, shop, "customers", "country");
    await login(page);
    throwaway = await createUserViaUi(page, "E2E Classifier");

    await login(page, throwaway.email, throwaway.password);
    await expect(page.getByRole("link", { name: "Classifications", exact: true })).toHaveCount(0);
    await page.goto("/classifications");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
    const token = await apiLogin(request, throwaway.email, throwaway.password);
    const refused = await request.post("/api/v1/classifications", {
      headers: bearer(token),
      data: { key: uniqueText("e2e-nope").toLowerCase(), name: "Nope", category: "OTHER", color: "gray", position: 0 },
    });
    expect(refused.status()).toBe(403);

    // Applying one to a column is everybody's.
    await page.goto(`/assets/${column.id}`);
    const metadata = cardOf(page, "Metadata");
    await metadata.getByRole("button", { name: "Edit" }).click();
    await page.getByRole("combobox", { name: "Classifications" }).click();
    await page.getByRole("option", { name: "Internal", exact: true }).click();
    await page.keyboard.press("Escape");
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${column.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(metadata.getByText("Internal", { exact: true })).toBeVisible();
  } finally {
    await shop.cleanup();
    if (throwaway) {
      await login(page);
      await deleteUserRow(page, throwaway.name);
    }
  }
});
