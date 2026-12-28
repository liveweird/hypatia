import { annotate, bearer, columnOf, createClassification, seedShop, tableOf, withOwnApi } from "./catalog";
import {
  cardOf,
  createUserViaUi,
  deleteUserRow,
  expect,
  login,
  openFilters,
  pickOption,
  readyDialog,
  readyFormDialog,
  test,
  waitForApi,
} from "./helpers";

// Owns, for each journey: one throwaway database (e2e-checks-…) with its own source schema and classifications of its own; the
// first also a throwaway user. The list is narrowed to that database (the first journey's to its classification too), so that
// nothing of another journey is on it.

test("the results to check of the whole catalog are marked or decided from their list by a person who is no administrator", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "checks");
  const stamp = Date.now().toString(36);
  const className = `E2E Listed ${stamp}`;
  const key = `e2e-listed-${stamp}`;
  const reason = "A number of the shop's own.";
  let classificationId: number | undefined;
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    const orderId = await columnOf(request, shop, "orders", "id");
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsOrder = await columnOf(request, shop, "order_totals", "order_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    const totals = await tableOf(request, shop, "order_totals");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, orderId, { classificationIds: [classificationId] });
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    await login(page);
    throwaway = await createUserViaUi(page, "E2E Checker");
    await login(page, throwaway.email, throwaway.password);

    // From the picture to the list of the whole catalog, narrowed to the classification that is drawn.
    await page.goto(`/lineage?databaseId=${shop.databaseId}&colorBy=classification&colorClassification=${key}`);
    await page.getByRole("button", { name: "Results to check (2)", exact: true }).click();
    await page.getByRole("link", { name: `All results to check for ${className} in the catalog`, exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/results-to-check\\?classification=${key}$`));
    await expect(page.getByRole("heading", { name: "Results to check", exact: true })).toBeVisible();

    // Narrowed to this journey's database as well.
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database of the result" }), shop.name, { type: true });
    await expect(page).toHaveURL(new RegExp(`databaseId=${shop.databaseId}`));

    const list = page.getByRole("group", { name: "Results to check", exact: true });
    const table = page.getByRole("table", { name: "Results to check", exact: true });
    const rows = table.locator("tbody tr");
    await expect(rows).toHaveCount(2);
    const orderRow = rows.filter({ hasText: totalsOrder.path });
    const customerRow = rows.filter({ hasText: totalsCustomer.path });
    await expect(orderRow).toContainText(orderId.path);
    await expect(customerRow).toContainText(customer.path);
    await expect(customerRow).toContainText(className);

    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/assets/metadata" }),
      page
        .getByRole("button", { name: `Mark it too: ${totalsOrder.path} as ${className}, made from ${orderId.path}`, exact: true })
        .click(),
    ]);
    expect(marked.status()).toBe(200);
    expect(marked.request().postDataJSON()).toEqual({ assetIds: [totalsOrder.id], addClassificationIds: [classificationId] });
    await expect(page.getByText("Result marked")).toBeVisible();
    await expect(rows).toHaveCount(1);
    // The keyboard is on the row that is left, on the way to its result.
    await expect(customerRow.getByRole("link").first()).toBeFocused();

    const named = `${totalsCustomer.path}, ${className}, made from ${customer.path}`;
    await page.getByRole("button", { name: `Does not need it…: ${named}`, exact: true }).click();
    const dialog = await readyFormDialog(page, `${totalsCustomer.path} does not need ${className}`);
    await expect(dialog).toContainText(`for the source ${customer.path} only`);
    await dialog.getByRole("textbox", { name: "Why (optional)" }).fill(reason);
    const [said] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/lineage/exemptions" }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(said.status()).toBe(201);
    expect(said.request().postDataJSON()).toEqual({ fromId: customer.id, toId: totalsCustomer.id, classificationId, note: reason });
    const decisionId = ((await said.json()) as { id: number }).id;
    await expect(page.getByText("No result to check matches these filters.")).toBeVisible();
    await expect(dialog).toBeHidden();
    await expect(list).toBeFocused();

    await page.getByText("Decided", { exact: true }).click();
    await expect(page.getByRole("radio", { name: "Decided" })).toBeChecked();
    await expect(rows).toHaveCount(1);
    await expect(customerRow).toContainText(`Reason: ${reason}`);
    await expect(customerRow).toContainText(`Who decided: ${throwaway.name}`);

    const takeBack = page.getByRole("button", { name: `Take it back: ${named}`, exact: true });
    await takeBack.click();
    const asked = await readyDialog(page, "Take the decision back?");
    await page.keyboard.press("Escape");
    await expect(asked).toBeHidden();
    await expect(takeBack).toBeFocused();
    await takeBack.click();
    const confirm = await readyDialog(page, "Take the decision back?");
    const [takenBack] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/lineage/exemptions/${decisionId}` }),
      confirm.getByRole("button", { name: "Take it back", exact: true }).click(),
    ]);
    expect(takenBack.status()).toBe(204);
    await expect(page.getByText("No decision matches these filters.")).toBeVisible();
    await expect(confirm).toBeHidden();
    await expect(list).toBeFocused();

    await page.getByText("To check", { exact: true }).click();
    await expect(rows).toHaveCount(1);
    await customerRow.getByRole("link", { name: `Show in the picture: ${named}`, exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/lineage\\?focusId=${totals.id}&`));
    await expect(page.locator('.react-flow [data-table="order_totals"]')).toBeVisible();
    await expect(page.getByRole("button", { name: "Results to check (1)", exact: true })).toBeVisible();
  } finally {
    await shop.cleanup();
    if (throwaway) {
      await login(page);
      await deleteUserRow(page, throwaway.name);
    }
    // Only once nothing carries it any more.
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

test("several results are marked at once from the list", async ({ page, request }) => {
  const shop = await seedShop(request, "checks-bulk");
  const stamp = Date.now().toString(36);
  const classifications: { id: number; name: string }[] = [];
  try {
    const orderId = await columnOf(request, shop, "orders", "id");
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsOrder = await columnOf(request, shop, "order_totals", "order_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    // A classification of its own on each source: neither result may get the other's.
    for (const [suffix, color, source] of [
      ["a", "grape", orderId],
      ["b", "cyan", customer],
    ] as const) {
      const name = `E2E Bulk ${suffix.toUpperCase()} ${stamp}`;
      const made = await createClassification(request, shop.token, { key: `e2e-bulk-${suffix}-${stamp}`, name, color });
      classifications.push({ id: made.id, name });
      await annotate(request, shop.token, source, { classificationIds: [made.id] });
    }
    const [first, second] = classifications;

    await login(page);
    await page.goto(`/results-to-check?databaseId=${shop.databaseId}`);
    const list = page.getByRole("group", { name: "Results to check", exact: true });
    const rows = page.getByRole("table", { name: "Results to check", exact: true }).locator("tbody tr");
    await expect(rows).toHaveCount(2);

    const bar = page.getByRole("region", { name: "Bulk actions", exact: true });
    await page.getByRole("checkbox", { name: "Select all rows on this page", exact: true }).check();
    await expect(bar).toContainText("2 selected");
    await expect(
      page.getByRole("checkbox", { name: `Select ${totalsOrder.path}, made from ${orderId.path}, for ${first.name}`, exact: true }),
    ).toBeChecked();

    const marked: unknown[] = [];
    page.on("request", (sent) => {
      if (sent.method() === "POST" && new URL(sent.url()).pathname === "/api/v1/assets/metadata") marked.push(sent.postDataJSON());
    });
    await bar.getByRole("button", { name: "Mark the results too", exact: true }).click();
    const dialog = await readyDialog(page, "Mark the selected results");
    await expect(dialog).toContainText("(rows: 2)");
    await dialog.getByRole("button", { name: "Mark the results too", exact: true }).click();

    await expect(page.getByText("Classifications added to results: 2")).toBeVisible();
    await expect(dialog).toBeHidden();
    await expect(page.getByText("No result to check matches these filters.")).toBeVisible();
    await expect(bar).toBeHidden();
    await expect(list).toBeFocused();
    expect(marked).toHaveLength(2);
    expect(marked).toEqual(
      expect.arrayContaining([
        { assetIds: [totalsOrder.id], addClassificationIds: [first.id] },
        { assetIds: [totalsCustomer.id], addClassificationIds: [second.id] },
      ]),
    );
    const carried = async (name: string) => (await columnOf(request, shop, "order_totals", name)).classifications.map((c) => c.id);
    expect(await carried("order_id")).toEqual([first.id]);
    expect(await carried("customer_id")).toEqual([second.id]);
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      for (const { id } of classifications) await api.delete(`/api/v1/classifications/${id}`, { headers: bearer(token) });
    });
  }
});

test("several results are said not to need the classification at once, with one reason", async ({ page, request }) => {
  const shop = await seedShop(request, "checks-lack");
  const stamp = Date.now().toString(36);
  const reason = "Numbers of the shop's own.";
  let classificationId: number | undefined;
  try {
    const orderId = await columnOf(request, shop, "orders", "id");
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsOrder = await columnOf(request, shop, "order_totals", "order_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    const className = `E2E Lacked ${stamp}`;
    const key = `e2e-lacked-${stamp}`;
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, orderId, { classificationIds: [classificationId] });
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    await login(page);
    await page.goto(`/results-to-check?classification=${key}&databaseId=${shop.databaseId}`);
    const rows = page.getByRole("table", { name: "Results to check", exact: true }).locator("tbody tr");
    await expect(rows).toHaveCount(2);

    const bar = page.getByRole("region", { name: "Bulk actions", exact: true });
    await page.getByRole("checkbox", { name: "Select all rows on this page", exact: true }).check();
    await expect(bar).toContainText("2 selected");
    await bar.getByRole("button", { name: "They do not need it…", exact: true }).click();
    const dialog = await readyFormDialog(page, "The selected results do not need the classification");
    await expect(dialog).toContainText("(rows: 2)");
    await dialog.getByRole("textbox", { name: "Why (optional)" }).fill(reason);

    const said: unknown[] = [];
    page.on("request", (sent) => {
      if (sent.method() === "POST" && new URL(sent.url()).pathname === "/api/v1/lineage/exemptions") said.push(sent.postDataJSON());
    });
    await dialog.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Taken off the results to check: 2")).toBeVisible();
    await expect(dialog).toBeHidden();
    await expect(page.getByText("No result to check matches these filters.")).toBeVisible();
    await expect(bar).toBeHidden();
    await expect(page.getByRole("group", { name: "Results to check", exact: true })).toBeFocused();
    expect(said).toHaveLength(2);
    expect(said).toEqual(
      expect.arrayContaining([
        { fromId: orderId.id, toId: totalsOrder.id, classificationId, note: reason },
        { fromId: customer.id, toId: totalsCustomer.id, classificationId, note: reason },
      ]),
    );

    await page.getByText("Decided", { exact: true }).click();
    await expect(rows).toHaveCount(2);
    for (const row of await rows.all()) await expect(row).toContainText(`Reason: ${reason}`);
    await expect(page.getByRole("checkbox")).toHaveCount(0);
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

test("a decision that no longer applies is listed with why and cleared", async ({ page, request }) => {
  const shop = await seedShop(request, "checks-old");
  const stamp = Date.now().toString(36);
  const className = `E2E Outdated ${stamp}`;
  const key = `e2e-outdated-${stamp}`;
  const reason = "A number of the shop's own.";
  let classificationId: number | undefined;
  try {
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });
    const said = await request.post("/api/v1/lineage/exemptions", {
      headers: bearer(shop.token),
      data: { fromId: customer.id, toId: totalsCustomer.id, classificationId, note: reason },
    });
    expect(said.status(), "say that the result does not need it").toBe(201);
    const decisionId = ((await said.json()) as { id: number }).id;
    // The result is marked after all: the decision says nothing any more.
    await annotate(request, shop.token, totalsCustomer, { classificationIds: [classificationId] });

    await login(page);
    await page.goto(`/results-to-check?classification=${key}&databaseId=${shop.databaseId}`);
    const list = page.getByRole("group", { name: "Results to check", exact: true });
    const rows = page.getByRole("table", { name: "Results to check", exact: true }).locator("tbody tr");
    await expect(page.getByText("No result to check matches these filters.")).toBeVisible();
    await page.getByText("Decided", { exact: true }).click();
    await expect(page.getByText("No decision matches these filters.")).toBeVisible();

    await page.getByText("No longer applies", { exact: true }).click();
    await expect(page.getByRole("radio", { name: "No longer applies" })).toBeChecked();
    await expect(page).toHaveURL(/state=SILENT/);
    await expect(rows).toHaveCount(1);
    await expect(rows).toContainText("No longer applies: the result has the classification now.");
    await expect(rows).toContainText(`Reason: ${reason}`);

    const named = `${totalsCustomer.path}, ${className}, made from ${customer.path}`;
    const clear = page.getByRole("button", { name: `Clear the decision: ${named}`, exact: true });
    // Whole, without scrolling the table sideways.
    await expect(clear).toBeInViewport({ ratio: 1 });
    await clear.click();
    const confirm = await readyDialog(page, "Clear the decision?");
    const [cleared] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/lineage/exemptions/${decisionId}` }),
      confirm.getByRole("button", { name: "Clear the decision", exact: true }).click(),
    ]);
    expect(cleared.status()).toBe(204);
    await expect(page.getByText("Decision cleared")).toBeVisible();
    await expect(page.getByText("No decision that no longer applies matches these filters.")).toBeVisible();
    await expect(confirm).toBeHidden();
    await expect(list).toBeFocused();

    await page.goto(`/assets/${totalsCustomer.id}`);
    await expect(cardOf(page, "History")).toContainText(`Taken back: that it does not need ${key}`);
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

