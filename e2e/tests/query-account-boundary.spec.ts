import { accountMenu, createUserViaUi, deleteUserRow, expect, login, signOut, test, uniqueText } from "./helpers";

async function signInWithoutClearingStorage(page: Parameters<typeof login>[0], email: string, password: string) {
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill(email);
  await page.getByRole("textbox", { name: "Password" }).fill(password);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await expect(accountMenu(page)).toBeVisible({ timeout: 15_000 });
}

test("a private saved query stays with its author and a public one is shared read-only", async ({ page }) => {
  await login(page);
  const userA = await createUserViaUi(page, "E2E Query Owner A");
  const userB = await createUserViaUi(page, "E2E Query Owner B");
  const privateName = uniqueText("E2E private boundary query");
  const publicName = uniqueText("E2E public boundary query");
  const privateText = "MATCH (t:Table) WHERE t.name = 'private-boundary' RETURN t";
  const publicText = "MATCH (t:Table) WHERE t.name = 'public-boundary' RETURN t";
  const createdIds: number[] = [];

  try {
    await signOut(page);
    await signInWithoutClearingStorage(page, userA.email, userA.password);
    const tokenA = await page.evaluate(() => localStorage.getItem("hypatia.auth.token"));
    expect(tokenA).not.toBeNull();
    const headersA = { Authorization: `Bearer ${tokenA}` };
    const privateId = await createSaved(page, headersA, privateName, "PRIVATE", privateText);
    const publicId = await createSaved(page, headersA, publicName, "PUBLIC", publicText);
    createdIds.push(privateId, publicId);

    // The author sees both in the picker, as hers, and may change them.
    await page.goto("/query");
    await expect(page.getByRole("heading", { name: "Query", exact: true })).toBeVisible();
    const pickerA = page.getByRole("combobox", { name: "Saved queries", exact: true });
    await pickerA.click();
    await expect(page.getByRole("option", { name: privateName, exact: true })).toBeVisible();
    await page.getByRole("option", { name: privateName, exact: true }).click();
    await expect(page.getByRole("textbox", { name: "Catalog query" })).toContainText(privateText);
    await expect(page.getByRole("button", { name: "Rename or share" })).toBeVisible();

    // Another account on the same browser, without clearing its storage.
    await signOut(page);
    await signInWithoutClearingStorage(page, userB.email, userB.password);
    const tokenB = await page.evaluate(() => localStorage.getItem("hypatia.auth.token"));
    const headersB = { Authorization: `Bearer ${tokenB}` };
    await page.goto("/query");
    await expect(page.getByRole("heading", { name: "Query", exact: true })).toBeVisible();
    // Nothing of A's private query is left in the editor, and the picker offers only the shared one.
    await expect(page.getByRole("textbox", { name: "Catalog query" })).not.toContainText("private-boundary");
    const pickerB = page.getByRole("combobox", { name: "Saved queries", exact: true });
    await pickerB.click();
    await expect(page.getByRole("option", { name: privateName, exact: true })).toHaveCount(0);
    const shared = page.getByRole("option", { name: new RegExp(`^${publicName} \\(.+\\)$`) });
    await expect(shared).toBeVisible();
    await shared.click();
    await expect(page.getByRole("textbox", { name: "Catalog query" })).toContainText(publicText);
    // Somebody else's public query can be used, never changed.
    await expect(page.getByText(/^Saved by .+\. Only they can change it\.$/)).toBeVisible();
    await expect(page.getByRole("button", { name: "Rename or share" })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Save changes" })).toHaveCount(0);

    // The server agrees: the private one does not exist for B, the public one is not B's to change.
    expect((await page.request.get(`/api/v1/saved-queries/${privateId}`, { headers: headersB })).status()).toBe(404);
    expect((await page.request.get(`/api/v1/saved-queries/${publicId}`, { headers: headersB })).status()).toBe(200);
    const change = await page.request.put(`/api/v1/saved-queries/${publicId}`, {
      headers: headersB,
      data: { name: publicName, visibility: "PUBLIC", query: "MATCH (t:Table) RETURN t" },
    });
    expect(change.status()).toBe(403);
    const removal = await page.request.delete(`/api/v1/saved-queries/${publicId}`, { headers: headersB });
    expect(removal.status()).toBe(403);
  } finally {
    // The queries belong to user A: only A can delete them, so A signs in once more.
    await signOut(page);
    await signInWithoutClearingStorage(page, userA.email, userA.password);
    const tokenA = await page.evaluate(() => localStorage.getItem("hypatia.auth.token"));
    for (const id of createdIds) {
      const deleted = await page.request.delete(`/api/v1/saved-queries/${id}`, { headers: { Authorization: `Bearer ${tokenA}` } });
      expect([204, 404]).toContain(deleted.status());
    }
    await login(page);
    await deleteUserRow(page, userA.name);
    await deleteUserRow(page, userB.name);
  }
});

async function createSaved(
  page: Parameters<typeof login>[0],
  headers: Record<string, string>,
  name: string,
  visibility: "PRIVATE" | "PUBLIC",
  query: string,
): Promise<number> {
  const created = await page.request.post("/api/v1/saved-queries", { headers, data: { name, visibility, query } });
  expect(created.status()).toBe(201);
  return ((await created.json()) as { id: number }).id;
}
