import type { APIRequestContext } from "@playwright/test";
import { apiLogin, bearer, createClient, createOwner, deleteOwner, mcpCall, revokeClient, seedShop, tableOf, withOwnApi } from "./catalog";
import { cardOf, expect, login, openSuggestionsOf, pickOption, test, uniqueText, waitForApi } from "./helpers";
import { addToadieEntity, awaitInCopy, changeToadieEntity, needsToadieStub, removeToadieEntities } from "./toadieStub";

// Owns, per journey: one throwaway database (e2e-agentref-…, e2e-agentref-now-…, e2e-agentref-edit-…, e2e-agentref-moved-…) with a source schema of its own, one key
// (revoked in `finally`), one owner (key e2e-own-agentref-…; the journeys that edit and rename have a second, e2e-own-agentother-…) and a team of the stand-in Toadie (identifier e2e-agentref-…) with entities of it.

/** A team with an owner tied to it and one entity of the team, all read by Hypatia; `undo` takes them away, also after a timeout. */
async function ownedEntity(request: APIRequestContext, token: string) {
  const identifier = uniqueText("e2e-agentref");
  const team = `E2E agents squad ${identifier}`;
  const entity = { blueprint: "resource" as const, identifier: `${identifier}-db`, title: `E2E agents store ${identifier}` };
  const owner = await createOwner(request, token, { key: identifier.replace("e2e-", "e2e-own-"), name: `E2E owner ${identifier}` });
  const tie = `/api/v1/owners/${owner.id}/toadie-team`;
  const undo = async () => {
    // A tied owner is not deleted, and a team goes only after its tie.
    await withOwnApi(async (api, own) => {
      await api.delete(tie, { headers: bearer(own) });
      await removeToadieEntities(api, identifier);
    });
    await deleteOwner(owner.id);
  };
  let entityId;
  try {
    await addToadieEntity(request, { blueprint: "_team", identifier, title: team });
    entityId = await addToadieEntity(request, { ...entity, team: identifier });
    await awaitInCopy(request, token, identifier, team);
    await awaitInCopy(request, token, entity.identifier, entity.title);
    expect((await request.put(tie, { headers: bearer(token), data: { identifier } })).status(), "tie the owner, by API").toBe(204);
  } catch (error) {
    await undo();
    throw error;
  }
  return { team, teamIdentifier: identifier, entity, entityId, undo };
}

/** The path of the request that approves the one suggestion of the key that waits about an asset. */
async function approvePath(request: APIRequestContext, apiKey: string, assetPath: string): Promise<string> {
  const listed = await mcpCall(request, apiKey, "list_suggestions", { within: assetPath, status: "PENDING" });
  const own = (listed.data.items as Array<{ id: number; path: string }>).filter((item) => item.path === assetPath);
  expect(own, `one suggestion waits about ${assetPath}`).toHaveLength(1);
  return `/api/v1/suggestions/${own[0].id}/approve`;
}

