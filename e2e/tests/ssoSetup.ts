import type { APIRequestContext } from "@playwright/test";
import { BASE_URL } from "../playwright.config";
import { projectRunsService } from "../stack";
import { bearer, withOwnApi } from "./catalog";
import { expect } from "./helpers";

// Hypatia's single sign-on settings, which are set in the app (compose gives the app no setting for them). The suite uses the stub
// identity provider (e2e/stub-idp, compose.sso.yaml).

/** The stub as the browser and the suite reach it: its published port. */
export const SSO_STUB = process.env.E2E_SSO_STUB_URL ?? "http://localhost:18090";
/** The stub's issuer, as the app reaches it: its service name, at the port that is also the published one (compose.sso.yaml). */
const ISSUER = `http://stub-idp:${new URL(SSO_STUB).port || "18090"}`;
/** The stub's one client: throwaway test values (compose.sso.yaml), not a credential. */
const CLIENT_ID = "hypatia-e2e";
const CLIENT_SECRET = "e2e-only-not-a-secret";
const SCOPES = "openid email profile";
/** The label of the button the SSO journeys press. */
const LABEL = "Okta";

/** `GET /api/v1/sso/settings`, as far as the suite reads it. */
interface SsoSettings {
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
  inUse: { issuer: string } | null;
  revision: number;
}

async function settingsOf(api: APIRequestContext, token: string): Promise<SsoSettings> {
  const response = await api.get("/api/v1/sso/settings", { headers: bearer(token) });
  expect(response.status(), "the single sign-on settings").toBe(200);
  return (await response.json()) as SsoSettings;
}

/** Saves the stub's values over [now]. Switching on keeps the stored secret, which the test sign-in has proved. */
async function save(api: APIRequestContext, token: string, now: SsoSettings, enabled: boolean): Promise<SsoSettings> {
  const response = await api.put("/api/v1/sso/settings", {
    headers: bearer(token),
    data: {
      label: LABEL,
      issuer: ISSUER,
      clientId: CLIENT_ID,
      clientSecret: enabled ? null : CLIENT_SECRET,
      scopes: SCOPES,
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

/**
 * The global setup's, for a stack that is the suite's to set, after the mail settings: the redirect address is made from the public
 * address they hold. Where the project runs the stub, saves its values, runs one test sign-in through it and switches single
 * sign-on on, with an account for whoever signs in first. Nothing is saved where the settings are so already. Another identity
 * provider is never replaced: its client secret could not be put back.
 */
export async function connectSso(): Promise<void> {
  // Asked of Docker, not of the address: a stub that another stack publishes there is not this one's.
  if (!projectRunsService("stub-idp")) return;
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
    const now = await settingsOf(api, token);
    if ([now.issuer, now.inUse?.issuer].some((issuer) => issuer && issuer !== ISSUER)) {
      throw new Error("this stack has another identity provider in its single sign-on settings. Run the suite on a stack of its own.");
    }
    if (!now.redirectUri || new URL(now.redirectUri).origin !== new URL(BASE_URL).origin) {
      throw new Error("the public address in the mail settings is not the address the suite opens the stack at (E2E_BASE_URL).");
    }
    const asWanted =
      now.enabled &&
      now.inEffect &&
      now.tested &&
      now.autoProvision &&
      now.label === LABEL &&
      now.clientId === CLIENT_ID &&
      now.scopes === SCOPES &&
      now.allowedEmailDomains.length === 0;
    if (asWanted) return;
    const saved = await save(api, token, now, false);
    await testSignIn(api, token, saved.revision);
    const tested = await settingsOf(api, token);
    expect(tested.tested, "the single sign-on settings count as tested").toBe(true);
    const on = await save(api, token, tested, true);
    expect(on.inEffect, "single sign-on is in effect").toBe(true);
  });
}
