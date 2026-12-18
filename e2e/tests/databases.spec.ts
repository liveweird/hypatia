import { X509Certificate } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { annotate, apiLogin, bearer, columnOf, deleteDatabase, seedShop } from "./catalog";
import { createUserViaUi, deleteUserRow, expect, login, MAILPIT, openFilters, pickOption, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";
import { createShopSchema, changeSource, dropSourceSchema, psql, SOURCE_CONNECTION, uniqueSchema } from "../stack";

// Owns: the throwaway databases of its journeys (named e2e-db-…, e2e-cert-…, e2e-redis-…), their source schemas
// in the e2e_shop PostgreSQL database, and one throwaway regular user. Everything is removed at the end.

const SHOP_TABLES = 6; // customers, products, orders, order_items, payments and the order_totals view
const SHOP_COLUMNS = 26;

// A self-signed certificate made for this journey (CN=postgres, valid from a year ago for 20 years); its private key was deleted when it was made.
const SERVER_CERTIFICATE = readFileSync(resolve(dirname(fileURLToPath(import.meta.url)), "..", "fixtures", "server-certificate.pem"), "utf8");

test("an administrator adds a PostgreSQL database, tests the connection, previews and runs the import, and sees the result", async ({
  page,
  request,
}) => {
  const schema = uniqueSchema("dbui");
  const name = uniqueText("e2e-db");
  createShopSchema(schema);
  let databaseId: number | undefined;
  try {
    await login(page);
    await page.goto("/databases");
    await page.getByRole("button", { name: "New database" }).click();
    const form = await readyFormDialog(page, "New database");
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    // PostgreSQL is the default engine and reading over a connection the default way in.
    await form.getByRole("textbox", { name: "Host" }).fill(SOURCE_CONNECTION.host);
    await expect(form.getByRole("textbox", { name: "Port" })).toHaveValue("5432");
    await form.getByRole("textbox", { name: "Database name" }).fill(SOURCE_CONNECTION.databaseName);
    await form.getByRole("textbox", { name: "User" }).fill(SOURCE_CONNECTION.username);
    await form.locator('input[type="password"]').fill(SOURCE_CONNECTION.password);
    await pickOption(page, form.getByRole("combobox", { name: "TLS" }), "Off");
    const schemas = form.getByRole("combobox", { name: "Schemas to import" });
    await schemas.fill(schema);
    await schemas.press("Enter");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/databases" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;
    await expect(form).toBeHidden();

    // The list shows it as never imported, with its connection address and no password.
    const row = page.getByRole("row").filter({ hasText: name });
    await expect(row).toContainText("postgres:5432");
    await expect(row).toContainText("Never imported");
    await row.getByRole("link", { name }).click();
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    await expect(page.getByText("Schemas: 0 · Tables: 0 · Columns: 0")).toBeVisible();
    // The password is stored, never shown.
    await expect(page.getByText("Stored", { exact: true })).toBeVisible();

    await page.getByRole("button", { name: "Test connection" }).click();
    const verdict = page.getByRole("alert").filter({ hasText: "Connected" });
    await expect(verdict).toContainText(/Server version: /);
    await expect(verdict).toContainText(`1 schema can be imported: ${schema}`);

    // A preview computes the changes and applies none.
    await page.getByRole("button", { name: "Preview changes" }).click();
    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    await expect(drawer.getByText("A preview: nothing was changed.")).toBeVisible();
    const added = drawer.getByRole("table", { name: "Summary" }).getByRole("row", { name: /^Added/ });
    await expect(added).toContainText(`${SHOP_TABLES}`);
    // A new schema is one change; the counts inside it say how much came with it.
    const newSchema = drawer.getByRole("table", { name: "Changes" }).getByRole("row", { name: new RegExp(`${name}\\.${schema}`) });
    await expect(newSchema).toContainText("Added");
    await drawer.getByRole("button", { name: "Close" }).click();
    await expect(drawer).toBeHidden();
    await expect(page.getByText("Schemas: 0 · Tables: 0 · Columns: 0")).toBeVisible();

    // The real import fills the catalog; the result is the same summary, now applied.
    await page.getByRole("button", { name: "Import now" }).click();
    await expect(drawer.getByText("Foreign keys and view dependencies:")).toBeVisible();
    await expect(drawer.getByText("A preview: nothing was changed.")).toHaveCount(0);
    await expect(drawer.getByText("Succeeded", { exact: true })).toBeVisible();
    await expect(drawer.getByRole("table", { name: "Summary" }).getByRole("row", { name: /^Added/ })).toContainText(`${SHOP_COLUMNS}`);
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.getByText(`Schemas: 1 · Tables: ${SHOP_TABLES} · Columns: ${SHOP_COLUMNS}`)).toBeVisible();

    // The import history lists both runs, the preview marked as such.
    const history = page.getByRole("table", { name: "Import history" });
    await expect(history.getByRole("row")).toHaveCount(3);
    await expect(history.getByText("Preview", { exact: true })).toHaveCount(1);

    // And the databases list now carries the counts and the outcome.
    await page.getByRole("link", { name: "Databases", exact: true }).first().click();
    await openFilters(page);
    await page.getByLabel("Name", { exact: true }).fill(name);
    const imported = page.getByRole("row").filter({ hasText: name });
    await expect(imported).toContainText("Succeeded");
    await expect(imported.getByRole("cell", { name: String(SHOP_TABLES), exact: true })).toBeVisible();
  } finally {
    if (databaseId !== undefined) await deleteDatabase(databaseId);
    dropSourceSchema(schema);
  }
});

