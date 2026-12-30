import type { APIRequestContext, Page } from "@playwright/test";
import { annotate, apiLogin, bearer, classificationByKey, columnOf, createClient, createOwner, deleteOwner, mcpCall, revokeClient, type Seeded, seedShop, tableOf, withOwnApi } from "./catalog";
import { expect, expectNoAccessibilityViolations, login, openFilters, openSuggestionsOf, test, uniqueText, waitForApi, writeQuery } from "./helpers";

async function expectContainedPage(page: Page) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
}

const REGISTRIES = [
  { path: "/classifications", title: "Classifications", api: "/classifications" },
  { path: "/owners", title: "Owners", api: "/owners" },
  { path: "/users", title: "Users", api: "/users" },
];

test("data lists fill the desktop canvas and contain scrolling on narrow screens", async ({ page, request }) => {
  // The owners list has no seeded rows: a throwaway owner gives it one.
  const stamp = Date.now().toString(36);
  const owner = await createOwner(request, await apiLogin(request), { key: `e2e-layout-owner-${stamp}`, name: `E2E layout owner ${stamp}` });
  try {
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
  } finally {
    await deleteOwner(owner.id);
  }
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
    await writeQuery(page, editor, "MATCH (t:Table) RETURN t");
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

/** Every page a signed-in person can open, with something on it where the database [shop] gives it. */
async function pagesOf(request: APIRequestContext, shop: Seeded, userId: number): Promise<string[]> {
  const table = await tableOf(request, shop, "orders");
  const column = await columnOf(request, shop, "orders", "customer_id");
  // The page Toadie opens, for an entity with a slash in its identifier (so the address carries %2F) that the table is the same as.
  const identifier = `team/${shop.name}`;
  const said = await request.post(`/api/v1/assets/${table.id}/toadie-references`, {
    headers: bearer(shop.token),
    data: { kind: "SAME", blueprint: "resource", identifier },
  });
  expect(said.status(), "a reference for the page of Toadie's entity").toBe(201);
  return [
    `/toadie/resource/${encodeURIComponent(identifier)}`, "/", "/databases", `/databases/${shop.databaseId}`, `/assets/${shop.assetId}`, `/assets/${table.id}`, `/assets/${column.id}`, "/explorer",
    "/tables", "/columns", "/duplicates", "/suggestions", `/graph?focusId=${table.id}`, `/lineage?focusId=${table.id}`, `/lineage?focusId=${table.id}&colorBy=owner`, `/lineage?view=paths&fromId=${table.id}`, `/results-to-check?databaseId=${shop.databaseId}`, `/owner-questions?databaseId=${shop.databaseId}`, "/query", "/classifications", "/owners", "/users", "/users/new",
    `/users/${userId}/edit`, `/users/${userId}/features`, "/feature-flags", "/integration-clients", "/settings", "/change-password", "/changelog", "/nowhere",
  ];
}

/** Opens [path] on a phone and waits for what it loads. */
async function openOnPhone(page: Page, path: string) {
  await page.goto(path);
  await expect(page.getByRole("main").getByRole("heading").first()).toBeVisible();
  await expect(page.getByRole("main").locator(".mantine-Loader-root, .mantine-Skeleton-root")).toHaveCount(0);
}

/** The page is no wider than the phone, and no badge in a table lost a part of its words. */
async function expectNothingCut(page: Page, path: string) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth), path).toBeLessThanOrEqual(1);
  const cut = await page
    .locator("main table .mantine-Badge-label")
    .evaluateAll((labels) => labels.filter((label) => label.scrollWidth > label.clientWidth + 1).map((label) => label.textContent));
  expect(cut, path).toEqual([]);
}

/** Walks every page of the app at phone width as a person whose language is [language]. */
async function walkOnPhone(
  page: Page,
  request: APIRequestContext,
  { language, overview }: { language: "en" | "pl"; overview: string },
) {
  test.setTimeout(150_000);
  const shop = await seedShop(request, `phone-${language}`);
  // A person of its own: the seeded accounts stay English.
  const name = uniqueText(`E2E Phone ${language}`);
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  const password = "e2e-Phone-Passw0rd";
  let userId: number | undefined;
  try {
    const created = await request.post("/api/v1/users", { headers: bearer(shop.token), data: { name, email, password, roles: ["ADMIN"], language } });
    expect(created.status(), "create the user").toBe(201);
    const id = ((await created.json()) as { id: number }).id;
    userId = id;
    const sensitive = await classificationByKey(request, shop.token, "pci-dss-sensitive");
    await annotate(request, shop.token, await columnOf(request, shop, "orders", "customer_id"), { classificationIds: [sensitive.id] });

    // The sign-in form is in the language of the browser, which is English; what comes after it in the person's own.
    await page.goto("/login");
    await page.getByRole("textbox", { name: "Email" }).fill(email);
    await page.getByRole("textbox", { name: "Password" }).fill(password);
    await page.getByRole("button", { name: "Sign in", exact: true }).click();
    await expect(page.getByRole("heading", { name: overview, exact: true })).toBeVisible();

    await page.setViewportSize({ width: 390, height: 844 });
    for (const path of await pagesOf(request, shop, id)) {
      await openOnPhone(page, path);
      // The one column that lacks the classification with the longest name, so that the row and its badge are what is measured.
      if (path.startsWith("/results-to-check")) await expect(page.getByRole("main").locator("table tbody tr"), path).toHaveCount(1);
      await expectNothingCut(page, path);
      await expectNoAccessibilityViolations(page, { include: ["body"] });
    }

    // The button of the menu that the phone hides says whether it is open, and leads somewhere.
    const burger = page.getByRole("button", { name: "Menu", exact: true });
    await expect(burger).toHaveAttribute("aria-expanded", "false");
    const link = page.getByRole("link", { name: overview, exact: true });
    await expect(link, "the closed menu is out of the keyboard's way").toBeHidden();
    await burger.click();
    await link.click();
    await expect(page.getByRole("heading", { name: overview, exact: true })).toBeVisible();
    await expect(burger).toHaveAttribute("aria-expanded", "false");
    await expect(link).toBeHidden();
  } finally {
    await shop.cleanup();
    if (userId !== undefined) {
      await withOwnApi(async (api, token) => {
        await api.delete(`/api/v1/users/${userId}`, { headers: bearer(token) });
      });
    }
  }
}

test("every page fits a phone and has no WCAG A/AA violations there, in English", async ({ page, request }) => {
  await walkOnPhone(page, request, { language: "en", overview: "Overview" });
});

test("every page fits a phone and has no WCAG A/AA violations there, in Polish", async ({ page, request }) => {
  await walkOnPhone(page, request, { language: "pl", overview: "Przegląd" });
});
