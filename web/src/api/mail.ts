// How and where Hypatia sends mail, which an administrator sets here. The password goes to the server and never comes back.

import { ApiError, authedFetch, jsonRequest, safeJson } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type MailSettings = Schemas["MailSettingsState"];
export type MailSettingsRequest = Schemas["MailSettingsRequest"];
export type MailTestRequest = Schemas["MailSettingsTestRequest"];
export type MailTest = Schemas["MailSettingsTestResponse"];
export type MailTransport = Schemas["MailTransport"];
export type MailEncryption = Schemas["MailEncryption"];
export type MailProblem = Schemas["MailProblem"];

/** The settings, which only an administrator is told. They never hold the password. */
export const MAIL_SETTINGS_KEY = ["mailSettings"] as const;

/** The problem type of a `409` about settings saved meanwhile (`documentation.yaml`). */
export const MAIL_SETTINGS_CHANGED = "urn:hypatia:mail-settings-changed";

/** A test asked too soon, with the seconds that the server asks to wait. */
export class MailTooSoonError extends ApiError {
  readonly retryAfterSeconds: number;
  constructor(retryAfterSeconds: number, body: unknown) {
    super(429, body);
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

/** ADMIN: the settings as stored. */
export function getMailSettings(): Promise<MailSettings> {
  return jsonRequest("/api/v1/mail/settings");
}

/** ADMIN: saves the settings, on the `revision` that was read. */
export function saveMailSettings(body: MailSettingsRequest): Promise<MailSettings> {
  return jsonRequest("/api/v1/mail/settings", { method: "PUT", body: JSON.stringify(body) });
}

/** ADMIN: sends one mail with these settings to the caller's own address, and saves nothing. */
export async function testMailSettings(body: MailTestRequest): Promise<MailTest> {
  const res = await authedFetch("/api/v1/mail/settings-test", { method: "POST", body: JSON.stringify(body) });
  const wait = res.status === 429 ? Number(res.headers.get("Retry-After")) : 0;
  if (wait > 0) throw new MailTooSoonError(wait, await safeJson(res));
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as MailTest;
}
