import { X509Certificate } from "node:crypto";
import { apiLogin, bearer, deleteDatabase } from "./catalog";
import { expect, login, pickOption, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";
import { createPgTlsShopSchema, dropPgTlsSchema, PG_TLS_CONNECTION, pgTlsCaCertificate, pgTlsServerCertificate, uniqueSchema } from "../stack";

// Owns: the throwaway databases of its journeys (e2e-pgtls-…) and their source schemas in the e2e_shop database of the stack's PostgreSQL
// with TLS (compose.pg-tls.yaml, started by global setup with a certificate made for the run). Nothing else of the suite uses that server.

const SHOP_TABLES = 6; // customers, products, orders, order_items, payments and the order_totals view
const SHOP_COLUMNS = 26;
const VERIFIED = "Encrypted, certificate and host name checked";

test("an administrator adds a PostgreSQL with TLS and the certificate of its authority, tests the connection, imports it and sees the connection verified", async ({
  page,
  request,
}) => {
  const schema = uniqueSchema("pgtls");
  const name = uniqueText("e2e-pgtls");
  const authority = pgTlsCaCertificate();
  const fingerprint = new X509Certificate(authority).fingerprint256.replaceAll(":", "").toLowerCase();
  createPgTlsShopSchema(schema);
  let databaseId: number | undefined;
  try {
    await login(page);
    await page.goto("/databases");
    await page.getByRole("button", { name: "New database" }).click();
    const form = await readyFormDialog(page, "New database");
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await form.getByRole("textbox", { name: "Host" }).fill(PG_TLS_CONNECTION.host);
    await form.getByRole("textbox", { name: "Database name" }).fill(PG_TLS_CONNECTION.databaseName);
    await form.getByRole("textbox", { name: "User" }).fill(PG_TLS_CONNECTION.username);
    await form.locator('input[type="password"]').fill(PG_TLS_CONNECTION.password);
    const schemas = form.getByRole("combobox", { name: "Schemas to import" });
    await schemas.fill(schema);
    await schemas.press("Enter");

    // The certificate is the server's own authority, made for this run: only a connection that trusts it can check the server.
    await pickOption(page, form.getByRole("combobox", { name: "TLS" }), VERIFIED);
    await form.getByRole("textbox", { name: "Trusted certificates" }).fill(authority);
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/databases" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;
    expect((created.request().postDataJSON() as { connection: unknown }).connection).toMatchObject({ tls: "VERIFIED" });
    await expect(form).toBeHidden();

    await page.getByRole("row").filter({ hasText: name }).getByRole("link", { name }).click();
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    // The page says that the certificate and the host name are checked, and against whom: the authority, with its fingerprint to compare.
    await expect(page.getByText(VERIFIED, { exact: true })).toBeVisible();
    const trusted = page.getByRole("list", { name: "Trusted certificates" }).getByRole("listitem");
    await expect(trusted).toHaveCount(1);
    await expect(trusted).toContainText("Hypatia end-to-end PostgreSQL CA");
    await expect(trusted.getByText("authority", { exact: true })).toBeVisible();
    await expect(trusted).toContainText(`SHA-256 fingerprint: ${fingerprint}`);

    // The server is verified, not excused: the password goes to it because its certificate was checked, not because an administrator said so.
    const token = await apiLogin(request);
    const stored = await request.get(`/api/v1/databases/${databaseId}`, { headers: bearer(token) });
    expect(((await stored.json()) as { connection: unknown }).connection).toMatchObject({
      tls: "VERIFIED",
      passwordToUnverifiedServer: false,
    });
    await expect(page.getByText("Password sent without verifying the server")).toHaveCount(0);

    await page.getByRole("button", { name: "Test connection" }).click();
    const verdict = page.getByRole("alert").filter({ hasText: "Connected" });
    await expect(verdict).toContainText(/Server version: /);
    await expect(verdict).toContainText(`1 schema can be imported: ${schema}`);

    await page.getByRole("button", { name: "Import now" }).click();
    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    await expect(drawer.getByText("Succeeded", { exact: true })).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.getByText(`Schemas: 1 · Tables: ${SHOP_TABLES} · Columns: ${SHOP_COLUMNS}`)).toBeVisible();
    await expect(page.getByText(VERIFIED, { exact: true })).toBeVisible();
  } finally {
    if (databaseId !== undefined) await deleteDatabase(databaseId);
    dropPgTlsSchema(schema);
  }
});

