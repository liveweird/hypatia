import type { APIRequestContext, Browser, Page } from "@playwright/test";
import { apiLogin, bearer, createRegularUser, deleteUser, importDatabase, seedShop, tableOf, type Seeded } from "./catalog";
import { expect, login, readyDialog, test, uniqueText } from "./helpers";
import { changeSource } from "../stack";

// Owns: one throwaway database (e2e-positions-…) with its own source schema, and two throwaway people. What they arranged goes with
// their accounts and with the database, all removed in `finally`.

type Place = { x: number; y: number };
type Places = Record<string, Place>;

const BOX = { width: 200 };
const drawn = (page: Page) => page.locator(".react-flow[data-drawn-nodes]");
const box = (page: Page, name: string) => page.locator(".react-flow").getByRole("button", { name: new RegExp(`^${name}\\b`) });
const reset = (page: Page) => page.getByRole("button", { name: "Back to automatic layout", exact: true });
const details = (page: Page, name: string) => page.getByRole("region", { name: `Details of ${name}` });

/** Where each box is in the picture itself, whatever the zoom and however the view was fitted. */
async function places(page: Page): Promise<Places> {
  return page.locator(".react-flow__node").evaluateAll((nodes) => {
    const found: Record<string, { x: number; y: number }> = {};
    for (const node of nodes) {
      const button = node.querySelector("button, [role=button]");
      if (!button) continue; // a frame
      const at = new DOMMatrixReadOnly(getComputedStyle(node).transform);
      found[(node as HTMLElement).dataset.id ?? ""] = { x: Math.round(at.m41), y: Math.round(at.m42) };
    }
    return found;
  });
}

async function openGraph(page: Page, shop: Seeded, boxes: number): Promise<Places> {
  await page.goto(`/graph?databaseId=${shop.databaseId}&level=TABLE`);
  await expect(drawn(page)).toHaveAttribute("data-drawn-nodes", String(boxes));
  await expect(page.locator(".react-flow__node").getByRole("button")).toHaveCount(boxes);
  return places(page);
}

/** Takes a box by its middle and lets it go elsewhere on the screen. */
async function drag(page: Page, name: string, right: number, down: number) {
  const at = (await box(page, name).boundingBox())!;
  const [x, y] = [at.x + at.width / 2, at.y + at.height / 2];
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + right, y + down, { steps: 12 });
  await page.mouse.up();
}

async function kept(request: APIRequestContext, token: string, shop: Seeded): Promise<Places> {
  const response = await request.get("/api/v1/graph/positions?level=TABLE", { headers: bearer(token) });
  expect(response.status(), "read the positions").toBe(200);
  const { positions } = (await response.json()) as { positions: ({ assetId: number; databaseId: number } & Place)[] };
  return Object.fromEntries(positions.filter((p) => p.databaseId === shop.databaseId).map((p) => [String(p.assetId), { x: p.x, y: p.y }]));
}

async function inAnotherBrowser(browser: Browser, email: string, password: string, work: (page: Page) => Promise<void>) {
  const context = await browser.newContext();
  try {
    const page = await context.newPage();
    await login(page, email, password);
    await work(page);
  } finally {
    await context.close();
  }
}

