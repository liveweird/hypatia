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
    await expect(page.getByText(/the filters in this panel do not apply/)).toBeHidden();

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

test("the graph hides and shows each kind of link from above the canvas, and keeps only what is linked", async ({ page, request }) => {
  const shop = await seedShop(request, "graphkinds");
  try {
    await login(page);
    await page.goto(`/graph?databaseId=${shop.databaseId}`);
    const lines = (kind: "REFERENCES" | "DERIVED_FROM") => page.locator(`[data-testid^='rf__edge-${kind}:']`);
    const kinds = page.getByRole("group", { name: "Link kinds" });
    const kind = (name: string) => kinds.getByRole("checkbox", { name });
    const asked = () => new URL(page.url()).searchParams.getAll("linkKind");

    // The toggles are there with the filters closed, all on: the shop's four foreign keys and the view's lineage from two tables.
    await expect(page.getByRole("button", { name: /^Filters/ })).toHaveAttribute("aria-expanded", "false");
    for (const name of ["Reference", "Lineage", "Duplicate"]) await expect(kind(name)).toBeChecked();
    await expect(lines("REFERENCES")).toHaveCount(4);
    await expect(lines("DERIVED_FROM")).toHaveCount(2);

    // Lineage off and on again, by pointer.
    await kinds.getByText("Lineage", { exact: true }).click();
    await expect(kind("Lineage")).not.toBeChecked();
    await expect(lines("DERIVED_FROM")).toHaveCount(0);
    await expect(lines("REFERENCES")).toHaveCount(4);
    expect(asked()).toEqual(["REFERENCES", "DUPLICATES"]);
    await kinds.getByText("Lineage", { exact: true }).click();
    await expect(lines("DERIVED_FROM")).toHaveCount(2);
    expect(asked()).toEqual([]);

    // References off by keyboard, then only what is linked: the view and the two tables it is made from.
    await kind("Reference").press("Space");
    await expect(lines("REFERENCES")).toHaveCount(0);
    await expect(lines("DERIVED_FROM")).toHaveCount(2);
    const onlyLinked = page.getByRole("switch", { name: "Only linked" });
    await onlyLinked.click();
    await expect(onlyLinked).toBeChecked();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "3");

    // The last kind on stays on and says so.
    await kinds.getByText("Duplicate", { exact: true }).click();
    await expect(kind("Duplicate")).not.toBeChecked();
    await expect(kind("Lineage")).toHaveAccessibleDescription("At least one kind of link stays on.");
    await kind("Lineage").press("Space");
    await expect(kind("Lineage")).toBeChecked();
    await expect(lines("DERIVED_FROM")).toHaveCount(2);
    expect(asked()).toEqual(["DERIVED_FROM"]);

    // Both are kept over a reload.
    await page.reload();
    await expect(kind("Lineage")).toBeChecked();
    await expect(kind("Reference")).not.toBeChecked();
    await expect(onlyLinked).toBeChecked();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "3");
  } finally {
    await shop.cleanup();
  }
});
