import {
  createUserViaUi,
  deleteUserRow,
  expect,
  lastIntegrationClientsPage,
  login,
  readyDialog,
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
