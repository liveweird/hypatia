import { bearer, columnOf, createClient, mcpCall, revokeClient, seedShop, tableOf, withOwnApi } from "./catalog";
import { expect, login, openFilters, pickOption, test, uniqueText, waitForApi } from "./helpers";

// The boxes are compared by their place on the page, so the size of the window matters: the one the journey is written for.
test.use({ viewport: { width: 1280, height: 720 } });

// Owns: one throwaway database (e2e-suglinks-…) with its own source schema and one write key (revoked in `finally`). The switch of the
// graph lives in this browser context's localStorage.

type Edge = { sourceId: number; targetId: number; kind: string; count: number };

/** The graph of the one database, as the API draws it (the confirmed links only). */
async function confirmedEdges(request: import("@playwright/test").APIRequestContext, shop: { databaseId: number; token: string }): Promise<Edge[]> {
  const response = await request.get(`/api/v1/graph?level=TABLE&databaseId=${shop.databaseId}`, { headers: bearer(shop.token) });
  expect(response.status(), "read the graph").toBe(200);
  return ((await response.json()) as { edges: Edge[] }).edges;
}

test("links that an agent suggested are drawn on the graph only when asked, lead to exactly their suggestions, and are confirmed there by a person", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "suglinks");
  const agent = uniqueText("e2e-suglinks-agent");
  const writer = await createClient(request, shop.token, agent, "write");
  try {
    const where = `${shop.name}.${shop.schema}`;
    const orders = await tableOf(request, shop, "orders");
    const items = await tableOf(request, shop, "order_items");
    // A link a person entered (the database declares none between these two tables), which the agent then suggests to remove: its
    // line lies on the confirmed one, and a click must reach the suggestion, not the confirmed line under it.
    const payments = await tableOf(request, shop, "payments");
    const products = await tableOf(request, shop, "products");
    const amount = await columnOf(request, shop, "payments", "amount");
    const price = await columnOf(request, shop, "products", "price");
    const entered = await request.post("/api/v1/links", {
      headers: bearer(shop.token),
      data: { kind: "REFERENCES", sourceId: amount.id, targetId: price.id },
    });
    expect(entered.status(), "a person links the two columns").toBe(201);
    const linkId = ((await entered.json()) as { id: number }).id;
    // Two suggested links between the same two tables: one line on the graph at the level of tables, and two suggestions behind it.
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [
        { kind: "DERIVED_FROM", source: `${where}.orders.total`, target: `${where}.order_items.unit_price`, transformation: "AGGREGATED" },
        { kind: "DERIVED_FROM", source: `${where}.orders.status`, target: `${where}.order_items.quantity`, transformation: "AGGREGATED" },
      ],
    });
    expect(linked.isError, JSON.stringify(linked.data)).toBe(false);
    expect(linked.data).toMatchObject({ mode: "suggested", suggested: 2 });
    const removal = await mcpCall(request, writer.apiKey, "remove_link", { linkId });
    expect(removal.isError, JSON.stringify(removal.data)).toBe(false);
    expect(removal.data).toMatchObject({ mode: "suggested", suggested: 1 });
    // Nothing confirmed: the graph of the API does not know them (the shop's view has lineage of its own, between other tables).
    const ordersToItems = (edge: { kind: string; sourceId: number; targetId: number }) =>
      edge.kind === "DERIVED_FROM" && edge.sourceId === orders.id && edge.targetId === items.id;
    expect((await confirmedEdges(request, shop)).filter(ordersToItems)).toHaveLength(0);
    expect((await confirmedEdges(request, shop)).filter((edge) => edge.kind === "REFERENCES" && edge.sourceId === payments.id && edge.targetId === products.id)).toHaveLength(1);

    await login(page);
    await page.goto("/graph");
    await expect(page.getByRole("heading", { name: "Graph", exact: true })).toBeVisible();
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await page.keyboard.press("Escape");
    const canvas = page.locator(".react-flow[data-drawn-nodes]");
    await expect(canvas).toHaveAttribute("data-drawn-nodes", "6");
    const ordersBox = page.locator(".react-flow").getByRole("button", { name: /^orders\b/ });
    const itemsBox = page.locator(".react-flow").getByRole("button", { name: /^order_items\b/ });
    const paymentsBox = page.locator(".react-flow").getByRole("button", { name: /^payments\b/ });
    const productsBox = page.locator(".react-flow").getByRole("button", { name: /^products\b/ });

    // Off at first: nothing suggested is on the page.
    const switchOf = page.getByRole("switch", { name: "Show suggested links" });
    await expect(switchOf).not.toBeChecked();
    await expect(page.getByRole("region", { name: "Suggested links" })).toHaveCount(0);
    await expect(page.getByText("Suggested addition")).toHaveCount(0);
    const boxes = async () => ({
      canvas: await canvas.boundingBox(),
      orders: await ordersBox.boundingBox(),
      items: await itemsBox.boundingBox(),
      payments: await paymentsBox.boundingBox(),
      products: await productsBox.boundingBox(),
    });
    const before = await boxes();

    // On: the line is drawn and listed, the legend explains it, and no box has moved.
    await switchOf.click();
    await expect(switchOf).toBeChecked();
    const list = page.getByRole("region", { name: "Suggested links" });
    const line = list.getByRole("link", { name: "orders to order_items: Lineage, suggested to add, 2 suggestions", exact: true });
    await expect(line).toBeVisible();
    await expect(page.getByText("+ Suggested addition")).toBeVisible();
    await expect(canvas).toHaveAttribute("data-drawn-nodes", "6");
    // Nothing moved on the page, the canvas included: the legend and the notes are laid over it, not above it.
    expect(await boxes()).toEqual(before);
    // Nothing is decided on the graph.
    await expect(list.getByRole("button")).toHaveCount(0);

    // It is remembered, and it is part of the address.
    await expect(page).toHaveURL(/suggestedLinks=true/);
    await page.reload();
    await expect(page.getByRole("switch", { name: "Show suggested links" })).toBeChecked();
    await expect(line).toBeVisible();

    // A click on the removal line, which lies on the confirmed one, is the suggestion's: the pointer at a point of the line hits it
    // (not the confirmed line under it), and the click leads to the one suggestion behind it.
    // The canvas reaches below a window 720 high: the pointer can only meet what is in view.
    await canvas.evaluate((element) => element.scrollIntoView({ block: "center" }));
    const removalLine = page.getByTestId(`rf__edge-suggested:REFERENCES:REMOVE:${payments.id}:${products.id}`);
    const point = await removalLine.locator(".react-flow__edge-interaction").evaluate((element) => {
      const path = element as unknown as SVGPathElement;
      const at = path.getPointAtLength(path.getTotalLength() * 0.35);
      const matrix = path.getScreenCTM() as DOMMatrix;
      return { x: at.x * matrix.a + at.y * matrix.c + matrix.e, y: at.x * matrix.b + at.y * matrix.d + matrix.f };
    });
    const hit = await page.evaluate(
      ({ x, y }) => document.elementFromPoint(x, y)?.closest("[data-testid^='rf__edge-']")?.getAttribute("data-testid") ?? null,
      point,
    );
    expect(hit, "the suggested line is what the pointer meets").toBe(`rf__edge-suggested:REFERENCES:REMOVE:${payments.id}:${products.id}`);
    await page.mouse.click(point.x, point.y);
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: `Stop filtering by ${where}.payments`, exact: true })).toBeVisible();
    const ofRemoval = page.getByRole("table", { name: "Suggestions", exact: true });
    await expect(ofRemoval).toHaveAttribute("aria-busy", "false");
    await expect(ofRemoval.getByRole("row", { name: new RegExp(`key ${agent}`) })).toHaveCount(1);
    await page.goBack();
    await expect(page.getByRole("switch", { name: "Show suggested links" })).toBeChecked();
    await expect(line).toBeVisible();

    // The line leads to the Suggestions page with exactly the two suggestions behind it, named by the API.
    await line.click();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: `Stop filtering by ${where}.orders`, exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: `Stop filtering by ${where}.order_items`, exact: true })).toBeVisible();
    const table = page.getByRole("table", { name: "Suggestions", exact: true });
    await expect(table).toHaveAttribute("aria-busy", "false");
    await expect(table.getByRole("row", { name: new RegExp(`key ${agent}`) })).toHaveCount(2);

    // A person decides there: both are approved, and the graph shows the link as confirmed and the suggested line gone.
    await table.getByRole("checkbox", { name: "Select all 2 for orders", exact: true }).check();
    const bar = page.getByRole("region", { name: "Decide on the selected suggestions" });
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      bar.getByRole("button", { name: "Approve 2", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("2 suggestions approved.");
    const confirmed = (await confirmedEdges(request, shop)).filter(ordersToItems);
    expect(confirmed).toEqual([expect.objectContaining({ sourceId: orders.id, targetId: items.id, count: 2 })]);
    await page.goto("/graph");
    await expect(page.getByRole("switch", { name: "Show suggested links" })).toBeChecked();
    await expect(canvas).toBeVisible();
    // The approved line is gone from what is suggested; the removal still waits, so its line stays.
    const after = page.getByRole("region", { name: "Suggested links" });
    await expect(after.getByRole("link", { name: /^orders to order_items:/ })).toHaveCount(0);
    await expect(after.getByRole("link", { name: /^payments to products: .*suggested to remove/ })).toHaveCount(1);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});
