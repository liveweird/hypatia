import { apiLogin, bearer, withOwnApi } from "./catalog";
import { expect, login, test, uniqueText, waitForApi } from "./helpers";

// Owns: one throwaway regular user (e2e marker in its email), deleted in `finally`. It reads and changes nothing else: the choice is
// the person's own, so no other journey sees it, and the mail itself waits an hour for a suggestion, which a browser journey does not.

const LABEL = "Email me when suggestions are waiting";

test("a person switches on the mail about waiting suggestions for themselves, it survives a reload, and nobody else can do it for them", async ({ page, request }) => {
  const token = await apiLogin(request);
  const name = uniqueText("E2E Mail Person");
  const email = `${name.toLowerCase().replace(/[^a-z0-9-]/g, "-")}@hypatia.local`;
  const password = uniqueText("mail-pw");
  const created = await request.post("/api/v1/users", { headers: bearer(token), data: { name, email, password } });
  expect(created.status(), "create the user").toBe(201);
  const id = ((await created.json()) as { id: number }).id;
  const path = `/api/v1/users/${id}/suggestion-mail`;
  try {
    await login(page, email, password);
    await page.goto("/suggestions");
    const toggle = page.getByRole("switch", { name: LABEL });
    // Off until they turn it on, with its one line of explanation.
    await expect(toggle).toBeEnabled();
    await expect(toggle).not.toBeChecked();
    await expect(toggle).toHaveAccessibleDescription("At most once a day, and only when something new waits.");

    // It saves at once.
    const on = waitForApi(page, { method: "PUT", path });
    // A click and not `check()`: the switch follows the save, a moment after the click, and `check()` looks at once.
    await toggle.click({ force: true });
    expect((await on).status()).toBe(204);
    await expect(toggle).toBeChecked();

    // What is shown after a reload is the server's.
    await page.reload();
    await expect(page.getByRole("switch", { name: LABEL })).toBeChecked();
    const mine = await page.evaluate(async (target) => {
      const response = await fetch(`/api/v1/users/${target}`, { headers: { Authorization: `Bearer ${localStorage.getItem("hypatia.auth.token")}` } });
      return ((await response.json()) as { suggestionMail: boolean }).suggestionMail;
    }, id);
    expect(mine).toBe(true);

    // An administrator may not sign somebody else up, nor take them off.
    const refused = await request.put(path, { headers: bearer(token), data: { enabled: false } });
    expect(refused.status(), "an administrator is refused").toBe(403);
    await expect(page.getByRole("switch", { name: LABEL })).toBeChecked();

    // Fine on a phone: the line is wrapped, not cut or pushed out of the page.
    await page.setViewportSize({ width: 390, height: 844 });
    await expect(page.getByRole("switch", { name: LABEL })).toBeVisible();
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);

    // And off again.
    const off = waitForApi(page, { method: "PUT", path });
    // By keyboard: the page is still settling into the phone's width, and a forced click lands where the switch was.
    await page.getByRole("switch", { name: LABEL }).press("Space");
    expect((await off).status()).toBe(204);
    await page.reload();
    // Not "unchecked" while the choice is still being read: the switch is disabled until it is known.
    await expect(page.getByRole("switch", { name: LABEL })).toBeEnabled();
    await expect(page.getByRole("switch", { name: LABEL })).not.toBeChecked();
  } finally {
    await withOwnApi(async (api, adminToken) => {
      await api.delete(`/api/v1/users/${id}`, { headers: bearer(adminToken) });
    });
  }
});
