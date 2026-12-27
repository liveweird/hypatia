import type { Locator, Page } from "@playwright/test";
import {
  annotate,
  bearer,
  columnOf,
  createClassification,
  createOwner,
  deleteOwner,
  seedShop,
  tableOf,
  withOwnApi,
} from "./catalog";
import {
  cardOf,
  createUserViaUi,
  deleteUserRow,
  expect,
  login,
  readyDialog,
  readyFormDialog,
  test,
  waitForApi,
} from "./helpers";

// Owns: one throwaway database per journey (e2e-lineage-…, e2e-lineagepath-…, e2e-lineagepaths-…, e2e-lineagecolour-…,
// e2e-lineagemore-…, e2e-lineagemark-…, e2e-lineageexempt-…, e2e-lineagetocheck-…) with its own source schema, an owner and a
// classification of its own for the colouring, a classification of its own for the paths that lead to a result to check, and a
// classification and a throwaway user of its own for the mark from the picture and for the decision that a result does not need it.
// The steps of a focus live in this browser context's localStorage; everything else lives in the address.

// The copied address is read back from the clipboard.
test.use({ permissions: ["clipboard-read", "clipboard-write"] });

/** Presses a line of the canvas half way along it, where the pointer meets that line and no other. */
async function clickLine(page: Page, id: string) {
  const line = page.getByTestId(`rf__edge-${id}`);
  await line.scrollIntoViewIfNeeded();
  const point = await line.locator(".react-flow__edge-interaction").evaluate((element) => {
    const path = element as SVGPathElement;
    const at = path.getPointAtLength(path.getTotalLength() / 2).matrixTransform(path.getScreenCTM()!);
    return { x: at.x, y: at.y };
  });
  const hit = await page.evaluate(
    ({ x, y }) => document.elementFromPoint(x, y)?.closest("[data-testid^='rf__edge-']")?.getAttribute("data-testid") ?? null,
    point,
  );
  expect(hit, "the line is what the pointer meets").toBe(`rf__edge-${id}`);
  await page.mouse.click(point.x, point.y);
}

/** A second view over the shop's view, so that data flows two steps: orders, order_items -> order_totals -> customer_totals. */
const SECOND_STEP =
  "CREATE VIEW customer_totals AS SELECT t.customer_id, sum(t.items_total) AS spent FROM order_totals t GROUP BY t.customer_id;";

const drawn = (page: Page) => page.locator(".react-flow[data-drawn-nodes]");
/** The header of a table's box: named by its name and place as shown, then the counts. */
const header = (page: Page, table: string) =>
  page.locator(".react-flow").getByRole("button", { name: new RegExp(`^${table} \\S+ Sources: `) });
/** A table in a side list: named by its name and place. */
const entry = (list: Locator, table: string) => list.getByRole("button", { name: new RegExp(`^${table} `) });
const box = (page: Page, table: string) => page.locator(`.react-flow [data-table="${table}"]`);
const row = (page: Page, table: string, column: string) => box(page, table).getByRole("button", { name: new RegExp(`^${column} `) });
const left = async (page: Page, table: string) => (await box(page, table).boundingBox())?.x ?? Number.NaN;

test("lineage draws the flows of a database from source to result and puts a table in focus with a depth for each side", async ({ page, request }) => {
  const shop = await seedShop(request, "lineage", SECOND_STEP);
  try {
    const last = await tableOf(request, shop, "customer_totals");
    await login(page);
    await page.goto(`/lineage?databaseId=${shop.databaseId}`);
    await expect(page.getByRole("heading", { name: "Lineage", exact: true })).toBeVisible();

    // Only what takes part in a flow, sources left of their results.
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "4");
    for (const name of ["orders", "order_items", "order_totals", "customer_totals"]) {
      await expect(header(page, name)).toBeVisible();
    }
    for (const name of ["customers", "products", "payments"]) {
      await expect(header(page, name)).toHaveCount(0);
    }
    expect(await left(page, "orders")).toBeLessThan(await left(page, "order_totals"));
    expect(await left(page, "order_totals")).toBeLessThan(await left(page, "customer_totals"));

    const starts = page.getByRole("region", { name: "Starting points" });
    await expect(entry(starts, "orders")).toBeVisible();
    await expect(entry(starts, "order_items")).toBeVisible();
    const ends = page.getByRole("region", { name: "End points" });
    await expect(entry(ends, "customer_totals")).toHaveAccessibleDescription("Focus on customer_totals");

    // An end point, found by search and chosen, is put in focus: everything it comes from is drawn.
    await page.getByRole("textbox", { name: "Search these tables" }).fill("customer_totals");
    await entry(ends, "customer_totals").click();
    await expect(page.getByText("Focus: customer_totals", { exact: true })).toBeVisible();
    await expect(page).toHaveURL((url) => url.pathname === "/lineage" && url.searchParams.get("focusId") === String(last.id));
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "4");

    // Fewer steps towards the sources; the table at the edge says what is left out.
    const fewer = page.getByRole("button", { name: "One step fewer towards the sources" });
    await fewer.click();
    await fewer.click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "2");
    await expect(header(page, "order_totals")).toBeVisible();
    await expect(box(page, "order_totals")).toContainText("Sources not shown: 2");

    const more = page.getByRole("button", { name: "One more step towards the sources" });
    await more.click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "4");

    // The copied address says the focus and both numbers of steps, and shows them whatever is remembered by then.
    await page.getByRole("button", { name: "Copy link" }).click();
    await expect(page.getByText("Link copied", { exact: true })).toBeVisible();
    const link = await page.evaluate(() => navigator.clipboard.readText());
    const copied = new URL(link);
    expect(copied.pathname).toBe("/lineage");
    expect(copied.searchParams.get("focusId")).toBe(String(last.id));
    expect(copied.searchParams.get("upstream")).toBe("2");
    expect(copied.searchParams.get("downstream")).toBe("3");
    await fewer.click();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "2");
    await page.goto(link);
    await expect(page.getByText("Focus: customer_totals", { exact: true })).toBeVisible();
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "4");
  } finally {
    await shop.cleanup();
  }
});

