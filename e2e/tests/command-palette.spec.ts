import { expect, login, test } from "./helpers";

// The Ctrl K command palette: every page the session may see, plus the quick actions an
// administrator has. Owns nothing: it only navigates.
test("the command palette jumps to pages and offers an administrator's quick action", async ({ page }) => {
  await login(page);

  // The shortcut opens the palette; a page name narrows to that page and Enter goes there.
  await page.keyboard.press("Control+k");
  const search = page.getByPlaceholder("Jump to a page…");
  await expect(search).toBeVisible();
  await search.fill("Users");
  await page.keyboard.press("Enter");
  await expect(page.getByRole("heading", { name: "Users", exact: true })).toBeVisible();

  // The header trigger opens it too; a catalog page is one name away. (A palette that is still closing takes no part in the next
  // opening: it empties its search when it is gone, so every opening waits for that.)
  await expect(search).toBeHidden();
  await page.getByRole("button", { name: /jump to a page/i }).click();
  await search.fill("Duplicates");
  await page.keyboard.press("Enter");
  await expect(page).toHaveURL(/\/duplicates$/);
  await expect(page.getByRole("heading", { name: "Duplicates", exact: true })).toBeVisible();

  // An administrator also gets the quick action that creates a user.
  await expect(search).toBeHidden();
  await page.keyboard.press("Control+k");
  await search.fill("New user");
  await page.getByRole("button", { name: "New user" }).click();
  await expect(page).toHaveURL(/\/users\/new$/);

  // Nothing matching says so. The trigger opens it here: the new page has the cursor in its first field, where the shortcut is not heard.
  await expect(search).toBeHidden();
  await page.getByRole("button", { name: /jump to a page/i }).click();
  await search.fill("zzzz-no-such-page");
  await expect(page.getByText("Nothing found")).toBeVisible();
});
