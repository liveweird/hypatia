import type { APIRequestContext, Locator } from "@playwright/test";
import { bearer, columnOf, createClient, mcpCall, revokeClient, seedShop, withOwnApi } from "./catalog";
import { cardOf, expect, login, openSuggestionsOf, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";

// Owns: one throwaway database (e2e-lineage-method-…) with its own source schema and one write key (revoked in `finally`). The
// Suggestions page is workspace-wide, so the journey narrows it to its own database, which the page then remembers.

type ReadLink = { id: number; transformation: string | null; note: string | null };

/** The links of a column as the catalog has them now. */
async function linksOf(request: APIRequestContext, token: string, assetId: number): Promise<ReadLink[]> {
  const response = await request.get(`/api/v1/assets/${assetId}/links`, { headers: bearer(token) });
  expect(response.status(), "read the links").toBe(200);
  return ((await response.json()) as { items: ReadLink[] }).items;
}

/** One row of the list by what it does, where, and whose it is. */
function rowOf(table: Locator, what: string, where: string, key: string): Locator {
  return table.getByRole("row", { name: `${what}: ${where}, key ${key}` });
}

/** A label and its value as the page puts them together: no space between the two elements in the text of the row. */
function said(label: string, value: string): RegExp {
  const escape = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  return new RegExp(`${escape(label)}\\s*${escape(value)}`);
}

test("lineage an agent read from code is approved, corrected under the same link and kept when its removal is rejected", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "lineage-method");
  const agent = uniqueText("e2e-lineage-reader");
  const writer = await createClient(request, shop.token, agent, "write");
  // The note as `describe_lineage_method` asks for it: what the result means, an empty line, where in the code it was found.
  const foundIn = "Found in the code of e2e-checkout:";
  const oldMeaning = "The price of the ordered line, kept on the order";
  const oldPlace = `${foundIn} src/orders/place.ts, placeOrder`;
  const oldNote = `${oldMeaning}\n\n${oldPlace}`;
  const newMeaning = "What the customer owes for the order, the prices of its lines summed";
  const newPlace = `${foundIn} src/orders/totals.ts, sumLines`;
  const newNote = `${newMeaning}\n\n${newPlace}`;
  const reason = "The nightly recount still writes this column";
  try {
    const where = `${shop.name}.${shop.schema}`;
    const total = await columnOf(request, shop, "orders", "total");
    const added = await mcpCall(request, writer.apiKey, "add_links", {
      links: [{ kind: "DERIVED_FROM", source: `${where}.orders.total`, target: `${where}.order_items.unit_price`, transformation: "COPY", note: oldNote }],
    });
    expect(added.isError, JSON.stringify(added.data)).toBe(false);
    expect(added.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 1 });

    // A person reads the suggestion and approves it.
    await login(page);
    const table = await openSuggestionsOf(page, shop);
    const addition = rowOf(table, "Add a link", "orders.total", agent);
    await expect(addition).toContainText("Ready");
    await expect(addition).toContainText(said("Note:", oldMeaning));
    await expect(addition).toContainText(oldPlace);
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      addition.getByRole("button", { name: "Approve: Add a link, orders.total", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(200);
    const report = page.getByRole("group", { name: "What the decision did" });
    await expect(report).toContainText("1 suggestion approved.");

    // The agent finds its link again by the application's line in the note, and corrects both the note and the transformation.
    const listing = { within: shop.name, kind: "DERIVED_FROM", noteContains: foundIn };
    const listed = await mcpCall(request, writer.apiKey, "list_links", listing);
    expect(listed.isError, JSON.stringify(listed.data)).toBe(false);
    expect(listed.data.total).toBe(1);
    expect(listed.data.items[0]).toMatchObject({ kind: "DERIVED_FROM", transformation: "COPY", note: oldNote });
    const linkId = listed.data.items[0].linkId as number;
    const corrected = await mcpCall(request, writer.apiKey, "update_links", {
      links: [{ linkId, transformation: "AGGREGATED", note: newNote }],
    });
    expect(corrected.isError, JSON.stringify(corrected.data)).toBe(false);
    expect(corrected.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 1 });

    // The page says what would change, from what to what.
    await page.goto("/suggestions");
    const correction = rowOf(table, "Correct a link", "orders.total", agent);
    await expect(correction).toContainText("Ready");
    await expect(correction.getByRole("link", { name: /order_items\.unit_price$/ })).toBeVisible();
    await expect(correction).toContainText("What happens to the data: from Copied as is to Aggregated");
    await expect(correction).toContainText(said("Note:", newMeaning));
    await expect(correction).toContainText(newPlace);
    await expect(correction).toContainText(said("Now:", oldMeaning));
    await expect(correction).toContainText(oldPlace);

    // Until a person decides, the catalog still says the old, on the column's page too.
    expect(await linksOf(request, shop.token, total.id)).toEqual([expect.objectContaining({ id: linkId, transformation: "COPY", note: oldNote })]);
    await page.goto(`/assets/${total.id}`);
    const links = cardOf(page, "Relationships");
    await expect(links).toContainText("Copied as is");
    await expect(links).toContainText(oldMeaning);
    await expect(links).not.toContainText(newMeaning);

    await page.goto("/suggestions");
    const [accepted] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      correction.getByRole("button", { name: "Approve: Correct a link, orders.total", exact: true }).click(),
    ]);
    expect(accepted.status()).toBe(200);
    await expect(report).toContainText("1 suggestion approved.");

    // The same link, with the new words.
    expect(await linksOf(request, shop.token, total.id)).toEqual([
      expect.objectContaining({ id: linkId, transformation: "AGGREGATED", note: newNote }),
    ]);
    await page.goto(`/assets/${total.id}`);
    await expect(links.getByRole("link", { name: /order_items\.unit_price$/ })).toBeVisible();
    await expect(links.getByText("Aggregated", { exact: true })).toBeVisible();
    await expect(links).toContainText(newMeaning);
    await expect(links).toContainText(newPlace);
    await expect(links).not.toContainText(oldMeaning);
    // The history says what the link said before the correction, and what it says now.
    const history = cardOf(page, "History");
    await expect(history).toContainText("Link changed");
    await expect(history).toContainText("What happens to the data: Copied as is → Aggregated");
    await expect(history).toContainText(said("Before:", oldMeaning));
    await expect(history).toContainText(oldPlace);
    await expect(history).toContainText(said("After:", newMeaning));
    await expect(history).toContainText(newPlace);
    const reread = await mcpCall(request, writer.apiKey, "list_links", listing);
    expect(reread.data.items).toEqual([expect.objectContaining({ linkId, transformation: "AGGREGATED", note: newNote })]);

    // The agent no longer finds the flow and suggests the removal; the person knows better and says why.
    const removal = await mcpCall(request, writer.apiKey, "remove_link", { linkId });
    expect(removal.isError, JSON.stringify(removal.data)).toBe(false);
    expect(removal.data).toMatchObject({ mode: "suggested", suggested: 1, pending: 1 });
    await page.goto("/suggestions");
    const removing = rowOf(table, "Remove a link", "orders.total", agent);
    // The row shows the note that would go with the link.
    await expect(removing).toContainText(said("Note on the link:", newMeaning));
    await expect(removing).toContainText(newPlace);
    await removing.getByRole("button", { name: "Reject: Remove a link, orders.total", exact: true }).click();
    const dialog = await readyFormDialog(page, "Reject 1 suggestion");
    await dialog.getByRole("textbox", { name: "Reason (optional)" }).fill(reason);
    const [rejected] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/reject" }),
      dialog.getByRole("button", { name: "Reject 1", exact: true }).click(),
    ]);
    expect(rejected.status()).toBe(200);
    await expect(report).toContainText("1 suggestion rejected.");
    await expect(removing).toHaveCount(0);

    // The link stays, and the agent reads why.
    expect(await linksOf(request, shop.token, total.id)).toEqual([
      expect.objectContaining({ id: linkId, transformation: "AGGREGATED", note: newNote }),
    ]);
    await page.goto(`/assets/${total.id}`);
    await expect(links.getByRole("link", { name: /order_items\.unit_price$/ })).toBeVisible();
    await expect(links).toContainText(newMeaning);
    const refused = await mcpCall(request, writer.apiKey, "list_suggestions", { within: shop.name, status: "REJECTED" });
    expect(refused.data.items).toEqual([expect.objectContaining({ action: "REMOVE", status: "REJECTED", reason })]);

    // Once a person removes it after all, the history still has the whole note.
    const gone = await request.delete(`/api/v1/links/${linkId}`, { headers: bearer(shop.token) });
    expect(gone.status(), "remove the link").toBe(204);
    await page.reload();
    await expect(history).toContainText("Link removed");
    await expect(history).toContainText(said("Its note:", newMeaning));
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});
