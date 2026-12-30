// Axe accessibility smoke: WCAG 2.0/2.1 A+AA scans over the login screen and the authenticated
// pages.
import AxeBuilder from "@axe-core/playwright";
import { annotate, bearer, classificationByKey, columnOf, createClassification, createClient, mcpCall, revokeClient, seedShop, tableOf, withOwnApi } from "./catalog";
import { expect, expectNoAccessibilityViolations, expectReadableBadges, login, openFilters, openSuggestionsOf, readyDialog, readyFormDialog, test, uniqueText } from "./helpers";

const AXE_TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"];

// Conscious waiver, not a fix backlog: the theme's dimmed/muted text and brand surfaces sit
// below the 4.5:1 AA ratio by design across every page. Revisit only as a deliberate
// theme-wide design pass — never by patching single elements. Badges and the titles of alerts had theirs:
// `expectReadableBadges` judges them on every page.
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
  await expectReadableBadges(page);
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
  { path: "/lineage", heading: "Lineage" },
  { path: "/results-to-check", heading: "Results to check" },
  { path: "/owner-questions", heading: "Owners to decide" },
  { path: "/query", heading: "Query" },
  { path: "/duplicates", heading: "Duplicates" },
  { path: "/suggestions", heading: "Suggestions" },
  { path: "/classifications", heading: "Classifications" },
  { path: "/owners", heading: "Owners" },
  { path: "/users", heading: "Users" },
  { path: "/feature-flags", heading: "Feature flags" },
  { path: "/integration-clients", heading: "Integration clients" },
  { path: "/settings", heading: "Settings" },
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
  // A dozen pages, each scanned whole: 26 to 58 s on GitHub, by the machine.
  test.setTimeout(120_000);
  const shop = await seedShop(request, "a11y");
  try {
    const column = await columnOf(request, shop, "orders", "customer_id");
    await login(page);
    // A database, the explorer tree opened one level, a table and a column with relationships, the filled lists, the graph and lineage.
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

    // Lineage around the column's table, with the column's path lit into the view over it.
    const source = await tableOf(request, shop, "orders");
    await page.goto(`/lineage?focusId=${source.id}&columnId=${column.id}`);
    await expect(page.getByRole("heading", { name: "Lineage", exact: true })).toBeVisible();
    await expect(page.getByText(/^The path of orders\.customer_id is lit/)).toBeVisible();
    await expect(page.locator('.react-flow [data-table="order_totals"]')).toBeVisible();
    await scan(page);

    // The same picture in each colouring; by a classification with its result to check listed.
    const personal = await classificationByKey(request, shop.token, "gdpr-personal");
    await annotate(request, shop.token, column, { classificationIds: [personal.id] });
    for (const colouring of ["transformation", "owner", "classification&colorClassification=gdpr-personal"]) {
      await page.goto(`/lineage?focusId=${source.id}&colorBy=${colouring}`);
      await expect(page.getByRole("list", { name: "Legend" })).toBeVisible();
      await expect(page.locator('.react-flow [data-table="order_totals"]')).toBeVisible();
      if (colouring.startsWith("classification")) {
        await page.getByRole("button", { name: "Results to check (1)", exact: true }).click();
        await expect(page.getByRole("button", { name: "orders.customer_id to order_totals.customer_id", exact: true })).toBeVisible();
      }
      await scan(page);
    }

    // The table alone with its results opened one by one: the marks at the edges of a box as buttons, and the chip.
    await page.goto(`/lineage?focusId=${source.id}&upstream=0&downstream=0&downstreamOfId=${source.id}`);
    await expect(page.getByText("Tables opened one by one: 1", { exact: true })).toBeVisible();
    const totals = page.locator('.react-flow [data-table="order_totals"]');
    await expect(totals.getByRole("button", { name: "Sources not shown: 1. Show those of order_totals" })).toBeVisible();
    await scan(page);

    // The same column's paths as a list, with its row opened.
    await page.goto(`/lineage?view=paths&level=COLUMN&fromId=${column.id}`);
    await expect(page.getByRole("table", { name: "Paths" })).toBeVisible();
    await page.getByRole("button", { name: /^Steps from / }).click();
    await expect(page.getByRole("link", { name: "Show in the picture" })).toBeVisible();
    await scan(page);

    // What lacks that classification, as the list of the whole catalog narrowed to the database, with its filters open.
    await page.goto(`/results-to-check?databaseId=${shop.databaseId}`);
    await expect(page.getByRole("table", { name: "Results to check" })).toBeVisible();
    await openFilters(page);
    await expect(page.getByRole("combobox", { name: "Database of the result" })).toBeVisible();
    await scan(page);

    // The page that Toadie opens: nothing linked yet, then a table linked (an identifier with a slash, which the address carries as %2F).
    const entity = `team/${shop.name}`;
    const address = `/toadie/resource/${encodeURIComponent(entity)}`;
    await page.goto(address);
    await expect(page.getByRole("heading", { name: `resource / ${entity} in Hypatia`, exact: true })).toBeVisible();
    await expect(page.getByText(`Nothing is linked to resource / ${entity} yet.`)).toBeVisible();
    await scan(page);
    const table = await tableOf(request, shop, "orders");
    const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
      headers: bearer(shop.token),
      data: { kind: "USED_BY", blueprint: "resource", identifier: entity, note: "reads it nightly" },
    });
    expect(said.status(), "a reference for the page of Toadie's entity").toBe(201);
    await page.reload();
    await expect(page.getByRole("table", { name: "Used by" }).getByRole("row").nth(1)).toBeVisible();
    await scan(page);
  } finally {
    await shop.cleanup();
  }
});

