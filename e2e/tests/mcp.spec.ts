import { bearer, columnOf, createClient, mcpCall, revokeClient, seedShop, withOwnApi } from "./catalog";
import { cardOf, expect, login, test, uniqueText } from "./helpers";

// Owns: one throwaway database (e2e-agent-…) with its own source schema, a trusted-scope and a read-scope integration
// client (revoked in `finally`) and the Redis-style database the agent imports (deleted in `finally`); the second journey owns
// its own database and a write-scope client.

test("an agent with a trusted key describes and classifies a column and the page shows it as the agent's work, while a read key cannot", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "agent");
  const agentName = uniqueText("e2e-agent-write");
  const writer = await createClient(request, shop.token, agentName, "trusted");
  const reader = await createClient(request, shop.token, uniqueText("e2e-agent-read"), "read");
  const imported = uniqueText("e2e-agent-doc");
  let importedId: number | undefined;
  try {
    const column = `${shop.name}.${shop.schema}.customers.email`;
    const email = await columnOf(request, shop, "customers", "email");

    // The agent looks around first: it finds the table by name.
    const found = await mcpCall(request, writer.apiKey, "search_assets", { kind: "COLUMN", within: `${shop.name}.${shop.schema}`, q: "email" });
    expect(found.isError).toBe(false);
    expect(JSON.stringify(found.data)).toContain("email");

    // The trusted key describes and classifies the column; it applies at once.
    const written = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [
        {
          path: column,
          description: "Contact address, written by the profiling agent",
          addClassifications: ["gdpr-personal"],
          origin: "API_IMPORT",
          originNote: "nightly profiling",
        },
      ],
    });
    expect(written.isError, JSON.stringify(written.data)).toBe(false);
    expect(written.data).toMatchObject({ mode: "applied", changed: 1 });

    // The same key links two columns of the schema as one being derived from the other.
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [
        {
          kind: "DERIVED_FROM",
          source: `${shop.name}.${shop.schema}.orders.total`,
          target: `${shop.name}.${shop.schema}.order_items.unit_price`,
          transformation: "AGGREGATED",
          note: "found by the agent",
        },
      ],
    });
    expect(linked.isError, JSON.stringify(linked.data)).toBe(false);
    expect(linked.data).toMatchObject({ mode: "applied", added: 1 });

    // A read key sees the result and is refused any write, in the protocol's own words.
    const seen = await mcpCall(request, reader.apiKey, "get_asset", { path: column });
    expect(seen.isError).toBe(false);
    expect(JSON.stringify(seen.data)).toContain("Contact address, written by the profiling agent");
    const refused = await mcpCall(request, reader.apiKey, "annotate_assets", {
      items: [{ path: column, description: "A read key must not be able to write this" }],
    });
    expect(refused.isError).toBe(true);
    expect(refused.data).toMatchObject({ code: "FORBIDDEN" });
    const stillThere = await request.get(`/api/v1/assets/${email.id}`, { headers: bearer(shop.token) });
    expect(((await stillThere.json()) as { asset: { description: string } }).asset.description).toBe(
      "Contact address, written by the profiling agent",
    );

    // The page shows it, and says it came from an agent.
    await login(page);
    await page.goto(`/assets/${email.id}`);
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("Contact address, written by the profiling agent")).toBeVisible();
    await expect(metadata.getByText("GDPR: personal data", { exact: true })).toBeVisible();
    await expect(metadata.getByText("Import via API — nightly profiling")).toBeVisible();
    const history = cardOf(page, "History");
    await expect(history).toContainText("Metadata changed:");
    await expect(history).toContainText(`${agentName} via an agent`);
    await expect(history.getByText("via an agent")).toHaveCount(1);

    // A link the agent added is marked as entered by an agent.
    const total = await columnOf(request, shop, "orders", "total");
    await page.goto(`/assets/${total.id}`);
    const links = cardOf(page, "Relationships");
    await expect(links.getByText("Entered by an agent", { exact: true })).toBeVisible();
    await expect(links.getByText("found by the agent")).toBeVisible();
    await expect(cardOf(page, "History")).toContainText(`${agentName} via an agent`);

    // The agent can also describe a whole database that has no connection, and the run says it was the agent's.
    const doc = await mcpCall(request, writer.apiKey, "import_schema", {
      database: imported,
      engine: "REDIS",
      schemas: [{ name: "db0", tables: [{ name: "lock:{id}", type: "KEY_PATTERN", columns: [{ name: "owner", dataType: "string" }] }] }],
    });
    expect(doc.isError, JSON.stringify(doc.data)).toBe(false);
    const databases = await request.get(`/api/v1/databases?q=${encodeURIComponent(imported)}`, { headers: bearer(shop.token) });
    importedId = ((await databases.json()) as { items: Array<{ id: number }> }).items[0].id;
    await page.goto(`/databases/${importedId}`);
    await expect(page.getByRole("table", { name: "Import history" }).getByRole("cell", { name: agentName })).toBeVisible();
    await page.getByRole("button", { name: /^Details of import / }).first().click();
    await expect(page.getByText(`Started by the agent ${agentName}`)).toBeVisible();

    // Once the key is revoked, the protocol refuses it altogether.
    await revokeClient(request, shop.token, writer.id);
    const afterRevoke = await request.post("/integration/mcp", {
      headers: { Authorization: `Bearer ${writer.apiKey}`, Accept: "application/json, text/event-stream" },
      data: { jsonrpc: "2.0", id: 1, method: "tools/list" },
    });
    expect(afterRevoke.status()).toBe(401);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
      await revokeClient(api, token, reader.id);
      if (importedId !== undefined) await api.delete(`/api/v1/databases/${importedId}`, { headers: bearer(token) });
    });
    await shop.cleanup();
  }
});

