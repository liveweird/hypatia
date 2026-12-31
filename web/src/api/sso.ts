// Single sign-on as an administrator sets it here. The client secret goes to the server and never comes back.

import { ApiError, authedFetch, jsonRequest, safeJson } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type SsoSettings = Schemas["SsoSettingsState"];
export type SsoSettingsRequest = Schemas["SsoSettingsRequest"];
export type SsoTest = Schemas["SsoTestResponse"];
export type SsoTestProblem = Schemas["SsoTestProblem"];

/** The settings, which only an administrator is told. They never hold the client secret. */
export const SSO_SETTINGS_KEY = ["ssoSettings"] as const;

/** The problem type of a `409` about settings saved, or a test passed, meanwhile (`documentation.yaml`). */
export const SSO_SETTINGS_CHANGED = "urn:hypatia:sso-settings-changed";
/** The two `409`s of switching on: nothing that was tested can be used, or no administrator has a password. */
export const SSO_NOT_TESTED = "urn:hypatia:sso-not-tested";
export const SSO_NEEDS_PASSWORD_ADMINISTRATOR = "urn:hypatia:sso-needs-password-administrator";

/** A test sign-in asked for too soon, with the seconds that the server asks to wait. */
export class SsoTooSoonError extends ApiError {
  readonly retryAfterSeconds: number;
  constructor(retryAfterSeconds: number, body: unknown) {
    super(429, body);
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

/** ADMIN: the settings as stored, and those in use. */
export function getSsoSettings(): Promise<SsoSettings> {
  return jsonRequest("/api/v1/sso/settings");
}

/** ADMIN: saves the settings, on the `revision` that was read. */
export function saveSsoSettings(body: SsoSettingsRequest): Promise<SsoSettings> {
  return jsonRequest("/api/v1/sso/settings", { method: "PUT", body: JSON.stringify(body) });
}

/**
 * ADMIN: starts a test sign-in with the settings as saved at `revision`. The answer also sets the cookie that the provider's
 * return is recognised by, so the caller then leaves for `authorizationUrl`.
 */
export async function startSsoTest(revision: number): Promise<SsoTest> {
  const res = await authedFetch("/api/v1/sso/settings-test", { method: "POST", body: JSON.stringify({ revision }) });
  const wait = res.status === 429 ? Number(res.headers.get("Retry-After")) : 0;
  if (wait > 0) throw new SsoTooSoonError(wait, await safeJson(res));
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as SsoTest;
}
