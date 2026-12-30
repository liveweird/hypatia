import type { APIRequestContext, Locator } from "@playwright/test";
import {
  annotate,
  apiLogin,
  bearer,
  columnOf,
  createClassification,
  createClient,
  createOwner,
  deleteOwner,
  mcpCall,
  revokeClient,
  seedShop,
  tableOf,
  withOwnApi,
} from "./catalog";
import { badgeIn, cardOf, expect, login, openFilters, openSuggestionsOf, pickOption, readyDialog, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

// Owns: one throwaway database per journey (e2e-suggest-…, e2e-suggest-no-…, e2e-suggest-edit-…, e2e-suggest-seen-…, e2e-suggest-user-…,
// e2e-suggest-trusted-…, e2e-suggest-all-…, e2e-suggest-badge-… for the lists, e2e-suggest-owner-… for the owners,
// e2e-suggest-back-… for taking a decision back, e2e-suggest-again-… for a rejection made again and e2e-suggest-doc-… for the import) with its own source
// schema, the keys (revoked in `finally`), in the first journey one classification of its own, in the fifth one throwaway regular user
// and in the owner journey three owners of its own (deleted in `finally`). Every journey narrows the Suggestions page to
// its own database: the list and the badge of the navigation are workspace-wide and other journeys keep suggestions of their own.

/** One row of the list by what it does, where, and (when two keys suggest the same) whose it is. */
function rowOf(table: Locator, what: string, where: string, key = ""): Locator {
  return table.getByRole("row", { name: `${what}: ${where}, key ${key}` });
}

/** A label and its value as the page puts them together: no space between the two elements in the text of the row. */
function said(label: string, value: string): RegExp {
  const escape = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  return new RegExp(`${escape(label)}\\s*${escape(value)}`);
}

/** The path of the request that approves the one waiting suggestion the key made about an asset (its own id, as the agent reads it). */
async function approvePath(request: APIRequestContext, apiKey: string, assetPath: string): Promise<string> {
  const listed = await mcpCall(request, apiKey, "list_suggestions", { within: assetPath });
  const own = (listed.data.items as Array<{ id: number; path: string }>).filter((item) => item.path === assetPath);
  expect(own, `one suggestion about ${assetPath}`).toHaveLength(1);
  return `/api/v1/suggestions/${own[0].id}/approve`;
}

/** A regular user, made through the API as an administrator would (the password is the caller's own). */
async function createRegularUser(request: APIRequestContext, token: string): Promise<{ id: number; name: string; email: string; password: string }> {
  const name = uniqueText("E2E Reviewer");
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  const password = uniqueText("reviewer-pw");
  const created = await request.post("/api/v1/users", { headers: bearer(token), data: { name, email, password } });
  expect(created.status(), "create the user").toBe(201);
  return { id: ((await created.json()) as { id: number }).id, name, email, password };
}

test("an agent with a write key proposes, nothing looks confirmed, and a person approves a whole table at once", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest");
  const stamp = Date.now().toString(36);
  const classification = await createClassification(request, shop.token, { key: `e2e-sug-${stamp}`, name: `E2E suggested ${stamp}` });
  const agent = uniqueText("e2e-suggest-agent");
  const writer = await createClient(request, shop.token, agent, "write");
  const tableText = "Orders as customers placed them, described by the profiling agent";
  const totalText = "What the customer owes for the order, the lines summed";
  const statusText = "Where the order is in its life";
  const nameText = "What the shop calls the product";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const total = await columnOf(request, shop, "orders", "total");

    // The agent proposes, for one table: descriptions of it and of two columns, a classification of one, and a link from that column.
    // A description of a column of another table goes with it, so that the choice of the group matters.
    const annotated = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.orders`, description: tableText },
        { path: `${where}.orders.total`, description: totalText, addClassifications: [classification.key] },
        { path: `${where}.orders.status`, description: statusText },
        { path: `${where}.products.name`, description: nameText },
      ],
    });
    expect(annotated.isError, JSON.stringify(annotated.data)).toBe(false);
    expect(annotated.data).toMatchObject({ mode: "suggested", suggested: 5, pending: 5 });
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [{ kind: "DERIVED_FROM", source: `${where}.orders.total`, target: `${where}.order_items.unit_price`, transformation: "AGGREGATED", note: "the lines, summed" }],
    });
    expect(linked.isError, JSON.stringify(linked.data)).toBe(false);
    expect(linked.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 6 });

    // Nothing looks confirmed: not to the agent, not in the API, not on the page, not in the list of columns of that classification.
    const seen = await mcpCall(request, writer.apiKey, "get_asset", { path: `${where}.orders.total` });
    expect(seen.isError).toBe(false);
    expect(seen.data.description ?? null).toBeNull();
    expect(seen.data.classifications ?? []).toHaveLength(0);
    expect(seen.data.suggestions).toHaveLength(3);
    const asset = await request.get(`/api/v1/assets/${total.id}`, { headers: bearer(shop.token) });
    const body = (await asset.json()) as { asset: { description: string | null; classifications: unknown[] } };
    expect(body.asset.description).toBeNull();
    expect(body.asset.classifications).toHaveLength(0);

    await login(page);
    await page.goto(`/assets/${total.id}`);
    await expect(page.getByRole("heading", { name: "total", exact: true })).toBeVisible();
    const waiting = cardOf(page, "Suggestions");
    await expect(waiting).toContainText("3 waiting for a decision");
    await expect(waiting).toContainText(totalText);
    await expect(waiting).toContainText(classification.name);
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No description yet.")).toBeVisible();
    await expect(metadata).not.toContainText(totalText);
    await expect(metadata).not.toContainText(classification.name);
    await expect(cardOf(page, "History")).toContainText("Nothing recorded yet.");

    await page.goto("/columns");
    await expect(page.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Classification", exact: true }), classification.name);
    await page.keyboard.press("Escape");
    await expect(page.getByText("No columns match these filters.")).toBeVisible();

    // A person looks at what waits for the one database, selects the table's group and approves it.
    const table = await openSuggestionsOf(page, shop);
    await expect(table.getByRole("checkbox", { name: "Select all 5 for orders", exact: true })).toBeVisible();
    await expect(table.getByRole("checkbox", { name: "Select all 1 for products", exact: true })).toBeVisible();
    await table.getByRole("checkbox", { name: "Select all 5 for orders", exact: true }).check();
    const bar = page.getByRole("region", { name: "Decide on the selected suggestions" });
    await expect(bar).toContainText("5 suggestions selected");
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      bar.getByRole("button", { name: "Approve 5", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    const report = page.getByRole("group", { name: "What the decision did" });
    await expect(report).toContainText("5 suggestions approved.");
    // The table and its two columns got a description, and the column the link leads to got the other end of it: four assets.
    await expect(report).toContainText("The catalog changed on 4 assets.");
    // What was not selected still waits.
    await expect(rowOf(table, "Set the description", "products.name", agent)).toBeVisible();
    await expect(table.getByRole("checkbox", { name: "Select all 5 for orders", exact: true })).toHaveCount(0);

    // Now the column shows it all, and its history names the person who approved it and the key that suggested it.
    await page.goto(`/assets/${total.id}`);
    await expect(metadata.getByText(totalText)).toBeVisible();
    await expect(badgeIn(metadata, classification.name)).toBeVisible();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toHaveCount(0);
    const history = cardOf(page, "History");
    await expect(history).toContainText("Metadata changed:");
    await expect(history).toContainText(`From a suggestion by ${agent}`);
    await expect(history).toContainText("Admin");
    await expect(history).not.toContainText("via an agent");
    const links = cardOf(page, "Relationships");
    await expect(links.getByRole("link", { name: /order_items\.unit_price$/ })).toBeVisible();
    await expect(links.getByText("Entered by a person", { exact: true })).toBeVisible();

    // The Columns list of that classification finds it, and the agent reads it as the catalog's own.
    await page.goto("/columns");
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row", { name: /\btotal\b/ })).toContainText(classification.name);
    const confirmed = await mcpCall(request, writer.apiKey, "get_asset", { path: `${where}.orders.total` });
    expect(confirmed.data.description).toBe(totalText);
    expect(JSON.stringify(confirmed.data.classifications)).toContain(classification.key);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
    await withOwnApi(async (api, token) => {
      await api.delete(`/api/v1/classifications/${classification.id}`, { headers: bearer(token) });
    });
  }
});

test("a rejection with a reason from the keyboard is read by the agent, refused when it asks again and shown on another key's row", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "suggest-no");
  const first = uniqueText("e2e-suggest-first");
  const second = uniqueText("e2e-suggest-second");
  const keyA = await createClient(request, shop.token, first, "write");
  const keyB = await createClient(request, shop.token, second, "write");
  const text = "The name of the product, as the shop prints it on the invoice";
  const reason = "Invoices print the SKU, not the name";
  try {
    const path = `${shop.name}.${shop.schema}.products.name`;
    const name = await columnOf(request, shop, "products", "name");
    // Two keys propose the same description, one after the other.
    for (const key of [keyA, keyB]) {
      const proposed = await mcpCall(request, key.apiKey, "annotate_assets", { items: [{ path, description: text }] });
      expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 1 });
    }

    await login(page);
    const table = await openSuggestionsOf(page, shop);
    const firstRow = rowOf(table, "Set the description", "products.name", first);
    const secondRow = rowOf(table, "Set the description", "products.name", second);
    await expect(firstRow).toBeVisible();
    await expect(secondRow).toBeVisible();
    await expect(secondRow).toContainText("Ready");

    // From the keyboard: the row has the focus, `r` opens the reason, Enter sends it. Only the focused row is rejected.
    await firstRow.focus();
    await expect(firstRow).toBeFocused();
    await page.keyboard.press("r");
    const dialog = await readyFormDialog(page, "Reject 1 suggestion");
    await expect(dialog).toContainText(first);
    await expect(dialog).not.toContainText(second);
    await dialog.getByRole("textbox", { name: "Reason (optional)" }).fill(reason);
    const [rejected] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/reject" }),
      page.keyboard.press("Enter"),
    ]);
    expect(rejected.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("1 suggestion rejected.");
    await expect(firstRow).toHaveCount(0);

    // The agent reads the reason, and the same proposal is refused with it.
    const read = await mcpCall(request, keyA.apiKey, "list_suggestions", { status: "REJECTED" });
    expect(read.data.items).toHaveLength(1);
    expect(read.data.items[0]).toMatchObject({ status: "REJECTED", fact: "description", action: "SET", reason });
    const again = await mcpCall(request, keyA.apiKey, "annotate_assets", { items: [{ path, description: text }] });
    expect(again.isError, JSON.stringify(again.data)).toBe(false);
    expect(again.data).toMatchObject({ mode: "suggested", suggested: 0, pending: 0 });
    expect(again.data.refused).toHaveLength(1);
    expect(again.data.refused[0]).toMatchObject({ path, fact: "description", action: "SET", reason });

    // The other key's identical row says it was rejected before, and what bulk approval does with it.
    await expect(secondRow).toContainText("Rejected before");
    await expect(secondRow).toContainText("Rejected before: Admin,");
    await expect(secondRow).toContainText(said("Reason:", reason));
    await table.getByRole("checkbox", { name: "Select: Set the description, products.name", exact: true }).check();
    const bar = page.getByRole("region", { name: "Decide on the selected suggestions" });
    await expect(bar).toContainText("1 suggestion selected");
    await expect(page.getByRole("group", { name: "What the decision would leave out" })).toContainText("1 of them needs a closer look and will be skipped.");
    await expect(page.getByRole("group", { name: "What the decision would leave out" })).toContainText("Nothing selected is ready to approve.");
    await expect(bar.getByRole("button", { name: "Approve 0", exact: true })).toBeDisabled();

    // Its detail tells who rejected it and why, and that it is still not part of the catalog.
    await secondRow.getByRole("button", { name: "Approve anyway: Set the description, products.name", exact: true }).click();
    const detail = await readyDialog(page, "Approve anyway");
    const notice = detail.getByText("Rejected before: Admin,");
    await expect(notice).toBeVisible();
    await expect(detail).toContainText(reason);
    await expect(detail.getByText("Nothing entered")).toBeVisible();
    await detail.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(detail).toHaveCount(0);
    const stillEmpty = await request.get(`/api/v1/assets/${name.id}`, { headers: bearer(shop.token) });
    expect(((await stillEmpty.json()) as { asset: { description: string | null } }).asset.description).toBeNull();

    // The decided row, under Rejected: who, and why.
    await page.getByRole("combobox", { name: "Show", exact: true }).click();
    await page.getByRole("option", { name: "Rejected", exact: true }).click();
    const decided = table.getByRole("row", { name: /Set the description/ }).filter({ hasText: first });
    await expect(decided).toContainText("Rejected");
    await expect(decided).toContainText("Admin,");
    await expect(decided).toContainText(said("Reason:", reason));
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, keyA.id);
      await revokeClient(api, token, keyB.id);
    });
    await shop.cleanup();
  }
});

test("a description somebody changed meanwhile is left out of bulk approval, approved over by hand, and an edit is told in the history", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "suggest-edit");
  const agent = uniqueText("e2e-suggest-editor");
  const writer = await createClient(request, shop.token, agent, "write");
  const lastFour = "The last four digits of the card, as the agent read them off the code";
  const amount = "What the payment moved, in the currency of the order";
  const typed = "Typed by a person: the last four digits of the card number";
  const sku = "Stock keeping unit, as the agent wrote it";
  const edited = "Stock keeping unit; the code a warehouse labels the shelf with";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const cardLast4 = await columnOf(request, shop, "payments", "card_last4");
    const skuColumn = await columnOf(request, shop, "products", "sku");
    const proposed = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.payments.card_last4`, description: lastFour },
        { path: `${where}.payments.amount`, description: amount },
        { path: `${where}.products.sku`, description: sku },
      ],
    });
    expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 3, pending: 3 });
    // A person writes the description of the first meanwhile: what the agent judged is not what is there.
    await annotate(request, shop.token, cardLast4, { description: typed });

    await login(page);
    const table = await openSuggestionsOf(page, shop);
    await expect(rowOf(table, "Set the description", "payments.card_last4", agent)).toContainText("Changed since");
    await expect(rowOf(table, "Set the description", "payments.card_last4", agent)).toContainText(said("Now:", typed));
    await expect(rowOf(table, "Set the description", "payments.amount", agent)).toContainText("Ready");

    // Bulk approval of the table says what it leaves out, and does only the rest.
    await table.getByRole("checkbox", { name: "Select all 2 for payments", exact: true }).check();
    const bar = page.getByRole("region", { name: "Decide on the selected suggestions" });
    await expect(bar).toContainText("2 suggestions selected");
    await expect(page.getByRole("group", { name: "What the decision would leave out" })).toContainText("1 of them needs a closer look and will be skipped.");
    const [bulk] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      bar.getByRole("button", { name: "Approve 1", exact: true }).click(),
    ]);
    expect(bulk.status()).toBe(200);
    const report = page.getByRole("group", { name: "What the decision did" });
    await expect(report).toContainText("1 suggestion approved.");
    await expect(report).toContainText("1 suggestion was left as it was:");
    await expect(report.getByRole("link", { name: "payments.card_last4", exact: true })).toBeVisible();
    await expect(report).toContainText("It needs a closer look, so it was not sent. Approve it on its own.");
    const unchanged = await request.get(`/api/v1/assets/${cardLast4.id}`, { headers: bearer(shop.token) });
    expect(((await unchanged.json()) as { asset: { description: string } }).asset.description).toBe(typed);

    // By hand, over what is there: the dialog shows both, and the approval takes the agent's words.
    await rowOf(table, "Set the description", "payments.card_last4", agent)
      .getByRole("button", { name: "Approve anyway: Set the description, payments.card_last4", exact: true })
      .click();
    const anyway = page.getByRole("dialog", { name: "Approve anyway", exact: true });
    await expect(anyway.getByText("What is there now (read just now)")).toBeVisible();
    await expect(anyway).toContainText(typed);
    await expect(anyway).toContainText("What would replace it");
    await expect(anyway).toContainText(lastFour);
    const [forced] = await Promise.all([
      waitForApi(page, { method: "POST", path: await approvePath(request, writer.apiKey, `${where}.payments.card_last4`) }),
      anyway.getByRole("button", { name: "Approve anyway", exact: true }).click(),
    ]);
    expect(forced.status()).toBe(204);
    await expect(page.getByText("Suggestion approved", { exact: true })).toBeVisible();
    await expect(anyway).toHaveCount(0);
    const replaced = await request.get(`/api/v1/assets/${cardLast4.id}`, { headers: bearer(shop.token) });
    expect(((await replaced.json()) as { asset: { description: string } }).asset.description).toBe(lastFour);

    // Edit and approve, with other words than the agent's.
    const skuRow = rowOf(table, "Set the description", "products.sku", agent);
    await skuRow.getByRole("button", { name: "More for: Set the description, products.sku", exact: true }).click();
    await page.getByRole("menuitem", { name: "Edit and approve…", exact: true }).click();
    const edit = page.getByRole("dialog", { name: "Edit and approve", exact: true });
    const replacement = edit.getByRole("textbox", { name: "What would replace it" });
    await expect(replacement).toHaveValue(sku);
    await replacement.fill(edited);
    const [changed] = await Promise.all([
      waitForApi(page, { method: "POST", path: await approvePath(request, writer.apiKey, `${where}.products.sku`) }),
      edit.getByRole("button", { name: "Approve", exact: true }).click(),
    ]);
    expect(changed.status()).toBe(204);
    await expect(edit).toHaveCount(0);

    // The history of both says who approved it and from whose suggestion; the second says that its words were changed.
    await page.goto(`/assets/${cardLast4.id}`);
    const forcedHistory = cardOf(page, "History");
    await expect(forcedHistory).toContainText(`From a suggestion by ${agent}`);
    await expect(forcedHistory).not.toContainText("The approver changed the suggestion before approving it.");
    await expect(forcedHistory).not.toContainText("via an agent");
    await page.goto(`/assets/${skuColumn.id}`);
    await expect(cardOf(page, "Metadata").getByText(edited)).toBeVisible();
    const editedHistory = cardOf(page, "History");
    await expect(editedHistory).toContainText(`From a suggestion by ${agent}`);
    await expect(editedHistory).toContainText("The approver changed the suggestion before approving it.");
    await expect(editedHistory).toContainText("Admin");
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});