test("a renamed column keeps its description and a dropped column is shown as removed after the schema changes and is imported again", async ({
  page,
  request,
}) => {
  const shop = await seedShop(request, "evolve");
  try {
    const renamed = await columnOf(request, shop, "customers", "full_name");
    const dropped = await columnOf(request, shop, "customers", "country");
    await annotate(request, shop.token, renamed, { description: "How the customer wants to be addressed" });
    await annotate(request, shop.token, dropped, { description: "Billing country, ISO 3166-1" });

    // A developer migrates the source database.
    changeSource(
      shop.schema,
      "ALTER TABLE customers RENAME COLUMN full_name TO display_name; ALTER TABLE customers DROP COLUMN country;",
    );

    await login(page);
    await page.goto(`/databases/${shop.databaseId}`);
    await expect(page.getByRole("heading", { name: shop.name, exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Import now" }).click();
    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    const changes = drawer.getByRole("table", { name: "Changes" });
    const renameRow = changes.getByRole("row").filter({ hasText: `${shop.name}.${shop.schema}.customers.display_name` });
    await expect(renameRow).toContainText("Renamed");
    await expect(renameRow).toContainText("full_name");
    const removeRow = changes.getByRole("row").filter({ hasText: `${shop.name}.${shop.schema}.customers.country` });
    await expect(removeRow).toContainText("Removed");
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();

    // The renamed column is the same asset: its description and its history came along.
    await page.goto(`/assets/${renamed.id}`);
    await expect(page.getByRole("heading", { name: "display_name", exact: true })).toBeVisible();
    await expect(page.getByText("How the customer wants to be addressed")).toBeVisible();
    await expect(page.getByText("Renamed from full_name to display_name")).toBeVisible();

    // The dropped one stays in the catalog, marked, with what people wrote about it.
    await page.goto(`/assets/${dropped.id}`);
    await expect(page.getByRole("heading", { name: "country", exact: true })).toBeVisible();
    await expect(page.getByText("Gone from the database").first()).toBeVisible();
    await expect(page.getByText("Billing country, ISO 3166-1")).toBeVisible();

    // The Columns list can be narrowed to what is gone.
    await page.goto("/columns");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database" }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Presence" }), "Gone from the database");
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row", { name: /country/ })).toBeVisible();
    await expect(page.getByRole("table", { name: "Columns" }).getByRole("row", { name: /display_name/ })).toHaveCount(0);
  } finally {
    await shop.cleanup();
  }
});