test("an agent with a write key says which entity of Toadie a table is, and a person sees the owner that follows before approving it", async ({
  page,
  request,
}) => {
  // Two waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const token = await apiLogin(request);
  const { team, teamIdentifier, entity, undo } = await ownedEntity(request, token);
  const shop = await seedShop(request, "agentref");
  const agent = uniqueText("e2e-agentref-agent");
  const writer = await createClient(request, token, agent, "write");
  try {
    const table = await tableOf(request, shop, "customers");
    const note = "Its README calls this table the customer store";
    const item = { path: table.path, kind: "SAME", blueprint: entity.blueprint, identifier: entity.identifier, note };
    const suggested = await mcpCall(request, writer.apiKey, "add_toadie_references", { items: [item] });
    expect(suggested.isError, JSON.stringify(suggested.data)).toBe(false);
    expect(suggested.data).toMatchObject({ mode: "suggested", suggested: 1 });
    // An entity that Toadie does not have is refused, and so is a team, whether there is one or not.
    for (const wrong of [{ identifier: `${entity.identifier}-typo` }, { blueprint: "_team", identifier: teamIdentifier }]) {
      const refused = await mcpCall(request, writer.apiKey, "add_toadie_references", { items: [{ ...item, ...wrong }] });
      expect(refused.isError).toBe(true);
      expect(refused.data).toMatchObject({ code: "BAD_REQUEST" });
    }

    // Nothing looks confirmed: neither the reference nor the owner that would follow from it.
    await login(page);
    await page.goto(`/assets/${table.id}`);
    const metadata = cardOf(page, "Metadata");
    await expect(cardOf(page, "Suggestions")).toContainText("1 waiting for a decision");
    await expect(cardOf(page, "Toadie")).not.toContainText(entity.title);
    await expect(metadata).not.toContainText(team);

    // The person sees the entity by its title, the agent's note and whose the table would become, on the row and beside the button.
    const list = await openSuggestionsOf(page, shop);
    const row = list.getByRole("row", { name: `Add a Toadie reference: customers, key ${agent}` });
    await expect(row).toContainText(entity.title);
    await expect(row).toContainText(note);
    await expect(row).toContainText(`If approved, Toadie gives this asset the owner ${team}.`);
    await row.getByRole("checkbox").check();
    await expect(page.getByText("1 of them can change who owns an asset and what is below it.", { exact: true })).toBeVisible();
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      page
        .getByRole("region", { name: "Decide on the selected suggestions" })
        .getByRole("button", { name: "Approve 1", exact: true })
        .click(),
    ]);
    expect(approved.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("1 suggestion approved.");

    // The table is that entity now, its owner is the team's, and the history names the key that suggested it.
    await page.goto(`/assets/${table.id}`);
    await expect(cardOf(page, "Toadie")).toContainText(entity.title);
    await expect(cardOf(page, "Toadie")).toContainText(note);
    await expect(cardOf(page, "Toadie")).not.toContainText("via an agent");
    await expect(metadata.getByText(`From Toadie: team ${team}`, { exact: true })).toBeVisible();
    await expect(cardOf(page, "History")).toContainText(`From a suggestion by ${agent}`);

    // The agent reads it as the catalog's own, with no word of the team but the owner's name.
    const seen = await mcpCall(request, writer.apiKey, "get_asset", { path: table.path });
    expect(seen.data.toadieReferences).toEqual([
      expect.objectContaining({ kind: "SAME", identifier: entity.identifier, title: entity.title, state: "CURRENT", note }),
    ]);
    expect(JSON.stringify(seen.data.toadieReferences)).not.toContain(team);
  } finally {
    await withOwnApi((api, own) => revokeClient(api, own, writer.id));
    await shop.cleanup();
    await undo();
  }
});

