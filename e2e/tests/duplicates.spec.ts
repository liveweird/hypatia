import { seedShop } from "./catalog";
import { expect, login, openFilters, test, waitForApi } from "./helpers";

// Owns: one throwaway database (e2e-dups-…) whose source schema holds columns with run-unique names, so the candidate
// groups of this journey are its own whatever else the catalog contains.

test("candidate groups of same-named columns are confirmed as duplicates and leave the list", async ({ page, request }) => {
  const prefix = `dup${Date.now().toString(36)}${Math.floor(Math.random() * 1e6).toString(36)}`.replace(/[^a-z0-9]/g, "");
  const pair = `${prefix}a`;
  const trio = `${prefix}b`;
  const shop = await seedShop(
    request,
    "dups",
    [
      `ALTER TABLE customers ADD COLUMN ${pair} text; ALTER TABLE payments ADD COLUMN ${pair} text;`,
      `ALTER TABLE customers ADD COLUMN ${trio} integer; ALTER TABLE products ADD COLUMN ${trio} integer; ALTER TABLE payments ADD COLUMN ${trio} integer;`,
      // Same name as the pair but another type: not a candidate of it.
      `ALTER TABLE orders ADD COLUMN ${pair} integer;`,
    ].join("\n"),
  );
  try {
    await login(page);
    await page.goto("/duplicates");
    await expect(page.getByRole("heading", { name: "Duplicates", exact: true })).toBeVisible();
    await openFilters(page);
    await page.getByRole("textbox", { name: "Name or description" }).fill(prefix);

    // A pair is one click; the group says how many columns share the name and type.
    const pairGroup = page.getByRole("region", { name: `${pair} text` });
    await expect(pairGroup).toContainText("2 columns");
    await expect(pairGroup).toContainText(`${shop.name}.${shop.schema}.customers.${pair}`);
    await expect(pairGroup).toContainText(`${shop.name}.${shop.schema}.payments.${pair}`);
    // The column of another type is not in it.
    await expect(pairGroup).not.toContainText("orders");

    // A larger group asks which two are really the same data.
    const trioGroup = page.getByRole("region", { name: `${trio} integer` });
    await expect(trioGroup).toContainText("3 columns");
    const mark = trioGroup.getByRole("button", { name: "Mark chosen as duplicates" });
    await expect(mark).toBeDisabled();
    await trioGroup.getByRole("checkbox", { name: new RegExp(`customers\\.${trio}$`) }).check();
    await expect(mark).toBeDisabled();
    await trioGroup.getByRole("checkbox", { name: new RegExp(`products\\.${trio}$`) }).check();
    await expect(trioGroup.getByText("Choose two columns. 2 chosen.")).toBeVisible();
    // Only two can be chosen.
    await expect(trioGroup.getByRole("checkbox", { name: new RegExp(`payments\\.${trio}$`) })).toBeDisabled();
    await expect(mark).toBeEnabled();

    const [markedPair] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/links" }),
      pairGroup.getByRole("button", { name: "Mark as duplicates" }).click(),
    ]);
    expect(markedPair.status()).toBe(201);
    await expect(page.getByText("Marked as duplicates")).toBeVisible();
    await expect(page.getByRole("region", { name: `${pair} text` })).toHaveCount(0);

    const [markedTrio] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/links" }),
      mark.click(),
    ]);
    expect(markedTrio.status()).toBe(201);
    // The third column is still open, so the group stays and says which two are done.
    await expect(trioGroup.getByText("Linked", { exact: true })).toHaveCount(2);
    await expect(trioGroup.getByRole("checkbox").first()).toHaveAccessibleName(new RegExp(`payments\\.${trio}$`));
    await trioGroup.getByRole("checkbox", { name: new RegExp(`payments\\.${trio}$`) }).check();
    await trioGroup.getByRole("checkbox", { name: new RegExp(`customers\\.${trio}$`) }).check();
    const [markedThird] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/links" }),
      mark.click(),
    ]);
    expect(markedThird.status()).toBe(201);
    await expect(page.getByRole("region", { name: `${trio} integer` })).toHaveCount(0);
    await expect(page.getByText("No candidates match these filters.")).toBeVisible();

    // The confirmed pair is a link on both columns, from a person.
    await page.reload();
    await expect(page.getByText("No candidates match these filters.")).toBeVisible();
    const linked = await request.get(`/api/v1/assets?kind=COLUMN&databaseId=${shop.databaseId}&q=${pair}&pageSize=100`, {
      headers: { Authorization: `Bearer ${shop.token}` },
    });
    const columns = ((await linked.json()) as { items: Array<{ id: number; dataType: string }> }).items.filter((c) => c.dataType === "text");
    expect(columns).toHaveLength(2);
    for (const column of columns) {
      await page.goto(`/assets/${column.id}`);
      await expect(page.getByRole("heading", { name: "Relationships" })).toBeVisible();
      await expect(page.getByRole("main").getByText("Duplicates", { exact: true })).toBeVisible();
      await expect(page.getByRole("main").getByText("Entered by a person", { exact: true })).toBeVisible();
    }
  } finally {
    await shop.cleanup();
  }
});
