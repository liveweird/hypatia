import { columnOf, seedShop, tableOf } from "./catalog";
import { expect, login, openFilters, pickOption, test } from "./helpers";

// Owns: one throwaway database per journey (e2e-graph-…) with its own source schema. The graph's level, depth and
// filters live in this browser context's localStorage; the focus lives in the address.

const drawn = (page: import("@playwright/test").Page) => page.locator(".react-flow[data-drawn-nodes]");
const node = (page: import("@playwright/test").Page, name: RegExp) => page.locator(".react-flow").getByRole("button", { name });

test("the graph shows a database as schemas, tables or columns and narrows to what its filters select", async ({ page, request }) => {
  const shop = await seedShop(request, "graph");
  try {
    await login(page);
    await page.goto("/graph");
    await expect(page.getByRole("heading", { name: "Graph", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });

    const levels = page.getByRole("radiogroup", { name: "Level" });
    // Schemas: this database is one schema.
    await levels.getByText("Schemas", { exact: true }).click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "1");
    await expect(node(page, new RegExp(`^${shop.schema}\\b`))).toBeVisible();

    // Tables: the six tables, each named, with the view marked as such.
    await levels.getByText("Tables", { exact: true }).click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "6");
    await expect(node(page, /^orders\b/)).toBeVisible();
    await expect(node(page, /^order_totals\b.*View/)).toBeVisible();

    // Columns are drawn around a focus only: a whole database's columns are too many to draw.
    await expect(page.getByRole("radio", { name: "Columns" })).toBeDisabled();

    // The filters reach the graph: a table type leaves only the view's columns.
    await levels.getByText("Tables", { exact: true }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Table type", exact: true }), "View");
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "1");
    await expect(node(page, /^order_totals\b/)).toBeVisible();

    // The level survives a reload, as do the filters.
    await page.reload();
    await expect(page.getByRole("radio", { name: "Tables" })).toBeChecked();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "1");
    await page.getByRole("button", { name: "Clear filters" }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "6");
  } finally {
    await shop.cleanup();
  }
});

test("the graph focuses on a table and its neighbourhood, deepens it and follows a node to its page", async ({ page, request }) => {
  const shop = await seedShop(request, "graphfocus");
  try {
    const orders = await tableOf(request, shop, "orders");
    await login(page);
    await page.goto(`/graph?focusId=${orders.id}`);
    await expect(page.getByText("Focus: orders", { exact: true })).toBeVisible();
    await expect(page.getByText("Filters do not apply while the graph is focused.")).toBeHidden();

    // Depth one: orders and what it is linked to directly (customers, order_items, payments, and the view over it).
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "5");
    await expect(node(page, /^orders\b/)).toContainText("Focus");
    await expect(node(page, /^products\b/)).toHaveCount(0);

    // Depth two reaches products, one step further.
    await pickOption(page, page.getByRole("combobox", { name: "Depth of the neighbourhood" }), "Depth 2");
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "6");
    await expect(node(page, /^products\b/)).toBeVisible();

    // A node opens its details; focusing there moves the focus (and the address) to it.
    await node(page, /^customers\b/).click();
    const details = page.getByRole("region", { name: "Details of customers" });
    await expect(details).toBeVisible();
    await details.getByRole("button", { name: "Focus here" }).click();
    await expect(page.getByText("Focus: customers", { exact: true })).toBeVisible();
    const customersId = String((await tableOf(request, shop, "customers")).id);
    await expect(page).toHaveURL((url) => url.pathname === "/graph" && url.searchParams.get("focusId") === customersId);

    // The same node, opened, leads to the table's page.
    await node(page, /^customers\b/).click();
    await page.getByRole("region", { name: "Details of customers" }).getByRole("link", { name: "Open" }).click();
    await expect(page.getByRole("heading", { name: "customers", exact: true })).toBeVisible();
    await expect(page).toHaveURL(/\/assets\/\d+$/);

    // And the page leads back: "Show in graph" focuses it, clearing the chip drops the focus.
    await page.getByRole("link", { name: "Show in graph" }).click();
    await expect(page.getByText("Focus: customers", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Clear focus" }).click();
    await expect(page.getByText(/^Focus: /)).toHaveCount(0);
    await expect(page).toHaveURL((url) => url.pathname === "/graph" && !url.searchParams.has("focusId"));

    // A database can be the focus too, on the levels that fit it; a column on every level.
    await page.goto(`/graph?focusId=${shop.assetId}`);
    await expect(page.getByText(`Focus: ${shop.name}`, { exact: true })).toBeVisible();
    await expect(page.getByRole("radio", { name: "Columns" })).toBeDisabled();
    await expect(page.getByRole("radio", { name: "Schemas" })).toBeEnabled();
    await page.getByRole("radiogroup", { name: "Level" }).getByText("Tables", { exact: true }).click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "6");

    const customerId = await columnOf(request, shop, "orders", "customer_id");
    await page.goto(`/graph?focusId=${customerId.id}`);
    await expect(page.getByText("Focus: customer_id", { exact: true })).toBeVisible();
    for (const level of ["Schemas", "Tables", "Columns"]) {
      await expect(page.getByRole("radio", { name: level })).toBeEnabled();
    }
    await page.getByRole("radiogroup", { name: "Level" }).getByText("Columns", { exact: true }).click();
    await expect(node(page, /^customer_id\b/).first()).toContainText("Focus");
  } finally {
    await shop.cleanup();
  }
});
