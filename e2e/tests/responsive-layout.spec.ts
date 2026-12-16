import type { Page } from "@playwright/test";
import { createClient, mcpCall, revokeClient, seedShop, withOwnApi } from "./catalog";
import { expect, login, openFilters, openSuggestionsOf, test, uniqueText, waitForApi } from "./helpers";

async function expectContainedPage(page: Page) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
}

const REGISTRIES = [
  { path: "/classifications", title: "Classifications", api: "/classifications" },
  { path: "/users", title: "Users", api: "/users" },
];

test("data lists fill the desktop canvas and contain scrolling on narrow screens", async ({ page }) => {
  await login(page);
  await page.setViewportSize({ width: 1920, height: 1080 });
  for (const screen of REGISTRIES) {
    const loaded = waitForApi(page, { method: "GET", path: `/api/v1${screen.api}` });
    await page.goto(screen.path);
    expect((await loaded).status()).toBe(200);
    await expect(page.getByRole("heading", { name: screen.title, exact: true })).toBeVisible();
    await expect(page.getByRole("table").first()).toBeVisible();
    // The main canvas excludes the sidebar and its own padding. A global overflow:hidden
    // workaround would not satisfy this width assertion or the row-action check below.
    await expect
      .poll(() =>
        page.getByRole("table").first().evaluate((table) => {
          const main = document.querySelector("main")!;
          const style = getComputedStyle(main);
          const available = main.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
          return Math.abs(table.getBoundingClientRect().width - available);
        }),
      )
      .toBeLessThanOrEqual(2);
    await page.setViewportSize({ width: 390, height: 844 });
    await expectContainedPage(page);
    // Every row ends in an Edit button or an Operations kebab that must stay reachable.
    const action = page.getByRole("table").first().getByRole("button", { name: /^(Edit |Operations for )/ }).first();
    await action.scrollIntoViewIfNeeded();
    await expect(action).toBeInViewport();
    await expectContainedPage(page);
    await page.setViewportSize({ width: 1920, height: 1080 });
  }
  // Feature flags are switches in the rows, with no action button to reach.
  await page.setViewportSize({ width: 390, height: 844 });
  const flags = waitForApi(page, { method: "GET", path: "/api/v1/users" });
  await page.goto("/feature-flags");
  expect((await flags).status()).toBe(200);
  await expect(page.getByRole("heading", { name: "Feature flags", exact: true })).toBeVisible();
  await expect(page.getByRole("table").first()).toBeVisible();
  await expectContainedPage(page);
  await page.goto("/changelog");
  await expect(page.getByRole("heading", { name: "Changelog", exact: true })).toBeVisible();
  await expectContainedPage(page);
});