test("tables a person arranged on the graph stay after a reload and in another browser, a new table is put beside them, and one button puts the database back to automatic", async ({
  page,
  browser,
  request,
}) => {
  // Three more browsers, an import and six visits to the graph.
  test.setTimeout(150_000);
  const shop = await seedShop(request, "positions");
  const people: number[] = [];
  const person = async (name: string) => {
    const created = await createRegularUser(request, shop.token, uniqueText(name));
    people.push(created.id);
    return created;
  };
  try {
    const ann = await person("e2e-arranger");
    const bob = await person("e2e-onlooker");
    const annToken = await apiLogin(request, ann.email, ann.password);
    await login(page, ann.email, ann.password);

    // Nothing is arranged: the button says so, and a click on a box opens it and keeps nothing.
    const automatic = await openGraph(page, shop, 6);
    await expect(reset(page)).toBeDisabled();
    await expect(reset(page)).toHaveAccessibleDescription(/Nothing shown here is arranged yet/);
    await box(page, "orders").click();
    await expect(details(page, "orders")).toBeVisible();
    await page.keyboard.press("Escape");
    expect(await places(page)).toEqual(automatic);
    expect(await kept(request, annToken, shop)).toEqual({});

    // One box is dragged: it alone moves, no panel opens, and the whole database is kept as it is on screen.
    const id = String((await tableOf(request, shop, "orders")).id);
    const open = await page.getByRole("region", { name: /^Details of / }).count();
    await drag(page, "orders", 70, 45);
    await expect(page.getByText(/The tables of this database now stay where they are/)).toBeVisible();
    const arranged = await places(page);
    expect(arranged[id].x).toBeGreaterThan(automatic[id].x + 30);
    expect(arranged[id].y).toBeGreaterThan(automatic[id].y + 20);
    expect({ ...arranged, [id]: null }).toEqual({ ...automatic, [id]: null });
    expect(await page.getByRole("region", { name: /^Details of / }).count()).toBe(open);
    await expect.poll(() => kept(request, annToken, shop)).toEqual(arranged);
    await expect(reset(page)).toBeEnabled();

    // The same after a reload and in another browser; another person sees the automatic picture.
    expect(await openGraph(page, shop, 6)).toEqual(arranged);
    await inAnotherBrowser(browser, ann.email, ann.password, async (other) => expect(await openGraph(other, shop, 6)).toEqual(arranged));
    await inAnotherBrowser(browser, bob.email, bob.password, async (other) => {
      expect(await openGraph(other, shop, 6)).toEqual(automatic);
      await expect(reset(other)).toBeDisabled();
    });

    // By keyboard, and with the buttons of the panel.
    await box(page, "orders").focus();
    await page.keyboard.press("Enter");
    await expect(details(page, "orders")).toBeVisible();
    for (let step = 0; step < 3; step++) await page.keyboard.press("ArrowRight");
    await details(page, "orders").getByRole("button", { name: "Move down", exact: true }).click();
    const moved = { ...arranged, [id]: { x: arranged[id].x + 15, y: arranged[id].y + 40 } };
    await expect.poll(() => places(page)).toEqual(moved);
    await expect.poll(() => kept(request, annToken, shop)).toEqual(moved);
    await box(page, "orders").focus();
    await page.keyboard.press("Escape");
    await expect(details(page, "orders")).toBeHidden();

    // A table that an import brings stands to the right of everything that is kept.
    changeSource(shop.schema, "CREATE TABLE refunds (id bigint PRIMARY KEY)");
    await importDatabase(request, shop.token, shop.databaseId);
    const grown = await openGraph(page, shop, 7);
    const [added] = Object.keys(grown).filter((key) => !(key in moved));
    expect(grown).toEqual({ ...moved, [added]: grown[added] });
    expect(grown[added].x).toBeGreaterThanOrEqual(Math.max(...Object.values(moved).map((at) => at.x)) + BOX.width);

    // Around one table the picture is automatic and says so.
    await page.goto(`/graph?focusId=${id}&level=TABLE`);
    await expect(page.getByText("Around one asset the layout is automatic, so nodes cannot be moved.")).toBeVisible();
    await expect(box(page, "orders")).toBeVisible();
    const around = await places(page);
    await drag(page, "orders", 70, 45);
    expect(await places(page)).toEqual(around);
    expect(await kept(request, annToken, shop)).toEqual(moved);

    // Back to automatic, after a question that names how many.
    await openGraph(page, shop, 7);
    await reset(page).click();
    const dialog = await readyDialog(page, "Go back to the automatic layout?");
    await expect(dialog.getByText(/Nodes whose position will be forgotten: 6\b/)).toBeVisible();
    await dialog.getByRole("button", { name: "Forget positions", exact: true }).click();
    await expect.poll(() => kept(request, annToken, shop)).toEqual({});
    await expect(reset(page)).toBeDisabled();
    await inAnotherBrowser(browser, bob.email, bob.password, async (other) => {
      const untouched = await openGraph(other, shop, 7);
      await expect.poll(() => places(page)).toEqual(untouched);
    });
  } finally {
    for (const userId of people) await deleteUser(userId);
    await shop.cleanup();
  }
});
