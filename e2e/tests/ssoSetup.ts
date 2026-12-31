import type { APIRequestContext, Page } from "@playwright/test";
import { BASE_URL } from "../playwright.config";
import { projectRunsService } from "../stack";
import { bearer, withOwnApi } from "./catalog";
import { expect } from "./helpers";

// Hypatia's single sign-on settings, which are set in the app (compose gives the app no setting for them). The suite uses the stub
// identity provider (e2e/stub-idp, compose.sso.yaml).

/** The stub as the browser and the suite reach it: its published port. */
export const SSO_STUB = process.env.E2E_SSO_STUB_URL ?? "http://localhost:18090";
/** The stub's issuer, as the app reaches it: its service name, at the port that is also the published one (compose.sso.yaml). */
export const SSO_ISSUER = `http://stub-idp:${new URL(SSO_STUB).port || "18090"}`;
/** The stub's one client: throwaway test values (compose.sso.yaml), not a credential. */
export const SSO_CLIENT_ID = "hypatia-e2e";
export const SSO_CLIENT_SECRET = "e2e-only-not-a-secret";
export const SSO_SCOPES = "openid email profile";
/** The label of the button the SSO journeys press. */
export const SSO_LABEL = "Okta";
/** What the sign-in page says to somebody single sign-on refuses, whatever the reason (EN `auth.ssoError.not_allowed`). */
export const SSO_NOT_ALLOWED_ALERT =
  "You cannot sign in through single sign-on. If you have a password, use it; otherwise contact your administrator.";

/** `GET /api/v1/sso/settings`, as far as the suite reads it. */
export interface SsoSettings {
  enabled: boolean;
  inEffect: boolean;
  label: string;
  issuer: string | null;
  clientId: string | null;
  scopes: string;
  allowedEmailDomains: string[];
  autoProvision: boolean;
  redirectUri: string | null;
  tested: boolean;
  inUse: { issuer: string; clientId: string; scopes: string; redirectUri: string; testedAt: number; testedByName: string } | null;
  revision: number;
}

export async function ssoSettingsOf(api: APIRequestContext, token: string): Promise<SsoSettings> {
  const response = await api.get("/api/v1/sso/settings", { headers: bearer(token) });
  expect(response.status(), "the single sign-on settings").toBe(200);
  return (await response.json()) as SsoSettings;
}

/** Saves the stub's values over [now]. Without a [clientSecret] the stored one stays. */
async function save(
  api: APIRequestContext,
  token: string,
  now: SsoSettings,
  { enabled, clientSecret }: { enabled: boolean; clientSecret: string | null },
): Promise<SsoSettings> {
  const response = await api.put("/api/v1/sso/settings", {
    headers: bearer(token),
    data: {
      label: SSO_LABEL,
      issuer: SSO_ISSUER,
      clientId: SSO_CLIENT_ID,
      clientSecret,
      scopes: SSO_SCOPES,
      allowedEmailDomains: [],
      autoProvision: true,
      enabled,
      revision: now.revision,
    },
  });
  expect(response.status(), `save the single sign-on settings: ${await response.text()}`).toBe(200);
  return (await response.json()) as SsoSettings;
}

async function redirectOf(api: APIRequestContext, url: string): Promise<string> {
  const response = await api.get(url, { maxRedirects: 0 });
  expect(response.status(), "a redirect of the test sign-in").toBe(302);
  return response.headers()["location"] ?? "";
}

/**
 * The whole round of a test sign-in without a browser. [api] keeps the attempt cookie that the start sets, which the callback
 * needs. The stub's form is a GET, so what it would send is the request the stub was given, an identity and the button pressed.
 */
async function testSignIn(api: APIRequestContext, token: string, revision: number): Promise<void> {
  const start = await api.post("/api/v1/sso/settings-test", { headers: bearer(token), data: { revision } });
  expect(start.status(), `start the test sign-in: ${await start.text()}`).toBe(200);
  const { authorizationUrl, problem } = (await start.json()) as { authorizationUrl?: string | null; problem?: string | null };
  if (!authorizationUrl) throw new Error(`the test sign-in did not start: ${problem}`);
  const complete = new URL(authorizationUrl);
  complete.pathname = "/authorize/complete";
  complete.searchParams.set("email", "e2e-sso-setup@hypatia.local");
  complete.searchParams.set("name", "E2E SSO setup");
  complete.searchParams.set("action", "continue");
  const callback = await redirectOf(api, complete.href);
  expect(await redirectOf(api, callback), "the end of the test sign-in").toBe("/settings#sso_test=ok");
}

