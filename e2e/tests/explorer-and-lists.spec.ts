import { annotate, classificationByKey, columnOf, seedShop, tableOf } from "./catalog";
import { badgeIn, expect, login, openFilters, pickOption, test, waitForApi } from "./helpers";

// Owns: one throwaway database per journey (e2e-explorer-…, e2e-lists-…, e2e-bulk-…) with its own source schema.
// The explorer's open nodes and the lists' filters live in this browser context's localStorage only.

test("the explorer opens a database level by level, finds assets by name and opens one from the results", async ({ page, request }) => {
  const shop = await seedShop(request, "explorer");
  try {
    await login(page);
    await page.goto("/explorer");
    await expect(page.getByRole("heading", { name: "Explorer", exact: true })).toBeVisible();
    const tree = page.getByRole("tree", { name: "Explorer" });

    // Nothing below a database is fetched until it is opened: its row says how many schemas it has.
    const database = tree.getByRole("treeitem", { name: new RegExp(`^${shop.name}\\b`) });
    await expect(database).toContainText("1 schema");
    await database.locator("button").first().click();
    const schema = tree.getByRole("treeitem", { name: new RegExp(`^${shop.schema}\\b`) });
    await expect(schema).toContainText("6 tables");

    // Arrow keys work the tree: open with Right, step down with Down, open the next level.
    await schema.focus();
    await page.keyboard.press("ArrowRight");
    const customers = tree.getByRole("treeitem", { name: /^customers\b/ });
    await expect(customers).toContainText("6 columns");
    await expect(tree.getByRole("treeitem", { name: /^order_totals\b/ })).toBeVisible();
    await page.keyboard.press("ArrowDown");
    await expect(customers).toBeFocused();
    await page.keyboard.press("ArrowRight");
    const email = tree.getByRole("treeitem", { name: /^email\b/ });
    await expect(email).toContainText("character varying(120)");

    // What is open is remembered: after a reload the same columns are still there, without opening anything.
    await page.reload();
    await expect(page.getByRole("tree", { name: "Explorer" }).getByRole("treeitem", { name: /^email\b/ })).toBeVisible();

    // Enter on a row opens its page.
    await page.getByRole("tree", { name: "Explorer" }).getByRole("treeitem", { name: /^email\b/ }).focus();
    await page.keyboard.press("Enter");
    await expect(page).toHaveURL(/\/assets\/\d+$/);
    await expect(page.getByRole("heading", { name: "email", exact: true })).toBeVisible();
    await expect(page.getByRole("navigation", { name: "Where this asset sits" })).toContainText(`${shop.name}`);

    // Search replaces the tree by a flat list of matches with their place; a result opens the asset's page.
    await page.goto("/explorer");
    await page.getByRole("textbox", { name: "Search the catalog" }).fill("card_last4");
    const match = page.getByRole("list", { name: "Matches" }).getByRole("listitem").filter({ hasText: shop.name });
    await expect(match).toHaveCount(1);
    await expect(match).toContainText(`${shop.name} / ${shop.schema} / payments`);
    await match.getByRole("link", { name: "card_last4", exact: true }).click();
    await expect(page.getByRole("heading", { name: "card_last4", exact: true })).toBeVisible();

    // A name nothing has says so.
    await page.goto("/explorer");
    await page.getByRole("textbox", { name: "Search the catalog" }).fill("zz_nothing_is_called_this");
    await expect(page.getByText("Nothing has that name.")).toBeVisible();
    await page.getByRole("button", { name: "Clear search" }).click();
    await expect(page.getByRole("tree", { name: "Explorer" })).toBeVisible();
  } finally {
    await shop.cleanup();
  }
});

