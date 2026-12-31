import type { APIRequestContext, Page } from "@playwright/test";
import { apiLogin, bearer, createClient, revokeClient, withOwnApi } from "./catalog";
import { accountMenu, expect, expectNoAccessibilityViolations, login, readyDialog, test, uniqueText, waitForApi } from "./helpers";
import { TOADIE_LEFT_ALONE } from "./toadieStub";

// The switches of the Settings page: agent access and telemetry. Each is one setting of the whole stack, and the journeys beside
// these need agents allowed and read the telemetry panel, so this file is the Playwright project `switches`, which runs after
// `chromium`, one test at a time (README, "The switches"). Every journey puts its switch back as it found it, in `afterEach`.

type SwitchName = "AGENT_ACCESS" | "TELEMETRY";

async function switchIsOn(api: APIRequestContext, token: string, name: SwitchName): Promise<boolean> {
  const response = await api.get("/api/v1/switches", { headers: bearer(token) });
  expect(response.status(), "the switches").toBe(200);
  const { items } = (await response.json()) as { items: { name: SwitchName; enabled: boolean }[] };
  const found = items.find((item) => item.name === name);
  if (!found) throw new Error(`no switch ${name}`);
  return found.enabled;
}

async function setSwitch(api: APIRequestContext, token: string, name: SwitchName, enabled: boolean): Promise<void> {
  const response = await api.put(`/api/v1/switches/${name}`, { headers: bearer(token), data: { enabled } });
  expect(response.status(), `set ${name}: ${await response.text()}`).toBe(204);
}

/** The switch the running journey turns, as the journey found it. */
let found: { name: SwitchName; enabled: boolean } | undefined;

/** A journey's start: its switch on, and remembered as it was. */
async function startWithOn(api: APIRequestContext, token: string, name: SwitchName): Promise<void> {
  found = { name, enabled: await switchIsOn(api, token, name) };
  if (!found.enabled) await setSwitch(api, token, name, true);
}

test.beforeEach(() => {
  // Set by global-setup.ts where it sets nothing on the stack (the Toadie name is for the first thing it left alone).
  const leftAlone = process.env[TOADIE_LEFT_ALONE] !== undefined;
  if (process.env.CI) expect(leftAlone, "CI must name its stack with E2E_BASE_URL, so that the suite may turn its switches").toBe(false);
  test.skip(
    leftAlone,
    "The suite was not told which stack to use (E2E_BASE_URL or E2E_COMPOSE_PROJECT), so it turns no switch of this one",
  );
});

// A hook and not a `finally`: it has time of its own where the journey used up all of its.
test.afterEach(async () => {
  if (!found) return;
  const { name, enabled } = found;
  found = undefined;
  await withOwnApi((api, token) => setSwitch(api, token, name, enabled));
});

/** What the MCP endpoint answers a key that asks for the list of tools. */
async function mcpStatus(request: APIRequestContext, apiKey: string): Promise<number> {
  const response = await request.post("/integration/mcp", {
    headers: { Authorization: `Bearer ${apiKey}`, Accept: "application/json, text/event-stream" },
    data: { jsonrpc: "2.0", id: 1, method: "tools/list" },
  });
  return response.status();
}

/**
 * The card of one switch on the Settings page. The telemetry panel beside the page has a heading "Telemetry" too. Its switch is
 * never clicked with `force`, which does not wait until the page lies still and misses while it is rearranged for another width.
 */
function switchCard(page: Page, title: string) {
  return page
    .getByRole("main")
    .locator(".mantine-Paper-root")
    .filter({ has: page.getByRole("heading", { level: 3, name: title, exact: true }) });
}

/** The page is no wider than the screen. */
async function expectNoSidewaysScrolling(page: Page) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
}

const DESKTOP = { width: 1280, height: 720 };
const PHONE = { width: 390, height: 844 };