test("a regular user sees the databases but cannot add, change, test or import one", async ({ page, request }) => {
  const shop = await seedShop(request, "readonly");
  let userName: string | undefined;
  try {
    await login(page);
    const user = await createUserViaUi(page, "E2E Db Reader");
    userName = user.name;

    await login(page, user.email, user.password);
    await page.goto("/databases");
    await expect(page.getByRole("heading", { name: "Databases", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "New database" })).toHaveCount(0);
    await openFilters(page);
    await page.getByLabel("Name", { exact: true }).fill(shop.name);
    const row = page.getByRole("row").filter({ hasText: shop.name });
    await expect(row).toBeVisible();
    await expect(page.getByRole("button", { name: `Operations for ${shop.name}` })).toHaveCount(0);

    await row.getByRole("link", { name: shop.name }).click();
    await expect(page.getByRole("heading", { name: shop.name, exact: true })).toBeVisible();
    for (const action of ["Edit", "Import a schema document", "Test connection", "Preview changes", "Import now"]) {
      await expect(page.getByRole("button", { name: action, exact: true })).toHaveCount(0);
    }
    await expect(page.getByText("A connection is set. Only administrators see its details.")).toBeVisible();
    await expect(page.getByText(SOURCE_CONNECTION.host, { exact: true })).toHaveCount(0);

    // The server says the same.
    const token = await apiLogin(request, user.email, user.password);
    const add = await request.post("/api/v1/databases", {
      headers: bearer(token),
      data: { name: uniqueText("e2e-refused"), engine: "REDIS" },
    });
    expect(add.status()).toBe(403);
    const sync = await request.post(`/api/v1/databases/${shop.databaseId}/sync-runs`, {
      headers: bearer(token),
      data: { preview: false },
    });
    expect(sync.status()).toBe(403);
    const read = await request.get(`/api/v1/databases/${shop.databaseId}`, { headers: bearer(token) });
    expect(((await read.json()) as { connection: unknown }).connection).toBeNull();
  } finally {
    await shop.cleanup();
    if (userName) {
      await login(page);
      await deleteUserRow(page, userName);
    }
  }
});

test("a database without a connection takes its schema from a document, here the key patterns of a Redis", async ({
  page,
  request,
}) => {
  const name = uniqueText("e2e-redis");
  const document = JSON.stringify({
    schemas: [
      {
        name: "db0",
        comment: "Logical database 0",
        tables: [
          {
            name: "session:*",
            type: "KEY_PATTERN",
            comment: "One hash per web session",
            columns: [
              { name: "user_id", dataType: "string" },
              { name: "expires_at", dataType: "integer" },
            ],
          },
          { name: "cart:*", type: "KEY_PATTERN", columns: [{ name: "items", dataType: "list" }] },
        ],
      },
    ],
  });
  let databaseId: number | undefined;
  try {
    await login(page);
    await page.goto("/databases");
    await page.getByRole("button", { name: "New database" }).click();
    const form = await readyFormDialog(page, "New database");
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await pickOption(page, form.getByRole("combobox", { name: "Engine" }), "Redis");
    // A Redis is read over a connection too; this one is described in a document, so the connection is switched off.
    await form.getByRole("switch", { name: "Read the schema over a connection" }).uncheck();
    await expect(form.getByRole("textbox", { name: "Host" })).toHaveCount(0);
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/databases" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;

    await page.getByRole("row").filter({ hasText: name }).getByRole("link", { name }).click();
    await expect(page.getByText("No connection. The schema arrives as a schema document.")).toBeVisible();
    await expect(page.getByRole("button", { name: "Import now" })).toHaveCount(0);

    await page.getByRole("button", { name: "Import a schema document" }).click();
    const modal = await readyFormDialog(page, "Import a schema document");
    const text = modal.getByRole("textbox", { name: "Document" });
    // Something that is not a document is named, and cannot be sent.
    await text.fill("this is not json");
    await expect(modal.getByText("This is not a schema document: expected JSON with a list of schemas.")).toBeVisible();
    await expect(modal.getByRole("button", { name: "Import", exact: true })).toBeDisabled();
    await text.fill(document);
    await expect(modal.getByRole("button", { name: "Import", exact: true })).toBeEnabled();
    await modal.getByRole("button", { name: "Import", exact: true }).click();

    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    await expect(drawer.getByText("Schema document", { exact: true })).toBeVisible();
    const changes = drawer.getByRole("table", { name: "Changes" });
    await expect(changes.getByRole("row", { name: new RegExp(`${name}\\.db0`) })).toContainText("Added");
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.getByText("Schemas: 1 · Tables: 2 · Columns: 3")).toBeVisible();

    // The key patterns are tables of their own kind in the catalog's lists.
    await page.goto("/tables");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database" }), name, { type: true });
    const sessions = page.getByRole("table", { name: "Tables" }).getByRole("row").filter({ hasText: "session:*" });
    await expect(sessions).toContainText("Key pattern");
    await expect(sessions).toContainText("One hash per web session");
  } finally {
    if (databaseId !== undefined) await deleteDatabase(databaseId);
  }
});