test("the Tables and Columns lists narrow by their filters and keep them across a reload", async ({ page, request }) => {
  const shop = await seedShop(request, "lists");
  try {
    const email = await columnOf(request, shop, "customers", "email");
    const personal = await classificationByKey(request, shop.token, "gdpr-personal");
    await annotate(request, shop.token, email, { description: "Login address", classificationIds: [personal.id] });
    const view = await tableOf(request, shop, "order_totals");
    expect(view.name).toBe("order_totals");

    await login(page);
    await page.goto("/tables");
    await expect(page.getByRole("heading", { name: "Tables", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    const tables = page.getByRole("table", { name: "Tables" });
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);

    // A table type narrows it to the view; a table's classification is the one its columns carry.
    await pickOption(page, page.getByRole("combobox", { name: "Table type", exact: true }), "View");
    await expect(tables.getByRole("row")).toHaveCount(2);
    await expect(tables.getByRole("row", { name: /order_totals/ })).toBeVisible();
    await pickOption(page, page.getByRole("combobox", { name: "Table type", exact: true }), "Table");
    await pickOption(page, page.getByRole("combobox", { name: "Classification" }), "GDPR: personal data");
    await expect(tables.getByRole("row")).toHaveCount(2);
    const customersRow = tables.getByRole("row", { name: /customers/ });
    await expect(customersRow).toContainText("GDPR: personal data");
    await expect(badgeIn(customersRow, "GDPR: personal data")).toHaveAttribute("data-variant", "outline");

    // The filters are remembered for this page: after a reload the panel is open, set, and the list the same.
    await page.reload();
    await expect(page.getByRole("button", { name: /Filters/ })).toHaveAttribute("aria-expanded", "true");
    await expect(page.getByRole("combobox", { name: "Database", exact: true })).toHaveValue(shop.name);
    await expect(page.getByRole("combobox", { name: "Table type", exact: true })).toHaveValue("Table");
    await expect(page.getByRole("table", { name: "Tables" }).getByRole("row")).toHaveCount(2);
    await expect(page.getByRole("table", { name: "Tables" }).getByRole("row", { name: /customers/ })).toBeVisible();

    // Clearing the filters brings every table back.
    await page.getByRole("button", { name: "Clear filters" }).click();
    await expect(page.getByRole("combobox", { name: "Database", exact: true })).toHaveValue("");
    await expect(page.getByRole("table", { name: "Tables" }).getByRole("row").nth(5)).toBeVisible();

    // The Columns list has filters of its own: data type, a link of a kind, the classification coverage.
    await page.goto("/columns");
    await expect(page.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    // The menu below the table is opened once the table stands still: rows that arrive move it away under the click.
    await expect(page.getByText("26 total", { exact: true })).toBeVisible();
    await pickOption(page, page.getByRole("combobox", { name: "Rows per page" }), "60 / page");
    const columns = page.getByRole("table", { name: "Columns" });
    await expect(columns.getByRole("row")).toHaveCount(1 + 26);
    await page.getByRole("textbox", { name: "Data type", exact: true }).fill("numeric");
    // order_items.unit_price, orders.total, payments.amount, products.price and order_totals.items_total.
    await expect(columns.getByRole("row")).toHaveCount(1 + 5);
    await page.getByRole("button", { name: "Clear data type filter" }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Has a link of kind" }), "Reference");
    // Both ends of each foreign key: orders.customer_id and customers.id, order_items.order_id and product_id with orders.id and products.id, and payments.order_id.
    await expect(columns.getByRole("row")).toHaveCount(1 + 7);
    await page.reload();
    await expect(page.getByRole("combobox", { name: "Has a link of kind" })).toHaveValue("Reference");
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row")).toHaveCount(1 + 7);
    await page.getByRole("button", { name: "Clear filters" }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Classified", exact: true }), "Not classified");
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row")).toHaveCount(1 + 25);
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row", { name: /\bemail\b/ })).toHaveCount(0);
  } finally {
    await shop.cleanup();
  }
});

test("selected columns are classified and given an origin in one step", async ({ page, request }) => {
  const shop = await seedShop(request, "bulk");
  try {
    await login(page);
    await page.goto("/columns");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await expect(page.getByText("26 total", { exact: true })).toBeVisible();
    await pickOption(page, page.getByRole("combobox", { name: "Rows per page" }), "60 / page");
    const columns = page.getByRole("table", { name: "Columns" });
    await expect(columns.getByRole("row")).toHaveCount(1 + 26);

    await columns.getByRole("checkbox", { name: "Select email", exact: true }).check();
    await columns.getByRole("checkbox", { name: "Select full_name", exact: true }).check();
    const bar = page.getByRole("region", { name: "Bulk actions" });
    await expect(bar).toContainText("2 selected");

    await bar.getByRole("button", { name: "Add classifications" }).click();
    let dialog = page.getByRole("dialog", { name: "Add classifications" });
    await expect(dialog).toContainText("This changes 2 assets.");
    await dialog.getByRole("combobox", { name: "Classifications" }).click();
    await page.getByRole("option", { name: "GDPR: personal data", exact: true }).click();
    await page.keyboard.press("Escape");
    const [bulk] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/assets/metadata" }),
      dialog.getByRole("button", { name: "Apply" }).click(),
    ]);
    expect(bulk.status()).toBe(200);
    await expect(page.getByText("Assets updated")).toBeVisible();
    // The selection is cleared once the server took the change, and both rows carry the badge.
    await expect(bar).toHaveCount(0);
    for (const name of ["email", "full_name"]) {
      await expect(columns.getByRole("row", { name: new RegExp(`\\b${name}\\b`) })).toContainText("GDPR: personal data");
    }
    await expect(columns.getByRole("row", { name: /\bcountry\b/ })).not.toContainText("GDPR");

    // Origin for one of them, then one classification taken away from the other.
    await columns.getByRole("checkbox", { name: "Select email", exact: true }).check();
    await bar.getByRole("button", { name: "Set origin" }).click();
    dialog = page.getByRole("dialog", { name: "Set data origin" });
    await pickOption(page, dialog.getByRole("combobox", { name: "Data origin" }), "Manual input");
    await dialog.getByRole("button", { name: "Apply" }).click();
    await expect(columns.getByRole("row", { name: /\bemail\b/ })).toContainText("Manual input");
    await expect(columns.getByRole("row", { name: /\bfull_name\b/ })).not.toContainText("Manual input");

    await columns.getByRole("checkbox", { name: "Select full_name", exact: true }).check();
    await bar.getByRole("button", { name: "Remove classifications" }).click();
    dialog = page.getByRole("dialog", { name: "Remove classifications" });
    await dialog.getByRole("combobox", { name: "Classifications" }).click();
    await page.getByRole("option", { name: "GDPR: personal data", exact: true }).click();
    await page.keyboard.press("Escape");
    await dialog.getByRole("button", { name: "Apply" }).click();
    await expect(columns.getByRole("row", { name: /\bfull_name\b/ })).not.toContainText("GDPR");
    await expect(columns.getByRole("row", { name: /\bemail\b/ })).toContainText("GDPR: personal data");

    // Select-all on a page selects the page's rows; clearing drops the bar.
    await columns.getByRole("checkbox", { name: "Select all rows on this page" }).check();
    await expect(bar).toContainText("26 selected");
    await bar.getByRole("button", { name: "Clear selection" }).click();
    await expect(bar).toHaveCount(0);
  } finally {
    await shop.cleanup();
  }
});