test("an administrator turns agent access off, which stops a key that works, and on again, which lets the same key work", async ({
  page,
  request,
}) => {
  const token = await apiLogin(request);
  await startWithOn(request, token, "AGENT_ACCESS");
  const key = await createClient(request, token, uniqueText("e2e-switch-agent"), "read");
  try {
    expect(await mcpStatus(request, key.apiKey), "the key works before").toBe(200);
    let saves = 0;
    page.on("request", (sent) => {
      if (sent.method() === "PUT" && new URL(sent.url()).pathname === "/api/v1/switches/AGENT_ACCESS") saves += 1;
    });

    await login(page);
    await page.getByRole("link", { name: "Settings", exact: true }).click();
    const card = switchCard(page, "Agent access (MCP)");
    const toggle = card.getByRole("switch", { name: "Allow agent access" });
    await expect(toggle).toBeChecked();
    await expect(card.getByText("On", { exact: true })).toBeVisible();

    // The question, asked on a phone, says how many keys stop (others' keys count too), and leaving it changes nothing.
    await page.setViewportSize(PHONE);
    await toggle.click();
    const question = await readyDialog(page, "Turn off agent access?");
    await expect(question.getByText(/\b[1-9]\d* active API keys? stops? working\./)).toBeVisible();
    await expect(question.getByText("Keys are kept and work again when agent access is turned on.")).toBeVisible();
    await expect(question.getByRole("button", { name: "Turn off", exact: true })).toBeInViewport();
    await expect(question.getByRole("button", { name: "Cancel", exact: true })).toBeInViewport();
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await question.getByRole("button", { name: "Cancel", exact: true }).click();
    await expect(question).toBeHidden();
    await page.setViewportSize(DESKTOP);
    await expect(toggle).toBeChecked();
    expect(saves, "cancelling sends nothing").toBe(0);
    expect(await mcpStatus(request, key.apiKey), "the key works after a cancel").toBe(200);

    await toggle.click();
    const confirm = await readyDialog(page, "Turn off agent access?");
    const [turnedOff] = await Promise.all([
      waitForApi(page, { method: "PUT", path: "/api/v1/switches/AGENT_ACCESS" }),
      confirm.getByRole("button", { name: "Turn off", exact: true }).click(),
    ]);
    expect(turnedOff.status()).toBe(204);
    await expect(confirm).toBeHidden();
    await expect(page.getByText("Agent access turned off", { exact: true })).toBeVisible();
    await expect(toggle).not.toBeChecked();
    await expect(card.getByText("Off", { exact: true })).toBeVisible();
    // The toast may lie over a badge of the scrolled page, which axe then cannot judge.
    await expect(page.getByText("Agent access turned off", { exact: true })).toBeHidden();
    await expectNoAccessibilityViolations(page);
    expect(await mcpStatus(request, key.apiKey), "the endpoint is not there while agent access is off").toBe(404);

    // The page of the keys says why they do not work, and leads back to the switch.
    await card.getByRole("link", { name: "Manage API keys in Integration clients" }).click();
    await expect(page.getByRole("heading", { name: "Integration clients", exact: true })).toBeVisible();
    const notice = page.getByRole("main").getByRole("alert").filter({ hasText: "Agent access is off" });
    await expect(notice).toContainText("You can prepare keys here, but they do not work until agent access is turned on.");
    await page.setViewportSize(PHONE);
    const back = notice.getByRole("link", { name: "Turn it on in Settings" });
    await back.scrollIntoViewIfNeeded();
    await expect(back).toBeInViewport();
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page);
    await page.setViewportSize(DESKTOP);
    await back.click();
    await expect(page).toHaveURL((url) => url.pathname === "/settings");
    await expect(toggle).not.toBeChecked();

    // Turning it on asks too, for every key that was not revoked works at once.
    await page.setViewportSize(PHONE);
    await toggle.click();
    const start = await readyDialog(page, "Turn on agent access?");
    await expect(start.getByText(/\b[1-9]\d* active API keys? works? at once\./)).toBeVisible();
    await expect(start.getByRole("button", { name: "Turn on", exact: true })).toBeInViewport();
    await expectNoSidewaysScrolling(page);
    await expectNoAccessibilityViolations(page, { include: ["[role=dialog]"] });
    await page.setViewportSize(DESKTOP);
    const [turnedOn] = await Promise.all([
      waitForApi(page, { method: "PUT", path: "/api/v1/switches/AGENT_ACCESS" }),
      start.getByRole("button", { name: "Turn on", exact: true }).click(),
    ]);
    expect(turnedOn.status()).toBe(204);
    await expect(page.getByText("Agent access turned on", { exact: true })).toBeVisible();
    await expect(toggle).toBeChecked();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    expect(await mcpStatus(request, key.apiKey), "the same key works again, with no restart").toBe(200);

    await page.getByRole("link", { name: "Integration clients", exact: true }).click();
    await expect(page.getByRole("heading", { name: "Integration clients", exact: true })).toBeVisible();
    await expect(page.getByText("Agent access is off", { exact: true })).toHaveCount(0);
  } finally {
    await withOwnApi(async (api, adminToken) => {
      await revokeClient(api, adminToken, key.id);
    });
  }
});

