import type { Locator, Page } from "@playwright/test";
import { bearer, columnOf, mcpCall, revokeClient, seedShop, type Seeded, withOwnApi } from "./catalog";
import {
  createUserViaUi,
  deleteUserRow,
  expect,
  lastIntegrationClientsPage,
  login,
  pickOption,
  readyDialog,
  readyFormDialog,
  test,
  uniqueText,
  waitForApi,
} from "./helpers";

test("an administrator creates a client whose key speaks MCP, non-admin access is hidden, and revoking rejects the key", async ({ page, request }) => {
  let clientId: number | null = null;
  let userId: number | null = null;

  try {
    await login(page);
    const regular = await createUserViaUi(page, "E2E Integration User");
    userId = regular.id;

    const clientName = uniqueText("e2e-mcp");
    await page.goto("/integration-clients");
    await page.getByRole("textbox", { name: "Client name" }).fill(clientName);
    await page.getByRole("combobox", { name: "Scope" }).click();
    await page.getByRole("option", { name: "Write, with approval", exact: true }).click();
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/integration-clients" }),
      page.getByRole("button", { name: "Add client" }).click(),
    ]);
    expect(created.status()).toBe(201);
    const createdBody = (await created.json()) as { client: { id: number; scope: string }; apiKey: string };
    clientId = createdBody.client.id;
    expect(createdBody.apiKey).toMatch(/^hypatia_int_/);
    expect(createdBody.client.scope).toBe("write");
    await page.getByRole("button", { name: "Show password" }).click();
    await expect(page.locator("code")).toHaveText(createdBody.apiKey);
    const desktop = page.viewportSize();
    await page.setViewportSize({ width: 390, height: 844 });
    await expect(page.getByRole("button", { name: "Copy API key", exact: true })).toBeInViewport();
    await expect(page.getByRole("button", { name: "Hide password", exact: true })).toBeInViewport();
    expect(await page.locator("code").evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
    if (desktop) await page.setViewportSize(desktop);

    const listed = await request.post("/integration/mcp", {
      headers: { Authorization: `Bearer ${createdBody.apiKey}`, Accept: "application/json, text/event-stream" },
      data: { jsonrpc: "2.0", id: 1, method: "tools/list" },
    });
    expect(listed.status()).toBe(200);
    const tools = ((await listed.json()) as { result: { tools: Array<{ name: string }> } }).result.tools.map((tool) => tool.name);
    // A write key is offered the write tools besides the read ones (what it enters then waits for approval).
    expect(tools).toEqual(expect.arrayContaining(["search_assets", "annotate_assets"]));

    await login(page, regular.email, regular.password);
    await expect(page.getByRole("link", { name: "Integration clients" })).toHaveCount(0);
    await page.goto("/integration-clients");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();

    await login(page);
    await page.goto("/integration-clients");
    await expect(page.getByText(/ total$/)).toBeVisible();
    await expect(page.getByText(createdBody.apiKey, { exact: true })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Show password" })).toHaveCount(0);
    await lastIntegrationClientsPage(page);
    const row = page.getByRole("row").filter({ hasText: clientName });
    await expect(row.getByText("Write, with approval", { exact: true })).toBeVisible();
    await expect(row.getByRole("link", { name: `Suggestions of the API key ${clientName}`, exact: true })).toBeVisible();
    await row.getByRole("button", { name: `Revoke API key for ${clientName}`, exact: true }).click();
    const dialog = await readyDialog(page, "Revoke this API key?");
    const [revoked] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/integration-clients/${clientId}/revoke` }),
      dialog.getByRole("button", { name: "Revoke", exact: true }).click(),
    ]);
    expect(revoked.status()).toBe(204);
    await expect(dialog).not.toBeVisible();
    clientId = null;

    // A revoked key keeps what it suggested, waiting for a person: its row still leads there, with the key as the filter.
    await expect(row.getByRole("button", { name: `Revoke API key for ${clientName}`, exact: true })).toHaveCount(0);
    await row.getByRole("link", { name: `Suggestions of the API key ${clientName}`, exact: true }).click();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toBeVisible();
    // The key is in the address by its id only.
    await expect(page).toHaveURL((url) => url.pathname === "/suggestions" && /^\d+$/.test(url.searchParams.get("clientId") ?? ""));
    await expect(page.getByRole("button", { name: `Stop filtering by ${clientName}`, exact: true })).toBeVisible();

    const rejected = await request.post("/integration/mcp", {
      headers: { Authorization: `Bearer ${createdBody.apiKey}`, Accept: "application/json, text/event-stream" },
      data: { jsonrpc: "2.0", id: 1, method: "tools/list" },
    });
    expect(rejected.status()).toBe(401);

    await deleteUserRow(page, regular.name);
    userId = null;
  } finally {
    if (clientId !== null || userId !== null) {
      await login(page);
      const token = await page.evaluate(() => localStorage.getItem("hypatia.auth.token"));
      if (!token) throw new Error("admin cleanup session has no access token");
      const headers = { Authorization: `Bearer ${token}` };
      if (clientId !== null) {
        const revoke = await request.post(`/api/v1/integration-clients/${clientId}/revoke`, { headers });
        expect([204, 409]).toContain(revoke.status());
      }
      if (userId !== null) {
        const remove = await request.delete(`/api/v1/users/${userId}`, { headers });
        expect([204, 404]).toContain(remove.status());
      }
    }
  }
});

/** Picks one database in the form's list of chosen databases, and leaves the list so that its dropdown covers nothing. */
async function chooseDatabase(page: Page, list: Locator, name: string) {
  await pickOption(page, list, name, { type: true });
  await list.press("Tab");
}

/** One of the two questions of a key's access ("Sees", "Changes"): their answers carry the same labels. */
function question(form: Page | Locator, label: "Sees" | "Changes") {
  return form.getByRole("radiogroup", { name: label, exact: true });
}

test("an administrator limits a key to one of two databases and then changes what the same key sees and changes", async ({ page, request }) => {
  // Two imports before the journey starts.
  test.setTimeout(120_000);
  const seen = await seedShop(request, "reach-seen");
  let hidden: Seeded | undefined;
  let clientId: number | undefined;
  try {
    hidden = await seedShop(request, "reach-hidden");
    const headers = bearer(seen.token);
    const seenColumn = `${seen.name}.${seen.schema}.orders.total`;
    const hiddenColumn = `${hidden.name}.${hidden.schema}.order_items.unit_price`;
    // A link from the one database into the other: orders.total is derived from the other shop's unit price.
    const linked = await request.post("/api/v1/links", {
      headers,
      data: {
        kind: "DERIVED_FROM",
        sourceId: (await columnOf(request, seen, "orders", "total")).id,
        targetId: (await columnOf(request, hidden, "order_items", "unit_price")).id,
      },
    });
    expect(linked.status()).toBe(201);

    // The administrator creates a key that reads, and sees only the first database.
    await login(page);
    await page.goto("/integration-clients");
    const clientName = uniqueText("e2e-reach");
    await page.getByRole("textbox", { name: "Client name" }).fill(clientName);
    await question(page, "Sees").getByRole("radio", { name: "Only the chosen databases" }).check();
    await chooseDatabase(page, page.getByRole("combobox", { name: "Databases it sees" }), seen.name);
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/integration-clients" }),
      page.getByRole("button", { name: "Add client" }).click(),
    ]);
    expect(created.status()).toBe(201);
    const { client, apiKey } = (await created.json()) as { client: { id: number }; apiKey: string };
    clientId = client.id;
    expect(client).toMatchObject({ scope: "read", seesAll: false, seesDatabaseIds: [seen.databaseId] });
    await lastIntegrationClientsPage(page);
    const row = page.getByRole("row").filter({ hasText: clientName });
    await expect(row.getByText("Sees 1", { exact: true })).toBeVisible();

    const call = (tool: string, args: object) => mcpCall(request, apiKey, tool, args);
    const read = (path: string) => call("get_asset", { path });
    const describe = (path: string) => call("annotate_assets", { items: [{ path, description: "Written by the limited agent" }] });
    const databaseNames = async () => {
      const listed = await call("list_databases", {});
      expect(listed.data.total).toBe(listed.data.items.length);
      return (listed.data.items as { name: string }[]).map((database) => database.name).sort();
    };

    // The key finds the one database and not the other: the link into the other is only a number.
    expect(await databaseNames()).toEqual([seen.name]);
    const own = await read(seenColumn);
    expect(own.isError, JSON.stringify(own.data)).toBe(false);
    expect(own.data.linksOutside).toBe(1);
    expect(own.data.links).toBeUndefined();
    expect(JSON.stringify(own.data)).not.toContain(hidden.name);
    // A path into the other database is answered word for word as a path into a database that does not exist.
    const madeUp = uniqueText("e2e-reach-none");
    const missing = await read(hiddenColumn.replace(hidden.name, madeUp));
    expect(missing).toMatchObject({ isError: true, data: { code: "NOT_FOUND" } });
    expect(missing.data.message).toContain(madeUp);
    const unseen = await read(hiddenColumn);
    expect(unseen.isError).toBe(true);
    expect(unseen.data).toEqual({ ...missing.data, message: missing.data.message.replace(madeUp, hidden.name) });
    expect(await describe(seenColumn)).toMatchObject({ isError: true, data: { code: "FORBIDDEN" } });

    const edit = async () => {
      await row.getByRole("button", { name: `Edit access of the API key ${clientName}`, exact: true }).click();
      return readyFormDialog(page, `Access of the API key “${clientName}”`);
    };
    const chooseScope = async (dialog: Locator, scope: string) => {
      await dialog.getByRole("combobox", { name: "Scope" }).click();
      await page.getByRole("option", { name: scope, exact: true }).click();
    };
    const save = async (dialog: Locator) => {
      const [saved] = await Promise.all([
        waitForApi(page, { method: "PUT", path: `/api/v1/integration-clients/${client.id}/access` }),
        dialog.getByRole("button", { name: "Save", exact: true }).click(),
      ]);
      return saved.status();
    };

    // The same key may now write, but no database is chosen for it to change.
    let dialog = await edit();
    await chooseScope(dialog, "Write, with approval");
    await question(dialog, "Changes").getByRole("radio", { name: "Only the chosen databases" }).check();
    await expect(dialog.getByText("No database is chosen: the key changes nothing.")).toBeVisible();
    expect(await save(dialog)).toBe(204);
    await expect(dialog).not.toBeVisible();
    await expect(row.getByText("Sees 1, changes nothing", { exact: true })).toBeVisible();
    const unchangeable = await describe(seenColumn);
    expect(unchangeable).toMatchObject({ isError: true, data: { code: "FORBIDDEN" } });
    expect(unchangeable.data.message).toContain(`sees ${seenColumn} but may not change it`);
    expect(await read(hiddenColumn)).toMatchObject({ isError: true, data: { code: "NOT_FOUND" } });

    // It is given the second database to see, and the first one to change.
    dialog = await edit();
    await chooseDatabase(page, dialog.getByRole("combobox", { name: "Databases it sees" }), hidden.name);
    await chooseDatabase(page, dialog.getByRole("combobox", { name: "Databases it changes" }), seen.name);
    expect(await save(dialog)).toBe(204);
    await expect(dialog).not.toBeVisible();
    await expect(row.getByText("Sees 2, changes 1", { exact: true })).toBeVisible();
    expect(await databaseNames()).toEqual([hidden.name, seen.name]);
    const both = await read(seenColumn);
    expect(both.data.links).toEqual([expect.objectContaining({ source: seenColumn, target: hiddenColumn })]);
    expect(both.data.linksOutside).toBeUndefined();
    expect(await describe(seenColumn)).toMatchObject({ isError: false, data: { mode: "suggested", suggested: 1 } });
    const notGiven = await describe(hiddenColumn);
    expect(notGiven).toMatchObject({ isError: true, data: { code: "FORBIDDEN" } });
    expect(notGiven.data.message).toContain(`sees ${hiddenColumn} but may not change it`);

    // The access changes while the dialog is open: the save writes nothing, and the form shows the key as it is now.
    dialog = await edit();
    // Two databases it sees and one it changes, as chosen above.
    await expect(dialog.locator(".mantine-Pill-root")).toHaveCount(3);
    const current = await request.get(`/api/v1/integration-clients/${client.id}`, { headers });
    const { accessRevision } = (await current.json()) as { accessRevision: number };
    const meanwhile = await request.put(`/api/v1/integration-clients/${client.id}/access`, {
      headers,
      data: {
        scope: "write",
        seesAll: false,
        seesDatabaseIds: [seen.databaseId],
        changesAll: true,
        changesDatabaseIds: [],
        revision: accessRevision,
      },
    });
    expect(meanwhile.status()).toBe(204);
    await chooseScope(dialog, "Write, without approval");
    expect(await save(dialog)).toBe(409);
    await expect(dialog.getByRole("alert")).toContainText("The key’s access changed meanwhile. The form now shows it as it is.");
    await expect(dialog.getByRole("combobox", { name: "Scope" })).toHaveValue("Write, with approval");
    await expect(question(dialog, "Changes").getByRole("radio", { name: "Everything it sees" })).toBeChecked();
    await expect(dialog.locator(".mantine-Pill-root")).toHaveText([seen.name]);

    // Checked and saved again, it is the key's access: at its next request the second database is gone and it applies at once.
    await chooseScope(dialog, "Write, without approval");
    expect(await save(dialog)).toBe(204);
    await expect(dialog).not.toBeVisible();
    await expect(row.getByText("Sees 1, changes 1", { exact: true })).toBeVisible();
    expect(await databaseNames()).toEqual([seen.name]);
    expect(await describe(seenColumn)).toMatchObject({ isError: false, data: { mode: "applied", changed: 1 } });
    expect(await read(hiddenColumn)).toMatchObject({ isError: true, data: { code: "NOT_FOUND" } });
  } finally {
    const created = clientId;
    if (created !== undefined) await withOwnApi((api, token) => revokeClient(api, token, created));
    await hidden?.cleanup();
    await seen.cleanup();
  }
});
