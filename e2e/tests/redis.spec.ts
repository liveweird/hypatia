import { apiLogin, bearer, deleteDatabase } from "./catalog";
import { expect, login, openFilters, pickOption, readyFormDialog, test, uniqueText, waitForApi } from "./helpers";
import {
  flushRedisDatabase,
  flushRedisOpenDatabase,
  REDIS_CONNECTION,
  REDIS_OPEN_CONNECTION,
  seedRedis,
  seedRedisOpen,
} from "../stack";

// Owns: throwaway databases (e2e-redis-src-…, e2e-redis-open-…), logical database 3 of the stack's Redis and logical database 4 of its
// Redis without a password, which it fills and flushes. Nothing else of the suite uses those Redis servers or those logical databases.

const REDIS_DATABASE = 3;

// What no page of Hypatia and no answer of its API may hold: the names of single keys (somebody's address, a secret project), the
// keys themselves as they are named in Redis (a session's uuid, a user's number) and the values the seed puts in them.
const NEVER_KEPT = /kowalski|launch-code|secret-|gold-tier|locale-value|session:[0-9a-f]{8}-|user:\d|login:jan/i;

// Sessions with a time to live, one hash of a profile per user (all four fields in every one), a key per address that signs in, and
// two keys of their own whose names are personal data. Twenty-five of each pattern: a plain word of a key name stays only where
// twenty keys share it, and a field name only where twenty of the sampled keys have it.
const SEED = `
for i = 1, 25 do
  redis.call('SET', 'session:' .. string.format('%08x-%04x-4%03x-a%03x-%012x', i, i, i, i, i), 'secret-session-token-' .. i, 'PX', 3600000)
  redis.call('HSET', 'user:' .. i .. ':profile', 'display_name', 'Jan Kowalski', 'plan', 'gold-tier', 'locale', 'locale-value',
             'email', 'jan.kowalski' .. i .. '@example.com')
  redis.call('SET', 'login:jan.kowalski' .. i .. '@example.com', 'secret-login-' .. i)
end
redis.call('SET', 'jan.kowalski@example.com', 'secret-value')
redis.call('SET', 'secret-project-x:launch-code', '0000')
`;