test("without the certificate of its authority, the connection test says that nobody vouches for the server's certificate", async ({
  page,
  request,
}) => {
  const schema = uniqueSchema("pgtlsno");
  const name = uniqueText("e2e-pgtls-no");
  createPgTlsShopSchema(schema);
  const token = await apiLogin(request);
  let databaseId: number | undefined;
  try {
    // The same server and the same checks, but nothing is trusted except what this installation trusts by default, and that is not the authority of a run.
    const created = await request.post("/api/v1/databases", {
      headers: bearer(token),
      data: { name, engine: "POSTGRESQL", connection: { ...PG_TLS_CONNECTION, tls: "VERIFIED", schemas: [schema] } },
    });
    expect(created.status(), "create the database").toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;

    await login(page);
    await page.goto(`/databases/${databaseId}`);
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    await expect(page.getByText(VERIFIED, { exact: true })).toBeVisible();
    await expect(page.getByRole("list", { name: "Trusted certificates" })).toHaveCount(0);

    await page.getByRole("button", { name: "Test connection" }).click();
    const verdict = page.getByRole("alert").filter({ hasText: "The connection failed" });
    await expect(verdict).toContainText("Nobody that this connection trusts vouches for the server's certificate.");
    await expect(page.getByRole("alert").filter({ hasText: "Connected" })).toHaveCount(0);
  } finally {
    if (databaseId !== undefined) await deleteDatabase(databaseId);
    dropPgTlsSchema(schema);
  }
});

test("the connection test shows the certificate the server presents, and trusting it from there lets the connection in", async ({ page, request }) => {
  const schema = uniqueSchema("pgtlsshow");
  const name = uniqueText("e2e-pgtls-show");
  const presented = new X509Certificate(pgTlsServerCertificate());
  const fingerprint = presented.fingerprint256.replaceAll(":", "").toLowerCase();
  createPgTlsShopSchema(schema);
  const token = await apiLogin(request);
  let databaseId: number | undefined;
  try {
    const created = await request.post("/api/v1/databases", {
      headers: bearer(token),
      data: { name, engine: "POSTGRESQL", connection: { ...PG_TLS_CONNECTION, tls: "VERIFIED", schemas: [schema] } },
    });
    expect(created.status(), "create the database").toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;

    await login(page);
    await page.goto(`/databases/${databaseId}`);
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Test connection" }).click();
    await expect(page.getByRole("alert").filter({ hasText: "The connection failed" })).toBeVisible();

    // The refused server is not left a riddle: the test says which certificate it presented, with the fingerprint to compare with the owner's.
    const shown = page.getByRole("list", { name: "The certificate the server presented" }).getByRole("listitem");
    await expect(shown).toHaveCount(1);
    await expect(shown).toContainText(PG_TLS_CONNECTION.host);
    await expect(shown).toContainText(`SHA-256 fingerprint: ${fingerprint}`);

    // Trusting it opens the connection's form with the certificate added; nothing is saved by the click, and the password is asked for again.
    await page.getByRole("button", { name: /^Trust this certificate/ }).click();
    const form = await readyFormDialog(page, "Edit database");
    const field = form.getByRole("textbox", { name: /^Trusted certificates/ });
    expect(new X509Certificate(await field.inputValue()).fingerprint256.replaceAll(":", "").toLowerCase()).toBe(fingerprint);
    await expect(form.getByText(/Enter the password again/)).toBeVisible();
    const before = await request.get(`/api/v1/databases/${databaseId}`, { headers: bearer(token) });
    expect(((await before.json()) as { connection: { trustedCertificates: unknown[] } }).connection.trustedCertificates).toHaveLength(0);

    await form.locator('input[type="password"]').fill(PG_TLS_CONNECTION.password);
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/databases/${databaseId}` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(form).toBeHidden();
    const trusted = page.getByRole("list", { name: "Trusted certificates" }).getByRole("listitem");
    await expect(trusted).toHaveCount(1);
    await expect(trusted).toContainText(`SHA-256 fingerprint: ${fingerprint}`);

    await page.getByRole("button", { name: "Test connection" }).click();
    const verdict = page.getByRole("alert").filter({ hasText: "Connected" });
    await expect(verdict).toContainText(`1 schema can be imported: ${schema}`);
    // It trusts the certificate now: there is nothing left to offer.
    await expect(verdict.getByText("This connection trusts it already.")).toBeVisible();
    await expect(page.getByRole("button", { name: /^Trust this certificate/ })).toHaveCount(0);
  } finally {
    if (databaseId !== undefined) await deleteDatabase(databaseId);
    dropPgTlsSchema(schema);
  }
});