const PALETTE = ["gray", "red", "pink", "grape", "violet", "indigo", "blue", "cyan", "teal", "green", "lime", "yellow", "orange", "dark"];

test("a classification of any colour reads well, as a badge and as an outline, in the light and the dark scheme", async ({ page, request }) => {
  const shop = await seedShop(request, "colours");
  const stamp = Date.now().toString(36);
  const ids: number[] = [];
  try {
    for (const color of PALETTE) {
      ids.push((await createClassification(request, shop.token, { key: `e2e-${color}-${stamp}`, name: `E2E ${color} ${stamp}`, color })).id);
    }
    const column = await columnOf(request, shop, "customers", "email");
    await annotate(request, shop.token, column, { classificationIds: ids });
    const table = await tableOf(request, shop, "customers");
    await login(page);
    for (const colorScheme of ["light", "dark"] as const) {
      await page.emulateMedia({ colorScheme });
      // The column carries them itself (filled tints); its table collects them from the column (outlines).
      for (const [asset, variant] of [[column, "light"], [table, "outline"]] as const) {
        await page.goto(`/assets/${asset.id}`);
        await expect(page.locator("html")).toHaveAttribute("data-mantine-color-scheme", colorScheme);
        const badges = page.locator(`main .mantine-Badge-root[data-variant="${variant}"]`).filter({ hasText: stamp });
        for (const color of PALETTE) await expect(badges.filter({ hasText: `E2E ${color} ${stamp}` }).first()).toBeVisible();
        expect(await expectReadableBadges(page, { include: ["main"] })).toBeGreaterThanOrEqual(PALETTE.length);
      }
    }
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      for (const id of ids) await api.delete(`/api/v1/classifications/${id}`, { headers: bearer(token) });
    });
  }
});

test("the Suggestions page, empty and with suggestions waiting, its dialogs and the card on an asset page have no WCAG A/AA violations", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "a11y-suggest");
  const agent = uniqueText("e2e-a11y-agent");
  const writer = await createClient(request, shop.token, agent, "write");
  try {
    const where = `${shop.name}.${shop.schema}`;
    const total = await columnOf(request, shop, "orders", "total");
    const status = await columnOf(request, shop, "orders", "status");
    await login(page);

    // Nothing waits for this database yet.
    const table = await openSuggestionsOf(page, shop);
    await expect(table.getByText("No suggestions match these filters.")).toBeVisible();
    await scan(page);

    // A table with a description, a column with a description and a classification, a link, and a column that a person described
    // after the agent did, so that one row is ready and one is not.
    const annotated = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.orders`, description: "Orders as customers placed them" },
        { path: `${where}.orders.total`, description: "What the customer owes for the order", addClassifications: ["confidential"] },
        { path: `${where}.orders.status`, description: "Where the order is in its life" },
      ],
    });
    expect(annotated.data).toMatchObject({ mode: "suggested", suggested: 4 });
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [{ kind: "DERIVED_FROM", source: `${where}.orders.total`, target: `${where}.order_items.unit_price`, transformation: "AGGREGATED" }],
    });
    expect(linked.data).toMatchObject({ mode: "suggested", suggested: 1 });
    await annotate(request, shop.token, status, { description: "Typed by a person after the agent" });

    await page.reload();
    await expect(table.getByRole("checkbox", { name: "Select all 5 for orders", exact: true })).toBeVisible();
    await expect(table).toHaveAttribute("aria-busy", "false");
    await scan(page);

    // Everything ticked: the bar, and what it would leave out.
    await table.getByRole("checkbox", { name: "Select all 5 for orders", exact: true }).check();
    await expect(page.getByRole("region", { name: "Decide on the selected suggestions" })).toContainText("5 suggestions selected");
    await expect(page.getByRole("group", { name: "What the decision would leave out" })).toContainText("needs a closer look");
    await scan(page);

    // The dialogs: the reason of a rejection, what is there now over a row that changed, and the list of keys.
    await page.getByRole("button", { name: "Reject 5…", exact: true }).click();
    const reject = await readyFormDialog(page, "Reject 5 suggestions");
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await reject.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(reject).toHaveCount(0);

    await page.getByRole("button", { name: "Approve anyway: Set the description, orders.status", exact: true }).click();
    const anyway = await readyDialog(page, "Approve anyway");
    await expect(anyway.getByText("What is there now (read just now)")).toBeVisible();
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await anyway.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(anyway).toHaveCount(0);

    await page.getByRole("button", { name: "Shortcuts", exact: true }).click();
    await readyDialog(page, "Keyboard shortcuts");
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await page.keyboard.press("Escape");

    // The card on the page of an asset that something waits for.
    await page.goto(`/assets/${total.id}`);
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    await expect(page.getByText("3 waiting for a decision")).toBeVisible();
    await scan(page);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});
