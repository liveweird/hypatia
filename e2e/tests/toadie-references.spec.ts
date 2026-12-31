import { bearer, columnOf, schemaOf, seedShop, tableOf, toadieAddress } from "./catalog";
import { cardOf, expect, login, openFilters, pickOption, readyFormDialog, rowOperation, test, waitForApi } from "./helpers";

// Owns: one throwaway database (e2e-toadie-…) with a source schema of its own, removed in `finally`. The journey reads the address the
// stack gives for links into Toadie, checks the address of each link and never follows one. What Hypatia reads of Toadie, where the
// stack has the stand-in, is toadie-reading.spec.ts.

test("a table is said to be the same as an entity of Toadie and used by another, the links open Toadie in a new tab, the schema's reference shows below, and removing asks first", async ({
  page,
  request,
}) => {
  const address = await toadieAddress(request);
  if (process.env.CI) expect(address, "the global setup sets an address for links into Toadie").not.toBeNull();
  test.skip(!address, "This stack has no address for links into Toadie, so the page has no Toadie card");

  const shop = await seedShop(request, "toadie");
  try {
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    const column = await columnOf(request, shop, "customers", "email");
    await login(page);

    // Nothing is said about it yet, here or above.
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    await expect(toadie.getByText("Nothing is said about Toadie yet.")).toBeVisible();

    // What is said above shows, and says where; it is changed there.
    const onSchema = await request.post(`/api/v1/assets/${schema.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "SAME", blueprint: "resource", identifier: "shop-db" },
    });
    expect(onSchema.status(), "a reference on the schema, by API").toBe(201);
    await page.reload();
    const above = toadie.getByRole("link", { name: "Open resource / shop-db in Toadie (Same as)" });
    await expect(above).toHaveAttribute("href", `${address}/entities/resource/shop-db`);
    await expect(toadie.getByText("Said on")).toBeVisible();
    await expect(toadie.getByRole("link", { name: shop.schema, exact: true })).toHaveAttribute("href", `/assets/${schema.id}`);
    await expect(page.getByRole("button", { name: "Operations for resource / shop-db (Same as)" })).toHaveCount(0);

    // A pasted link fills in the two parts; one from another site says why it is not taken.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("textbox", { name: "Toadie link" }).fill("https://elsewhere.example.test/entities/resource/customers-db");
    await expect(form.getByText(`This address does not lie under ${address}.`)).toBeVisible();
    await expect(form.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    await form.getByRole("textbox", { name: "Toadie link" }).fill(`${address}/entities/resource/customers-db`);
    await expect(form.getByRole("textbox", { name: "Blueprint" })).toHaveValue("resource");
    await expect(form.getByRole("textbox", { name: "Identifier" })).toHaveValue("customers-db");
    await form.getByRole("textbox", { name: "Note" }).fill("The store of the customers");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    const same = ((await created.json()) as { id: number }).id;
    await expect(page.getByText("Reference added", { exact: true })).toBeVisible();
    const sameLink = toadie.getByRole("link", { name: "Open resource / customers-db in Toadie (Same as)" });
    await expect(sameLink).toHaveAttribute("href", `${address}/entities/resource/customers-db`);
    await expect(sameLink).toHaveAttribute("target", "_blank");
    await expect(sameLink).toHaveAttribute("rel", "noopener noreferrer");
    await expect(toadie.getByText("The store of the customers")).toBeVisible();
    await expect(toadie).toContainText("Said by");

    // Typed in, as "used by", with characters an address has to encode.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const typed = await readyFormDialog(page, "Add a reference to Toadie");
    await pickOption(page, typed.getByRole("combobox", { name: "This asset is" }), "Used by this entity");
    await typed.getByRole("textbox", { name: "Blueprint" }).fill("service");
    await typed.getByRole("textbox", { name: "Identifier" }).fill("it's+1");
    const [usedBy] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      typed.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(usedBy.status()).toBe(201);
    await expect(toadie.getByRole("link", { name: "Open service / it's+1 in Toadie (Used by)" })).toHaveAttribute(
      "href",
      `${address}/entities/service/it%27s%2B1`,
    );
    await expect(toadie.getByText("Same as", { exact: true })).toBeVisible();
    await expect(toadie.getByText("Used by", { exact: true })).toBeVisible();

    // The same again is refused in words.
    await toadie.getByRole("button", { name: "Add a reference" }).click();
    const again = await readyFormDialog(page, "Add a reference to Toadie");
    await pickOption(page, again.getByRole("combobox", { name: "This asset is" }), "Used by this entity");
    await again.getByRole("textbox", { name: "Blueprint" }).fill("SERVICE");
    await again.getByRole("textbox", { name: "Identifier" }).fill("IT'S+1");
    const [refused] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${table.id}/toadie-references` }),
      again.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    await expect(again.getByText(/This asset already says this/)).toBeVisible();
    await again.getByRole("button", { name: "Cancel" }).click();

    // A column adds none of its own and shows what is above it.
    await page.goto(`/assets/${column.id}`);
    const columnCard = cardOf(page, "Toadie");
    await expect(columnCard.getByRole("link", { name: "Open resource / customers-db in Toadie (Same as)" })).toBeVisible();
    await expect(columnCard.getByRole("link", { name: "Open resource / shop-db in Toadie (Same as)" })).toBeVisible();
    await expect(columnCard.getByRole("button", { name: "Add a reference" })).toHaveCount(0);

    // The history says both, and removing asks first.
    await page.goto(`/assets/${table.id}`);
    await expect(cardOf(page, "History")).toContainText("Toadie reference added: used by service / it's+1");
    await expect(cardOf(page, "History")).toContainText("Toadie reference added: the same as resource / customers-db");
    await rowOperation(page, "resource / customers-db (Same as)", "Delete");
    const confirm = page.getByRole("dialog", { name: "Remove this reference?" });
    await expect(confirm).toContainText("This asset will no longer be said to be the same as resource / customers-db.");
    await confirm.getByRole("button", { name: "Cancel" }).click();
    await expect(page.getByRole("link", { name: "Open resource / customers-db in Toadie (Same as)" })).toBeVisible();
    await rowOperation(page, "resource / customers-db (Same as)", "Delete");
    const [removed] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/toadie-references/${same}` }),
      page.getByRole("dialog", { name: "Remove this reference?" }).getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(removed.status()).toBe(204);
    await expect(page.getByText("Reference removed", { exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: "Open resource / customers-db in Toadie (Same as)" })).toHaveCount(0);
    await expect(cardOf(page, "History")).toContainText("Toadie reference removed: the same as resource / customers-db");
    await expect(cardOf(page, "History")).toContainText("Its note:The store of the customers");
  } finally {
    await shop.cleanup();
  }
});

test("tables are filtered by what is said about Toadie, a reference on a schema counts for its tables, and the choice is in the address", async ({ page, request }) => {
  const address = await toadieAddress(request);
  if (process.env.CI) expect(address, "the global setup sets an address for links into Toadie").not.toBeNull();
  test.skip(!address, "This stack has no address for links into Toadie, so the list has no such filter");

  const linked = await seedShop(request, "toadie-linked");
  const alone = await seedShop(request, "toadie-alone");
  try {
    // Only the schema of the first database is said to be used by an entity; nothing is said about the second.
    const schema = await schemaOf(request, linked);
    const reference = await request.post(`/api/v1/assets/${schema.id}/toadie-references`, {
      headers: bearer(linked.token),
      data: { kind: "USED_BY", blueprint: "service", identifier: "billing" },
    });
    expect(reference.status(), "a reference on the schema, by API").toBe(201);

    await login(page);
    await page.goto("/tables");
    await expect(page.getByRole("heading", { name: "Tables", exact: true })).toBeVisible();
    await openFilters(page);
    const tables = page.getByRole("table", { name: "Tables" });
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), linked.name, { type: true });
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);

    // "Used by": what the schema says counts for each of its six tables, and the choice is in the address.
    await pickOption(page, page.getByRole("combobox", { name: "Linked to Toadie" }), "Used by something");
    await expect(page).toHaveURL((url) => url.pathname === "/tables" && url.searchParams.get("toadieReference") === "USED_BY");
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);
    await expect(tables.getByRole("row", { name: /customers/ })).toBeVisible();

    // "Same as" is another kind: none of the tables says it.
    await pickOption(page, page.getByRole("combobox", { name: "Linked to Toadie" }), "Same as something");
    await expect(page).toHaveURL((url) => url.searchParams.get("toadieReference") === "SAME");
    await expect(tables.getByRole("row", { name: /customers/ })).toHaveCount(0);

    // "Not linked" shows none of them here, and all six of the database that nothing is said about.
    await pickOption(page, page.getByRole("combobox", { name: "Linked to Toadie" }), "Not linked");
    await expect(page).toHaveURL((url) => url.searchParams.get("toadieReference") === "NONE");
    await expect(tables.getByRole("row", { name: /customers/ })).toHaveCount(0);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), alone.name, { type: true });
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);
    await expect(tables.getByRole("row", { name: /customers/ })).toBeVisible();

    // The address is the view: after a reload the same filter is on screen.
    await page.reload();
    await expect(page.getByRole("combobox", { name: "Linked to Toadie" })).toHaveValue("Not linked");
    await expect(page.getByRole("table", { name: "Tables" }).getByRole("row", { name: /customers/ })).toBeVisible();
  } finally {
    await linked.cleanup();
    await alone.cleanup();
  }
});