test("an administrator turns telemetry off, the telemetry panel says so and leads to Settings, and on again it no longer does", async ({
  page,
  request,
}) => {
  await startWithOn(request, await apiLogin(request), "TELEMETRY");

  await login(page);
  await accountMenu(page).click();
  await page.getByRole("menuitem", { name: "Telemetry panel" }).click();
  const panel = page.getByRole("complementary", { name: "Telemetry" });
  // The sections are there once the figures were read.
  await expect(panel.getByRole("button", { name: "Memory" })).toBeVisible();
  await expect(panel.getByText("Telemetry is off", { exact: true })).toHaveCount(0);

  await page.getByRole("link", { name: "Settings", exact: true }).click();
  const card = switchCard(page, "Telemetry");
  const toggle = card.getByRole("switch", { name: "Collect telemetry" });
  await expect(toggle).toBeChecked();
  const [turnedOff] = await Promise.all([
    waitForApi(page, { method: "PUT", path: "/api/v1/switches/TELEMETRY" }),
    toggle.click(),
  ]);
  expect(turnedOff.status()).toBe(204);
  await expect(page.getByText("Telemetry turned off", { exact: true })).toBeVisible();
  await expect(toggle).not.toBeChecked();
  await expect(card.getByText("Off", { exact: true })).toBeVisible();

  // The panel that was open beside the page says it at once, and still does on another page.
  const notice = panel.getByRole("alert").filter({ hasText: "Telemetry is off" });
  await expect(notice).toContainText("Nothing is collected while it is off. The figures collected earlier stay.");
  await page.getByRole("link", { name: "Overview", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Overview", exact: true })).toBeVisible();
  await page.reload();
  await expect(panel.getByRole("button", { name: "Memory" })).toBeVisible();
  await expect(notice).toBeVisible();
  await expectNoAccessibilityViolations(page, { include: ["aside"] });
  await notice.getByRole("link", { name: "Turn it on in Settings" }).click();
  await expect(page).toHaveURL((url) => url.pathname === "/settings");

  await expect(toggle).not.toBeChecked();
  const [turnedOn] = await Promise.all([
    waitForApi(page, { method: "PUT", path: "/api/v1/switches/TELEMETRY" }),
    toggle.click(),
  ]);
  expect(turnedOn.status()).toBe(204);
  await expect(page.getByText("Telemetry turned on", { exact: true })).toBeVisible();
  await expect(toggle).toBeChecked();
  await expect(panel.getByText("Telemetry is off", { exact: true })).toHaveCount(0);

  // Read anew: the pause is not said to be a process that stopped.
  await page.reload();
  await expect(toggle).toBeChecked();
  await expect(panel.getByRole("button", { name: "Memory" })).toBeVisible();
  await expect(panel.getByText("Telemetry is off", { exact: true })).toHaveCount(0);
  await expect(panel.getByText("A process has stopped reporting", { exact: true })).toHaveCount(0);
});
