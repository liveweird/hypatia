import { bearer, columnOf, createClient, mcpCall, revokeClient, seedShop, withOwnApi } from "./catalog";
import { cardOf, expect, login, test, uniqueText } from "./helpers";

// Owns: one throwaway database (e2e-agent-…) with its own source schema, a write-scope and a read-scope integration
// client (revoked in `finally`) and the Redis-style database the agent imports (deleted in `finally`).

test("an agent with a write key describes and classifies a column and the page shows it as the agent's work, while a read key cannot", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "agent");
  const agentName = uniqueText("e2e-agent-write");
  const writer = await createClient(request, shop.token, agentName, "write");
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

    // The write key describes and classifies the column.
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

    // The same key links two columns of the schema as one being derived from the other.
    const linked = await mcpCall(request, writer.apiKey, "add_links", {
      links: [
        {
          kind: "DERIVED_FROM",
          source: `${shop.name}.${shop.schema}.order_totals.items_total`,
          target: `${shop.name}.${shop.schema}.order_items.unit_price`,
          transformation: "AGGREGATED",
          note: "found by the agent",
        },
      ],
    });
    expect(linked.isError, JSON.stringify(linked.data)).toBe(false);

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
    const total = await columnOf(request, shop, "order_totals", "items_total");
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
