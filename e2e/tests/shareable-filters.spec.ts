import { BASE_URL } from "../playwright.config";
import { seedShop } from "./catalog";
import { accountMenu, createUserViaUi, deleteUserRow, expect, login, openFilters, pickOption, signOut, test } from "./helpers";

// Owns: one throwaway database (e2e-shared-filters-…) with its own source schema and one throwaway user, deleted in `finally`.
// Both browser contexts are this journey's own: the second one is the other person's browser, with filters it remembers.

// The copied address is read back from the clipboard of the first browser.
test.use({ permissions: ["clipboard-read", "clipboard-write"] });

test("a filtered Columns view is copied, opened by another person after signing in, and their own filters are still theirs", async ({ page, browser, request }) => {
  const shop = await seedShop(request, "shared-filters");
  let other: { name: string; email: string; password: string } | undefined;
  const otherContext = await browser.newContext({ baseURL: BASE_URL });
  try {
    await login(page);
    other = await createUserViaUi(page, "E2E Link Reader");

    // The first person narrows the Columns list; the address follows the filters.
    await page.goto("/columns");
    await expect(page.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await page.getByRole("textbox", { name: "Data type", exact: true }).fill("numeric");
    const columns = page.getByRole("table", { name: "Columns" });
    // order_items.unit_price, orders.total, payments.amount, products.price and order_totals.items_total.
    await expect(columns.getByRole("row")).toHaveCount(1 + 5);
    await expect(page).toHaveURL((url) => url.searchParams.get("databaseId") === String(shop.databaseId) && url.searchParams.get("dataType") === "numeric");

    // Copy link puts the absolute address of what is applied on the clipboard, and says so.
    await page.getByRole("button", { name: "Copy link" }).click();
    await expect(page.getByText("Link copied", { exact: true })).toBeVisible();
    const link = await page.evaluate(() => navigator.clipboard.readText());
    const copied = new URL(link);
    expect(copied.origin).toBe(new URL(BASE_URL).origin);
    expect(copied.pathname).toBe("/columns");
    expect(copied.searchParams.get("databaseId")).toBe(String(shop.databaseId));
    expect(copied.searchParams.get("dataType")).toBe("numeric");
    // It says the sort order too, even the default one, so that it shows the same list to somebody who remembers another order. The
    // page number and the size are not in it, nor is anything that was only typed.
    expect(copied.searchParams.get("sort")).toBe("path");
    expect([...copied.searchParams.keys()].sort()).toEqual(["dataType", "databaseId", "sort"]);

    // The other person has filters of their own on that page, and leaves.
    const second = await otherContext.newPage();
    await login(second, other.email, other.password);
    await second.goto("/columns");
    await expect(second.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await openFilters(second);
    await second.getByRole("textbox", { name: "Data type", exact: true }).fill("text");
    await expect(second).toHaveURL((url) => url.searchParams.get("dataType") === "text");
    await signOut(second);

    // They open the link signed out: the guard sends them to sign in, and the same address is what opens afterwards.
    await second.goto(link);
    await expect(second.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await second.getByRole("textbox", { name: "Email" }).fill(other.email);
    await second.getByRole("textbox", { name: "Password" }).fill(other.password);
    await second.getByRole("button", { name: "Sign in", exact: true }).click();
    await expect(accountMenu(second)).toBeVisible({ timeout: 15_000 });
    await expect(second).toHaveURL((url) => url.pathname === "/columns" && url.searchParams.get("dataType") === "numeric");
    await expect(second.getByRole("table", { name: "Columns" }).getByRole("row")).toHaveCount(1 + 5);
    await openFilters(second);
    await expect(second.getByRole("textbox", { name: "Data type", exact: true })).toHaveValue("numeric");
    await expect(second.getByRole("combobox", { name: "Database", exact: true })).toHaveValue(shop.name);

    // Opening the link did not touch what they remember.
    expect(await second.evaluate(() => localStorage.getItem("hypatia.viewSettings.columns.filter.dataType"))).toBe('"text"');
    expect(await second.evaluate(() => localStorage.getItem("hypatia.viewSettings.columns.filter.databaseId"))).not.toBe(String(shop.databaseId));

    // Leaving the page and coming back by the menu shows their own filters again, as always.
    await second.getByRole("link", { name: "Tables", exact: true }).click();
    await expect(second.getByRole("heading", { name: "Tables", exact: true })).toBeVisible();
    await second.getByRole("link", { name: "Columns", exact: true }).click();
    await expect(second.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await expect(second).toHaveURL((url) => url.pathname === "/columns" && url.searchParams.get("dataType") === "text");
    await expect(second.getByRole("textbox", { name: "Data type", exact: true })).toHaveValue("text");
  } finally {
    await otherContext.close();
    if (other) await deleteUserRow(page, other.name);
    await shop.cleanup();
  }
});
