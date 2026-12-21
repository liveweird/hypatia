import { annotate, bearer, createClassification, seedShop, tableOf, withOwnApi } from "./catalog";
import { expect, login, test } from "./helpers";

// Owns: one throwaway database (e2e-overview-…) and one throwaway classification applied to one of its tables, so the
// classification's row on the Overview is this journey's alone. The workspace-wide figures are only read, never pinned.

test("the overview's figures lead to the lists they count, filtered to what they count", async ({ page, request }) => {
  const shop = await seedShop(request, "overview");
  const stamp = Date.now().toString(36);
  const key = `e2e-ov-${stamp}`;
  const name = `E2E overview ${stamp}`;
  let classificationId: number | undefined;
  const customers = await tableOf(request, shop, "customers");
  try {
    classificationId = (await createClassification(request, shop.token, { key, name })).id;
    await annotate(request, shop.token, customers, { classificationIds: [classificationId] });

    await login(page);
    await page.goto("/");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
    const main = page.getByRole("main");

    // Each tile is a door to the page that lists what it counts.
    for (const [label, href] of [
      ["Databases", "/databases"],
      ["Schemas", "/explorer"],
      ["Tables", "/tables?filters=none"],
      ["Columns", "/columns?filters=none"],
      ["References", "/graph"],
      ["Duplicates", "/duplicates?filters=none"],
    ] as const) {
      await expect(main.getByRole("link", { name: label, exact: true }).first()).toHaveAttribute("href", href);
    }
    await expect(main.getByText("Tables with a description")).toBeVisible();
    await expect(main.getByText("Columns with a classification")).toBeVisible();

    // A classification in use shows how many tables and columns it covers; only those that cover something are listed.
    const usage = page.getByRole("table", { name: "Classifications in use" });
    const row = usage.getByRole("row").filter({ hasText: name });
    await expect(row).toBeVisible();
    await expect(usage.getByRole("row").filter({ hasText: "Credential or secret" })).toHaveCount(0);
    const tables = Number(await row.getByRole("cell").nth(1).innerText());
    const columns = Number(await row.getByRole("cell").nth(2).innerText());
    expect(tables).toBe(1);
    // The table's own classification reaches its six columns.
    expect(columns).toBe(6);

    // The number of tables opens the Tables list narrowed to the classification, with exactly those tables.
    await row.getByRole("cell").nth(1).getByRole("link").click();
    // The address says what the list is narrowed to, so it can be sent.
    await expect(page).toHaveURL((url) => url.pathname === "/tables" && url.searchParams.get("classification") === key);
    await expect(page.getByText(`${tables} total`, { exact: true })).toBeVisible();
    const list = page.getByRole("table", { name: "Tables" });
    await expect(list.getByRole("row")).toHaveCount(1 + tables);
    await expect(list.getByRole("row", { name: /customers/ })).toContainText(shop.name);
    await expect(page.getByRole("button", { name: /Filters/ })).toContainText("1");

    // The number of columns opens the Columns list the same way, inherited ones included.
    await page.goto("/");
    await page.getByRole("table", { name: "Classifications in use" }).getByRole("row").filter({ hasText: name }).getByRole("cell").nth(2).getByRole("link").click();
    await expect(page).toHaveURL((url) => url.pathname === "/columns" && url.searchParams.get("classification") === key);
    await expect(page.getByText(`${columns} total`, { exact: true })).toBeVisible();
    const columnList = page.getByRole("table", { name: "Columns" });
    await expect(columnList.getByRole("row")).toHaveCount(1 + columns);
    await expect(columnList.getByRole("row", { name: /\bemail\b/ })).toContainText(`${shop.name} / ${shop.schema} / customers`);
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