test("a scheduled import runs by itself and mails whoever scheduled it what changed", async ({ page, request }) => {
  // The server looks for due imports once a minute.
  test.setTimeout(150_000);
  const mailpitUp = await fetch(`${MAILPIT}/api/v1/messages`).then((r) => r.ok, () => false);
  if (process.env.CI) expect(mailpitUp, "CI must exercise the notice").toBeTruthy();
  test.skip(!mailpitUp, "Mailpit (compose stack) is not reachable: the notice is unobservable");
  const seeded = await seedShop(request, "plan");
  try {
    await login(page);
    await page.goto(`/databases/${seeded.databaseId}`);
    await expect(page.getByText("Only by hand")).toBeVisible();
    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const form = await readyFormDialog(page, "Edit database");
    await pickOption(page, form.getByRole("combobox", { name: "Imports" }), "Every day");
    await expect(form.getByRole("switch", { name: /Email me/ })).toBeChecked();
    // The hour is chosen: 23 hours from now, so that the "day passes" below still makes it due. Typed in the zone of the browser.
    const wanted = await page.evaluate(() => {
      const at = new Date(Date.now() + 23 * 3_600_000);
      at.setSeconds(0, 0);
      const pad = (n: number) => String(n).padStart(2, "0");
      const text = `${at.getFullYear()}-${pad(at.getMonth() + 1)}-${pad(at.getDate())}T${pad(at.getHours())}:${pad(at.getMinutes())}`;
      // The moment the text stands for, as the form takes it (an hour off 23 hours from now on a night the clocks change).
      return { text, at: new Date(text).getTime(), zone: Intl.DateTimeFormat().resolvedOptions().timeZone };
    });
    await form.getByLabel(/^Next import/).fill(wanted.text);
    await expect(form.getByText(`Time zone:`)).toContainText(wanted.zone);
    await form.getByRole("button", { name: "Save", exact: true }).click();
    await expect(form).toBeHidden();
    await expect(page.getByText(/^Every day, next on .+, scheduled by /)).toBeVisible();
    const saved = await request.get(`/api/v1/databases/${seeded.databaseId}`, { headers: bearer(seeded.token) });
    const schedule = ((await saved.json()) as { connection: { schedule: { nextAt: number; timeZone: string } } }).connection.schedule;
    expect(schedule, "the chosen moment and the zone it was chosen in").toEqual(expect.objectContaining({ nextAt: wanted.at, timeZone: wanted.zone }));

    // A day passes, and the schema changes meanwhile.
    changeSource(seeded.schema, "ALTER TABLE customers ADD COLUMN loyalty_tier TEXT;");
    psql("hypatia", `UPDATE databases SET next_import_at = next_import_at - 86400000 WHERE id = ${seeded.databaseId};`);

    const subject = `Hypatia: the schema of ${seeded.name} changed`;
    await expect(async () => {
      const found = (await (await fetch(`${MAILPIT}/api/v1/messages?limit=200`)).json()) as { messages: { ID: string; Subject: string }[] };
      const message = found.messages.find((one) => one.Subject === subject);
      expect(message).toBeTruthy();
      const { Text: text } = (await (await fetch(`${MAILPIT}/api/v1/message/${message!.ID}`)).json()) as { Text: string };
      expect(text).toContain("Added: schemas 0, tables 0, columns 1");
      expect(text).toContain(`/databases/${seeded.databaseId}`);
      expect(text, "names stay in Hypatia").not.toContain("loyalty_tier");
    }).toPass({ timeout: 90_000, intervals: [2_000] });

    await page.reload();
    const history = page.getByRole("table", { name: "Import history" });
    await expect(history.getByRole("row").nth(1)).toContainText("(scheduled)");
    expect((await columnOf(request, seeded, "customers", "loyalty_tier")).name).toBe("loyalty_tier");
  } finally {
    await seeded.cleanup();
  }
});

