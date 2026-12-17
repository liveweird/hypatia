import { annotate, apiLogin, bearer, classificationByKey, columnOf, seedShop, tableOf } from "./catalog";
import { badgeIn, cardOf, createUserViaUi, deleteUserRow, expect, login, pickOption, test, waitForApi } from "./helpers";

// Owns: one throwaway database per journey (e2e-asset-…, e2e-links-…, e2e-conflict-…, e2e-unsaved-…) with its own source schema,
// and for the conflict journey one throwaway regular user. All of it is removed in `finally`.

/** A column name no other run has, so the duplicate hint of the journey is about its own two columns only. */
function uniqueColumn(): string {
  return `dup${Date.now().toString(36)}${Math.floor(Math.random() * 1e6).toString(36)}`.replace(/[^a-z0-9]/g, "");
}

test("a column's description, origin and classifications are edited on its page and it shows what it inherits", async ({ page, request }) => {
  const shop = await seedShop(request, "asset");
  try {
    // The table carries a classification of its own; its columns inherit it.
    const confidential = await classificationByKey(request, shop.token, "confidential");
    await annotate(request, shop.token, await tableOf(request, shop, "customers"), { classificationIds: [confidential.id] });
    const email = await columnOf(request, shop, "customers", "email");

    await login(page);
    await page.goto(`/assets/${email.id}`);
    await expect(page.getByRole("heading", { name: "email", exact: true })).toBeVisible();
    const trail = page.getByRole("navigation", { name: "Where this asset sits" });
    await expect(trail).toContainText(shop.name);
    await expect(trail).toContainText("customers");

    // Structure comes from the database and cannot be edited: its type, and the comment the database holds.
    const structure = cardOf(page, "Structure");
    await expect(structure).toContainText("character varying(120)");
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No description yet.")).toBeVisible();
    await expect(metadata.getByText("Comment in the database: Login and contact address")).toBeVisible();
    await expect(metadata.getByText("Not set")).toBeVisible();
    // The inherited classification is shown, outlined, and says where it comes from.
    const inherited = badgeIn(metadata, "Confidential");
    await expect(inherited).toHaveAttribute("data-variant", "outline");
    await expect(inherited).toHaveAccessibleDescription("Inherited from a level above");
    await inherited.hover();
    await expect(page.getByRole("tooltip", { name: "Inherited from a level above" })).toBeVisible();

    await metadata.getByRole("button", { name: "Edit" }).click();
    await page.getByRole("textbox", { name: "Description" }).fill("The address a customer signs in with and gets receipts at.");
    await page.getByRole("combobox", { name: "Classifications" }).click();
    await page.getByRole("option", { name: "GDPR: personal data", exact: true }).click();
    await page.keyboard.press("Escape");
    await pickOption(page, page.getByRole("combobox", { name: "Data origin" }), "Manual input");
    await page.getByRole("textbox", { name: "Origin note" }).fill("The sign-up form");
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${email.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(page.getByText("Metadata saved")).toBeVisible();

    await expect(metadata.getByText("The address a customer signs in with and gets receipts at.")).toBeVisible();
    await expect(metadata.getByText("Manual input — The sign-up form")).toBeVisible();
    await expect(badgeIn(metadata, "GDPR: personal data")).not.toHaveAttribute("data-variant", "outline");
    await expect(badgeIn(metadata, "Confidential")).toHaveAttribute("data-variant", "outline");
    await expect(metadata.getByText(/^Last edited by .+, /)).toBeVisible();

    // The same facts are in the lists, and the history says what changed and who did it.
    const history = cardOf(page, "History");
    await expect(history).toContainText("Metadata changed:");
    await expect(history).toContainText("Description");
    await expect(history).toContainText("Data origin: Manual input");
    await expect(history).toContainText("Admin");
    await page.reload();
    await expect(page.getByText("Manual input — The sign-up form")).toBeVisible();
  } finally {
    await shop.cleanup();
  }
});

test("a lineage link and a duplicate link are added to columns and appear on both of them, with who made them", async ({ page, request }) => {
  const twin = uniqueColumn();
  const shop = await seedShop(
    request,
    "links",
    `ALTER TABLE customers ADD COLUMN ${twin} text; ALTER TABLE payments ADD COLUMN ${twin} text;`,
  );
  try {
    const total = await columnOf(request, shop, "orders", "total");
    const unitPrice = await columnOf(request, shop, "order_items", "unit_price");
    const mine = await columnOf(request, shop, "customers", twin);
    const other = await columnOf(request, shop, "payments", twin);

    await login(page);
    await page.goto(`/assets/${total.id}`);
    await expect(page.getByRole("heading", { name: "total", exact: true })).toBeVisible();

    // Lineage: this column is derived from another one, by aggregation.
    await page.getByRole("button", { name: "Add a link" }).click();
    const dialog = page.getByRole("dialog", { name: "Add a link" });
    await pickOption(page, dialog.getByRole("combobox", { name: "This asset" }), "Derives from");
    const target = dialog.getByRole("combobox", { name: "Other asset" });
    await target.click();
    await target.fill("unit_price");
    await page.getByRole("option", { name: new RegExp(`^${shop.name}\\..*order_items\\.unit_price$`) }).click();
    await pickOption(page, dialog.getByRole("combobox", { name: "What happens to the data" }), "Aggregated");
    await dialog.getByRole("textbox", { name: "Note" }).fill("Quantity times unit price, summed per order");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/links" }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    // Exactly: the history entry "Link added (derives from)" can be there before the notification has gone.
    await expect(page.getByText("Link added", { exact: true })).toBeVisible();
    const links = cardOf(page, "Relationships");
    await expect(links.getByText("Derives from", { exact: true })).toBeVisible();
    const lineage = links.getByRole("link", { name: new RegExp(`order_items\\.unit_price$`) });
    await expect(lineage).toBeVisible();
    await expect(links.getByText("Entered by a person", { exact: true })).toBeVisible();
    await expect(links.getByText("Aggregated", { exact: true })).toBeVisible();
    await expect(links.getByText("Quantity times unit price, summed per order")).toBeVisible();

    // The other end reads the same link from its own side.
    await lineage.click();
    await expect(page.getByRole("heading", { name: "unit_price", exact: true })).toBeVisible();
    const onOtherSide = cardOf(page, "Relationships");
    await expect(onOtherSide.getByText("Feeds", { exact: true })).toBeVisible();
    await expect(onOtherSide.getByRole("link", { name: /\.orders\.total$/ })).toBeVisible();
    // The import found on its own that a view's column is computed from this one.
    await expect(onOtherSide.getByRole("link", { name: /order_totals\.items_total$/ })).toBeVisible();
    await expect(onOtherSide.getByText("From the database", { exact: true })).toBeVisible();
    expect(unitPrice.id).toBeGreaterThan(0);

    // Duplicates: the page offers columns elsewhere with the same name and type; one click marks them.
    await page.goto(`/assets/${mine.id}`);
    await expect(page.getByRole("heading", { name: twin, exact: true })).toBeVisible();
    const hint = cardOf(page, "Possible duplicates");
    await expect(hint).toContainText(`${shop.schema} / payments`);
    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/links" }),
      hint.getByRole("button", { name: new RegExp(`^Mark as duplicate: .*payments\\.${twin}$`) }).click(),
    ]);
    expect(marked.status()).toBe(201);
    await expect(page.getByText("Marked as duplicates")).toBeVisible();
    await expect(page.getByRole("heading", { name: "Possible duplicates" })).toHaveCount(0);
    const dupLinks = cardOf(page, "Relationships");
    await expect(dupLinks.getByText("Duplicates", { exact: true })).toBeVisible();
    await expect(dupLinks.getByRole("link", { name: new RegExp(`payments\\.${twin}$`) })).toBeVisible();

    // History names the person and the kind of link, on both columns.
    const history = cardOf(page, "History");
    await expect(history).toContainText("Link added (duplicates)");
    await expect(history).toContainText("Admin");
    await page.goto(`/assets/${other.id}`);
    await expect(page.getByRole("heading", { name: twin, exact: true })).toBeVisible();
    await expect(cardOf(page, "History")).toContainText(
      "Link added (duplicates)",
    );

    // A link made by a person can be taken away again; one read from the database cannot.
    await page.getByRole("button", { name: new RegExp(`^Operations for .*\\.${twin}$`) }).click();
    await page.getByRole("menuitem", { name: "Delete" }).click();
    const confirm = page.getByRole("dialog", { name: "Remove this link?" });
    await confirm.getByRole("button", { name: "Delete", exact: true }).click();
    await expect(page.getByText("Link removed", { exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Possible duplicates" })).toBeVisible();
    const imported = await request.get(`/api/v1/assets/${(await columnOf(request, shop, "orders", "customer_id")).id}/links`, {
      headers: bearer(shop.token),
    });
    const importedLinks = ((await imported.json()) as { items: Array<{ id: number; provenance: string }> }).items;
    const fromDatabase = importedLinks.find((link) => link.provenance === "DATABASE");
    expect(fromDatabase, "the foreign key is a link read from the database").toBeDefined();
    const refused = await request.delete(`/api/v1/links/${fromDatabase!.id}`, { headers: bearer(shop.token) });
    expect(refused.status()).toBe(409);
  } finally {
    await shop.cleanup();
  }
});

test("two people editing the same description: the second is told, sees the first one's text and saves on top of it", async ({ page, request }) => {
  const shop = await seedShop(request, "conflict");
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    const column = await columnOf(request, shop, "products", "name");
    await login(page);
    throwaway = await createUserViaUi(page, "E2E Co-editor");

    await page.goto(`/assets/${column.id}`);
    await expect(page.getByRole("heading", { name: "name", exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Edit" }).click();
    await page.getByRole("textbox", { name: "Description" }).fill("Our wording for the product name");

    // Meanwhile somebody else saves the same asset.
    const theirToken = await apiLogin(request, throwaway.email, throwaway.password);
    const current = await request.get(`/api/v1/assets/${column.id}`, { headers: bearer(theirToken) });
    const { asset } = (await current.json()) as { asset: { revision: number } };
    const theirs = await request.put(`/api/v1/assets/${column.id}/metadata`, {
      headers: bearer(theirToken),
      data: { description: "Their wording for the product name", classificationIds: [], origin: null, ownerId: null, revision: asset.revision },
    });
    expect(theirs.status()).toBe(204);

    const [refused] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${column.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    const alert = page.getByRole("alert").filter({ hasText: "The metadata was not saved" });
    await expect(alert).toContainText("Somebody saved this asset while you were editing it.");

    // Nothing typed is lost; the other person's version is shown next to it.
    await alert.getByRole("button", { name: "Load the latest version" }).click();
    const loaded = page.getByRole("alert").filter({ hasText: "Latest version loaded" });
    await expect(loaded).toContainText("Their description");
    await expect(loaded).toContainText("Their wording for the product name");
    await expect(page.getByRole("textbox", { name: "Description" })).toHaveValue("Our wording for the product name");

    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${column.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(page.getByText("Metadata saved")).toBeVisible();
    await expect(page.getByText("Our wording for the product name")).toBeVisible();

    // The history keeps both edits, each with its author.
    const history = cardOf(page, "History");
    await expect(history).toContainText(throwaway.name);
    await expect(history).toContainText("Admin");
  } finally {
    await shop.cleanup();
    if (throwaway) {
      await login(page);
      await deleteUserRow(page, throwaway.name);
    }
  }
});

test("a description that was not saved is asked about before a link or a menu entry loses it", async ({ page, request }) => {
  const shop = await seedShop(request, "unsaved");
  try {
    const email = await columnOf(request, shop, "customers", "email");
    await login(page);
    await page.goto(`/assets/${email.id}`);
    const metadata = cardOf(page, "Metadata");
    await metadata.getByRole("button", { name: "Edit" }).click();
    const description = page.getByRole("textbox", { name: "Description" });
    await description.fill("Half a sentence");

    const question = page.getByRole("dialog", { name: "Discard changes?" });
    for (const leave of [
      () => page.getByRole("navigation", { name: "Where this asset sits" }).getByRole("link", { name: "customers" }).click(),
      () => page.getByRole("link", { name: "Tables", exact: true }).click(),
    ]) {
      await leave();
      await expect(question).toBeVisible();
      await question.getByRole("button", { name: "Keep editing" }).click();
      await expect(question).toBeHidden();
      await expect(description).toHaveValue("Half a sentence");
      await expect(page).toHaveURL(`/assets/${email.id}`);
    }

    await page.getByRole("link", { name: "Tables", exact: true }).click();
    await question.getByRole("button", { name: "Discard" }).click();
    await expect(page).toHaveURL(/\/tables/);

    // Nothing typed: the page is left without a question.
    await page.goto(`/assets/${email.id}`);
    await metadata.getByRole("button", { name: "Edit" }).click();
    await page.getByRole("link", { name: "Tables", exact: true }).click();
    await expect(page).toHaveURL(/\/tables/);
  } finally {
    await shop.cleanup();
  }
});