/** Another identity provider is never replaced: its client secret could not be put back. */
function refuseAnotherProvider({ issuer, inUse }: SsoSettings): void {
  if ([issuer, inUse?.issuer].some((found) => found && found !== SSO_ISSUER)) {
    throw new Error("this stack has another identity provider in its single sign-on settings. Run the suite on a stack of its own.");
  }
}

/** Whether single sign-on is as [connectSso] leaves it. */
function asConnected(now: SsoSettings): boolean {
  return (
    now.enabled &&
    now.inEffect &&
    now.tested &&
    now.autoProvision &&
    now.label === SSO_LABEL &&
    now.clientId === SSO_CLIENT_ID &&
    now.scopes === SSO_SCOPES &&
    now.allowedEmailDomains.length === 0
  );
}

/** Whether the project of this stack runs the stub. Asked of Docker, not of the address: a stub that another stack publishes there is not this one's. */
export function stubRunsHere(): boolean {
  return projectRunsService("stub-idp");
}

/** Completes the stub's own sign-in form; the browser returns through the app's callback. */
export async function continueAtStub(page: Page, { name, email }: { name: string; email: string }): Promise<void> {
  await expect(page.getByRole("heading", { name: "Stub identity provider" })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill(email);
  await page.getByRole("textbox", { name: "Name" }).fill(name);
  await page.getByRole("button", { name: "Continue" }).click();
}

/**
 * The global setup's, for a stack that is the suite's to set, after the mail settings: the redirect address is made from the public
 * address they hold. Where the project runs the stub, saves its values, runs one test sign-in through it and switches single
 * sign-on on, with an account for whoever signs in first. Nothing is saved where the settings are so already, and another identity
 * provider is never replaced.
 */
export async function connectSso(): Promise<void> {
  if (!stubRunsHere()) return;
  await withOwnApi(async (api, token) => {
    // The app does not wait for the stub, so this does.
    await expect
      .poll(
        () =>
          api.get(`${SSO_STUB}/healthz`).then(
            (response) => response.ok(),
            () => false,
          ),
        { message: `the stub identity provider at ${SSO_STUB} (E2E_SSO_STUB_URL)`, timeout: 60_000 },
      )
      .toBe(true);
    const now = await ssoSettingsOf(api, token);
    refuseAnotherProvider(now);
    if (!now.redirectUri || new URL(now.redirectUri).origin !== new URL(BASE_URL).origin) {
      throw new Error("the public address in the mail settings is not the address the suite opens the stack at (E2E_BASE_URL).");
    }
    if (asConnected(now)) return;
    const saved = await save(api, token, now, { enabled: false, clientSecret: SSO_CLIENT_SECRET });
    await testSignIn(api, token, saved.revision);
    const tested = await ssoSettingsOf(api, token);
    expect(tested.tested, "the single sign-on settings count as tested").toBe(true);
    const on = await save(api, token, tested, { enabled: true, clientSecret: null });
    expect(on.inEffect, "single sign-on is in effect").toBe(true);
  });
}

/**
 * A journey's cleanup: single sign-on as [connectSso] leaves it, with an API client of its own. The stub's values are typed again
 * first, secret and all: where the last test sign-in proved just these they count as tested at the save, and no test is started
 * (the server starts ten a minute). What is still not so then, [connectSso] does.
 */
export async function putBackSso(): Promise<void> {
  await withOwnApi(async (api, token) => {
    const now = await ssoSettingsOf(api, token);
    refuseAnotherProvider(now);
    if (!asConnected(now)) await save(api, token, now, { enabled: now.enabled, clientSecret: SSO_CLIENT_SECRET });
  });
  await connectSso();
}
