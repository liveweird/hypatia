import type { Locator, Page } from "@playwright/test";
import { apiLogin, bearer, createRegularUser, deleteUser, seedShop } from "./catalog";
import { expect, login, openFilters, pickOption, readyDialog, readyFormDialog, signOut, test, uniqueText, waitForApi } from "./helpers";

// Owns: per test one throwaway database (e2e-saved-filters-…) with its own source schema, and throwaway people who save the
// filters. Everything they save leaves every list with their accounts, which are deleted in `finally`.

const SAVED = "/api/v1/saved-filters";
const picker = (page: Page) => page.getByRole("combobox", { name: "Saved filters", exact: true });
const actions = (page: Page) => page.getByRole("button", { name: "Saved filters: actions", exact: true });
const modified = (page: Page) => page.getByText("Modified", { exact: true });
const dataType = (page: Page) => page.getByRole("textbox", { name: "Data type", exact: true });

async function openColumns(page: Page) {
  await page.goto("/columns");
  await expect(page.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
  await openFilters(page);
}

/** One entry of the menu beside the picker. */
async function act(page: Page, name: string): Promise<void> {
  await actions(page).click();
  const item = page.getByRole("menuitem", { name, exact: true });
  await expect(item).toBeEnabled();
  await item.click();
}

async function answered(page: Page, method: string, path: string, status: number, work: () => Promise<void>) {
  const [response] = await Promise.all([waitForApi(page, { method, path }), work()]);
  expect(response.status(), `${method} ${path}`).toBe(status);
  return response;
}

/** The options as the open list shows them. */
async function offered(page: Page, combobox: Locator): Promise<string[]> {
  await combobox.click();
  await expect(page.getByRole("listbox")).toBeVisible();
  const names = await page.getByRole("option").allInnerTexts();
  await page.keyboard.press("Escape");
  return names;
}

test("filters saved under a name are opened again, shared read-only, and leave what a person remembers alone", async ({ page, request }) => {
  const shop = await seedShop(request, "saved-filters");
  const people: number[] = [];
  const person = async (name: string) => {
    const created = { name: uniqueText(name), ...(await createRegularUser(request, shop.token, uniqueText(name))) };
    people.push(created.id);
    return created;
  };
  try {
    const ann = await person("e2e-saver");
    const bob = await person("e2e-reader");
    const secret = uniqueText("Private");
    const shared = uniqueText("Numbers");

    // Ann narrows the columns and saves that from the keyboard.
    await login(page, ann.email, ann.password);
    await openColumns(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await dataType(page).fill("numeric");
    const rows = page.getByRole("table", { name: "Columns" }).getByRole("row");
    await expect(rows).toHaveCount(1 + 5);
    await actions(page).focus();
    await page.keyboard.press("Enter");
    // The menu itself takes the focus first, a moment after it shows; the arrow pressed earlier would go nowhere.
    await expect(page.getByRole("menu")).toBeFocused();
    await page.keyboard.press("ArrowDown");
    await expect(page.getByRole("menuitem", { name: "Save as new", exact: true })).toBeFocused();
    await page.keyboard.press("Enter");
    await readyFormDialog(page, "Save as new");
    await page.keyboard.insertText(shared);
    const created = await answered(page, "POST", SAVED, 201, () => page.keyboard.press("Enter"));
    const sharedId = ((await created.json()) as { id: number }).id;
    await expect(picker(page)).toHaveValue(shared);
    await expect(actions(page)).toBeFocused();
    await expect(modified(page)).toBeHidden();

    // A change shows as one, and is saved over the old.
    await dataType(page).fill("text");
    await expect(modified(page)).toBeVisible();
    await dataType(page).fill("numeric(");
    await expect(page).toHaveURL((url) => url.searchParams.get("dataType") === "numeric(");
    await answered(page, "PUT", `${SAVED}/${sharedId}`, 204, () => act(page, "Save changes"));
    await expect(modified(page)).toBeHidden();

    // Cleared and loaded anew, the page has none open; the saved ones bring their filters back.
    await page.getByRole("button", { name: "Clear filters", exact: true }).click();
    await expect(dataType(page)).toHaveValue("");
    await openColumns(page);
    await pickOption(page, picker(page), shared);
    await expect(dataType(page)).toHaveValue("numeric(");
    await expect(page.getByRole("combobox", { name: "Database", exact: true })).toHaveValue(shop.name);
    await expect(page).toHaveURL((url) => url.searchParams.get("databaseId") === String(shop.databaseId) && !url.href.includes("saved"));

    // A second one stays private; the first is shared.
    await act(page, "Save as new");
    await (await readyFormDialog(page, "Save as new")).getByRole("textbox", { name: "Name" }).fill(secret);
    const second = await answered(page, "POST", SAVED, 201, () => page.getByRole("dialog").getByRole("button", { name: "Save", exact: true }).click());
    const secretId = ((await second.json()) as { id: number }).id;
    await expect(picker(page)).toHaveValue(secret);
    await pickOption(page, picker(page), shared);
    await act(page, "Rename or share");
    const dialog = await readyFormDialog(page, "Rename or share");
    await expect(dialog.getByRole("textbox", { name: "Name" })).toHaveValue(shared);
    await dialog.getByText("Everyone", { exact: true }).click();
    await answered(page, "PUT", `${SAVED}/${sharedId}`, 204, () => dialog.getByRole("button", { name: "Save", exact: true }).click());
    await signOut(page);

    // Bob, in the same browser, has a filter of his own, and then opens Ann's.
    await login(page, bob.email, bob.password);
    await openColumns(page);
    await dataType(page).fill("uuid");
    await expect(page).toHaveURL((url) => url.searchParams.get("dataType") === "uuid");
    const names = await offered(page, picker(page));
    expect(names.filter((name) => name.includes(shared))).toHaveLength(1);
    expect(names.filter((name) => name.includes(secret))).toEqual([]);
    await picker(page).click();
    await page.getByRole("option", { name: shared }).click();
    await expect(dataType(page)).toHaveValue("numeric(");
    await expect(page.getByText(/^Saved by .*Only they can change it\.$/)).toBeVisible();
    await actions(page).click();
    await expect(page.getByRole("menuitem")).toHaveText(["Save as new"]);
    await page.keyboard.press("Escape");

    // Nothing of it became his own: the menu of the app brings his filter back.
    expect(await page.evaluate(() => localStorage.getItem("hypatia.viewSettings.columns.filter.dataType"))).toBe('"uuid"');
    await page.getByRole("link", { name: "Tables", exact: true }).click();
    await expect(page.getByRole("heading", { name: "Tables", exact: true })).toBeVisible();
    await page.getByRole("link", { name: "Columns", exact: true }).click();
    await expect(dataType(page)).toHaveValue("uuid");
    await expect(picker(page)).toHaveValue("");

    // The server holds to it whatever the page shows.
    const headers = bearer(await apiLogin(request, bob.email, bob.password));
    const data = { name: "taken", visibility: "PUBLIC", view: "COLUMNS", params: [] };
    expect((await request.put(`${SAVED}/${sharedId}`, { headers, data })).status()).toBe(403);
    expect((await request.delete(`${SAVED}/${sharedId}`, { headers })).status()).toBe(403);
    expect((await request.get(`${SAVED}/${secretId}`, { headers })).status()).toBe(404);
    expect((await request.put(`${SAVED}/${secretId}`, { headers, data })).status()).toBe(404);
    expect((await request.delete(`${SAVED}/${secretId}`, { headers })).status()).toBe(404);

    // On a phone both are there, and the page does not scroll sideways.
    await page.setViewportSize({ width: 390, height: 844 });
    await openFilters(page);
    await expect(picker(page)).toBeInViewport();
    await expect(actions(page)).toBeInViewport({ ratio: 1 });
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  } finally {
    for (const id of people) await deleteUser(id);
    await shop.cleanup();
  }
});

test("a saved filter that names a database that is gone opens without it", async ({ page, request }) => {
  const shop = await seedShop(request, "saved-filters-gone");
  let person: { id: number; email: string; password: string } | undefined;
  try {
    person = await createRegularUser(request, shop.token, uniqueText("e2e-saver"));
    const headers = bearer(await apiLogin(request, person.email, person.password));
    const name = uniqueText("Gone");
    const params = [
      { name: "databaseId", value: String(shop.databaseId) },
      { name: "dataType", value: "numeric" },
    ];
    const saved = await request.post(SAVED, { headers, data: { name, visibility: "PRIVATE", view: "COLUMNS", params } });
    expect(saved.status(), "save the filters").toBe(201);
    const { id } = (await saved.json()) as { id: number };
    await shop.cleanup();

    await login(page, person.email, person.password);
    await openColumns(page);
    await pickOption(page, picker(page), name);
    await expect(page.getByText("Part of the saved filters you opened no longer applies, so it was left out.")).toBeVisible();
    await expect(dataType(page)).toHaveValue("numeric");
    await expect(page.getByRole("combobox", { name: "Database", exact: true })).toHaveValue("");
    await expect(modified(page)).toBeVisible();

    await act(page, "Delete");
    const dialog = await readyDialog(page, "Delete these saved filters?");
    await answered(page, "DELETE", `${SAVED}/${id}`, 204, () => dialog.getByRole("button", { name: "Delete", exact: true }).click());
    await expect(picker(page)).toHaveValue("");
    await expect(dataType(page)).toHaveValue("numeric");
  } finally {
    if (person) await deleteUser(person.id);
    await shop.cleanup();
  }
});
