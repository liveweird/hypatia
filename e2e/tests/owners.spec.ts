import { annotate, apiLogin, bearer, createOwner, deleteOwner, schemaOf, seedShop, tableOf, withOwnApi } from "./catalog";
import {
  badgeIn,
  cardOf,
  createUserViaUi,
  deleteUserRow,
  expect,
  login,
  openFilters,
  pickOption,
  readyCollapse,
  readyFormDialog,
  test,
  uniqueText,
  waitForApi,
  writeQuery,
} from "./helpers";
import { addToadieEntity, awaitInCopy, changeToadieEntity, needsToadieStub, removeToadieEntities } from "./toadieStub";

// Owns: throwaway owners (key e2e-own-…), in the second journey one throwaway regular user, in the third, fourth, sixth and seventh one
// throwaway database each (e2e-owned-…, e2e-ownerfind-…, e2e-ownerteam-…, e2e-ownerask-…) with a source schema of its own, and in the
// last three a team of the stand-in Toadie (identifier e2e-tie-…), in the last two with an entity of that team. Other owners are only
// read.

test("an administrator adds an owner, edits it and deletes it", async ({ page }) => {
  const stamp = Date.now().toString(36);
  const key = `e2e-own-${stamp}`;
  const name = `E2E owner ${stamp}`;
  let ownerId: number | undefined;
  try {
    await login(page);
    await page.goto("/owners");
    await expect(page.getByRole("heading", { name: "Owners", exact: true })).toBeVisible();

    await page.getByRole("button", { name: "New owner" }).click();
    const form = await readyFormDialog(page, "New owner");
    // The key is the stable handle: the form refuses what is not one.
    await form.getByRole("textbox", { name: "Key" }).fill("Not A Key");
    await expect(form.getByText("Use lowercase letters and digits, with single hyphens between words.")).toBeVisible();
    await expect(form.getByRole("button", { name: "Create", exact: true })).toBeDisabled();
    await form.getByRole("textbox", { name: "Key" }).fill(key);
    await form.getByRole("textbox", { name: "Name", exact: true }).fill(name);
    await form.getByRole("textbox", { name: "Contact" }).fill("#e2e-owners");
    await form.getByRole("textbox", { name: "Description" }).fill("Made by the end-to-end suite");
    const [created] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/owners" }),
      form.getByRole("button", { name: "Create", exact: true }).click(),
    ]);
    expect(created.status()).toBe(201);
    ownerId = ((await created.json()) as { id: number }).id;
    await expect(page.getByText("Owner added")).toBeVisible();
    const row = page.getByRole("row").filter({ hasText: key });
    await expect(row).toContainText(name);
    await expect(row).toContainText("#e2e-owners");
    await expect(row).toContainText("Made by the end-to-end suite");
    await expect(row).toContainText("0 assets");

    // The same key twice is refused with its own message.
    await page.getByRole("button", { name: "New owner" }).click();
    const again = await readyFormDialog(page, "New owner");
    await again.getByRole("textbox", { name: "Key" }).fill(key);
    await again.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} again`);
    await again.getByRole("button", { name: "Create", exact: true }).click();
    await expect(again.getByText(/Another owner already has this key or name/)).toBeVisible();
    await again.getByRole("button", { name: "Cancel" }).click();

    // Renamed, and the contact cleared.
    await page.getByRole("button", { name: `Edit ${name}`, exact: true }).click();
    const edit = await readyFormDialog(page, "Edit owner");
    await edit.getByRole("textbox", { name: "Name", exact: true }).fill(`${name} renamed`);
    await edit.getByRole("textbox", { name: "Contact" }).fill("");
    await edit.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Owner saved")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: key })).toContainText(`${name} renamed`);
    await expect(page.getByRole("row").filter({ hasText: key })).not.toContainText("#e2e-owners");

    // Nothing has it, so it goes.
    await page.getByRole("button", { name: `Delete ${name} renamed`, exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this owner?" });
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${ownerId}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(page.getByText("Owner deleted")).toBeVisible();
    await expect(page.getByRole("row").filter({ hasText: key })).toHaveCount(0);
    ownerId = undefined;
  } finally {
    if (ownerId !== undefined) await deleteOwner(ownerId);
  }
});

test("a regular user reads the owners over the API but neither sees nor changes the list", async ({ page, request }) => {
  const stamp = Date.now().toString(36);
  const owner = await createOwner(request, await apiLogin(request), { key: `e2e-own-user-${stamp}`, name: `E2E owner user ${stamp}` });
  let throwaway: { name: string; email: string; password: string } | undefined;
  try {
    await login(page);
    throwaway = await createUserViaUi(page, "E2E Owner Reader");

    await login(page, throwaway.email, throwaway.password);
    await expect(page.getByRole("link", { name: "Owners", exact: true })).toHaveCount(0);
    await page.goto("/owners");
    await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
    const token = await apiLogin(request, throwaway.email, throwaway.password);
    const read = await request.get(`/api/v1/owners/${owner.id}`, { headers: bearer(token) });
    expect(read.status()).toBe(200);
    const refused = await request.post("/api/v1/owners", { headers: bearer(token), data: { key: `e2e-own-nope-${stamp}`, name: "Nope" } });
    expect(refused.status()).toBe(403);
    const removed = await request.delete(`/api/v1/owners/${owner.id}`, { headers: bearer(token) });
    expect(removed.status()).toBe(403);
  } finally {
    await deleteOwner(owner.id);
    if (throwaway) {
      await login(page);
      await deleteUserRow(page, throwaway.name);
    }
  }
});

test("an owner set on a schema shows on its table as inherited, the table gets its own, clearing goes back, and an owner in use is not deleted", async ({
  page,
  request,
}) => {
  const stamp = Date.now().toString(36);
  const schemaOwner = { key: `e2e-own-schema-${stamp}`, name: `E2E schema owner ${stamp}` };
  const tableOwner = { key: `e2e-own-table-${stamp}`, name: `E2E table owner ${stamp}` };
  const token = await apiLogin(request);
  const ownerIds = [await createOwner(request, token, schemaOwner), await createOwner(request, token, tableOwner)];
  const shop = await seedShop(request, "owned");
  try {
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    await login(page);

    // On the schema.
    await page.goto(`/assets/${schema.id}`);
    let metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No owner")).toBeVisible();
    await metadata.getByRole("button", { name: "Edit" }).click();
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), schemaOwner.name);
    const [onSchema] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${schema.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(onSchema.status()).toBe(204);
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();

    // The table has none of its own and shows the schema's, with a way to it.
    await page.goto(`/assets/${table.id}`);
    metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();
    await expect(metadata.getByText(/^Inherited from schema/)).toBeVisible();
    await expect(metadata.getByRole("link", { name: shop.schema, exact: true })).toHaveAttribute("href", `/assets/${schema.id}`);

    // Its own replaces it: the form says what it falls back to, and the inheritance note is gone.
    await metadata.getByRole("button", { name: "Edit" }).click();
    const picker = page.getByRole("combobox", { name: "Owner", exact: true });
    await expect(picker).toHaveAttribute("placeholder", `None of its own (${schemaOwner.name})`);
    await pickOption(page, picker, tableOwner.name);
    const [onTable] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${table.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(onTable.status()).toBe(204);
    await expect(metadata.getByText(tableOwner.name)).toBeVisible();
    await expect(metadata.getByText(schemaOwner.name)).toHaveCount(0);
    await expect(metadata.getByText(/^Inherited from/)).toHaveCount(0);
    await expect(cardOf(page, "History")).toContainText(`Owner: ${tableOwner.key}`);

    // An owner that assets have is not deleted, and the list counts them.
    await page.goto("/owners");
    const row = page.getByRole("row").filter({ hasText: tableOwner.key });
    await expect(row).toContainText("1 asset");
    await page.getByRole("button", { name: `Delete ${tableOwner.name}`, exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this owner?" });
    const [refused] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${ownerIds[1].id}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    await expect(confirm.getByText(/Assets still have this owner/)).toBeVisible();
    await confirm.getByRole("button", { name: "Cancel" }).click();

    // Cleared, the table is back to the schema's.
    await page.goto(`/assets/${table.id}`);
    metadata = cardOf(page, "Metadata");
    await metadata.getByRole("button", { name: "Edit" }).click();
    await expect(page.getByRole("combobox", { name: "Owner", exact: true })).toBeEnabled();
    await page.getByLabel("Clear the owner").click();
    const [cleared] = await Promise.all([
      waitForApi(page, { method: "PUT", path: `/api/v1/assets/${table.id}/metadata` }),
      page.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(cleared.status()).toBe(204);
    await expect(metadata.getByText(schemaOwner.name)).toBeVisible();
    await expect(metadata.getByText(/^Inherited from schema/)).toBeVisible();
    await expect(metadata.getByText(tableOwner.name)).toHaveCount(0);
  } finally {
    await shop.cleanup();
    for (const owner of ownerIds) await deleteOwner(owner.id);
  }
});

test("tables are found by the owner they inherit or by having none, owners are set on several at once, and a query finds tables nobody answers for", async ({
  page,
  request,
}) => {
  const stamp = Date.now().toString(36);
  const schemaOwner = { key: `e2e-own-find-schema-${stamp}`, name: `E2E find schema owner ${stamp}` };
  const tableOwner = { key: `e2e-own-find-table-${stamp}`, name: `E2E find table owner ${stamp}` };
  const token = await apiLogin(request);
  const ownerIds = [await createOwner(request, token, schemaOwner), await createOwner(request, token, tableOwner)];
  const shop = await seedShop(request, "ownerfind");
  try {
    const schema = await schemaOf(request, shop);
    await login(page);

    // Nobody answers for any table of the database yet.
    await page.goto("/tables");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), "Without an owner");
    const tables = page.getByRole("table", { name: "Tables" });
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);

    // The query language asks the same, and the example for it is in the reference.
    await page.goto("/query");
    const editor = page.getByRole("textbox", { name: "Catalog query", exact: true });
    await page.getByRole("button", { name: "Language reference" }).click();
    await readyCollapse(page, "query-reference");
    await page.getByRole("button", { name: /^Tables nobody answers for/ }).click();
    await expect(editor).toContainText("t.owner IS NULL");
    const asked = `MATCH (t:Table) WHERE t.database = '${shop.name}' AND t.owner IS NULL RETURN t`;
    await writeQuery(page, editor, asked);
    const [unowned] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/query" }),
      page.getByRole("button", { name: "Run", exact: true }).click(),
    ]);
    expect(unowned.status()).toBe(200);
    const results = page.getByRole("table", { name: "Query results" });
    await expect(results.getByRole("row")).toHaveCount(1 + 6);

    // An owner on the schema reaches every table: none is without one now, and each shows it as inherited.
    await annotate(request, token, schema, { ownerId: ownerIds[0].id });
    await page.goto("/tables");
    await expect(page.getByRole("combobox", { name: "Owner", exact: true })).toHaveValue("Without an owner");
    await expect(page.getByText("No tables match these filters.")).toBeVisible();
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), schemaOwner.name);
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);
    const customers = tables.getByRole("row", { name: /customers/ });
    await expect(badgeIn(customers, schemaOwner.name)).toHaveAttribute("data-variant", "outline");
    await expect(customers).toContainText("Inherited from schema");

    // Two tables get an owner of their own in one step; the nearest owner replaces the schema's.
    await tables.getByRole("checkbox", { name: "Select customers", exact: true }).check();
    await tables.getByRole("checkbox", { name: "Select orders", exact: true }).check();
    const bar = page.getByRole("region", { name: "Bulk actions" });
    await bar.getByRole("button", { name: "Set the owner" }).click();
    const dialog = page.getByRole("dialog", { name: "Set the owner" });
    await expect(dialog).toContainText("This changes 2 assets.");
    await pickOption(page, dialog.getByRole("combobox", { name: "Owner", exact: true }), tableOwner.name);
    const [bulk] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/assets/metadata" }),
      dialog.getByRole("button", { name: "Apply" }).click(),
    ]);
    expect(bulk.status()).toBe(200);
    await expect(page.getByText("Assets updated")).toBeVisible();
    await expect(bar).toHaveCount(0);
    await expect(tables.getByRole("row")).toHaveCount(1 + 4);
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), tableOwner.name);
    await expect(tables.getByRole("row")).toHaveCount(1 + 2);
    await expect(badgeIn(tables.getByRole("row", { name: /customers/ }), tableOwner.name)).toHaveCount(0);
    await expect(tables.getByRole("row", { name: /customers/ })).toContainText(tableOwner.name);

    // Without an owner of its own, a table goes back to the schema's.
    await tables.getByRole("checkbox", { name: "Select customers", exact: true }).check();
    await bar.getByRole("button", { name: "Set the owner" }).click();
    const clearing = page.getByRole("dialog", { name: "Set the owner" });
    await pickOption(page, clearing.getByRole("combobox", { name: "Owner", exact: true }), "No owner of its own");
    await clearing.getByRole("button", { name: "Apply" }).click();
    await expect(tables.getByRole("row")).toHaveCount(1 + 1);
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), schemaOwner.name);
    await expect(tables.getByRole("row")).toHaveCount(1 + 5);

    // Columns have no owner of their own, so a list of them offers none to set.
    await page.goto("/columns");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await page.getByRole("table", { name: "Columns" }).getByRole("checkbox", { name: "Select email", exact: true }).check();
    await expect(page.getByRole("region", { name: "Bulk actions" }).getByRole("button", { name: "Set origin" })).toBeVisible();
    await expect(page.getByRole("button", { name: "Set the owner" })).toHaveCount(0);

    // The query now finds nothing that is without an owner.
    await page.goto("/query");
    await writeQuery(page, editor, asked);
    await page.getByRole("button", { name: "Run", exact: true }).click();
    await expect(page.getByText("No asset matches this query.")).toBeVisible();
  } finally {
    await shop.cleanup();
    for (const owner of ownerIds) await deleteOwner(owner.id);
  }
});

test("an administrator ties an owner to a team of Toadie, the owner's name follows the team, and it is deleted only once untied", async ({
  page,
  request,
}) => {
  // Three waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(150_000);
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-tie");
  const title = `E2E team ${identifier}`;
  const renamed = `E2E team renamed ${identifier}`;
  const key = `e2e-own-team-${Date.now().toString(36)}`;
  const name = `E2E owner to tie ${identifier}`;
  const token = await apiLogin(request);
  const owner = await createOwner(request, token, { key, name });
  const tie = `/api/v1/owners/${owner.id}/toadie-team`;
  try {
    const teamId = await addToadieEntity(request, { blueprint: "_team", identifier, title });
    await awaitInCopy(request, token, identifier, title);
    await login(page);
    await page.goto("/owners");
    const row = page.getByRole("row").filter({ hasText: key });

    // Tied from the owner's form: the owner takes the team's title as its name.
    await page.getByRole("button", { name: `Edit ${name}`, exact: true }).click();
    let form = await readyFormDialog(page, "Edit owner");
    // The search knows titles and identifiers, not the option's whole label.
    await form.getByRole("combobox", { name: "Team in Toadie", exact: true }).fill(identifier);
    await page.getByRole("option", { name: `${title} (${identifier})`, exact: true }).click();
    const [tied] = await Promise.all([
      waitForApi(page, { method: "PUT", path: tie }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(tied.status()).toBe(204);
    await expect(page.getByText("Owner saved")).toBeVisible();
    // The identifier alone, in the team's column: the titles of this journey hold it too.
    await expect(row.getByText(identifier, { exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: `Edit ${title}`, exact: true })).toBeVisible();

    // A rename in Toadie arrives with a later reading.
    await changeToadieEntity(request, teamId, { title: renamed });
    await awaitInCopy(request, token, identifier, renamed);
    await expect(async () => {
      await page.reload();
      await expect(page.getByRole("button", { name: `Edit ${renamed}`, exact: true })).toBeVisible({ timeout: 2_000 });
    }).toPass({ timeout: 30_000 });

    // Tied, it cannot be deleted.
    await page.getByRole("button", { name: `Delete ${renamed}`, exact: true }).click();
    const confirm = page.getByRole("dialog", { name: "Delete this owner?" });
    const [refused] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${owner.id}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(refused.status()).toBe(409);
    await expect(confirm.getByText("Tied to a team in Toadie; untie it first")).toBeVisible();
    await confirm.getByRole("button", { name: "Cancel" }).click();

    // The name is locked while the tie stands; clearing the team unties on saving, and the name stays.
    await page.getByRole("button", { name: `Edit ${renamed}`, exact: true }).click();
    form = await readyFormDialog(page, "Edit owner");
    const nameField = form.getByRole("textbox", { name: "Name", exact: true });
    await expect(nameField).toHaveValue(renamed);
    await expect(nameField).not.toBeEditable();
    await expect(nameField).toHaveAccessibleDescription("The name cannot be changed while the owner is tied to a team in Toadie");
    await form.getByRole("button", { name: "Remove the tie to the team" }).click();
    const [untied] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: tie }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(untied.status()).toBe(204);
    await expect(row).toContainText(renamed);
    await expect(row.getByText(identifier, { exact: true })).toHaveCount(0);

    await page.getByRole("button", { name: `Delete ${renamed}`, exact: true }).click();
    const [deleted] = await Promise.all([
      waitForApi(page, { method: "DELETE", path: `/api/v1/owners/${owner.id}` }),
      confirm.getByRole("button", { name: "Delete", exact: true }).click(),
    ]);
    expect(deleted.status()).toBe(204);
    await expect(row).toHaveCount(0);
  } finally {
    // A tied owner is not deleted, and a team goes only after its tie: both with a client of its own, also after a timeout.
    await withOwnApi(async (api, own) => {
      await api.delete(tie, { headers: bearer(own) });
      await removeToadieEntities(api, identifier);
    });
    await deleteOwner(owner.id);
  }
});

test("an entity of Toadie whose team is tied to an owner gives that owner to the schema linked to it and to its table, and the list finds the table by it", async ({
  page,
  request,
}) => {
  // Two waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-tie-owned");
  // The owner takes the team's title as its name when it is tied.
  const team = `E2E squad ${identifier}`;
  const entity = `${identifier}-db`;
  const entityTitle = `E2E store ${identifier}`;
  const token = await apiLogin(request);
  const owner = await createOwner(request, token, {
    key: `e2e-own-by-team-${Date.now().toString(36)}`,
    name: `E2E owner by team ${identifier}`,
  });
  const tie = `/api/v1/owners/${owner.id}/toadie-team`;
  const shop = await seedShop(request, "ownerteam");
  try {
    await addToadieEntity(request, { blueprint: "_team", identifier, title: team });
    await addToadieEntity(request, { blueprint: "resource", identifier: entity, title: entityTitle, team: identifier });
    await awaitInCopy(request, token, identifier, team);
    await awaitInCopy(request, token, entity, entityTitle);
    const tied = await request.put(tie, { headers: bearer(token), data: { identifier } });
    expect(tied.status(), "tie the owner to the team, by API").toBe(204);
    const schema = await schemaOf(request, shop);
    const table = await tableOf(request, shop, "customers");
    await login(page);

    // Linked on the schema's page, which then names the owner without a reload.
    await page.goto(`/assets/${schema.id}`);
    let metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText("No owner")).toBeVisible();
    await cardOf(page, "Toadie").getByRole("button", { name: "Add a reference" }).click();
    const form = await readyFormDialog(page, "Add a reference to Toadie");
    await form.getByRole("combobox", { name: "Find in Toadie" }).fill(entityTitle);
    await page.getByRole("option", { name: `${entityTitle}, resource / ${entity}`, exact: true }).click();
    const [linked] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${schema.id}/toadie-references` }),
      form.getByRole("button", { name: "Save", exact: true }).click(),
    ]);
    expect(linked.status()).toBe(201);
    await expect(metadata.getByText(team, { exact: true })).toBeVisible();
    await expect(metadata.getByText(`From Toadie: team ${team}`, { exact: true })).toBeVisible();

    // The table below has it from the schema, and says that it is from Toadie.
    await page.goto(`/assets/${table.id}`);
    metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText(team, { exact: true })).toBeVisible();
    await expect(metadata.getByText(/^From Toadie, inherited from schema/)).toBeVisible();
    await expect(metadata.getByRole("link", { name: shop.schema, exact: true })).toHaveAttribute("href", `/assets/${schema.id}`);

    // Found by it in the list.
    await page.goto("/tables");
    await openFilters(page);
    await pickOption(page, page.getByRole("combobox", { name: "Database", exact: true }), shop.name, { type: true });
    await pickOption(page, page.getByRole("combobox", { name: "Owner", exact: true }), team, { type: true });
    const tables = page.getByRole("table", { name: "Tables" });
    await expect(tables.getByRole("row")).toHaveCount(1 + 6);
    await expect(badgeIn(tables.getByRole("row", { name: /customers/ }), team)).toHaveAttribute("data-variant", "outline");
  } finally {
    await shop.cleanup();
    // A tied owner is not deleted, and a team goes only after its tie: both with a client of its own, also after a timeout.
    await withOwnApi(async (api, own) => {
      await api.delete(tie, { headers: bearer(own) });
      await removeToadieEntities(api, identifier);
    });
    await deleteOwner(owner.id);
  }
});