test("populated catalog lists, the explorer tree, the graph and the query editor remain usable on mobile", async ({ page, request }) => {
  const shop = await seedShop(request, "layout");
  try {
    await login(page);
    await page.setViewportSize({ width: 390, height: 844 });

    // The Databases list: the row's operations are one tap away and no text spills out of its cell.
    await page.goto("/databases");
    await openFilters(page);
    await page.getByLabel("Name", { exact: true }).fill(shop.name);
    const row = page.getByRole("row").filter({ has: page.getByRole("link", { name: shop.name, exact: true }) });
    await expect(row).toBeVisible();
    for (const cells of [page.getByRole("columnheader"), row.getByRole("cell")]) {
      await expect
        .poll(() =>
          cells.evaluateAll((elements) =>
            elements
              .filter((cell) => cell.scrollWidth > cell.clientWidth + 1)
              .map((cell) => ({ text: cell.textContent, width: cell.clientWidth, contentWidth: cell.scrollWidth })),
          ),
        )
        .toEqual([]);
    }
    const operations = row.getByRole("button", { name: `Operations for ${shop.name}`, exact: true });
    await operations.scrollIntoViewIfNeeded();
    await expect(operations).toBeInViewport();
    await expectContainedPage(page);

    // The Tables and Columns lists scroll inside themselves.
    for (const [path, title] of [["/tables", "Tables"], ["/columns", "Columns"]] as const) {
      await page.goto(path);
      await expect(page.getByRole("heading", { name: title, exact: true })).toBeVisible();
      await expect(page.getByRole("table", { name: title }).getByRole("row").nth(1)).toBeVisible();
      await expectContainedPage(page);
    }

    // The explorer opens a database one level at a time.
    await page.goto("/explorer");
    await expect(page.getByRole("heading", { name: "Explorer", exact: true })).toBeVisible();
    await page.getByRole("textbox", { name: "Search the catalog" }).fill(shop.name);
    await expect(page.getByRole("list", { name: "Matches" })).toBeVisible();
    await expectContainedPage(page);

    // The graph and the query editor keep their controls in reach.
    await page.goto("/graph");
    await expect(page.getByRole("heading", { name: "Graph", exact: true })).toBeVisible();
    await expectContainedPage(page);
    await page.goto("/query");
    await expect(page.getByRole("heading", { name: "Query", exact: true })).toBeVisible();
    const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
    await editor.fill("MATCH (t:Table) RETURN t");
    await expect.poll(() => editor.evaluate((element) => element.getBoundingClientRect().width)).toBeGreaterThan(240);
    const run = page.getByRole("button", { name: "Run", exact: true });
    await expect(run).toBeEnabled();
    await expect(run).toBeInViewport();
    await expectContainedPage(page);
  } finally {
    // Reserve cleanup time even when a browser assertion has exhausted the journey budget.
    test.setTimeout(test.info().timeout + 15_000);
    await shop.cleanup();
  }
});

test("the suggestions can be read and decided on a phone without scrolling sideways", async ({ page, request }) => {
  const shop = await seedShop(request, "layout-suggest");
  const agent = uniqueText("e2e-layout-agent");
  const writer = await createClient(request, shop.token, agent, "write");
  try {
    const where = `${shop.name}.${shop.schema}.customers`;
    // A long text with long words in it, a classification, and a link: the three shapes a row can have.
    const proposed = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        {
          path: `${where}.full_name`,
          description: `The whole name of the person, as typed in the registration form (${"unbroken".repeat(12)}), kept for the invoice and never shown to other customers.`,
          addClassifications: ["gdpr-personal"],
        },
        { path: `${where}.country`, description: "The country the customer lives in" },
      ],
    });
    expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 3 });
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [{ kind: "DERIVED_FROM", source: `${where}.country`, target: `${where}.external_id`, transformation: "COPY", note: "the same code, renamed" }],
    });
    expect(linked.data).toMatchObject({ mode: "suggested", suggested: 1 });

    await login(page);
    await page.setViewportSize({ width: 390, height: 844 });
    const table = await openSuggestionsOf(page, shop);
    await expect(table.getByRole("checkbox", { name: "Select all 4 for customers", exact: true })).toBeVisible();
    await expectContainedPage(page);

    // Every row's decisions are in its first cell: in reach without moving the table.
    for (const name of [
      "Approve: Set the description, customers.full_name",
      "Reject: Add the classification, customers.full_name",
      "Approve: Add a link, customers.country",
    ]) {
      const button = table.getByRole("button", { name, exact: true });
      await button.scrollIntoViewIfNeeded();
      await expect(button).toBeInViewport();
    }
    await expectContainedPage(page);

    // Ticking the table brings the bar, which stays in view; approving all of it tells what was done, still inside the screen.
    await table.getByRole("checkbox", { name: "Select all 4 for customers", exact: true }).check();
    const bar = page.getByRole("region", { name: "Decide on the selected suggestions" });
    await expect(bar).toBeInViewport();
    await expectContainedPage(page);
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      bar.getByRole("button", { name: "Approve 4", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    const report = page.getByRole("group", { name: "What the decision did" });
    await expect(report).toContainText("4 suggestions approved.");
    await expect(report).toBeInViewport();
    await expectContainedPage(page);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    // Reserve cleanup time even when a browser assertion has exhausted the journey budget.
    test.setTimeout(test.info().timeout + 15_000);
    await shop.cleanup();
  }
});
