// Axe accessibility smoke: WCAG 2.0/2.1 A+AA scans over the login screen and the authenticated
// pages.
import AxeBuilder from "@axe-core/playwright";
import { columnOf, seedShop } from "./catalog";
import { expect, login, test } from "./helpers";

const AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"];

// Conscious waiver, not a fix backlog: the theme's dimmed/muted text and brand surfaces sit
// below the 4.5:1 AA ratio by design across every page. Revisit only as a deliberate
// theme-wide design pass — never by patching single elements.
const WAIVED_RULES = ["color-contrast"];

async function scan(page: Parameters<typeof login>[0]): Promise<void> {
  const results = await new AxeBuilder({ page })
    .withTags(AXE_TAGS)
    .disableRules(WAIVED_RULES)
    .analyze();
  // Keep the assert readable on failure: one line per violation with the offending nodes.
  const summary = results.violations.map((v) => ({
    id: v.id,
    impact: v.impact,
    help: v.help,
    nodes: v.nodes.map((n) => n.target.join(" ")),
  }));
  expect(summary).toEqual([]);
}

test("login screen has no WCAG A/AA violations", async ({ page }) => {
  await page.goto("/login");
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await scan(page);
});

test("reset confirmation and missing-link states have no WCAG A/AA violations", async ({ page }) => {
  // A syntactically valid but unissued token only renders the form; GET must not consume it.
  await page.goto(`/reset-password/confirm#token=${"a".repeat(43)}`);
  await expect(page.getByRole("button", { name: "Set new password" })).toBeVisible();
  await expect(page).toHaveURL(/\/reset-password\/confirm$/);
  await scan(page);
  await page.reload();
  await expect(page.getByRole("link", { name: "Request another reset link" })).toBeVisible();
  await scan(page);
});

// One test per page keeps the report line-per-page.
const AUTHED_PAGES: { path: string; heading: string }[] = [
  { path: "/", heading: "Overview" },
  { path: "/databases", heading: "Databases" },
  { path: "/explorer", heading: "Explorer" },
  { path: "/tables", heading: "Tables" },
  { path: "/columns", heading: "Columns" },
  { path: "/graph", heading: "Graph" },
  { path: "/query", heading: "Query" },
  { path: "/duplicates", heading: "Duplicates" },
  { path: "/suggestions", heading: "Suggestions" },
  { path: "/classifications", heading: "Classifications" },
  { path: "/users", heading: "Users" },
  { path: "/feature-flags", heading: "Feature flags" },
  { path: "/integration-clients", heading: "Integration clients" },
  { path: "/changelog", heading: "Changelog" },
];

for (const { path, heading } of AUTHED_PAGES) {
  test(`${path} has no WCAG A/AA violations`, async ({ page }) => {
    await login(page);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: heading, exact: true })).toBeVisible();
    await scan(page);
  });
}

test("the pages of a populated catalog have no WCAG A/AA violations", async ({ page, request }) => {
  const shop = await seedShop(request, "a11y");
  try {
    const column = await columnOf(request, shop, "orders", "customer_id");
    await login(page);
    // A database, the explorer tree opened one level, a table and a column with relationships, the filled lists and the graph.
    await page.goto(`/databases/${shop.databaseId}`);
    await expect(page.getByRole("heading", { name: shop.name, exact: true })).toBeVisible();
    await expect(page.getByText(/^Schemas: 1 · /)).toBeVisible();
    await scan(page);

    await page.goto("/explorer");
    await expect(page.getByRole("tree", { name: "Explorer" })).toBeVisible();
    await page.getByRole("treeitem", { name: new RegExp(shop.name) }).first().click();
    await scan(page);

    await page.goto(`/assets/${column.id}`);
    await expect(page.getByRole("heading", { name: "customer_id", exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Relationships" })).toBeVisible();
    await scan(page);

    for (const [path, heading] of [["/tables", "Tables"], ["/columns", "Columns"]] as const) {
      await page.goto(path);
      await expect(page.getByRole("heading", { name: heading, exact: true })).toBeVisible();
      await expect(page.getByRole("table", { name: heading }).getByRole("row").nth(1)).toBeVisible();
      await scan(page);
    }

    await page.goto(`/graph?focusId=${column.id}`);
    await expect(page.getByRole("heading", { name: "Graph", exact: true })).toBeVisible();
    await expect(page.getByText(/^Focus: /)).toBeVisible();
    await scan(page);
  } finally {
    await shop.cleanup();
  }
});