test("a column's whole path lights up from the asset page, and a line says what happens to the data", async ({ page, request }) => {
  const shop = await seedShop(request, "lineagepath", SECOND_STEP);
  try {
    const column = await columnOf(request, shop, "order_totals", "items_total");
    const spent = await columnOf(request, shop, "customer_totals", "spent");
    const orderId = await columnOf(request, shop, "orders", "id");
    const totals = await tableOf(request, shop, "order_totals");
    const orders = await tableOf(request, shop, "orders");
    await login(page);
    await page.goto(`/assets/${column.id}`);
    await page.getByRole("link", { name: "Show lineage" }).click();

    const lit = page.getByText("The path of order_totals.items_total is lit. Source columns: 2, result columns: 1.");
    const expectPath = async () => {
      await expect(page.getByText("Focus: order_totals", { exact: true })).toBeVisible();
      await expect(lit).toBeVisible();
      await expect(row(page, "order_totals", "items_total")).toHaveAttribute("aria-pressed", "true");
      await expect(row(page, "order_items", "quantity")).toHaveAttribute("data-path", "on");
      await expect(row(page, "order_items", "unit_price")).toHaveAttribute("data-path", "on");
      await expect(row(page, "customer_totals", "spent")).toHaveAttribute("data-path", "on");
      await expect(row(page, "orders", "id")).toHaveAttribute("data-path", "off");
    };
    await expectPath();
    await expect(page).toHaveURL(
      (url) => url.searchParams.get("focusId") === String(totals.id) && url.searchParams.get("columnId") === String(column.id),
    );

    // The path is in the address, so a reload shows the same.
    await page.reload();
    await expectPath();

    // A line of the canvas itself, pressed: the panel is about it and the line is marked.
    await clickLine(page, `c:${column.id}:${spent.id}`);
    const pressed = page.getByRole("region", { name: "Flow from order_totals.items_total to customer_totals.spent", exact: true });
    await expect(pressed).toBeVisible();
    await expect(page.getByTestId(`rf__edge-c:${column.id}:${spent.id}`)).toHaveClass(/lineage-chosen/);
    await pressed.getByRole("button", { name: "Close details" }).click();

    // A column's row, pressed: its path instead; pressed again: none.
    await row(page, "orders", "id").click();
    await expect(page.getByText("The path of orders.id is lit. Source columns: 0, result columns: 1.")).toBeVisible();
    await expect(page).toHaveURL((url) => url.searchParams.get("columnId") === String(orderId.id));
    await expect(row(page, "order_totals", "order_id")).toHaveAttribute("data-path", "on");
    await expect(row(page, "order_totals", "items_total")).toHaveAttribute("data-path", "off");
    await row(page, "orders", "id").click();
    await expect(page).toHaveURL((url) => !url.searchParams.has("columnId"));
    await expect(row(page, "order_totals", "items_total")).toHaveAttribute("data-path", "none");

    // A line, reached through the list of flows: what happens to the data and who says so.
    await page.getByRole("button", { name: /^Flows shown \(/ }).click();
    await page.getByRole("button", { name: /^orders to order_totals, column links: / }).click();
    const flow = page.getByRole("region", { name: "Flow from orders to order_totals", exact: true });
    await flow.getByRole("button", { name: "id to order_id", exact: true }).click();
    const pair = page.getByRole("region", { name: "Flow from orders.id to order_totals.order_id", exact: true });
    await expect(pair).toContainText("What happens to the data: Copied as is");
    await expect(pair).toContainText("From the database");
    await pair.getByRole("button", { name: "Close details" }).click();

    // A table's header opens its details, which lead to its page and to the graph around it.
    await header(page, "order_totals").click();
    const details = page.getByRole("region", { name: "Details of order_totals" });
    await details.getByRole("link", { name: "Open" }).click();
    await expect(page.getByRole("heading", { name: "order_totals", exact: true })).toBeVisible();
    await expect(page).toHaveURL((url) => url.pathname === `/assets/${totals.id}`);
    await page.goBack();
    await header(page, "order_totals").click();
    await details.getByRole("link", { name: "Show in graph" }).click();
    await expect(page).toHaveURL((url) => url.pathname === "/graph" && url.searchParams.get("focusId") === String(totals.id));
    await expect(page.getByText("Focus: order_totals", { exact: true })).toBeVisible();

    // Another table put in focus is another question: the picked column leaves the address.
    await page.goto(`/lineage?focusId=${totals.id}&columnId=${column.id}`);
    await expect(lit).toBeVisible();
    await entry(page.getByRole("region", { name: "Starting points" }), "orders").click();
    await expect(page.getByText("Focus: orders", { exact: true })).toBeVisible();
    await expect(page).toHaveURL(
      (url) => url.searchParams.get("focusId") === String(orders.id) && !url.searchParams.has("columnId"),
    );
  } finally {
    await shop.cleanup();
  }
});

test("the paths list says where data ends up, for a database and for one column, and shows a path in the picture", async ({ page, request }) => {
  const shop = await seedShop(request, "lineagepaths", SECOND_STEP);
  try {
    const orders = await tableOf(request, shop, "orders");
    const last = await tableOf(request, shop, "customer_totals");
    const quantity = await columnOf(request, shop, "order_items", "quantity");
    // A person's link with a note, beside those that the database declares: a link is stored from the result to its source.
    const status = await columnOf(request, shop, "orders", "status");
    const total = await columnOf(request, shop, "order_totals", "items_total");
    const note = "Only **paid** orders are <b>summed</b>.";
    const linked = await request.post("/api/v1/links", {
      headers: bearer(shop.token),
      data: { kind: "DERIVED_FROM", sourceId: total.id, targetId: status.id, note },
    });
    expect(linked.status(), "a person links the two columns").toBe(201);
    // The catalog is shared, so the list is only read narrowed to this database or with an end of it chosen.
    const place = `${shop.name}.${shop.schema}`;
    const list = page.getByRole("table", { name: "Paths" });
    const rows = list.getByRole("row");
    const opener = (from: string, to: string) =>
      page.getByRole("button", { name: `Steps from ${place}.${from} to ${place}.${to}`, exact: true });
    const path = (from: string, to: string) => rows.filter({ has: opener(from, to) });
    // The control's input is hidden under its label, which is what a person presses.
    const choose = (group: string, choice: string) =>
      page.getByRole("radiogroup", { name: group }).getByText(choice, { exact: true }).click();
    const from = page.getByRole("combobox", { name: "From", exact: true });
    const to = page.getByRole("combobox", { name: "To", exact: true });

    await login(page);
    await page.goto(`/lineage?databaseId=${shop.databaseId}`);
    await choose("View", "Paths");
    await expect(page).toHaveURL((url) => url.searchParams.get("view") === "paths");
    // The header and one row for each starting point.
    await expect(rows).toHaveCount(3);
    for (const start of ["order_items", "orders"]) {
      const row = path(start, "customer_totals");
      await expect(row.getByRole("cell", { name: "2", exact: true })).toBeVisible();
      await expect(row).toContainText(`Stays in ${shop.name}`);
    }

    await opener("orders", "customer_totals").click();
    const steps = list.getByRole("listitem");
    await expect(steps).toHaveCount(2);
    await expect(steps.nth(0)).toContainText(`${place}.orders to ${place}.order_totals`);
    await expect(steps.nth(0)).toContainText("Copied as is");
    await expect(steps.nth(0)).toContainText("From the database");
    await expect(steps.nth(1)).toContainText(`${place}.order_totals to ${place}.customer_totals`);
    await expect(steps.nth(1)).toContainText("Aggregated");
    await expect(steps.nth(1)).toContainText("From the database");
    // The note is under the step it was written on, as typed; the step that only the database declares has nothing about notes.
    await expect(steps.nth(0)).toContainText("Entered by a person");
    await expect(steps.nth(0).getByText("Note (status to items_total)", { exact: true })).toBeVisible();
    await expect(steps.nth(0).getByText(note, { exact: true })).toBeVisible();
    await expect(steps.nth(1)).not.toContainText(/note/i);

    await page.getByRole("link", { name: "Show in the picture" }).click();
    await expect(page).toHaveURL((url) => url.searchParams.get("focusId") === String(orders.id) && !url.searchParams.has("view"));
    await expect(page.getByText("Focus: orders", { exact: true })).toBeVisible();
    await expect(header(page, "order_totals")).toBeVisible();
    await expect(header(page, "customer_totals")).toBeVisible();

    // From the page of a column: its own paths, of columns.
    await page.goto(`/assets/${quantity.id}`);
    await page.getByRole("link", { name: "Where the data ends up" }).click();
    await expect(page).toHaveURL(
      (url) =>
        url.searchParams.get("view") === "paths" &&
        url.searchParams.get("level") === "COLUMN" &&
        url.searchParams.get("fromId") === String(quantity.id),
    );
    await expect(page.getByRole("radio", { name: "Columns" })).toBeChecked();
    const expectColumnPath = async () => {
      await expect(from).toHaveValue(`${place}.order_items.quantity`);
      await expect(rows).toHaveCount(2);
      const row = path("order_items.quantity", "customer_totals.spent");
      await expect(row.getByRole("cell", { name: "2", exact: true })).toBeVisible();
      await expect(row).toContainText("Aggregated");
    };
    await expectColumnPath();
    await page.reload();
    await expectColumnPath();

    await choose("Level", "Tables");
    await expect(page).toHaveURL((url) => !url.searchParams.has("level"));
    await expect(path("order_items", "customer_totals")).toBeVisible();
    await expect(rows).toHaveCount(2);
    await expect(
      page.getByText(`Paths of tables: ${place}.order_items.quantity stands for its table. Switch to columns to follow the column itself.`),
    ).toBeVisible();

    // The picker searches the whole catalog; other journeys have a `customer_totals` too.
    await to.click();
    await to.fill("customer_totals");
    await page.getByRole("option", { name: new RegExp(`^${shop.name}\\..*\\.customer_totals$`) }).click();
    await expect(page).toHaveURL((url) => url.searchParams.get("toId") === String(last.id));
    await expect(rows).toHaveCount(2);
    // With both ends chosen a row is one way, and its name says what it goes through.
    await expect(rows.filter({ has: opener("order_items", "customer_totals through order_totals") })).toBeVisible();
    await expect(list.getByRole("columnheader", { name: "Ways" })).toHaveCount(0);
    await expect(list.getByRole("columnheader", { name: "Through" })).toBeVisible();

    await page.getByRole("button", { name: "Clear From", exact: true }).click();
    await expect(page).toHaveURL((url) => !url.searchParams.has("fromId") && url.searchParams.get("toId") === String(last.id));
    await expect(rows).toHaveCount(3);
    await expect(path("orders", "customer_totals")).toBeVisible();
    await expect(path("order_items", "customer_totals")).toBeVisible();

    // A column is found by its own name, and choosing it switches the list to columns.
    await from.click();
    await from.fill("quantity");
    await page.getByRole("option", { name: `${place}.order_items.quantity`, exact: true }).click();
    await expect(page).toHaveURL(
      (url) => url.searchParams.get("fromId") === String(quantity.id) && url.searchParams.get("level") === "COLUMN",
    );
    await expect(page.getByRole("radio", { name: "Columns" })).toBeChecked();
    await expect(from).toHaveValue(`${place}.order_items.quantity`);
    // The one way into the table chosen as To: to the total it is summed into.
    await expect(rows).toHaveCount(2);
  } finally {
    await shop.cleanup();
  }
});

test("the paths say which of them lead to a result to check", async ({ page, request }) => {
  const shop = await seedShop(request, "lineagetocheck", SECOND_STEP);
  const stamp = Date.now().toString(36);
  const className = `E2E Tracked ${stamp}`;
  const key = `e2e-tracked-${stamp}`;
  let classificationId: number | undefined;
  try {
    const customer = await columnOf(request, shop, "orders", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    const place = `${shop.name}.${shop.schema}`;
    const list = page.getByRole("table", { name: "Paths" });
    const opener = (from: string) =>
      page.getByRole("button", { name: `Steps from ${place}.${from} to ${place}.customer_totals`, exact: true });
    /** The last cell of a path's row: "To check". */
    const toCheck = (from: string) => list.getByRole("row").filter({ has: opener(from) }).getByRole("cell").last();
    const steps = list.getByRole("listitem");

    await login(page);
    await page.goto(`/lineage?view=paths&databaseId=${shop.databaseId}`);
    await expect(list.getByRole("columnheader", { name: "To check", exact: true })).toBeVisible();
    await expect(toCheck("orders").getByText(className, { exact: true })).toBeVisible();
    await expect(toCheck("order_items")).toHaveText("");

    // Narrowed to the paths with something to check, over what is listed, and the address says so.
    const onlyToCheck = page.getByRole("switch", { name: "Only with something to check" });
    await onlyToCheck.click();
    await expect(onlyToCheck).toBeChecked();
    await expect(page).toHaveURL((url) => url.searchParams.get("toCheckOnly") === "true");
    await expect(opener("order_items")).toHaveCount(0);
    await expect(opener("orders")).toBeVisible();
    await expect(page.getByRole("status").filter({ hasText: "Paths with something to check:" })).toBeVisible();
    await onlyToCheck.click();
    await expect(onlyToCheck).not.toBeChecked();
    await expect(opener("order_items")).toBeVisible();

    // The first step is where it is: the customer of an order is not marked in the totals made from it.
    await opener("orders").click();
    await expect(steps.nth(0)).toContainText(`To check: ${className}`);
    await expect(steps.nth(1)).not.toContainText("To check");
    await page.getByRole("link", { name: `All results to check for ${className} in the catalog`, exact: true }).click();
    await expect(page).toHaveURL(
      (url) => url.pathname === "/results-to-check" && url.searchParams.get("classification") === key,
    );
    const results = page.getByRole("table", { name: "Results to check" });
    await expect(results.getByRole("row")).toHaveCount(2);
    await results
      .getByRole("button", {
        name: `Mark it too: ${place}.order_totals.customer_id as ${className}, made from ${place}.orders.customer_id`,
        exact: true,
      })
      .click();
    await expect(page.getByText("Result marked")).toBeVisible();

    // Back without a reload, the paths are read again. Marked, the column passes it on: the step after is now the one to check,
    // and the other path goes through that step too.
    await page.goBack();
    await expect(page).toHaveURL((url) => url.pathname === "/lineage" && url.searchParams.get("view") === "paths");
    await expect(toCheck("order_items").getByText(className, { exact: true })).toBeVisible();
    await expect(toCheck("orders").getByText(className, { exact: true })).toBeVisible();
    await opener("orders").click();
    await expect(steps.nth(1)).toContainText(`To check: ${className}`);
    await expect(steps.nth(0)).not.toContainText("To check");
  } finally {
    await shop.cleanup();
    // Only once nothing carries it any more.
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

/**
 * How a line and its arrow are painted, as the browser resolved them: a stroke that does not resolve is "none", which is no line
 * at all.
 */
const painted = (line: Locator) =>
  line.locator(".react-flow__edge-path").evaluate((path) => {
    const marker = /^url\(["']#(.*)["']\)$/.exec(path.getAttribute("marker-end") ?? "")?.[1];
    const arrow = marker === undefined ? null : document.getElementById(marker)?.querySelector("polyline");
    return { line: getComputedStyle(path).stroke, arrow: arrow ? getComputedStyle(arrow).stroke : "no arrow" };
  });

test("the picture is coloured by what happens to the data, by owner and by one classification, and names the results that lack it", async ({ page, request }) => {
  const shop = await seedShop(request, "lineagecolour", SECOND_STEP);
  const stamp = Date.now().toString(36);
  const ownerName = `E2E Colour ${stamp}`;
  const className = `E2E Marked ${stamp}`;
  const key = `e2e-marked-${stamp}`;
  let ownerId: number | undefined;
  let classificationId: number | undefined;
  try {
    const orders = await tableOf(request, shop, "orders");
    const orderId = await columnOf(request, shop, "orders", "id");
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const quantity = await columnOf(request, shop, "order_items", "quantity");
    const totalsOrderId = await columnOf(request, shop, "order_totals", "order_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    const itemsTotal = await columnOf(request, shop, "order_totals", "items_total");
    ownerId = (await createOwner(request, shop.token, { key: `e2e-colour-${stamp}`, name: ownerName })).id;
    await annotate(request, shop.token, orders, { ownerId });
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });
    await annotate(request, shop.token, quantity, { classificationIds: [classificationId] });

    const legend = page.getByRole("list", { name: "Legend" });
    const colour = async (choice: string) => {
      await page.getByRole("combobox", { name: "Colouring" }).click();
      await page.getByRole("option", { name: choice, exact: true }).click();
    };
    const line = (from: { id: number }, to: { id: number }) => page.getByTestId(`rf__edge-c:${from.id}:${to.id}`);
    /** The header of a box, whatever it says of its owner and marks. */
    const head = (table: string) => box(page, table).getByRole("button", { name: /Sources: / });
    const checks = (count: number) => page.getByRole("button", { name: `Results to check (${count})`, exact: true });

    await login(page);
    await page.goto(`/lineage?databaseId=${shop.databaseId}`);
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "4");

    await colour("What happens to the data");
    await expect(page).toHaveURL((url) => url.searchParams.get("colorBy") === "transformation");
    await expect(legend).toContainText("Copied as is");
    await expect(legend).toContainText("Aggregated");
    await expect(line(orderId, totalsOrderId)).toHaveClass(/lineage-t-copy/);
    await expect(line(quantity, itemsTotal)).toHaveClass(/lineage-t-aggregated/);

    await colour("Owner");
    await expect(page).toHaveURL((url) => url.searchParams.get("colorBy") === "owner");
    await expect(box(page, "orders")).toHaveAttribute("data-owner", `e2e-colour-${stamp}`);
    await expect(head("orders")).toContainText(`${ownerName} · `);
    for (const name of ["order_items", "order_totals", "customer_totals"]) {
      await expect(box(page, name)).toHaveAttribute("data-owner", "");
      await expect(head(name)).toContainText("No owner · ");
    }
    await expect(legend).toContainText(`${ownerName}, tables: 1`);
    await expect(legend).toContainText("No owner, tables: 3");

    // Under the heading "Classification", by its name.
    await colour(`${className}, to check: 1`);
    await expect(page).toHaveURL(
      (url) => url.searchParams.get("colorBy") === "classification" && url.searchParams.get("colorClassification") === key,
    );
    await expect(row(page, "orders", "customer_id")).toHaveAttribute("data-mark", "carries");
    await expect(row(page, "order_items", "quantity")).toHaveAttribute("data-mark", "carries");
    await expect(row(page, "order_totals", "customer_id")).toHaveAttribute("data-mark", "check");
    // Only an aggregation, and a step further than the first result that is not marked: neither is flagged.
    await expect(row(page, "order_totals", "items_total")).not.toHaveAttribute("data-mark");
    await expect(row(page, "customer_totals", "customer_id")).not.toHaveAttribute("data-mark");
    await expect(line(customer, totalsCustomer)).toHaveClass(/lineage-check/);
    await expect(checks(1)).toBeVisible();
    const resolved = /^(rgb|rgba|color)\(/;
    const light = await painted(line(customer, totalsCustomer));
    expect(light.line).toMatch(resolved);
    expect(light.arrow).toMatch(resolved);
    await page.emulateMedia({ colorScheme: "dark" });
    await expect(page.locator("html")).toHaveAttribute("data-mantine-color-scheme", "dark");
    await expect.poll(async () => (await painted(line(customer, totalsCustomer))).line).not.toBe(light.line);
    const dark = await painted(line(customer, totalsCustomer));
    expect(dark.line).toMatch(resolved);
    expect(dark.arrow).toMatch(resolved);
    await page.emulateMedia({ colorScheme: "light" });

    await checks(1).click();
    await page.getByRole("button", { name: "orders.customer_id to order_totals.customer_id", exact: true }).click();
    const panel = page.getByRole("region", { name: "Flow from orders.customer_id to order_totals.customer_id", exact: true });
    await expect(panel).toContainText(`orders.customer_id is marked ${className} and order_totals.customer_id`);
    await expect(panel).toContainText("Check whether order_totals.customer_id should be marked too.");

    // The mark is put on the result's own page, by a person.
    await panel.getByRole("link", { name: "Open order_totals.customer_id", exact: true }).click();
    await expect(page).toHaveURL((url) => url.pathname === `/assets/${totalsCustomer.id}`);
    await cardOf(page, "Metadata").getByRole("button", { name: "Edit" }).click();
    await page.getByRole("combobox", { name: "Classifications" }).click();
    await page.getByRole("option", { name: className, exact: true }).click();
    await page.keyboard.press("Escape");
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${totalsCustomer.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(page.getByText("Metadata saved")).toBeVisible();

    // Marked, it passes it on: the next result is now the one to check.
    const expectNext = async () => {
      await expect(row(page, "order_totals", "customer_id")).toHaveAttribute("data-mark", "carries");
      await expect(row(page, "customer_totals", "customer_id")).toHaveAttribute("data-mark", "check");
      await checks(1).click();
      await expect(
        page.getByRole("button", { name: "order_totals.customer_id to customer_totals.customer_id", exact: true }),
      ).toBeVisible();
    };
    await page.goBack();
    await expectNext();
    await page.reload();
    await expectNext();

    // The colouring chosen last is remembered: an address that says none shows it, and then says it.
    const chosen = (url: URL) =>
      url.searchParams.get("colorBy") === "classification" && url.searchParams.get("colorClassification") === key;
    const noColouring = `/lineage?databaseId=${shop.databaseId}`;
    await page.goto(noColouring);
    await expect(page).toHaveURL(chosen);
    await expect(row(page, "order_totals", "customer_id")).toHaveAttribute("data-mark", "carries");
    // A link that says another one shows that one, and changes nothing of the reader's own.
    await page.goto(`${noColouring}&colorBy=owner`);
    await expect(box(page, "orders")).toHaveAttribute("data-owner", `e2e-colour-${stamp}`);
    await expect(page).toHaveURL((url) => url.searchParams.get("colorBy") === "owner" && !url.searchParams.has("colorClassification"));
    await page.goto(noColouring);
    await expect(page).toHaveURL(chosen);
    await expect(row(page, "order_totals", "customer_id")).toHaveAttribute("data-mark", "carries");
  } finally {
    await shop.cleanup();
    // Only once nothing carries them any more.
    if (ownerId !== undefined) await deleteOwner(ownerId);
    await withOwnApi(async (api, token) => {
      if (classificationId !== undefined) await api.delete(`/api/v1/classifications/${classificationId}`, { headers: bearer(token) });
    });
  }
});

test("a person who is no administrator marks a result from the picture with one press and the picture stays where it was", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "lineagemark");
  const stamp = Date.now().toString(36);
  const className = `E2E Pressed ${stamp}`;
  const key = `e2e-pressed-${stamp}`;
  let classificationId: number | undefined;
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    const orderId = await columnOf(request, shop, "orders", "id");
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, orderId, { classificationIds: [classificationId] });
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    await login(page);
    throwaway = await createUserViaUi(page, "E2E Marker");
    await login(page, throwaway.email, throwaway.password);
    await expect(page.getByRole("link", { name: "Classifications", exact: true })).toHaveCount(0);

    await page.goto(`/lineage?databaseId=${shop.databaseId}&colorBy=classification&colorClassification=${key}`);
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "3");
    const checks = (count: number) => page.getByRole("button", { name: `Results to check (${count})`, exact: true });
    const result = row(page, "order_totals", "customer_id");
    await expect(result).toHaveAttribute("data-mark", "check");
    await expect(checks(2)).toBeVisible();

    // A view of the person's own, closer than the one that fits the whole picture: looking at all of it again would be seen.
    const view = () => page.locator(".react-flow__viewport").evaluate((element) => (element as HTMLElement).style.transform);
    // Two frames, here and below: whatever was going to move the view has moved it.
    const settled = () => page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))));
    await settled();
    const fitted = await view();
    await page.getByRole("button", { name: "Zoom In", exact: true }).click();
    await expect.poll(view).not.toBe(fitted);
    const chosen = await view();
    const was = await left(page, "order_totals");

    await checks(2).click();
    await page.getByRole("button", { name: "orders.customer_id to order_totals.customer_id", exact: true }).click();
    const panel = page.getByRole("region", { name: "Flow from orders.customer_id to order_totals.customer_id", exact: true });
    const mark = panel.getByRole("button", { name: `Mark order_totals.customer_id as ${className} too`, exact: true });
    const [marked] = await Promise.all([waitForApi(page, { method: "POST", path: "/api/v1/assets/metadata" }), mark.click()]);
    expect(marked.status()).toBe(200);
    expect(marked.request().postDataJSON()).toEqual({ assetIds: [totalsCustomer.id], addClassificationIds: [classificationId] });
    await expect(page.getByText("Result marked")).toBeVisible();

    await expect(result).toHaveAttribute("data-mark", "carries");
    await expect(page.getByTestId(`rf__edge-c:${customer.id}:${totalsCustomer.id}`)).toHaveClass(/lineage-carries/);
    await expect(checks(1)).toBeVisible();
    await expect(mark).toHaveCount(0);
    await expect(panel).toBeFocused();
    await settled();
    expect(await view()).toBe(chosen);
    expect(await left(page, "order_totals")).toBe(was);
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

test("a result that does not need the classification is said so with a reason, leaves the results to check, and comes back when that is taken back", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "lineageexempt");
  const stamp = Date.now().toString(36);
  const className = `E2E Lacked ${stamp}`;
  const key = `e2e-lacked-${stamp}`;
  const reason = "An internal number of the shop.";
  let classificationId: number | undefined;
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    const customer = await columnOf(request, shop, "orders", "customer_id");
    const totalsCustomer = await columnOf(request, shop, "order_totals", "customer_id");
    classificationId = (await createClassification(request, shop.token, { key, name: className, color: "grape" })).id;
    await annotate(request, shop.token, customer, { classificationIds: [classificationId] });

    await login(page);
    throwaway = await createUserViaUi(page, "E2E Decider");
    await login(page, throwaway.email, throwaway.password);

    await page.goto(`/lineage?databaseId=${shop.databaseId}&colorBy=classification&colorClassification=${key}`);
    await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", "3");
    const checks = (count: number) => page.getByRole("button", { name: `Results to check (${count})`, exact: true });
    const pair = page.getByRole("button", { name: "orders.customer_id to order_totals.customer_id", exact: true });
    const panel = page.getByRole("region", { name: "Flow from orders.customer_id to order_totals.customer_id", exact: true });
    const decided = page.getByRole("list", { name: `Checked, ${className} not needed (1)`, exact: true });
    const result = row(page, "order_totals", "customer_id");
    await expect(result).toHaveAttribute("data-mark", "check");
    const view = () => page.locator(".react-flow__viewport").evaluate((element) => (element as HTMLElement).style.transform);
    const settled = () => page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))));
    await settled();
    const fitted = await view();
    await page.getByRole("button", { name: "Zoom In", exact: true }).click();
    await expect.poll(view).not.toBe(fitted);
    const chosen = await view();
    const was = await left(page, "order_totals");

    await checks(1).click();
    await pair.click();
    await panel.getByRole("button", { name: `It does not need ${className}…`, exact: true }).click();
    const dialog = await readyFormDialog(page, `order_totals.customer_id does not need ${className}`);
    await expect(dialog).toContainText(`order_totals.customer_id holds nothing that calls for ${className}`);
    await expect(dialog).toContainText("for the source orders.customer_id only: a new source is listed again. You can take it back.");
    await dialog.getByRole("textbox", { name: "Why (optional)" }).fill(reason);
    const [said] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/lineage/exemptions" }),
      dialog.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(said.status()).toBe(201);
    expect(said.request().postDataJSON()).toEqual({
      fromId: customer.id,
      toId: totalsCustomer.id,
      classificationId,
      note: reason,
    });
    const decisionId = ((await said.json()) as { id: number }).id;
    await expect(page.getByText("Taken off the results to check")).toBeVisible();

    await expect(result).not.toHaveAttribute("data-mark");
    await expect(checks(0)).toBeVisible();
    await expect(decided.getByRole("listitem")).toHaveCount(1);
    await expect(panel).toBeFocused();
    await expect(panel).toContainText(`Reason: ${reason}`);
    await expect(panel).toContainText(`Who decided: ${throwaway.name}`);
    await settled();
    expect(await view()).toBe(chosen);
    expect(await left(page, "order_totals")).toBe(was);

    // Kept: after a reload it is where it was put, reached through the list.
    await page.reload();
    await checks(0).click();
    await decided.getByRole("button", { name: "orders.customer_id to order_totals.customer_id", exact: true }).click();
    await expect(panel).toContainText(`Reason: ${reason}`);
    const takeBack = panel.getByRole("button", { name: "Take it back", exact: true });
    await takeBack.click();
    // Escape in the dialog closes the dialog and nothing under it.
    const asked = await readyDialog(page, "Take the decision back?");
    await page.keyboard.press("Escape");
    await expect(asked).toBeHidden();
    await expect(panel).toBeVisible();
    await expect(takeBack).toBeFocused();
    await takeBack.click();
    const confirm = await readyDialog(page, "Take the decision back?");
    const [takenBack] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/lineage/exemptions/${decisionId}` }),
      confirm.getByRole("button", { name: "Take it back", exact: true }).click(),
    ]);
    expect(takenBack.status()).toBe(204);
    await expect(page.getByText("Back among the results to check")).toBeVisible();

    await expect(result).toHaveAttribute("data-mark", "check");
    await expect(checks(1)).toBeVisible();
    await expect(decided).toHaveCount(0);
    await expect(panel).toBeFocused();
    await expect(panel.getByRole("button", { name: `It does not need ${className}…`, exact: true })).toBeVisible();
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

/** A second branch from `order_items`, two steps long: product_sales -> top_products. */
const FORK =
  "CREATE VIEW product_sales AS SELECT i.product_id, sum(i.quantity) AS sold FROM order_items i GROUP BY i.product_id;" +
  "CREATE VIEW top_products AS SELECT s.product_id, s.sold FROM product_sales s;";

/** Whether a table's box lies wholly inside the canvas, which cuts off what the view does not hold. */
const inSight = (page: Page, table: string) =>
  expect
    .poll(async () => {
      const canvas = await page.locator(".react-flow").boundingBox();
      const node = await box(page, table).boundingBox();
      if (!canvas || !node) return false;
      return (
        node.x >= canvas.x &&
        node.y >= canvas.y &&
        node.x + node.width <= canvas.x + canvas.width &&
        node.y + node.height <= canvas.y + canvas.height
      );
    }, `${table} is in sight`)
    .toBe(true);

test("one table of the lineage goes a step further on its own, and back", async ({ page, request }) => {
  const shop = await seedShop(request, "lineagemore", SECOND_STEP + FORK);
  try {
    const items = await tableOf(request, shop, "order_items");
    const totals = await tableOf(request, shop, "order_totals");
    const sales = await tableOf(request, shop, "product_sales");
    const upstreamSteps = page.getByRole("group", { name: "Steps towards the sources" });
    const downstreamSteps = page.getByRole("group", { name: "Steps towards the results" });
    const chip = (count: number) => page.getByText(`Tables opened one by one: ${count}`, { exact: true });
    /** The two lists of an address. */
    const openedIn = (url: URL) => [url.searchParams.getAll("upstreamOfId"), url.searchParams.getAll("downstreamOfId")];
    const expectOpened = (upstream: number[], downstream: number[]) =>
      expect(page).toHaveURL((url) => JSON.stringify(openedIn(url)) === JSON.stringify([upstream.map(String), downstream.map(String)]));
    const expectBoxes = async (...names: string[]) => {
      // The count first: the picture of before stays on screen until the new one is laid out.
      await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", String(names.length));
      for (const name of names) await expect(header(page, name)).toBeVisible();
    };

    await login(page);
    await page.goto(`/lineage?focusId=${items.id}&upstream=0&downstream=1`);
    await expectBoxes("order_items", "order_totals", "product_sales");
    await expect(box(page, "order_totals")).toContainText("Results not shown: 1");
    await expect(box(page, "order_totals")).toContainText("Sources not shown: 1");
    await expect(box(page, "product_sales")).toContainText("Results not shown: 1");

    // The number at the right edge: that table goes one step further, and nothing else does.
    await box(page, "order_totals").getByRole("button", { name: "Results not shown: 1. Show those of order_totals" }).click();
    await expectBoxes("order_items", "order_totals", "product_sales", "customer_totals");
    await expect(header(page, "top_products")).toHaveCount(0);
    await inSight(page, "order_totals");
    await inSight(page, "customer_totals");
    await expect(upstreamSteps).toContainText("0");
    await expect(downstreamSteps).toContainText("1");
    await expectOpened([], [totals.id]);

    // The number at its left edge: a source that is not on the way from the focus.
    await box(page, "order_totals").getByRole("button", { name: "Sources not shown: 1. Show those of order_totals" }).click();
    const five = ["order_items", "order_totals", "product_sales", "customer_totals", "orders"];
    await expectBoxes(...five);
    await expectOpened([totals.id], [totals.id]);
    // One table, opened on both sides.
    await expect(chip(1)).toBeVisible();

    await page.reload();
    await expectBoxes(...five);

    // By keyboard, from the panel of a table: one button, whose words change under the hands.
    await header(page, "product_sales").press("Enter");
    const panel = page.getByRole("region", { name: "Details of product_sales" });
    await panel.getByRole("button", { name: "Show the other results: 1", exact: true }).press("Enter");
    await expectBoxes(...five, "top_products");
    const hide = panel.getByRole("button", { name: "Hide the results shown from here", exact: true });
    await expect(hide).toBeFocused();
    await expect(chip(2)).toBeVisible();

    await page.keyboard.press("Enter");
    await expectBoxes(...five);
    await expect(header(page, "top_products")).toHaveCount(0);
    await expect(chip(1)).toBeVisible();
    await expect(panel.getByRole("button", { name: "Show the other results: 1", exact: true })).toBeFocused();
    await expectOpened([totals.id], [totals.id]);

    // Open it again, so that the link holds two tables in one list.
    await page.keyboard.press("Enter");
    await expectBoxes(...five, "top_products");

    await page.getByRole("button", { name: "Copy link" }).click();
    await expect(page.getByText("Link copied", { exact: true })).toBeVisible();
    const copied = new URL(await page.evaluate(() => navigator.clipboard.readText()));
    expect(copied.pathname).toBe("/lineage");
    expect(copied.searchParams.get("focusId")).toBe(String(items.id));
    expect(copied.searchParams.get("upstream")).toBe("0");
    expect(copied.searchParams.get("downstream")).toBe("1");
    expect(openedIn(copied)).toEqual([[String(totals.id)], [String(totals.id), String(sales.id)]]);

    await page.getByRole("button", { name: "Hide everything opened one by one" }).click();
    await expectBoxes("order_items", "order_totals", "product_sales");
    await expectOpened([], []);
    await expect(page.getByText(/^Tables opened one by one: /)).toHaveCount(0);
    // The chip is gone, and the keyboard is on the controls it stood among.
    await expect(page.locator(":focus").getByRole("group", { name: "Steps towards the sources" })).toBeVisible();
  } finally {
    await shop.cleanup();
  }
});