test("where the owner set by hand differs from Toadie's, a person keeps it, later follows Toadie, and the history says both", async ({
  page,
  request,
}) => {
  // Two waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const identifier = uniqueText("e2e-tie-asked");
  // The owner takes the team's title as its name when it is tied.
  const team = `E2E asking squad ${identifier}`;
  const entity = `${identifier}-db`;
  const entityTitle = `E2E asked store ${identifier}`;
  const stamp = Date.now().toString(36);
  const byHand = { key: `e2e-own-by-hand-${stamp}`, name: `E2E owner by hand ${stamp}` };
  const byToadie = { key: `e2e-own-asked-${stamp}`, name: `E2E owner asked ${identifier}` };
  const token = await apiLogin(request);
  const hand = await createOwner(request, token, byHand);
  const tied = await createOwner(request, token, byToadie);
  const tie = `/api/v1/owners/${tied.id}/toadie-team`;
  const shop = await seedShop(request, "ownerask");
  try {
    await addToadieEntity(request, { blueprint: "_team", identifier, title: team });
    await addToadieEntity(request, { blueprint: "resource", identifier: entity, title: entityTitle, team: identifier });
    await awaitInCopy(request, token, identifier, team);
    await awaitInCopy(request, token, entity, entityTitle);
    expect((await request.put(tie, { headers: bearer(token), data: { identifier } })).status(), "tie the owner, by API").toBe(204);
    const schema = await schemaOf(request, shop);
    const linked = await request.post(`/api/v1/assets/${schema.id}/toadie-references`, {
      headers: bearer(token),
      data: { kind: "SAME", blueprint: "resource", identifier: entity },
    });
    expect(linked.status(), "link the schema to the entity, by API").toBe(201);
    await annotate(request, token, schema, { ownerId: hand.id });
    await login(page);

    // The owner set by hand counts, and the page asks which of the two should.
    await page.goto(`/assets/${schema.id}`);
    const metadata = cardOf(page, "Metadata");
    await expect(metadata.getByText(byHand.name, { exact: true })).toBeVisible();
    await expect(metadata.getByText(`Toadie says ${team}.`, { exact: true })).toBeVisible();
    const keep = metadata.getByRole("button", { name: `Keep ${byHand.name}`, exact: true });
    const follow = metadata.getByRole("button", { name: "Follow Toadie", exact: true });

    const [kept] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${schema.id}/owner-question/keep` }),
      keep.click(),
    ]);
    expect(kept.status()).toBe(204);
    await expect(page.getByText("Owner kept", { exact: true })).toBeVisible();
    await expect(metadata.getByText(/^Kept by .+\. Asked again when either owner changes\.$/)).toBeVisible();
    await expect(keep).toHaveCount(0);
    // The button that went away gave the keyboard to the owner.
    await expect(metadata.getByRole("group", { name: "Owner", exact: true })).toBeFocused();

    // A Keep is taken back by following Toadie after all.
    const [followed] = await Promise.all([
      waitForApi(page, { method: "POST", path: `/api/v1/assets/${schema.id}/owner-question/follow` }),
      follow.click(),
    ]);
    expect(followed.status()).toBe(204);
    await expect(metadata.getByText(`From Toadie: team ${team}`, { exact: true })).toBeVisible();
    await expect(metadata.getByText(byHand.name)).toHaveCount(0);
    await expect(metadata.getByText(/^(Toadie says|Kept by)/)).toHaveCount(0);
    await expect(follow).toHaveCount(0);

    const history = cardOf(page, "History");
    await expect(history).toContainText(`Owner kept: ${byHand.key}, although Toadie says ${byToadie.key}`);
    await expect(history).toContainText(`Owner ${byHand.key} removed: Toadie decides (${byToadie.key})`);
  } finally {
    await shop.cleanup();
    // A tied owner is not deleted, and a team goes only after its tie: both with a client of its own, also after a timeout.
    await withOwnApi(async (api, own) => {
      await api.delete(tie, { headers: bearer(own) });
      await removeToadieEntities(api, identifier);
    });
    await deleteOwner(hand.id);
    await deleteOwner(tied.id);
  }
});