test("a column's page says what it is to check for, and its source's page the results to check made from it", async ({ page, request }) => {
  const shop = await seedShop(request, "checks-col");
  const stamp = Date.now().toString(36);
  const className = `E2E Column ${stamp}`;
  const key = `e2e-column-${stamp}`;
  const reason = "A number of the shop's own.";
  let classificationId: number | undefined;
  try {
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    await login(page);
    await page.goto(`/assets/${totalsCustomer.id}`);
    const toCheck = page.getByRole("group", { name: "Result to check", exact: true });
    const decisions = page.getByRole("group", { name: "Decisions about this result", exact: true });
    const open = toCheck.getByRole("table", { name: "To check", exact: true }).locator("tbody tr");
    await expect(open).toHaveCount(1);
    await expect(open).toContainText(className);
    await expect(open).toContainText(customer.path);

    const named = `${totalsCustomer.path}, ${className}, made from ${customer.path}`;
    await page.getByRole("button", { name: `Does not need it…: ${named}`, exact: true }).click();
    const dialog = await readyFormDialog(page, `${totalsCustomer.path} does not need ${className}`);
    await dialog.getByRole("textbox", { name: "Why (optional)" }).fill(reason);
    const [said] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/lineage/exemptions" }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(said.status()).toBe(201);
    expect(said.request().postDataJSON()).toEqual({ fromId: customer.id, toId: totalsCustomer.id, classificationId, note: reason });
    const decisionId = ((await said.json()) as { id: number }).id;
    await expect(page.getByText("Taken off the results to check")).toBeVisible();
    await expect(dialog).toBeHidden();
    const decided = decisions.getByRole("table", { name: "Decided", exact: true }).locator("tbody tr");
    await expect(decided).toHaveCount(1);
    await expect(decided).toContainText(`Reason: ${reason}`);
    await expect(decisions).toBeFocused();

    await page.getByRole("button", { name: `Take it back: ${named}`, exact: true }).click();
    const confirm = await readyDialog(page, "Take the decision back?");
    const [takenBack] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/lineage/exemptions/${decisionId}` }),
      confirm.getByRole("button", { name: "Take it back", exact: true }).click(),
    ]);
    expect(takenBack.status()).toBe(204);
    await expect(confirm).toBeHidden();
    await expect(open).toHaveCount(1);
    await expect(toCheck).toBeFocused();

    const mark = `Mark it too: ${totalsCustomer.path} as ${className}, made from ${customer.path}`;
    await page.getByRole("button", { name: mark, exact: true }).click();
    await expect(page.getByText("Result marked")).toBeVisible();
    // Nothing is left to say: the card is gone, and the keyboard is on the page.
    await expect(toCheck).toHaveCount(0);
    await expect(decisions).toHaveCount(0);
    await expect(page.locator("#main-content")).toBeFocused();
    expect((await columnOf(request, shop, "order_totals", "customer_id")).classifications.map((c) => c.id)).toEqual([classificationId]);
    // The history names a classification by its key.
    await expect(cardOf(page, "History")).toContainText(key);

    // The same flow from its other end. The mark is taken off again, so that there is something to say.
    await annotate(request, shop.token, totalsCustomer, { classificationIds: [] });
    await page.goto(`/assets/${customer.id}`);
    const made = page.getByRole("group", { name: "Results to check made from this column", exact: true });
    const results = made
      .getByRole("table", { name: "To check: results made from this column", exact: true })
      .locator("tbody tr");
    await expect(results).toHaveCount(1);
    await expect(results).toContainText(className);
    await expect(results).toContainText(totalsCustomer.path);
    // This column is nobody's result.
    await expect(toCheck).toHaveCount(0);

    const [marked] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/assets/metadata" }),
      made.getByRole("button", { name: mark, exact: true }).click(),
    ]);
    expect(marked.status()).toBe(200);
    expect(marked.request().postDataJSON()).toEqual({ assetIds: [totalsCustomer.id], addClassificationIds: [classificationId] });
    await expect(made).toHaveCount(0);
    await expect(page.locator("#main-content")).toBeFocused();
    expect((await columnOf(request, shop, "order_totals", "customer_id")).classifications.map((c) => c.id)).toEqual([classificationId]);
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

test("a decision that applies again while its clearing is being confirmed is kept", async ({ page, request }) => {
  const shop = await seedShop(request, "checks-again");
  const stamp = Date.now().toString(36);
  const className = `E2E Again ${stamp}`;
  const key = `e2e-again-${stamp}`;
  const reason = "A number of the shop's own.";
  let classificationId: number | undefined;
  try {
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });
    const said = await request.post("/api/v1/lineage/exemptions", {
      headers: bearer(shop.token),
      data: { fromId: customer.id, toId: totalsCustomer.id, classificationId, note: reason },
    });
    expect(said.status(), "say that the result does not need it").toBe(201);
    const decisionId = ((await said.json()) as { id: number }).id;
    // The result is marked after all: the decision says nothing any more.
    await annotate(request, shop.token, totalsCustomer, { classificationIds: [classificationId] });

    await login(page);
    await page.goto(`/results-to-check?classification=${key}&databaseId=${shop.databaseId}&state=SILENT`);
    const rows = page.getByRole("table", { name: "Results to check", exact: true }).locator("tbody tr");
    await expect(rows).toHaveCount(1);
    const named = `${totalsCustomer.path}, ${className}, made from ${customer.path}`;
    await page.getByRole("button", { name: `Clear the decision: ${named}`, exact: true }).click();
    const confirm = await readyDialog(page, "Clear the decision?");

    // Meanwhile a colleague takes the mark off the result: the decision applies again.
    await annotate(request, shop.token, totalsCustomer, { classificationIds: [] });

    const [refused] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/lineage/exemptions/${decisionId}` }),
      confirm.getByRole("button", { name: "Clear the decision", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    expect(new URL(refused.url()).search).toBe("?onlySilent=true");
    await expect(confirm.getByRole("alert")).toContainText(
      "The decision applies again, so it was kept. To remove it all the same, take it back in the list “Decided”.",
    );
    await expect(confirm.getByRole("button", { name: "Clear the decision", exact: true })).toBeDisabled();
    // Read again: the row has left this list, and the dialog still says what it was asked about.
    await expect(page.getByText("No decision that no longer applies matches these filters.")).toBeVisible();
    await expect(confirm).toContainText("no longer applies, so the results to check stay as they are");
    await confirm.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(confirm).toBeHidden();
    await expect(page.getByRole("group", { name: "Results to check", exact: true })).toBeFocused();

    await page.getByText("Decided", { exact: true }).click();
    await expect(rows).toHaveCount(1);
    await expect(rows).toContainText(`Reason: ${reason}`);
  } finally {
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});