test("a person who approves over a change is stopped when another reason came up while the dialog was open, and approves after looking again", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "suggest-seen");
  const agentA = uniqueText("e2e-suggest-seen-a");
  const agentB = uniqueText("e2e-suggest-seen-b");
  const keyA = await createClient(request, shop.token, agentA, "write");
  const keyB = await createClient(request, shop.token, agentB, "write");
  const suggested = "The customer's address for invoices, as the first agent wrote it";
  const typed = "Typed by a person: where the invoices go";
  try {
    const column = await columnOf(request, shop, "customers", "email");
    const first = await mcpCall(request, keyA.apiKey, "annotate_assets", { items: [{ path: column.path, description: suggested }] });
    expect(first.data).toMatchObject({ mode: "suggested", suggested: 1 });
    await annotate(request, shop.token, column, { description: typed });
    const approve = await approvePath(request, keyA.apiKey, column.path);

    await login(page);
    const table = await openSuggestionsOf(page, shop);
    await rowOf(table, "Set the description", "customers.email", agentA)
      .getByRole("button", { name: "Approve anyway: Set the description, customers.email", exact: true })
      .click();
    const dialog = page.getByRole("dialog", { name: "Approve anyway", exact: true });
    await expect(dialog).toContainText("Changed since");
    await expect(dialog).toContainText(typed);

    // Another agent disagrees meanwhile. The suggestion still reads "Changed since", the first reason there is, and nothing on the
    // asset moved, so only what the dialog was opened for tells that this one was not seen.
    const other = { path: column.path, description: "Another agent's words for the same column" };
    const second = await mcpCall(request, keyB.apiKey, "annotate_assets", { items: [other] });
    expect(second.data).toMatchObject({ mode: "suggested", suggested: 1 });
    const submit = dialog.getByRole("button", { name: "Approve anyway", exact: true });
    const [refused] = await Promise.all([waitForApi(page, { method: "POST", path: approve }), submit.click()]);
    expect(refused.status()).toBe(409);
    expect(((await refused.json()) as { type: string }).type).toBe("urn:hypatia:suggestion-condition-changed");
    await expect(dialog).toContainText("What stands in the way of this suggestion changed after you opened this.");
    await expect(submit).toBeDisabled();
    const unchanged = await request.get(`/api/v1/assets/${column.id}`, { headers: bearer(shop.token) });
    expect(((await unchanged.json()) as { asset: { description: string } }).asset.description).toBe(typed);

    await dialog.getByRole("button", { name: "Look again", exact: true }).click();
    await expect(submit).toBeEnabled();
    const [approved] = await Promise.all([waitForApi(page, { method: "POST", path: approve }), submit.click()]);
    expect(approved.status()).toBe(204);
    await expect(dialog).toHaveCount(0);
    const replaced = await request.get(`/api/v1/assets/${column.id}`, { headers: bearer(shop.token) });
    expect(((await replaced.json()) as { asset: { description: string } }).asset.description).toBe(suggested);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, keyA.id);
      await revokeClient(api, token, keyB.id);
    });
    await shop.cleanup();
  }
});

