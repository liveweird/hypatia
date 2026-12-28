import { expect, login, readyCollapse, readyDialog, test } from "./helpers";

test("dialog actions wait for the entrance transition to finish", async ({ page }) => {
  await login(page);
  await page.goto("/databases");
  // Hold the real modal at its entrance state. No fabricated API data, fixed sleeps,
  // animation-duration changes, or server writes: the unsaved database form is cancelled below.
  const entrance = await page.addStyleTag({ content: ".mantine-Modal-content { opacity: 0 !important; }" });
  await page.getByRole("button", { name: "New database" }).click();
  const dialog = page.getByRole("dialog", { name: "New database", exact: true });
  await expect(dialog).toHaveCSS("opacity", "0");
  // Playwright considers an opacity-zero element visible: that check alone is insufficient.
  await expect(dialog).toBeVisible();

  let ready = false;
  const waiting = readyDialog(page, "New database").then((result) => {
    ready = true;
    return result;
  });
  try {
    // The browser round-trip lets an incorrectly immediate helper resolve. The correct
    // helper must still be waiting for opacity, not return an actionable dialog yet.
    await expect(dialog).toHaveCSS("opacity", "0");
    expect(ready).toBe(false);
  } finally {
    await entrance.evaluate((element) => element.parentNode?.removeChild(element));
    await waiting;
  }
  expect(ready).toBe(true);
  await expect(dialog).toHaveCSS("opacity", "1");
  await dialog.getByRole("button", { name: "Cancel", exact: true }).click();
  await expect(dialog).toBeHidden();
});

test("actions in a panel wait for it to finish opening", async ({ page }) => {
  await login(page);
  await page.goto("/query");
  // The real panel clips while it is not at rest, which is what the helper reads; held so while open, as if still opening.
  const panel = page.locator("#query-reference");
  await expect(panel).toHaveCSS("overflow", "hidden");
  const opening = await page.addStyleTag({ content: "#query-reference { overflow: hidden !important; }" });
  await page.getByRole("button", { name: "Language reference" }).click();
  const example = panel.getByRole("button", { name: /^Tables without a primary key/ });
  // Playwright considers the content of an opening panel visible: that check alone is insufficient.
  await expect(example).toBeVisible();

  let ready = false;
  const waiting = readyCollapse(page, "query-reference").then(() => {
    ready = true;
  });
  try {
    await expect(panel).toHaveCSS("overflow", "hidden");
    expect(ready).toBe(false);
  } finally {
    await opening.evaluate((element) => element.parentNode?.removeChild(element));
    await waiting;
  }
  await expect(panel).toHaveCSS("overflow", "visible");
});