test("an administrator adds a server's certificate to a connection and sees whom it trusts", async ({ page, request }) => {
  const shop = await seedShop(request, "cert");
  // What the server should say of it: the fingerprint as `openssl x509 -fingerprint -sha256` prints it, in lower case, without colons.
  const fingerprint = new X509Certificate(SERVER_CERTIFICATE).fingerprint256.replaceAll(":", "").toLowerCase();
  const update = `/api/v1/databases/${shop.databaseId}`;
  try {
    // No request that changes the database leaves the page until the form is sent for good.
    const puts: string[] = [];
    page.on("request", (r) => {
      if (r.method() === "PUT" && new URL(r.url()).pathname === update) puts.push(r.url());
    });
    await login(page);
    await page.goto(`/databases/${shop.databaseId}`);
    await expect(page.getByRole("heading", { name: shop.name, exact: true })).toBeVisible();
    // The connection does not check the certificate yet, so there is nobody to trust.
    await expect(page.getByText("Trusted certificates")).toHaveCount(0);

    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const form = await readyFormDialog(page, "Edit database");
    await expect(form.getByRole("textbox", { name: "Trusted certificates" })).toHaveCount(0);
    await pickOption(page, form.getByRole("combobox", { name: "TLS" }), "Encrypted, certificate and host name checked");
    const field = form.getByRole("textbox", { name: "Trusted certificates" });
    const save = form.getByRole("button", { name: "Save", exact: true });

    // A private key pasted by mistake is refused at the field, before anything is sent.
    await field.fill("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----");
    await expect(form.getByText(/^This holds a private key\. Remove it/)).toBeVisible();
    await expect(field).toHaveAttribute("aria-invalid", "true");
    await expect(save).toBeDisabled();
    await form.getByRole("textbox", { name: "Database name" }).press("Enter");
    expect(puts).toHaveLength(0);

    // The server's certificate is accepted, and the stored password is not handed to whoever it now trusts without asking for it again.
    await field.fill(SERVER_CERTIFICATE);
    await expect(form.getByText(/^This holds a private key/)).toHaveCount(0);
    await expect(field).not.toHaveAttribute("aria-invalid", "true");
    await expect(form.getByText(/^Enter the password again/)).toBeVisible();
    await expect(save).toBeDisabled();
    await form.locator('input[type="password"]').fill(SOURCE_CONNECTION.password);
    const [saved] = await Promise.all([waitForApi(page, { method: "PUT", path: update }), save.click()]);
    expect(saved.status()).toBe(204);
    await expect(form).toBeHidden();
    expect(puts).toHaveLength(1);

    // The page says whom the connection trusts: who it is, whose names it carries, until when, and the fingerprint to compare.
    const certificate = page.getByRole("list", { name: "Trusted certificates" }).getByRole("listitem");
    await expect(certificate).toHaveCount(1);
    await expect(certificate).toContainText("CN=postgres");
    await expect(certificate).toContainText("Hypatia end-to-end fixture");
    await expect(certificate).toContainText("Names: postgres, db.e2e.internal");
    await expect(certificate).toContainText(/valid until .*2046/);
    await expect(certificate).toContainText(`SHA-256 fingerprint: ${fingerprint}`);
    await expect(certificate.getByText("authority", { exact: true })).toHaveCount(0);
    const read = await request.get(update, { headers: bearer(shop.token) });
    const trusted = ((await read.json()) as { connection: { tls: string; trustedCertificates: { sha256: string }[] } }).connection;
    expect(trusted.tls).toBe("VERIFIED");
    expect(trusted.trustedCertificates.map((one) => one.sha256)).toEqual([fingerprint]);

    // Opened again, the form holds what is stored. Saved as it is, it needs no password; taking the last certificate away does.
    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const again = await readyFormDialog(page, "Edit database");
    const stored = again.getByRole("textbox", { name: "Trusted certificates" });
    await expect(stored).toHaveValue(/^-----BEGIN CERTIFICATE-----/);
    await expect(again.getByText("Leave empty to keep the stored password.")).toBeVisible();
    await stored.fill("");
    await expect(again.getByText(/^Enter the password again/)).toBeVisible();
    await expect(again.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    // The same certificate again is the same trust.
    await stored.fill(SERVER_CERTIFICATE);
    await expect(again.getByText("Leave empty to keep the stored password.")).toBeVisible();
    const [kept] = await Promise.all([
      waitForApi(page, { method: "PUT", path: update }),
      again.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(kept.status()).toBe(204);
    await expect(again).toBeHidden();
    await expect(page.getByRole("list", { name: "Trusted certificates" }).getByRole("listitem")).toHaveCount(1);
  } finally {
    await shop.cleanup();
  }
});