test("an administrator adds a Redis, imports its key patterns and field names, narrows the scan, and no key name reaches a page", async ({
  page,
  request,
}) => {
  const name = uniqueText("e2e-redis-src");
  let databaseId: number | undefined;
  try {
    seedRedis(REDIS_DATABASE, SEED);
    await login(page);
    await page.goto("/databases");
    await page.getByRole("button", { name: "New database" }).click();
    const form = await readyFormDialog(page, "New database");
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await pickOption(page, form.getByRole("combobox", { name: "Engine" }), "Redis");

    // A Redis has its own port, its own kind of account and no database to name; its schemas are logical databases.
    await expect(form.getByRole("textbox", { name: "Port", exact: true })).toHaveValue("6379");
    await expect(form.getByRole("textbox", { name: "ACL user" })).toHaveValue("default");
    await expect(form.getByRole("textbox", { name: "Database name" })).toHaveCount(0);
    await expect(form.getByText(/It never reads a value, and a key name is kept only as a pattern/)).toBeVisible();
    await form.getByRole("textbox", { name: "Host" }).fill(REDIS_CONNECTION.host);
    await form.locator('input[type="password"]').fill(REDIS_CONNECTION.password);
    const logical = form.getByRole("combobox", { name: "Logical databases to import" });
    await logical.fill(`db${REDIS_DATABASE}`);
    await logical.press("Enter");
    await form.getByRole("textbox", { name: "Most seconds per import" }).fill("30");

    // The password goes to Redis as it is, so a server that is not verified gets it only on the administrator's word.
    await pickOption(page, form.getByRole("combobox", { name: "TLS" }), "Off");
    await expect(form.getByText("Redis is not connected to without this: choose TLS with a checked certificate, or switch this on.")).toBeVisible();
    await expect(form.getByRole("button", { name: "Create", exact: true })).toBeDisabled();
    await form.getByRole("switch", { name: "Send the password to a server that was not verified" }).check();
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/databases" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;
    expect((created.request().postDataJSON() as { connection: unknown }).connection).toMatchObject({
      databaseName: "0",
      username: "default",
      schemas: [`db${REDIS_DATABASE}`],
      scanMaxSeconds: 30,
      passwordToUnverifiedServer: true,
    });
    await expect(form).toBeHidden();

    await page.getByRole("row").filter({ hasText: name }).getByRole("link", { name }).click();
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    await expect(page.getByText("ACL user", { exact: true })).toBeVisible();
    await expect(page.getByText("Database name", { exact: true })).toHaveCount(0);
    await expect(page.getByText(`db${REDIS_DATABASE}`, { exact: true })).toBeVisible();
    await expect(page.getByText("30 s", { exact: true })).toBeVisible();
    await expect(page.getByText("100,000 (default)", { exact: true })).toBeVisible();

    await page.getByRole("button", { name: "Test connection" }).click();
    await expect(page.getByRole("alert").filter({ hasText: "Connected" })).toContainText(`db${REDIS_DATABASE}`);

    // The import reads patterns, not keys.
    await page.getByRole("button", { name: "Import now" }).click();
    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    await expect(drawer.getByText("Succeeded", { exact: true })).toBeVisible();
    // The logical database is a new schema, one change; the counts inside it say how many key patterns and fields came with it.
    const newSchema = drawer.getByRole("table", { name: "Changes" }).getByRole("row").filter({ hasText: `${name}.db${REDIS_DATABASE}` });
    await expect(newSchema).toContainText("Added");
    await expect(newSchema).toContainText(/Tables: \d+ · Columns: \d+/);
    await expect(drawer.getByText("The scan stopped early")).toHaveCount(0);
    await expect(page.locator("body")).not.toContainText(NEVER_KEPT);
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.locator("body")).not.toContainText(NEVER_KEPT);

    // The key patterns are tables of their own kind, and say what their keys are and whether they expire.
    await page.goto("/tables");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database" }), name, { type: true });
    const tables = page.getByRole("table", { name: "Tables" });
    const sessions = tables.getByRole("row").filter({ hasText: "session:{uuid}" });
    await expect(sessions).toContainText("Key pattern");
    await expect(sessions).toContainText("string (ttl: yes)");
    const profiles = tables.getByRole("row").filter({ hasText: "user:{id}:profile" });
    await expect(profiles).toContainText("hash (ttl: no)");
    await expect(tables.getByRole("row").filter({ hasText: "login:{email}" })).toBeVisible();
    await expect(page.locator("body")).not.toContainText(NEVER_KEPT);

    // A hash's field names are the columns of its pattern (the name of the field, never its value).
    await profiles.getByRole("link", { name: "user:{id}:profile" }).click();
    await expect(page.getByRole("heading", { name: "user:{id}:profile", exact: true })).toBeVisible();
    await expect(page.getByText("hash (ttl: no)", { exact: true })).toBeVisible();
    for (const field of ["display_name", "plan", "locale", "email"]) {
      await expect(page.getByRole("link", { name: field, exact: true })).toBeVisible();
    }
    await expect(page.locator("body")).not.toContainText(NEVER_KEPT);

    // Every asset the catalog holds for this database, as the API says it, has no key name in it either.
    const headers = bearer(await apiLogin(request));
    for (const kind of ["DATABASE", "SCHEMA", "TABLE", "COLUMN"]) {
      const listed = await request.get(`/api/v1/assets?databaseId=${databaseId}&kind=${kind}&pageSize=100`, { headers });
      expect(listed.status(), kind).toBe(200);
      expect(await listed.text(), `the ${kind} assets`).not.toMatch(NEVER_KEPT);
    }
    const history = await request.get(`/api/v1/databases/${databaseId}/sync-runs`, { headers });
    expect(await history.text(), "the import history").not.toMatch(NEVER_KEPT);

    // A scan that is cut short says so, and leaves what it did not reach as it was.
    await page.goto(`/databases/${databaseId}`);
    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const edit = await readyFormDialog(page, "Edit database");
    await edit.getByRole("textbox", { name: "Most keys per import" }).fill("10");
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/databases/${databaseId}` }),
      edit.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(edit).toBeHidden();
    // The edit did not touch the password: it is still stored, and an edit never takes one away unasked.
    const stillThere = await request.get(`/api/v1/databases/${databaseId}`, { headers });
    expect(((await stillThere.json()) as { connection: { hasPassword: boolean } }).connection.hasPassword).toBe(true);
    // The row of the connection card that says it: the label, and the value next to it.
    await expect(page.getByText("Most keys per import", { exact: true }).locator("xpath=following-sibling::*[1]")).toHaveText("10");
    await page.getByRole("button", { name: "Import now" }).click();
    await expect(drawer.getByText("The scan stopped early")).toBeVisible();
    await expect(drawer.getByText(/What it did not reach was kept as it was/)).toBeVisible();
    await expect(drawer.getByText("Succeeded", { exact: true })).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.getByRole("table", { name: "Import history" }).getByText("Sampled", { exact: true })).toBeVisible();

    // The database picked above is remembered; picking it again would take it away.
    await page.goto("/tables");
    await expect(page.getByRole("combobox", { name: "Database" })).toHaveValue(name);
    for (const pattern of ["session:{uuid}", "user:{id}:profile", "login:{email}"]) {
      await expect(tables.getByRole("row").filter({ hasText: pattern })).toBeVisible();
    }
    await expect(tables.getByText("Gone from the database")).toHaveCount(0);
    await expect(page.locator("body")).not.toContainText(NEVER_KEPT);
  } finally {
    // What goes wrong here is told, never thrown: it would hide what went wrong in the journey.
    try {
      if (databaseId !== undefined) await deleteDatabase(databaseId);
    } catch (error) {
      console.warn(`[e2e] Could not delete the database ${databaseId}: ${(error as Error).message}`);
    }
    try {
      flushRedisDatabase(REDIS_DATABASE);
    } catch (error) {
      console.warn(`[e2e] Could not flush the Redis database ${REDIS_DATABASE}: ${(error as Error).message}`);
    }
  }
});

test("an administrator adds a Redis that has no password, by saying so, and the form never lets one be left out by accident", async ({
  page,
  request,
}) => {
  const name = uniqueText("e2e-redis-open");
  const database = 4;
  let databaseId: number | undefined;
  try {
    seedRedisOpen(database, "for i = 1, 25 do redis.call('SET', 'ticket:' .. i, 'secret-ticket-' .. i) end");
    await login(page);
    await page.goto("/databases");
    await page.getByRole("button", { name: "New database" }).click();
    const form = await readyFormDialog(page, "New database");
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await pickOption(page, form.getByRole("combobox", { name: "Engine" }), "Redis");
    await form.getByRole("textbox", { name: "Host" }).fill(REDIS_OPEN_CONNECTION.host);
    const logical = form.getByRole("combobox", { name: "Logical databases to import" });
    await logical.fill(`db${database}`);
    await logical.press("Enter");

    // An empty password is a forgotten field, not a Redis without one: it has to be said.
    await expect(form.getByRole("button", { name: "Create", exact: true })).toBeDisabled();
    await pickOption(page, form.getByRole("combobox", { name: "TLS" }), "Off");
    const noPassword = form.getByRole("switch", { name: /^This Redis has no password/ });
    await noPassword.check();
    await expect(form.locator('input[type="password"]')).toHaveCount(0);
    // Nothing secret is sent, so there is no word to give; what an unchecked server is taken as is said.
    await expect(form.getByRole("switch", { name: "Send the password to a server that was not verified" })).toHaveCount(0);
    await expect(form.getByText(/Without a checked certificate Hypatia cannot tell that this is the server you mean/)).toBeVisible();
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/databases" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    databaseId = ((await created.json()) as { id: number }).id;
    const sent = (created.request().postDataJSON() as { connection: Record<string, unknown> }).connection;
    expect(sent).toMatchObject({ noPassword: true, passwordToUnverifiedServer: false });
    expect(sent.password).toBeUndefined();
    await expect(form).toBeHidden();

    await page.getByRole("row").filter({ hasText: name }).getByRole("link", { name }).click();
    await expect(page.getByRole("heading", { name, exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Test connection" }).click();
    await expect(page.getByRole("alert").filter({ hasText: "Connected" })).toContainText(`db${database}`);
    await page.getByRole("button", { name: "Import now" }).click();
    const drawer = page.getByRole("dialog", { name: "Import", exact: true });
    await expect(drawer.getByText("Succeeded", { exact: true })).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(drawer).toBeHidden();
    await expect(page.locator("body")).not.toContainText(/secret-ticket|ticket:\d/i);

    // Saved as it is, the form starts with the switch on again: a Redis without a password is not asked for one.
    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const edit = await readyFormDialog(page, "Edit database");
    await expect(edit.getByRole("switch", { name: /^This Redis has no password/ })).toBeChecked();
    await expect(edit.locator('input[type="password"]')).toHaveCount(0);
    // Off, it wants the password that the server has now, and saving stays disabled until it is typed.
    await edit.getByRole("switch", { name: /^This Redis has no password/ }).uncheck();
    await expect(edit.getByText(/This connection was saved without a password/)).toBeVisible();
    await expect(edit.getByRole("button", { name: "Save", exact: true })).toBeDisabled();
    await edit.getByRole("switch", { name: /^This Redis has no password/ }).check();
    const [saved] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/databases/${databaseId}` }),
      edit.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(saved.status()).toBe(204);
    await expect(edit).toBeHidden();

    // A server that has a password, given none, says what is wrong: the same database pointed at it. Nothing secret is sent.
    await page.getByRole("button", { name: "Edit", exact: true }).click();
    const other = await readyFormDialog(page, "Edit database");
    await other.getByRole("textbox", { name: "Host" }).fill(REDIS_CONNECTION.host);
    const [pointed] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/databases/${databaseId}` }),
      other.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(pointed.status()).toBe(204);
    await expect(other).toBeHidden();
    await page.getByRole("button", { name: "Test connection" }).click();
    await expect(page.getByRole("alert").filter({ hasText: /The server asks for a password, and this connection has none/ })).toBeVisible();

    const headers = bearer(await apiLogin(request));
    const shown = await request.get(`/api/v1/databases/${databaseId}`, { headers });
    expect(await shown.text()).not.toMatch(/secret-ticket/i);
  } finally {
    try {
      if (databaseId !== undefined) await deleteDatabase(databaseId);
    } catch (error) {
      console.warn(`[e2e] Could not delete the database ${databaseId}: ${(error as Error).message}`);
    }
    try {
      flushRedisOpenDatabase(database);
    } catch (error) {
      console.warn(`[e2e] Could not flush the Redis database ${database}: ${(error as Error).message}`);
    }
  }
});