test("a person who is not an administrator approves and rejects suggestions too", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-user");
  const agent = uniqueText("e2e-suggest-reviewed");
  const writer = await createClient(request, shop.token, agent, "write");
  const reviewer = await createRegularUser(request, shop.token);
  const country = "The ISO code of the country the customer lives in";
  const external = "The id the customer has in the billing system";
  const reason = "Not ours: the billing system owns this";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const countryColumn = await columnOf(request, shop, "customers", "country");
    const proposed = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.customers.country`, description: country },
        { path: `${where}.customers.external_id`, description: external },
      ],
    });
    expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 2, pending: 2 });

    // The person has no administration, and the Suggestions page is theirs as much as anybody's.
    await login(page, reviewer.email, reviewer.password);
    await expect(page.getByRole("link", { name: "Users", exact: true })).toHaveCount(0);
    await expect(page.getByRole("link", { name: /^Suggestions/ })).toBeVisible();
    const table = await openSuggestionsOf(page, shop);
    await rowOf(table, "Set the description", "customers.country", agent)
      .getByRole("button", { name: "Approve: Set the description, customers.country", exact: true })
      .click();
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("1 suggestion approved.");

    await rowOf(table, "Set the description", "customers.external_id", agent)
      .getByRole("button", { name: "Reject: Set the description, customers.external_id", exact: true })
      .click();
    const dialog = await readyFormDialog(page, "Reject 1 suggestion");
    await dialog.getByRole("textbox", { name: "Reason (optional)" }).fill(reason);
    const [rejected] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/reject" }),
      dialog.getByRole("button", { name: "Reject 1", exact: true }).click(),
    ]);
    expect(rejected.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("1 suggestion rejected.");

    // The approval is theirs in the history, the rejection is the agent's to read.
    await page.goto(`/assets/${countryColumn.id}`);
    await expect(cardOf(page, "Metadata").getByText(country)).toBeVisible();
    const history = cardOf(page, "History");
    await expect(history).toContainText(`From a suggestion by ${agent}`);
    await expect(history).toContainText(reviewer.name);
    await expect(history).not.toContainText("via an agent");
    const approved = await mcpCall(request, writer.apiKey, "list_suggestions", { status: "APPROVED" });
    expect(approved.data.items).toHaveLength(1);
    expect(approved.data.items[0]).toMatchObject({ status: "APPROVED", fact: "description" });
    const refused = await mcpCall(request, writer.apiKey, "list_suggestions", { status: "REJECTED" });
    expect(refused.data.items).toHaveLength(1);
    expect(refused.data.items[0]).toMatchObject({ status: "REJECTED", reason });
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
      await api.delete(`/api/v1/users/${reviewer.id}`, { headers: bearer(token) });
    });
    await shop.cleanup();
  }
});

test("everything the filters find is decided in one go, after it is counted: what would be left out and what nobody read are told first", async ({ page, request }) => {
  // More than a page: one table of 30 columns, so that the list (20 a page) holds fewer than the filters find.
  const columns = Array.from({ length: 30 }, (_, index) => `c${String(index + 1).padStart(2, "0")}`);
  const shop = await seedShop(request, "suggest-all", `CREATE TABLE bulk_items (${columns.map((column) => `${column} int`).join(", ")});`);
  const agent = uniqueText("e2e-suggest-bulk");
  const rival = uniqueText("e2e-suggest-rival");
  const writer = await createClient(request, shop.token, agent, "write");
  const other = await createClient(request, shop.token, rival, "write");
  const longText = `${"What this column holds, told at length so that the list cuts it short. ".repeat(6)}The end.`;
  try {
    const where = `${shop.name}.${shop.schema}`;
    const annotated = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: columns.map((column) => ({ path: `${where}.bulk_items.${column}`, description: column === "c10" ? longText : `The ${column} of the bulk items` })),
    });
    expect(annotated.isError, JSON.stringify(annotated.data)).toBe(false);
    expect(annotated.data).toMatchObject({ mode: "suggested", suggested: 30 });
    // Another key says something else about the first column: the two disagree, so an approval cannot take either of them.
    const disputed = await mcpCall(request, other.apiKey, "annotate_assets", {
      items: [{ path: `${where}.bulk_items.c01`, description: "Something else about the first column" }],
    });
    expect(disputed.isError, JSON.stringify(disputed.data)).toBe(false);

    const count = async (query: string): Promise<number> => {
      const answer = await request.get(`/api/v1/suggestions?databaseId=${shop.databaseId}&pageSize=1&${query}`, { headers: bearer(shop.token) });
      return ((await answer.json()) as { total: number }).total;
    };
    const found = await count("status=PENDING");
    const needLook = await count("status=PENDING&condition=RIVAL");
    expect(found).toBe(31);
    expect(needLook).toBeGreaterThan(0);
    const ready = found - needLook;

    await login(page);
    const table = await openSuggestionsOf(page, shop);
    // Twenty rows are on the page, and the button says how many the filters find.
    await expect(table.getByRole("checkbox", { name: /^Select: / })).toHaveCount(20);
    const open = page.getByRole("button", { name: `Decide all ${found} found…`, exact: true });
    await expect(open).toBeEnabled();

    // The dialog counts first and decides nothing: kinds, what an approval would leave, the filter in force, a long text nobody opened.
    await open.click();
    const review = await readyDialog(page, `Decide all ${found} found`);
    await expect(review).toContainText(`${found} waiting suggestions were found by the filters on screen.`);
    await expect(review.getByRole("group", { name: "How many of each kind" })).toContainText(`Description: ${found}`);
    await expect(review).toContainText(new RegExp(`${needLook} ${needLook === 1 ? "needs" : "need"} a closer look`));
    await expect(review).toContainText(/1 of the suggestions to be approved has a long text that was shown cut off and that nobody opened in full\. It is approved as it is\./);
    await expect(review.getByRole("list", { name: "Filters in force:" })).toContainText(shop.name);
    await expect(review.getByRole("button", { name: `Approve ${ready}`, exact: true })).toBeEnabled();
    await review.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(review).toHaveCount(0);
    expect(await count("status=PENDING")).toBe(found);

    // Reading the text in the list is what takes the warning away.
    await rowOf(table, "Set the description", "bulk_items.c10", agent)
      .getByRole("button", { name: /^Show all/ })
      .click();
    await open.click();
    const again = await readyDialog(page, `Decide all ${found} found`);
    await expect(again.getByRole("button", { name: `Approve ${ready}`, exact: true })).toBeEnabled();
    await expect(again).not.toContainText("nobody opened in full");

    // Approving sends what was counted, in batches, and one report tells it.
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      again.getByRole("button", { name: `Approve ${ready}`, exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    const report = page.getByRole("group", { name: "What the decision did" });
    await expect(report).toContainText(`${ready} suggestions approved.`);
    await expect(report).toContainText(new RegExp(`${needLook} suggestions? (was|were) left as (it was|they were):`));
    await expect(report).toContainText("It needs a closer look, so it was not sent.");
    await expect(report).toBeFocused();
    await expect(page.getByRole("dialog")).toHaveCount(0);

    // What was decided is the catalog's; what needed a look still waits; nothing is left to decide in bulk.
    expect(await count("status=PENDING")).toBe(needLook);
    const long = await columnOf(request, shop, "bulk_items", "c10");
    const read = await request.get(`/api/v1/assets/${long.id}`, { headers: bearer(shop.token) });
    expect(((await read.json()) as { asset: { description: string | null } }).asset.description).toBe(longText);
    const disputedColumn = await columnOf(request, shop, "bulk_items", "c01");
    const unread = await request.get(`/api/v1/assets/${disputedColumn.id}`, { headers: bearer(shop.token) });
    expect(((await unread.json()) as { asset: { description: string | null } }).asset.description).toBeNull();
    await expect(page.getByRole("button", { name: /^Decide all/ })).toHaveCount(0);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
      await revokeClient(api, token, other.id);
    });
    await shop.cleanup();
  }
});

test("a trusted key applies at once and nothing of it waits for a person", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-trusted");
  const agent = uniqueText("e2e-suggest-trusted");
  const trusted = await createClient(request, shop.token, agent, "trusted");
  const text = "The first name and the surname, as the customer typed them";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const fullName = await columnOf(request, shop, "customers", "full_name");
    const written = await mcpCall(request, trusted.apiKey, "annotate_assets", {
      items: [{ path: `${where}.customers.full_name`, description: text, addClassifications: ["gdpr-personal"] }],
    });
    expect(written.isError, JSON.stringify(written.data)).toBe(false);
    expect(written.data).toMatchObject({ mode: "applied", changed: 1 });

    // It is the catalog's at once: the page shows it as the agent's work, and no suggestion exists.
    await login(page);
    await page.goto(`/assets/${fullName.id}`);
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText(text)).toBeVisible();
    await expect(badgeIn(metadata, "GDPR: personal data")).toBeVisible();
    await expect(cardOf(page, "History")).toContainText(`${agent} via an agent`);
    const table = await openSuggestionsOf(page, shop);
    await expect(table.getByText("No suggestions match these filters.")).toBeVisible();
    const waiting = await request.get(`/api/v1/suggestions?databaseId=${shop.databaseId}&status=PENDING`, { headers: bearer(shop.token) });
    expect(((await waiting.json()) as { total: number }).total).toBe(0);
    for (const status of ["PENDING", "APPROVED", "REJECTED"]) {
      const own = await mcpCall(request, trusted.apiKey, "list_suggestions", { status });
      expect(own.data.items).toHaveLength(0);
    }
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, trusted.id);
    });
    await shop.cleanup();
  }
});

test("an import with a write key brings the structure and leaves the comments for a person to approve", async ({ page, request }) => {
  const token = await apiLogin(request);
  const agent = uniqueText("e2e-suggest-importer");
  const writer = await createClient(request, token, agent, "write");
  const database = uniqueText("e2e-suggest-doc");
  const comments = ["Where the sessions live", "One session of a signed-in person", "Who the session belongs to"];
  let databaseId: number | undefined;
  try {
    const imported = await mcpCall(request, writer.apiKey, "import_schema", {
      database,
      engine: "REDIS",
      schemas: [
        {
          name: "db0",
          comment: comments[0],
          tables: [{ name: "session:{id}", type: "KEY_PATTERN", comment: comments[1], columns: [{ name: "owner", dataType: "string", comment: comments[2] }] }],
        },
      ],
    });
    expect(imported.isError, JSON.stringify(imported.data)).toBe(false);
    expect(imported.data).toMatchObject({ status: "SUCCEEDED", leftOut: { comments: 3, derivedFrom: 0 } });
    expect(imported.data.message).toContain("what a write key enters needs a person's approval");

    const found = await request.get(`/api/v1/databases?q=${encodeURIComponent(database)}`, { headers: bearer(token) });
    databaseId = ((await found.json()) as { items: Array<{ id: number }> }).items[0].id;
    type Read = { id: number; description: string | null; comment: string | null };
    for (const kind of ["SCHEMA", "TABLE", "COLUMN"]) {
      const assets = await request.get(`/api/v1/assets?kind=${kind}&databaseId=${databaseId}`, { headers: bearer(token) });
      const items = ((await assets.json()) as { items: Read[] }).items;
      expect(items, `the ${kind.toLowerCase()} of the document`).toHaveLength(1);
      expect(items[0].description).toBeNull();
      expect(items[0].comment).toBeNull();
    }
    const columns = await request.get(`/api/v1/assets?kind=COLUMN&databaseId=${databaseId}`, { headers: bearer(token) });
    const owner = ((await columns.json()) as { items: Array<{ id: number }> }).items[0];

    // The structure is there; the comments are not, neither as a description nor as the database's own comment.
    await login(page);
    await page.goto(`/assets/${owner.id}`);
    await expect(page.getByRole("heading", { name: "owner", exact: true })).toBeVisible();
    await expect(cardOf(page, "Structure")).toContainText("string");
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No description yet.")).toBeVisible();
    for (const comment of comments) await expect(page.locator("main")).not.toContainText(comment);

    // They were left out, not suggested: a person has nothing to decide.
    const table = await openSuggestionsOf(page, { databaseId, name: database });
    await expect(table.getByText("No suggestions match these filters.")).toBeVisible();
    const own = await mcpCall(request, writer.apiKey, "list_suggestions", {});
    expect(own.data.items).toHaveLength(0);
  } finally {
    await withOwnApi(async (api, ownToken) => {
      await revokeClient(api, ownToken, writer.id);
      if (databaseId !== undefined) await api.delete(`/api/v1/databases/${databaseId}`, { headers: bearer(ownToken) });
    });
  }
});

test("the lists of tables and columns say how many suggestions wait, can be narrowed to them, and lead to exactly those", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-badge");
  const agent = uniqueText("e2e-suggest-badge");
  const writer = await createClient(request, shop.token, agent, "write");
  const tableText = "Orders as customers placed them, read from the badge journey";
  const totalText = "What the customer owes for the order, as the badge journey sees it";
  const statusText = "Where the order is in its life, as the badge journey sees it";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const status = await columnOf(request, shop, "orders", "status");
    // Four about the table `orders` and its columns (one of them a link that starts at `total`), the other end of which is `unit_price`.
    const annotated = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.orders`, description: tableText },
        { path: `${where}.orders.total`, description: totalText },
        { path: `${where}.orders.status`, description: statusText },
      ],
    });
    expect(annotated.data).toMatchObject({ mode: "suggested", suggested: 3 });
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [{ kind: "DERIVED_FROM", source: `${where}.orders.total`, target: `${where}.order_items.unit_price`, transformation: "AGGREGATED" }],
    });
    expect(linked.data).toMatchObject({ mode: "suggested", suggested: 1 });

    // The tables that have something waiting: `orders` alone, with what is waiting about it and its columns.
    await login(page);
    await page.goto("/tables");
    await expect(page.getByRole("heading", { name: "Tables", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Waiting suggestions", exact: true }), "Has some");
    const tables = page.getByRole("table", { name: "Tables", exact: true });
    // The list of before stays until the narrowed one is there, and the journeys beside this one have tables of the same names.
    await expect(tables.getByRole("link", { name: "orders", exact: true })).toHaveCount(1);
    await expect(tables.getByRole("link", { name: "products", exact: true })).toHaveCount(0);
    const tableBadge = tables.getByRole("link", { name: /^4 suggested/ });
    await expect(tableBadge).toBeVisible();
    // It says how many and never what: no suggested text beside the confirmed metadata.
    await expect(page.locator("main")).not.toContainText(tableText);
    await expect(page.locator("main")).not.toContainText(totalText);

    // The badge leads to the suggestions of that table alone, and the list has as many.
    await tableBadge.click();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    const ofTable = page.getByRole("table", { name: "Suggestions", exact: true });
    await expect(ofTable.getByRole("checkbox", { name: "Select all 4 for orders", exact: true })).toBeVisible();

    // The columns: `total` (its own description and the link that starts at it), `status`, and `unit_price`, where the link ends.
    await page.goto("/columns");
    await expect(page.getByRole("heading", { name: "Columns", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Waiting suggestions", exact: true }), "Has some");
    const columns = page.getByRole("table", { name: "Columns", exact: true });
    await expect(columns.getByRole("link", { name: "total", exact: true })).toHaveCount(1);
    await expect(columns.getByRole("link", { name: "unit_price", exact: true })).toHaveCount(1);
    await expect(columns.getByRole("link", { name: "email", exact: true })).toHaveCount(0);
    const rowOfColumn = (name: string) => columns.getByRole("row").filter({ has: page.getByRole("link", { name, exact: true }) });
    await expect(rowOfColumn("total").getByRole("link", { name: /^2 suggested/ })).toBeVisible();
    await expect(rowOfColumn("status").getByRole("link", { name: /^1 suggested/ })).toBeVisible();
    await expect(rowOfColumn("unit_price").getByRole("link", { name: /^1 suggested/ })).toBeVisible();

    // The end of the link leads to the link, which is about `total`.
    await rowOfColumn("unit_price").getByRole("link", { name: /^1 suggested/ }).click();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    await expect(page.getByRole("table", { name: "Suggestions", exact: true }).getByRole("checkbox", { name: "Select all 1 for orders", exact: true })).toBeVisible();

    // A person approves the description of `status`: it no longer waits, and the list of columns that have something waiting forgets it.
    const waitingAbout = await request.get(`/api/v1/suggestions?assetId=${status.id}`, { headers: bearer(shop.token) });
    const ids = ((await waitingAbout.json()) as { items: Array<{ id: number }> }).items.map((item) => item.id);
    expect(ids).toHaveLength(1);
    const approved = await request.post("/api/v1/suggestions/approve", { headers: bearer(shop.token), data: { ids } });
    expect(approved.status()).toBe(200);
    await page.goto("/columns");
    await expect(columns.getByRole("link", { name: "total", exact: true })).toBeVisible();
    await expect(columns.getByRole("link", { name: "status", exact: true })).toHaveCount(0);
    await expect(rowOfColumn("total").getByRole("link", { name: /^2 suggested/ })).toBeVisible();
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});

test("an agent suggests another owner for a table that has one, a person approves it, and another suggestion is approved with a different owner picked", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-owner");
  const stamp = Date.now().toString(36);
  const agent = uniqueText("e2e-suggest-owner");
  const writer = await createClient(request, shop.token, agent, "write");
  const current = await createOwner(request, shop.token, { key: `e2e-sug-own-a-${stamp}`, name: `E2E Billing ${stamp}` });
  const proposed = await createOwner(request, shop.token, { key: `e2e-sug-own-b-${stamp}`, name: `E2E Payments ${stamp}` });
  const picked = await createOwner(request, shop.token, { key: `e2e-sug-own-c-${stamp}`, name: `E2E Platform ${stamp}` });
  const names = { current: `E2E Billing ${stamp}`, proposed: `E2E Payments ${stamp}`, picked: `E2E Platform ${stamp}` };
  try {
    const where = `${shop.name}.${shop.schema}`;
    const orders = await tableOf(request, shop, "orders");
    const products = await tableOf(request, shop, "products");
    await annotate(request, shop.token, orders, { ownerId: current.id });

    // The agent proposes another owner for the table that has one and one for a table that has none.
    const made = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: `${where}.orders`, owner: `e2e-sug-own-b-${stamp}` },
        { path: `${where}.products`, owner: `e2e-sug-own-b-${stamp}` },
      ],
    });
    expect(made.isError, JSON.stringify(made.data)).toBe(false);
    expect(made.data).toMatchObject({ mode: "suggested", suggested: 2, pending: 2 });
    // A column has no owner of its own: the agent is told, and nothing is stored.
    const refused = await mcpCall(request, writer.apiKey, "annotate_assets", { items: [{ path: `${where}.orders.total`, owner: `e2e-sug-own-b-${stamp}` }] });
    expect(refused.isError).toBe(true);

    // Nothing looks confirmed: the table still has its own owner, on the page and in the API, and the card says what waits.
    const confirmed = await request.get(`/api/v1/assets/${orders.id}`, { headers: bearer(shop.token) });
    expect(((await confirmed.json()) as { asset: { owner: { id: number } | null } }).asset.owner?.id).toBe(current.id);
    await login(page);
    await page.goto(`/assets/${orders.id}`);
    await expect(page.getByRole("heading", { name: "orders", exact: true })).toBeVisible();
    const waiting = cardOf(page, "Suggestions");
    await expect(waiting).toContainText("1 waiting for a decision");
    await expect(waiting).toContainText(`From ${names.current} to ${names.proposed}`);
    await expect(cardOf(page, "Metadata")).toContainText(names.current);
    await expect(cardOf(page, "Metadata")).not.toContainText(names.proposed);

    // A person approves the first as it is.
    const table = await openSuggestionsOf(page, shop);
    const ordersRow = rowOf(table, "Set the owner", "orders", agent);
    await expect(ordersRow).toContainText(`From ${names.current} to ${names.proposed}`);
    const productsRow = rowOf(table, "Set the owner", "products", agent);
    await expect(productsRow).toContainText(`From none of its own to ${names.proposed}`);
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      ordersRow.getByRole("button", { name: "Approve: Set the owner, orders", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("1 suggestion approved.");

    // The second is approved with another owner picked, and the history says whose suggestion it was and that it was changed.
    await productsRow.getByRole("button", { name: "More for: Set the owner, products", exact: true }).click();
    await page.getByRole("menuitem", { name: "Edit and approve…", exact: true }).click();
    const edit = page.getByRole("dialog", { name: "Edit and approve", exact: true });
    await pickOption(page, edit.getByRole("combobox", { name: "Owner", exact: true }), names.picked);
    const [changed] = await Promise.all([
      waitForApi(page, { method: "POST", path: await approvePath(request, writer.apiKey, `${where}.products`) }),
      edit.getByRole("button", { name: "Approve", exact: true }).click(),
    ]);
    expect(changed.status()).toBe(204);
    await expect(edit).toHaveCount(0);

    await page.goto(`/assets/${orders.id}`);
    await expect(cardOf(page, "Metadata")).toContainText(names.proposed);
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toHaveCount(0);
    await expect(cardOf(page, "History")).toContainText(`From a suggestion by ${agent}`);
    await page.goto(`/assets/${products.id}`);
    await expect(cardOf(page, "Metadata")).toContainText(names.picked);
    await expect(cardOf(page, "History")).toContainText("The approver changed the suggestion before approving it.");
    const read = await request.get(`/api/v1/assets/${products.id}`, { headers: bearer(shop.token) });
    expect(((await read.json()) as { asset: { owner: { id: number } | null } }).asset.owner?.id).toBe(picked.id);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
    for (const owner of [current, proposed, picked]) await deleteOwner(owner.id);
  }
});

test("a rejected suggestion is reopened by a person and waits again, and an agent takes back one of its own", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-back");
  const agent = uniqueText("e2e-suggest-back");
  const writer = await createClient(request, shop.token, agent, "write");
  const nameText = "What the shop calls the product, in the words of the profiling agent";
  const priceText = "What one unit costs before tax";
  try {
    const namePath = `${shop.name}.${shop.schema}.products.name`;
    const pricePath = `${shop.name}.${shop.schema}.products.price`;
    const proposed = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        { path: namePath, description: nameText },
        { path: pricePath, description: priceText },
      ],
    });
    expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 2, pending: 2 });
    const listed = await mcpCall(request, writer.apiKey, "list_suggestions", {});
    const items = listed.data.items as Array<{ id: number; path: string }>;
    const nameId = items.find((item) => item.path === namePath)!.id;
    const priceId = items.find((item) => item.path === pricePath)!.id;

    // A person rejects the first, and the agent asking again is refused.
    const rejected = await request.post("/api/v1/suggestions/reject", {
      headers: bearer(shop.token),
      data: { ids: [nameId], reason: "Ask the shop first" },
    });
    expect(rejected.status()).toBe(200);
    const same = { items: [{ path: namePath, description: nameText }] };
    const refused = await mcpCall(request, writer.apiKey, "annotate_assets", same);
    expect(refused.data).toMatchObject({ suggested: 0, refused: [{ path: namePath, fact: "description" }] });

    // The person thinks again: under "Rejected", reopens it and confirms.
    await login(page);
    const table = await openSuggestionsOf(page, shop);
    const show = page.getByRole("combobox", { name: "Show", exact: true });
    await pickOption(page, show, "Rejected");
    const reopen = table.getByRole("button", { name: "Reopen: Set the description, products.name", exact: true });
    await reopen.click();
    const dialog = await readyDialog(page, "Reopen this suggestion?");
    await expect(dialog).toContainText("The rejection and its reason are not kept.");
    const [reopened] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/suggestions/${nameId}/reopen` }),
      dialog.getByRole("button", { name: "Reopen", exact: true }).click(),
    ]);
    expect(reopened.status()).toBe(204);
    await expect(page.getByText("Suggestion reopened", { exact: true })).toBeVisible();
    await expect(reopen).toHaveCount(0);
    await pickOption(page, show, "Waiting for a decision");
    const nameRow = rowOf(table, "Set the description", "products.name", agent);
    const priceRow = rowOf(table, "Set the description", "products.price", agent);
    await expect(nameRow).toContainText("Ready");
    await expect(priceRow).toBeVisible();

    // The agent sees it waiting under the same id, and the same words are a repeat of it now.
    const waiting = await mcpCall(request, writer.apiKey, "list_suggestions", { status: "PENDING" });
    expect(waiting.data.items).toEqual(expect.arrayContaining([expect.objectContaining({ id: nameId, status: "PENDING" })]));
    const repeated = await mcpCall(request, writer.apiKey, "annotate_assets", same);
    expect(repeated.data).toMatchObject({ suggested: 0, alreadyWaiting: 1 });

    // The agent takes back the other one; a second time there is nothing to take.
    const taken = await mcpCall(request, writer.apiKey, "withdraw_suggestions", { ids: [priceId] });
    expect(taken.data).toMatchObject({ withdrawn: 1, notWaiting: [], pending: 1 });
    const again = await mcpCall(request, writer.apiKey, "withdraw_suggestions", { ids: [priceId] });
    expect(again.data).toMatchObject({ withdrawn: 0, notWaiting: [priceId] });
    await page.reload();
    await expect(nameRow).toBeVisible();
    await expect(priceRow).toHaveCount(0);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});

test("a suggestion rejected again while its reopening is being confirmed stays rejected, with the newer reason", async ({ page, request }) => {
  const shop = await seedShop(request, "suggest-again");
  const agent = uniqueText("e2e-suggest-again");
  const writer = await createClient(request, shop.token, agent, "write");
  const newer = "The shop has its own words for it";
  try {
    const namePath = `${shop.name}.${shop.schema}.products.name`;
    const proposed = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [{ path: namePath, description: "What the shop calls the product" }],
    });
    expect(proposed.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 1 });
    const listed = await mcpCall(request, writer.apiKey, "list_suggestions", {});
    const id = (listed.data.items as Array<{ id: number }>)[0].id;
    const reject = async (reason: string) => {
      const answered = await request.post("/api/v1/suggestions/reject", { headers: bearer(shop.token), data: { ids: [id], reason } });
      expect(answered.status(), "reject").toBe(200);
    };
    const rejection = async () => {
      const answered = await request.get(`/api/v1/suggestions?status=REJECTED&databaseId=${shop.databaseId}`, { headers: bearer(shop.token) });
      const { items } = (await answered.json()) as { items: Array<{ id: number; decidedAt: number; reason: string | null }> };
      return items.find((item) => item.id === id)!;
    };
    await reject("Ask the shop first");
    const seen = await rejection();

    await login(page);
    const table = await openSuggestionsOf(page, shop);
    await pickOption(page, page.getByRole("combobox", { name: "Show", exact: true }), "Rejected");
    const reopen = table.getByRole("button", { name: "Reopen: Set the description, products.name", exact: true });
    await reopen.click();
    const dialog = await readyDialog(page, "Reopen this suggestion?");

    // Meanwhile a colleague reopens it and rejects it again, for another reason.
    const reopenedMeanwhile = await request.post(`/api/v1/suggestions/${id}/reopen`, {
      headers: bearer(shop.token),
      data: { decidedAt: seen.decidedAt },
    });
    expect(reopenedMeanwhile.status(), "the colleague reopens it").toBe(204);
    await reject(newer);

    const [refused] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/suggestions/${id}/reopen` }),
      dialog.getByRole("button", { name: "Reopen", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    expect(refused.request().postDataJSON()).toEqual({ decidedAt: seen.decidedAt });
    await expect(dialog.getByRole("alert")).toContainText(
      "Somebody has reopened this suggestion and rejected it again meanwhile. Close this and look at the newer rejection first.",
    );
    await expect(dialog.getByRole("button", { name: "Reopen", exact: true })).toBeDisabled();
    await dialog.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(dialog).toBeHidden();

    // A decided row has no name of its own: it is the one with the button.
    const stillRejected = table
      .getByRole("row")
      .filter({ has: page.getByRole("button", { name: "Reopen: Set the description, products.name", exact: true }) });
    await expect(stillRejected).toContainText(newer);
    expect((await rejection()).reason).toBe(newer);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});