test("an agent with a write key only suggests: nothing is confirmed until a person approves, and no key can approve", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "agent-suggest");
  const writer = await createClient(request, shop.token, uniqueText("e2e-agent-suggest"), "write");
  const suggestion = "Suggested by the profiling agent, waiting for a person";
  try {
    const column = `${shop.name}.${shop.schema}.customers.email`;
    const email = await columnOf(request, shop, "customers", "email");

    // The write key proposes a description and a classification; the answer says they wait.
    const written = await mcpCall(request, writer.apiKey, "annotate_assets", {
      items: [{ path: column, description: suggestion, addClassifications: ["gdpr-personal"] }],
    });
    expect(written.isError, JSON.stringify(written.data)).toBe(false);
    expect(written.data).toMatchObject({ mode: "suggested", suggested: 2, pending: 2 });

    // Nothing is confirmed: not for the agent that asks (it reads its own waiting suggestions apart, under `suggestions`, and never as the
    // description or the classifications of the asset), not in the catalog, not on the page.
    const seen = await mcpCall(request, writer.apiKey, "get_asset", { path: column });
    expect(seen.data.description ?? null).toBeNull();
    expect(seen.data.classifications ?? []).toHaveLength(0);
    expect(seen.data.suggestions).toHaveLength(2);
    const asset = await request.get(`/api/v1/assets/${email.id}`, { headers: bearer(shop.token) });
    const body = (await asset.json()) as { asset: { description: string | null; classifications: unknown[] } };
    expect(body.asset.description).toBeNull();
    expect(body.asset.classifications).toHaveLength(0);
    await login(page);
    await page.goto(`/assets/${email.id}`);
    await expect(cardOf(page, "Metadata")).not.toContainText(suggestion);
    // Wait for the History to have loaded (a new column has none), so that "absent" is not just "not there yet".
    const history = cardOf(page, "History");
    await expect(history).toContainText("Nothing recorded yet.");
    await expect(history).not.toContainText("via an agent");

    // A person can see what waits; the key, whatever its scope, cannot decide.
    const waiting = await request.get(`/api/v1/suggestions?databaseId=${shop.databaseId}`, { headers: bearer(shop.token) });
    expect(waiting.status()).toBe(200);
    expect(((await waiting.json()) as { total: number }).total).toBe(2);
    const approve = await request.post("/api/v1/suggestions/approve", { headers: { Authorization: `Bearer ${writer.apiKey}` }, data: { ids: [1] } });
    expect(approve.status()).toBe(401);
  } finally {
    await withOwnApi(async (api, token) => {
      await revokeClient(api, token, writer.id);
    });
    await shop.cleanup();
  }
});