test("a person rewrites the note of a suggested reference while approving it, and is told that a suggested owner is not the one Toadie names", async ({
  page,
  request,
}) => {
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const token = await apiLogin(request);
  const { team, entity, undo } = await ownedEntity(request, token);
  const key = uniqueText("e2e-own-agentother");
  const other = await createOwner(request, token, { key, name: `E2E other owner ${key}` });
  const shop = await seedShop(request, "agentref-edit");
  const agent = uniqueText("e2e-agentref-editor");
  const writer = await createClient(request, token, agent, "write");
  try {
    const table = await tableOf(request, shop, "customers");
    const note = "The agent guessed this from the name";
    const rewritten = "Checked with the squad: this is their customer store";
    const reference = { path: table.path, kind: "SAME", blueprint: entity.blueprint, identifier: entity.identifier, note };
    const suggested = await mcpCall(request, writer.apiKey, "add_toadie_references", { items: [reference] });
    expect(suggested.data).toMatchObject({ mode: "suggested", suggested: 1 });

    // The note is edited in the dialog, and the reference carries the person's words.
    await login(page);
    const list = await openSuggestionsOf(page, shop);
    await list.getByRole("button", { name: "More for: Add a Toadie reference, customers", exact: true }).click();
    await page.getByRole("menuitem", { name: "Edit and approve…", exact: true }).click();
    const edit = page.getByRole("dialog", { name: "Edit and approve", exact: true });
    const field = edit.getByRole("textbox", { name: "Note on the reference", exact: true });
    await expect(field).toHaveValue(note);
    await field.fill(rewritten);
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: await approvePath(request, writer.apiKey, table.path) }),
      edit.getByRole("button", { name: "Approve", exact: true }).click(),
    ]);
    expect(approved.status()).toBe(204);
    await page.goto(`/assets/${table.id}`);
    await expect(cardOf(page, "Toadie")).toContainText(rewritten);
    await expect(cardOf(page, "Toadie")).not.toContainText(note);
    await expect(cardOf(page, "History")).toContainText("The approver changed the suggestion before approving it.");

    // Toadie names the team's owner now, and the agent suggests another: said on the row and in the dialog, for the owner picked there.
    const owned = await mcpCall(request, writer.apiKey, "annotate_assets", { items: [{ path: table.path, owner: key }] });
    expect(owned.data).toMatchObject({ mode: "suggested", suggested: 1 });
    // The list opens narrowed to the database again: the filter is remembered.
    await page.goto("/suggestions");
    const warning = `Toadie names ${team} for this asset, so once this is approved the asset waits under Owners to decide`;
    const row = list.getByRole("row", { name: `Set the owner: customers, key ${agent}` });
    await expect(row).toContainText(warning);
    await row.getByRole("button", { name: "More for: Set the owner, customers", exact: true }).click();
    await page.getByRole("menuitem", { name: "Edit and approve…", exact: true }).click();
    await expect(edit).toContainText(warning);
    await pickOption(page, edit.getByRole("combobox", { name: "Owner", exact: true }), team, { type: true });
    await expect(edit).not.toContainText(warning);
    await pickOption(page, edit.getByRole("combobox", { name: "Owner", exact: true }), `E2E other owner ${key}`, { type: true });
    await expect(edit).toContainText(warning);
    const [set] = await Promise.all([
      waitForApi(page, { method: "POST", path: await approvePath(request, writer.apiKey, table.path) }),
      edit.getByRole("button", { name: "Approve", exact: true }).click(),
    ]);
    expect(set.status()).toBe(204);

    // What was said is what happens: the question is there, on the page of the table and as a number in the menu.
    await page.goto(`/assets/${table.id}`);
    await expect(cardOf(page, "Metadata")).toContainText(`Toadie says ${team}.`);
    await expect(cardOf(page, "Metadata").getByRole("button", { name: "Follow Toadie", exact: true })).toBeVisible();
    await expect(page.getByRole("link", { name: /^Owners to decide \d+\+? waiting for a decision$/ })).toBeVisible();
  } finally {
    await withOwnApi((api, own) => revokeClient(api, own, writer.id));
    await shop.cleanup();
    await deleteOwner(other.id);
    await undo();
  }
});

test("a suggested reference follows its entity through a rename in Toadie, and approving it with another owner says which one Toadie will name", async ({
  page,
  request,
}) => {
  // Three waits for Hypatia's next reading of the stand-in, each of up to 30 s.
  test.setTimeout(150_000);
  await needsToadieStub(request);
  const token = await apiLogin(request);
  const { team, entity, entityId, undo } = await ownedEntity(request, token);
  const key = uniqueText("e2e-own-agentother");
  const other = await createOwner(request, token, { key, name: `E2E other owner ${key}` });
  const shop = await seedShop(request, "agentref-moved");
  const agent = uniqueText("e2e-agentref-mover");
  const writer = await createClient(request, token, agent, "write");
  try {
    const table = await tableOf(request, shop, "customers");
    const reference = { path: table.path, kind: "SAME", blueprint: entity.blueprint, identifier: entity.identifier };
    const suggested = await mcpCall(request, writer.apiKey, "add_toadie_references", { items: [reference] });
    expect(suggested.data).toMatchObject({ mode: "suggested", suggested: 1 });
    const owned = await mcpCall(request, writer.apiKey, "annotate_assets", { items: [{ path: table.path, owner: key }] });
    expect(owned.data).toMatchObject({ mode: "suggested", suggested: 1 });

    const renamed = { identifier: `${entity.identifier}-moved`, title: `${entity.title} moved` };
    await changeToadieEntity(request, entityId, renamed);
    await awaitInCopy(request, token, renamed.identifier, renamed.title);

    // The entity goes by its new names, with the one the agent knew beneath, and is ready to approve: nothing reads "Changed since".
    await login(page);
    const list = await openSuggestionsOf(page, shop);
    const row = list.getByRole("row", { name: `Add a Toadie reference: customers, key ${agent}` });
    await expect(row).toContainText(renamed.title);
    await expect(row).toContainText(`When suggested: ${entity.blueprint} / ${entity.identifier}`);
    await expect(row).not.toContainText("Changed since");

    // Toadie names no owner yet, so the owner alone is nothing to warn about; with the reference it is.
    await list.getByRole("row", { name: `Set the owner: customers, key ${agent}` }).getByRole("checkbox").check();
    const warning = page.getByText(/^1 of them sets an owner other than the one Toadie will name once these are approved/);
    await expect(page.getByRole("region", { name: "Decide on the selected suggestions" })).toBeVisible();
    await expect(warning).toHaveCount(0);
    await row.getByRole("checkbox").check();
    await expect(warning).toBeVisible();
    await page.getByRole("button", { name: /^Show them/ }).click();
    await expect(page.getByRole("group", { name: "What they can do to owners" })).toContainText(`Toadie will name ${team} for it`);
    const [approved] = await Promise.all([
      waitForApi(page, { method: "POST", path: "/api/v1/suggestions/approve" }),
      page
        .getByRole("region", { name: "Decide on the selected suggestions" })
        .getByRole("button", { name: "Approve 2", exact: true })
        .click(),
    ]);
    expect(approved.status()).toBe(200);
    await expect(page.getByRole("group", { name: "What the decision did" })).toContainText("2 suggestions approved.");

    // What was said is what happens: the table is the renamed entity, and its owner waits for a decision.
    await page.goto(`/assets/${table.id}`);
    await expect(cardOf(page, "Toadie").getByText(`${entity.blueprint} / ${renamed.identifier}`, { exact: true })).toBeVisible();
    await expect(cardOf(page, "Metadata")).toContainText(`Toadie says ${team}.`);
  } finally {
    await withOwnApi((api, own) => revokeClient(api, own, writer.id));
    await shop.cleanup();
    await deleteOwner(other.id);
    await undo();
  }
});

