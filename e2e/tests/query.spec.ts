import { bearer, seedShop, withOwnApi } from "./catalog";
import { expect, login, pickOption, readyCollapse, test, waitForApi, writeQuery } from "./helpers";

// Owns: one throwaway database per journey (e2e-query-…, e2e-saved-…, e2e-guided-…) with its own source schema, and the saved queries
// the second journey creates (deleted by it). Every query is scoped to the journey's own database by name, so the
// other journeys' data never changes an answer.

async function runQuery(page: import("@playwright/test").Page, text: string) {
  const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
  await writeQuery(page, editor, text);
  const [response] = await Promise.all([
    waitForApi(page, { method: "POST", path: "/api/v1/query" }),
    page.getByRole("button", { name: "Run", exact: true }).click(),
  ]);
  return response;
}

test("the catalog answers the questions of the product brief and marks a mistake in the editor", async ({ page, request }) => {
  const shop = await seedShop(request, "query");
  try {
    await login(page);
    await page.goto("/query");
    await expect(page.getByRole("heading", { name: "Query", exact: true })).toBeVisible();
    await expect(page.getByText("Run a query to see the assets it returns.")).toBeVisible();
    const results = page.getByRole("table", { name: "Query results" });

    // Tables that contain a column meeting a criterion.
    expect((await runQuery(page, `MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '${shop.name}' AND c.name = 'email' RETURN t`)).status()).toBe(200);
    await expect(results.getByRole("row")).toHaveCount(2);
    await expect(results.getByRole("row", { name: /customers/ })).toContainText(`${shop.name} / ${shop.schema}`);

    // Tables related to a given table through a relationship type.
    await runQuery(page, `MATCH (t:Table)-[:REFERENCES]->(target:Table {name: 'customers'}) WHERE t.database = '${shop.name}' RETURN t`);
    await expect(results.getByRole("row")).toHaveCount(2);
    await expect(results.getByRole("row", { name: /orders/ })).toBeVisible();

    // Columns whose name matches a pattern and that take fewer bytes than a limit: the identifiers, but not the 256-byte one.
    await runQuery(
      page,
      `MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '${shop.name}' AND c.name =~ '.*_id' AND c.byteLength < 16 RETURN c`,
    );
    await expect(results.getByRole("row")).toHaveCount(1 + 6);
    await expect(results.getByRole("row", { name: /external_id/ })).toHaveCount(0);
    await expect(results.getByRole("row", { name: /customer_id/ }).first()).toBeVisible();

    // A question with no answer says so.
    await runQuery(page, `MATCH (t:Table) WHERE t.database = '${shop.name}' AND t.name = 'no_such_table' RETURN t`);
    await expect(page.getByText("No asset matches this query.")).toBeVisible();

    // A mistake is marked in the editor and explained under it, with its place, before anything is run.
    const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
    await writeQuery(page, editor, "MATCH (t:Tabel) RETURN t");
    const diagnostics = page.getByRole("list", { name: "Diagnostics" });
    await expect(diagnostics.getByRole("listitem").first()).toContainText(/Line 1, column \d+/);
    await expect(diagnostics.getByRole("listitem").first()).toContainText("Table");
    await expect(page.locator(".cm-lintRange").first()).toBeVisible();
    // Running it is refused with the same words.
    const [refused] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/query" }),
      page.getByRole("button", { name: "Run", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(400);
    await expect(diagnostics.getByRole("listitem").first()).toContainText(/Line 1, column \d+/);
    // Correcting it clears the marks.
    await writeQuery(page, editor, "MATCH (t:Table) RETURN t LIMIT 1");
    await expect(diagnostics).toHaveCount(0);
    await expect(page.locator(".cm-lintRange")).toHaveCount(0);

    // The language reference offers examples that load into the editor.
    await page.getByRole("button", { name: "Language reference" }).click();
    await readyCollapse(page, "query-reference");
    await page.getByRole("button", { name: /^Tables without a primary key/ }).click();
    // Words of that example alone: the text the editor had before starts with MATCH too.
    await expect(editor).toContainText("WHERE c.primaryKey");

    // The answer to a query can be drawn: the link carries it to the graph.
    await writeQuery(page, editor, `MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '${shop.name}' AND c.name = 'email' RETURN t`);
    await page.getByRole("link", { name: "Show as graph" }).click();
    await expect(page).toHaveURL(/\/graph\?query=/);
    await expect(page.locator(".react-flow[data-drawn-nodes]")).toHaveAttribute("data-drawn-nodes", "1");
  } finally {
    await shop.cleanup();
  }
});

test("a query is saved, found again after a reload, changed, shared with everyone and deleted", async ({ page, request }) => {
  const shop = await seedShop(request, "saved");
  const name = `E2E saved ${shop.name}`;
  const text = `MATCH (t:Table) WHERE t.database = '${shop.name}' AND t.tableType = 'VIEW' RETURN t`;
  let savedId: number | undefined;
  try {
    await login(page);
    await page.goto("/query");
    const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
    await writeQuery(page, editor, text);
    await expect(page.getByRole("button", { name: "Save as new" })).toBeEnabled();

    await page.getByRole("button", { name: "Save as new" }).click();
    let dialog = page.getByRole("dialog", { name: "Save as new" });
    await dialog.getByRole("textbox", { name: "Name" }).fill(name);
    // A query is private until its author shares it.
    await expect(dialog.getByText("Only you can see and use this query.")).toBeVisible();
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/saved-queries" }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    savedId = ((await created.json()) as { id: number }).id;
    await expect(page.getByText("Query saved", { exact: true })).toBeVisible();
    await expect(page.getByRole("combobox", { name: "Saved queries" })).toHaveValue(name);

    // After a reload it is in the picker and brings its text back, ready to run.
    await page.reload();
    await expect(editor).not.toContainText(shop.name);
    await pickOption(page, page.getByRole("combobox", { name: "Saved queries" }), name);
    await expect(editor).toContainText(`t.database = '${shop.name}'`);
    await page.getByRole("button", { name: "Run", exact: true }).click();
    await expect(page.getByRole("table", { name: "Query results" }).getByRole("row", { name: /order_totals/ })).toBeVisible();

    // Edited text marks the query as modified; saving writes it back.
    await writeQuery(page, editor, `${text} LIMIT 5`);
    await expect(page.getByText("Modified", { exact: true })).toBeVisible();
    const [updated] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/saved-queries/${savedId}` }),
      page.getByRole("button", { name: "Save changes" }).click(),
    ]);
    expect(updated.status()).toBe(204);
    await expect(page.getByText("Modified", { exact: true })).toHaveCount(0);

    // Sharing it with everyone is a rename-or-share away.
    await page.getByRole("button", { name: "Rename or share" }).click();
    dialog = page.getByRole("dialog", { name: "Rename or share" });
    await dialog.getByText("Everyone", { exact: true }).click();
    await expect(dialog.getByText("Everyone can use this query. Only you can change it.")).toBeVisible();
    await dialog.getByRole("button", { name: "Save", exact: true }).click();
    await expect(dialog).toBeHidden();

    // Deleting asks first and then it is gone from the picker.
    await page.getByRole("button", { name: "Delete", exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this saved query?" });
    await expect(confirm).toContainText(name);
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/saved-queries/${savedId}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(page.getByText("Query deleted", { exact: true })).toBeVisible();
    await page.getByRole("combobox", { name: "Saved queries" }).click();
    await expect(page.getByRole("option", { name, exact: true })).toHaveCount(0);
  } finally {
    if (savedId !== undefined) {
      await withOwnApi(async (api, token) => {
        await api.delete(`/api/v1/saved-queries/${savedId}`, { headers: bearer(token) });
      });
    }
    await shop.cleanup();
  }
});

test("a question is built in a form, without writing the query language", async ({ page, request }) => {
  const shop = await seedShop(request, "guided", "CREATE TYPE parcel_state AS ENUM ('packed', 'sent'); CREATE TABLE parcels (id int, state parcel_state);");
  try {
    await login(page);
    await page.goto("/query");
    await page.getByRole("button", { name: "Build a query", exact: true }).click();
    const dialog = page.getByRole("dialog", { name: "Build a query" });

    // Trying too early points at what is missing.
    await dialog.getByRole("button", { name: "Use this query" }).click();
    await expect(dialog.getByText("Pick what to look for.")).toBeVisible();

    await pickOption(page, dialog.getByRole("combobox", { name: "Find" }), "Tables and views");
    await dialog.getByRole("button", { name: "Add a condition" }).click();
    await pickOption(page, dialog.getByRole("combobox", { name: "Property" }), "Database");
    await dialog.getByRole("textbox", { name: "Value" }).fill(shop.name.toUpperCase());
    await dialog.getByRole("switch", { name: /By what they are connected to/ }).check({ force: true });
    const other = dialog.getByRole("group", { name: "And the other one" });
    await other.getByRole("button", { name: "Add a condition" }).click();
    await pickOption(page, other.getByRole("combobox", { name: "Property" }), "Allowed values");
    await other.getByRole("textbox", { name: "Value" }).fill("sent");
    await pickOption(page, dialog.getByRole("combobox", { name: "Show" }), "Both");
    await dialog.getByRole("button", { name: "Use this query" }).click();
    await expect(dialog).toBeHidden();

    // The form leaves an ordinary query in the editor.
    const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
    await expect(editor).toContainText("MATCH (a:Table)-[:HAS]->(b:Column)");
    await page.getByRole("button", { name: "Run", exact: true }).click();
    const results = page.getByRole("table", { name: "Query results" });
    await expect(results.getByRole("row")).toHaveCount(1 + 2);
    await expect(results.getByRole("row", { name: /^parcels/ })).toBeVisible();

    // The column it found shows what it can hold.
    await results.getByRole("link", { name: "state", exact: true }).click();
    await expect(page.getByText("Allowed values", { exact: true })).toBeVisible();
    await expect(page.getByText("packed", { exact: true })).toBeVisible();
  } finally {
    await shop.cleanup();
  }
});