test("an agent with a trusted key adds a reference at once, the page says it came through an agent, and the agent removes it again", async ({
  page,
  request,
}) => {
  test.setTimeout(120_000);
  await needsToadieStub(request);
  const token = await apiLogin(request);
  const { team, entity, undo } = await ownedEntity(request, token);
  const shop = await seedShop(request, "agentref-now");
  const agent = uniqueText("e2e-agentref-trusted");
  const trusted = await createClient(request, token, agent, "trusted");
  try {
    const table = await tableOf(request, shop, "orders");
    const item = { path: table.path, kind: "SAME", blueprint: entity.blueprint, identifier: entity.identifier };
    const added = await mcpCall(request, trusted.apiKey, "add_toadie_references", { items: [item] });
    expect(added.isError, JSON.stringify(added.data)).toBe(false);
    expect(added.data).toMatchObject({ mode: "applied" });
    // Saying it again changes nothing.
    const again = await mcpCall(request, trusted.apiKey, "add_toadie_references", { items: [item] });
    expect(again.data).toMatchObject({ mode: "applied", unchanged: 1 });

    await login(page);
    await page.goto(`/assets/${table.id}`);
    const toadie = cardOf(page, "Toadie");
    const metadata = cardOf(page, "Metadata");
    await expect(toadie).toContainText(entity.title);
    await expect(toadie).toContainText(`${agent} via an agent`);
    await expect(metadata.getByText(`From Toadie: team ${team}`, { exact: true })).toBeVisible();
    await expect(page.getByRole("heading", { name: "Suggestions", exact: true })).toHaveCount(0);

    // The agent finds the id of the reference where it reads the asset, and removes it.
    const seen = await mcpCall(request, trusted.apiKey, "get_asset", { path: table.path });
    const [reference] = seen.data.toadieReferences as Array<{ id: number }>;
    const removed = await mcpCall(request, trusted.apiKey, "remove_toadie_reference", { referenceId: reference.id });
    expect(removed.isError, JSON.stringify(removed.data)).toBe(false);
    expect(removed.data).toMatchObject({ mode: "applied", removed: true });

    await page.reload();
    await expect(cardOf(page, "History").getByText("via an agent")).toHaveCount(2);
    await expect(toadie).not.toContainText(entity.title);
    await expect(metadata).not.toContainText(team);
  } finally {
    await withOwnApi((api, own) => revokeClient(api, own, trusted.id));
    await shop.cleanup();
    await undo();
  }
});
